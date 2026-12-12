package io.smartdns.android.vpn

import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/**
 * 极简 DNS 转发器：从 tun 读出 DNS 查询，交给本机 smartdns，再把答复封回 tun。
 *
 * UDP 53：
 * - IPv4 / IPv6 头解析（不支持扩展头，遇到直接丢弃）；
 * - 交换源/目的地址与端口，重算 IPv4 头校验和、UDP 校验和（IPv6 必须）；
 * - 每个查询用独立 socket、3 秒超时，失败就静默丢弃，让客户端自己重试；
 * - 写 tun 时加锁，避免多线程交错写坏包。
 *
 * TCP 53：交给 [TcpDnsRelay] 做真正的连接中继（IPv4 + IPv6），
 * 这样 dig +tcp、响应被截断后的 TCP 回退都能用，不再直接丢弃。
 */
class TunProxy(
    tun: ParcelFileDescriptor,
    /** 每次查询时实时取端口：用户改了 conf 里的 bind 端口，重载内核后接管也能立刻跟上 */
    private val upstreamPort: () -> Int,
    private val log: (String) -> Unit
) : Thread("smartdns-tun") {

    private val output = FileOutputStream(tun.fileDescriptor)
    private val input = FileInputStream(tun.fileDescriptor)
    private val writeLock = Any()
    private val pool = Executors.newFixedThreadPool(8) { r ->
        Thread(r, "smartdns-dns-fwd").apply { isDaemon = true }
    }

    private val tcpRelay = TcpDnsRelay({ write(it) }, upstreamPort, log)

    override fun run() {
        val buffer = ByteArray(65535)
        try {
            while (!Thread.currentThread().isInterrupted) {
                val read = input.read(buffer)
                if (read <= 0) continue
                val packet = buffer.copyOf(read)
                pool.execute {
                    runCatching { handle(packet) }
                }
            }
        } catch (e: IOException) {
            if (!Thread.currentThread().isInterrupted) log("TUN 读取结束：${e.message}")
        } finally {
            tcpRelay.closeAll()
            pool.shutdownNow()
            runCatching { input.close() }
            runCatching { output.close() }
        }
    }

    private fun handle(packet: ByteArray) {
        if (packet.size < 20) return
        when ((packet[0].toInt() ushr 4) and 0x0f) {
            4 -> handleV4(packet)
            6 -> handleV6(packet)
        }
    }

    // ---------------- IPv4 ----------------

    private fun handleV4(p: ByteArray) {
        if (p.size < 28) return
        val headerLen = (p[0].toInt() and 0x0f) * 4
        if (headerLen < 20 || p.size < headerLen + 8) return

        val protocol = p[9].toInt() and 0xff
        if (protocol == 6) {
            try { tcpRelay.accept(p, headerLen, false) } catch (e: Throwable) { log("TCP 中继异常：${e::class.simpleName} ${e.message}") }
            return
        }
        if (protocol != 17) return

        val udpOff = headerLen
        val srcPort = readU16(p, udpOff)
        val dstPort = readU16(p, udpOff + 2)
        if (dstPort != 53) return

        val udpLen = readU16(p, udpOff + 4)
        if (udpLen < 8) return
        val payloadLen = udpLen - 8
        if (p.size < udpOff + 8 + payloadLen) return

        val query = p.copyOfRange(udpOff + 8, udpOff + 8 + payloadLen)
        val answer = exchange(query) ?: return

        val total = headerLen + 8 + answer.size
        val out = ByteArray(total)
        System.arraycopy(p, 0, out, 0, headerLen)

        // 源/目的互换
        System.arraycopy(p, 16, out, 12, 4)
        System.arraycopy(p, 12, out, 16, 4)

        out[8] = 64                                  // TTL
        out[9] = 17                                  // UDP
        writeU16(out, 2, total)
        out[6] = 0; out[7] = 0                       // 不分片
        out[10] = 0; out[11] = 0                     // 校验和清零后再算
        val ipSum = checksum(out, 0, headerLen)
        writeU16(out, 10, ipSum)

        writeU16(out, udpOff, 53)
        writeU16(out, udpOff + 2, srcPort)
        val newUdpLen = 8 + answer.size
        writeU16(out, udpOff + 4, newUdpLen)
        writeU16(out, udpOff + 6, 0)
        System.arraycopy(answer, 0, out, udpOff + 8, answer.size)

        val udpSum = udpChecksumV4(out, udpOff, newUdpLen)
        writeU16(out, udpOff + 6, if (udpSum == 0) 0xffff else udpSum)

        write(out)
    }

    // ---------------- IPv6 ----------------

    private fun handleV6(p: ByteArray) {
        if (p.size < 48) return
        val nextHeader = p[6].toInt() and 0xff
        if (nextHeader == 6) {
            try { tcpRelay.accept(p, 40, true) } catch (e: Throwable) { log("TCP 中继异常(v6)：${e::class.simpleName} ${e.message}") }
            return
        }
        if (nextHeader != 17) return    // 只处理紧随 IPv6 头的 UDP

        val payloadLen = readU16(p, 4)
        if (payloadLen < 8 || p.size < 40 + payloadLen) return

        val udpOff = 40
        val srcPort = readU16(p, udpOff)
        val dstPort = readU16(p, udpOff + 2)
        if (dstPort != 53) return

        val queryLen = payloadLen - 8
        val query = p.copyOfRange(udpOff + 8, udpOff + 8 + queryLen)
        val answer = exchange(query) ?: return

        val out = ByteArray(40 + 8 + answer.size)
        System.arraycopy(p, 0, out, 0, 40)

        // 源/目的 IPv6 地址互换
        System.arraycopy(p, 24, out, 8, 16)
        System.arraycopy(p, 8, out, 24, 16)

        out[7] = 64                                  // hop limit
        out[6] = 17
        val newPayload = 8 + answer.size
        writeU16(out, 4, newPayload)

        writeU16(out, udpOff, 53)
        writeU16(out, udpOff + 2, srcPort)
        writeU16(out, udpOff + 4, newPayload)
        writeU16(out, udpOff + 6, 0)
        System.arraycopy(answer, 0, out, udpOff + 8, answer.size)

        val udpSum = udpChecksumV6(out, udpOff, newPayload)
        writeU16(out, udpOff + 6, if (udpSum == 0) 0xffff else udpSum)

        write(out)
    }

    // ---------------- 转发 ----------------

    private fun exchange(query: ByteArray): ByteArray? {
        return try {
            val loopback = InetAddress.getByName("127.0.0.1")
            DatagramSocket(InetSocketAddress(loopback, 0)).use { socket ->
                socket.soTimeout = 3000
                socket.send(DatagramPacket(query, query.size, loopback, upstreamPort()))
                val buf = ByteArray(8192)
                val response = DatagramPacket(buf, buf.size)
                socket.receive(response)
                buf.copyOf(response.length)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun write(packet: ByteArray) {
        synchronized(writeLock) {
            runCatching {
                output.write(packet)
                output.flush()
            }
        }
    }

    // ---------------- 工具 ----------------

    private fun readU16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xff) shl 8) or (b[off + 1].toInt() and 0xff)

    private fun writeU16(b: ByteArray, off: Int, value: Int) {
        b[off] = ((value ushr 8) and 0xff).toByte()
        b[off + 1] = (value and 0xff).toByte()
    }

    private fun accumulate(sum0: Int, b: ByteArray, off: Int, len: Int): Int {
        var sum = sum0
        var i = off
        val end = off + len
        while (i + 1 < end) {
            sum += ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff)
            i += 2
        }
        if (i < end) sum += (b[i].toInt() and 0xff) shl 8
        return sum
    }

    private fun fold(sum0: Int): Int {
        var sum = sum0
        while (sum ushr 16 != 0) sum = (sum and 0xffff) + (sum ushr 16)
        return sum.inv() and 0xffff
    }

    private fun checksum(b: ByteArray, off: Int, len: Int): Int = fold(accumulate(0, b, off, len))

    private fun udpChecksumV4(packet: ByteArray, udpOff: Int, udpLen: Int): Int {
        var sum = accumulate(0, packet, 12, 8)   // 源 IP + 目的 IP
        sum += 17                                // 协议号
        sum += udpLen
        sum = accumulate(sum, packet, udpOff, udpLen)
        return fold(sum)
    }

    private fun udpChecksumV6(packet: ByteArray, udpOff: Int, udpLen: Int): Int {
        var sum = accumulate(0, packet, 8, 32)   // 源 IPv6 + 目的 IPv6
        sum += (udpLen ushr 16) and 0xffff
        sum += udpLen and 0xffff
        sum += 17
        sum = accumulate(sum, packet, udpOff, udpLen)
        return fold(sum)
    }
}
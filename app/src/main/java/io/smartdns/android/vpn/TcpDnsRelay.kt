package io.smartdns.android.vpn

import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * 极简 TCP DNS 中继。
 *
 * tun 里发往虚拟 DNS 地址的 TCP 53 连接在这里被接住，转成 127.0.0.1:<bind 端口>
 * 的普通 TCP 连接，字节原样透传——DNS over TCP 本身就是「2 字节长度前缀 + 报文」，
 * 不需要再解析一次。
 *
 * 因为两端都在本机回环里，不会出现乱序和丢包，所以只做「够用」的实现：
 * 顺序号单调推进、收到数据立刻回 ACK、窗口固定 64K、不做重传定时器。
 * 任何异常都回 RST，让客户端立刻退回到 UDP，而不是傻等超时。
 */
class TcpDnsRelay(
    private val send: (ByteArray) -> Unit,
    private val upstreamPort: () -> Int,
    private val log: (String) -> Unit
) {
    private companion object {
        const val FIN = 0x01
        const val SYN = 0x02
        const val RST = 0x04
        const val PSH = 0x08
        const val ACK = 0x10
        const val MAX_CONN = 64
    }

    private class Conn(val clientAddr: ByteArray, val isV6: Boolean, val clientPort: Int) {
        var socket: Socket? = null
        var ourSeq: Long = 4096
        var clientSeq: Long = 0
        @Volatile
        var dead = false
    }

    private val conns = ConcurrentHashMap<String, Conn>()

    fun accept(packet: ByteArray, ipHeaderLen: Int, isV6: Boolean) {
        val addrLen = if (isV6) 16 else 4
        if (packet.size < ipHeaderLen + 20) return

        val srcAddr = packet.copyOfRange(if (isV6) 8 else 12, (if (isV6) 8 else 12) + addrLen)
        val dstAddr = packet.copyOfRange(if (isV6) 24 else 16, (if (isV6) 24 else 16) + addrLen)
        val srcPort = readU16(packet, ipHeaderLen)
        val dstPort = readU16(packet, ipHeaderLen + 2)
        if (dstPort != 53) return

        val seq = readU32(packet, ipHeaderLen + 4)
        val dataOffset = ((packet[ipHeaderLen + 12].toInt() and 0xf0) ushr 4) * 4
        if (dataOffset < 20) return
        val flags = packet[ipHeaderLen + 13].toInt() and 0xff
        val payloadOff = ipHeaderLen + dataOffset
        if (packet.size < payloadOff) return
        val payload = packet.copyOfRange(payloadOff, packet.size)

        val key = keyOf(srcAddr, srcPort)
        val syn = flags and SYN != 0
        val ackFlag = flags and ACK != 0
        val rst = flags and RST != 0
        val fin = flags and FIN != 0

        if (syn && !ackFlag) {
            drop(key)
            if (conns.size >= MAX_CONN) {
                sendSegment(dstAddr, srcAddr, isV6, srcPort, RST or ACK, 0, (seq + 1) and 0xffffffffL, ByteArray(0))
                return
            }
            val conn = Conn(srcAddr, isV6, srcPort)
            conn.clientSeq = (seq + 1) and 0xffffffffL
            val socket = try {
                Socket().apply {
                    connect(InetSocketAddress("127.0.0.1", upstreamPort()), 1500)
                    tcpNoDelay = true
                    soTimeout = 15000
                }
            } catch (e: Exception) {
                sendSegment(dstAddr, srcAddr, isV6, srcPort, RST or ACK, 0, conn.clientSeq, ByteArray(0))
                return
            }
            conn.socket = socket
            conns[key] = conn
            log("TCP DNS 连接：$key")
            sendSegment(dstAddr, srcAddr, isV6, srcPort, SYN or ACK, conn.ourSeq, conn.clientSeq, ByteArray(0))
            conn.ourSeq = (conn.ourSeq + 1) and 0xffffffffL
            pump(conn, key, dstAddr, srcAddr)
            return
        }

        val conn = conns[key]
        if (conn == null) {
            if (!rst) sendSegment(dstAddr, srcAddr, isV6, srcPort, RST or ACK, 0, (seq + payload.size) and 0xffffffffL, ByteArray(0))
            return
        }

        if (rst) {
            drop(key)
            return
        }

        if (payload.isNotEmpty()) {
            // 只按顺序接受新数据：重复/乱序段落直接忽略（回环内基本不会发生）
            if (seq == conn.clientSeq) {
                val out = conn.socket?.getOutputStream()
                if (out == null) {
                    drop(key)
                    return
                }
                try {
                    out.write(payload)
                    out.flush()
                    conn.clientSeq = (conn.clientSeq + payload.size) and 0xffffffffL
                } catch (e: Exception) {
                    drop(key)
                    sendSegment(dstAddr, srcAddr, isV6, srcPort, RST or ACK, conn.ourSeq, conn.clientSeq, ByteArray(0))
                    return
                }
            }
            sendSegment(dstAddr, srcAddr, isV6, srcPort, ACK, conn.ourSeq, conn.clientSeq, ByteArray(0))
        }

        if (fin) {
            conn.dead = true
            runCatching { conn.socket?.close() }
            conns.remove(key)
            sendSegment(dstAddr, srcAddr, isV6, srcPort, FIN or ACK, conn.ourSeq, (conn.clientSeq + 1) and 0xffffffffL, ByteArray(0))
        }
    }

    /** 从本机上游读数据，封装成 TCP 段推回 tun */
    private fun pump(conn: Conn, key: String, srcAddr: ByteArray, dstAddr: ByteArray) {
        thread(isDaemon = true, name = "smartdns-tcp-relay") {
            val socket = conn.socket ?: return@thread
            val buf = ByteArray(4096)
            try {
                val input = socket.getInputStream()
                while (!conn.dead) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    sendSegment(
                        srcAddr, dstAddr, conn.isV6, conn.clientPort,
                        PSH or ACK, conn.ourSeq, conn.clientSeq, buf.copyOf(n)
                    )
                    conn.ourSeq = (conn.ourSeq + n) and 0xffffffffL
                }
                if (!conn.dead) {
                    sendSegment(srcAddr, dstAddr, conn.isV6, conn.clientPort, FIN or ACK, conn.ourSeq, conn.clientSeq, ByteArray(0))
                    conn.ourSeq = (conn.ourSeq + 1) and 0xffffffffL
                }
            } catch (_: Exception) {
                if (!conn.dead) {
                    sendSegment(srcAddr, dstAddr, conn.isV6, conn.clientPort, RST or ACK, conn.ourSeq, conn.clientSeq, ByteArray(0))
                }
            } finally {
                conn.dead = true
                runCatching { socket.close() }
                conns.remove(key)
            }
        }
    }

    private fun drop(key: String) {
        conns.remove(key)?.let { c ->
            c.dead = true
            runCatching { c.socket?.close() }
        }
    }

    fun closeAll() {
        conns.keys.toList().forEach { drop(it) }
    }

    private fun keyOf(addr: ByteArray, port: Int): String {
        val sb = StringBuilder(addr.size * 3 + 8)
        for (b in addr) sb.append(b.toInt() and 0xff).append('.')
        sb.append('#').append(port)
        return sb.toString()
    }

    // ---------------- 组包 ----------------

    private fun sendSegment(
        srcAddr: ByteArray,
        dstAddr: ByteArray,
        isV6: Boolean,
        dstPort: Int,
        flags: Int,
        seq: Long,
        ack: Long,
        payload: ByteArray
    ) {
        val ipLen = if (isV6) 40 else 20
        val tcpLen = 20 + payload.size
        val total = ipLen + tcpLen
        val p = ByteArray(total)

        if (isV6) {
            p[0] = 0x60
            writeU16(p, 4, tcpLen)
            p[6] = 6
            p[7] = 64
            System.arraycopy(srcAddr, 0, p, 8, 16)
            System.arraycopy(dstAddr, 0, p, 24, 16)
        } else {
            p[0] = 0x45
            writeU16(p, 2, total)
            p[6] = 0x40      // flags: DF
            p[7] = 0
            p[8] = 64        // TTL
            p[9] = 6         // TCP
            System.arraycopy(srcAddr, 0, p, 12, 4)
            System.arraycopy(dstAddr, 0, p, 16, 4)
            writeU16(p, 10, fold(sumOf(p, 0, 20)))
        }

        val tcp = ipLen
        writeU16(p, tcp, 53)
        writeU16(p, tcp + 2, dstPort)
        writeU32(p, tcp + 4, seq)
        writeU32(p, tcp + 8, ack)
        p[tcp + 12] = 0x50
        p[tcp + 13] = flags.toByte()
        writeU16(p, tcp + 14, 0xffff)
        writeU16(p, tcp + 16, 0)
        writeU16(p, tcp + 18, 0)
        System.arraycopy(payload, 0, p, tcp + 20, payload.size)

        var sum = sumOf(srcAddr, 0, srcAddr.size) + sumOf(dstAddr, 0, dstAddr.size) + 6
        sum += (tcpLen ushr 16) and 0xffff
        sum += tcpLen and 0xffff
        sum = sumOf(p, tcp, tcpLen, sum)
        writeU16(p, tcp + 16, fold(sum))

        send(p)
    }

    // ---------------- 工具 ----------------

    private fun readU16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xff) shl 8) or (b[off + 1].toInt() and 0xff)

    private fun readU32(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xff) shl 24) or
            ((b[off + 1].toLong() and 0xff) shl 16) or
            ((b[off + 2].toLong() and 0xff) shl 8) or
            (b[off + 3].toLong() and 0xff)

    private fun writeU16(b: ByteArray, off: Int, value: Int) {
        b[off] = ((value ushr 8) and 0xff).toByte()
        b[off + 1] = (value and 0xff).toByte()
    }

    private fun writeU32(b: ByteArray, off: Int, value: Long) {
        b[off] = ((value ushr 24) and 0xff).toByte()
        b[off + 1] = ((value ushr 16) and 0xff).toByte()
        b[off + 2] = ((value ushr 8) and 0xff).toByte()
        b[off + 3] = (value and 0xff).toByte()
    }

    private fun sumOf(b: ByteArray, off: Int, len: Int, sum0: Int = 0): Int {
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
}
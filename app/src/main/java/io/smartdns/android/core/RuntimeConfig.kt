package io.smartdns.android.core

import android.content.Context
import java.io.File
import java.net.URI

/**
 * 运行时从 smartdns.conf 解析出来的关键参数。
 *
 * 原则：**配置文件里写的是什么，界面上就显示什么**。
 * 例如写了 `bind 0.0.0.0:8053`、`smartdns-ui.ip http://0.0.0.0:8080`，
 * 首页就原样显示 `0.0.0.0:8053` / `http://0.0.0.0:8080`，不做任何「美化」。
 *
 * 只有在真正发起连接（VPN 转发、WebView 打开控制台）时，才把
 * 0.0.0.0 / :: / 空主机这种「通配地址」映射成本机回环，因为通配地址不能当目的地连接。
 */
data class RuntimeConfig(
    /** 配置里 bind 的原始写法，如 0.0.0.0:8053 / :6053 / [::]:6053 */
    val bindText: String,
    /** bind 的端口，VPN 转发、健康检查用 */
    val bindPort: Int,
    /** 配置里 smartdns-ui.ip 的原始写法，如 http://0.0.0.0:8080 */
    val uiText: String,
    val uiScheme: String,
    val uiPort: Int,
    /** 实际连接控制台用的地址（通配地址已换回环），带结尾斜杠 */
    val uiUrl: String
) {
    /** 首页「监听地址」一行显示的内容 */
    val bindDisplay: String get() = bindText

    /** 首页「控制台」一行显示的内容 */
    val uiDisplay: String get() = uiText

    companion object {
        val DEFAULT = RuntimeConfig(
            bindText = "127.0.0.1:6053",
            bindPort = 6053,
            uiText = "http://127.0.0.1:6080",
            uiScheme = "http",
            uiPort = 6080,
            uiUrl = "http://127.0.0.1:6080/"
        )
    }
}

object RuntimeConfigReader {

    fun read(context: Context): RuntimeConfig = parse(RuntimeInstaller.confFile(context))

    fun parse(file: File): RuntimeConfig {
        val text = runCatching { file.readText() }.getOrNull() ?: return RuntimeConfig.DEFAULT

        var bindToken: String? = null
        var bindPort: Int? = null
        var uiRaw: String? = null

        for (rawLine in text.lineSequence()) {
            val line = stripComment(rawLine).trim()
            if (line.isEmpty()) continue
            val parts = line.split(WHITESPACE)
            when (parts[0].lowercase()) {
                // bind [ip]:[port][@device] [-group ...] …
                "bind" -> if (bindToken == null && parts.size >= 2) {
                    val token = parts[1]
                    bindToken = token
                    bindPort = parseHostPort(token)?.second
                }

                // smartdns-ui.ip http://127.0.0.1:6080
                "smartdns-ui.ip" -> if (uiRaw == null && parts.size >= 2) {
                    uiRaw = parts[1]
                }
            }
        }

        // 没写 bind 时 smartdns 默认监听 53，但 53 在 Android 上绑不住，退回内置默认值
        val base = RuntimeConfig.DEFAULT.copy(
            bindText = bindToken ?: RuntimeConfig.DEFAULT.bindText,
            bindPort = bindPort ?: RuntimeConfig.DEFAULT.bindPort
        )

        val ui = uiRaw?.let { parseUiUrl(it) } ?: return base
        return base.copy(
            uiText = ui.raw,
            uiScheme = ui.scheme,
            uiPort = ui.port,
            uiUrl = "${ui.scheme}://${connectHost(ui.host)}:${ui.port}/"
        )
    }

    private data class UiEndpoint(val raw: String, val scheme: String, val host: String, val port: Int)

    /** 解析 http://0.0.0.0:6080 / https://[::]:6080 / 0.0.0.0:6080 这几种写法 */
    private fun parseUiUrl(rawIn: String): UiEndpoint? {
        val raw = rawIn.trim()
        if (raw.isEmpty()) return null
        val withScheme = if (raw.contains("://")) raw else "http://$raw"
        val uri = runCatching { URI(withScheme) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: "http"
        val host = uri.host ?: return null
        val defaultPort = if (scheme == "https") 443 else 80
        val port = if (uri.port > 0) uri.port else defaultPort
        return UiEndpoint(raw = raw, scheme = scheme, host = host, port = port)
    }

    /** 解析 ip:port / [v6]:port / :port / ip / ip:port@dev */
    private fun parseHostPort(tokenIn: String): Pair<String, Int>? {
        // 去掉 @device 后缀（bind :53@eth0）
        val token = tokenIn.trim().substringBefore('@')
        if (token.isEmpty()) return null

        // [::1]:6053 或 [::]
        if (token.startsWith("[")) {
            val end = token.indexOf(']')
            if (end < 0) return null
            val host = token.substring(1, end)
            val port = token.substring(end + 1).removePrefix(":").toIntOrNull()
            return host to (port ?: 53)
        }

        val colon = token.lastIndexOf(':')
        if (colon < 0) return token to 53

        val host = token.substring(0, colon)
        val port = token.substring(colon + 1).toIntOrNull() ?: return token to 53
        return host to port
    }

    /** 通配地址（0.0.0.0 / :: / 空）不能当目的地连接，连接时才换成本机回环 */
    private fun connectHost(host: String): String {
        val h = host.trim()
        return when {
            h.isEmpty() -> "127.0.0.1"
            h == "0.0.0.0" || h == "*" -> "127.0.0.1"
            h == "::" || h == "[::]" -> "[::1]"
            else -> h
        }
    }

    private fun stripComment(line: String): String {
        val idx = line.indexOf('#')
        return if (idx >= 0) line.substring(0, idx) else line
    }

    private val WHITESPACE = Regex("\\s+")
}
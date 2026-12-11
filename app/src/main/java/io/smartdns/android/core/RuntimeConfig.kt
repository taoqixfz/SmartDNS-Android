package io.smartdns.android.core

import android.content.Context
import java.io.File
import java.net.URI

/**
 * 运行时从 smartdns.conf 解析出来的关键参数。
 *
 * 首页显示的「监听地址 / 控制台端口」、VPN 转发端口、WebUI 入口地址，
 * 全部以配置文件为准，用户改完配置保存即可生效，不再写死在代码里。
 */
data class RuntimeConfig(
    val bindHost: String,
    val bindPort: Int,
    val uiScheme: String,
    val uiHost: String,
    val uiPort: Int
) {
    /** 给用户看的监听地址，如 127.0.0.1:6053 */
    val bindText: String get() = "$bindHost:$bindPort"

    /** 给用户看的控制台地址，如 http://127.0.0.1:6080 */
    val uiText: String get() = "$uiScheme://$uiHost:$uiPort"

    /** WebView 用的地址（带结尾斜杠） */
    val uiUrl: String get() = "$uiText/"

    companion object {
        val DEFAULT = RuntimeConfig("127.0.0.1", 6053, "http", "127.0.0.1", 6080)
    }
}

object RuntimeConfigReader {

    fun read(context: Context): RuntimeConfig = parse(RuntimeInstaller.confFile(context))

    fun parse(file: File): RuntimeConfig {
        val text = runCatching { file.readText() }.getOrNull() ?: return RuntimeConfig.DEFAULT

        var bindHost: String? = null
        var bindPort: Int? = null
        var uiRaw: String? = null

        for (rawLine in text.lineSequence()) {
            val line = stripComment(rawLine).trim()
            if (line.isEmpty()) continue
            val parts = line.split(WHITESPACE)
            when (parts[0].lowercase()) {
                // bind [ip]:[port] [-group ...] …
                "bind" -> if (bindHost == null && parts.size >= 2) {
                    val hp = parseHostPort(parts[1])
                    if (hp != null) {
                        bindHost = displayHost(hp.first)
                        bindPort = hp.second
                    }
                }

                // smartdns-ui.ip http://127.0.0.1:6080
                "smartdns-ui.ip" -> if (uiRaw == null && parts.size >= 2) {
                    uiRaw = parts[1]
                }
            }
        }

        // 没写 bind 时 smartdns 默认监听 53，但 53 在 Android 上绑不住，退回内置默认值
        val cfg = RuntimeConfig(
            bindHost = bindHost ?: RuntimeConfig.DEFAULT.bindHost,
            bindPort = bindPort ?: RuntimeConfig.DEFAULT.bindPort,
            uiScheme = RuntimeConfig.DEFAULT.uiScheme,
            uiHost = RuntimeConfig.DEFAULT.uiHost,
            uiPort = RuntimeConfig.DEFAULT.uiPort
        )

        val ui = uiRaw?.let { parseUiUrl(it) } ?: return cfg
        return cfg.copy(uiScheme = ui.scheme, uiHost = displayHost(ui.host), uiPort = ui.port)
    }

    private data class UiEndpoint(val scheme: String, val host: String, val port: Int)

    /** 解析 http://0.0.0.0:6080 / https://[::]:6080 / 127.0.0.1:6080 这几种写法 */
    private fun parseUiUrl(raw: String): UiEndpoint? {
        val withScheme = if (raw.contains("://")) raw else "http://$raw"
        val uri = runCatching { URI(withScheme) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: "http"
        val host = uri.host ?: return null
        val defaultPort = if (scheme == "https") 443 else 80
        return UiEndpoint(scheme, host, if (uri.port > 0) uri.port else defaultPort)
    }

    /** 解析 ip:port / [v6]:port / :port / ip */
    private fun parseHostPort(token: String): Pair<String, Int>? {
        val t = token.trim()
        if (t.isEmpty()) return null

        // [::1]:6053 或 [::]
        if (t.startsWith("[")) {
            val end = t.indexOf(']')
            if (end < 0) return null
            val host = t.substring(1, end)
            val port = t.substring(end + 1).removePrefix(":").toIntOrNull()
            return host to (port ?: 53)
        }

        val colon = t.lastIndexOf(':')
        if (colon < 0) return t to 53

        val host = t.substring(0, colon)
        val port = t.substring(colon + 1).toIntOrNull() ?: return t to 53
        return host to port
    }

    /** 0.0.0.0 / :: / 空 都换成本机回环，方便直接展示和打开 */
    private fun displayHost(host: String): String {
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
package io.smartdns.android.core

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 广告/追踪过滤的「订阅」实现。
 *
 * 上游 smartdns 本身不带订阅功能，只能读本地域名清单
 * （`domain-set -name xxx -type list -file /path`）。所以这里做和 AdGuard 一样的活：
 *
 *   订阅 URL → 下载 → 解析成域名 → 每个订阅写一个清单文件 → 生成 rules.generated.conf
 *
 * 生成的规则文件长这样（每行一个 `address /domain/#` 就是 NXDOMAIN）：
 *
 * ```
 * domain-set -name ads_1 -type list -file <runtime>/conf/rules/ads-1.conf
 * address /domain-set:ads_1/#
 * ```
 *
 * 然后再由 [RuntimeInstaller.ensureRuleInclude] 在主配置里挂一行 `conf-file`。
 * 好处是：用户自己的 smartdns.conf 一个字都不用动，规则也不会被升级覆盖。
 */
object AdListUpdater {

    /** 默认订阅：217heidai/adblockfilters 的 smartdns 版（AdGuard/EasyList 等合并，8 小时一更） */
    const val DEFAULT_URL =
        "https://v6.gh-proxy.org/https://raw.githubusercontent.com/217heidai/adblockfilters/dist/adblocksmartdns.conf"

    private val DOMAIN_RE = Regex("^[a-z0-9*_.-]+$")
    private val WS_RE = Regex("\\s+")

    data class Result(val ok: Boolean, val message: String)

    fun urls(ctx: Context): List<String> =
        Prefs(ctx).adUrls.split('\n').map { it.trim() }.filter { it.isNotEmpty() }

    fun rulesDir(ctx: Context): File = File(RuntimeInstaller.confDir(ctx), "rules")

    fun generatedConf(ctx: Context): File = File(RuntimeInstaller.confDir(ctx), "rules.generated.conf")

    /**
     * 拉取所有订阅并重建规则文件。返回一句话结果，调用方拿去显示即可。
     * 全程在调用线程执行（请放到 IO 协程里）。
     */
    fun update(ctx: Context, onProgress: (String) -> Unit = {}): Result {
        val list = urls(ctx)
        if (list.isEmpty()) {
            return Result(false, "没有订阅链接，先填一个再更新")
        }

        val dir = rulesDir(ctx)
        dir.deleteRecursively()
        dir.mkdirs()

        val sb = StringBuilder()
        sb.append("# 由 App 自动生成，请勿手改\n")
        sb.append("# 生成时间：").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date())).append('\n')

        var total = 0
        val failures = mutableListOf<String>()

        list.forEachIndexed { index, url ->
            val n = index + 1
            onProgress("下载订阅 $n/${list.size} …")
            val text = try {
                download(url)
            } catch (t: Throwable) {
                failures += "#$n ${t.message ?: "下载失败"}"
                return@forEachIndexed
            }

            onProgress("解析订阅 $n/${list.size} …")
            val domains = LinkedHashSet<String>(4096)
            text.lineSequence().forEach { line ->
                extractDomain(line)?.let { domains.add(it) }
            }
            if (domains.isEmpty()) {
                failures += "#$n 解析到 0 条域名（可能链接返回的是网页而不是规则）"
                return@forEachIndexed
            }

            val file = File(dir, "ads-$n.conf")
            file.bufferedWriter().use { w ->
                domains.forEach { d ->
                    w.write(d)
                    w.write("\n")
                }
            }
            total += domains.size

            sb.append("domain-set -name ads_").append(n)
                .append(" -type list -file ").append(file.absolutePath).append('\n')
            sb.append("address /domain-set:ads_").append(n).append("/#\n")
        }

        generatedConf(ctx).writeText(sb.toString())
        RuntimeInstaller.ensureRuleInclude(ctx)

        val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date())
        val prefs = Prefs(ctx)
        prefs.adLastUpdate = System.currentTimeMillis()

        val successCount = list.size - failures.size
        val message = when {
            successCount == 0 -> "全部订阅都失败了：${failures.joinToString("；")}"
            failures.isEmpty() -> "已更新 $successCount 个订阅，共 $total 条域名（$stamp）"
            else -> "更新了 $successCount/${list.size} 个订阅，共 $total 条域名；失败：${failures.joinToString("；")}"
        }
        prefs.adLastResult = message
        AppState.log("广告规则：$message")
        return Result(successCount > 0, message)
    }

    /** 启动时调用：超过 24 小时没更新就顺手更新一次 */
    fun updateIfStale(ctx: Context, maxAgeHours: Long = 24) {
        val prefs = Prefs(ctx)
        val age = System.currentTimeMillis() - prefs.adLastUpdate
        if (age < maxAgeHours * 3600_000L) return
        runCatching { update(ctx) }
    }

    private fun download(url: String): String {
        var current = url
        repeat(5) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "SmartDNS-Android/${android.os.Build.VERSION.SDK_INT}")
                setRequestProperty("Accept", "*/*")
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")
                    if (!loc.isNullOrBlank()) {
                        current = if (loc.startsWith("http")) loc else URL(URL(current), loc).toString()
                        return@repeat
                    }
                }
                if (code != 200) {
                    throw RuntimeException("HTTP $code")
                }
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                if (text.trimStart().startsWith("<")) {
                    throw RuntimeException("返回的是 HTML 页面，不是规则文件")
                }
                return text
            } finally {
                conn.disconnect()
            }
        }
        throw RuntimeException("重定向次数过多")
    }

    /**
     * 一行文本 → 域名。兼容这几种写法：
     *  - smartdns:    address /ads.example.com/#
     *  - hosts:       0.0.0.0 ads.example.com / 127.0.0.1 ads.example.com
     *  - AdGuard:     ||ads.example.com^
     *  - 纯域名:      ads.example.com
     */
    private fun extractDomain(lineIn: String): String? {
        var s = lineIn.trim()
        if (s.isEmpty()) return null
        if (s.startsWith("#") || s.startsWith("!") || s.startsWith("[")) return null

        s = when {
            s.startsWith("address") -> {
                val a = s.indexOf('/')
                if (a < 0) return null
                val b = s.indexOf('/', a + 1)
                if (b < 0) return null
                s.substring(a + 1, b)
            }
            s.startsWith("||") -> s.removePrefix("||").substringBefore('^')
            s.startsWith("0.0.0.0") || s.startsWith("127.0.0.1") ->
                s.split(WS_RE).getOrNull(1) ?: return null
            else -> s.split(WS_RE).first()
        }

        s = s.trim().trimEnd('.').lowercase()
        if (s.length < 3 || s.length > 253) return null
        if (!s.contains('.')) return null
        if (!DOMAIN_RE.matches(s)) return null
        return s
    }
}
package io.smartdns.android.update

import android.content.Context
import android.os.Build
import io.smartdns.android.core.AppState
import io.smartdns.android.core.RuntimeInstaller
import io.smartdns.android.core.SmartDnsService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 内核更新：App 本身只做壳，内核版本跟随上游 tag 走。
 *
 * manifest.json 结构（由 CI 生成，见 .github/workflows/build-runtime.yml）：
 * ```json
 * {
 *   "version": "release46.1",
 *   "upstream": "pymumu/smartdns",
 *   "generatedAt": "2026-12-11T03:20:00Z",
 *   "assets": {
 *     "arm64-v8a":   { "url": "https://.../runtime-arm64-v8a.zip", "sha256": "...", "size": 4123456 },
 *     "armeabi-v7a": { "url": "...", "sha256": "...", "size": 3987654 },
 *     "x86_64":      { "url": "...", "sha256": "...", "size": 4212345 }
 *   }
 * }
 * ```
 */
object Updater {

    data class Asset(val url: String, val sha256: String, val size: Long)
    data class Manifest(val version: String, val upstream: String, val assets: Map<String, Asset>)

    private val supportedAbis = setOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")

    fun currentAbi(): String =
        Build.SUPPORTED_ABIS.firstOrNull { it in supportedAbis } ?: "arm64-v8a"

    fun load(url: String): Manifest {
        val conn = open(url)
        try {
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val root = JSONObject(text)
            val assetsObj = root.optJSONObject("assets") ?: JSONObject()
            val assets = mutableMapOf<String, Asset>()
            val keys = assetsObj.keys()
            while (keys.hasNext()) {
                val abi = keys.next()
                val o = assetsObj.optJSONObject(abi) ?: continue
                val assetUrl = o.optString("url")
                if (assetUrl.isBlank()) continue
                assets[abi] = Asset(assetUrl, o.optString("sha256"), o.optLong("size", 0))
            }
            return Manifest(
                version = root.optString("version", "unknown"),
                upstream = root.optString("upstream", "pymumu/smartdns"),
                assets = assets
            )
        } finally {
            conn.disconnect()
        }
    }

    fun download(url: String, dest: File, expectedSha256: String, onProgress: (Int) -> Unit) {
        val conn = open(url)
        try {
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
            val length = conn.contentLengthLong
            val digest = MessageDigest.getInstance("SHA-256")
            var done = 0L
            conn.inputStream.use { input ->
                FileOutputStream(dest).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n <= 0) break
                        digest.update(buffer, 0, n)
                        output.write(buffer, 0, n)
                        done += n
                        if (length > 0) onProgress(((done * 100) / length).toInt().coerceIn(0, 100))
                    }
                }
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            if (expectedSha256.isNotBlank() && !sha.equals(expectedSha256, ignoreCase = true)) {
                dest.delete()
                error("SHA-256 校验失败")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun open(url: String): HttpURLConnection {
        return (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json, application/zip")
            setRequestProperty("User-Agent", "SmartDNS-Android")
        }
    }
}

object KernelInstaller {

    /**
     * 检查并安装最新内核。返回给用户看的结果文案。
     * 安装期间会先停内核服务，装好后按原状态恢复。
     */
    suspend fun update(ctx: Context, manifestUrl: String, onProgress: (String) -> Unit): String =
        withContext(Dispatchers.IO) {
            if (manifestUrl.isBlank()) return@withContext "未配置更新源"

            try {
                onProgress("读取版本清单…")
                val manifest = Updater.load(manifestUrl)
                val abi = Updater.currentAbi()
                val asset = manifest.assets[abi] ?: return@withContext "清单中没有 $abi 的内核包"

                val current = RuntimeInstaller.version(ctx)
                if (RuntimeInstaller.isInstalled(ctx) && current == manifest.version) {
                    return@withContext "已是最新：$current"
                }

                onProgress("下载 ${manifest.version} · $abi…")
                val zip = File(ctx.cacheDir, "runtime-$abi.zip")
                zip.delete()
                Updater.download(asset.url, zip, asset.sha256) { p -> onProgress("下载中 $p%") }

                val wasRunning = AppState.engineRunning.value
                if (wasRunning) {
                    onProgress("停止内核…")
                    SmartDnsService.stop(ctx)
                    delay(800)
                }

                onProgress("安装…")
                val ok = RuntimeInstaller.installZip(ctx, zip)
                zip.delete()
                if (!ok) return@withContext "安装失败，详见日志"

                RuntimeInstaller.ensureDefaultConfig(ctx)
                AppState.runtimeVersion.value = RuntimeInstaller.version(ctx)
                if (wasRunning) {
                    SmartDnsService.start(ctx)
                    delay(500)
                }
                "内核已更新到 ${manifest.version}"
            } catch (t: Throwable) {
                val msg = t.message ?: "未知错误"
                when {
                    msg.contains("404") ->
                        "更新失败：HTTP 404。更新源地址不可访问——仓库必须是公开仓库，" +
                            "且对应 release 里有 manifest.json（私有仓库的下载链接对 App 是 404）。"
                    msg.contains("timeout", true) || msg.contains("timed out", true) ||
                        msg.contains("Failed to connect", true) || msg.contains("SSL", true) ->
                        "更新失败：连不上更新源。请检查网络能否访问 GitHub（可换 Wi-Fi / 关掉代理后重试）。"
                    else -> "更新失败：$msg"
                }
            }
        }
}
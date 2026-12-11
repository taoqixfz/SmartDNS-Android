package io.smartdns.android.core

import android.content.Context
import android.system.Os
import java.io.File
import java.io.FileNotFoundException
import java.util.zip.ZipFile

/**
 * 内核运行目录管理。
 *
 * 目录结构（都在应用私有空间，不需要 root、不需要存储权限）：
 *
 * ```
 * files/runtime/
 * ├── bin/smartdns          内核可执行文件（CI 交叉编译产物）
 * ├── lib/                  依赖与插件：libssl.so、libcrypto.so、smartdns_ui.so
 * ├── www/                  Dashboard 前端静态文件
 * ├── conf/smartdns.conf    用户配置（升级不覆盖）
 * ├── data/                 cache、dashboard 数据
 * ├── log/                  内核日志
 * └── VERSION               当前内核版本（上游 tag）
 * ```
 *
 * 升级内核 = 替换 bin/lib/www/VERSION，conf 与 data 原样保留。
 */
object RuntimeInstaller {

    private const val ASSET_BUNDLE = "runtime.zip"

    fun root(ctx: Context): File = File(ctx.filesDir, "runtime")
    fun bin(ctx: Context): File = File(root(ctx), "bin/smartdns")
    fun libDir(ctx: Context): File = File(root(ctx), "lib")
    fun wwwDir(ctx: Context): File = File(root(ctx), "www")
    fun dataDir(ctx: Context): File = File(root(ctx), "data")
    fun logDir(ctx: Context): File = File(root(ctx), "log")
    fun confDir(ctx: Context): File = File(root(ctx), "conf")
    fun confFile(ctx: Context): File = File(confDir(ctx), "smartdns.conf")
    fun pidFile(ctx: Context): File = File(root(ctx), "smartdns.pid")

    fun isInstalled(ctx: Context): Boolean = bin(ctx).isFile

    fun version(ctx: Context): String {
        val f = File(root(ctx), "VERSION")
        return if (f.isFile) f.readText().trim() else ""
    }

    fun ensureDirs(ctx: Context) {
        listOf(root(ctx), libDir(ctx), wwwDir(ctx), dataDir(ctx), logDir(ctx), confDir(ctx))
            .forEach { it.mkdirs() }
    }

    /** 首次启动写入默认配置；已存在则不动（升级不覆盖用户配置）。 */
    fun ensureDefaultConfig(ctx: Context) {
        val target = confFile(ctx)
        if (target.isFile && target.length() > 0) return
        ensureDirs(ctx)
        val template = File(confDir(ctx), "smartdns.conf.default")
        val text = when {
            template.isFile -> template.readText()
            else -> ctx.assets.open("smartdns.conf").bufferedReader().use { it.readText() }
        }
        target.writeText(text.replace("@RUNTIME@", root(ctx).absolutePath))
    }

    /**
     * 把打包进 APK assets 的 runtime.zip 安装到私有目录。
     * 只在「尚未安装内核」时执行，避免覆盖用户已经更新过的版本。
     */
    fun installBundledAsset(ctx: Context): Boolean {
        if (isInstalled(ctx)) return false
        val tmp = File(ctx.cacheDir, "bundled-runtime.zip")
        return try {
            ctx.assets.open(ASSET_BUNDLE).use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
            installZip(ctx, tmp)
        } catch (_: FileNotFoundException) {
            false
        } catch (t: Throwable) {
            AppState.log("内置内核解包失败：${t.message}")
            false
        } finally {
            tmp.delete()
        }
    }

    /**
     * 原子安装一个 runtime 包：
     * 解压到 staging → 备份旧目录 → 换入 → 还原用户配置 → 清理。
     */
    fun installZip(ctx: Context, zip: File): Boolean {
        val root = root(ctx)
        val staging = File(ctx.filesDir, "runtime.staging")
        val backup = File(ctx.filesDir, "runtime.old")

        staging.deleteRecursively()
        backup.deleteRecursively()
        if (!staging.mkdirs()) return false

        try {
            ZipFile(zip).use { zf ->
                val entries = zf.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val target = File(staging, entry.name)
                    // 防 zip slip
                    if (!target.canonicalPath.startsWith(staging.canonicalPath + File.separator)) continue
                    if (entry.isDirectory) {
                        target.mkdirs()
                    } else {
                        target.parentFile?.mkdirs()
                        zf.getInputStream(entry).use { input ->
                            target.outputStream().use { output -> input.copyTo(output) }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            AppState.log("解包失败：${t.message}")
            staging.deleteRecursively()
            return false
        }

        // 兼容两种打包方式：带 runtime/ 前缀，或不带前缀
        val base = File(staging, "runtime").takeIf { it.isDirectory } ?: staging
        if (!File(base, "bin/smartdns").isFile) {
            AppState.log("内核包结构不正确：缺少 bin/smartdns")
            staging.deleteRecursively()
            return false
        }

        val userConf = confFile(ctx).takeIf { it.isFile }?.readText()

        var movedOld = false
        if (root.exists()) {
            movedOld = root.renameTo(backup)
            if (!movedOld) {
                // 极少数情况下 rename 失败（目录被占用），退化为逐项覆盖
                AppState.log("旧内核目录无法改名，改为覆盖安装")
            }
        }

        val installed = if (movedOld || !root.exists()) {
            base.renameTo(root) || copyRecursively(base, root)
        } else {
            copyRecursively(base, root)
        }

        if (!installed) {
            if (movedOld) backup.renameTo(root)
            staging.deleteRecursively()
            return false
        }

        ensureDirs(ctx)
        makeExecutable(bin(ctx))

        if (userConf != null) {
            confFile(ctx).writeText(userConf)
        } else {
            ensureDefaultConfig(ctx)
        }

        backup.deleteRecursively()
        staging.deleteRecursively()
        AppState.runtimeVersion.value = version(ctx)
        AppState.log("内核安装完成：${version(ctx).ifBlank { "未知版本" }}")
        return true
    }

    private fun copyRecursively(from: File, to: File): Boolean {
        to.mkdirs()
        val children = from.listFiles() ?: return false
        for (child in children) {
            val dest = File(to, child.name)
            val ok = if (child.isDirectory) copyRecursively(child, dest) else {
                runCatching { child.inputStream().use { i -> dest.outputStream().use { o -> i.copyTo(o) } } }.isSuccess
            }
            if (!ok) return false
        }
        return true
    }

    private fun makeExecutable(file: File) {
        if (!file.isFile) return
        file.setExecutable(true, false)
        runCatching { Os.chmod(file.absolutePath, 493) } // 0755
    }
}
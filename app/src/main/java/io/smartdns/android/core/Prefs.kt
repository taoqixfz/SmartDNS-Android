package io.smartdns.android.core

import android.content.Context
import io.smartdns.android.BuildConfig

class Prefs(context: Context) {

    private val sp = context.applicationContext.getSharedPreferences("smartdns_prefs", Context.MODE_PRIVATE)

    /** 开机自启：默认关闭，只有用户主动打开才在开机时拉起内核 */
    var autoStart: Boolean
        get() = sp.getBoolean("auto_start", false)
        set(value) = sp.edit().putBoolean("auto_start", value).apply()

    /**
     * 用户希望内核处于什么状态。
     * 手动启动置 true、点「停止」置 false，进程被系统杀掉后重建时按这个状态决定要不要接着跑。
     */
    var engineWanted: Boolean
        get() = sp.getBoolean("engine_wanted", false)
        set(value) = sp.edit().putBoolean("engine_wanted", value).apply()

    /** 允许其他应用绕过 VPN（关闭时 DNS 接管更彻底） */
    var allowBypass: Boolean
        get() = sp.getBoolean("allow_bypass", false)
        set(value) = sp.edit().putBoolean("allow_bypass", value).apply()

    /** 内核更新源（manifest.json），留空表示不检查更新 */
    var manifestUrl: String
        get() = sp.getString("manifest_url", BuildConfig.DEFAULT_MANIFEST_URL) ?: ""
        set(value) = sp.edit().putString("manifest_url", value.trim()).apply()
}
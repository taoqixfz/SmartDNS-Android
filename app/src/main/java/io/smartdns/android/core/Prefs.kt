package io.smartdns.android.core

import android.content.Context
import io.smartdns.android.BuildConfig

class Prefs(context: Context) {

    private val sp = context.applicationContext.getSharedPreferences("smartdns_prefs", Context.MODE_PRIVATE)

    var autoStart: Boolean
        get() = sp.getBoolean("auto_start", true)
        set(value) = sp.edit().putBoolean("auto_start", value).apply()

    /** 允许其他应用绕过 VPN（关闭时 DNS 接管更彻底） */
    var allowBypass: Boolean
        get() = sp.getBoolean("allow_bypass", false)
        set(value) = sp.edit().putBoolean("allow_bypass", value).apply()

    /** 内核更新源（manifest.json），留空表示不检查更新 */
    var manifestUrl: String
        get() = sp.getString("manifest_url", BuildConfig.DEFAULT_MANIFEST_URL) ?: ""
        set(value) = sp.edit().putString("manifest_url", value.trim()).apply()
}
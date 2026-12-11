package io.smartdns.android.system

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.smartdns.android.core.Prefs
import io.smartdns.android.core.RuntimeInstaller
import io.smartdns.android.core.SmartDnsService

/**
 * 开机自启只拉起内核服务；VPN 需要用户明确授权，无法在后台静默建立，
 * 所以接管与否仍由用户点「DNS 接管」开关或快捷开关决定。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        val prefs = Prefs(context)
        if (!prefs.autoStart) return

        RuntimeInstaller.ensureDirs(context)
        RuntimeInstaller.ensureDefaultConfig(context)
        if (!RuntimeInstaller.isInstalled(context)) return

        runCatching { SmartDnsService.start(context) }
    }
}
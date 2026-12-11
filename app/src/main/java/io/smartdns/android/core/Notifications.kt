package io.smartdns.android.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import io.smartdns.android.R

object Notifications {

    const val CHANNEL_ENGINE = "smartdns-engine"
    const val CHANNEL_VPN = "smartdns-vpn"

    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ENGINE, "SmartDNS 内核", NotificationManager.IMPORTANCE_LOW).apply {
                description = "本地 DNS 解析器运行状态"
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_VPN, "DNS 接管", NotificationManager.IMPORTANCE_LOW).apply {
                description = "VpnService 接管系统 DNS"
                setShowBadge(false)
            }
        )
    }

    fun build(
        ctx: Context,
        channel: String,
        title: String,
        text: String,
        actions: List<Pair<String, android.app.PendingIntent>> = emptyList()
    ): Notification {
        val builder = NotificationCompat.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        actions.forEach { (label, pi) -> builder.addAction(0, label, pi) }
        return builder.build()
    }
}
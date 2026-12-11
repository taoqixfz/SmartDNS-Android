package io.smartdns.android.core

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * 全局可观察状态。进程内单例，UI 与服务共用。
 * 注意：Service 与 Activity 同进程，这里的状态在进程存活期间一直有效。
 */
object AppState {

    /** SmartDNS 内核进程是否在跑 */
    val engineRunning = MutableStateFlow(false)

    /** DNS 接管（VpnService）是否在跑 */
    val vpnRunning = MutableStateFlow(false)

    /** 当前安装的内核版本（runtime/VERSION） */
    val runtimeVersion = MutableStateFlow("")

    /** 最近的内核日志（stdout + stderr 合并） */
    val logs = MutableStateFlow<List<String>>(emptyList())

    private const val MAX_LINES = 800

    fun log(line: String) {
        val next = logs.value + line
        logs.value = if (next.size > MAX_LINES) next.takeLast(MAX_LINES) else next
    }

    fun clearLogs() {
        logs.value = emptyList()
    }
}
package io.smartdns.android

import android.app.Application
import io.smartdns.android.core.AppState
import io.smartdns.android.core.Notifications
import io.smartdns.android.core.RuntimeInstaller

class App : Application() {

    override fun onCreate() {
        super.onCreate()
        Notifications.ensureChannels(this)
        RuntimeInstaller.ensureDirs(this)
        RuntimeInstaller.ensureDefaultConfig(this)
        AppState.runtimeVersion.value = RuntimeInstaller.version(this)

        // 内置内核（可选）：CI 打包时会把 runtime.zip 放进 assets，
        // 首次启动在后台解包，避免阻塞冷启动。
        Thread({
            if (!RuntimeInstaller.isInstalled(this)) {
                RuntimeInstaller.installBundledAsset(this)
            }
        }, "runtime-bootstrap").start()
    }
}
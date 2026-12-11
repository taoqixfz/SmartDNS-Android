package io.smartdns.android.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import io.smartdns.android.core.RuntimeInstaller
import io.smartdns.android.vpn.DnsVpnService

class MainActivity : ComponentActivity() {

    private val vpnLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            DnsVpnService.start(this)
        }
    }

    private val notificationLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        RuntimeInstaller.ensureDirs(this)
        RuntimeInstaller.ensureDefaultConfig(this)

        setContent {
            SmartDnsTheme {
                MainScreen(
                    onRequestVpn = { requestVpn() },
                    onOpenWebUi = { startActivity(Intent(this, WebUiActivity::class.java)) }
                )
            }
        }

        askNotificationPermission()
    }

    private fun requestVpn() {
        val prepare = VpnService.prepare(this)
        if (prepare != null) {
            vpnLauncher.launch(prepare)
        } else {
            DnsVpnService.start(this)
        }
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}
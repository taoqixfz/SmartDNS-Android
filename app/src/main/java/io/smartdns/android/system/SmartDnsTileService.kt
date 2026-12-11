package io.smartdns.android.system

import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.smartdns.android.core.AppState
import io.smartdns.android.core.RuntimeInstaller
import io.smartdns.android.core.SmartDnsService

/** 下拉快捷开关：只控制内核启停，DNS 接管仍要在应用内授权。 */
class SmartDnsTileService : TileService() {

    private val main = Handler(Looper.getMainLooper())

    override fun onStartListening() {
        refresh()
    }

    override fun onClick() {
        if (AppState.engineRunning.value) {
            SmartDnsService.stop(this)
        } else {
            RuntimeInstaller.ensureDirs(this)
            if (RuntimeInstaller.isInstalled(this)) SmartDnsService.start(this)
        }
        main.postDelayed({ refresh() }, 600)
    }

    private fun refresh() {
        val tile = qsTile ?: return
        tile.state = if (AppState.engineRunning.value) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "SmartDNS"
        tile.updateTile()
    }
}
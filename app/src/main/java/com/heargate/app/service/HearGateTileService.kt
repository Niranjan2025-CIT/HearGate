package com.heargate.app.service

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.heargate.app.model.HearGateRepository

class HearGateTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        val currentlyEnabled = HearGateRepository.state.value.isEnabled
        if (currentlyEnabled) {
            HearGateForegroundService.stop(this)
        } else {
            HearGateForegroundService.start(this)
        }
        syncTile()
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val enabled = HearGateRepository.state.value.isEnabled
        tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (enabled) "HearGate ON" else "HearGate OFF"
        tile.updateTile()
    }
}

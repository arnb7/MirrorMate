package com.mirrorlink.clean.mirror

import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat

/**
 * Quick Settings "Stay Awake (Caffeine)" tile (API 24+).
 * Keeps display dim-awake across apps via MirrorForegroundService so Android/OriginOS
 * does not engage keyguard and revoke MediaProjection during passive viewing.
 */
class CaffeineTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileUi(MirrorForegroundService.caffeineFlow.value)
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, MirrorForegroundService::class.java)
            .setAction(MirrorForegroundService.ACTION_TOGGLE_CAFFEINE)
        ContextCompat.startForegroundService(this, intent)
        syncTileUi(!MirrorForegroundService.caffeineFlow.value)
    }

    private fun syncTileUi(active: Boolean) {
        val tile = qsTile ?: return
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (active) "Caffeine ON" else "Stay Awake"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (active) "Screen won't lock" else "Mirror Mate"
        }
        tile.updateTile()
    }
}

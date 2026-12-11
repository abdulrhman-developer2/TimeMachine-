package com.abdulrhman.timemachine

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * 1.1.0 Quick Settings tile: see at a glance whether recording is on,
 * stop it with one tap, or jump straight into the consent request to
 * start/resume. Starting still needs the user's own consent tap in the
 * system dialog (unless the ADB PROJECT_MEDIA pre-grant is in place).
 */
class RecordingTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        if (RecordingService.isRecording) {
            val stop = Intent(this, RecordingService::class.java).apply {
                action = RecordingService.ACTION_STOP
            }
            runCatching { startService(stop) }
            refreshTile(recording = false)
            return
        }
        val open = Intent(this, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_AUTO_START, true)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pending = PendingIntent.getActivity(
                this, 5001, open,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pending)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(open)
        }
    }

    private fun refreshTile(recording: Boolean = RecordingService.isRecording) {
        val tile = qsTile ?: return
        tile.state = if (recording) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.tile_label)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = getString(
                if (recording) R.string.tile_recording else R.string.tile_stopped,
            )
        }
        tile.icon = Icon.createWithResource(
            this,
            if (recording) android.R.drawable.ic_media_pause
            else android.R.drawable.ic_media_play,
        )
        tile.contentDescription = tile.label
        tile.updateTile()
    }
}

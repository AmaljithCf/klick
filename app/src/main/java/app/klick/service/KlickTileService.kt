package app.klick.service

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import app.klick.MainActivity
import app.klick.R

/** Quick Settings tile that turns the background radio on or off without opening the app. */
class KlickTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val enabled = getSharedPreferences("profile", MODE_PRIVATE).getBoolean("service_enabled", false)
        setRadioEnabled(!enabled)
        updateTile()
    }

    private fun setRadioEnabled(enable: Boolean) {
        getSharedPreferences("profile", MODE_PRIVATE).edit().putBoolean("service_enabled", enable).apply()
        if (enable) {
            try {
                startForegroundService(
                    Intent(this, KlickForegroundService::class.java)
                        .setAction(KlickForegroundService.ACTION_START)
                )
            } catch (_: Exception) {
                openAppToStartRadio()
            }
        } else {
            stopService(Intent(this, KlickForegroundService::class.java))
        }
    }

    private fun openAppToStartRadio() {
        val open = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_TILE_START_RADIO, true)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = PendingIntent.getActivity(
                    this, 2, open,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(open)
            }
        } catch (_: Exception) {
        }
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val enabled = getSharedPreferences("profile", MODE_PRIVATE).getBoolean("service_enabled", false)
        tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Klick radio"
        tile.icon = Icon.createWithResource(this, R.drawable.ic_stat_klick)
        tile.contentDescription = if (enabled) "Klick radio on" else "Klick radio off"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (enabled) "On" else "Off"
        }
        tile.updateTile()
    }

    companion object {
        fun refresh(context: Context) {
            try {
                TileService.requestListeningState(context, ComponentName(context, KlickTileService::class.java))
            } catch (_: Exception) {
            }
        }
    }
}

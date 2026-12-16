package com.swiftdrop.app.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import com.swiftdrop.app.MainActivity

/**
 * Quick Settings tile allowing one-swipe toggle of VegaDrop receiver readiness
 * directly from the notification shade.
 */
@RequiresApi(Build.VERSION_CODES.N)
class VegaDropTileService : TileService() {

    companion object {
        const val PREFS_NAME = "swiftdrop_prefs"
        const val KEY_RECEIVE_MODE = "is_receive_mode"
        const val ACTION_RECEIVER_TOGGLED = "com.vegadrop.app.ACTION_RECEIVER_TOGGLED"
        const val EXTRA_RECEIVE_MODE = "receive_mode"

        fun requestSync(context: Context) {
            runCatching {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, VegaDropTileService::class.java)
                )
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val next = !prefs.getBoolean(KEY_RECEIVE_MODE, false)
        prefs.edit().putBoolean(KEY_RECEIVE_MODE, next).apply()
        refreshTile()

        sendBroadcast(
            Intent(ACTION_RECEIVER_TOGGLED).apply {
                setPackage(packageName)
                putExtra(EXTRA_RECEIVE_MODE, next)
            }
        )

        if (next && !MainActivity.isAlive) {
            val launchIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(EXTRA_RECEIVE_MODE, true)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = android.app.PendingIntent.getActivity(
                    this,
                    4202,
                    launchIntent,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(launchIntent)
            }
        }
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val active = prefs.getBoolean(KEY_RECEIVE_MODE, false)
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "VegaDrop"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (active) "Ready to Receive" else "Send Mode"
        }
        tile.icon = Icon.createWithResource(this, com.swiftdrop.app.R.drawable.ic_vegadrop_receive)
        tile.updateTile()
    }
}

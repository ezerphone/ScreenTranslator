package com.screentranslate.he

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile: automatic translation of app screens on or off.
 * The first time, it opens Android's accessibility settings, where the service is turned on.
 */
class AutoTranslateTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refresh()
    }

    override fun onClick() {
        super.onClick()
        if (!AutoTranslateService.isConnected) {
            Prefs.setAutoMode(this, true) // starts by itself once the service is turned on
            openAccessibilitySettings()
            return
        }
        Prefs.setAutoMode(this, !Prefs.autoMode(this))
        refresh()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openAccessibilitySettings() {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun refresh() {
        val on = AutoTranslateService.isConnected && Prefs.autoMode(this)
        qsTile?.apply {
            state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            if (Build.VERSION.SDK_INT >= 29) {
                subtitle = when {
                    !AutoTranslateService.isConnected -> "דורש הפעלת נגישות"
                    on -> "פעיל"
                    else -> "כבוי"
                }
            }
            updateTile()
        }
    }
}

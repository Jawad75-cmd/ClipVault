package com.clipvault.android.capture

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.clipvault.android.R

/**
 * A user-initiated shortcut. A TileService cannot bypass Android 10+ clipboard privacy:
 * it launches a tiny transparent foreground Activity which reads only after window focus.
 * No periodic polling, overlay permission, Accessibility, or notification is required.
 */
open class QuickSaveTileService : TileService() {
    companion object {
        // SystemUI persists the component name. Keep the registered bridge identity
        // so an existing tile survives an application update without re-adding it.
        fun componentName(context: android.content.Context) = android.content.ComponentName(
            context, "com.clipvault.android.keyboard.QuickSaveTileService")
    }

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = Tile.STATE_INACTIVE // Action, not a toggle.
            label = getString(R.string.quick_save_tile_label)
            icon = Icon.createWithResource(this@QuickSaveTileService, R.drawable.ic_quick_save_tile)
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) {
            // Do not expose clipboard data on the lock screen.
            unlockAndRun { launchCapture() }
        } else {
            launchCapture()
        }
    }

    private fun launchCapture() {
        val intent = Intent(this, QuickCaptureActivity::class.java)
            .setAction(QuickCaptureActivity.ACTION_QUICK_SETTINGS_SAVE)
            // A separate, hidden task prevents the existing ClipVault MainActivity
            // from being brought to the front behind the transparent capture window.
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                    Intent.FLAG_ACTIVITY_NO_HISTORY
            )

        // The old Intent overload throws on API 34+. Use PendingIntent on modern Android.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val action = PendingIntent.getActivity(
                this, 217, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(action)
        } else {
            launchLegacy(intent)
        }
    }

    @Suppress("DEPRECATION")
    private fun launchLegacy(intent: Intent) = startActivityAndCollapse(intent)
}

package com.clipvault.android.peer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.clipvault.android.util.Preferences

/** Reopens explicitly enabled P2P service after restart; may be delayed by Android power management. */
class PeerBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        if (Preferences.peerEnabled(context)) {
            try {
                ContextCompat.startForegroundService(context,
                    Intent(context, PeerSyncForegroundService::class.java).setAction(PeerSyncForegroundService.START))
            } catch (_: Exception) {
                // Android can restrict a boot-time foreground service; app startup retries.
            }
        }

    }
}

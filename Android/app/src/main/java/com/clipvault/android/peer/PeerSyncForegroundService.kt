package com.clipvault.android.peer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.clipvault.android.ui.MainActivity
import com.clipvault.android.util.ClipVaultEvents
import android.os.SystemClock

/** Foreground service maintains the LAN socket when the Activity is not visible.
 * Android may still stop the service under system power/battery restrictions.
 */
class PeerSyncForegroundService : Service() {
    companion object {
        const val START = "com.clipvault.android.peer.START"
        const val STOP = "com.clipvault.android.peer.STOP"
        const val CHANNEL = "clipvault_peer"
        const val NOTIFICATION_ID = 622
    }
    private val notificationManager by lazy {getSystemService(NOTIFICATION_SERVICE) as NotificationManager}
    private var lastUpdated=0L
    private val transferObserver: (ClipVaultEvents.Transfer) -> Unit = { event ->
        if(SystemClock.elapsedRealtime()-lastUpdated>500 || event.fraction==100) {
            lastUpdated=SystemClock.elapsedRealtime()
            val up=event.direction=="upload"
            val elapsed=event.elapsedMs/1000
            val speed=if(event.bytesPerSecond>1024*1024) "%.1f MB/s".format(event.bytesPerSecond/1048576.0)
                else "%.0f KB/s".format(event.bytesPerSecond/1024.0)
            updateNotification("${if(up)"Sending" else "Receiving"} ${event.kind} · ${event.fraction}%",
                "$speed · ${elapsed/60}:${(elapsed%60).toString().padStart(2,'0')}",event.fraction)
        }
    }
    private val changeObserver: (String) -> Unit = { event ->
        if(event=="peer_result") {
            val r=PeerSyncManager.get(this).lastResult
            if(r!=null) updateNotification(if(r.success)"Synced ✓ · ↑${r.sent} ↓${r.received}" else "Sync failed",
                "LAN device sync · ${if(r.success)"Complete" else "Tap to inspect"}",null)
        }
    }
    private fun updateNotification(title:String,detail:String,progress:Int?) {
        val open=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val b=Notification.Builder(this,CHANNEL).setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("ClipVault · $title").setContentText(detail)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
        if(progress!=null)b.setProgress(100,progress,false)
        notificationManager.notify(NOTIFICATION_ID,b.build())
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(
            NotificationChannel(CHANNEL, "ClipVault device sync", NotificationManager.IMPORTANCE_LOW))
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) { stopSelf(); return START_NOT_STICKY }
        val goToApp = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("ClipVault device sync")
            .setContentText("Paired device synchronization active on your local network")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(goToApp).setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(NOTIFICATION_ID, notification)
        ClipVaultEvents.listenTransfer(transferObserver)
        ClipVaultEvents.listenChange(changeObserver)
        try { PeerSyncManager.get(this).start() } catch (_: Exception) { stopSelf() }
        return START_STICKY
    }
    override fun onDestroy() {
        ClipVaultEvents.stopTransfer(transferObserver)
        ClipVaultEvents.stopChange(changeObserver)
        PeerSyncManager.get(this).stop()
        super.onDestroy()
    }
}

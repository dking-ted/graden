package com.graden.editor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock

/** What the import service shows: set by the editor as clips are prepared, read by [ProxyService]. */
object ProxyJob {
    @Volatile var name: String = ""
    /** The notification's heading: what the work is. */
    @Volatile var title: String = "Getting your clips ready"
    @Volatile var percent: Int = 0
    /** When the editor last reported a job, so a service whose editor is gone does not run for ever. */
    @Volatile var beat: Long = 0L
}

/**
 * Keeps Graden running while imported clips are being prepared, so the work goes on with the screen off or another
 * app in front, and shows its progress in a notification. The work itself is done by [ProxyBuilder]; this only holds
 * the process, raises its priority and keeps the CPU awake (the same way [com.graden.editor.export.ExportService] does
 * for export).
 */
class ProxyService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    private var started = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (started) return START_NOT_STICKY
        started = true
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Import", NotificationManager.IMPORTANCE_LOW))
        val n = notification(ProxyJob.percent)
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        runCatching { startForeground(ID, n, type) }.onFailure { runCatching { startForeground(ID, n) } }
        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "graden:import").apply { acquire(2 * 3600_000L) }
        main.post(object : Runnable {
            override fun run() {
                // The editor reports every second or so while it works; silence for minutes means it is gone.
                if (SystemClock.elapsedRealtime() - ProxyJob.beat > 5 * 60_000L) {
                    stopSelf()
                    return
                }
                nm.notify(ID, notification(ProxyJob.percent))
                main.postDelayed(this, 1000)
            }
        })
        return START_NOT_STICKY
    }

    private fun notification(pct: Int): Notification {
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.stat_graden)
            .setContentTitle(ProxyJob.title)
            .setContentText(if (ProxyJob.name.isEmpty()) "Working" else "${ProxyJob.name} · $pct%")
            .setProgress(100, pct.coerceIn(0, 100), false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .build()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        runCatching { wake?.release() }
        running = false
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "import"
        private const val ID = 8
        @Volatile private var running = false

        fun start(context: Context) {
            if (running) return
            // From the background Android may refuse; the work then simply goes on as it did before.
            running = runCatching { context.startForegroundService(Intent(context, ProxyService::class.java)) }.isSuccess
        }

        fun stop(context: Context) {
            if (!running) return
            running = false
            runCatching { context.stopService(Intent(context, ProxyService::class.java)) }
        }
    }
}

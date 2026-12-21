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

/**
 * Keeps Graden running while Cinema analyses a clip, so the work goes on with the screen off or another app in front,
 * and shows its progress in a notification. The work itself is done by cinema/ClipAnalyzer; this only holds the
 * process, raises its priority and keeps the CPU awake (the way [ProxyService] does for import).
 */
class CinemaService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    private var started = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (started) return START_NOT_STICKY
        started = true
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Cinema analysis", NotificationManager.IMPORTANCE_LOW))
        val n = notification()
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        runCatching { startForeground(ID, n, type) }.onFailure { runCatching { startForeground(ID, n) } }
        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "graden:cinema").apply { acquire(3 * 3600_000L) }
        main.post(object : Runnable {
            override fun run() {
                // The analysis reports every frame or so; silence for minutes means it is gone.
                if (SystemClock.elapsedRealtime() - beat > 5 * 60_000L) {
                    stopSelf()
                    return
                }
                nm.notify(ID, notification())
                main.postDelayed(this, 1000)
            }
        })
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val what = text.substringBefore(" \u00b7 ")
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.stat_graden)
            .setContentTitle("Analysing for Cinema focus")
            .setContentText(if (what.isEmpty()) "Working" else "$what \u00b7 $percent%")
            .setProgress(100, percent.coerceIn(0, 100), false)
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
        private const val CHANNEL = "cinema"
        private const val ID = 9
        @Volatile private var running = false
        @Volatile private var percent = 0
        @Volatile private var text = ""
        @Volatile private var beat = 0L

        @JvmStatic
        fun start(context: Context) {
            percent = 0; text = ""; beat = SystemClock.elapsedRealtime()
            if (!running) {
                // From the background Android may refuse; the work then simply goes on as it did before.
                running = runCatching { context.startForegroundService(Intent(context, CinemaService::class.java)) }.isSuccess
            }
            askBatteryOnce(context)
        }

        @JvmStatic
        fun report(p: Int, message: String) { percent = p; text = message; beat = SystemClock.elapsedRealtime() }

        @JvmStatic
        fun stop(context: Context) {
            if (!running) return
            running = false
            runCatching { context.stopService(Intent(context, CinemaService::class.java)) }
        }

        /** Phones that stop background apps need to be told this one may run; Android asks the person, once. */
        private fun askBatteryOnce(context: Context) {
            runCatching {
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                val prefs = context.getSharedPreferences("cinema_service", Context.MODE_PRIVATE)
                if (pm.isIgnoringBatteryOptimizations(context.packageName) || prefs.getBoolean("asked", false)) return
                prefs.edit().putBoolean("asked", true).apply()
                context.startActivity(
                    Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:" + context.packageName))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }
}

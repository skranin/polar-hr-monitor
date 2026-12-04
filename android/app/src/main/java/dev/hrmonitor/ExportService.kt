package dev.hrmonitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log

/**
 * Foreground service that keeps the app alive while an export runs, so a large
 * export continues if the app is left. The work itself is done by [Exporter].
 */
class ExportService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        app = applicationContext
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Export", NotificationManager.IMPORTANCE_LOW)
        )
        try {
            startForeground(ID, build(this, "Preparing…", 0, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            running = true
        } catch (e: Exception) {
            Log.w("ExportService", "Could not start foreground", e)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    /** Android limits how long data-sync services may run; give up cleanly if reached. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Exporter.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "export"
        private const val ID = 2
        private var app: Context? = null

        @Volatile
        private var running = false

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, ExportService::class.java))
        }

        fun stop(ctx: Context) {
            running = false
            ctx.stopService(Intent(ctx, ExportService::class.java))
        }

        fun update(text: String, done: Int, total: Int) {
            val ctx = app ?: return
            if (!running) return
            ctx.getSystemService(NotificationManager::class.java).notify(ID, build(ctx, text, done, total))
        }

        private fun build(ctx: Context, text: String, done: Int, total: Int): Notification {
            val open = PendingIntent.getActivity(
                ctx, 0,
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE,
            )
            return Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_heart)
                .setContentTitle("Exporting records")
                .setContentText(text)
                .setProgress(total, done, total == 0)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .build()
        }
    }
}

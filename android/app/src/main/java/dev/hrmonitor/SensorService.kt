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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Foreground service that keeps the sensor connection, live measurements and any
 * recording running from app start until the app is closed: in the background,
 * with another app open, and with the screen off. Its notification shows the
 * current readings (also on the lock screen) and has an Exit action.
 *
 * Closing: swipe the app away from recents (while not recording), or tap Exit
 * (which also stops and saves a recording in progress).
 */
class SensorService : Service() {
    private var scope: CoroutineScope? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_EXIT) {
            exit()
            return START_NOT_STICKY
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Heart rate monitor", NotificationManager.IMPORTANCE_LOW)
        )
        try {
            startForeground(ID, build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: Exception) {
            Log.w(TAG, "Could not start foreground", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (scope == null) {
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { s ->
                s.launch {
                    var last = ""
                    while (true) {
                        val n = build()
                        val text = n.extras.getCharSequence(Notification.EXTRA_TEXT).toString() +
                            n.extras.getCharSequence(Notification.EXTRA_TITLE)
                        if (text != last) {
                            getSystemService(NotificationManager::class.java).notify(ID, n)
                            last = text
                        }
                        delay(5_000)
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope?.cancel()
        scope = null
        super.onDestroy()
    }

    /** App swiped away from recents: close, unless a recording is running. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (Recorder.active.value == null) {
            Log.i(TAG, "App closed from recents: releasing the sensor")
            HeartRateMonitor.stop()
            stopSelf()
        }
    }

    private fun exit() {
        Log.i(TAG, "Exit from notification")
        Recorder.stop(this) // saves a recording in progress
        HeartRateMonitor.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun build(): Notification {
        val rec = Recorder.active.value
        val hr = HeartRateMonitor.latest.value?.bpm
        val battery = HeartRateMonitor.battery.value
        val breathing = (LiveBreathing.reading.value as? LiveBreathing.Reading.Rate)?.perMin?.roundToInt()
        val title = if (rec != null) {
            "● Recording  ${formatDuration((System.currentTimeMillis() - rec.startMs) / 1000)}"
        } else "Heart rate monitor"
        val text = listOfNotNull(
            hr?.let { "$it bpm" } ?: "No heart rate",
            breathing?.let { "$it breaths/min" },
            battery?.let { "battery $it%" },
        ).joinToString("  ·  ")
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_heart)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(
                    null,
                    if (rec != null) "Stop recording & exit" else "Exit",
                    PendingIntent.getService(
                        this, 1,
                        Intent(this, SensorService::class.java).setAction(ACTION_EXIT),
                        PendingIntent.FLAG_IMMUTABLE,
                    ),
                ).build()
            )
            .build()
    }

    companion object {
        private const val TAG = "SensorService"
        private const val CHANNEL = "sensor"
        private const val ID = 1
        private const val ACTION_EXIT = "dev.hrmonitor.EXIT"

        /** Set by MainActivity: true while it is on screen. */
        @Volatile
        var appVisible = false

        fun start(ctx: Context) {
            try {
                ctx.startForegroundService(Intent(ctx, SensorService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Could not start service", e)
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, SensorService::class.java))
        }
    }
}

package dev.hrmonitor

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Closes the app completely: saves a recording in progress, finishes the sensor's backup,
 * disconnects from the strap, stops the background service and ends the process, so nothing
 * keeps running in the background.
 */
object AppExit {
    private const val TAG = "AppExit"

    /** What exit is doing right now, for a progress note; null while not exiting. */
    private val _step = MutableStateFlow<String?>(null)
    val step = _step.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun exit(ctx: Context) {
        if (_step.value != null) return
        val app = ctx.applicationContext
        _step.value = "Saving recording…"
        scope.launch {
            Recorder.stop(app)?.join()
            // Download the strap's copy (fills any last gap, stops its internal recording).
            // If the strap is out of range this is skipped and done at its next connection.
            _step.value = "Finishing sensor backup…"
            withContext(Dispatchers.IO) { withTimeoutOrNull(60_000) { StrapBackup.finish() } }
            _step.value = "Closing…"
            HeartRateMonitor.stop()
            SensorService.stop(app)
            delay(600) // let the Bluetooth disconnect go out
            Log.i(TAG, "Exiting")
            app.getSystemService(ActivityManager::class.java).appTasks.forEach { it.finishAndRemoveTask() }
            Process.killProcess(Process.myPid())
        }
    }
}

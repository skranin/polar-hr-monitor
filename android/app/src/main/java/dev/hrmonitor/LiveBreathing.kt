package dev.hrmonitor

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Live breathing rate from the accelerometer stream, re-estimated every 5 s. */
object LiveBreathing {
    sealed interface Reading {
        /** No accelerometer data (not connected, or sensor without motion data). */
        data object Unavailable : Reading
        data class Measuring(val seconds: Int, val needed: Int) : Reading
        data class Rate(val perMin: Float) : Reading
        data object Moving : Reading
        data object Unclear : Reading
    }

    private const val RATE = PmdParser.ACC_RATE_HZ

    private val _reading = MutableStateFlow<Reading>(Reading.Unavailable)
    val reading = _reading.asStateFlow()

    private val tracker = Breathing.Tracker(RATE, stepSec = 5)
    private var started = false
    private var baseMs = 0L // time origin, so float seconds stay precise

    fun start() {
        if (started) return
        started = true
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            launch {
                // Drop stale data when the sensor disconnects.
                HeartRateMonitor.status.collect {
                    if (it != HeartRateMonitor.Status.Connected) synchronized(tracker) {
                        tracker.reset()
                        _reading.value = Reading.Unavailable
                    }
                }
            }
            HeartRateMonitor.acc.collect { onFrame(it) }
        }
    }

    private fun onFrame(f: PmdParser.AccFrame) = synchronized(tracker) {
        val n = f.x.size
        if (baseMs == 0L) baseMs = f.receivedMs
        var latest: Breathing.Tracker.Window? = null
        for (i in 0 until n) {
            // Phone-clock seconds; samples are 1/25 s apart, the last one just arrived.
            val t = (f.receivedMs - baseMs - (n - 1 - i) * 1000L / RATE) / 1000f
            tracker.add(t, f.x[i], f.y[i], f.z[i])?.let { latest = it }
        }
        val w = latest
        if (w != null) {
            _reading.value = when (val r = w.result) {
                is Breathing.WindowResult.Rate -> Reading.Rate(r.perMin)
                Breathing.WindowResult.Moving -> Reading.Moving
                Breathing.WindowResult.Unclear -> Reading.Unclear
            }
        } else if (tracker.bufferedSec < tracker.minSec) {
            _reading.value = Reading.Measuring(tracker.bufferedSec, tracker.minSec)
        }
    }
}

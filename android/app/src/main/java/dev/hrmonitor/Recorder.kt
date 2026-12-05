package dev.hrmonitor

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.BufferedWriter
import java.io.File
import java.time.ZoneId
import kotlin.math.abs

/**
 * Records heart rate, and optionally ECG and accelerometer, between start() and stop().
 * Data is flushed to disk as it arrives, so a crash loses at most a second or so.
 */
object Recorder {
    data class Active(val meta: RecordMeta, val dir: File, val ecg: Boolean, val acc: Boolean) {
        val startMs get() = meta.startMs
    }

    data class Counts(val hr: Int = 0, val ecg: Int = 0, val acc: Int = 0)

    private const val LIVE_HR_SEC = 30 * 60 // live graph shows the last 30 minutes

    // One thread for all file work keeps writes and closing in order.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private var job: Job? = null

    private val _active = MutableStateFlow<Active?>(null)
    val active = _active.asStateFlow()

    /** Last 30 minutes of heart rate of the recording in progress, for the live graph. */
    private val _points = MutableStateFlow<List<HrPoint>>(emptyList())
    val points = _points.asStateFlow()

    private val _counts = MutableStateFlow(Counts())
    val counts = _counts.asStateFlow()

    fun start(ctx: Context) {
        if (_active.value != null) return
        val app = ctx.applicationContext
        val startMs = System.currentTimeMillis()
        val dir = RecordStore.newRecordDir(app, startMs)
        val meta = RecordMeta(startMs, endMs = null, ZoneId.systemDefault(), HeartRateMonitor.deviceName.value)
        RecordStore.writeMeta(dir, meta)
        // ECG and motion are always recorded (if the sensor offers them).
        val rec = Active(meta, dir, ecg = true, acc = true)
        _points.value = emptyList()
        _counts.value = Counts()
        _active.value = rec
        SensorService.start(app) // keeps recording with the screen off
        HeartRateMonitor.setStreams(rec.ecg, rec.acc)

        job = scope.launch {
            val hrOut = writer(File(dir, RecordStore.HR_FILE), RecordStore.HR_HEADER)
            val ecgOut = if (rec.ecg) writer(File(dir, RecordStore.ECG_FILE), RecordStore.ECG_HEADER) else null
            val accOut = if (rec.acc) writer(File(dir, RecordStore.ACC_FILE), RecordStore.ACC_HEADER) else null
            val breathOut = if (rec.acc) writer(File(dir, RecordStore.BREATHING_FILE), RecordStore.BREATHING_HEADER) else null
            try {
                coroutineScope {
                    launch {
                        HeartRateMonitor.samples.collect { s ->
                            hrOut.write(RecordStore.formatHrLine(s, startMs, meta.zone))
                            hrOut.newLine()
                            hrOut.flush()
                            val p = HrPoint((s.timeMs - startMs) / 1000f, s.bpm)
                            var pts = _points.value + p
                            if (pts.first().tSec < p.tSec - LIVE_HR_SEC) pts = pts.filter { it.tSec >= p.tSec - LIVE_HR_SEC }
                            _points.value = pts
                            _counts.update { it.copy(hr = it.hr + 1) }
                        }
                    }
                    if (ecgOut != null) launch {
                        val clock = StreamClock(startMs, PmdParser.ECG_RATE_HZ)
                        HeartRateMonitor.ecg.collect { f ->
                            val times = clock.sampleTimesNs(f.sensorTsNs, f.receivedMs, f.samplesUv.size)
                            for (i in times.indices) {
                                ecgOut.write(RecordStore.seconds(times[i]))
                                ecgOut.write(",")
                                ecgOut.write(f.samplesUv[i].toString())
                                ecgOut.newLine()
                            }
                            ecgOut.flush()
                            _counts.update { it.copy(ecg = it.ecg + f.samplesUv.size) }
                        }
                    }
                    if (accOut != null) launch {
                        val clock = StreamClock(startMs, PmdParser.ACC_RATE_HZ)
                        // Breathing is estimated as we go and saved every 30 s.
                        val tracker = Breathing.Tracker(PmdParser.ACC_RATE_HZ, stepSec = 30)
                        HeartRateMonitor.acc.collect { f ->
                            val times = clock.sampleTimesNs(f.sensorTsNs, f.receivedMs, f.x.size)
                            for (i in times.indices) {
                                accOut.write("${RecordStore.seconds(times[i])},${f.x[i]},${f.y[i]},${f.z[i]}")
                                accOut.newLine()
                                tracker.add((times[i] / 1_000_000L) / 1000f, f.x[i], f.y[i], f.z[i])?.let { w ->
                                    breathOut!!.write(RecordStore.formatBreathingLine(w))
                                    breathOut.newLine()
                                    breathOut.flush()
                                }
                            }
                            accOut.flush()
                            _counts.update { it.copy(acc = it.acc + f.x.size) }
                        }
                    }
                }
            } finally {
                hrOut.close()
                ecgOut?.close()
                accOut?.close()
                breathOut?.close()
            }
        }
    }

    /** Adds beats recovered from the sensor's memory to the live graph. */
    fun addFilled(dir: File, beats: List<Beat>) {
        if (_active.value?.dir != dir || beats.isEmpty()) return
        val added = beats.map { HrPoint(it.tSec, Math.round(60_000f / it.rrMs)) }
        _points.update { pts -> (pts + added).sortedBy { it.tSec } }
    }

    fun notifyMaxHr(ctx: Context, maxHr: Int) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            android.widget.Toast.makeText(
                ctx.applicationContext, "New max heart rate: $maxHr bpm. Zones updated.", android.widget.Toast.LENGTH_LONG,
            ).show()
        }
    }

    /** Stops and saves the recording. The returned job finishes once it is saved. */
    fun stop(ctx: Context): Job? {
        val current = _active.value ?: return null
        val j = job
        job = null
        HeartRateMonitor.setStreams(ecg = false, acc = true) // keep motion for live breathing
        return scope.launch {
            j?.cancelAndJoin()
            if (_points.value.isEmpty()) {
                current.dir.deleteRecursively() // nothing recorded
            } else {
                val meta = current.meta.copy(endMs = System.currentTimeMillis())
                RecordStore.writeMeta(current.dir, meta)
                RecordStore.mergeFilled(current.dir) // beats recovered during the recording
                HrZones.updateMaxFrom(current.dir)?.let { notifyMaxHr(ctx, it) }
                Summaries.get(current.dir, meta) // analyze now, so the list opens instantly
            }
            _active.value = null
            RecordStore.changed()
        }
    }

    private fun writer(f: File, header: String): BufferedWriter =
        f.bufferedWriter().also {
            it.write(header)
            it.newLine()
            it.flush()
        }
}

/**
 * Converts sensor timestamps into "nanoseconds since the recording started".
 * The sensor's clock gives precise spacing between samples; it is anchored to
 * the phone's clock at the first frame, and re-anchored if they drift apart
 * by more than 2 s (e.g. the sensor restarted).
 */
class StreamClock(private val startMs: Long, rateHz: Int) {
    private val periodNs = 1_000_000_000.0 / rateHz
    private var offsetNs: Long? = null

    fun sampleTimesNs(lastSampleSensorNs: Long, receivedMs: Long, count: Int): LongArray {
        val hostNs = (receivedMs - startMs) * 1_000_000
        var off = offsetNs
        if (off == null || abs(lastSampleSensorNs + off - hostNs) > 2_000_000_000L) {
            off = hostNs - lastSampleSensorNs
            offsetNs = off
        }
        val last = lastSampleSensorNs + off
        return LongArray(count) { last - ((count - 1 - it) * periodNs).toLong() }
    }
}

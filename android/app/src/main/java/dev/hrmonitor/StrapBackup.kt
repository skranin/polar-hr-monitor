package dev.hrmonitor

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.time.ZoneId

/**
 * Keeps a backup of the beats in the sensor's own memory while recording, so the record has
 * no gaps in heart rate and HRV when the phone is out of range (or the app is killed).
 *
 *  - Recording starts: the H10 is told to record RR intervals internally as well.
 *  - The sensor comes back after a dropout: after 30 s of fresh live data (needed to line the
 *    backup up), the backup is stopped, downloaded, its beats fill the gap, and a new backup is
 *    started. The record itself stays one record.
 *  - Recording stops: a last download fills any remaining gap. If the sensor is out of reach
 *    then, this happens the next time it connects.
 *
 * The H10 keeps one internal recording of up to ~20 h of RR intervals; restarting it at each
 * download (and every [MAX_SEGMENT_MS] anyway) keeps it from filling up on long recordings.
 * Raw ECG and motion can't be stored on the sensor, so those keep their gaps.
 */
object StrapBackup {
    private const val TAG = "StrapBackup"
    private const val EXERCISE_ID = "HRMBAK"
    private const val SAMPLES_PATH = "/$EXERCISE_ID/SAMPLES.BPB"
    private const val ANCHOR_WAIT_MS = 30_000L
    private const val MAX_SEGMENT_MS = 12 * 3600_000L

    sealed interface State {
        data object Off : State
        data object Unsupported : State
        data object On : State
        data class Busy(val what: String) : State
        data class Error(val message: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Off)
    val state = _state.asStateFlow()

    /** Beats added by the last download, for a short note in the UI. */
    private val _lastFilled = MutableStateFlow(0)
    val lastFilled = _lastFilled.asStateFlow()

    private lateinit var sp: SharedPreferences
    private lateinit var appCtx: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private var started = false

    /** The backup running on the sensor: which record it belongs to and when it started. */
    private data class Segment(val recDir: String, val recStartMs: Long, val zone: String, val segStartMs: Long)

    private var segment: Segment?
        get() {
            val dir = sp.getString("rec_dir", null) ?: return null
            return Segment(dir, sp.getLong("rec_start", 0), sp.getString("zone", "UTC")!!, sp.getLong("seg_start", 0))
        }
        set(v) {
            sp.edit().apply {
                if (v == null) clear() else {
                    putString("rec_dir", v.recDir)
                    putLong("rec_start", v.recStartMs)
                    putString("zone", v.zone)
                    putLong("seg_start", v.segStartMs)
                }
            }.commit()
        }

    fun start(ctx: Context) {
        if (started) return
        started = true
        appCtx = ctx.applicationContext
        sp = appCtx.getSharedPreferences("strap_backup", Context.MODE_PRIVATE)
        scope.launch {
            combine(HeartRateMonitor.psftpReady, Recorder.active) { ready, active -> ready to active?.dir?.path }
                .distinctUntilChanged()
                .collectLatest { (ready, activeDir) ->
                    try {
                        onChange(ready, activeDir)
                    } catch (e: CancellationException) {
                        throw e // things changed again: the next step takes over
                    } catch (e: Exception) {
                        Log.w(TAG, "Backup step failed", e)
                        _state.value = State.Error(e.message ?: e.toString())
                    }
                }
        }
    }

    /**
     * Runs whenever the sensor link or the recording changes. collectLatest cancels a waiting
     * step (e.g. the 30 s wait) if things change again in the meantime.
     */
    private suspend fun onChange(ready: Boolean, activeDir: String?) {
        if (!ready) {
            if (activeDir == null && segment == null) _state.value = State.Off
            return // out of range: the sensor keeps recording on its own
        }
        val seg = segment
        when {
            // Sensor back while recording, with a backup running: fill the gap, restart.
            seg != null && seg.recDir == activeDir -> {
                if (!hasGap(seg)) {
                    _state.value = State.On
                    keepSegmentFresh(seg)
                    return
                }
                _state.value = State.Busy("waiting for live data")
                delay(ANCHOR_WAIT_MS)
                lock.withLock { if (segment == seg) sync(seg, restartFor = seg) }
                segment?.let { keepSegmentFresh(it) }
            }
            // A backup from a record that has ended: finish it.
            seg != null -> {
                lock.withLock { if (segment == seg) sync(seg, restartFor = null) }
                if (activeDir != null) startFor(activeDir)
            }
            // Recording, no backup yet.
            activeDir != null -> startFor(activeDir)
            else -> _state.value = State.Off
        }
    }

    /** Restarts the sensor's backup now and then, so long recordings don't fill its memory. */
    private suspend fun keepSegmentFresh(seg: Segment) {
        val due = seg.segStartMs + MAX_SEGMENT_MS - System.currentTimeMillis()
        if (due > 0) delay(due)
        lock.withLock { if (segment == seg) sync(seg, restartFor = seg) }
        segment?.let { keepSegmentFresh(it) }
    }

    /**
     * For exiting the app (recording already stopped): downloads and ends the sensor's backup
     * now if the sensor is connected. Otherwise it stays pending for the next connection.
     */
    suspend fun finish() {
        if (!started || !HeartRateMonitor.psftpReady.value) return
        lock.withLock {
            val seg = segment ?: return
            if (Recorder.active.value?.dir?.path == seg.recDir) return // still recording
            sync(seg, restartFor = null)
        }
    }

    private suspend fun startFor(activeDir: String) {
        val rec = Recorder.active.value?.takeIf { it.dir.path == activeDir } ?: return
        lock.withLock { startSegment(Segment(activeDir, rec.startMs, rec.meta.zone.id, 0)) }
        segment?.let { keepSegmentFresh(it) }
    }

    /** Starts the sensor's internal RR recording for [seg]'s record. */
    private suspend fun startSegment(seg: Segment) = withContext(NonCancellable) { startSegmentNow(seg) }

    private suspend fun startSegmentNow(seg: Segment) {
        _state.value = State.Busy("starting")
        // Clear whatever the sensor holds (an old backup, or a recording by another app).
        val (on, _) = try {
            Psftp.parseRecordingStatus(HeartRateMonitor.psftp(Psftp.query(Psftp.QUERY_RECORDING_STATUS, null)))
        } catch (e: Psftp.Error) {
            if (e.code == Psftp.ERR_NOT_IMPLEMENTED) {
                _state.value = State.Unsupported
                return
            }
            throw e
        }
        if (on) HeartRateMonitor.psftp(Psftp.query(Psftp.QUERY_STOP_RECORDING, null))
        removeSamples()
        HeartRateMonitor.psftp(
            Psftp.query(Psftp.QUERY_START_RECORDING, Psftp.startRecordingParams(EXERCISE_ID, rrIntervals = true))
        )
        segment = seg.copy(segStartMs = System.currentTimeMillis())
        _state.value = State.On
        Log.i(TAG, "Sensor backup started for ${seg.recDir}")
    }

    /**
     * Stops the sensor's backup, downloads it and fills the record's gaps. Then starts a new
     * backup if [restartFor] is given (still recording), else forgets the segment.
     */
    private suspend fun sync(seg: Segment, restartFor: Segment?) = withContext(NonCancellable) {
        // Not cancellable: the backup is only deleted on the sensor after its beats are saved.
        _state.value = State.Busy("downloading from sensor")
        try {
            HeartRateMonitor.psftp(Psftp.query(Psftp.QUERY_STOP_RECORDING, null))
        } catch (e: Psftp.Error) {
            Log.w(TAG, "Stop: ${e.message}") // e.g. not recording any more
        }
        val rr = try {
            Psftp.parseSamples(HeartRateMonitor.psftp(Psftp.request(Psftp.operation(Psftp.GET, SAMPLES_PATH)), 120_000)).first
        } catch (e: Psftp.Error) {
            if (e.code != Psftp.ERR_NO_SUCH_FILE) throw e
            IntArray(0)
        }
        val added = fillRecord(seg, rr)
        _lastFilled.value = added
        Log.i(TAG, "Downloaded ${rr.size} beats from sensor, filled $added")

        removeSamples()
        if (restartFor != null) startSegment(restartFor) else {
            segment = null
            _state.value = State.Off
        }
    }

    private suspend fun removeSamples() {
        for (path in listOf(SAMPLES_PATH, "/$EXERCISE_ID/")) {
            try {
                HeartRateMonitor.psftp(Psftp.request(Psftp.operation(Psftp.REMOVE, path)))
            } catch (e: Psftp.Error) {
                if (e.code != Psftp.ERR_NO_SUCH_FILE) Log.w(TAG, "Remove $path: ${e.message}")
            }
        }
    }

    /** Adds the backup's beats where the record has gaps. Returns how many were added. */
    private fun fillRecord(seg: Segment, rr: IntArray): Int {
        val dir = File(seg.recDir)
        if (!dir.exists() || rr.isEmpty()) return 0
        val zone = ZoneId.of(seg.zone)
        // Live beats plus anything filled earlier in this recording.
        val live = (RecordStore.loadHr(File(dir, RecordStore.HR_FILE)).beats +
            RecordStore.loadHr(File(dir, RecordStore.HR_FILLED_FILE)).beats).sortedBy { it.tSec }
        val beats = GapFill.fill(live, rr, (seg.segStartMs - seg.recStartMs) / 1000f)
        if (beats.isEmpty()) return 0

        val filled = File(dir, RecordStore.HR_FILLED_FILE)
        val newFile = !filled.exists()
        filled.appendText(buildString {
            if (newFile) append(RecordStore.HR_HEADER).append('\n')
            for (line in RecordStore.filledHrLines(beats, seg.recStartMs, zone)) append(line).append('\n')
        })
        if (Recorder.active.value?.dir == dir) {
            Recorder.addFilled(dir, beats) // still recording: merged into hr.csv at Stop
        } else {
            RecordStore.mergeFilled(dir)
            RecordStore.changed()
            HrZones.updateMaxFrom(dir)?.let { Recorder.notifyMaxHr(appCtx, it) }
        }
        return beats.size
    }

    /** True if live data stopped for a while since the backup started. */
    private fun hasGap(seg: Segment): Boolean {
        val live = RecordStore.loadHr(File(seg.recDir, RecordStore.HR_FILE)).beats
        return GapFill.gapStarts(live, (seg.segStartMs - seg.recStartMs) / 1000f).isNotEmpty() ||
            // The app may have been restarted: no live data at all since the backup began.
            (live.lastOrNull()?.tSec ?: 0f) < (System.currentTimeMillis() - seg.recStartMs) / 1000f - GapFill.MIN_GAP_SEC
    }
}

package dev.hrmonitor

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class HrPoint(val tSec: Float, val bpm: Int)

/** When and with what a recording was made. Stored as meta.json in the record folder. */
data class RecordMeta(
    val startMs: Long,
    /** Null while recording, or if the app was killed before Stop. */
    val endMs: Long?,
    /** Time zone the recording was made in, so times stay correct after travelling. */
    val zone: ZoneId,
    val device: String?,
    /** What was done during the recording; see [Activity]. */
    val activity: Activity = Activity.Generic,
)

/** Kind of session, chosen by the user from the record list. [key] is what's stored. */
enum class Activity(val key: String, val label: String) {
    Generic("generic", "General"),
    Run("run", "Running"),
    Wrestle("wrestle", "Wrestling"),
    Yoga("yoga", "Yoga"),
    Weights("weights", "Weight lifting");

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: Generic
    }
}

class RecordInfo(val dir: File, val id: String, val meta: RecordMeta, val summary: RecordSummary) {
    val startMs get() = meta.startMs
    val endMs get() = meta.endMs ?: (meta.startMs + summary.durationSec * 1000)
    val zone get() = meta.zone
    val name get() = formatDateTime(startMs, zone)
    val startDate: LocalDate get() = Instant.ofEpochMilli(startMs).atZone(zone).toLocalDate()
    val hasEcg get() = summary.hasEcg
    val hasAcc get() = summary.hasAcc
    val hrFile get() = File(dir, RecordStore.HR_FILE)
    val ecgFile get() = File(dir, RecordStore.ECG_FILE)
    val accFile get() = File(dir, RecordStore.ACC_FILE)
    val breathingFile get() = File(dir, RecordStore.BREATHING_FILE)
}

class HrData(val points: List<HrPoint>, val beats: List<Beat>)

class AccData(val t: FloatArray, val x: IntArray, val y: IntArray, val z: IntArray)

/**
 * Saved recordings in the app's private storage, one folder per recording named
 * after its start time (rec_2026-12-03_18-42-10/) holding:
 *   meta.json     start/end time (epoch ms), time zone, sensor name
 *   hr.csv        heart rate and RR intervals, one row per sensor reading
 *   ecg.csv       raw ECG, 130 samples per second (optional)
 *   acc.csv       accelerometer, 25 samples per second (optional)
 *   breathing.csv breathing rate every 30 s, written during the recording
 *   summary.json  cached analysis (see [Summaries]), rebuilt when missing
 * Times inside the CSV files are seconds since the start ("elapsed_s");
 * absolute time = start + elapsed. Exports add absolute timestamps to every row.
 */
object RecordStore {
    const val HR_FILE = "hr.csv"
    /** Beats recovered from the sensor's memory while recording; merged into hr.csv at the end. */
    const val HR_FILLED_FILE = "hr_filled.csv"
    const val ECG_FILE = "ecg.csv"
    const val ACC_FILE = "acc.csv"
    const val BREATHING_FILE = "breathing.csv"
    const val BREATHING_HEADER = "elapsed_s,breaths_per_min,status"
    const val META_FILE = "meta.json"
    const val HR_HEADER = "time,elapsed_s,bpm,rr_ms,contact"
    const val ECG_HEADER = "elapsed_s,ecg_uv"
    const val ACC_HEADER = "elapsed_s,x_mg,y_mg,z_mg"

    private const val DIR_PREFIX = "rec_"
    private const val LEGACY_PREFIX = "hr_"
    private val idFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss", Locale.US)

    /** Bumped whenever records are added or removed, so the list can reload. */
    private val _version = MutableStateFlow(0)
    val version = _version.asStateFlow()

    fun changed() = _version.update { it + 1 }

    private fun root(ctx: Context) = File(ctx.filesDir, "records").apply { mkdirs() }

    fun newRecordDir(ctx: Context, startMs: Long) = File(
        root(ctx),
        DIR_PREFIX + idFormat.format(Instant.ofEpochMilli(startMs).atZone(ZoneId.systemDefault())),
    ).apply { mkdirs() }

    fun formatHrLine(s: HrSample, startMs: Long, zone: ZoneId): String =
        "${isoTime(s.timeMs, zone)},${seconds((s.timeMs - startMs) * 1_000_000)}," +
            "${s.bpm},${s.rrMs.joinToString(";")},${s.contact ?: ""}"

    /** Nanoseconds as seconds with 3 decimals, e.g. 12.345 */
    fun seconds(ns: Long) = String.format(Locale.US, "%.3f", ns / 1e9)

    /** One breathing window: status is ok, moving (body movement) or unclear (no clear rhythm). */
    fun formatBreathingLine(w: Breathing.Tracker.Window): String {
        val t = String.format(Locale.US, "%.1f", w.tCenter)
        return when (val r = w.result) {
            is Breathing.WindowResult.Rate -> "$t,${String.format(Locale.US, "%.1f", r.perMin)},ok"
            Breathing.WindowResult.Moving -> "$t,,moving"
            Breathing.WindowResult.Unclear -> "$t,,unclear"
        }
    }

    // ---- Metadata ----

    fun writeMeta(dir: File, meta: RecordMeta) {
        val json = JSONObject()
            .put("start_epoch_ms", meta.startMs)
            .put("start_time", isoTime(meta.startMs, meta.zone))
            .put("timezone", meta.zone.id)
            .put("device", meta.device ?: JSONObject.NULL)
            .put("activity", meta.activity.key)
        if (meta.endMs != null) {
            json.put("end_epoch_ms", meta.endMs).put("end_time", isoTime(meta.endMs, meta.zone))
        }
        File(dir, META_FILE).writeText(json.toString(2))
    }

    private fun readMeta(dir: File): RecordMeta? {
        val f = File(dir, META_FILE)
        if (f.exists()) {
            try {
                val j = JSONObject(f.readText())
                return RecordMeta(
                    startMs = j.getLong("start_epoch_ms"),
                    endMs = if (j.has("end_epoch_ms")) j.getLong("end_epoch_ms") else null,
                    zone = ZoneId.of(j.optString("timezone", ZoneId.systemDefault().id)),
                    device = if (j.isNull("device")) null else j.optString("device"),
                    activity = Activity.of(j.optString("activity")),
                )
            } catch (_: Exception) {
                // fall through to the folder name
            }
        }
        // Records from before meta.json existed: the folder name is the local start time.
        return try {
            val zone = ZoneId.systemDefault()
            val start = LocalDateTime.parse(dir.name.removePrefix(DIR_PREFIX), idFormat)
            RecordMeta(start.atZone(zone).toInstant().toEpochMilli(), null, zone, null)
        } catch (_: Exception) {
            null
        }
    }

    /** Changes a finished record's activity (rewrites its meta.json). */
    fun setActivity(rec: RecordInfo, activity: Activity): RecordInfo {
        val meta = rec.meta.copy(activity = activity)
        writeMeta(rec.dir, meta)
        changed() // reload the list, so it doesn't show the old choice
        return RecordInfo(rec.dir, rec.id, meta, rec.summary)
    }

    // ---- Listing ----

    /** All finished recordings, newest first. May analyze new records: call off the main thread. */
    fun list(ctx: Context): List<RecordInfo> {
        val root = root(ctx)
        migrateLegacy(root)
        val recording = Recorder.active.value?.dir
        return root.listFiles { f -> f.isDirectory && f.name.startsWith(DIR_PREFIX) }
            .orEmpty()
            .filter { it != recording }
            .mapNotNull { dir ->
                val meta = readMeta(dir) ?: return@mapNotNull null
                RecordInfo(dir, dir.name.removePrefix(DIR_PREFIX), meta, Summaries.get(dir, meta))
            }
            .sortedByDescending { it.startMs }
    }

    /** The first version saved each recording as a single hr_<id>.csv file. */
    private fun migrateLegacy(root: File) {
        root.listFiles { f -> f.isFile && f.name.startsWith(LEGACY_PREFIX) && f.name.endsWith(".csv") }
            ?.forEach { f ->
                val dir = File(root, DIR_PREFIX + f.name.removePrefix(LEGACY_PREFIX).removeSuffix(".csv"))
                dir.mkdirs()
                f.renameTo(File(dir, HR_FILE))
            }
    }

    /** True if the file has at least one row after the header. */
    fun hasData(f: File) = f.exists() && f.length() > 40

    // ---- Loading ----

    inline fun File.forEachDataLine(block: (String) -> Unit) {
        bufferedReader(bufferSize = 1 shl 16).use { r ->
            r.readLine() // header
            while (true) block(r.readLine() ?: break)
        }
    }

    fun loadHr(file: File): HrData {
        val points = ArrayList<HrPoint>()
        val beats = ArrayList<Beat>()
        if (!file.exists()) return HrData(points, beats)
        file.forEachDataLine { line ->
            val cols = line.split(',')
            val t = cols.getOrNull(1)?.toFloatOrNull() ?: return@forEachDataLine
            val bpm = cols.getOrNull(2)?.toIntOrNull() ?: return@forEachDataLine
            points += HrPoint(t, bpm)
            // A reading can carry several RR intervals; the last one ends at the reading's time.
            val rr = cols.getOrNull(3).orEmpty().split(';').mapNotNull { it.toIntOrNull() }
            var end = t
            val rowBeats = ArrayList<Beat>(rr.size)
            for (k in rr.indices.reversed()) {
                rowBeats += Beat(end, rr[k])
                end -= rr[k] / 1000f
            }
            beats.addAll(rowBeats.asReversed())
        }
        return HrData(points, beats)
    }

    fun loadAcc(file: File): AccData {
        val t = FloatList()
        val x = IntList()
        val y = IntList()
        val z = IntList()
        file.forEachDataLine { line ->
            val cols = line.split(',')
            if (cols.size < 4) return@forEachDataLine
            t.add(cols[0].toFloatOrNull() ?: return@forEachDataLine)
            x.add(cols[1].toInt())
            y.add(cols[2].toInt())
            z.add(cols[3].toInt())
        }
        return AccData(t.toArray(), x.toArray(), y.toArray(), z.toArray())
    }

    fun loadBreathing(file: File): Breathing.Result {
        val xs = FloatList()
        val ys = FloatList()
        var windows = 0
        file.forEachDataLine { line ->
            val c = line.split(',')
            val t = c.getOrNull(0)?.toFloatOrNull() ?: return@forEachDataLine
            windows++
            val rate = c.getOrNull(1)?.toFloatOrNull()
            if (rate != null) {
                xs.add(t); ys.add(rate)
            }
        }
        val y = ys.toArray()
        return Breathing.Result(
            rate = Series(xs.toArray(), y),
            avgPerMin = if (y.isEmpty()) null else y.average().toFloat(),
            measurable = if (windows == 0) 0f else y.size.toFloat() / windows,
        )
    }

    /** hr.csv rows for beats recovered from the sensor's memory (one row per beat). */
    fun filledHrLines(beats: List<Beat>, startMs: Long, zone: ZoneId): List<String> {
        val out = ArrayList<String>(beats.size)
        for (i in beats.indices) {
            // Heart rate as the average of the last 3 beats, like a sensor would report it.
            val from = maxOf(0, i - 2)
            var sum = 0
            for (k in from..i) sum += beats[k].rrMs
            val bpm = Math.round(60_000f * (i - from + 1) / sum)
            val timeMs = startMs + Math.round(beats[i].tSec * 1000.0)
            out += formatHrLine(HrSample(timeMs, bpm, listOf(beats[i].rrMs), null), startMs, zone)
        }
        return out
    }

    /**
     * Merges hr_filled.csv into hr.csv, in time order, for a finished record. Returns true if
     * anything was merged. hr.csv's change also makes the cached summary recompute.
     */
    fun mergeFilled(dir: File): Boolean {
        val filled = File(dir, HR_FILLED_FILE)
        if (!filled.exists()) return false
        val hr = File(dir, HR_FILE)
        val rows = ArrayList<Pair<Double, String>>()
        for (f in listOf(hr, filled)) {
            if (!f.exists()) continue
            f.forEachDataLine { line ->
                val t = line.split(',').getOrNull(1)?.toDoubleOrNull() ?: return@forEachDataLine
                rows += t to line
            }
        }
        rows.sortBy { it.first }
        val tmp = File(dir, "$HR_FILE.tmp")
        tmp.bufferedWriter().use { w ->
            w.write(HR_HEADER)
            w.newLine()
            for ((_, line) in rows) {
                w.write(line)
                w.newLine()
            }
        }
        if (!tmp.renameTo(hr)) {
            tmp.delete()
            return false
        }
        filled.delete()
        return true
    }

    fun delete(rec: RecordInfo) = delete(listOf(rec))

    /** Deletes records (never the one being recorded). */
    fun delete(recs: Collection<RecordInfo>) {
        val recording = Recorder.active.value?.dir
        for (r in recs) if (r.dir != recording) r.dir.deleteRecursively()
        changed()
    }
}

// ---- Time formatting ----

private val isoFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US)
private val dateTimeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)
private val clockFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
private val clockSecFormat = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

/** ISO 8601 with UTC offset, e.g. 2026-12-03T18:42:10.123+01:00 */
fun isoTime(ms: Long, zone: ZoneId): String = isoFormat.format(Instant.ofEpochMilli(ms).atZone(zone))

fun formatDateTime(ms: Long, zone: ZoneId): String = dateTimeFormat.format(Instant.ofEpochMilli(ms).atZone(zone))

fun formatClock(ms: Long, zone: ZoneId, seconds: Boolean = false): String =
    (if (seconds) clockSecFormat else clockFormat).format(Instant.ofEpochMilli(ms).atZone(zone))

fun formatDuration(totalSec: Long): String {
    val sign = if (totalSec < 0) "-" else ""
    val t = kotlin.math.abs(totalSec)
    val h = t / 3600
    val m = (t % 3600) / 60
    val s = t % 60
    return if (h > 0) String.format(Locale.US, "%s%d:%02d:%02d", sign, h, m, s)
    else String.format(Locale.US, "%s%d:%02d", sign, m, s)
}

/** Growable primitive arrays, to load long recordings without boxing. */
class FloatList {
    private var a = FloatArray(1024)
    var size = 0
        private set

    fun add(v: Float) {
        if (size == a.size) a = a.copyOf(size * 2)
        a[size++] = v
    }

    fun toArray(): FloatArray = a.copyOf(size)
}

class IntList {
    private var a = IntArray(1024)
    var size = 0
        private set

    fun add(v: Int) {
        if (size == a.size) a = a.copyOf(size * 2)
        a[size++] = v
    }

    fun toArray(): IntArray = a.copyOf(size)
}

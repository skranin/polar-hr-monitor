package dev.hrmonitor

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Analysis results of one recording; small enough to keep for a year of records. */
class RecordSummary(
    val durationSec: Long,
    val avg: Int,
    val min: Int,
    val max: Int,
    /** Heart rate downsampled to ~200 points, for the list's mini graph. */
    val preview: Series,
    val hrv: Hrv.Stats?,
    /** RMSSD per window; x = window centre, seconds since start. */
    val rmssd: Series,
    val rmssdWindowMin: Int,
    /** Null if no accelerometer data was recorded. */
    val breathing: Breathing.Result?,
    val hasEcg: Boolean,
    val hasAcc: Boolean,
)

/**
 * Computes [RecordSummary] for a record and caches it as summary.json, so the
 * list and exports don't have to re-read every recording each time.
 */
object Summaries {
    /** Bump when the analysis changes, to recompute all cached summaries. */
    private const val VERSION = 2
    private const val FILE = "summary.json"

    fun get(dir: File, meta: RecordMeta): RecordSummary {
        val cache = File(dir, FILE)
        val hr = File(dir, RecordStore.HR_FILE)
        if (cache.exists() && cache.lastModified() >= hr.lastModified()) {
            try {
                val j = JSONObject(cache.readText())
                if (j.optInt("version") == VERSION) return fromJson(j)
            } catch (e: Exception) {
                Log.w("Summaries", "Bad cache in $dir", e)
            }
        }
        val s = compute(dir, meta)
        try {
            cache.writeText(toJson(s).toString())
        } catch (e: Exception) {
            Log.w("Summaries", "Could not cache summary in $dir", e)
        }
        return s
    }

    private fun compute(dir: File, meta: RecordMeta): RecordSummary {
        val data = RecordStore.loadHr(File(dir, RecordStore.HR_FILE))
        val pts = data.points
        val duration = meta.endMs?.let { (it - meta.startMs) / 1000 } ?: pts.lastOrNull()?.tSec?.toLong() ?: 0
        val valid = Hrv.clean(data.beats)
        val windowSec = if (duration > 3600) 300f else 60f
        val accFile = File(dir, RecordStore.ACC_FILE)
        val hasAcc = RecordStore.hasData(accFile)
        val breathingFile = File(dir, RecordStore.BREATHING_FILE)
        // Older records have motion data but no breathing.csv: create it once, streaming.
        if (hasAcc && !breathingFile.exists()) writeBreathingFromAcc(accFile, breathingFile)
        val breathing = if (hasAcc) RecordStore.loadBreathing(breathingFile) else null
        val stride = ((pts.size + 199) / 200).coerceAtLeast(1)
        val preview = pts.filterIndexed { i, _ -> i % stride == 0 }
        return RecordSummary(
            durationSec = duration,
            avg = if (pts.isEmpty()) 0 else pts.sumOf { it.bpm } / pts.size,
            min = pts.minOfOrNull { it.bpm } ?: 0,
            max = pts.maxOfOrNull { it.bpm } ?: 0,
            preview = Series(
                FloatArray(preview.size) { preview[it].tSec },
                FloatArray(preview.size) { preview[it].bpm.toFloat() },
            ),
            hrv = Hrv.stats(data.beats, valid),
            rmssd = Hrv.rmssdSeries(data.beats, valid, windowSec),
            rmssdWindowMin = (windowSec / 60).toInt(),
            breathing = breathing,
            hasEcg = RecordStore.hasData(File(dir, RecordStore.ECG_FILE)),
            hasAcc = hasAcc,
        )
    }

    private fun writeBreathingFromAcc(acc: File, out: File) {
        val tmp = File(out.path + ".tmp")
        val tracker = Breathing.Tracker(PmdParser.ACC_RATE_HZ, stepSec = 30)
        tmp.bufferedWriter().use { w ->
            w.write(RecordStore.BREATHING_HEADER)
            w.newLine()
            with(RecordStore) {
                acc.forEachDataLine { line ->
                    val c = line.split(',')
                    if (c.size < 4) return@forEachDataLine
                    val t = c[0].toFloatOrNull() ?: return@forEachDataLine
                    tracker.add(t, c[1].toInt(), c[2].toInt(), c[3].toInt())?.let {
                        w.write(RecordStore.formatBreathingLine(it))
                        w.newLine()
                    }
                }
            }
        }
        tmp.renameTo(out)
    }

    // ---- JSON ----

    private fun toJson(s: RecordSummary): JSONObject = JSONObject()
        .put("version", VERSION)
        .put("duration_s", s.durationSec)
        .put("avg", s.avg).put("min", s.min).put("max", s.max)
        .put("preview", s.preview.toJson())
        .put("hrv", s.hrv?.let {
            JSONObject()
                .put("mean_rr", it.meanRrMs).put("sdnn", it.sdnnMs).put("rmssd", it.rmssdMs)
                .put("pnn50", it.pnn50Pct).put("beats", it.beats).put("artifact_pct", it.artifactPct)
        } ?: JSONObject.NULL)
        .put("rmssd", s.rmssd.toJson())
        .put("rmssd_window_min", s.rmssdWindowMin)
        .put("breathing", s.breathing?.let {
            JSONObject()
                .put("rate", it.rate.toJson())
                .put("avg", it.avgPerMin?.toDouble() ?: JSONObject.NULL)
                .put("measurable", it.measurable.toDouble())
        } ?: JSONObject.NULL)
        .put("has_ecg", s.hasEcg)
        .put("has_acc", s.hasAcc)

    private fun fromJson(j: JSONObject) = RecordSummary(
        durationSec = j.getLong("duration_s"),
        avg = j.getInt("avg"),
        min = j.getInt("min"),
        max = j.getInt("max"),
        preview = series(j.getJSONObject("preview")),
        hrv = j.optJSONObject("hrv")?.let {
            Hrv.Stats(
                meanRrMs = it.getInt("mean_rr"), sdnnMs = it.getInt("sdnn"), rmssdMs = it.getInt("rmssd"),
                pnn50Pct = it.getInt("pnn50"), beats = it.getInt("beats"), artifactPct = it.getInt("artifact_pct"),
            )
        },
        rmssd = series(j.getJSONObject("rmssd")),
        rmssdWindowMin = j.getInt("rmssd_window_min"),
        breathing = j.optJSONObject("breathing")?.let {
            Breathing.Result(
                rate = series(it.getJSONObject("rate")),
                avgPerMin = if (it.isNull("avg")) null else it.getDouble("avg").toFloat(),
                measurable = it.getDouble("measurable").toFloat(),
            )
        },
        hasEcg = j.getBoolean("has_ecg"),
        hasAcc = j.getBoolean("has_acc"),
    )

    private fun Series.toJson() = JSONObject()
        .put("x", JSONArray().also { a -> xs.forEach { a.put(it.toDouble()) } })
        .put("y", JSONArray().also { a -> ys.forEach { a.put(it.toDouble()) } })

    private fun series(j: JSONObject): Series {
        val x = j.getJSONArray("x")
        val y = j.getJSONArray("y")
        return Series(
            FloatArray(x.length()) { x.getDouble(it).toFloat() },
            FloatArray(y.length()) { y.getDouble(it).toFloat() },
        )
    }
}

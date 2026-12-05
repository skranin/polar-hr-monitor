package dev.hrmonitor

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream
import java.io.Writer
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToLong

/**
 * Exports records to a file the user picked. Everything is streamed straight into
 * the destination, so exports of any size (a year of recordings) use little memory.
 * Runs in the background with a progress notification ([ExportService]).
 */
object Exporter {
    sealed interface State {
        data object Idle : State
        data class Running(val done: Int, val total: Int, val step: String) : State
        data class Finished(val ok: Boolean, val message: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    /** One ZIP with everything for all [records]: summary, heart rate, HRV, breathing, raw ECG and motion. */
    fun exportZip(ctx: Context, records: List<RecordInfo>, dest: Uri, deleteAfter: Boolean = false) {
        val sorted = records.sortedBy { it.startMs }
        run(
            ctx, dest,
            if (deleteAfter) "Exported ${sorted.size} record(s) and deleted them from the phone"
            else "Exported ${sorted.size} record(s)",
            onSuccess = { if (deleteAfter) RecordStore.delete(sorted) },
        ) { out ->
            writeZip(out, sorted, ecg = true, acc = true)
        }
    }

    /** Stops a running export. */
    fun cancel() {
        job?.cancel()
    }

    /** Clears a finished export's message. */
    fun dismiss() {
        if (_state.value is State.Finished) _state.value = State.Idle
    }

    private fun run(
        ctx: Context, dest: Uri, doneMessage: String,
        onSuccess: () -> Unit = {},
        block: suspend (OutputStream) -> Unit,
    ) {
        if (job?.isActive == true) return
        val app = ctx.applicationContext
        _state.value = State.Running(0, 1, "Starting…")
        ExportService.start(app)
        job = scope.launch {
            val result = try {
                app.contentResolver.openOutputStream(dest)!!.buffered(1 shl 20).use { block(it) }
                // Only after the file is completely written (e.g. delete the exported records).
                onSuccess()
                State.Finished(true, doneMessage)
            } catch (e: CancellationException) {
                State.Finished(false, "Export cancelled")
            } catch (e: Exception) {
                Log.w("Exporter", "Export failed", e)
                State.Finished(false, "Export failed: ${e.message}")
            }
            withContext(NonCancellable) {
                if (!result.ok) {
                    try {
                        DocumentsContract.deleteDocument(app.contentResolver, dest)
                    } catch (_: Exception) {
                        // partial file stays; nothing else to do
                    }
                }
                _state.value = result
                ExportService.stop(app)
                withContext(Dispatchers.Main) { Toast.makeText(app, result.message, Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun progress(done: Int, total: Int, step: String) {
        _state.value = State.Running(done, total, step)
        ExportService.update(step, done, total)
    }

    // ---- ZIP layout ----

    private const val HR_HEADER = "record_id,time,epoch_ms,elapsed_s,bpm,rr_ms,contact\n"

    internal suspend fun writeZip(out: OutputStream, records: List<RecordInfo>, ecg: Boolean, acc: Boolean) {
        val ctx = coroutineContext
        val zip = ZipOutputStream(out)
        val w = zip.writer().buffered(1 shl 16)
        fun entry(name: String, body: () -> Unit) {
            zip.putNextEntry(ZipEntry(name))
            body()
            w.flush()
            zip.closeEntry()
        }

        val ecgRecords = if (ecg) records.filter { it.hasEcg } else emptyList()
        val accRecords = if (acc) records.filter { it.hasAcc } else emptyList()
        val total = records.size + ecgRecords.size + accRecords.size
        var done = 0

        entry("README.txt") { w.write(readme(ecgRecords.isNotEmpty(), accRecords.isNotEmpty())) }
        entry("summary.csv") {
            w.write(
                "record_id,start_time,end_time,start_epoch_ms,end_epoch_ms,duration_s,timezone,device,activity," +
                    "hr_avg,hr_min,hr_max,rmssd_ms,sdnn_ms,pnn50_pct,mean_rr_ms,hrv_beats,hrv_artifact_pct," +
                    "breathing_avg_per_min,breathing_min,breathing_max,breathing_measurable_pct,has_ecg,has_acc\n"
            )
            for (r in records) {
                val s = r.summary
                val b = s.breathing
                val cells = listOf(
                    r.id, isoTime(r.startMs, r.zone), isoTime(r.endMs, r.zone), r.startMs, r.endMs,
                    s.durationSec, r.zone.id, r.meta.device.orEmpty().replace(',', ' '), r.meta.activity.key,
                    s.avg, s.min, s.max,
                    s.hrv?.rmssdMs, s.hrv?.sdnnMs, s.hrv?.pnn50Pct, s.hrv?.meanRrMs, s.hrv?.beats, s.hrv?.artifactPct,
                    b?.avgPerMin?.let { "%.1f".format(Locale.US, it) },
                    b?.rate?.ys?.minOrNull()?.let { "%.1f".format(Locale.US, it) },
                    b?.rate?.ys?.maxOrNull()?.let { "%.1f".format(Locale.US, it) },
                    b?.let { (it.measurable * 100).toInt() },
                    s.hasEcg, s.hasAcc,
                )
                w.write(cells.joinToString(",") { it?.toString() ?: "" })
                w.write("\n")
            }
        }
        entry("hrv.csv") {
            w.write("record_id,time,epoch_ms,window_min,rmssd_ms\n")
            for (r in records) writeSeries(w, r, r.summary.rmssd, "${r.summary.rmssdWindowMin}") { "%.0f".format(Locale.US, it) }
        }
        entry("breathing.csv") {
            w.write("record_id,time,epoch_ms,breaths_per_min,status\n")
            for (r in records) {
                if (!r.breathingFile.exists()) continue
                with(RecordStore) {
                    r.breathingFile.forEachDataLine { line ->
                        val c = line.split(',')
                        val elapsed = c[0].toDoubleOrNull() ?: return@forEachDataLine
                        val epoch = r.startMs + (elapsed * 1000).roundToLong()
                        w.write("${r.id},${isoTime(epoch, r.zone)},$epoch,${c.getOrElse(1) { "" }},${c.getOrElse(2) { "" }}\n")
                    }
                }
            }
        }
        entry("heart_rate.csv") {
            w.write(HR_HEADER)
            for (r in records) {
                progress(done++, total, "Heart rate: ${r.name}")
                writeHrRows(w, r, ctx)
            }
        }
        for (r in ecgRecords) {
            progress(done++, total, "ECG: ${r.name}")
            entry("ecg/ecg_${r.id}.csv") {
                w.write("epoch_ms,elapsed_s,ecg_uv\n")
                copyWithEpoch(r.ecgFile, r.startMs, w, ctx)
            }
        }
        for (r in accRecords) {
            progress(done++, total, "Accelerometer: ${r.name}")
            entry("accelerometer/acc_${r.id}.csv") {
                w.write("epoch_ms,elapsed_s,x_mg,y_mg,z_mg\n")
                copyWithEpoch(r.accFile, r.startMs, w, ctx)
            }
        }
        progress(total, total, "Finishing…")
        w.flush()
        zip.finish()
    }

    private fun writeSeries(w: Writer, r: RecordInfo, s: Series, extra: String?, fmt: (Float) -> String) {
        for (i in 0 until s.size) {
            val epoch = r.startMs + (s.xs[i] * 1000).roundToLong()
            w.write("${r.id},${isoTime(epoch, r.zone)},$epoch,")
            if (extra != null) w.write("$extra,")
            w.write(fmt(s.ys[i]))
            w.write("\n")
        }
    }

    /** Heart rate rows with the time recomputed from the record start, so every row has date, time and offset. */
    private fun writeHrRows(w: Writer, r: RecordInfo, ctx: CoroutineContext) {
        if (!r.hrFile.exists()) return
        var n = 0
        with(RecordStore) {
            r.hrFile.forEachDataLine { line ->
                if (++n % 10_000 == 0) ctx.ensureActive()
                val c = line.split(',')
                val elapsed = c.getOrNull(1)?.toDoubleOrNull() ?: return@forEachDataLine
                val epoch = r.startMs + (elapsed * 1000).roundToLong()
                w.write("${r.id},${isoTime(epoch, r.zone)},$epoch,${c[1]},${c.getOrElse(2) { "" }}," +
                    "${c.getOrElse(3) { "" }},${c.getOrElse(4) { "" }}\n")
            }
        }
    }

    /** Copies "elapsed_s,..." rows, prefixing each with its absolute epoch_ms. */
    private fun copyWithEpoch(file: File, startMs: Long, w: Writer, ctx: CoroutineContext) {
        var n = 0
        with(RecordStore) {
            file.forEachDataLine { line ->
                if (++n % 50_000 == 0) ctx.ensureActive()
                val comma = line.indexOf(',')
                if (comma <= 0) return@forEachDataLine
                val elapsed = line.substring(0, comma).toDoubleOrNull() ?: return@forEachDataLine
                w.write((startMs + (elapsed * 1000).roundToLong()).toString())
                w.write(",")
                w.write(line)
                w.write("\n")
            }
        }
    }

    private fun readme(ecg: Boolean, acc: Boolean) = buildString {
        appendLine("HR Monitor export (Polar H10)")
        appendLine()
        appendLine("Times:")
        appendLine("  time      ISO 8601 local time with UTC offset, e.g. 2026-12-03T18:42:10.123+01:00")
        appendLine("  epoch_ms  milliseconds since 1970-01-01 00:00 UTC")
        appendLine("            (spreadsheet, UTC: =epoch_ms/86400000+DATE(1970,1,1))")
        appendLine("  elapsed_s seconds since the start of that recording")
        appendLine("  record_id start of the recording, local time (yyyy-MM-dd_HH-mm-ss)")
        appendLine()
        appendLine("Files:")
        appendLine("  summary.csv     one row per recording: duration, heart rate, HRV, breathing")
        appendLine("  heart_rate.csv  every heart rate reading (~1 per second); rr_ms = beat-to-beat")
        appendLine("                  intervals in ms (several separated by ';'); contact = skin contact")
        appendLine("  hrv.csv         RMSSD per window (window_min minutes), ms")
        appendLine("  breathing.csv   breathing rate every 30 s (last 60 s of chest movement), breaths/min;")
        appendLine("                  status: ok, moving (body movement), unclear (no clear rhythm)")
        if (ecg) appendLine("  ecg/            raw ECG per recording, 130 samples/s, microvolts")
        if (acc) appendLine("  accelerometer/  raw chest-strap acceleration per recording, 25 samples/s, milli-g")
        appendLine()
        appendLine("HRV: RMSSD = root mean square of successive RR differences; SDNN = standard deviation")
        appendLine("of RR intervals; pNN50 = % of successive differences > 50 ms. Implausible beats are")
        appendLine("excluded (hrv_artifact_pct).")
    }
}

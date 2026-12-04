package dev.hrmonitor

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.time.ZoneId
import java.util.zip.ZipInputStream

class ExporterTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val zone = ZoneId.of("Europe/Berlin")

    // 2026-12-03T22:59:58.500+01:00, so the recording crosses midnight.
    private val startMs = 1_796_335_198_500L

    private fun record(): RecordInfo {
        val dir = tmp.newFolder("rec_2026-12-03_22-59-58")
        dir.resolve(RecordStore.HR_FILE).writeText(
            RecordStore.HR_HEADER + "\n" +
                "2026-12-03T22:59:59.500,1.000,60,1000,true\n" +
                "2026-12-03T23:00:00.500,2.000,61,980;990,true\n"
        )
        dir.resolve(RecordStore.ECG_FILE).writeText(RecordStore.ECG_HEADER + "\n0.992,-120\n1.000,345\n")
        val summary = RecordSummary(
            durationSec = 2, avg = 60, min = 60, max = 61,
            preview = Series.Empty, hrv = null, rmssd = Series.Empty, rmssdWindowMin = 1,
            breathing = null, hasEcg = true, hasAcc = false,
        )
        return RecordInfo(dir, "2026-12-03_22-59-58", RecordMeta(startMs, startMs + 2500, zone, "Polar H10 X"), summary)
    }

    private fun unzip(bytes: ByteArray): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        ZipInputStream(bytes.inputStream()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                out[e.name] = z.readBytes().decodeToString()
            }
        }
        return out
    }

    @Test
    fun zipHasAbsoluteTimesOnEveryRow() = runBlocking {
        val buf = ByteArrayOutputStream()
        Exporter.writeZip(buf, listOf(record()), ecg = true, acc = true)
        val files = unzip(buf.toByteArray())

        assertEquals(
            listOf("README.txt", "summary.csv", "hrv.csv", "breathing.csv", "heart_rate.csv", "ecg/ecg_2026-12-03_22-59-58.csv"),
            files.keys.toList(),
        )

        val hr = files.getValue("heart_rate.csv").lines()
        assertEquals("record_id,time,epoch_ms,elapsed_s,bpm,rr_ms,contact", hr[0])
        assertEquals("2026-12-03_22-59-58,2026-12-03T22:59:59.500+01:00,${startMs + 1000},1.000,60,1000,true", hr[1])
        assertEquals("2026-12-03_22-59-58,2026-12-03T23:00:00.500+01:00,${startMs + 2000},2.000,61,980;990,true", hr[2])

        val ecg = files.getValue("ecg/ecg_2026-12-03_22-59-58.csv").lines()
        assertEquals("epoch_ms,elapsed_s,ecg_uv", ecg[0])
        assertEquals("${startMs + 992},0.992,-120", ecg[1])

        val summary = files.getValue("summary.csv").lines()
        assertTrue(summary[1].startsWith("2026-12-03_22-59-58,2026-12-03T22:59:58.500+01:00,2026-12-03T23:00:01.000+01:00,"))
        assertTrue(summary[1].contains("Europe/Berlin,Polar H10 X,generic,60,60,61"))
    }

    @Test
    fun ecgLeftOutWhenNotAsked() = runBlocking {
        val buf = ByteArrayOutputStream()
        Exporter.writeZip(buf, listOf(record()), ecg = false, acc = false)
        assertTrue(unzip(buf.toByteArray()).keys.none { it.startsWith("ecg/") })
    }
}

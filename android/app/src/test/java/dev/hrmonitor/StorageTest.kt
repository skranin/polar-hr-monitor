package dev.hrmonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Locale
import kotlin.math.PI
import kotlin.math.sin

class StorageTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun breathingFileRoundTrip() {
        val f = tmp.newFile("breathing.csv")
        val windows = listOf(
            Breathing.Tracker.Window(15f, Breathing.WindowResult.Rate(14.25f)),
            Breathing.Tracker.Window(45f, Breathing.WindowResult.Moving),
            Breathing.Tracker.Window(75f, Breathing.WindowResult.Unclear),
            Breathing.Tracker.Window(105f, Breathing.WindowResult.Rate(12f)),
        )
        f.writeText(RecordStore.BREATHING_HEADER + "\n" + windows.joinToString("") { RecordStore.formatBreathingLine(it) + "\n" })
        assertEquals("45.0,,moving", f.readLines()[2])
        val r = RecordStore.loadBreathing(f)
        assertEquals(listOf(15f, 105f), r.rate.xs.toList())
        assertEquals(13.1f, r.avgPerMin!!, 0.1f)
        assertEquals(0.5f, r.measurable)
    }

    @Test
    fun trackerHandlesLongRecordingsAndGaps() {
        // 3 hours of resting breathing at 12/min with a 10-minute sensor gap in the middle.
        val tracker = Breathing.Tracker(25, stepSec = 30)
        val out = ArrayList<Breathing.Tracker.Window>()
        var t = 0.0
        while (t < 3 * 3600) {
            if (t in 5400.0..6000.0) { t += 0.04; continue }
            val b = sin(2 * PI * 0.2 * t)
            tracker.add(t.toFloat(), (-980 + 4 * b).toInt(), (60 + 15 * b).toInt(), (150 + 10 * b).toInt())?.let { out += it }
            t += 0.04
        }
        val r = Breathing.summarize(out)
        assertEquals(12.0, r.avgPerMin!!.toDouble(), 0.5)
        assertTrue(r.measurable > 0.95f)
        // No window spans the gap.
        assertTrue(out.none { it.tCenter in 5400f..6000f })
        assertNull(Breathing.summarize(emptyList()).avgPerMin)
    }
}

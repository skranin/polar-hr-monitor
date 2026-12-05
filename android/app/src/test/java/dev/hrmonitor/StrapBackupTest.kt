package dev.hrmonitor

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class PsftpTest {
    @Test
    fun queryFramesAndReply() {
        val msg = Psftp.query(Psftp.QUERY_START_RECORDING, Psftp.startRecordingParams("HRMBAK"))
        // id 14 with the query bit; then sample_type=16, interval {seconds=1}, id "HRMBAK"
        assertArrayEquals(
            byteArrayOf(14, 0x80.toByte(), 0x08, 16, 0x12, 2, 0x18, 1, 0x1A, 6) + "HRMBAK".toByteArray(),
            msg,
        )
        val frames = Psftp.frames(msg, 8)
        assertEquals(3, frames.size)
        assertEquals(0x06, frames[0][0].toInt())        // first, more, seq 0
        assertEquals(0x17, frames[1][0].toInt())        // next, more, seq 1
        assertEquals(0x23, frames[2][0].toInt())        // next, last, seq 2
        // Payloads put back together give the message.
        assertArrayEquals(msg, frames.flatMap { it.drop(1) }.toByteArray())

        // A reply split in two frames.
        val r = Psftp.Reader()
        assertNull(r.feed(byteArrayOf(0x06, 1, 2)))
        assertArrayEquals(byteArrayOf(1, 2, 3), r.feed(byteArrayOf(0x13, 3)))
        // Empty success, and an error code.
        assertArrayEquals(ByteArray(0), Psftp.Reader().feed(byteArrayOf(0x00, 0, 0)))
        val err = runCatching { Psftp.Reader().feed(byteArrayOf(0x00, 103, 0)) }.exceptionOrNull()
        assertEquals(103, (err as Psftp.Error).code)
    }

    @Test
    fun requestHeaderAndSamples() {
        val op = Psftp.operation(Psftp.GET, "/HRMBAK/SAMPLES.BPB")
        val req = Psftp.request(op)
        assertEquals(op.size, req[0].toInt())
        assertEquals(0, req[1].toInt())

        // PbExerciseSamples { recording_interval{seconds=1}; rr_samples{ rr_intervals=[812, 1203, 640] packed } }
        val rr = Proto.Writer().bytesField(1, byteArrayOf(0xAC.toByte(), 0x06, 0xB3.toByte(), 0x09, 0x80.toByte(), 0x05))
        val samples = Proto.Writer().message(1, Proto.Writer().varint(3, 1)).message(28, rr).bytes()
        assertArrayEquals(intArrayOf(812, 1203, 640), Psftp.parseSamples(samples).first)

        val status = Proto.Writer().varint(1, 1).string(2, "HRMBAK").bytes()
        assertEquals(true to "HRMBAK", Psftp.parseRecordingStatus(status))
    }
}

class GapFillTest {
    /** A realistic, irregular heart rhythm: RR intervals in ms. */
    private fun rhythm(n: Int, seed: Int = 1): IntArray {
        val rnd = Random(seed)
        var base = 800.0
        return IntArray(n) {
            base += rnd.nextDouble(-15.0, 15.0)
            base = base.coerceIn(600.0, 1100.0)
            (base + 40 * kotlin.math.sin(it / 4.0) + rnd.nextInt(-10, 11)).toInt()
        }
    }

    /** Beats with end times, starting at [t0]. */
    private fun beats(rr: IntArray, t0: Double): List<Beat> {
        var t = t0
        return rr.map { t += it / 1000.0; Beat(t.toFloat(), it) }
    }

    @Test
    fun fillsGapExactly() {
        val rr = rhythm(600)
        val all = beats(rr, 5.0)
        // Live lost beats 200..299 (out of range ~80 s).
        val live = all.filterIndexed { i, _ -> i < 200 || i >= 300 }
        // The sensor started its backup at beat 20, its clock about 0.7 s off.
        val segStart = all[19].tSec - 0.7f
        val strap = rr.copyOfRange(20, rr.size)

        val filled = GapFill.fill(live, strap, segStart)
        assertEquals(100, filled.size)
        for (k in 0 until 100) {
            assertEquals(rr[200 + k], filled[k].rrMs)
            assertTrue("beat $k time", abs(filled[k].tSec - all[200 + k].tSec) < 0.02f)
        }
    }

    @Test
    fun understandsUnitsOf1024() {
        val rr = rhythm(400, seed = 7)
        val all = beats(rr, 0.0)
        val live = all.filterIndexed { i, _ -> i < 150 || i >= 190 }
        val strap1024 = IntArray(rr.size) { Math.round(rr[it] * 1.024).toInt() }
        val filled = GapFill.fill(live, strap1024, 0f)
        assertEquals(40, filled.size)
        assertTrue(abs(filled[0].rrMs - rr[150]) <= 1)
    }

    @Test
    fun gapAtTheEndIsFilledToTheEndOfTheBackup() {
        val rr = rhythm(300, seed = 3)
        val all = beats(rr, 0.0)
        val live = all.take(250) // phone out of range when recording stopped
        val filled = GapFill.fill(live, rr, 0f)
        assertEquals(50, filled.size)
        assertTrue(abs(filled.last().tSec - all.last().tSec) < 0.02f)
    }

    @Test
    fun noGapNothingAdded() {
        val rr = rhythm(300, seed = 5)
        assertEquals(0, GapFill.fill(beats(rr, 0.0), rr, 0f).size)
    }

    @Test
    fun unrelatedBackupIsIgnored() {
        val rr = rhythm(300, seed = 11)
        val all = beats(rr, 0.0)
        val live = all.filterIndexed { i, _ -> i < 100 || i >= 150 }
        val other = rhythm(300, seed = 99) // someone else's beats
        assertEquals(0, GapFill.fill(live, other, 0f).size)
    }
}

package dev.hrmonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class PmdParserTest {
    private fun frame(type: Int, ts: Long, frameType: Int, payload: ByteArray): ByteArray {
        val head = ByteArray(10)
        head[0] = type.toByte()
        for (i in 0 until 8) head[1 + i] = (ts ushr (8 * i)).toByte()
        head[9] = frameType.toByte()
        return head + payload
    }

    private fun le(v: Int, n: Int) = ByteArray(n) { (v shr (8 * it)).toByte() }

    @Test
    fun ecgFrame() {
        val samples = intArrayOf(-120, 0, 345, -8388608, 8388607)
        val payload = samples.fold(ByteArray(0)) { acc, s -> acc + le(s, 3) }
        val f = PmdParser.parseData(frame(0, 123456789012L, 0, payload), 5L) as PmdParser.EcgFrame
        assertEquals(123456789012L, f.sensorTsNs)
        assertEquals(samples.toList(), f.samplesUv.toList())
    }

    @Test
    fun accFrame16bit() {
        val payload = le(-1000, 2) + le(20, 2) + le(980, 2) + le(5, 2) + le(-6, 2) + le(7, 2)
        val f = PmdParser.parseData(frame(2, 1L, 1, payload), 5L) as PmdParser.AccFrame
        assertEquals(listOf(-1000, 5), f.x.toList())
        assertEquals(listOf(20, -6), f.y.toList())
        assertEquals(listOf(980, 7), f.z.toList())
    }

    @Test
    fun compressedAndUnknownFramesIgnored() {
        assertNull(PmdParser.parseData(frame(0, 1L, 0x80, ByteArray(6)), 0))
        assertNull(PmdParser.parseData(frame(9, 1L, 0, ByteArray(6)), 0))
    }

    @Test
    fun startEcgMatchesKnownCommand() {
        val expected = listOf(0x02, 0x00, 0x00, 0x01, 0x82, 0x00, 0x01, 0x01, 0x0E, 0x00).map { it.toByte() }
        assertEquals(expected, PmdParser.startCommand(PmdParser.TYPE_ECG).toList())
    }

    @Test
    fun response() {
        val r = PmdParser.parseResponse(byteArrayOf(0xF0.toByte(), 0x02, 0x00, 0x06, 0x00))!!
        assertEquals(2, r.opCode)
        assertTrue(r.alreadyRunning)
    }
}

class StreamClockTest {
    @Test
    fun anchorsToHostAndKeepsSensorSpacing() {
        val clock = StreamClock(startMs = 1_000, rateHz = 130)
        val t = clock.sampleTimesNs(lastSampleSensorNs = 50_000_000_000, receivedMs = 3_000, count = 3)
        assertEquals(2_000_000_000L, t[2])
        assertEquals((2_000_000_000L - 2 * 7_692_307L).toDouble(), t[0].toDouble(), 2.0)
        // Next frame: 73 samples later on the sensor clock, received with some jitter.
        val t2 = clock.sampleTimesNs(50_000_000_000 + 73 * 7_692_308L, 3_600, 73)
        assertEquals(2_000_000_000L + 73 * 7_692_308L, t2[72])
    }
}

class HrvTest {
    @Test
    fun alternatingIntervals() {
        // 1000, 1050, 1000, 1050... -> every successive difference is 50 ms
        val beats = List(100) { Beat(it.toFloat(), if (it % 2 == 0) 1000 else 1050) }
        val valid = Hrv.clean(beats)
        val s = Hrv.stats(beats, valid)!!
        assertEquals(50, s.rmssdMs)
        assertEquals(25, s.sdnnMs)
        assertEquals(1025, s.meanRrMs)
        assertEquals(0, s.pnn50Pct) // differences of exactly 50 are not > 50
        assertEquals(0, s.artifactPct)
    }

    @Test
    fun artifactsExcluded() {
        val rr = MutableList(60) { 800 }
        rr[30] = 1600 // missed beat
        rr[40] = 250 // extra beat
        val beats = rr.mapIndexed { i, v -> Beat(i.toFloat(), v) }
        val valid = Hrv.clean(beats)
        assertTrue(!valid[30] && !valid[40])
        val s = Hrv.stats(beats, valid)!!
        assertEquals(0, s.rmssdMs)
    }
}

class BreathingTest {
    private val rate = 25f

    /** Chest strap at rest: gravity mostly on one axis, small tilt oscillation from breathing. */
    private fun synth(seconds: Int, breathsPerMin: Double, movementMg: Double = 0.0): AccData {
        val n = (seconds * rate).toInt()
        val rnd = Random(1)
        val f = breathsPerMin / 60.0
        val t = FloatArray(n) { it / rate }
        fun noise() = rnd.nextDouble(-3.0, 3.0)
        val x = IntArray(n) {
            val b = sin(2 * PI * f * t[it])
            val run = movementMg * sin(2 * PI * 2.7 * t[it])
            (-980 + 4 * b + run + noise()).toInt()
        }
        val y = IntArray(n) { (60 + 15 * sin(2 * PI * f * t[it]) + noise()).toInt() }
        val z = IntArray(n) {
            val run = movementMg * sin(2 * PI * 2.7 * t[it] + 1)
            (150 + 10 * sin(2 * PI * f * t[it]) + run + noise()).toInt()
        }
        return AccData(t, x, y, z)
    }

    @Test
    fun restingBreathingIsDetected() {
        for (bpm in listOf(8.0, 14.0, 22.0)) {
            val d = synth(300, bpm)
            val r = Breathing.estimate(d.t, d.x, d.y, d.z, rate.toInt())
            assertNotNull("rate $bpm", r.avgPerMin)
            assertEquals("rate $bpm", bpm, r.avgPerMin!!.toDouble(), 1.0)
            assertTrue(r.measurable > 0.9f)
        }
    }

    @Test
    fun runningIsNotMeasurable() {
        val d = synth(300, 30.0, movementMg = 400.0)
        val r = Breathing.estimate(d.t, d.x, d.y, d.z, rate.toInt())
        assertNull(r.avgPerMin)
        assertEquals(0f, r.measurable)
    }

    @Test
    fun tooShort() {
        val d = synth(20, 15.0)
        assertNull(Breathing.estimate(d.t, d.x, d.y, d.z, rate.toInt()).avgPerMin)
    }
}

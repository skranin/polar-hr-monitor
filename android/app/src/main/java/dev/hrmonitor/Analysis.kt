package dev.hrmonitor

import kotlin.math.abs
import kotlin.math.sqrt

/** A time series for charts: x = seconds since the recording started. */
class Series(val xs: FloatArray, val ys: FloatArray) {
    val size get() = xs.size

    companion object {
        val Empty = Series(FloatArray(0), FloatArray(0))
    }
}

/** One heartbeat: when it happened and the interval since the previous beat. */
data class Beat(val tSec: Float, val rrMs: Int)

/**
 * Heart rate variability (HRV) from RR intervals.
 *
 * Beats with implausible intervals (missed or extra beats, strap noise) are
 * excluded before any statistic is computed.
 */
object Hrv {
    data class Stats(
        val meanRrMs: Int,
        val sdnnMs: Int,
        val rmssdMs: Int,
        val pnn50Pct: Int,
        val beats: Int,
        val artifactPct: Int,
    )

    /** Marks beats as valid: 300–2000 ms and within 20% of the local median. */
    fun clean(beats: List<Beat>): BooleanArray {
        val rr = IntArray(beats.size) { beats[it].rrMs }
        return BooleanArray(rr.size) { i ->
            if (rr[i] !in 300..2000) return@BooleanArray false
            val from = (i - 5).coerceAtLeast(0)
            val to = (i + 5).coerceAtMost(rr.size - 1)
            val median = rr.copyOfRange(from, to + 1).sorted()[(to - from) / 2]
            abs(rr[i] - median) <= 0.2 * median
        }
    }

    fun stats(beats: List<Beat>, valid: BooleanArray, from: Int = 0, to: Int = beats.size): Stats? {
        var n = 0
        var sum = 0.0
        for (i in from until to) if (valid[i]) {
            n++; sum += beats[i].rrMs
        }
        if (n < 10) return null
        val mean = sum / n
        var sq = 0.0
        for (i in from until to) if (valid[i]) sq += (beats[i].rrMs - mean).let { it * it }

        // Successive differences, only between two adjacent valid beats.
        var diffs = 0
        var diffSq = 0.0
        var over50 = 0
        for (i in from + 1 until to) if (valid[i] && valid[i - 1]) {
            val d = (beats[i].rrMs - beats[i - 1].rrMs).toDouble()
            diffs++; diffSq += d * d
            if (abs(d) > 50) over50++
        }
        if (diffs < 5) return null

        val total = to - from
        return Stats(
            meanRrMs = mean.toInt(),
            sdnnMs = sqrt(sq / n).toInt(),
            rmssdMs = sqrt(diffSq / diffs).toInt(),
            pnn50Pct = 100 * over50 / diffs,
            beats = total,
            artifactPct = 100 * (total - n) / total,
        )
    }

    /** RMSSD computed over consecutive windows of [windowSec], for a trend chart. */
    fun rmssdSeries(beats: List<Beat>, valid: BooleanArray, windowSec: Float): Series {
        if (beats.isEmpty()) return Series.Empty
        val xs = ArrayList<Float>()
        val ys = ArrayList<Float>()
        var start = 0
        var w0 = beats.first().tSec
        while (start < beats.size) {
            var end = start
            while (end < beats.size && beats[end].tSec < w0 + windowSec) end++
            stats(beats, valid, start, end)?.let {
                xs += w0 + windowSec / 2
                ys += it.rmssdMs.toFloat()
            }
            start = end
            w0 += windowSec
        }
        return Series(xs.toFloatArray(), ys.toFloatArray())
    }
}

/**
 * Breathing rate from the chest strap's accelerometer: the strap tilts slightly
 * as the chest rises and falls. Works at rest (sitting, lying, sleeping);
 * windows with body movement are reported as not measurable.
 */
object Breathing {
    data class Result(
        /** Breaths per minute, one point per analysis window that could be measured. */
        val rate: Series,
        val avgPerMin: Float?,
        /** Share of windows where breathing could be measured, 0..1. */
        val measurable: Float,
    )

    private const val MOVEMENT_LIMIT_MG = 30.0
    private const val MIN_CORRELATION = 0.4

    /** Batch version of [Tracker] (60 s windows every 30 s, first after 30 s). */
    fun estimate(t: FloatArray, x: IntArray, y: IntArray, z: IntArray, rateHz: Int = PmdParser.ACC_RATE_HZ): Result {
        val tracker = Tracker(rateHz, stepSec = 30)
        val windows = ArrayList<Tracker.Window>()
        for (i in t.indices) tracker.add(t[i], x[i], y[i], z[i])?.let { windows += it }
        return summarize(windows)
    }

    fun summarize(windows: List<Tracker.Window>): Result {
        val ok = windows.filter { it.result is WindowResult.Rate }
        val ys = FloatArray(ok.size) { (ok[it].result as WindowResult.Rate).perMin }
        return Result(
            rate = Series(FloatArray(ok.size) { ok[it].tCenter }, ys),
            avgPerMin = if (ys.isEmpty()) null else ys.average().toFloat(),
            measurable = if (windows.isEmpty()) 0f else ok.size.toFloat() / windows.size,
        )
    }

    /**
     * Streaming breathing estimator: feed accelerometer samples one by one; every
     * [stepSec] it analyzes the last [windowSec] (at least [minSec]) and returns a
     * [Window]. Memory use is fixed, so it works for recordings of any length.
     * A gap in the data (> 3 s) starts over.
     */
    class Tracker(private val rateHz: Int, windowSec: Int = 60, minSec: Int = 30, stepSec: Int) {
        class Window(val tCenter: Float, val result: WindowResult)

        private val cap = windowSec * rateHz
        private val minSamples = minSec * rateHz
        private val step = stepSec * rateHz
        private val t = FloatArray(cap)
        private val x = IntArray(cap)
        private val y = IntArray(cap)
        private val z = IntArray(cap)
        private var head = 0
        private var count = 0
        private var sinceStep = 0
        private var lastT = Float.NaN

        /** Seconds of data collected towards the first estimate. */
        val bufferedSec get() = count / rateHz
        val minSec = minSamples / rateHz

        fun reset() {
            head = 0; count = 0; sinceStep = 0; lastT = Float.NaN
        }

        fun add(time: Float, ax: Int, ay: Int, az: Int): Window? {
            if (!lastT.isNaN() && (time - lastT > 3f || time < lastT - 1f)) reset()
            lastT = time
            t[head] = time; x[head] = ax; y[head] = ay; z[head] = az
            head = (head + 1) % cap
            if (count < cap) count++
            sinceStep++
            if (count < minSamples || sinceStep < step) return null
            sinceStep = 0

            val start = (head - count + cap) % cap
            val xs = IntArray(count) { x[(start + it) % cap] }
            val ys = IntArray(count) { y[(start + it) % cap] }
            val zs = IntArray(count) { z[(start + it) % cap] }
            val center = (t[start] + t[(start + count - 1) % cap]) / 2
            return Window(center, analyzeWindow(xs, ys, zs, 0, count, rateHz.toFloat()))
        }
    }

    sealed interface WindowResult {
        data class Rate(val perMin: Float) : WindowResult
        /** Body movement drowns the breathing signal. */
        data object Moving : WindowResult
        /** Still, but no clear breathing rhythm (or too little data). */
        data object Unclear : WindowResult
    }

    /** Breathing in samples [start, end). */
    fun analyzeWindow(x: IntArray, y: IntArray, z: IntArray, start: Int, end: Int, rateHz: Float): WindowResult {
        val n = end - start
        val smooth = (rateHz * 1f).toInt().coerceAtLeast(1) // 1 s: removes noise and heartbeat
        val trend = (rateHz * 10f).toInt() // 10 s: removes posture changes

        // Movement: the magnitude of acceleration barely changes when only breathing.
        val mag = DoubleArray(n) {
            val a = x[start + it].toDouble(); val b = y[start + it].toDouble(); val c = z[start + it].toDouble()
            sqrt(a * a + b * b + c * c)
        }
        val magDetrended = subtract(mag, movingAverage(mag, trend))
        if (std(magDetrended) > MOVEMENT_LIMIT_MG) return WindowResult.Moving

        // Band-pass each axis, then take the direction of greatest variation (PCA).
        val axes = arrayOf(x, y, z).map { axis ->
            val raw = DoubleArray(n) { axis[start + it].toDouble() }
            subtract(movingAverage(raw, smooth), movingAverage(raw, trend))
        }
        val s = principalComponent(axes)

        // The breathing period is the strongest repeat (autocorrelation peak)
        // between 1.5 s and 12 s, i.e. 5–40 breaths per minute.
        val minLag = (rateHz * 1.5f).toInt()
        val maxLag = minOf((rateHz * 12f).toInt(), n / 2)
        if (maxLag <= minLag + 2) return WindowResult.Unclear
        val energy = s.sumOf { it * it } / n
        if (energy <= 1e-9) return WindowResult.Unclear
        val r = DoubleArray(maxLag + 2)
        for (lag in minLag - 1..maxLag + 1) {
            var acc = 0.0
            for (i in 0 until n - lag) acc += s[i] * s[i + lag]
            r[lag] = acc / (n - lag) / energy
        }
        var best = -1.0
        for (lag in minLag..maxLag) if (r[lag] > r[lag - 1] && r[lag] >= r[lag + 1]) best = maxOf(best, r[lag])
        if (best < MIN_CORRELATION) return WindowResult.Unclear
        // First peak that is nearly as strong as the best: avoids picking 2× the period.
        val lag = (minLag..maxLag).first { r[it] > r[it - 1] && r[it] >= r[it + 1] && r[it] >= 0.85 * best }

        // Parabolic interpolation for a sub-sample period.
        val denom = r[lag - 1] - 2 * r[lag] + r[lag + 1]
        val shift = if (denom != 0.0) 0.5 * (r[lag - 1] - r[lag + 1]) / denom else 0.0
        val periodSec = (lag + shift) / rateHz
        return WindowResult.Rate((60.0 / periodSec).toFloat())
    }

    private fun movingAverage(v: DoubleArray, window: Int): DoubleArray {
        val prefix = DoubleArray(v.size + 1)
        for (i in v.indices) prefix[i + 1] = prefix[i] + v[i]
        val half = window / 2
        return DoubleArray(v.size) {
            val a = (it - half).coerceAtLeast(0)
            val b = (it + half + 1).coerceAtMost(v.size)
            (prefix[b] - prefix[a]) / (b - a)
        }
    }

    private fun subtract(a: DoubleArray, b: DoubleArray) = DoubleArray(a.size) { a[it] - b[it] }

    private fun std(v: DoubleArray): Double {
        val m = v.average()
        return sqrt(v.sumOf { (it - m) * (it - m) } / v.size)
    }

    private fun principalComponent(axes: List<DoubleArray>): DoubleArray {
        val n = axes[0].size
        val c = Array(3) { i -> DoubleArray(3) { j -> (0 until n).sumOf { axes[i][it] * axes[j][it] } / n } }
        var v = doubleArrayOf(1.0, 1.0, 1.0)
        repeat(30) {
            val w = DoubleArray(3) { i -> (0 until 3).sumOf { j -> c[i][j] * v[j] } }
            val norm = sqrt(w.sumOf { it * it })
            if (norm < 1e-12) return DoubleArray(n)
            v = DoubleArray(3) { w[it] / norm }
        }
        return DoubleArray(n) { i -> axes[0][i] * v[0] + axes[1][i] * v[1] + axes[2][i] * v[2] }
    }
}

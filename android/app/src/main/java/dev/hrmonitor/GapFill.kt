package dev.hrmonitor

import kotlin.math.abs

/**
 * Fills gaps in live heart beats with beats recorded in the sensor's own memory.
 *
 * The sensor's backup is a plain list of RR intervals with no timestamps, started at about
 * [segStartSec]. To place its beats exactly, the last few live beats before each gap and the
 * first few after it are found in the backup by their RR pattern (beat-to-beat intervals are
 * irregular enough to be a fingerprint). The backup's beats between those two anchors are the
 * missing ones; their times are stretched slightly so they end exactly at the live beat after
 * the gap (this absorbs clock drift).
 */
object GapFill {
    /** Live data missing for longer than this counts as a gap. */
    const val MIN_GAP_SEC = 2.5f
    private const val ANCHOR_BEATS = 10
    private const val SEARCH_BEATS = 120
    private const val MAX_MEAN_DIFF_MS = 5.0
    private const val MAX_DIFF_MS = 15

    /**
     * @param live live beats of the record (time = end of beat, seconds since record start), sorted
     * @param strapRr RR intervals from the sensor's memory, as stored (ms or 1/1024 s)
     * @param segStartSec when the sensor's recording was started, seconds since record start
     * @return beats to add, sorted
     */
    fun fill(live: List<Beat>, strapRr: IntArray, segStartSec: Float): List<Beat> {
        if (strapRr.size < ANCHOR_BEATS || live.size < ANCHOR_BEATS) return emptyList()
        val out = ArrayList<Beat>()
        // The sensor may store RR in ms or in 1/1024 s; use whichever matches the live beats.
        val scale = listOf(1.0, 1000.0 / 1024.0).maxBy { s -> anchorsFound(live, strapRr, s, segStartSec) }
        val rr = DoubleArray(strapRr.size) { strapRr[it] * scale }
        // Approximate end time of each backup beat, for narrowing the pattern search.
        val approx = DoubleArray(rr.size)
        var t = segStartSec.toDouble()
        for (i in rr.indices) {
            t += rr[i] / 1000
            approx[i] = t
        }

        for (a in gapStarts(live, segStartSec)) {
            val b = a + 1
            val tA = live[a].tSec.toDouble()
            val tB = live[b].tSec.toDouble()
            val iA = matchEnding(live, a, rr, approx)
            val iB = matchStarting(live, b, rr, approx)
            when {
                iA != null && iB != null && iB > iA + 1 -> {
                    // Stretch so the backup's beats end exactly at the live beat after the gap.
                    var sum = 0.0
                    for (k in iA + 1..iB) sum += rr[k]
                    val f = (tB - tA) * 1000 / sum
                    if (f in 0.97..1.03) {
                        var tt = tA
                        for (k in iA + 1 until iB) {
                            tt += rr[k] * f / 1000
                            out += Beat(tt.toFloat(), Math.round(rr[k]).toInt())
                        }
                    }
                }
                iA != null -> { // came back but no clean anchor after: place forward from before
                    var tt = tA
                    var k = iA + 1
                    while (k < rr.size) {
                        tt += rr[k] / 1000
                        if (tt > tB - 0.3) break
                        out += Beat(tt.toFloat(), Math.round(rr[k]).toInt())
                        k++
                    }
                }
                iB != null -> { // no anchor before (e.g. gap right at the start): place backward
                    var tt = tB - rr[iB] / 1000
                    var k = iB - 1
                    val back = ArrayList<Beat>()
                    while (k >= 0 && tt > tA + 0.3 && tt > segStartSec) {
                        back += Beat(tt.toFloat(), Math.round(rr[k]).toInt())
                        tt -= rr[k] / 1000
                        k--
                    }
                    out.addAll(back.asReversed())
                }
                // Neither end found: the backup doesn't cover this gap; leave it.
            }
        }
        // A gap at the very end (sensor out of range when recording stopped) isn't followed by
        // live beats: place the rest of the backup after the last live beat.
        val last = live.size - 1
        if (live[last].tSec > segStartSec) {
            matchEnding(live, last, rr, approx)?.let { iA ->
                var tt = live[last].tSec.toDouble()
                for (k in iA + 1 until rr.size) {
                    tt += rr[k] / 1000
                    out += Beat(tt.toFloat(), Math.round(rr[k]).toInt())
                }
            }
        }
        return out.sortedBy { it.tSec }
    }

    /** Indexes a where live data is missing between beat a and a+1. */
    fun gapStarts(live: List<Beat>, segStartSec: Float): List<Int> {
        val out = ArrayList<Int>()
        for (i in 0 until live.size - 1) {
            val missing = live[i + 1].tSec - live[i].tSec - live[i + 1].rrMs / 1000f
            if (missing > MIN_GAP_SEC && live[i + 1].tSec > segStartSec) out += i
        }
        return out
    }

    private fun anchorsFound(live: List<Beat>, strapRr: IntArray, scale: Double, segStartSec: Float): Int {
        val rr = DoubleArray(strapRr.size) { strapRr[it] * scale }
        val approx = DoubleArray(rr.size)
        var t = segStartSec.toDouble()
        for (i in rr.indices) { t += rr[i] / 1000; approx[i] = t }
        var n = 0
        // Sample a few positions: enough to tell the units apart.
        val step = maxOf(1, live.size / 20)
        var i = ANCHOR_BEATS
        while (i < live.size) {
            if (live[i].tSec > segStartSec && matchEnding(live, i, rr, approx) != null) n++
            i += step
        }
        return n
    }

    /** Backup index of the beat matching live[end], by the pattern of the beats ending there. */
    private fun matchEnding(live: List<Beat>, end: Int, rr: DoubleArray, approx: DoubleArray): Int? {
        val start = end - ANCHOR_BEATS + 1
        if (start < 0 || !contiguous(live, start, end)) return null
        val pattern = IntArray(ANCHOR_BEATS) { live[start + it].rrMs }
        val i = match(pattern, rr, approx, live[start].tSec.toDouble()) ?: return null
        return i + ANCHOR_BEATS - 1
    }

    /** Backup index of the beat matching live[begin], by the pattern of the beats from there. */
    private fun matchStarting(live: List<Beat>, begin: Int, rr: DoubleArray, approx: DoubleArray): Int? {
        val end = begin + ANCHOR_BEATS - 1
        if (end >= live.size || !contiguous(live, begin, end)) return null
        val pattern = IntArray(ANCHOR_BEATS) { live[begin + it].rrMs }
        return match(pattern, rr, approx, live[begin].tSec.toDouble())
    }

    /** True if no beats are missing between live[from] and live[to]. */
    private fun contiguous(live: List<Beat>, from: Int, to: Int): Boolean {
        for (k in from + 1..to) {
            if (abs(live[k].tSec - live[k - 1].tSec - live[k].rrMs / 1000f) > 0.25f) return false
        }
        return true
    }

    /** Start index in [rr] where [pattern] matches best near time [near], or null. */
    private fun match(pattern: IntArray, rr: DoubleArray, approx: DoubleArray, near: Double): Int? {
        val center = approx.binarySearch(near).let { if (it < 0) -it - 1 else it }
        val from = maxOf(0, center - SEARCH_BEATS)
        val to = minOf(rr.size - pattern.size, center + SEARCH_BEATS)
        var best: Int? = null
        var bestScore = Double.MAX_VALUE
        for (i in from..to) {
            var sum = 0.0
            var ok = true
            for (k in pattern.indices) {
                val d = abs(rr[i + k] - pattern[k])
                if (d > MAX_DIFF_MS) { ok = false; break }
                sum += d
            }
            if (ok && sum < bestScore) {
                bestScore = sum
                best = i
            }
        }
        return best?.takeIf { bestScore / pattern.size <= MAX_MEAN_DIFF_MS }
    }
}

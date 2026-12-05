package dev.hrmonitor

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

/**
 * Heart rate zones as percentages of maximum heart rate (the common 5-zone model):
 * 1 very light 50–60%, 2 light 60–70%, 3 moderate 70–80%, 4 hard 80–90%, 5 maximum 90–100%.
 */
object HrZones {
    val names = listOf("Very light", "Light", "Moderate", "Hard", "Maximum")
    private val fractions = listOf(0.5f, 0.6f, 0.7f, 0.8f, 0.9f, 1.0f)

    /** Zone edges in bpm: 6 values for 5 zones. */
    fun edges(maxHr: Int): List<Int> = fractions.map { (it * maxHr).roundToInt() }

    /** Zone 0..4 for a heart rate, or -1 below zone 1. Above max counts as zone 5. */
    fun zoneOf(bpm: Float, edges: List<Int>): Int {
        if (bpm < edges[0]) return -1
        for (z in 4 downTo 0) if (bpm >= edges[z]) return z
        return -1
    }

    /**
     * Highest heart rate held for at least [holdSec] seconds (the lowest reading in the best
     * such stretch). A single wrong reading from a loose strap can't raise it.
     */
    fun sustainedMax(points: List<HrPoint>, holdSec: Float = 5f): Int {
        var best = 0
        var j = 0
        for (i in points.indices) {
            if (j < i) j = i
            // Extend the window to cover holdSec, without gaps in the data.
            while (j + 1 < points.size && points[j].tSec - points[i].tSec < holdSec &&
                points[j + 1].tSec - points[j].tSec <= 2.5f) j++
            if (points[j].tSec - points[i].tSec < holdSec) continue
            var min = Int.MAX_VALUE
            for (k in i..j) if (points[k].bpm < min) min = points[k].bpm
            if (min > best) best = min
        }
        return best
    }

    /**
     * Raises the max HR setting if this record went higher (held for 5 s). Returns the new
     * max, or null if unchanged.
     */
    fun updateMaxFrom(dir: java.io.File): Int? {
        val peak = sustainedMax(RecordStore.loadHr(java.io.File(dir, RecordStore.HR_FILE)).points)
        if (peak <= Settings.maxHr.value || peak > MAX_PLAUSIBLE) return null
        Settings.setMaxHr(peak)
        return peak
    }

    /** Above this a reading is surely an error, not a heart rate. */
    private const val MAX_PLAUSIBLE = 230

    /**
     * Seconds spent in each zone (index 0..4); gaps longer than [gapSec]
     * (sensor dropouts) are not counted.
     */
    fun timeInZones(hr: Series, maxHr: Int, gapSec: Float = 5f): FloatArray {
        val e = edges(maxHr)
        val out = FloatArray(5)
        for (i in 1 until hr.size) {
            val dt = hr.xs[i] - hr.xs[i - 1]
            if (dt <= 0f || dt > gapSec) continue
            val z = zoneOf(hr.ys[i], e)
            if (z >= 0) out[z] += dt
        }
        return out
    }
}

/** User settings. */
object Settings {
    const val DEFAULT_MAX_HR = 190

    private lateinit var sp: SharedPreferences

    private val _maxHr = MutableStateFlow(DEFAULT_MAX_HR)
    val maxHr = _maxHr.asStateFlow()

    fun init(ctx: Context) {
        if (::sp.isInitialized) return
        sp = ctx.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
        _maxHr.value = sp.getInt("max_hr", DEFAULT_MAX_HR)
        _keepScreenOn.value = sp.getBoolean("keep_screen_on", false)
    }

    /** Keep the display on while the app is shown. */
    private val _keepScreenOn = MutableStateFlow(false)
    val keepScreenOn = _keepScreenOn.asStateFlow()

    fun setKeepScreenOn(v: Boolean) {
        _keepScreenOn.value = v
        sp.edit().putBoolean("keep_screen_on", v).apply()
    }

    fun setMaxHr(v: Int) {
        _maxHr.value = v
        sp.edit().putInt("max_hr", v).apply()
    }
}

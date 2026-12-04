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

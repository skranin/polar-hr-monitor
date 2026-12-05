package dev.hrmonitor

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class HrZonesTest {
    @Test
    fun edgesForMax175MatchSportsApps() {
        assertEquals(listOf(88, 105, 123, 140, 158, 175), HrZones.edges(175))
    }

    @Test
    fun timeInZones() {
        // 10 s at 100 bpm (zone 1), 10 s at 150 (zone 4), a 60 s dropout, 5 s at 170 (zone 5), 5 s at 60 (below).
        val xs = ArrayList<Float>()
        val ys = ArrayList<Float>()
        fun add(from: Int, n: Int, bpm: Float) = repeat(n) { xs += (from + it).toFloat(); ys += bpm }
        add(0, 10, 100f); add(10, 10, 150f); add(80, 5, 170f); add(85, 5, 60f)
        val t = HrZones.timeInZones(Series(xs.toFloatArray(), ys.toFloatArray()), 175)
        assertArrayEquals(floatArrayOf(9f, 0f, 0f, 10f, 4f), t, 0.01f)
    }
}

class SustainedMaxTest {
    private fun pts(vararg bpm: Int) = bpm.mapIndexed { i, b -> HrPoint(i.toFloat(), b) }

    @Test
    fun oneBeatSpikeIsIgnored() {
        // 150 for 10 s with a single 215 glitch
        val p = pts(150, 150, 150, 150, 215, 150, 150, 150, 150, 150)
        org.junit.Assert.assertEquals(150, HrZones.sustainedMax(p))
    }

    @Test
    fun heldPeakCounts() {
        val p = pts(150, 160, 185, 186, 188, 187, 186, 185, 170, 160)
        org.junit.Assert.assertEquals(185, HrZones.sustainedMax(p))
    }

    @Test
    fun gapsDontJoinWindows() {
        val p = listOf(HrPoint(0f, 195), HrPoint(1f, 195), HrPoint(30f, 195), HrPoint(31f, 195))
        org.junit.Assert.assertEquals(0, HrZones.sustainedMax(p))
    }
}

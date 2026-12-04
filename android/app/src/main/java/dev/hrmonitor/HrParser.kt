package dev.hrmonitor

import kotlin.math.roundToInt

/** One heart rate reading from the sensor. */
data class HrSample(
    val timeMs: Long,
    val bpm: Int,
    val rrMs: List<Int>,
    /** true/false if the sensor reports skin contact, null if it doesn't support it. */
    val contact: Boolean?,
)

/** Decodes the standard BLE Heart Rate Measurement characteristic (0x2A37). */
object HrParser {
    fun parse(data: ByteArray, timeMs: Long): HrSample? {
        if (data.size < 2) return null
        val flags = data[0].toInt() and 0xFF
        var i = 1

        val bpm: Int
        if ((flags and 0x01) != 0) {
            if (data.size < 3) return null
            bpm = u16(data, i)
            i += 2
        } else {
            bpm = data[i].toInt() and 0xFF
            i += 1
        }

        if ((flags and 0x08) != 0) i += 2 // energy expended, unused

        val rr = mutableListOf<Int>()
        if ((flags and 0x10) != 0) {
            while (i + 1 < data.size) {
                rr += (u16(data, i) * 1000f / 1024f).roundToInt() // units of 1/1024 s
                i += 2
            }
        }

        val contact = if ((flags and 0x04) != 0) (flags and 0x02) != 0 else null
        return HrSample(timeMs, bpm, rr, contact)
    }

    private fun u16(d: ByteArray, i: Int) = (d[i].toInt() and 0xFF) or ((d[i + 1].toInt() and 0xFF) shl 8)
}

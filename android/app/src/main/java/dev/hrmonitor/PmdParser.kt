package dev.hrmonitor

/**
 * Polar Measurement Data (PMD) protocol: commands and frame decoding for the
 * ECG and accelerometer streams of the Polar H10.
 *
 * Data frame: [type:1][sensor timestamp ns:8, of the LAST sample][frame type:1][samples...]
 * Control response: [0xF0][op code][measurement type][error code]...
 */
object PmdParser {
    const val TYPE_ECG = 0x00
    const val TYPE_ACC = 0x02

    const val ECG_RATE_HZ = 130
    const val ACC_RATE_HZ = 25

    class EcgFrame(val sensorTsNs: Long, val samplesUv: IntArray, val receivedMs: Long)

    /** Acceleration in milli-g per axis. */
    class AccFrame(val sensorTsNs: Long, val x: IntArray, val y: IntArray, val z: IntArray, val receivedMs: Long)

    data class Response(val opCode: Int, val type: Int, val error: Int) {
        val ok get() = error == 0
        val alreadyRunning get() = error == 6
        val message get() = ERRORS[error] ?: "error $error"
    }

    private val ERRORS = mapOf(
        0 to "success", 1 to "invalid op code", 2 to "invalid measurement type",
        3 to "not supported", 4 to "invalid length", 5 to "invalid parameter",
        6 to "already in state", 7 to "invalid resolution", 8 to "invalid sample rate",
        9 to "invalid range", 10 to "invalid MTU", 11 to "invalid number of channels",
        12 to "invalid state", 13 to "device in charger",
    )

    // Settings are (setting type, count=1, uint16 value): 0 = sample rate, 1 = resolution, 2 = range
    fun startCommand(type: Int): ByteArray = when (type) {
        TYPE_ECG -> bytes(0x02, TYPE_ECG, 0x00, 0x01, ECG_RATE_HZ, 0x00, 0x01, 0x01, 14, 0x00)
        TYPE_ACC -> bytes(
            0x02, TYPE_ACC,
            0x00, 0x01, ACC_RATE_HZ, 0x00, // 25 Hz
            0x01, 0x01, 16, 0x00, // 16-bit
            0x02, 0x01, 8, 0x00, // ±8 g
        )
        else -> error("unsupported measurement type $type")
    }

    fun stopCommand(type: Int) = bytes(0x03, type)

    fun parseResponse(d: ByteArray): Response? {
        if (d.size < 4 || (d[0].toInt() and 0xFF) != 0xF0) return null
        return Response(u8(d, 1), u8(d, 2), u8(d, 3))
    }

    /** Returns an [EcgFrame], an [AccFrame], or null for anything else. */
    fun parseData(d: ByteArray, receivedMs: Long): Any? {
        if (d.size < 10) return null
        val type = u8(d, 0)
        var ts = 0L
        for (i in 0 until 8) ts = ts or ((d[1 + i].toLong() and 0xFF) shl (8 * i))
        val frameType = u8(d, 9)
        if ((frameType and 0x80) != 0) return null // compressed frames: not used by the H10
        val body = 10

        return when (type) {
            TYPE_ECG -> {
                if (frameType != 0) return null
                val n = (d.size - body) / 3
                EcgFrame(ts, IntArray(n) { signed(d, body + it * 3, 3) }, receivedMs)
            }
            TYPE_ACC -> {
                val bytesPerAxis = frameType + 1 // frame type 0/1/2 = 8/16/24-bit
                if (bytesPerAxis > 3) return null
                val step = bytesPerAxis * 3
                val n = (d.size - body) / step
                AccFrame(
                    ts,
                    IntArray(n) { signed(d, body + it * step, bytesPerAxis) },
                    IntArray(n) { signed(d, body + it * step + bytesPerAxis, bytesPerAxis) },
                    IntArray(n) { signed(d, body + it * step + 2 * bytesPerAxis, bytesPerAxis) },
                    receivedMs,
                )
            }
            else -> null
        }
    }

    private fun u8(d: ByteArray, i: Int) = d[i].toInt() and 0xFF

    /** Little-endian signed integer of [n] bytes. */
    private fun signed(d: ByteArray, off: Int, n: Int): Int {
        var v = 0
        for (i in 0 until n) v = v or ((d[off + i].toInt() and 0xFF) shl (8 * i))
        val shift = 32 - 8 * n
        return (v shl shift) shr shift
    }

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
}

package dev.hrmonitor

import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Polar's simple file transfer protocol (PS-FTP), just enough to use the H10's internal
 * recording: start / stop / status, read the recorded samples, delete them.
 *
 * Written from the protocol as implemented in the Polar BLE SDK
 * (https://github.com/polarofficial/polar-ble-sdk, Polar SDK license; Copyright Polar Electro Oy).
 *
 * Transport: messages are split into "RFC76" frames written to the PS-FTP MTU characteristic;
 * replies arrive as notifications on the same characteristic. Frame header byte:
 * bit 0 = 0 first / 1 continuation, bits 1–2 = status (3 more, 1 last, 0 error/empty reply),
 * bits 4–7 = sequence number 0..15.
 */
object Psftp {
    const val QUERY_START_RECORDING = 14
    const val QUERY_STOP_RECORDING = 15
    const val QUERY_RECORDING_STATUS = 16

    const val GET = 0
    const val REMOVE = 3

    /** Error codes the device may answer with (PbPFtpError). */
    const val ERR_NO_SUCH_FILE = 103
    const val ERR_NOT_IMPLEMENTED = 201

    class Error(val code: Int) : IOException("PS-FTP error $code${names[code]?.let { " ($it)" } ?: ""}")

    private val names = mapOf(
        2 to "TRY_AGAIN", 101 to "INVALID_COMMAND", 102 to "INVALID_PARAMETER",
        103 to "NO_SUCH_FILE_OR_DIRECTORY", 104 to "DIRECTORY_EXISTS", 105 to "FILE_EXISTS",
        106 to "OPERATION_NOT_PERMITTED", 108 to "TIMEOUT", 201 to "NOT_IMPLEMENTED",
        202 to "SYSTEM_BUSY", 205 to "DISK_FULL", 206 to "PREREQUISITE_NOT_MET",
        209 to "BATTERY_TOO_LOW",
    )

    // ---- Messages ----

    /** A query: 2-byte id with the top bit set, then the parameters. */
    fun query(id: Int, params: ByteArray?): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(id and 0xFF)
        out.write(((id shr 8) and 0x7F) or 0x80)
        if (params != null) out.write(params)
        return out.toByteArray()
    }

    /** A request: 2-byte header length, then the PbPFtpOperation header. */
    fun request(header: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(header.size and 0xFF)
        out.write((header.size shr 8) and 0x7F)
        out.write(header)
        return out.toByteArray()
    }

    /** PbPFtpOperation { command = 1; path = 2 } */
    fun operation(command: Int, path: String): ByteArray =
        Proto.Writer().varint(1, command.toLong()).string(2, path).bytes()

    /**
     * PbPFtpRequestStartRecordingParams { sample_type = 1; recording_interval = 2 (PbDuration);
     * sample_data_identifier = 3 }. Sample type 16 = RR intervals, 1 = heart rate.
     */
    fun startRecordingParams(id: String, rrIntervals: Boolean = true, intervalSec: Int = 1): ByteArray =
        Proto.Writer()
            .varint(1, if (rrIntervals) 16L else 1L)
            .message(2, Proto.Writer().varint(3, intervalSec.toLong())) // PbDuration.seconds
            .string(3, id)
            .bytes()

    /** PbRequestRecordingStatusResult { recording_on = 1; sample_data_identifier = 2 } */
    fun parseRecordingStatus(b: ByteArray): Pair<Boolean, String?> {
        var on = false
        var id: String? = null
        Proto.read(b) { f, v ->
            when (f) {
                1 -> on = v.long != 0L
                2 -> id = v.string
            }
        }
        return on to id
    }

    /** PbPFtpDirectory { repeated PbPFtpEntry entries = 1 { name = 1; size = 2 } } */
    fun parseDirectory(b: ByteArray): List<Pair<String, Long>> {
        val out = ArrayList<Pair<String, Long>>()
        Proto.read(b) { f, v ->
            if (f == 1) {
                var name = ""
                var size = 0L
                Proto.read(v.bytes) { f2, v2 ->
                    when (f2) {
                        1 -> name = v2.string
                        2 -> size = v2.long
                    }
                }
                out += name to size
            }
        }
        return out
    }

    /**
     * PbExerciseSamples: RR intervals are in rr_samples (28) → rr_intervals (1); heart rate
     * samples in field 2. Returns (rr intervals, heart rate samples).
     */
    fun parseSamples(b: ByteArray): Pair<IntArray, IntArray> {
        val rr = ArrayList<Int>()
        val hr = ArrayList<Int>()
        Proto.read(b) { f, v ->
            when (f) {
                2 -> v.varints(hr)
                28 -> Proto.read(v.bytes) { f2, v2 -> if (f2 == 1) v2.varints(rr) }
            }
        }
        return rr.toIntArray() to hr.toIntArray()
    }

    // ---- Frames ----

    /** Splits a message into frames of at most [frameSize] bytes. */
    fun frames(message: ByteArray, frameSize: Int): List<ByteArray> {
        val payload = frameSize - 1
        val out = ArrayList<ByteArray>()
        var pos = 0
        var seq = 0
        do {
            val n = minOf(payload, message.size - pos)
            val more = message.size - pos > payload
            val header = (if (out.isEmpty()) 0 else 1) or (if (more) 0x06 else 0x02) or (seq shl 4)
            out += byteArrayOf(header.toByte()) + message.copyOfRange(pos, pos + n)
            pos += n
            seq = (seq + 1) and 0x0F
        } while (pos < message.size)
        return out
    }

    /** Reassembles a reply from notification frames. */
    class Reader {
        private val data = ByteArrayOutputStream()
        private var seq = 0
        private var first = true

        /** Feeds one frame; returns the complete reply once the last frame arrived, else null. */
        fun feed(frame: ByteArray): ByteArray? {
            if (frame.isEmpty()) throw IOException("Empty PS-FTP frame")
            val h = frame[0].toInt() and 0xFF
            val next = h and 0x01
            val status = (h shr 1) and 0x03
            val frameSeq = (h shr 4) and 0x0F
            if (frameSeq != seq) throw IOException("PS-FTP frame lost (expected $seq, got $frameSeq)")
            if (next != (if (first) 0 else 1)) throw IOException("PS-FTP stream out of sync")
            seq = (seq + 1) and 0x0F
            first = false
            return when (status) {
                0 -> {
                    val code = if (frame.size >= 3) (frame[1].toInt() and 0xFF) or ((frame[2].toInt() and 0xFF) shl 8) else 0
                    if (code != 0) throw Error(code)
                    data.toByteArray()
                }
                1 -> {
                    data.write(frame, 1, frame.size - 1)
                    data.toByteArray()
                }
                3 -> {
                    data.write(frame, 1, frame.size - 1)
                    null
                }
                else -> throw IOException("PS-FTP undefined frame status $status")
            }
        }
    }
}

/** Minimal protobuf encoding/decoding: varints, strings, nested messages. */
object Proto {
    class Writer {
        private val out = ByteArrayOutputStream()
        private fun raw(v: Long) {
            var x = v
            while (true) {
                if ((x and 0x7FL.inv()) == 0L) {
                    out.write(x.toInt())
                    return
                }
                out.write(((x and 0x7F) or 0x80).toInt())
                x = x ushr 7
            }
        }
        fun varint(field: Int, v: Long) = apply { raw((field shl 3).toLong()); raw(v) }
        fun bytesField(field: Int, b: ByteArray) = apply { raw(((field shl 3) or 2).toLong()); raw(b.size.toLong()); out.write(b) }
        fun string(field: Int, s: String) = bytesField(field, s.toByteArray())
        fun message(field: Int, w: Writer) = bytesField(field, w.bytes())
        fun bytes(): ByteArray = out.toByteArray()
    }

    /** A field's value: a varint ([long]) or length-delimited bytes. */
    class Value(val wire: Int, val long: Long, val bytes: ByteArray) {
        val string get() = String(bytes)

        /** A repeated varint field, packed or not, appended to [into]. */
        fun varints(into: MutableList<Int>) {
            if (wire == 0) {
                into += long.toInt()
                return
            }
            var p = 0
            while (p < bytes.size) {
                var r = 0L
                var shift = 0
                while (true) {
                    val b = bytes[p++].toInt() and 0xFF
                    r = r or ((b and 0x7F).toLong() shl shift)
                    if (b < 0x80) break
                    shift += 7
                }
                into += r.toInt()
            }
        }
    }

    fun read(b: ByteArray, onField: (field: Int, value: Value) -> Unit) {
        var p = 0
        fun varint(): Long {
            var r = 0L
            var shift = 0
            while (true) {
                if (p >= b.size) throw IOException("Truncated protobuf")
                val x = b[p++].toInt() and 0xFF
                r = r or ((x and 0x7F).toLong() shl shift)
                if (x < 0x80) return r
                shift += 7
            }
        }
        while (p < b.size) {
            val key = varint()
            val field = (key ushr 3).toInt()
            when (val wire = (key and 7).toInt()) {
                0 -> onField(field, Value(0, varint(), ByteArray(0)))
                1 -> { onField(field, Value(1, 0, b.copyOfRange(p, p + 8))); p += 8 }
                2 -> {
                    val n = varint().toInt()
                    if (p + n > b.size) throw IOException("Truncated protobuf")
                    onField(field, Value(2, 0, b.copyOfRange(p, p + n)))
                    p += n
                }
                5 -> { onField(field, Value(5, 0, b.copyOfRange(p, p + 4))); p += 4 }
                else -> throw IOException("Unsupported protobuf wire type $wire")
            }
        }
    }
}

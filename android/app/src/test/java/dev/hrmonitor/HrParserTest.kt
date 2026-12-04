package dev.hrmonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HrParserTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun eightBitHrWithContactAndRr() {
        // flags: RR present, contact supported + detected; 72 bpm; RR 1024/1024 s and 853/1024 s
        val s = HrParser.parse(bytes(0x16, 72, 0x00, 0x04, 0x55, 0x03), 1L)!!
        assertEquals(72, s.bpm)
        assertEquals(listOf(1000, 833), s.rrMs)
        assertEquals(true, s.contact)
    }

    @Test
    fun sixteenBitHrNoContactSupport() {
        val s = HrParser.parse(bytes(0x01, 0x2C, 0x01), 1L)!!
        assertEquals(300, s.bpm)
        assertEquals(emptyList<Int>(), s.rrMs)
        assertNull(s.contact)
    }

    @Test
    fun contactLost() {
        assertEquals(false, HrParser.parse(bytes(0x04, 60), 1L)!!.contact)
    }

    @Test
    fun energyFieldIsSkipped() {
        val s = HrParser.parse(bytes(0x18, 80, 0x10, 0x00, 0x00, 0x04), 1L)!!
        assertEquals(80, s.bpm)
        assertEquals(listOf(1000), s.rrMs)
    }

    @Test
    fun tooShortIsNull() {
        assertNull(HrParser.parse(bytes(0x00), 1L))
    }
}

package com.arcmove.app.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ClockTimeParserTest {

    @Test
    fun `parses standard MM SS and M SS chess clock formats`() {
        assertEquals(29, ClockOcrReader.parseClockToSeconds("0:29"))
        assertEquals(65, ClockOcrReader.parseClockToSeconds("1:05"))
        assertEquals(600, ClockOcrReader.parseClockToSeconds("10:00"))
        assertEquals(0, ClockOcrReader.parseClockToSeconds("0:00"))
    }

    @Test
    fun `parses fractional tenths clock formats`() {
        assertEquals(15, ClockOcrReader.parseClockToSeconds("00:15.4"))
        assertEquals(8, ClockOcrReader.parseClockToSeconds("0:08.9"))
        assertEquals(15, ClockOcrReader.parseClockToSeconds("15.4"))
        assertEquals(8, ClockOcrReader.parseClockToSeconds("8.9"))
    }

    @Test
    fun `tolerates OCR character confusion and surrounding noise`() {
        assertEquals(29, ClockOcrReader.parseClockToSeconds("O : 29"))
        assertEquals(65, ClockOcrReader.parseClockToSeconds("l:0S"))
        assertEquals(15, ClockOcrReader.parseClockToSeconds("OO:15,4"))
        assertEquals(42, ClockOcrReader.parseClockToSeconds("Time 0:42 left"))
    }

    @Test
    fun `returns null for empty or corrupted non-time strings`() {
        assertNull(ClockOcrReader.parseClockToSeconds(""))
        assertNull(ClockOcrReader.parseClockToSeconds("   "))
        assertNull(ClockOcrReader.parseClockToSeconds("PlayerName"))
        assertNull(ClockOcrReader.parseClockToSeconds("1:75")) // invalid seconds > 59
        assertNull(ClockOcrReader.parseClockToSeconds("99.5")) // invalid seconds > 59
    }
}

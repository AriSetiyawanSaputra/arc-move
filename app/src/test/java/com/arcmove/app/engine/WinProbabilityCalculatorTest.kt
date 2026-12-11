package com.arcmove.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WinProbabilityCalculatorTest {

    @Test
    fun `zero centipawns yields exactly 50 percent`() {
        assertEquals(50, WinProbabilityCalculator.fromCentipawns(0))
    }

    @Test
    fun `positive centipawns match sigmoid formula`() {
        // cp = 100 -> 50 + 50 * (2 / (1 + exp(-0.368208)) - 1) ≈ 59.10 -> 59
        assertEquals(59, WinProbabilityCalculator.fromCentipawns(100))
        // cp = 300 -> ≈ 75.11 -> 75
        assertEquals(75, WinProbabilityCalculator.fromCentipawns(300))
        // cp = 600 -> ≈ 90.11 -> 90
        assertEquals(90, WinProbabilityCalculator.fromCentipawns(600))
    }

    @Test
    fun `negative centipawns are symmetric around 50`() {
        val testValues = listOf(50, 100, 250, 500, 1000)
        for (cp in testValues) {
            val pos = WinProbabilityCalculator.fromCentipawns(cp)
            val neg = WinProbabilityCalculator.fromCentipawns(-cp)
            assertEquals("Symmetry failed for cp=$cp", 100, pos + neg)
        }
    }

    @Test
    fun `extreme centipawns clamp safely between 0 and 100`() {
        assertEquals(100, WinProbabilityCalculator.fromCentipawns(10_000))
        assertEquals(0, WinProbabilityCalculator.fromCentipawns(-10_000))
        assertTrue(WinProbabilityCalculator.fromCentipawns(Int.MAX_VALUE / 2) in 0..100)
        assertTrue(WinProbabilityCalculator.fromCentipawns(Int.MIN_VALUE / 2) in 0..100)
    }

    @Test
    fun `mate scores map to 100 for positive and 0 for negative`() {
        assertEquals(100, WinProbabilityCalculator.fromMate(1))
        assertEquals(100, WinProbabilityCalculator.fromMate(5))
        assertEquals(0, WinProbabilityCalculator.fromMate(-1))
        assertEquals(0, WinProbabilityCalculator.fromMate(-8))
    }

    @Test
    fun `badge and evaluation formatting handles mate and centipawns`() {
        assertEquals("M3", WinProbabilityCalculator.formatBadgeLabel(null, 3, 100))
        assertEquals("-M2", WinProbabilityCalculator.formatBadgeLabel(null, -2, 0))
        assertEquals("75%", WinProbabilityCalculator.formatBadgeLabel(300, null, 75))

        assertEquals("+1.45", WinProbabilityCalculator.formatScoreText(145, null))
        assertEquals("-0.82", WinProbabilityCalculator.formatScoreText(-82, null))
        assertEquals("0.00", WinProbabilityCalculator.formatScoreText(0, null))
        assertEquals("M1", WinProbabilityCalculator.formatScoreText(null, 1))
        assertEquals("-M4", WinProbabilityCalculator.formatScoreText(null, -4))
    }
}

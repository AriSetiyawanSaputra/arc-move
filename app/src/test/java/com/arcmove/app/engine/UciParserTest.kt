package com.arcmove.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UciParserTest {

    @Test
    fun `parses MultiPV 3 across increasing depths and keeps highest depth per rank`() {
        val output = listOf(
            "info string NNUE evaluation using nn-1111.nnue",
            "info depth 10 seldepth 14 multipv 1 score cp 45 nodes 12000 pv e2e4 e7e5 g1f3",
            "info depth 10 seldepth 13 multipv 2 score cp 32 nodes 12000 pv d2d4 d7d5",
            "info depth 10 seldepth 12 multipv 3 score cp 18 nodes 12000 pv g1f3 d7d5",
            "info depth 14 seldepth 20 multipv 1 score cp 120 nodes 90000 pv e2e4 e7e5 g1f3 b8c6",
            "info depth 14 seldepth 19 multipv 2 score cp 85 nodes 90000 pv d2d4 d7d5 c2c4",
            "info depth 14 seldepth 18 multipv 3 score cp -40 nodes 90000 pv c2c4 e7e5",
            "info depth 15 seldepth 22 multipv 1 score cp 135 nodes 150000 pv e2e4 c7c5 g1f3",
            "bestmove e2e4 ponder c7c5"
        )

        val result = UciParser.parseLines(output)

        assertEquals(15, result.maxDepth)
        assertEquals("e2e4", result.bestMove)
        assertEquals(3, result.candidates.size)

        // Rank 1 updated to depth 15
        val r1 = result.candidates[0]
        assertEquals(1, r1.rank)
        assertEquals("e2e4", r1.uciMove)
        assertEquals(135, r1.scoreCp)
        assertNull(r1.mateIn)
        assertEquals("e2e4 c7c5 g1f3", r1.pvLine)
        assertEquals(WinProbabilityCalculator.fromCentipawns(135), r1.winProbabilityPercent)

        // Rank 2 retained from depth 14
        val r2 = result.candidates[1]
        assertEquals(2, r2.rank)
        assertEquals("d2d4", r2.uciMove)
        assertEquals(85, r2.scoreCp)

        // Rank 3 retained from depth 14 with negative centipawns
        val r3 = result.candidates[2]
        assertEquals(3, r3.rank)
        assertEquals("c2c4", r3.uciMove)
        assertEquals(-40, r3.scoreCp)
        assertEquals(WinProbabilityCalculator.fromCentipawns(-40), r3.winProbabilityPercent)
    }

    @Test
    fun `parses positive and negative mate scores alongside centipawns`() {
        val output = listOf(
            "info depth 12 seldepth 2 multipv 1 score mate 1 nodes 3400 pv h5f7",
            "info depth 12 seldepth 16 multipv 2 score cp 210 nodes 3400 pv c4f7 e8e7",
            "info depth 12 seldepth 14 multipv 3 score mate -3 nodes 3400 pv h5h3 d7d5 h3f3",
            "bestmove h5f7"
        )

        val result = UciParser.parseLines(output)

        assertEquals(3, result.candidates.size)

        val mateWin = result.candidates[0]
        assertEquals(1, mateWin.rank)
        assertEquals("h5f7", mateWin.uciMove)
        assertNull(mateWin.scoreCp)
        assertEquals(1, mateWin.mateIn)
        assertEquals(100, mateWin.winProbabilityPercent)

        val cpAlt = result.candidates[1]
        assertEquals(2, cpAlt.rank)
        assertEquals("c4f7", cpAlt.uciMove)
        assertEquals(210, cpAlt.scoreCp)
        assertNull(cpAlt.mateIn)

        val mateLoss = result.candidates[2]
        assertEquals(3, mateLoss.rank)
        assertEquals("h5h3", mateLoss.uciMove)
        assertNull(mateLoss.scoreCp)
        assertEquals(-3, mateLoss.mateIn)
        assertEquals(0, mateLoss.winProbabilityPercent)
    }

    @Test
    fun `prefers exact score over lowerbound or upperbound at same depth`() {
        val output = listOf(
            "info depth 14 multipv 1 score cp 90 lowerbound nodes 50000 pv e2e4 e7e5",
            "info depth 14 multipv 1 score cp 110 nodes 55000 pv e2e4 e7e5 g1f3",
            "info depth 14 multipv 1 score cp 105 upperbound nodes 56000 pv d2d4 d7d5",
            "bestmove e2e4"
        )

        val result = UciParser.parseLines(output)
        assertEquals(1, result.candidates.size)
        assertEquals("e2e4", result.candidates[0].uciMove)
        assertEquals(110, result.candidates[0].scoreCp)
    }

    @Test
    fun `ignores non-pv info lines and supports promotion moves`() {
        val output = listOf(
            "info depth 10 currmove e7e8q currmovenumber 1",
            "info depth 12 multipv 1 score cp 840 nodes 42000 pv e7e8q g8h7",
            "bestmove e7e8q"
        )

        val result = UciParser.parseLines(output)
        assertEquals(1, result.candidates.size)
        assertEquals("e7e8q", result.candidates[0].uciMove)
        assertEquals(840, result.candidates[0].scoreCp)
    }

    @Test
    fun `falls back to bestmove when no info pv lines exist`() {
        val output = listOf(
            "info string ready",
            "bestmove g1f3"
        )

        val result = UciParser.parseLines(output)
        assertEquals(1, result.candidates.size)
        assertEquals("g1f3", result.candidates[0].uciMove)
        assertEquals(50, result.candidates[0].winProbabilityPercent)
    }

    @Test
    fun `handles empty or bestmove none safely`() {
        val result = UciParser.parseLines(listOf("bestmove (none)"))
        assertTrue(result.candidates.isEmpty())
        assertNull(result.bestMove)
    }
}

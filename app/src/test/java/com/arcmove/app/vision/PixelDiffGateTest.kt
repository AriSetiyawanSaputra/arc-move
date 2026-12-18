package com.arcmove.app.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PixelDiffGateTest {

    @Test
    fun `identical 32x32 thumbnails yield zero max square diff`() {
        val boardA = IntArray(PixelDiffGate.THUMB_DIM * PixelDiffGate.THUMB_DIM) { 120 }
        val boardB = boardA.copyOf()
        assertEquals(0f, PixelDiffGate.computeMaxSquareDiff(boardA, boardB), 0.001f)
    }

    @Test
    fun `detects small single-square pawn move clearly above threshold`() {
        val before = IntArray(PixelDiffGate.THUMB_DIM * PixelDiffGate.THUMB_DIM) { 120 }
        val after = before.copyOf()

        // Simulate a pawn occupying just the inner 2x2 center of 1 square (e2 = row 6, col 4)
        // changing luma by +120 (only 4 pixels out of 1024 on the whole board!).
        val sqY = 6 * 4
        val sqX = 4 * 4
        for (dy in 1..2) {
            for (dx in 1..2) {
                after[(sqY + dy) * PixelDiffGate.THUMB_DIM + (sqX + dx)] = 240
            }
        }

        // Whole-board mean diff would be only (4 * 120) / 1024 = 0.47 (completely missed!),
        // whereas per-square max diff is (4 * 120) / 16 = 30.0 (unmistakably detected!).
        val maxSquareDiff = PixelDiffGate.computeMaxSquareDiff(before, after)
        assertEquals(30f, maxSquareDiff, 0.01f)
        assertTrue(maxSquareDiff >= 10f)
        assertEquals(1, PixelDiffGate.countChangedSquares(before, after, 16f))

        // Now also alter destination square e4 (row 4, col 4) -> 2 squares changed (legal move!)
        val dstY = 4 * 4
        val dstX = 4 * 4
        for (dy in 1..2) {
            for (dx in 1..2) {
                after[(dstY + dy) * PixelDiffGate.THUMB_DIM + (dstX + dx)] = 240
            }
        }
        assertEquals(2, PixelDiffGate.countChangedSquares(before, after, 16f))
    }

    @Test
    fun `detects Chesscom yellow highlight on light squares cleanly via RGB channel diff`() {
        val lightSquare = 0xFFEEEED2.toInt()
        val yellowHighlight = 0xFFF6F669.toInt()

        val before = IntArray(PixelDiffGate.THUMB_DIM * PixelDiffGate.THUMB_DIM) { lightSquare }
        val after = before.copyOf()

        // Highlight e2 (row 6, col 4) and e4 (row 4, col 4) as Chess.com does after 1. e2-e4
        for ((sqRow, sqCol) in listOf(6 to 4, 4 to 4)) {
            val y0 = sqRow * 4
            val x0 = sqCol * 4
            for (dy in 0 until 4) {
                for (dx in 0 until 4) {
                    after[(y0 + dy) * PixelDiffGate.THUMB_DIM + (x0 + dx)] = yellowHighlight
                }
            }
        }

        // Grayscale luma difference between #EEEED2 (236) and #F6F669 (230) is only ~6,
        // whereas RGB max-channel difference is 105 (17x stronger!).
        val maxRgbDiff = PixelDiffGate.computeMaxSquareRgbDiff(before, after)
        assertTrue("Expected RGB diff >= 90 on yellow-highlighted light square, got $maxRgbDiff", maxRgbDiff >= 90f)
        assertEquals(2, PixelDiffGate.countChangedRgbSquares(before, after, 16f))
    }
}

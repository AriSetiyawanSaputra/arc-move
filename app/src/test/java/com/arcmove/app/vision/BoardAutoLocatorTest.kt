package com.arcmove.app.vision

import com.arcmove.app.model.PlayerSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class BoardAutoLocatorTest {

    private fun buildSyntheticPhoneFrame(
        fullW: Int = 1080,
        fullH: Int = 2400,
        scale: Int = 4,
        boardTopFull: Int = 360,
        boardSizeFull: Int = 1080
    ): DownscaledLumaFrame {
        val dsW = fullW / scale
        val dsH = fullH / scale
        val luma = FloatArray(dsW * dsH) { 0.12f } // Dark app background (Chess.com dark UI)

        val bTop = boardTopFull / scale
        val bSize = boardSizeFull / scale
        val sq = bSize / 8f

        // Paint opponent bar above and player bar below (uniform UI bars, not checkerboard).
        for (y in (bTop - 22).coerceAtLeast(0) until bTop) {
            for (x in 0 until dsW) luma[y * dsW + x] = 0.20f
        }
        for (y in (bTop + bSize) until (bTop + bSize + 22).coerceAtMost(dsH)) {
            for (x in 0 until dsW) luma[y * dsW + x] = 0.20f
        }

        // Paint 8x8 alternating checkerboard with realistic pieces occupying center of ranks 0,1,6,7.
        for (r in 0 until 8) {
            val y0 = (bTop + r * sq).toInt()
            val y1 = (bTop + (r + 1) * sq).toInt().coerceAtMost(dsH)
            for (c in 0 until 8) {
                val x0 = (c * sq).toInt()
                val x1 = ((c + 1) * sq).toInt().coerceAtMost(dsW)
                val sqLuma = if ((r + c) % 2 == 0) 0.90f else 0.48f
                for (y in y0 until y1) {
                    for (x in x0 until x1) {
                        luma[y * dsW + x] = sqLuma
                    }
                }
                // Draw piece center blob on ranks 0, 1 (dark) and 6, 7 (white) leaving corners clean.
                if (r <= 1 || r >= 6) {
                    val pieceLuma = if (r <= 1) 0.12f else 0.97f
                    val px0 = x0 + ((x1 - x0) * 0.28f).toInt()
                    val px1 = x0 + ((x1 - x0) * 0.72f).toInt()
                    val py0 = y0 + ((y1 - y0) * 0.25f).toInt()
                    val py1 = y0 + ((y1 - y0) * 0.80f).toInt()
                    for (y in py0 until py1) {
                        for (x in px0 until px1) {
                            luma[y * dsW + x] = pieceLuma
                        }
                    }
                }
            }
        }

        return DownscaledLumaFrame(
            luma = luma,
            width = dsW,
            height = dsH,
            fullWidth = fullW,
            fullHeight = fullH
        )
    }

    @Test
    fun `locates online board accurately after vertical layout shift from bot calibration`() {
        // User calibrated on Bot screen at top=560, then entered Online game where board is at top=360.
        val onlineFrame = buildSyntheticPhoneFrame(boardTopFull = 360, boardSizeFull = 1080)
        assertFalse(BoardAutoLocator.isMostlyBlackFrame(onlineFrame))

        val located = BoardAutoLocator.locateBoardVertically(
            frame = onlineFrame,
            calibratedLeftFull = 0,
            calibratedSizeFull = 1080
        )

        assertNotNull("Expected BoardAutoLocator to find shifted online board", located)
        assertTrue(
            "Expected top near 360 (±8px), got ${located!!.top}",
            abs(located.top - 360) <= 8
        )
        assertEquals(0, located.left)
        assertEquals(1080, located.size)
    }

    @Test
    fun `rejects all-black FLAG_SECURE frame and non-chess screens`() {
        val blackFrame = DownscaledLumaFrame(
            luma = FloatArray(270 * 600) { 0f },
            width = 270,
            height = 600,
            fullWidth = 1080,
            fullHeight = 2400
        )
        assertTrue(BoardAutoLocator.isMostlyBlackFrame(blackFrame))
        assertNull(BoardAutoLocator.locateBoardVertically(blackFrame, 0, 1080))

        val uiScreen = DownscaledLumaFrame(
            luma = FloatArray(270 * 600) { idx -> if ((idx / 270) % 40 < 20) 0.15f else 0.25f },
            width = 270,
            height = 600,
            fullWidth = 1080,
            fullHeight = 2400
        )
        assertFalse(BoardAutoLocator.isMostlyBlackFrame(uiScreen))
        assertNull(BoardAutoLocator.locateBoardVertically(uiScreen, 0, 1080))
    }

    @Test
    fun `auto-detects WHITE vs BLACK orientation from starting board visual features`() {
        val dummyVec = FloatArray(PieceFeatureEngine.FEATURE_SIZE)

        fun makeFeatures(whiteAtBottom: Boolean): Array<Array<PieceFeatureEngine.SquareFeatures>> {
            return Array(8) { r ->
                Array(8) {
                    when (r) {
                        0, 1 -> PieceFeatureEngine.SquareFeatures(
                            grad = dummyVec,
                            gradSmooth = dummyVec,
                            edgeEnergy = 0.25f,
                            centerMedianLuma = if (whiteAtBottom) 0.14f else 0.92f
                        )
                        6, 7 -> PieceFeatureEngine.SquareFeatures(
                            grad = dummyVec,
                            gradSmooth = dummyVec,
                            edgeEnergy = 0.25f,
                            centerMedianLuma = if (whiteAtBottom) 0.92f else 0.14f
                        )
                        else -> PieceFeatureEngine.SquareFeatures(
                            grad = dummyVec,
                            gradSmooth = dummyVec,
                            edgeEnergy = 0.01f,
                            centerMedianLuma = 0.65f
                        )
                    }
                }
            }
        }

        assertEquals(
            PlayerSide.WHITE,
            BoardAutoLocator.detectStartingOrientation(makeFeatures(whiteAtBottom = true), 0.08f)
        )
        assertEquals(
            PlayerSide.BLACK,
            BoardAutoLocator.detectStartingOrientation(makeFeatures(whiteAtBottom = false), 0.08f)
        )
    }
}


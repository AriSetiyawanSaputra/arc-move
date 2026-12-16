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

    private fun rgbToLuma(argb: Int): Float {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return (0.299f * r + 0.587f * g + 0.114f * b) / 255f
    }

    private fun buildSyntheticPhoneFrame(
        fullW: Int = 1080,
        fullH: Int = 2400,
        scale: Int = 4,
        boardLeftFull: Int = 0,
        boardTopFull: Int = 360,
        boardSizeFull: Int = 1080,
        lightSqArgb: Int = 0xFFEEEED2.toInt(),
        darkSqArgb: Int = 0xFF769656.toInt(),
        browserBgArgb: Int = 0xFF1E1E22.toInt(),
        firefoxTopBarFull: Int = 0,
        firefoxBottomBarFull: Int = 0,
        drawRankDigitsTopLeft: Boolean = true
    ): DownscaledLumaFrame {
        val dsW = fullW / scale
        val dsH = fullH / scale
        val rgb = IntArray(dsW * dsH) { browserBgArgb }
        val luma = FloatArray(dsW * dsH) { rgbToLuma(browserBgArgb) }

        fun paintRect(x0: Int, y0: Int, x1: Int, y1: Int, argb: Int) {
            val lum = rgbToLuma(argb)
            val cx0 = x0.coerceIn(0, dsW)
            val cx1 = x1.coerceIn(0, dsW)
            val cy0 = y0.coerceIn(0, dsH)
            val cy1 = y1.coerceIn(0, dsH)
            for (y in cy0 until cy1) {
                val rowOff = y * dsW
                for (x in cx0 until cx1) {
                    rgb[rowOff + x] = argb
                    luma[rowOff + x] = lum
                }
            }
        }

        // Firefox address/toolbar (top or bottom)
        if (firefoxTopBarFull > 0) {
            paintRect(0, 0, dsW, firefoxTopBarFull / scale, 0xFF2B2A33.toInt())
        }
        if (firefoxBottomBarFull > 0) {
            paintRect(0, dsH - firefoxBottomBarFull / scale, dsW, dsH, 0xFF2B2A33.toInt())
        }

        val bLeft = boardLeftFull / scale
        val bTop = boardTopFull / scale
        val bSize = boardSizeFull / scale
        val sq = bSize / 8f

        // Opponent bar above and player bar below
        paintRect(0, bTop - 22, dsW, bTop, 0xFF262421.toInt())
        paintRect(0, bTop + bSize, dsW, bTop + bSize + 22, 0xFF262421.toInt())

        // 8x8 alternating checkerboard with realistic pieces & Chess.com top-left rank digits
        for (r in 0 until 8) {
            val y0 = (bTop + r * sq).toInt()
            val y1 = (bTop + (r + 1) * sq).toInt().coerceAtMost(dsH)
            for (c in 0 until 8) {
                val x0 = (bLeft + c * sq).toInt()
                val x1 = (bLeft + (c + 1) * sq).toInt().coerceAtMost(dsW)
                val isLight = (r + c) % 2 == 0
                val sqColor = if (isLight) lightSqArgb else darkSqArgb
                paintRect(x0, y0, x1, y1, sqColor)

                // Chess.com draws rank digits '1'..'8' on top-left corner of file a (c == 0)
                if (drawRankDigitsTopLeft && c == 0) {
                    val labelColor = if (isLight) darkSqArgb else lightSqArgb
                    paintRect(
                        x0 + 1,
                        y0 + 1,
                        x0 + ((x1 - x0) * 0.24f).toInt().coerceAtLeast(3),
                        y0 + ((y1 - y0) * 0.28f).toInt().coerceAtLeast(3),
                        labelColor
                    )
                }

                // Draw piece center blob on ranks 0,1 (black) and 6,7 (white)
                if (r <= 1 || r >= 6) {
                    val pieceColor = if (r <= 1) 0xFF1F1F1F.toInt() else 0xFFF8F8F8.toInt()
                    val px0 = x0 + ((x1 - x0) * 0.28f).toInt()
                    val px1 = x0 + ((x1 - x0) * 0.72f).toInt()
                    val py0 = y0 + ((y1 - y0) * 0.25f).toInt()
                    val py1 = y0 + ((y1 - y0) * 0.80f).toInt()
                    paintRect(px0, py0, px1, py1, pieceColor)
                }
            }
        }

        return DownscaledLumaFrame(
            luma = luma,
            width = dsW,
            height = dsH,
            fullWidth = fullW,
            fullHeight = fullH,
            rgb = rgb
        )
    }

    @Test
    fun `validates board geometry rejecting non-square and undersized boxes`() {
        // Valid centered 1080x1080 board on 1080x2400 screen
        assertTrue(
            BoardAutoLocator.validateBoardGeometry(0, 420, 1080, 1080, 1080, 2400)
                is CalibrationGeometryResult.Valid
        )
        // Valid slight tolerance 1.05 aspect ratio, 80% width
        assertTrue(
            BoardAutoLocator.validateBoardGeometry(108, 400, 864, 830, 1080, 2400)
                is CalibrationGeometryResult.Valid
        )

        // Reject non-square aspect ratio (< 0.92 and > 1.08)
        assertTrue(
            BoardAutoLocator.validateBoardGeometry(0, 400, 1000, 750, 1080, 2400)
                is CalibrationGeometryResult.Invalid
        )
        assertTrue(
            BoardAutoLocator.validateBoardGeometry(0, 400, 750, 1000, 1080, 2400)
                is CalibrationGeometryResult.Invalid
        )

        // Reject undersized board (< 55% of 1080 = 594px)
        assertTrue(
            BoardAutoLocator.validateBoardGeometry(250, 500, 520, 520, 1080, 2400)
                is CalibrationGeometryResult.Invalid
        )

        // Reject out-of-bounds board
        assertTrue(
            BoardAutoLocator.validateBoardGeometry(-10, 400, 900, 900, 1080, 2400)
                is CalibrationGeometryResult.Invalid
        )
        assertTrue(
            BoardAutoLocator.validateBoardGeometry(0, 1600, 1080, 1080, 1080, 2400)
                is CalibrationGeometryResult.Invalid
        )
    }

    @Test
    fun `autoLocateBoard detects Chesscom themes with Firefox top and bottom toolbars`() {
        // 1. Classic Green/Cream with Firefox top toolbar and slight side padding (96% width)
        val classicGreen = buildSyntheticPhoneFrame(
            boardLeftFull = 22,
            boardTopFull = 520,
            boardSizeFull = 1036,
            lightSqArgb = 0xFFEEEED2.toInt(),
            darkSqArgb = 0xFF769656.toInt(),
            firefoxTopBarFull = 180
        )
        val locatedGreen = BoardAutoLocator.autoLocateBoard(classicGreen)
        assertNotNull("Expected classic green Chess.com board to be auto-located", locatedGreen)
        assertTrue("Expected top near 520 (±12px), got ${locatedGreen!!.top}", abs(locatedGreen.top - 520) <= 12)

        // 2. Chess.com Blue/Slate theme in Firefox Dark Mode with bottom address bar
        val blueDark = buildSyntheticPhoneFrame(
            boardLeftFull = 0,
            boardTopFull = 340,
            boardSizeFull = 1080,
            lightSqArgb = 0xFFDEE3E6.toInt(),
            darkSqArgb = 0xFF8CA2AD.toInt(),
            browserBgArgb = 0xFF15141A.toInt(),
            firefoxBottomBarFull = 200
        )
        val locatedBlue = BoardAutoLocator.autoLocateBoard(blueDark)
        assertNotNull("Expected blue dark-mode board to be auto-located", locatedBlue)
        assertTrue("Expected top near 340 (±12px), got ${locatedBlue!!.top}", abs(locatedBlue.top - 340) <= 12)

        // 3. Chess.com Brown Wood theme
        val brownWood = buildSyntheticPhoneFrame(
            boardLeftFull = 0,
            boardTopFull = 460,
            boardSizeFull = 1080,
            lightSqArgb = 0xFFF0D9B5.toInt(),
            darkSqArgb = 0xFFB58863.toInt()
        )
        val locatedBrown = BoardAutoLocator.autoLocateBoard(brownWood)
        assertNotNull("Expected brown wood board to be auto-located", locatedBrown)
        assertTrue("Expected top near 460 (±12px), got ${locatedBrown!!.top}", abs(locatedBrown.top - 460) <= 12)
    }

    @Test
    fun `locates online board accurately after vertical layout shift from bot calibration`() {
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
        assertNull(BoardAutoLocator.autoLocateBoard(blackFrame))

        val uiScreen = DownscaledLumaFrame(
            luma = FloatArray(270 * 600) { idx -> if ((idx / 270) % 40 < 20) 0.15f else 0.25f },
            width = 270,
            height = 600,
            fullWidth = 1080,
            fullHeight = 2400
        )
        assertFalse(BoardAutoLocator.isMostlyBlackFrame(uiScreen))
        assertNull(BoardAutoLocator.locateBoardVertically(uiScreen, 0, 1080))
        assertNull(BoardAutoLocator.autoLocateBoard(uiScreen))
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

    @Test
    fun `autoLocateBoard tolerates floating bubble overlapping right edge and tall pieces`() {
        val frame = buildSyntheticPhoneFrame(
            boardLeftFull = 0,
            boardTopFull = 440,
            boardSizeFull = 1080,
            lightSqArgb = 0xFFEEEED2.toInt(),
            darkSqArgb = 0xFF769656.toInt(),
            firefoxTopBarFull = 160
        )

        // Overlay a realistic 56dp Floating Bubble (~168px full -> 42px at scale=4) right over
        // the right edge of the board (covering parts of column h around ranks 3..5) plus a
        // wide piece base/crown on ranks 0 & 7.
        val bubbleArgb = 0xFF0F172A.toInt()
        val bubbleLuma = rgbToLuma(bubbleArgb)
        val dsW = frame.width
        val bx0 = (dsW - 44).coerceAtLeast(0)
        val bx1 = (dsW - 2).coerceAtLeast(bx0)
        val by0 = (440 + 300) / 4
        val by1 = by0 + 46
        for (y in by0 until by1.coerceAtMost(frame.height)) {
            val rowOff = y * dsW
            for (x in bx0 until bx1) {
                frame.rgb!![rowOff + x] = bubbleArgb
                frame.luma[rowOff + x] = bubbleLuma
            }
        }

        val located = BoardAutoLocator.autoLocateBoard(frame)
        assertNotNull("Expected board to be located despite floating bubble edge overlap", located)
        assertTrue(
            "Expected top near 440 (±12px), got ${located!!.top}",
            abs(located.top - 440) <= 12
        )
        assertTrue(
            "Expected size near 1080 (±24px), got ${located.size}",
            abs(located.size - 1080) <= 24
        )
    }
}

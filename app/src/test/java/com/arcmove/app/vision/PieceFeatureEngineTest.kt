package com.arcmove.app.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PieceFeatureEngineTest {

    companion object {
        private const val LIGHT_SQ = 0xFFEEEED2.toInt()
        private const val DARK_SQ = 0xFF769656.toInt()
        private const val YELLOW_HIGHLIGHT = 0xFFF6F669.toInt()
        private const val WHITE_FILL = 0xFFFAFAFA.toInt()
        private const val WHITE_OUTLINE = 0xFF1F1F1F.toInt()
        private const val BLACK_FILL = 0xFF1E1E1E.toInt()
        private const val BLACK_ACCENT = 0xFFD8D8D8.toInt()
    }

    /**
     * Renders a synthetic 24x24 square with realistic Chess.com-style white pieces (bright fill
     * + dark outline) and black pieces (dark fill + light accent) on any square background color.
     */
    private fun renderSquare(
        piece: PieceType,
        bgColor: Int,
        shiftX: Int = 0,
        shiftY: Int = 0
    ): IntArray {
        val dim = PieceFeatureEngine.SAMPLE_DIM
        val pixels = IntArray(dim * dim) { bgColor }
        if (piece == PieceType.EMPTY) return pixels

        val isWhite = piece.isWhite
        val fill = if (isWhite) WHITE_FILL else BLACK_FILL
        val outline = if (isWhite) WHITE_OUTLINE else BLACK_ACCENT

        // Build distinct 32x32 silhouette masks for P, N, B, R, Q, K (centered cleanly inside 32x32).
        val mask = Array(dim) { BooleanArray(dim) }
        fun fillRect(x0: Int, y0: Int, x1: Int, y1: Int) {
            val sx0 = (x0 * dim) / 24
            val sy0 = (y0 * dim) / 24
            val sx1 = ((x1 + 1) * dim) / 24 - 1
            val sy1 = ((y1 + 1) * dim) / 24 - 1
            for (y in sy0..sy1) {
                for (x in sx0..sx1) {
                    val tx = x + shiftX
                    val ty = y + shiftY
                    if (tx in 0 until dim && ty in 0 until dim) {
                        mask[ty][tx] = true
                    }
                }
            }
        }

        val kind = when (piece) {
            PieceType.WP, PieceType.BP -> 'P'
            PieceType.WN, PieceType.BN -> 'N'
            PieceType.WB, PieceType.BB -> 'B'
            PieceType.WR, PieceType.BR -> 'R'
            PieceType.WQ, PieceType.BQ -> 'Q'
            PieceType.WK, PieceType.BK -> 'K'
            PieceType.EMPTY -> ' '
        }

        when (kind) {
            'P' -> {
                fillRect(9, 7, 14, 11)   // round head
                fillRect(8, 12, 15, 16)  // body
                fillRect(6, 17, 17, 19)  // base
            }
            'R' -> {
                fillRect(5, 4, 7, 7)     // left battlement
                fillRect(10, 4, 13, 7)   // center battlement
                fillRect(16, 4, 18, 7)   // right battlement
                fillRect(6, 8, 17, 16)   // tower
                fillRect(5, 17, 18, 20)  // base
            }
            'N' -> {
                fillRect(7, 4, 15, 8)    // head & snout
                fillRect(6, 7, 11, 10)   // nose pointing left
                fillRect(10, 9, 17, 16)  // curved neck
                fillRect(6, 17, 18, 20)  // base
            }
            'B' -> {
                fillRect(11, 3, 12, 5)   // top finial
                fillRect(8, 6, 15, 12)   // mitre
                fillRect(7, 13, 16, 16)  // collar
                fillRect(6, 17, 17, 20)  // base
            }
            'Q' -> {
                fillRect(4, 5, 6, 9)     // crown spike 1
                fillRect(10, 3, 13, 9)   // crown spike 2
                fillRect(17, 5, 19, 9)   // crown spike 3
                fillRect(6, 10, 17, 16)  // dress
                fillRect(5, 17, 18, 20)  // base
            }
            'K' -> {
                fillRect(11, 2, 12, 7)   // vertical cross
                fillRect(9, 4, 14, 5)    // horizontal cross
                fillRect(6, 8, 17, 16)   // solid body
                fillRect(5, 17, 18, 20)  // base
            }
        }

        // Paint fill + 1px outline around mask boundary.
        for (y in 0 until dim) {
            for (x in 0 until dim) {
                if (!mask[y][x]) continue
                val isEdge = x == 0 || x == dim - 1 || y == 0 || y == dim - 1 ||
                    !mask[y - 1][x] || !mask[y + 1][x] || !mask[y][x - 1] || !mask[y][x + 1]
                pixels[y * dim + x] = if (isEdge) outline else fill
            }
        }
        return pixels
    }

    private fun renderBoardFeatures(
        board: Array<Array<PieceType>>,
        highlightedSquares: Set<Pair<Int, Int>> = emptySet(),
        shiftX: Int = 0,
        shiftY: Int = 0
    ): Array<Array<PieceFeatureEngine.SquareFeatures>> {
        return Array(8) { r ->
            Array(8) { c ->
                val bg = when {
                    (r to c) in highlightedSquares -> YELLOW_HIGHLIGHT
                    (r + c) % 2 == 0 -> LIGHT_SQ
                    else -> DARK_SQ
                }
                PieceFeatureEngine.extractFeatures(renderSquare(board[r][c], bg, shiftX, shiftY))
            }
        }
    }

    @Test
    fun `trains on starting board and classifies all 64 squares accurately`() {
        val start = BoardStateTracker.startingBoard()
        val features = renderBoardFeatures(start)
        val model = PieceFeatureEngine.trainFromStartingBoard(features)
        assertNotNull(model)

        val classified = PieceFeatureEngine.classifyBoardFeatures(features, model!!)
        assertEquals(64, PieceFeatureEngine.countStartingBoardMatches(classified))
    }

    @Test
    fun `correctly classifies White King and Queen on opposite square colors and yellow highlights`() {
        val start = BoardStateTracker.startingBoard()
        val model = PieceFeatureEngine.trainFromStartingBoard(renderBoardFeatures(start))!!

        // Move WK from dark e1 (7,4) to light f1 (7,5) with yellow highlight on e1 & f1,
        // move WQ from light d1 (7,3) to dark d4 (4,3), move BK from light e8 (0,4) to dark f8 (0,5),
        // and play 1. e4 with yellow highlight on empty origin e2 (6,4) & dest e4 (4,4).
        val moved = Array(8) { r -> start[r].copyOf() }
        moved[7][4] = PieceType.EMPTY
        moved[7][5] = PieceType.WK // White King now on LIGHT + YELLOW square!
        moved[7][3] = PieceType.EMPTY
        moved[4][3] = PieceType.WQ // White Queen now on DARK square!
        moved[0][4] = PieceType.EMPTY
        moved[0][5] = PieceType.BK // Black King now on DARK square!
        moved[6][4] = PieceType.EMPTY
        moved[4][4] = PieceType.WP // White Pawn on highlighted square

        val highlighted = setOf(7 to 4, 7 to 5, 6 to 4, 4 to 4)
        val classified = PieceFeatureEngine.classifyBoardFeatures(
            renderBoardFeatures(moved, highlightedSquares = highlighted),
            model
        )

        assertEquals(PieceType.EMPTY, classified[7][4]) // Yellow empty square stays EMPTY
        assertEquals(PieceType.EMPTY, classified[6][4]) // Yellow empty origin stays EMPTY
        assertEquals(PieceType.WK, classified[7][5])    // White King on yellow/light stays WK
        assertEquals(PieceType.WQ, classified[4][3])    // White Queen on dark stays WQ
        assertEquals(PieceType.BK, classified[0][5])    // Black King on dark stays BK
        assertEquals(PieceType.WP, classified[4][4])    // White Pawn on yellow stays WP

        var wkCount = 0
        var bkCount = 0
        for (r in 0 until 8) {
            for (c in 0 until 8) {
                if (classified[r][c] == PieceType.WK) wkCount++
                if (classified[r][c] == PieceType.BK) bkCount++
            }
        }
        assertEquals(1, wkCount)
        assertEquals(1, bkCount)
    }

    @Test
    fun `remains resilient to 1px calibration shift and preserves exact 2 kings`() {
        val start = BoardStateTracker.startingBoard()
        val model = PieceFeatureEngine.trainFromStartingBoard(renderBoardFeatures(start))!!

        val shifted = renderBoardFeatures(start, shiftX = 1, shiftY = 0)
        val classified = PieceFeatureEngine.classifyBoardFeatures(shifted, model)

        val matches = PieceFeatureEngine.countStartingBoardMatches(classified)
        assertTrue("Expected high accuracy under 1px shift, got $matches/64", matches >= 60)

        var wkCount = 0
        var bkCount = 0
        for (r in 0 until 8) {
            for (c in 0 until 8) {
                if (classified[r][c] == PieceType.WK) wkCount++
                if (classified[r][c] == PieceType.BK) bkCount++
            }
        }
        assertEquals(1, wkCount)
        assertEquals(1, bkCount)
    }

    @Test
    fun `distinguishes black pawn from white pawn even on bright light and yellow highlight squares`() {
        val start = BoardStateTracker.startingBoard()
        val model = PieceFeatureEngine.trainFromStartingBoard(renderBoardFeatures(start))!!

        // Move Black Pawn to light d5 (3,3) and yellow-highlighted e5 (3,4);
        // Move White Pawn to dark d4 (4,3) and yellow-highlighted e4 (4,4).
        val moved = Array(8) { r -> start[r].copyOf() }
        moved[1][3] = PieceType.EMPTY
        moved[3][3] = PieceType.BP // Black pawn on LIGHT square
        moved[1][4] = PieceType.EMPTY
        moved[3][4] = PieceType.BP // Black pawn on BRIGHT YELLOW highlight
        moved[6][3] = PieceType.EMPTY
        moved[4][3] = PieceType.WP // White pawn on DARK square
        moved[6][4] = PieceType.EMPTY
        moved[4][4] = PieceType.WP // White pawn on BRIGHT YELLOW highlight

        val highlighted = setOf(1 to 4, 3 to 4, 6 to 4, 4 to 4)
        val classified = PieceFeatureEngine.classifyBoardFeatures(
            renderBoardFeatures(moved, highlightedSquares = highlighted),
            model
        )

        assertEquals(PieceType.BP, classified[3][3])
        assertEquals(PieceType.BP, classified[3][4])
        assertEquals(PieceType.WP, classified[4][3])
        assertEquals(PieceType.WP, classified[4][4])
    }

    @Test
    fun `ignores Chesscom top-left rank digits and bottom-right file letters on empty squares`() {
        val start = BoardStateTracker.startingBoard()
        val model = PieceFeatureEngine.trainFromStartingBoard(renderBoardFeatures(start))!!

        // Paint high-contrast coordinate labels in top-left (x=1..5, y=1..6) and bottom-right
        // (x=26..30, y=25..30) on an EMPTY square — must remain classified as EMPTY!
        val dim = PieceFeatureEngine.SAMPLE_DIM
        val emptyWithLabels = IntArray(dim * dim) { LIGHT_SQ }
        for (y in 1..6) {
            for (x in 1..5) emptyWithLabels[y * dim + x] = DARK_SQ
        }
        for (y in 25..30) {
            for (x in 26..30) emptyWithLabels[y * dim + x] = DARK_SQ
        }

        val features = renderBoardFeatures(start)
        features[3][0] = PieceFeatureEngine.extractFeatures(emptyWithLabels) // empty a5 with rank digit
        val classified = PieceFeatureEngine.classifyBoardFeatures(features, model)
        assertEquals(PieceType.EMPTY, classified[3][0])
    }

    @Test
    fun `rejects inverted black-at-bottom starting board so auto-orientation flips to BLACK`() {
        val start = BoardStateTracker.startingBoard()
        // Rotate starting board 180° as seen when playing Black at bottom, without flipping to White POV.
        val inverted = Array(8) { r -> Array(8) { c -> start[7 - r][7 - c] } }
        val invertedFeatures = renderBoardFeatures(inverted)

        // Training with wrong orientation (dark pieces on bottom ranks 6..7) MUST return null
        // so AdaptiveTemplateClassifier flips cleanly to PlayerSide.BLACK.
        assertNull(PieceFeatureEngine.trainFromStartingBoard(invertedFeatures))

        // Once rotated 180° to canonical White-at-bottom POV, training succeeds cleanly.
        val corrected = Array(8) { r -> Array(8) { c -> invertedFeatures[7 - r][7 - c] } }
        val model = PieceFeatureEngine.trainFromStartingBoard(corrected)
        assertNotNull(model)
        val classified = PieceFeatureEngine.classifyBoardFeatures(corrected, model!!)
        assertEquals(64, PieceFeatureEngine.countStartingBoardMatches(classified))
    }
}

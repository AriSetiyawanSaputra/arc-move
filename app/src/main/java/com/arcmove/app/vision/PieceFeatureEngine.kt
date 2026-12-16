package com.arcmove.app.vision

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure Kotlin feature extraction and template-matching engine for 24x24 inner-cropped
 * chess squares (zero Android framework imports for full JVM unit testing).
 *
 * Design highlights:
 * 1. **Empty vs Occupied:** Uses luminance edge gradient energy (`edgeEnergy`), which is near-zero
 *    on flat Light, Dark, and bright Yellow-highlighted empty squares, and strong on every piece.
 * 2. **White vs Black Piece Separation:** Uses the median luminance of the inner 10x10 core
 *    (`centerMedianLuma`) calibrated directly from the 16 White vs 16 Black starting pieces.
 *    Unlike corner-subtraction weighting, the center core ALWAYS samples the solid interior of
 *    the piece — immune to dark outlines on light squares and yellow highlights.
 * 3. **Piece Shape (6 same-color classes):** Combines sharp L2-normalized edge gradients (`grad`)
 *    with 3x3 smoothed edge gradients (`gradSmooth`) for resilience to 1-3px calibration offset.
 * 4. **King Disambiguation:** Applies a chess-legal post-pass (max 1 WK, 1 BK) using confidence
 *    margin when two high-scoring pieces (e.g., King vs Queen) are close, while rejecting non-chess
 *    screens via a minimum confidence floor.
 */
object PieceFeatureEngine {

    const val SAMPLE_DIM = 32
    const val FEATURE_SIZE = SAMPLE_DIM * SAMPLE_DIM
    const val PIECE_CLASS_COUNT = 12 // WP..WK (0..5), BP..BK (6..11)

    // Inner 8x8 torso core (x=12..19, y=13..20 = 64 pixels) sits squarely inside the solid body
    // of every chess piece at 32x32 resolution, excluding outer outlines and square corners.
    private const val CORE_X_MIN = 12
    private const val CORE_X_MAX = 19
    private const val CORE_Y_MIN = 13
    private const val CORE_Y_MAX = 20
    private const val CORE_SIZE = (CORE_X_MAX - CORE_X_MIN + 1) * (CORE_Y_MAX - CORE_Y_MIN + 1)

    // Scanline interior mask bounds for background-invariant White vs Black separation at 32x32
    // (critical for narrow Pawns on bright Light / Yellow-highlighted Chess.com squares).
    private const val SCAN_Y_MIN = 5
    private const val SCAN_Y_MAX = 27
    private const val SCAN_X_MIN = 3
    private const val SCAN_X_MAX = 28
    private const val BG_DIFF_THRESHOLD = 0.12f
    private const val MIN_INTERIOR_PIXELS = 12

    // Coordinate label mask pockets at 32x32 (Chess.com draws rank digits '1'..'8' in top-left
    // and file letters 'a'..'h' in bottom-right). Masking them eliminates false edge energy.
    private const val COORD_TL_X_MAX = 6
    private const val COORD_TL_Y_MAX = 7
    private const val COORD_BR_X_MIN = 25
    private const val COORD_BR_Y_MIN = 24

    private const val GRAD_SMOOTH_WEIGHT = 0.60f
    private const val GRAD_SHARP_WEIGHT = 0.40f
    private const val DEFAULT_EMPTY_EDGE_CUTOFF = 0.040f
    private const val MIN_ORIENTATION_LUMA_GAP = 0.10f
    private const val MIN_KING_CONFIDENCE = 0.38f

    data class SquareFeatures(
        val grad: FloatArray,
        val gradSmooth: FloatArray,
        val edgeEnergy: Float,
        val centerMedianLuma: Float
    )

    data class PieceTemplate(
        val pieceType: PieceType,
        val grad: FloatArray,
        val gradSmooth: FloatArray,
        val centerMedianLuma: Float,
        val edgeEnergy: Float
    )

    data class CalibratedModel(
        val templates: List<PieceTemplate>,
        val emptyEdgeCutoff: Float,
        val whiteBlackLumaCutoff: Float
    )

    /**
     * Extracts background-invariant features from a 24x24 ARGB pixel array.
     */
    fun extractFeatures(argbPixels: IntArray): SquareFeatures {
        require(argbPixels.size == FEATURE_SIZE) {
            "Expected $FEATURE_SIZE pixels, got ${argbPixels.size}"
        }

        val rArr = FloatArray(FEATURE_SIZE)
        val gArr = FloatArray(FEATURE_SIZE)
        val bArr = FloatArray(FEATURE_SIZE)
        val luma = FloatArray(FEATURE_SIZE)
        for (i in 0 until FEATURE_SIZE) {
            val px = argbPixels[i]
            val r = ((px ushr 16) and 0xFF) / 255f
            val g = ((px ushr 8) and 0xFF) / 255f
            val b = (px and 0xFF) / 255f
            rArr[i] = r
            gArr[i] = g
            bArr[i] = b
            luma[i] = 0.299f * r + 0.587f * g + 0.114f * b
        }

        // Background-subtracted scanline interior median luminance separates White vs Black
        // pieces cleanly even for narrow Pawns on bright Light/Yellow Chess.com squares.
        val centerMedianLuma = computePieceInteriorMedianLuma(rArr, gArr, bArr, luma)

        // Edge gradient magnitude on luminance (always positive regardless of light/dark square).
        // Excludes tiny top-left (rank '1'..'8') and bottom-right (file 'a'..'h') coordinate pockets
        // so empty squares and pieces on edge files/ranks never get distorted by Chess.com labels.
        val grad = FloatArray(FEATURE_SIZE)
        var energySum = 0f
        var energyPixels = 0
        for (y in 0 until SAMPLE_DIM) {
            val yUp = max(0, y - 1)
            val yDown = min(SAMPLE_DIM - 1, y + 1)
            for (x in 0 until SAMPLE_DIM) {
                if (isCoordinateLabelCorner(x, y)) {
                    grad[y * SAMPLE_DIM + x] = 0f
                    continue
                }
                val xLeft = max(0, x - 1)
                val xRight = min(SAMPLE_DIM - 1, x + 1)
                val dx = luma[y * SAMPLE_DIM + xRight] - luma[y * SAMPLE_DIM + xLeft]
                val dy = luma[yDown * SAMPLE_DIM + x] - luma[yUp * SAMPLE_DIM + x]
                val mag = abs(dx) + abs(dy)
                grad[y * SAMPLE_DIM + x] = mag
                energySum += mag
                energyPixels++
            }
        }
        val meanEdgeEnergy = if (energyPixels > 0) energySum / energyPixels.toFloat() else 0f

        // 3x3 smoothed gradient provides resilience against 1-3px calibration drift.
        val gradSmooth = FloatArray(FEATURE_SIZE)
        for (y in 0 until SAMPLE_DIM) {
            val y0 = max(0, y - 1)
            val y1 = min(SAMPLE_DIM - 1, y + 1)
            for (x in 0 until SAMPLE_DIM) {
                val x0 = max(0, x - 1)
                val x1 = min(SAMPLE_DIM - 1, x + 1)
                var sum = 0f
                var cnt = 0
                for (yy in y0..y1) {
                    val rowOff = yy * SAMPLE_DIM
                    for (xx in x0..x1) {
                        sum += grad[rowOff + xx]
                        cnt++
                    }
                }
                gradSmooth[y * SAMPLE_DIM + x] = sum / cnt.toFloat()
            }
        }

        l2NormalizeInPlace(grad)
        l2NormalizeInPlace(gradSmooth)

        return SquareFeatures(
            grad = grad,
            gradSmooth = gradSmooth,
            edgeEnergy = meanEdgeEnergy,
            centerMedianLuma = centerMedianLuma
        )
    }

    /**
     * Trains a [CalibratedModel] from an 8x8 grid of [SquareFeatures] normalized to standard
     * White-at-bottom orientation (`features[0]` = rank 8, `features[7]` = rank 1).
     */
    fun trainFromStartingBoard(features: Array<Array<SquareFeatures>>): CalibratedModel? {
        if (features.size != 8 || features.any { it.size != 8 }) return null

        val startBoard = BoardStateTracker.startingBoard()
        val gradSums = Array(PIECE_CLASS_COUNT) { FloatArray(FEATURE_SIZE) }
        val smoothSums = Array(PIECE_CLASS_COUNT) { FloatArray(FEATURE_SIZE) }
        val lumaSums = FloatArray(PIECE_CLASS_COUNT)
        val energySums = FloatArray(PIECE_CLASS_COUNT)
        val counts = IntArray(PIECE_CLASS_COUNT)

        val emptyEnergies = ArrayList<Float>(32)
        val pieceEnergies = ArrayList<Float>(32)
        val whiteCenterLumas = ArrayList<Float>(16)
        val blackCenterLumas = ArrayList<Float>(16)

        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val piece = startBoard[r][c]
                val f = features[r][c]
                if (piece == PieceType.EMPTY) {
                    emptyEnergies.add(f.edgeEnergy)
                } else {
                    val idx = piece.ordinal - 1
                    val gAcc = gradSums[idx]
                    val sAcc = smoothSums[idx]
                    for (i in 0 until FEATURE_SIZE) {
                        gAcc[i] += f.grad[i]
                        sAcc[i] += f.gradSmooth[i]
                    }
                    lumaSums[idx] += f.centerMedianLuma
                    energySums[idx] += f.edgeEnergy
                    counts[idx]++
                    pieceEnergies.add(f.edgeEnergy)
                    if (piece.isWhite) {
                        whiteCenterLumas.add(f.centerMedianLuma)
                    } else {
                        blackCenterLumas.add(f.centerMedianLuma)
                    }
                }
            }
        }

        val templates = ArrayList<PieceTemplate>(PIECE_CLASS_COUNT)
        for (idx in 0 until PIECE_CLASS_COUNT) {
            val count = counts[idx]
            if (count <= 0) return null
            val inv = 1f / count.toFloat()

            val avgGrad = FloatArray(FEATURE_SIZE) { i -> gradSums[idx][i] * inv }
            val avgSmooth = FloatArray(FEATURE_SIZE) { i -> smoothSums[idx][i] * inv }
            l2NormalizeInPlace(avgGrad)
            l2NormalizeInPlace(avgSmooth)

            templates.add(
                PieceTemplate(
                    pieceType = PieceType.fromIndex(idx + 1),
                    grad = avgGrad,
                    gradSmooth = avgSmooth,
                    centerMedianLuma = lumaSums[idx] * inv,
                    edgeEnergy = energySums[idx] * inv
                )
            )
        }

        // Percentile-based empty cutoff resists stray coordinate digits and legal-move dots.
        emptyEnergies.sort()
        pieceEnergies.sort()
        val p75Empty = emptyEnergies[(emptyEnergies.size * 3 / 4).coerceIn(0, emptyEnergies.lastIndex)]
        val p90Empty = emptyEnergies[(emptyEnergies.size * 9 / 10).coerceIn(0, emptyEnergies.lastIndex)]
        val p10Piece = pieceEnergies[(pieceEnergies.size / 10).coerceIn(0, pieceEnergies.lastIndex)]
        val emptyCutoff = if (p10Piece > p75Empty * 1.15f) {
            val baseCutoff = p75Empty + (p10Piece - p75Empty) * 0.45f
            val dotResistantFloor = max(baseCutoff, p90Empty * 1.35f)
            min(dotResistantFloor, p10Piece * 0.82f)
        } else {
            DEFAULT_EMPTY_EDGE_CUTOFF
        }

        // Theme-calibrated midpoint between White piece core brightness and Black piece core brightness.
        // On a properly oriented White-at-bottom starting board, White pieces (rows 6-7) MUST be
        // distinctly brighter than Black pieces (rows 0-1). Rejecting inverted orientation here
        // ensures auto-flip to PlayerSide.BLACK works reliably when the user plays Black!
        whiteCenterLumas.sort()
        blackCenterLumas.sort()
        val whiteMed = whiteCenterLumas[whiteCenterLumas.size / 2]
        val blackMed = blackCenterLumas[blackCenterLumas.size / 2]
        if (whiteMed <= blackMed + MIN_ORIENTATION_LUMA_GAP) {
            return null
        }
        val colorCutoff = (whiteMed + blackMed) * 0.5f

        return CalibratedModel(
            templates = templates,
            emptyEdgeCutoff = emptyCutoff,
            whiteBlackLumaCutoff = colorCutoff
        )
    }

    /**
     * Classifies an 8x8 grid of [SquareFeatures] (already in standard White-at-bottom orientation)
     * into 13 [PieceType] classes with same-color filtering and chess-legal King disambiguation.
     */
    fun classifyBoardFeatures(
        features: Array<Array<SquareFeatures>>,
        model: CalibratedModel
    ): Array<Array<PieceType>> {
        val board = Array(8) { Array(8) { PieceType.EMPTY } }
        val whiteTemplates = model.templates.filter { it.pieceType.isWhite }
        val blackTemplates = model.templates.filter { it.pieceType.isBlack }
        if (whiteTemplates.size != 6 || blackTemplates.size != 6) return board

        // Store per-square 6-class scores for King disambiguation if needed.
        val whiteSquareScores = mutableListOf<ScoredSquare>()
        val blackSquareScores = mutableListOf<ScoredSquare>()

        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val sq = features[r][c]
                if (sq.edgeEnergy < model.emptyEdgeCutoff) {
                    board[r][c] = PieceType.EMPTY
                    continue
                }

                val isWhite = sq.centerMedianLuma >= model.whiteBlackLumaCutoff
                val isBackRank = (r == 0 || r == 7)
                // Pawns can never exist on rank 1 or rank 8; excluding them prevents illegal FENs
                // that cause Stockfish to abort.
                val basePool = if (isWhite) whiteTemplates else blackTemplates
                val pool = if (isBackRank) {
                    basePool.filter { it.pieceType != PieceType.WP && it.pieceType != PieceType.BP }
                } else {
                    basePool
                }
                val scored = pool.map { tmpl ->
                    val smoothCos = dotProduct(sq.gradSmooth, tmpl.gradSmooth)
                    val sharpCos = dotProduct(sq.grad, tmpl.grad)
                    val score = GRAD_SMOOTH_WEIGHT * smoothCos + GRAD_SHARP_WEIGHT * sharpCos
                    tmpl.pieceType to score
                }.sortedByDescending { it.second }

                board[r][c] = scored.first().first
                val entry = ScoredSquare(r, c, scored)
                if (isWhite) {
                    whiteSquareScores.add(entry)
                } else {
                    blackSquareScores.add(entry)
                }
            }
        }

        // Disambiguate close King vs Queen/Bishop matches so exactly 1 WK and 1 BK are kept
        // whenever a legitimate chess board is present.
        disambiguateKing(board, whiteSquareScores, PieceType.WK)
        disambiguateKing(board, blackSquareScores, PieceType.BK)

        return board
    }

    /**
     * Evaluates self-consistency accuracy (0..64) when classifying the starting board itself.
     */
    fun countStartingBoardMatches(classified: Array<Array<PieceType>>): Int {
        val expected = BoardStateTracker.startingBoard()
        var matches = 0
        for (r in 0 until 8) {
            for (c in 0 until 8) {
                if (classified[r][c] == expected[r][c]) matches++
            }
        }
        return matches
    }

    private data class ScoredSquare(
        val row: Int,
        val col: Int,
        val rankedScores: List<Pair<PieceType, Float>>
    ) {
        fun scoreFor(type: PieceType): Float = rankedScores.firstOrNull { it.first == type }?.second ?: 0f
        fun bestNonKing(): Pair<PieceType, Float> = rankedScores.first { it.first != PieceType.WK && it.first != PieceType.BK }
    }

    private fun disambiguateKing(
        board: Array<Array<PieceType>>,
        sameColorSquares: List<ScoredSquare>,
        kingType: PieceType
    ) {
        if (sameColorSquares.isEmpty()) return

        val kingSquares = sameColorSquares.filter { board[it.row][it.col] == kingType }
        when {
            kingSquares.size > 1 -> {
                // Keep the square with the strongest margin for King over its best non-King alternative.
                val bestKing = kingSquares.maxByOrNull { sq ->
                    sq.scoreFor(kingType) - sq.bestNonKing().second
                }
                for (sq in kingSquares) {
                    if (sq != bestKing) {
                        board[sq.row][sq.col] = sq.bestNonKing().first
                    }
                }
            }

            kingSquares.isEmpty() -> {
                // Promote the highest King-scoring square ONLY if it exceeds the confidence floor
                // (prevents hallucinating a King on non-chess screens).
                val bestCandidate = sameColorSquares.maxByOrNull { it.scoreFor(kingType) }
                if (bestCandidate != null && bestCandidate.scoreFor(kingType) >= MIN_KING_CONFIDENCE) {
                    board[bestCandidate.row][bestCandidate.col] = kingType
                }
            }
        }
    }

    private fun isCoordinateLabelCorner(x: Int, y: Int): Boolean {
        return (x <= COORD_TL_X_MAX && y <= COORD_TL_Y_MAX) ||
            (x >= COORD_BR_X_MIN && y >= COORD_BR_Y_MIN)
    }

    private fun computePieceInteriorMedianLuma(
        rArr: FloatArray,
        gArr: FloatArray,
        bArr: FloatArray,
        luma: FloatArray
    ): Float {
        // Sample clean TOP-RIGHT and BOTTOM-LEFT corners (100% free of Chess.com's top-left
        // rank digits '1'..'8' and bottom-right file letters 'a'..'h').
        val cornerR = FloatArray(32)
        val cornerG = FloatArray(32)
        val cornerB = FloatArray(32)
        var cIdx = 0
        for (y in 0..3) {
            val rowOff = y * SAMPLE_DIM
            for (x in (SAMPLE_DIM - 4) until SAMPLE_DIM) {
                val i = rowOff + x
                cornerR[cIdx] = rArr[i]
                cornerG[cIdx] = gArr[i]
                cornerB[cIdx] = bArr[i]
                cIdx++
            }
        }
        for (y in (SAMPLE_DIM - 4) until SAMPLE_DIM) {
            val rowOff = y * SAMPLE_DIM
            for (x in 0..3) {
                val i = rowOff + x
                cornerR[cIdx] = rArr[i]
                cornerG[cIdx] = gArr[i]
                cornerB[cIdx] = bArr[i]
                cIdx++
            }
        }
        cornerR.sort()
        cornerG.sort()
        cornerB.sort()
        val bgR = cornerR[16]
        val bgG = cornerG[16]
        val bgB = cornerB[16]

        val interiorLumas = FloatArray((SCAN_Y_MAX - SCAN_Y_MIN + 1) * (SCAN_X_MAX - SCAN_X_MIN + 1))
        var count = 0
        for (y in SCAN_Y_MIN..SCAN_Y_MAX) {
            val rowOff = y * SAMPLE_DIM
            var leftEdge = -1
            for (x in SCAN_X_MIN..SCAN_X_MAX) {
                val i = rowOff + x
                val dist = abs(rArr[i] - bgR) + abs(gArr[i] - bgG) + abs(bArr[i] - bgB)
                if (dist >= BG_DIFF_THRESHOLD) {
                    leftEdge = x
                    break
                }
            }
            if (leftEdge < 0) continue

            var rightEdge = -1
            for (x in SCAN_X_MAX downTo leftEdge) {
                val i = rowOff + x
                val dist = abs(rArr[i] - bgR) + abs(gArr[i] - bgG) + abs(bArr[i] - bgB)
                if (dist >= BG_DIFF_THRESHOLD) {
                    rightEdge = x
                    break
                }
            }
            if (rightEdge - leftEdge >= 2) {
                for (x in (leftEdge + 1) until rightEdge) {
                    interiorLumas[count++] = luma[rowOff + x]
                }
            }
        }

        if (count >= MIN_INTERIOR_PIXELS) {
            interiorLumas.sort(0, count)
            return interiorLumas[count / 2]
        }

        val coreLumas = FloatArray(CORE_SIZE)
        var coreIdx = 0
        for (y in CORE_Y_MIN..CORE_Y_MAX) {
            val rowOffset = y * SAMPLE_DIM
            for (x in CORE_X_MIN..CORE_X_MAX) {
                coreLumas[coreIdx++] = luma[rowOffset + x]
            }
        }
        coreLumas.sort()
        return coreLumas[CORE_SIZE / 2]
    }

    private fun l2NormalizeInPlace(vec: FloatArray) {
        var sumSq = 0f
        for (v in vec) sumSq += v * v
        val norm = sqrt(sumSq)
        if (norm > 1e-6f) {
            val inv = 1f / norm
            for (i in vec.indices) vec[i] *= inv
        }
    }

    private fun dotProduct(a: FloatArray, b: FloatArray): Float {
        var sum = 0f
        for (i in a.indices) sum += a[i] * b[i]
        return sum
    }
}

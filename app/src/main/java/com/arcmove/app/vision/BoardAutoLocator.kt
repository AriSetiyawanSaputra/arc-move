package com.arcmove.app.vision

import com.arcmove.app.model.PlayerSide
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Downscaled frame buffer (pure Kotlin, zero Android imports).
 * Optional [rgb] ARGB array enables chroma-aware checkerboard scoring across all Chess.com
 * web themes (green/cream, brown, blue, gray, Firefox dark mode).
 */
data class DownscaledLumaFrame(
    val luma: FloatArray,
    val width: Int,
    val height: Int,
    val fullWidth: Int,
    val fullHeight: Int,
    val rgb: IntArray? = null
) {
    val scaleX: Float get() = fullWidth.toFloat() / width.toFloat()
    val scaleY: Float get() = fullHeight.toFloat() / height.toFloat()
}

/**
 * Pure Kotlin result of locating the 8x8 chess board on screen.
 */
data class LocatedBoardCandidate(
    val left: Int,
    val top: Int,
    val size: Int,
    val confidence: Float,
    val height: Int = size
)

sealed class CalibrationGeometryResult {
    data object Valid : CalibrationGeometryResult()
    data class Invalid(val reason: String) : CalibrationGeometryResult()
}

/**
 * Pure Kotlin automatic 8x8 chess board locator hardened for **Chess.com on Firefox Android**:
 *
 * 1. **Theme & Dark-Mode Resilience:** Combines luminance + RGB chroma checkerboard contrast
 *    (handling green/cream, brown, blue, gray, and Firefox dark mode cleanly).
 * 2. **Chess.com Coordinate-Label Avoidance:** Samples 3 clean interior-edge anchor points per
 *    square (top-right, bottom-left, top-mid) instead of only top-left where Chess.com renders
 *    rank digits `1..8`.
 * 3. **Symmetric 8x8 Grid + Firefox Toolbar Offset:** Sweeps multiple realistic centered widths
 *    (`100%..84%` of screen width) across the full vertical span regardless of whether Firefox's
 *    address bar is at the top or bottom, verifying both 8-row and 8-column checkerboard symmetry.
 * 4. **Strict Geometry Validation:** Enforces square aspect ratio (`0.92 <= w/h <= 1.08`),
 *    minimum board width (`>= 55%` of screen width), and full screen-bounds containment.
 */
object BoardAutoLocator {

    private const val MIN_CONFIDENCE = 0.15f
    private const val MIN_EDGE_ROW_CONTRAST = 0.032f
    const val MIN_ASPECT_RATIO = 0.92f
    const val MAX_ASPECT_RATIO = 1.08f
    const val MIN_SCREEN_WIDTH_RATIO = 0.55f

    /**
     * Validates that a calibrated board rectangle satisfies strict geometric invariants:
     * - Square aspect ratio: `0.92f <= (width / height) <= 1.08f`
     * - Proportional width: `width >= screenWidth * 0.55f`
     * - Fully contained within screen bounds with positive 8x8 dimensions
     */
    fun validateBoardGeometry(
        left: Int,
        top: Int,
        width: Int,
        height: Int,
        screenWidth: Int,
        screenHeight: Int
    ): CalibrationGeometryResult {
        if (screenWidth <= 0 || screenHeight <= 0) {
            return CalibrationGeometryResult.Invalid("Dimensi layar tidak valid.")
        }
        if (width <= 0 || height <= 0) {
            return CalibrationGeometryResult.Invalid("Ukuran kotak papan harus positif.")
        }
        if (left < 0 || top < 0 || left + width > screenWidth || top + height > screenHeight) {
            return CalibrationGeometryResult.Invalid("Kotak papan keluar dari batas layar.")
        }

        val aspectRatio = width.toFloat() / height.toFloat()
        if (aspectRatio < MIN_ASPECT_RATIO || aspectRatio > MAX_ASPECT_RATIO) {
            return CalibrationGeometryResult.Invalid(
                "Rasio aspek papan tidak persegi (${String.format("%.2f", aspectRatio)}; wajib 0.92..1.08)."
            )
        }

        val widthRatio = width.toFloat() / screenWidth.toFloat()
        if (widthRatio < MIN_SCREEN_WIDTH_RATIO) {
            return CalibrationGeometryResult.Invalid(
                "Ukuran papan terlalu kecil (${(widthRatio * 100).roundToInt()}% lebar layar; minimal 55%)."
            )
        }

        if (width < 64 || height < 64) {
            return CalibrationGeometryResult.Invalid("Resolusi papan terlalu kecil untuk grid 8×8.")
        }

        return CalibrationGeometryResult.Valid
    }

    /**
     * Full automatic 8x8 board search across Chess.com web layouts in Firefox Android
     * (works even without any prior manual calibration hint).
     */
    fun autoLocateBoard(
        frame: DownscaledLumaFrame,
        hintLeftFull: Int = 0,
        hintSizeFull: Int = 0
    ): LocatedBoardCandidate? {
        if (frame.width < 32 || frame.height < 32) return null

        val candidateSpans = LinkedHashSet<Pair<Int, Int>>()

        // 1. If a previous hint exists, test it first.
        if (hintSizeFull > 0) {
            val hintLeftDs = (hintLeftFull / frame.scaleX).roundToInt().coerceIn(0, frame.width - 16)
            val hintSizeDs = (hintSizeFull / frame.scaleX).roundToInt().coerceIn(24, frame.width - hintLeftDs)
            candidateSpans.add(hintLeftDs to hintSizeDs)
        }

        // 2. Sweep centered widths in fine 1% steps from 100% down to 80% (plus narrower tablet/
        //    padded web widths down to 60%) so Chess.com board borders in Firefox align to ±2px.
        val widthPercents = intArrayOf(
            100, 99, 98, 97, 96, 95, 94, 93, 92, 91, 90,
            89, 88, 87, 86, 85, 84, 83, 82, 81, 80,
            76, 72, 68, 64, 60
        )
        for (pct in widthPercents) {
            val sideDs = ((frame.width * pct) / 100f).roundToInt().coerceIn(24, frame.width)
            val xStart = ((frame.width - sideDs) / 2).coerceAtLeast(0)
            candidateSpans.add(xStart to sideDs)
        }

        var bestCandidate: LocatedBoardCandidate? = null
        var bestSpanDs: Pair<Int, Int>? = null
        for ((xStart, boardSideDs) in candidateSpans) {
            if (boardSideDs > frame.height - 2) continue
            val candidate = scanForWidth(frame, xStart, boardSideDs) ?: continue
            val geomCheck = validateBoardGeometry(
                left = candidate.left,
                top = candidate.top,
                width = candidate.size,
                height = candidate.height,
                screenWidth = frame.fullWidth,
                screenHeight = frame.fullHeight
            )
            if (geomCheck !is CalibrationGeometryResult.Valid) continue

            if (bestCandidate == null || candidate.confidence > bestCandidate.confidence) {
                bestCandidate = candidate
                bestSpanDs = xStart to boardSideDs
            }
        }

        // 3. Fine horizontal & size refinement (±2 downscaled pixels) around the winning span to
        //    snap tightly onto the exact 8x8 border (eliminating asymmetric Firefox padding drift).
        if (bestCandidate != null && bestSpanDs != null) {
            val (baseX, baseSide) = bestSpanDs
            for (dx in -2..2) {
                for (ds in -2..2) {
                    if (dx == 0 && ds == 0) continue
                    val xTry = baseX + dx
                    val sideTry = baseSide + ds
                    if (xTry < 0 || sideTry < 24 || xTry + sideTry > frame.width || sideTry > frame.height - 2) {
                        continue
                    }
                    val refined = scanForWidth(frame, xTry, sideTry) ?: continue
                    val geomCheck = validateBoardGeometry(
                        left = refined.left,
                        top = refined.top,
                        width = refined.size,
                        height = refined.height,
                        screenWidth = frame.fullWidth,
                        screenHeight = frame.fullHeight
                    )
                    if (geomCheck is CalibrationGeometryResult.Valid &&
                        refined.confidence > (bestCandidate?.confidence ?: Float.NEGATIVE_INFINITY)
                    ) {
                        bestCandidate = refined
                    }
                }
            }
        }

        return bestCandidate?.takeIf { it.confidence >= MIN_CONFIDENCE }
    }

    /**
     * Scans vertically across [frame] using the known calibrated board width/left (plus
     * full-screen and Firefox-margin width fallbacks) and returns the highest-scoring
     * geometrically valid 8x8 board location, or null if no confident checkerboard is present.
     */
    fun locateBoardVertically(
        frame: DownscaledLumaFrame,
        calibratedLeftFull: Int,
        calibratedSizeFull: Int
    ): LocatedBoardCandidate? {
        if (frame.width < 32 || frame.height < 32 || calibratedSizeFull <= 0) return null
        return autoLocateBoard(
            frame = frame,
            hintLeftFull = calibratedLeftFull,
            hintSizeFull = calibratedSizeFull
        )
    }

    /**
     * Checks whether a downscaled frame is virtually all-black (e.g., screen off or FLAG_SECURE).
     */
    fun isMostlyBlackFrame(frame: DownscaledLumaFrame): Boolean {
        if (frame.luma.isEmpty()) return true
        var brightPixels = 0
        val step = max(1, frame.luma.size / 1000)
        var sampled = 0
        var i = 0
        while (i < frame.luma.size) {
            if (frame.luma[i] > 0.04f) brightPixels++
            sampled++
            i += step
        }
        return sampled == 0 || (brightPixels.toFloat() / sampled.toFloat()) < 0.02f
    }

    /**
     * Auto-detects whether an 8x8 starting board is oriented with White at the bottom
     * ([PlayerSide.WHITE]) or Black at the bottom ([PlayerSide.BLACK]) from raw visual-order
     * (top-to-bottom) square features.
     *
     * Returns null if the board does not look like a starting position (16 top + 32 middle empty + 16 bottom).
     */
    fun detectStartingOrientation(
        visualFeatures: Array<Array<PieceFeatureEngine.SquareFeatures>>,
        emptyEdgeCutoff: Float
    ): PlayerSide? {
        if (visualFeatures.size != 8 || visualFeatures.any { it.size != 8 }) return null

        var topOccupied = 0
        var middleEmpty = 0
        var bottomOccupied = 0
        var topLumaSum = 0f
        var bottomLumaSum = 0f

        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val f = visualFeatures[r][c]
                val isOccupied = f.edgeEnergy >= emptyEdgeCutoff
                when (r) {
                    0, 1 -> if (isOccupied) {
                        topOccupied++
                        topLumaSum += f.centerMedianLuma
                    }
                    2, 3, 4, 5 -> if (!isOccupied) {
                        middleEmpty++
                    }
                    6, 7 -> if (isOccupied) {
                        bottomOccupied++
                        bottomLumaSum += f.centerMedianLuma
                    }
                }
            }
        }

        // Require clear starting-board occupancy pattern (tolerant to 1-2 noisy squares).
        if (topOccupied < 13 || bottomOccupied < 13 || middleEmpty < 26) {
            return null
        }

        val topMeanLuma = topLumaSum / topOccupied.toFloat()
        val bottomMeanLuma = bottomLumaSum / bottomOccupied.toFloat()
        if (abs(bottomMeanLuma - topMeanLuma) < 0.15f) {
            return null
        }

        return if (bottomMeanLuma > topMeanLuma) PlayerSide.WHITE else PlayerSide.BLACK
    }

    private fun scanForWidth(
        frame: DownscaledLumaFrame,
        xStart: Int,
        boardSideDs: Int
    ): LocatedBoardCandidate? {
        val w = frame.width
        val h = frame.height
        val xEnd = min(w, xStart + boardSideDs)
        val spanW = xEnd - xStart
        if (spanW < 24 || boardSideDs >= h) return null

        // 1. Precompute 1D horizontal edge profile across the candidate board width.
        val rowEdge = FloatArray(h)
        for (y in 1 until h) {
            var sum = 0f
            val rowCurr = y * w
            val rowPrev = (y - 1) * w
            for (x in xStart until xEnd) {
                sum += abs(frame.luma[rowCurr + x] - frame.luma[rowPrev + x])
            }
            rowEdge[y] = sum / spanW.toFloat()
        }

        val sq = boardSideDs / 8f
        val maxY = h - boardSideDs
        var bestY = -1
        var bestScore = Float.NEGATIVE_INFINITY

        // Coarse pass (step 2) then fine pass (±3 around best) for sub-2ms speed.
        for (y0 in 0..maxY step 2) {
            val score = scoreCandidateY(frame, rowEdge, xStart, y0, sq)
            if (score > bestScore) {
                bestScore = score
                bestY = y0
            }
        }

        if (bestY < 0) return null

        val fineStart = max(0, bestY - 3)
        val fineEnd = min(maxY, bestY + 3)
        for (y0 in fineStart..fineEnd) {
            val score = scoreCandidateY(frame, rowEdge, xStart, y0, sq)
            if (score > bestScore) {
                bestScore = score
                bestY = y0
            }
        }

        if (bestScore < MIN_CONFIDENCE) return null

        val fullLeft = (xStart * frame.scaleX).roundToInt().coerceIn(0, frame.fullWidth - 1)
        val fullTop = (bestY * frame.scaleY).roundToInt().coerceIn(0, frame.fullHeight - 1)
        val fullSize = (boardSideDs * frame.scaleX).roundToInt()
            .coerceAtMost(min(frame.fullWidth - fullLeft, frame.fullHeight - fullTop))

        return LocatedBoardCandidate(
            left = fullLeft,
            top = fullTop,
            size = fullSize,
            confidence = bestScore,
            height = fullSize
        )
    }

    private fun scoreCandidateY(
        frame: DownscaledLumaFrame,
        rowEdge: FloatArray,
        xStart: Int,
        y0: Int,
        sq: Float
    ): Float {
        val w = frame.width
        val h = frame.height

        // A. Periodic 7 horizontal grid boundary strength vs row-center strength.
        var lineSum = 0f
        for (k in 1..7) {
            val y = (y0 + k * sq).roundToInt().coerceIn(1, h - 2)
            lineSum += max(rowEdge[y], max(rowEdge[y - 1], rowEdge[y + 1]))
        }
        val meanLineEdge = lineSum / 7f

        var midSum = 0f
        for (r in 0 until 8) {
            val yMid = (y0 + (r + 0.5f) * sq).roundToInt().coerceIn(1, h - 1)
            midSum += rowEdge[yMid]
        }
        val meanMidEdge = midSum / 8f
        val periodicity = (meanLineEdge - meanMidEdge * 0.65f).coerceAtLeast(0f)

        // B. Symmetric 8x8 alternating checkerboard polarity across BOTH rows and columns.
        //    Samples 3 guaranteed piece-free upper-margin points per square:
        //      p1 = (0.88, 0.12) far top-right (free of pieces, rank digits, and file letters)
        //      p2 = (0.88, 0.24) upper-right margin
        //      p3 = (0.12, 0.24) upper-left margin below rank digit '1'..'8'
        //    This avoids large Rook/Queen/King bases & crowns on ranks 0 and 7.
        val cellLuma = Array(8) { FloatArray(8) }
        val cellChromaDiff = FloatArray(8)
        val rgb = frame.rgb

        for (r in 0 until 8) {
            val sqTop = y0 + r * sq
            var evenR = 0f
            var evenG = 0f
            var evenB = 0f
            var oddR = 0f
            var oddG = 0f
            var oddB = 0f

            for (c in 0 until 8) {
                val sqLeft = xStart + c * sq
                val p1x = (sqLeft + sq * 0.88f).roundToInt().coerceIn(0, w - 1)
                val p1y = (sqTop + sq * 0.12f).roundToInt().coerceIn(0, h - 1)
                val p2x = (sqLeft + sq * 0.88f).roundToInt().coerceIn(0, w - 1)
                val p2y = (sqTop + sq * 0.24f).roundToInt().coerceIn(0, h - 1)
                val p3x = (sqLeft + sq * 0.12f).roundToInt().coerceIn(0, w - 1)
                val p3y = (sqTop + sq * 0.24f).roundToInt().coerceIn(0, h - 1)

                val l1 = frame.luma[p1y * w + p1x]
                val l2 = frame.luma[p2y * w + p2x]
                val l3 = frame.luma[p3y * w + p3x]
                cellLuma[r][c] = median3(l1, l2, l3)

                if (rgb != null && rgb.size == w * h) {
                    val px = rgb[p1y * w + p1x]
                    val cr = ((px ushr 16) and 0xFF) / 255f
                    val cg = ((px ushr 8) and 0xFF) / 255f
                    val cb = (px and 0xFF) / 255f
                    if ((r + c) % 2 == 0) {
                        evenR += cr; evenG += cg; evenB += cb
                    } else {
                        oddR += cr; oddG += cg; oddB += cb
                    }
                }
            }
            if (rgb != null && rgb.size == w * h) {
                val dr = abs(evenR - oddR) * 0.25f
                val dg = abs(evenG - oddG) * 0.25f
                val db = abs(evenB - oddB) * 0.25f
                cellChromaDiff[r] = (dr + dg + db) / 3f
            }
        }

        val rowAlts = FloatArray(8)
        var signedSum = 0f
        for (r in 0 until 8) {
            var evenSum = 0f
            var oddSum = 0f
            for (c in 0 until 8) {
                if ((r + c) % 2 == 0) evenSum += cellLuma[r][c] else oddSum += cellLuma[r][c]
            }
            val alt = (evenSum - oddSum) * 0.25f
            rowAlts[r] = alt
            signedSum += alt
        }

        val polarity = if (signedSum >= 0f) 1f else -1f
        var consistentRowCount = 0
        var consistentAltSum = 0f
        for (r in 0 until 8) {
            val aligned = max(rowAlts[r] * polarity, cellChromaDiff[r])
            if (aligned > MIN_EDGE_ROW_CONTRAST) {
                consistentRowCount++
                consistentAltSum += aligned
            }
        }

        // Verify symmetric 8-column polarity too (rejects horizontal banners or non-8x8 grids).
        var consistentColCount = 0
        for (c in 0 until 8) {
            var evenSum = 0f
            var oddSum = 0f
            for (r in 0 until 8) {
                if ((r + c) % 2 == 0) evenSum += cellLuma[r][c] else oddSum += cellLuma[r][c]
            }
            val colAligned = (evenSum - oddSum) * 0.25f * polarity
            if (colAligned > MIN_EDGE_ROW_CONTRAST) {
                consistentColCount++
            }
        }

        // Require BOTH top rank (r=0) and bottom rank (r=7) + symmetric columns so the locator
        // never locks 1 rank too high or too low into Firefox address bars or Chess.com clock bars,
        // while staying tolerant when the Floating Bubble overlaps 1 edge square.
        val topAligned = max(rowAlts[0] * polarity, cellChromaDiff[0])
        val bottomAligned = max(rowAlts[7] * polarity, cellChromaDiff[7])
        if (topAligned < MIN_EDGE_ROW_CONTRAST ||
            bottomAligned < MIN_EDGE_ROW_CONTRAST ||
            consistentRowCount < 6 ||
            consistentColCount < 5
        ) {
            return 0f
        }

        val meanAlt = consistentAltSum / 8f
        val edgeAnchorBonus = min(topAligned, bottomAligned) * 1.4f
        return periodicity * 1.2f + meanAlt * 1.6f + edgeAnchorBonus
    }

    private fun median3(a: Float, b: Float, c: Float): Float {
        return max(min(a, b), min(max(a, b), c))
    }
}

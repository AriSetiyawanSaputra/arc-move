package com.arcmove.app.vision

import com.arcmove.app.model.PlayerSide
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Downscaled grayscale frame buffer (pure Kotlin, zero Android imports).
 */
data class DownscaledLumaFrame(
    val luma: FloatArray,
    val width: Int,
    val height: Int,
    val fullWidth: Int,
    val fullHeight: Int
) {
    val scaleX: Float get() = fullWidth.toFloat() / width.toFloat()
    val scaleY: Float get() = fullHeight.toFloat() / height.toFloat()
}

/**
 * Pure Kotlin result of locating the 8x8 chess board vertically on screen.
 */
data class LocatedBoardCandidate(
    val left: Int,
    val top: Int,
    val size: Int,
    val confidence: Float
)

/**
 * Pure Kotlin automatic 8x8 chess board locator designed to recover instantly when the
 * chess app shifts the board vertically between Bot mode and Online match mode
 * (e.g., Chess.com bot speech banner vs online clock header).
 *
 * Detection signal:
 * 1. Periodic 7 internal horizontal grid lines spaced at `side / 8`.
 * 2. Alternating Light/Dark checkerboard polarity across all 8 ranks (including strict
 *    verification on both top rank 8 and bottom rank 1 so the detector never locks 1 rank
 *    too high or too low into player/clock bars).
 */
object BoardAutoLocator {

    private const val MIN_CONFIDENCE = 0.22f
    private const val MIN_EDGE_ROW_CONTRAST = 0.06f

    /**
     * Scans vertically across [frame] using the known calibrated board width/left (plus
     * full-screen width fallback) and returns the highest-scoring 8x8 board location, or null
     * if no confident checkerboard is present on screen.
     */
    fun locateBoardVertically(
        frame: DownscaledLumaFrame,
        calibratedLeftFull: Int,
        calibratedSizeFull: Int
    ): LocatedBoardCandidate? {
        if (frame.width < 32 || frame.height < 32 || calibratedSizeFull <= 0) return null

        // Candidate widths: primarily the user's calibrated board width; also try full screen width
        // in case online mode stretches edge-to-edge differently from bot mode.
        val candidateSpans = mutableListOf<Pair<Int, Int>>()
        val calLeftDs = (calibratedLeftFull / frame.scaleX).roundToInt().coerceIn(0, frame.width - 16)
        val calSizeDs = (calibratedSizeFull / frame.scaleX).roundToInt().coerceIn(24, frame.width - calLeftDs)
        candidateSpans.add(calLeftDs to calSizeDs)

        if (calSizeDs < frame.width - 4) {
            candidateSpans.add(0 to frame.width)
        }

        var bestCandidate: LocatedBoardCandidate? = null

        for ((xStart, boardSideDs) in candidateSpans) {
            if (boardSideDs > frame.height - 2) continue
            val candidate = scanForWidth(frame, xStart, boardSideDs) ?: continue
            if (bestCandidate == null || candidate.confidence > bestCandidate.confidence) {
                bestCandidate = candidate
            }
        }

        return bestCandidate?.takeIf { it.confidence >= MIN_CONFIDENCE }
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
            confidence = bestScore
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

        // B. Alternating Light/Dark checkerboard polarity across all 8 rows (sampling clean
        // top-left corner inside each square so pieces in the center don't distort background color).
        val rowAlts = FloatArray(8)
        var signedSum = 0f
        val cornerOffsetX = max(1f, sq * 0.14f)
        val cornerOffsetY = max(1f, sq * 0.14f)

        for (r in 0 until 8) {
            val sy = (y0 + r * sq + cornerOffsetY).roundToInt().coerceIn(0, h - 1)
            var evenSum = 0f
            var oddSum = 0f
            for (c in 0 until 8) {
                val sx = (xStart + c * sq + cornerOffsetX).roundToInt().coerceIn(0, w - 1)
                val lum = frame.luma[sy * w + sx]
                if ((r + c) % 2 == 0) {
                    evenSum += lum
                } else {
                    oddSum += lum
                }
            }
            val alt = (evenSum - oddSum) * 0.25f // difference of means (4 even - 4 odd)
            rowAlts[r] = alt
            signedSum += alt
        }

        // Determine consistent global checkerboard polarity (+1 if (0,0) is light, -1 if dark).
        val polarity = if (signedSum >= 0f) 1f else -1f
        var consistentRowCount = 0
        var consistentAltSum = 0f
        for (r in 0 until 8) {
            val aligned = rowAlts[r] * polarity
            if (aligned > MIN_EDGE_ROW_CONTRAST) {
                consistentRowCount++
                consistentAltSum += aligned
            }
        }

        // Require BOTH top rank (r=0) and bottom rank (r=7) to exhibit matching checkerboard
        // polarity so the locator cannot lock 1 rank too high or too low into player bars.
        val topAligned = rowAlts[0] * polarity
        val bottomAligned = rowAlts[7] * polarity
        if (topAligned < MIN_EDGE_ROW_CONTRAST || bottomAligned < MIN_EDGE_ROW_CONTRAST || consistentRowCount < 7) {
            return 0f
        }

        val meanAlt = consistentAltSum / 8f
        val edgeAnchorBonus = min(topAligned, bottomAligned) * 1.4f
        return periodicity * 1.2f + meanAlt * 1.6f + edgeAnchorBonus
    }
}


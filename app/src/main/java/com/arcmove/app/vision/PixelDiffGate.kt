package com.arcmove.app.vision

import android.graphics.Bitmap
import kotlin.math.abs

/**
 * Chess-aware 8x8 per-square luminance diff gate (32x32 thumbnail = 4x4 block per square).
 *
 * Key improvements over whole-board mean diff:
 * 1. **Per-square max diff (`maxSquareDiff`):** A single 1-square pawn move alters only 2/64
 *    squares (~3% of board area), which gets diluted below whole-board mean thresholds, but
 *    produces a strong ~20-80 diff inside those 2 squares.
 * 2. **Fixed anchor baseline:** `baselineThumbnail` is ONLY updated on initial capture or when
 *    a significant change is actually detected — preventing multi-frame animations from silently
 *    drifting the baseline and swallowing moves.
 */
class PixelDiffGate(
    private val maxSquareDiffThreshold: Float = DEFAULT_MAX_SQUARE_DIFF_THRESHOLD
) {

    private var baselineThumbnail: IntArray? = null

    /**
     * Captures [boardBitmap] as the fixed RGB reference baseline without signaling a change.
     */
    fun setBaseline(boardBitmap: Bitmap) {
        if (boardBitmap.isRecycled || boardBitmap.width <= 0 || boardBitmap.height <= 0) return
        baselineThumbnail = extractRgbThumbnail(boardBitmap)
    }

    /**
     * Non-mutating check against the locked [baselineThumbnail].
     * Unlike [hasSignificantChange], this NEVER overwrites [baselineThumbnail] when returning `true`,
     * preventing tap-select / drag frames from corrupting a locked `P0 + arrows` baseline.
     */
    fun hasChangedFromBaseline(
        boardBitmap: Bitmap,
        squareDiffThreshold: Float = maxSquareDiffThreshold
    ): Boolean {
        val baseline = baselineThumbnail ?: return false
        if (boardBitmap.isRecycled || boardBitmap.width <= 0 || boardBitmap.height <= 0) return false
        val current = extractRgbThumbnail(boardBitmap)
        return computeMaxSquareRgbDiff(baseline, current) >= squareDiffThreshold
    }

    /**
     * Returns a non-mutating count of how many of the 64 chess squares in [boardBitmap]
     * differ from the stored RGB baseline by at least [squareDiffThreshold] (0..255 channel scale).
     * Returns 0 if no baseline is set.
     */
    fun countChangedSquaresFromBaseline(
        boardBitmap: Bitmap,
        squareDiffThreshold: Float = maxSquareDiffThreshold
    ): Int {
        val baseline = baselineThumbnail ?: return 0
        if (boardBitmap.isRecycled || boardBitmap.width <= 0 || boardBitmap.height <= 0) return 0
        val current = extractRgbThumbnail(boardBitmap)
        return countChangedRgbSquares(baseline, current, squareDiffThreshold)
    }

    /**
     * Compares [boardBitmap] against the fixed [baselineThumbnail].
     * Returns true on the first frame or when ANY of the 64 squares changes by at least
     * [maxSquareDiffThreshold] (0..255 RGB channel scale). Updates [baselineThumbnail] ONLY when
     * returning true.
     */
    fun hasSignificantChange(boardBitmap: Bitmap): Boolean {
        if (boardBitmap.isRecycled || boardBitmap.width <= 0 || boardBitmap.height <= 0) {
            return false
        }

        val current = extractRgbThumbnail(boardBitmap)
        val baseline = baselineThumbnail
        if (baseline == null || baseline.size != current.size) {
            baselineThumbnail = current
            return true
        }

        val maxSquareDiff = computeMaxSquareRgbDiff(baseline, current)
        if (maxSquareDiff >= maxSquareDiffThreshold) {
            baselineThumbnail = current
            return true
        }
        return false
    }

    fun reset() {
        baselineThumbnail = null
    }

    /**
     * Strict 8x8 inner-ROI extraction returning 32x32 ARGB pixels (4x4 per chess square).
     * Preserves full RGB channels so Chess.com's yellow last-move highlight (`#F6F669` vs `#EEEED2`,
     * Blue diff = 105 vs Luma diff = 6) and same-color 2-square pawn pushes (`e2-e4`) are detected
     * with ~17x stronger signal than grayscale luminance alone.
     */
    private fun extractRgbThumbnail(source: Bitmap): IntArray {
        val pixels = IntArray(THUMB_DIM * THUMB_DIM)
        var innerCrop: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            val insetX = (source.width * ROI_OUTER_INSET_RATIO).toInt().coerceAtLeast(0)
            val insetY = (source.height * ROI_OUTER_INSET_RATIO).toInt().coerceAtLeast(0)
            val cropW = source.width - insetX * 2
            val cropH = source.height - insetY * 2
            val roiSource = if (insetX > 0 && insetY > 0 && cropW >= THUMB_DIM && cropH >= THUMB_DIM) {
                Bitmap.createBitmap(source, insetX, insetY, cropW, cropH).also { innerCrop = it }
            } else {
                source
            }
            scaled = Bitmap.createScaledBitmap(roiSource, THUMB_DIM, THUMB_DIM, true)
            scaled.getPixels(pixels, 0, THUMB_DIM, 0, 0, THUMB_DIM, THUMB_DIM)
        } finally {
            if (scaled != null && scaled !== innerCrop && scaled !== source && !scaled.isRecycled) {
                scaled.recycle()
            }
            if (innerCrop != null && innerCrop !== source && !innerCrop!!.isRecycled) {
                innerCrop!!.recycle()
            }
        }
        return pixels
    }

    companion object {
        const val THUMB_DIM = 32
        private const val ROI_OUTER_INSET_RATIO = 0.02f
        private const val CELL_DIM = THUMB_DIM / 8 // 4x4 pixels per chess square
        private const val CELL_PIXELS = CELL_DIM * CELL_DIM
        private const val DEFAULT_MAX_SQUARE_DIFF_THRESHOLD = 10.0f

        /**
         * Pure Kotlin computation of the maximum mean luminance change across all 64 chess
         * squares (each represented by a 4x4 block in a 32x32 thumbnail).
         */
        fun computeMaxSquareDiff(a: IntArray, b: IntArray): Float {
            if (a.size != THUMB_DIM * THUMB_DIM || b.size != THUMB_DIM * THUMB_DIM) return 0f

            var maxDiff = 0f
            for (sqRow in 0 until 8) {
                val yStart = sqRow * CELL_DIM
                for (sqCol in 0 until 8) {
                    val xStart = sqCol * CELL_DIM
                    var sum = 0
                    for (dy in 0 until CELL_DIM) {
                        val rowOffset = (yStart + dy) * THUMB_DIM + xStart
                        for (dx in 0 until CELL_DIM) {
                            sum += abs(a[rowOffset + dx] - b[rowOffset + dx])
                        }
                    }
                    val squareMean = sum.toFloat() / CELL_PIXELS.toFloat()
                    if (squareMean > maxDiff) {
                        maxDiff = squareMean
                    }
                }
            }
            return maxDiff
        }

        /**
         * Pure Kotlin count of how many of the 64 chess squares changed mean luminance by at least
         * [squareDiffThreshold] between two 32x32 thumbnails.
         * A legal chess move ALWAYS alters >= 2 squares (origin + destination).
         */
        fun countChangedSquares(
            a: IntArray,
            b: IntArray,
            squareDiffThreshold: Float
        ): Int {
            if (a.size != THUMB_DIM * THUMB_DIM || b.size != THUMB_DIM * THUMB_DIM) return 0

            var changed = 0
            for (sqRow in 0 until 8) {
                val yStart = sqRow * CELL_DIM
                for (sqCol in 0 until 8) {
                    val xStart = sqCol * CELL_DIM
                    var sum = 0
                    for (dy in 0 until CELL_DIM) {
                        val rowOffset = (yStart + dy) * THUMB_DIM + xStart
                        for (dx in 0 until CELL_DIM) {
                            sum += abs(a[rowOffset + dx] - b[rowOffset + dx])
                        }
                    }
                    val squareMean = sum.toFloat() / CELL_PIXELS.toFloat()
                    if (squareMean >= squareDiffThreshold) {
                        changed++
                    }
                }
            }
            return changed
        }

        /**
         * Pure Kotlin RGB per-square diff on 32x32 ARGB thumbnails: for each 4x4 square block,
         * averages `max(|dR|, |dG|, |dB|)` across its 16 pixels and returns the maximum across
         * all 64 squares. Detects yellow highlights on light squares (`#F6F669` vs `#EEEED2`)
         * and same-color 2-square pawn moves (`e2-e4`) effortlessly.
         */
        fun computeMaxSquareRgbDiff(aArgb: IntArray, bArgb: IntArray): Float {
            if (aArgb.size != THUMB_DIM * THUMB_DIM || bArgb.size != THUMB_DIM * THUMB_DIM) return 0f

            var maxDiff = 0f
            for (sqRow in 0 until 8) {
                val yStart = sqRow * CELL_DIM
                for (sqCol in 0 until 8) {
                    val xStart = sqCol * CELL_DIM
                    var sum = 0
                    for (dy in 0 until CELL_DIM) {
                        val rowOffset = (yStart + dy) * THUMB_DIM + xStart
                        for (dx in 0 until CELL_DIM) {
                            val pa = aArgb[rowOffset + dx]
                            val pb = bArgb[rowOffset + dx]
                            val dr = abs(((pa ushr 16) and 0xFF) - ((pb ushr 16) and 0xFF))
                            val dg = abs(((pa ushr 8) and 0xFF) - ((pb ushr 8) and 0xFF))
                            val db = abs((pa and 0xFF) - (pb and 0xFF))
                            val maxCh = if (dr >= dg && dr >= db) dr else if (dg >= db) dg else db
                            sum += maxCh
                        }
                    }
                    val squareMean = sum.toFloat() / CELL_PIXELS.toFloat()
                    if (squareMean > maxDiff) {
                        maxDiff = squareMean
                    }
                }
            }
            return maxDiff
        }

        /**
         * Pure Kotlin RGB count of how many of the 64 chess squares changed mean max-RGB-channel
         * difference by at least [squareDiffThreshold] (0..255 scale).
         */
        fun countChangedRgbSquares(
            aArgb: IntArray,
            bArgb: IntArray,
            squareDiffThreshold: Float
        ): Int {
            if (aArgb.size != THUMB_DIM * THUMB_DIM || bArgb.size != THUMB_DIM * THUMB_DIM) return 0

            var changed = 0
            for (sqRow in 0 until 8) {
                val yStart = sqRow * CELL_DIM
                for (sqCol in 0 until 8) {
                    val xStart = sqCol * CELL_DIM
                    var sum = 0
                    for (dy in 0 until CELL_DIM) {
                        val rowOffset = (yStart + dy) * THUMB_DIM + xStart
                        for (dx in 0 until CELL_DIM) {
                            val pa = aArgb[rowOffset + dx]
                            val pb = bArgb[rowOffset + dx]
                            val dr = abs(((pa ushr 16) and 0xFF) - ((pb ushr 16) and 0xFF))
                            val dg = abs(((pa ushr 8) and 0xFF) - ((pb ushr 8) and 0xFF))
                            val db = abs((pa and 0xFF) - (pb and 0xFF))
                            val maxCh = if (dr >= dg && dr >= db) dr else if (dg >= db) dg else db
                            sum += maxCh
                        }
                    }
                    val squareMean = sum.toFloat() / CELL_PIXELS.toFloat()
                    if (squareMean >= squareDiffThreshold) {
                        changed++
                    }
                }
            }
            return changed
        }
    }
}

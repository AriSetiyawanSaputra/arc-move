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
     * Captures [boardBitmap] as the fixed reference baseline without signaling a change.
     */
    fun setBaseline(boardBitmap: Bitmap) {
        if (boardBitmap.isRecycled || boardBitmap.width <= 0 || boardBitmap.height <= 0) return
        baselineThumbnail = extractLumaThumbnail(boardBitmap)
    }

    /**
     * Compares [boardBitmap] against the fixed [baselineThumbnail].
     * Returns true on the first frame or when ANY of the 64 squares changes by at least
     * [maxSquareDiffThreshold] (0..255 luma scale). Updates [baselineThumbnail] ONLY when
     * returning true.
     */
    fun hasSignificantChange(boardBitmap: Bitmap): Boolean {
        if (boardBitmap.isRecycled || boardBitmap.width <= 0 || boardBitmap.height <= 0) {
            return false
        }

        val current = extractLumaThumbnail(boardBitmap)
        val baseline = baselineThumbnail
        if (baseline == null || baseline.size != current.size) {
            baselineThumbnail = current
            return true
        }

        val maxSquareDiff = computeMaxSquareDiff(baseline, current)
        if (maxSquareDiff >= maxSquareDiffThreshold) {
            baselineThumbnail = current
            return true
        }
        return false
    }

    fun reset() {
        baselineThumbnail = null
    }

    private fun extractLumaThumbnail(source: Bitmap): IntArray {
        val pixels = IntArray(THUMB_DIM * THUMB_DIM)
        var scaled: Bitmap? = null
        try {
            scaled = Bitmap.createScaledBitmap(source, THUMB_DIM, THUMB_DIM, false)
            scaled.getPixels(pixels, 0, THUMB_DIM, 0, 0, THUMB_DIM, THUMB_DIM)
        } finally {
            if (scaled != null && scaled !== source && !scaled.isRecycled) {
                scaled.recycle()
            }
        }

        return IntArray(pixels.size) { i ->
            val px = pixels[i]
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            (r * 77 + g * 150 + b * 29) ushr 8
        }
    }

    companion object {
        const val THUMB_DIM = 32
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
    }
}

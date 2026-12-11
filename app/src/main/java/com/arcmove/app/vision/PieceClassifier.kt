package com.arcmove.app.vision

import android.graphics.Bitmap
import com.arcmove.app.model.PlayerSide

/**
 * Contract for classifying a cropped 8x8 chess board bitmap into a normalized 8x8 matrix
 * of 13 [PieceType] classes (standard White-at-bottom orientation: row 0 = rank 8, row 7 = rank 1).
 */
interface PieceClassifier {

    /**
     * Returns true when this classifier is ready to produce valid piece classifications
     * (either ONNX model loaded or AdaptiveTemplate calibrated).
     */
    val isReady: Boolean

    /**
     * Human-readable name of the active classification backend (e.g., "ONNX" or "AdaptiveTemplate").
     */
    val backendName: String

    /**
     * Classifies the 64 squares of [boardBitmap] and normalizes output orientation using [playerSide].
     * Implementations MUST recycle any temporary bitmaps created internally and MUST NOT recycle [boardBitmap].
     */
    fun classifyBoard(boardBitmap: Bitmap, playerSide: PlayerSide): Array<Array<PieceType>>
}

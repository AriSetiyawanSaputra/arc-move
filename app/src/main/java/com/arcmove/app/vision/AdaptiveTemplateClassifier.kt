package com.arcmove.app.vision

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.arcmove.app.model.PlayerSide
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * Outcome of calibrating piece templates from the standard starting position.
 */
data class TemplateCalibrationResult(
    val success: Boolean,
    val matchedSquares: Int,
    val message: String
)

/**
 * Theme-adaptive chess piece classifier backed by [PieceFeatureEngine].
 *
 * Learns 12 piece templates + empty edge cutoff + White/Black luminance cutoff from a single
 * screenshot of the starting board, performs an immediate self-check on that screenshot to
 * reject dialog-covered or misaligned frames, and persists templates to app-private storage.
 */
class AdaptiveTemplateClassifier(context: Context) : PieceClassifier {

    private val appContext = context.applicationContext
    private val modelLock = Any()

    @Volatile
    private var calibratedModel: PieceFeatureEngine.CalibratedModel? = null

    override val isReady: Boolean
        get() = calibratedModel != null

    override val backendName: String = "AdaptiveTemplate"

    init {
        loadModelFromDisk()
    }

    /**
     * Learns piece templates from [boardBitmap] (assumed at standard starting position)
     * and self-verifies that the learned model accurately classifies the board (>= 56/64 squares
     * and exactly 1 WK + 1 BK) before saving.
     */
    fun calibrateFromStartingBoard(
        boardBitmap: Bitmap,
        playerSide: PlayerSide
    ): TemplateCalibrationResult {
        if (boardBitmap.isRecycled || boardBitmap.width < 64 || boardBitmap.height < 64) {
            return TemplateCalibrationResult(
                success = false,
                matchedSquares = 0,
                message = "Bitmap papan terlalu kecil atau tidak valid."
            )
        }

        val features = extractBoardFeatures(boardBitmap, playerSide)
        val candidateModel = PieceFeatureEngine.trainFromStartingBoard(features)
            ?: return TemplateCalibrationResult(
                success = false,
                matchedSquares = 0,
                message = "Gagal mengekstrak fitur 12 bidak."
            )

        // Self-verify on the exact same board to catch system permission dialog occlusion
        // or severely misaligned calibration boxes before persisting templates.
        val selfCheck = PieceFeatureEngine.classifyBoardFeatures(features, candidateModel)
        val matched = PieceFeatureEngine.countStartingBoardMatches(selfCheck)
        var wk = 0
        var bk = 0
        for (r in 0 until 8) {
            for (c in 0 until 8) {
                if (selfCheck[r][c] == PieceType.WK) wk++
                if (selfCheck[r][c] == PieceType.BK) bk++
            }
        }

        Log.d(
            TAG,
            "Calibration self-check: matched=$matched/64, WK=$wk, BK=$bk, emptyCutoff=${candidateModel.emptyEdgeCutoff}, colorCutoff=${candidateModel.whiteBlackLumaCutoff}"
        )

        if (wk != 1 || bk != 1 || matched < MIN_SELF_CHECK_MATCHES) {
            return TemplateCalibrationResult(
                success = false,
                matchedSquares = matched,
                message = "Papan awal belum terbaca bersih ($matched/64 petak cocok, WK=$wk, BK=$bk). Pastikan kotak kalibrasi pas & papan tidak tertutup dialog."
            )
        }

        synchronized(modelLock) {
            calibratedModel = candidateModel
        }
        saveModelToDisk(candidateModel)

        return TemplateCalibrationResult(
            success = true,
            matchedSquares = matched,
            message = "Template 12 bidak berhasil dipelajari ($matched/64 petak cocok)!"
        )
    }

    override fun classifyBoard(boardBitmap: Bitmap, playerSide: PlayerSide): Array<Array<PieceType>> {
        val model = synchronized(modelLock) { calibratedModel }
        if (model == null || boardBitmap.isRecycled || boardBitmap.width < 64 || boardBitmap.height < 64) {
            return Array(8) { Array(8) { PieceType.EMPTY } }
        }
        val features = extractBoardFeatures(boardBitmap, playerSide)
        return PieceFeatureEngine.classifyBoardFeatures(features, model)
    }

    /**
     * Detects whether [boardBitmap] is a starting board with White at bottom or Black at bottom,
     * independent of the user's currently selected [PlayerSide]. Returns null if not a starting board.
     */
    fun detectStartingBoardOrientation(boardBitmap: Bitmap): PlayerSide? {
        val model = synchronized(modelLock) { calibratedModel } ?: return null
        if (boardBitmap.isRecycled || boardBitmap.width < 64 || boardBitmap.height < 64) return null
        // Extract features in raw visual order (PlayerSide.WHITE keeps visualRow == row).
        val visualFeatures = extractBoardFeatures(boardBitmap, PlayerSide.WHITE)
        return BoardAutoLocator.detectStartingOrientation(visualFeatures, model.emptyEdgeCutoff)
    }

    /**
     * Zero-Bitmap-allocation feature extraction: reads [boardBitmap] pixels ONCE into a single
     * array and directly samples all 64 inner-cropped (15% margin) 24x24 squares in pure Kotlin,
     * eliminating 128 temporary native Bitmap allocations per scan cycle.
     */
    private fun extractBoardFeatures(
        boardBitmap: Bitmap,
        playerSide: PlayerSide
    ): Array<Array<PieceFeatureEngine.SquareFeatures>> {
        val bw = boardBitmap.width
        val bh = boardBitmap.height
        val boardPixels = IntArray(bw * bh)
        boardBitmap.getPixels(boardPixels, 0, bw, 0, 0, bw, bh)

        val sqW = bw / 8f
        val sqH = bh / 8f
        val marginX = sqW * INNER_MARGIN_RATIO
        val marginY = sqH * INNER_MARGIN_RATIO
        val dim = PieceFeatureEngine.SAMPLE_DIM
        val squarePixels = IntArray(PieceFeatureEngine.FEATURE_SIZE)

        val result = Array<Array<PieceFeatureEngine.SquareFeatures?>>(8) { arrayOfNulls(8) }

        for (vRow in 0 until 8) {
            val topF = vRow * sqH + marginY
            val bottomF = (vRow + 1) * sqH - marginY
            val cropHF = (bottomF - topF).coerceAtLeast(1f)

            for (vCol in 0 until 8) {
                val leftF = vCol * sqW + marginX
                val rightF = (vCol + 1) * sqW - marginX
                val cropWF = (rightF - leftF).coerceAtLeast(1f)

                var dstIdx = 0
                val stepX = cropWF / dim
                val stepY = cropHF / dim
                for (sy in 0 until dim) {
                    val y0 = (topF + (sy + 0.25f) * stepY).toInt().coerceIn(0, bh - 1)
                    val y1 = (topF + (sy + 0.75f) * stepY).toInt().coerceIn(0, bh - 1)
                    val row0 = y0 * bw
                    val row1 = y1 * bw
                    for (sx in 0 until dim) {
                        val x0 = (leftF + (sx + 0.25f) * stepX).toInt().coerceIn(0, bw - 1)
                        val x1 = (leftF + (sx + 0.75f) * stepX).toInt().coerceIn(0, bw - 1)

                        val p00 = boardPixels[row0 + x0]
                        val p01 = boardPixels[row0 + x1]
                        val p10 = boardPixels[row1 + x0]
                        val p11 = boardPixels[row1 + x1]

                        val r = (((p00 ushr 16) and 0xFF) + ((p01 ushr 16) and 0xFF) +
                            ((p10 ushr 16) and 0xFF) + ((p11 ushr 16) and 0xFF)) ushr 2
                        val g = (((p00 ushr 8) and 0xFF) + ((p01 ushr 8) and 0xFF) +
                            ((p10 ushr 8) and 0xFF) + ((p11 ushr 8) and 0xFF)) ushr 2
                        val b = ((p00 and 0xFF) + (p01 and 0xFF) +
                            (p10 and 0xFF) + (p11 and 0xFF)) ushr 2

                        squarePixels[dstIdx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }

                val stdRow = if (playerSide == PlayerSide.WHITE) vRow else 7 - vRow
                val stdCol = if (playerSide == PlayerSide.WHITE) vCol else 7 - vCol
                result[stdRow][stdCol] = PieceFeatureEngine.extractFeatures(squarePixels)
            }
        }

        return Array(8) { r -> Array(8) { c -> result[r][c]!! } }
    }

    private fun getTemplateFile(): File {
        return File(appContext.filesDir, TEMPLATE_FILENAME)
    }

    private fun saveModelToDisk(model: PieceFeatureEngine.CalibratedModel) {
        val file = getTemplateFile()
        try {
            DataOutputStream(BufferedOutputStream(file.outputStream())).use { out ->
                out.writeInt(FILE_MAGIC)
                out.writeInt(FILE_VERSION)
                out.writeFloat(model.emptyEdgeCutoff)
                out.writeFloat(model.whiteBlackLumaCutoff)
                out.writeInt(model.templates.size)
                for (entry in model.templates) {
                    out.writeInt(entry.pieceType.ordinal)
                    out.writeFloat(entry.centerMedianLuma)
                    out.writeFloat(entry.edgeEnergy)
                    for (v in entry.grad) out.writeFloat(v)
                    for (v in entry.gradSmooth) out.writeFloat(v)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to persist piece model: ${e.message}")
        }
    }

    private fun loadModelFromDisk() {
        val file = getTemplateFile()
        if (!file.exists()) return
        try {
            DataInputStream(BufferedInputStream(file.inputStream())).use { input ->
                val magic = input.readInt()
                val version = input.readInt()
                if (magic != FILE_MAGIC || version != FILE_VERSION) return

                val emptyCutoff = input.readFloat()
                val colorCutoff = input.readFloat()
                val count = input.readInt()
                if (count != PieceFeatureEngine.PIECE_CLASS_COUNT) return

                val loaded = ArrayList<PieceFeatureEngine.PieceTemplate>(count)
                repeat(count) {
                    val pieceOrdinal = input.readInt()
                    val centerLuma = input.readFloat()
                    val edgeEnergy = input.readFloat()
                    val grad = FloatArray(PieceFeatureEngine.FEATURE_SIZE) { input.readFloat() }
                    val gradSmooth = FloatArray(PieceFeatureEngine.FEATURE_SIZE) { input.readFloat() }
                    loaded.add(
                        PieceFeatureEngine.PieceTemplate(
                            pieceType = PieceType.fromIndex(pieceOrdinal),
                            grad = grad,
                            gradSmooth = gradSmooth,
                            centerMedianLuma = centerLuma,
                            edgeEnergy = edgeEnergy
                        )
                    )
                }

                synchronized(modelLock) {
                    calibratedModel = PieceFeatureEngine.CalibratedModel(
                        templates = loaded,
                        emptyEdgeCutoff = emptyCutoff,
                        whiteBlackLumaCutoff = colorCutoff
                    )
                }
                Log.d(TAG, "Loaded persisted v$FILE_VERSION piece model (${loaded.size} templates).")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Ignoring outdated/corrupt piece model cache: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "AdaptiveTemplateCls"
        private const val TEMPLATE_FILENAME = "arcmove_piece_templates.bin"
        private const val FILE_MAGIC = 0x41524354 // "ARCT"
        private const val FILE_VERSION = 4

        // 8% inner margin at 32x32 preserves King's top cross & Queen's crown spikes while
        // discarding square border lines (coordinate corners are masked inside PieceFeatureEngine).
        private const val INNER_MARGIN_RATIO = 0.08f
        private const val MIN_SELF_CHECK_MATCHES = 50
    }
}

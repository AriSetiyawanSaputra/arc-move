package com.arcmove.app.vision

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.arcmove.app.model.PlayerSide
import java.io.FileNotFoundException
import java.nio.FloatBuffer

/**
 * Hybrid ONNX board classifier loading `assets/chess_piece_classifier.onnx` with
 * batched tensor `[64, 32, 32, 3]`. If the ONNX asset is absent or fails to load,
 * falls back seamlessly to [AdaptiveTemplateClassifier] without crashing.
 */
class OnnxBoardClassifier(
    context: Context,
    private val fallbackClassifier: AdaptiveTemplateClassifier
) : PieceClassifier, AutoCloseable {

    private val appContext = context.applicationContext

    private var ortEnv: OrtEnvironment? = null
    private var ortSession: OrtSession? = null
    private var inputName: String? = null

    @Volatile
    var isUsingOnnx: Boolean = false
        private set

    override val isReady: Boolean
        get() = isUsingOnnx || fallbackClassifier.isReady

    override val backendName: String
        get() = if (isUsingOnnx) "ONNX" else fallbackClassifier.backendName

    init {
        tryLoadOnnxModel()
    }

    private fun tryLoadOnnxModel() {
        try {
            val modelBytes = appContext.assets.open(MODEL_ASSET_NAME).use { it.readBytes() }
            val env = OrtEnvironment.getEnvironment()
            val options = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
            }
            val session = env.createSession(modelBytes, options)
            val firstInput = session.inputNames.firstOrNull()
            if (firstInput == null) {
                session.close()
                Log.w(TAG, "ONNX model has no inputs; falling back to AdaptiveTemplateClassifier.")
                return
            }

            ortEnv = env
            ortSession = session
            inputName = firstInput
            isUsingOnnx = true
            Log.i(TAG, "Loaded ONNX model ($MODEL_ASSET_NAME), input=$firstInput")
        } catch (_: FileNotFoundException) {
            Log.i(TAG, "Asset $MODEL_ASSET_NAME not present; using AdaptiveTemplateClassifier fallback.")
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to initialize ONNX Runtime (${e.message}); using AdaptiveTemplateClassifier fallback.")
            closeSessionQuietly()
        }
    }

    override fun classifyBoard(boardBitmap: Bitmap, playerSide: PlayerSide): Array<Array<PieceType>> {
        val env = ortEnv
        val session = ortSession
        val modelInput = inputName

        if (!isUsingOnnx || env == null || session == null || modelInput == null) {
            return fallbackClassifier.classifyBoard(boardBitmap, playerSide)
        }

        if (boardBitmap.isRecycled || boardBitmap.width < 64 || boardBitmap.height < 64) {
            return Array(8) { Array(8) { PieceType.EMPTY } }
        }

        return try {
            runOnnxInference(env, session, modelInput, boardBitmap, playerSide)
        } catch (e: Throwable) {
            Log.e(TAG, "ONNX inference failed (${e.message}); falling back to AdaptiveTemplateClassifier.")
            fallbackClassifier.classifyBoard(boardBitmap, playerSide)
        }
    }

    private fun runOnnxInference(
        env: OrtEnvironment,
        session: OrtSession,
        modelInput: String,
        boardBitmap: Bitmap,
        playerSide: PlayerSide
    ): Array<Array<PieceType>> {
        val batchBuffer = FloatBuffer.allocate(BATCH_SIZE * INPUT_DIM * INPUT_DIM * CHANNELS)
        val sqW = boardBitmap.width / 8f
        val sqH = boardBitmap.height / 8f
        val pixels = IntArray(INPUT_DIM * INPUT_DIM)

        for (vRow in 0 until 8) {
            for (vCol in 0 until 8) {
                val left = (vCol * sqW).toInt().coerceIn(0, boardBitmap.width - 1)
                val top = (vRow * sqH).toInt().coerceIn(0, boardBitmap.height - 1)
                val right = ((vCol + 1) * sqW).toInt().coerceIn(left + 1, boardBitmap.width)
                val bottom = ((vRow + 1) * sqH).toInt().coerceIn(top + 1, boardBitmap.height)

                var cropped: Bitmap? = null
                var scaled: Bitmap? = null
                try {
                    cropped = Bitmap.createBitmap(boardBitmap, left, top, right - left, bottom - top)
                    scaled = Bitmap.createScaledBitmap(cropped, INPUT_DIM, INPUT_DIM, true)
                    scaled.getPixels(pixels, 0, INPUT_DIM, 0, 0, INPUT_DIM, INPUT_DIM)
                } finally {
                    if (scaled != null && scaled !== cropped && !scaled.isRecycled) {
                        scaled.recycle()
                    }
                    if (cropped != null && cropped !== boardBitmap && !cropped.isRecycled) {
                        cropped.recycle()
                    }
                }

                for (px in pixels) {
                    batchBuffer.put(((px ushr 16) and 0xFF) / 255f)
                    batchBuffer.put(((px ushr 8) and 0xFF) / 255f)
                    batchBuffer.put((px and 0xFF) / 255f)
                }
            }
        }
        batchBuffer.rewind()

        val result = Array(8) { Array(8) { PieceType.EMPTY } }
        val shape = longArrayOf(BATCH_SIZE.toLong(), INPUT_DIM.toLong(), INPUT_DIM.toLong(), CHANNELS.toLong())

        OnnxTensor.createTensor(env, batchBuffer, shape).use { inputTensor ->
            session.run(mapOf(modelInput to inputTensor)).use { outputs ->
                val rawOutput = outputs[0].value
                val logits = extractLogitsMatrix(rawOutput)
                if (logits != null && logits.size >= BATCH_SIZE) {
                    for (idx in 0 until BATCH_SIZE) {
                        val vRow = idx / 8
                        val vCol = idx % 8
                        val stdRow = if (playerSide == PlayerSide.WHITE) vRow else 7 - vRow
                        val stdCol = if (playerSide == PlayerSide.WHITE) vCol else 7 - vCol

                        val rowLogits = logits[idx]
                        var bestClass = 0
                        var bestVal = Float.NEGATIVE_INFINITY
                        val classCount = minOf(rowLogits.size, NUM_CLASSES)
                        for (c in 0 until classCount) {
                            if (rowLogits[c] > bestVal) {
                                bestVal = rowLogits[c]
                                bestClass = c
                            }
                        }
                        result[stdRow][stdCol] = PieceType.fromIndex(bestClass)
                    }
                }
            }
        }

        return result
    }

    @Suppress("UNCHECKED_CAST")
    private fun extractLogitsMatrix(raw: Any?): Array<FloatArray>? {
        return when (raw) {
            is Array<*> -> raw as? Array<FloatArray>
            is FloatArray -> {
                if (raw.size >= BATCH_SIZE * NUM_CLASSES) {
                    Array(BATCH_SIZE) { i ->
                        raw.copyOfRange(i * NUM_CLASSES, (i + 1) * NUM_CLASSES)
                    }
                } else {
                    null
                }
            }
            else -> null
        }
    }

    override fun close() {
        closeSessionQuietly()
    }

    private fun closeSessionQuietly() {
        isUsingOnnx = false
        try {
            ortSession?.close()
        } catch (_: Exception) {
        }
        ortSession = null
        inputName = null
    }

    companion object {
        private const val TAG = "OnnxBoardClassifier"
        const val MODEL_ASSET_NAME = "chess_piece_classifier.onnx"
        private const val BATCH_SIZE = 64
        private const val INPUT_DIM = 32
        private const val CHANNELS = 3
        private const val NUM_CLASSES = 13
    }
}

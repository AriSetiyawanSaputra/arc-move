package com.arcmove.app.vision

import android.graphics.Bitmap
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * On-device ML Kit OCR reader for player chess clock ROI (Mode 2).
 * Pure-Kotlin time parsing lives in [parseClockToSeconds] for direct JVM unit testing.
 */
class ClockOcrReader : AutoCloseable {

    private val recognizer: TextRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    @Volatile
    private var isClosed = false

    /**
     * Runs on-device ML Kit OCR on [clockBitmap] and parses the remaining seconds.
     * Caller owns [clockBitmap] lifecycle and must recycle it when finished.
     */
    suspend fun readClockSeconds(clockBitmap: Bitmap): Int? {
        if (isClosed || clockBitmap.isRecycled) return null

        val inputImage = InputImage.fromBitmap(clockBitmap, 0)
        return suspendCancellableCoroutine { cont ->
            recognizer.process(inputImage)
                .addOnSuccessListener { visionText ->
                    val seconds = parseClockToSeconds(visionText.text)
                    if (cont.isActive) cont.resume(seconds)
                }
                .addOnFailureListener { error ->
                    Log.w(TAG, "Clock OCR failed: ${error.message}")
                    if (cont.isActive) cont.resume(null)
                }
        }
    }

    override fun close() {
        if (!isClosed) {
            isClosed = true
            try {
                recognizer.close()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val TAG = "ClockOcrReader"

        private val HMS_REGEX = Regex("""(\d{1,2}):(\d{2}):(\d{2})""")
        private val MS_REGEX = Regex("""(\d{1,2}):(\d{2})(?:\.(\d+))?""")
        private val SUB_MINUTE_DECIMAL_REGEX = Regex("""(?<!\d)(\d{1,2})\.(\d)(?!\d)""")

        /**
         * Pure Kotlin parser converting raw OCR clock text into remaining integer seconds.
         * Supports formats: `"MM:SS"`, `"M:SS"`, `"0:SS.d"`, `"00:15.4"`, `"SS.d"`, `"H:MM:SS"`,
         * and tolerates common OCR character confusions (`O`->`0`, `I/l`->`1`, `S`->`5`, spaces).
         */
        fun parseClockToSeconds(rawText: String): Int? {
            if (rawText.isBlank()) return null

            val normalized = normalizeOcrText(rawText)

            // 1. Check H:MM:SS
            HMS_REGEX.find(normalized)?.let { match ->
                val hours = match.groupValues[1].toIntOrNull() ?: return null
                val minutes = match.groupValues[2].toIntOrNull() ?: return null
                val seconds = match.groupValues[3].toIntOrNull() ?: return null
                if (minutes in 0..59 && seconds in 0..59) {
                    return hours * 3600 + minutes * 60 + seconds
                }
            }

            // 2. Check MM:SS / M:SS / 0:SS.d / 00:15.4
            MS_REGEX.find(normalized)?.let { match ->
                val minutes = match.groupValues[1].toIntOrNull() ?: return null
                val seconds = match.groupValues[2].toIntOrNull() ?: return null
                if (seconds in 0..59) {
                    return minutes * 60 + seconds
                }
            }

            // 3. Check standalone SS.d (e.g., "15.4" or "8.9" when clock hides minutes under 20s)
            SUB_MINUTE_DECIMAL_REGEX.find(normalized)?.let { match ->
                val seconds = match.groupValues[1].toIntOrNull() ?: return null
                if (seconds in 0..59) {
                    return seconds
                }
            }

            return null
        }

        private fun normalizeOcrText(raw: String): String {
            val mapped = buildString(raw.length) {
                for (ch in raw) {
                    when (ch) {
                        'O', 'o', 'Q', 'D' -> append('0')
                        'I', 'l', '|' -> append('1')
                        'S', 's' -> append('5')
                        'B' -> append('8')
                        ';', '∶', '·' -> append(':')
                        ',' -> append('.')
                        else -> append(ch)
                    }
                }
            }
            return mapped
                .replace(Regex("""\s*:\s*"""), ":")
                .replace(Regex("""\s*\.\s*"""), ".")
                .trim()
        }
    }
}

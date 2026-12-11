package com.arcmove.app.ai

import com.arcmove.app.engine.WinProbabilityCalculator
import com.arcmove.app.model.EngineAnalysisResult
import com.arcmove.app.model.PlayerSide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

sealed class TacticalCoachResult {
    data class Success(val explanation: String) : TacticalCoachResult()
    data object MissingApiKey : TacticalCoachResult()
    data class NetworkError(val message: String) : TacticalCoachResult()
}

/**
 * Text-only tactical explanation client for Gemini 2.5 Flash API using OkHttp.
 *
 * Privacy & Security:
 * - Sends ONLY structured text (FEN, player side, top-3 UCI candidates, eval/Win%, PV) — NEVER images.
 * - Passes the API key exclusively via `x-goog-api-key` HTTP header (never in URL query parameters).
 * - Never logs the API key.
 */
class GeminiTacticalCoachClient(
    private val httpClient: OkHttpClient = defaultHttpClient()
) {

    /**
     * Requests a concise 2-3 sentence Bahasa Indonesia tactical explanation for [analysisResult].
     */
    suspend fun explainPosition(
        apiKey: String?,
        analysisResult: EngineAnalysisResult,
        playerSide: PlayerSide
    ): TacticalCoachResult {
        val cleanKey = apiKey?.trim().orEmpty()
        if (cleanKey.isEmpty()) {
            return TacticalCoachResult.MissingApiKey
        }
        if (analysisResult.candidates.isEmpty()) {
            return TacticalCoachResult.NetworkError("Belum ada kandidat langkah Stockfish untuk dijelaskan.")
        }

        val prompt = buildPrompt(analysisResult, playerSide)
        val payloadJson = buildRequestJson(prompt)

        return withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url(ENDPOINT_URL)
                    .addHeader(HEADER_API_KEY, cleanKey)
                    .addHeader("Content-Type", "application/json")
                    .post(payloadJson.toRequestBody(JSON_MEDIA_TYPE))
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    val bodyText = response.body?.string()
                    parseResponse(response.code, bodyText)
                }
            } catch (e: IOException) {
                TacticalCoachResult.NetworkError("Tidak dapat terhubung ke Gemini AI (periksa koneksi internet).")
            } catch (e: Exception) {
                TacticalCoachResult.NetworkError("Gagal memuat penjelasan taktis: ${e.javaClass.simpleName}")
            }
        }
    }

    companion object {
        const val ENDPOINT_URL =
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent"
        private const val HEADER_API_KEY = "x-goog-api-key"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private fun defaultHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .build()
        }

        /**
         * Builds the structured text-only prompt for Gemini Flash (no screenshots/images).
         */
        fun buildPrompt(
            result: EngineAnalysisResult,
            playerSide: PlayerSide
        ): String {
            val sideName = if (playerSide == PlayerSide.WHITE) "Putih" else "Hitam"
            val candidatesSection = result.candidates.take(3).joinToString("\n") { c ->
                val eval = WinProbabilityCalculator.formatScoreText(c.scoreCp, c.mateIn)
                val badge = WinProbabilityCalculator.formatBadgeLabel(c.scoreCp, c.mateIn, c.winProbabilityPercent)
                "Rank ${c.rank}: ${c.uciMove} | Evaluasi: $eval ($badge) | PV: ${c.pvLine}"
            }

            return buildString {
                appendLine("Anda adalah pelatih catur taktis profesional.")
                appendLine("Jelaskan secara ringkas maksimal 2-3 kalimat dalam Bahasa Indonesia mengapa langkah Rank 1 adalah pilihan terbaik pada posisi ini (sebutkan motif taktis utamanya seperti garpu, pin, kontrol pusat, tempo, atau keselamatan raja) dibandingkan alternatif Rank 2/3.")
                appendLine("Langsung ke inti taktik tanpa salam atau pembukaan bertele-tele.")
                appendLine()
                appendLine("FEN: ${result.fen}")
                appendLine("Sisi Pemain: $sideName")
                appendLine("Kandidat Stockfish (Depth ${result.depth}):")
                append(candidatesSection)
            }
        }

        /**
         * Serializes [prompt] into a valid Gemini `generateContent` JSON request body
         * using pure Kotlin RFC-8259 string escaping.
         */
        fun buildRequestJson(prompt: String): String {
            val escaped = escapeJsonString(prompt)
            return """{"contents":[{"parts":[{"text":"$escaped"}]}],"generationConfig":{"temperature":0.3,"maxOutputTokens":240}}"""
        }

        /**
         * Parses an HTTP status code and Gemini JSON response body into a [TacticalCoachResult].
         * Pure Kotlin parser (no Android `org.json` runtime dependency) for deterministic JVM unit testing.
         */
        fun parseResponse(httpCode: Int, responseBody: String?): TacticalCoachResult {
            val body = responseBody?.trim().orEmpty()
            if (httpCode !in 200..299) {
                val apiError = extractJsonStringField(body, "message")
                val friendly = when (httpCode) {
                    400 -> apiError ?: "Permintaan ke Gemini AI tidak valid (HTTP 400)."
                    401, 403 -> "API Key Gemini tidak valid atau ditolak (HTTP $httpCode)."
                    429 -> "Kuota permintaan Gemini AI terlampaui (HTTP 429). Coba lagi sebentar."
                    else -> apiError ?: "Server Gemini AI mengembalikan error HTTP $httpCode."
                }
                return TacticalCoachResult.NetworkError(friendly)
            }

            if (body.isEmpty()) {
                return TacticalCoachResult.NetworkError("Respons Gemini AI kosong.")
            }

            // Locate `"candidates"` block first so we extract the generated part `"text"`.
            val candidatesIdx = body.indexOf("\"candidates\"")
            val searchRegion = if (candidatesIdx >= 0) body.substring(candidatesIdx) else body
            val extractedText = extractJsonStringField(searchRegion, "text")?.trim()

            return if (!extractedText.isNullOrEmpty()) {
                TacticalCoachResult.Success(extractedText)
            } else {
                TacticalCoachResult.NetworkError("Gemini AI tidak mengembalikan teks penjelasan.")
            }
        }

        internal fun escapeJsonString(input: String): String {
            val sb = StringBuilder(input.length + 16)
            for (ch in input) {
                when (ch) {
                    '\\' -> sb.append("\\\\")
                    '"' -> sb.append("\\\"")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    '\b' -> sb.append("\\b")
                    '\u000C' -> sb.append("\\f")
                    else -> {
                        if (ch.code < 0x20) {
                            sb.append(String.format("\\u%04x", ch.code))
                        } else {
                            sb.append(ch)
                        }
                    }
                }
            }
            return sb.toString()
        }

        /**
         * Extracts and unescapes the first JSON string value matching `"fieldName": "..."`.
         */
        internal fun extractJsonStringField(json: String, fieldName: String): String? {
            val needle = "\"$fieldName\""
            var searchFrom = 0
            while (searchFrom < json.length) {
                val keyStart = json.indexOf(needle, searchFrom)
                if (keyStart < 0) return null
                var i = keyStart + needle.length
                while (i < json.length && json[i].isWhitespace()) i++
                if (i >= json.length || json[i] != ':') {
                    searchFrom = keyStart + needle.length
                    continue
                }
                i++
                while (i < json.length && json[i].isWhitespace()) i++
                if (i >= json.length || json[i] != '"') {
                    searchFrom = i
                    continue
                }
                // Parse JSON string starting after opening quote.
                i++
                val sb = StringBuilder()
                while (i < json.length) {
                    val ch = json[i]
                    if (ch == '"') {
                        return sb.toString()
                    }
                    if (ch == '\\' && i + 1 < json.length) {
                        i++
                        when (val esc = json[i]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'u' -> {
                                if (i + 4 < json.length) {
                                    val hex = json.substring(i + 1, i + 5)
                                    hex.toIntOrNull(16)?.let { sb.append(it.toChar()) }
                                    i += 4
                                }
                            }
                            else -> sb.append(esc)
                        }
                    } else {
                        sb.append(ch)
                    }
                    i++
                }
                return null
            }
            return null
        }
    }
}

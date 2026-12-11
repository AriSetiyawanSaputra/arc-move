package com.arcmove.app.ai

import com.arcmove.app.model.EngineAnalysisResult
import com.arcmove.app.model.MoveCandidate
import com.arcmove.app.model.PlayerSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiTacticalCoachClientTest {

    private val sampleResult = EngineAnalysisResult(
        fen = "r1bqkb1r/pppp1ppp/2n2n2/4p2Q/2B1P3/8/PPPP1PPP/RNB1K1NR w KQkq - 4 4",
        candidates = listOf(
            MoveCandidate(1, "h5f7", null, 1, 100, "h5f7"),
            MoveCandidate(2, "c4f7", 240, null, 71, "c4f7 e8e7 h5f3"),
            MoveCandidate(3, "g1f3", 45, null, 54, "g1f3 f6h5")
        ),
        depth = 16,
        timestampMs = 1000L
    )

    @Test
    fun `prompt builder includes structured FEN, side, 3 candidates, eval, and PV without image data`() {
        val prompt = GeminiTacticalCoachClient.buildPrompt(sampleResult, PlayerSide.WHITE)

        assertTrue(prompt.contains("FEN: ${sampleResult.fen}"))
        assertTrue(prompt.contains("Sisi Pemain: Putih"))
        assertTrue(prompt.contains("Rank 1: h5f7"))
        assertTrue(prompt.contains("M1"))
        assertTrue(prompt.contains("Rank 2: c4f7"))
        assertTrue(prompt.contains("Rank 3: g1f3"))
        assertTrue(prompt.contains("Bahasa Indonesia"))

        val jsonBody = GeminiTacticalCoachClient.buildRequestJson(prompt)
        assertTrue(jsonBody.startsWith("""{"contents":[{"parts":[{"text":""""))
        assertTrue(jsonBody.contains("h5f7"))
    }

    @Test
    fun `parses valid Gemini JSON response with escaped newlines and quotes`() {
        val json = """
            {
              "candidates": [
                {
                  "content": {
                    "parts": [
                      {
                        "text": "Menteri ke f7 langsung menghasilkan skakmat \"Scholar's Mate\" dengan dukungan gajah di c4.\nAlternatif c4f7 hanya menang pion tanpa memaksa skakmat segera."
                      }
                    ],
                    "role": "model"
                  }
                }
              ]
            }
        """.trimIndent()

        val parsed = GeminiTacticalCoachClient.parseResponse(200, json)
        assertTrue(parsed is TacticalCoachResult.Success)
        val text = (parsed as TacticalCoachResult.Success).explanation
        assertTrue(text.contains("Scholar's Mate"))
        assertTrue(text.contains("\n"))
    }

    @Test
    fun `handles empty response and HTTP error codes gracefully`() {
        val empty = GeminiTacticalCoachClient.parseResponse(200, "")
        assertTrue(empty is TacticalCoachResult.NetworkError)

        val noCandidates = GeminiTacticalCoachClient.parseResponse(200, """{"candidates":[]}""")
        assertTrue(noCandidates is TacticalCoachResult.NetworkError)

        val unauthorized = GeminiTacticalCoachClient.parseResponse(
            403,
            """{"error":{"code":403,"message":"API key not valid."}}"""
        )
        assertTrue(unauthorized is TacticalCoachResult.NetworkError)
        assertTrue((unauthorized as TacticalCoachResult.NetworkError).message.contains("403"))

        val rateLimited = GeminiTacticalCoachClient.parseResponse(429, """{}""")
        assertTrue(rateLimited is TacticalCoachResult.NetworkError)
        assertTrue((rateLimited as TacticalCoachResult.NetworkError).message.contains("429"))
    }

    @Test
    fun `request JSON escapes quotes and backslashes cleanly`() {
        val escaped = GeminiTacticalCoachClient.escapeJsonString("A \"quote\" \\ line1\nline2")
        assertEquals("""A \"quote\" \\ line1\nline2""", escaped)
    }
}

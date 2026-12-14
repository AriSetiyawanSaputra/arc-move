package com.arcmove.app.engine

import com.arcmove.app.model.EngineAnalysisResult
import com.arcmove.app.model.MoveCandidate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StockfishWatchdogCoordinatorTest {

    private val validFen = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"

    private fun validResult(): EngineAnalysisResult {
        return EngineAnalysisResult(
            fen = validFen,
            candidates = listOf(
                MoveCandidate(1, "e2e4", 30, null, 53, "e2e4 e7e5")
            ),
            depth = 12,
            timestampMs = 1_000L
        )
    }

    @Test
    fun `timeout triggers stop, clean restart, and transparent 1x retry`() = runBlocking {
        val coordinator = StockfishWatchdogCoordinator(
            watchdogTimeoutMs = 120L,
            maxRecoverableRetries = 1
        )
        var stopCalls = 0
        var restartCalls = 0
        val attemptedIndices = mutableListOf<Int>()

        val (result, error) = coordinator.executeWithWatchdog(
            fen = validFen,
            onSendStop = { stopCalls++ },
            onRestartProcess = { restartCalls++ },
            onRunAttempt = { attempt ->
                attemptedIndices += attempt
                if (attempt == 0) {
                    // Simulate hung libstockfish.so exceeding watchdog deadline
                    delay(500L)
                }
                EngineAttemptOutcome.Completed(validResult())
            }
        )

        assertNotNull("Expected recovery retry to succeed", result)
        assertNull(error)
        assertEquals(listOf(0, 1), attemptedIndices)
        assertEquals(1, stopCalls)
        assertEquals(1, restartCalls)
        assertEquals(1, coordinator.restartCount)
    }

    @Test
    fun `unexpected EOF recoverable failure restarts process and recovers on retry`() = runBlocking {
        val coordinator = StockfishWatchdogCoordinator(
            watchdogTimeoutMs = 500L,
            maxRecoverableRetries = 1
        )
        var restartCalls = 0

        val (result, error) = coordinator.executeWithWatchdog(
            fen = validFen,
            onSendStop = {},
            onRestartProcess = { restartCalls++ },
            onRunAttempt = { attempt ->
                if (attempt == 0) {
                    EngineAttemptOutcome.RecoverableFailure("Proses Stockfish berhenti secara tak terduga (EOF).")
                } else {
                    EngineAttemptOutcome.Completed(validResult())
                }
            }
        )

        assertNotNull(result)
        assertNull(error)
        assertEquals(1, restartCalls)
    }

    @Test
    fun `persistent failure returns descriptive error after max retries`() = runBlocking {
        val coordinator = StockfishWatchdogCoordinator(
            watchdogTimeoutMs = 80L,
            maxRecoverableRetries = 1
        )
        var restartCalls = 0

        val (result, error) = coordinator.executeWithWatchdog(
            fen = validFen,
            onSendStop = {},
            onRestartProcess = { restartCalls++ },
            onRunAttempt = {
                delay(300L)
                EngineAttemptOutcome.Completed(validResult())
            }
        )

        assertNull(result)
        assertNotNull(error)
        assertTrue(error!!.contains("watchdog", ignoreCase = true))
        assertEquals(2, restartCalls)
    }

    @Test
    fun `fatal failure stops immediately without restarting`() = runBlocking {
        val coordinator = StockfishWatchdogCoordinator(
            watchdogTimeoutMs = 500L,
            maxRecoverableRetries = 1
        )
        var restartCalls = 0

        val (result, error) = coordinator.executeWithWatchdog(
            fen = validFen,
            onSendStop = {},
            onRestartProcess = { restartCalls++ },
            onRunAttempt = {
                EngineAttemptOutcome.FatalFailure("Binary libstockfish.so tidak ditemukan.")
            }
        )

        assertNull(result)
        assertEquals("Binary libstockfish.so tidak ditemukan.", error)
        assertEquals(0, restartCalls)
    }

    @Test
    fun `cancellation exception propagates cleanly after sending stop`() = runBlocking {
        val coordinator = StockfishWatchdogCoordinator(watchdogTimeoutMs = 500L)
        var stopCalled = false
        var caughtCancellation = false

        try {
            coordinator.executeWithWatchdog(
                fen = validFen,
                onSendStop = { stopCalled = true },
                onRestartProcess = {},
                onRunAttempt = { throw CancellationException("Mode 2 Force Reset") }
            )
        } catch (_: CancellationException) {
            caughtCancellation = true
        }

        assertTrue(caughtCancellation)
        assertTrue(stopCalled)
    }
}

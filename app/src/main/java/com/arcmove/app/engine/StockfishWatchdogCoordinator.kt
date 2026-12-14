package com.arcmove.app.engine

import com.arcmove.app.model.EngineAnalysisResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/**
 * Outcome of a single raw UCI evaluation attempt against a Stockfish process driver.
 */
sealed class EngineAttemptOutcome {
    data class Completed(val result: EngineAnalysisResult) : EngineAttemptOutcome()
    data class RecoverableFailure(val reason: String) : EngineAttemptOutcome()
    data class FatalFailure(val reason: String) : EngineAttemptOutcome()
}

/**
 * Pure Kotlin watchdog & auto-recovery coordinator for `libstockfish.so` (PRD_PHASE2.md §4.2C):
 * - Enforces a strict [watchdogTimeoutMs] (default **3,500 ms**) deadline to receive `bestmove`.
 * - On watchdog timeout OR process EOF/IO error (`RecoverableFailure`):
 *   1. Sends `stop`
 *   2. Destroys & restarts the native Stockfish process cleanly
 *   3. Automatically retries evaluating the FEN **1 time** transparently
 */
class StockfishWatchdogCoordinator(
    private val watchdogTimeoutMs: Long = DEFAULT_WATCHDOG_TIMEOUT_MS,
    private val maxRecoverableRetries: Int = DEFAULT_MAX_RETRIES
) {
    var restartCount: Int = 0
        private set

    suspend fun executeWithWatchdog(
        fen: String,
        onSendStop: suspend () -> Unit,
        onRestartProcess: suspend () -> Unit,
        onRunAttempt: suspend (attemptIndex: Int) -> EngineAttemptOutcome
    ): Pair<EngineAnalysisResult?, String?> {
        var lastError: String? = null
        for (attempt in 0..maxRecoverableRetries) {
            val outcome: EngineAttemptOutcome = try {
                withTimeout(watchdogTimeoutMs) {
                    onRunAttempt(attempt)
                }
            } catch (_: TimeoutCancellationException) {
                EngineAttemptOutcome.RecoverableFailure(
                    "Stockfish melebihi batas waktu watchdog (${watchdogTimeoutMs}ms)."
                )
            } catch (ce: CancellationException) {
                onSendStop()
                throw ce
            } catch (e: Exception) {
                EngineAttemptOutcome.RecoverableFailure(
                    "Gangguan proses Stockfish: ${e.message ?: e.javaClass.simpleName}"
                )
            }

            when (outcome) {
                is EngineAttemptOutcome.Completed -> {
                    return outcome.result to null
                }

                is EngineAttemptOutcome.FatalFailure -> {
                    return null to outcome.reason
                }

                is EngineAttemptOutcome.RecoverableFailure -> {
                    lastError = outcome.reason
                    onSendStop()
                    onRestartProcess()
                    restartCount++
                }
            }
        }
        return null to (lastError ?: "Stockfish gagal setelah restart otomatis.")
    }

    companion object {
        const val DEFAULT_WATCHDOG_TIMEOUT_MS = 3_500L
        const val DEFAULT_MAX_RETRIES = 1
    }
}

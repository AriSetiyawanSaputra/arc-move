package com.arcmove.app.vision

import com.arcmove.app.engine.FenSanityValidator
import com.arcmove.app.engine.FenValidationResult
import com.arcmove.app.model.EngineAnalysisResult

sealed class StickyArrowDecision {
    data object NoArrowsActive : StickyArrowDecision()
    data object KeepSticky : StickyArrowDecision()
    data class ClearForConfirmedChange(val newFen: String) : StickyArrowDecision()
}

/**
 * Pure Kotlin state machine enforcing **Sticky Arrows** (PRD_PHASE2.md §4.2A) hardened for
 * **1-minute Bullet & opponent premoves**:
 *
 * Once Stockfish arrows (`MultiPV=3`) are displayed on screen for a board position (`P0`), they
 * remain visible until ONE of the following occurs:
 * 1. At least [requiredStableFrames] consecutive valid frames (default `2`) confirm that the
 *    board has **left `P0`** — covering BOTH normal moves (`P0 -> P1 -> P1`) AND ultra-fast
 *    opponent premoves (`P0 -> P1 -> P2`), while still rejecting single-frame flickers
 *    (`P0 -> glitch -> P0`) and corrupt/mid-animation frames.
 * 2. Explicit [forceReset] is invoked (Mode 2 manual scan tap, Recalibrate, or Stop overlay).
 */
class StickyArrowStateMachine(
    private val requiredStableFrames: Int = DEFAULT_CONFIRMATION_FRAMES
) {
    private var displayedResult: EngineAnalysisResult? = null
    private var displayedPlacement: String? = null
    private var consecutiveValidDifferentCount: Int = 0

    val activeResult: EngineAnalysisResult?
        get() = displayedResult

    val hasActiveArrows: Boolean
        get() = displayedResult != null && displayedResult!!.candidates.isNotEmpty()

    fun onArrowsDisplayed(result: EngineAnalysisResult) {
        displayedResult = result
        displayedPlacement = FenSanityValidator.extractBoardPlacement(result.fen)
        consecutiveValidDifferentCount = 0
    }

    /**
     * Evaluates an observed board FEN while sticky arrows are displayed.
     *
     * - Invalid/corrupt FENs NEVER clear sticky arrows.
     * - Returning to the original board placement (`P0`) immediately resets the transition streak
     *   to `0` (rejecting 1-frame flickers).
     * - Two consecutive valid board placements that are BOTH different from `P0` confirm the move
     *   (handling both normal moves `P1 -> P1` and fast Bullet premoves `P1 -> P2`).
     */
    fun onObservedFen(observedFen: String?): StickyArrowDecision {
        val current = displayedResult ?: return StickyArrowDecision.NoArrowsActive
        if (current.candidates.isEmpty()) return StickyArrowDecision.NoArrowsActive

        if (FenSanityValidator.validate(observedFen) !is FenValidationResult.Valid) {
            // Unreadable / mid-animation / finger-covered frame -> DO NOT prematurely hide arrows.
            return StickyArrowDecision.KeepSticky
        }

        val observedPlacement = FenSanityValidator.extractBoardPlacement(observedFen)
            ?: return StickyArrowDecision.KeepSticky

        if (observedPlacement == displayedPlacement) {
            consecutiveValidDifferentCount = 0
            return StickyArrowDecision.KeepSticky
        }

        consecutiveValidDifferentCount++
        if (consecutiveValidDifferentCount >= requiredStableFrames) {
            forceReset()
            return StickyArrowDecision.ClearForConfirmedChange(observedFen!!)
        }

        return StickyArrowDecision.KeepSticky
    }

    /**
     * Immediate reset used by Mode 2 Force Reset (manual scan tap), Recalibrate, or Stop.
     */
    fun forceReset() {
        displayedResult = null
        displayedPlacement = null
        consecutiveValidDifferentCount = 0
    }

    companion object {
        const val DEFAULT_CONFIRMATION_FRAMES = 2

        /**
         * Pre-publish freshness guard for 1-minute Bullet & premoves:
         * Returns `true` if [liveFen] is a valid board whose piece placement already differs from
         * [analyzedFen], meaning the computed Stockfish arrows are stale and MUST NOT be drawn.
         */
        fun isAnalysisStaleForLiveBoard(analyzedFen: String?, liveFen: String?): Boolean {
            if (FenSanityValidator.validate(liveFen) !is FenValidationResult.Valid) return false
            val analyzedPlacement = FenSanityValidator.extractBoardPlacement(analyzedFen) ?: return false
            val livePlacement = FenSanityValidator.extractBoardPlacement(liveFen) ?: return false
            return livePlacement != analyzedPlacement
        }
    }
}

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
 * Pure Kotlin state machine enforcing **Sticky Arrows** (PRD_PHASE2.md §4.2A):
 *
 * Once Stockfish arrows (`MultiPV=3`) are displayed on screen for a board position, they remain
 * strictly visible until ONE of the following occurs:
 * 1. A **valid, different** board FEN is observed and confirmed stable across at least
 *    [requiredStableFrames] consecutive frames (default `2` — rejecting 1-frame flicker,
 *    finger highlights, piece mid-slide animations, or noise outside the 8x8 ROI).
 * 2. Explicit [forceReset] is invoked (Mode 2 manual scan tap, Recalibrate, or Stop overlay).
 */
class StickyArrowStateMachine(
    private val requiredStableFrames: Int = DEFAULT_CONFIRMATION_FRAMES
) {
    private var displayedResult: EngineAnalysisResult? = null
    private var displayedPlacement: String? = null
    private var pendingDifferentPlacement: String? = null
    private var pendingDifferentStreak: Int = 0

    val activeResult: EngineAnalysisResult?
        get() = displayedResult

    val hasActiveArrows: Boolean
        get() = displayedResult != null && displayedResult!!.candidates.isNotEmpty()

    fun onArrowsDisplayed(result: EngineAnalysisResult) {
        displayedResult = result
        displayedPlacement = FenSanityValidator.extractBoardPlacement(result.fen)
        pendingDifferentPlacement = null
        pendingDifferentStreak = 0
    }

    /**
     * Evaluates an observed board FEN while sticky arrows are displayed.
     *
     * - Invalid/corrupt FENs NEVER clear sticky arrows.
     * - Identical board placement resets any pending transition streak and keeps arrows sticky.
     * - A valid DIFFERENT board placement must be confirmed identically across
     *   [requiredStableFrames] consecutive calls before returning [StickyArrowDecision.ClearForConfirmedChange].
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
            pendingDifferentPlacement = null
            pendingDifferentStreak = 0
            return StickyArrowDecision.KeepSticky
        }

        if (observedPlacement == pendingDifferentPlacement) {
            pendingDifferentStreak++
        } else {
            pendingDifferentPlacement = observedPlacement
            pendingDifferentStreak = 1
        }

        if (pendingDifferentStreak >= requiredStableFrames) {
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
        pendingDifferentPlacement = null
        pendingDifferentStreak = 0
    }

    companion object {
        const val DEFAULT_CONFIRMATION_FRAMES = 2
    }
}

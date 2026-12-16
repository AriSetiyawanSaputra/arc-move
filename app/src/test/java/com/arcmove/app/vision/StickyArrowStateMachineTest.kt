package com.arcmove.app.vision

import com.arcmove.app.model.EngineAnalysisResult
import com.arcmove.app.model.MoveCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StickyArrowStateMachineTest {

    private val startFen = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
    private val afterE4Fen = "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq e3 0 1"
    private val afterE4E5Fen = "rnbqkbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR w KQkq e6 0 2"
    private val afterD4Fen = "rnbqkbnr/pppppppp/8/8/3P4/8/PPP1PPPP/RNBQKBNR b KQkq d3 0 1"

    private fun sampleResult(fen: String, move: String = "e2e4"): EngineAnalysisResult {
        return EngineAnalysisResult(
            fen = fen,
            candidates = listOf(
                MoveCandidate(
                    rank = 1,
                    uciMove = move,
                    scoreCp = 35,
                    mateIn = null,
                    winProbabilityPercent = 53,
                    pvLine = "$move e7e5"
                )
            ),
            depth = 14,
            timestampMs = 1_000L
        )
    }

    @Test
    fun `arrows remain sticky on corrupt frames and single-frame flicker`() {
        val machine = StickyArrowStateMachine(requiredStableFrames = 2)
        machine.onArrowsDisplayed(sampleResult(startFen))
        assertTrue(machine.hasActiveArrows)

        // Corrupt / unreadable frames (e.g., finger covering board or mid-slide animation) NEVER clear arrows.
        assertEquals(StickyArrowDecision.KeepSticky, machine.onObservedFen(null))
        assertEquals(StickyArrowDecision.KeepSticky, machine.onObservedFen("invalid-fen"))
        assertEquals(
            StickyArrowDecision.KeepSticky,
            machine.onObservedFen("rnbq1bnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w - - 0 1")
        )
        assertTrue(machine.hasActiveArrows)

        // Single-frame flicker to another valid board does NOT clear arrows yet.
        assertEquals(StickyArrowDecision.KeepSticky, machine.onObservedFen(afterE4Fen))
        assertTrue(machine.hasActiveArrows)

        // Returning to original board resets the pending flicker streak.
        assertEquals(StickyArrowDecision.KeepSticky, machine.onObservedFen(startFen))
        assertTrue(machine.hasActiveArrows)

        // Another single-frame flicker after returning still must NOT clear arrows.
        assertEquals(StickyArrowDecision.KeepSticky, machine.onObservedFen(afterE4Fen))
        assertTrue(machine.hasActiveArrows)
    }

    @Test
    fun `arrows clear only after valid different FEN is confirmed across 2 consecutive frames`() {
        val machine = StickyArrowStateMachine(requiredStableFrames = 2)
        machine.onArrowsDisplayed(sampleResult(startFen))

        // Frame 1 of new board -> pending confirmation
        assertEquals(StickyArrowDecision.KeepSticky, machine.onObservedFen(afterD4Fen))
        assertTrue(machine.hasActiveArrows)

        // Frame 2 identical new board -> confirmed move (even if player moved d4 instead of arrow #1 e4!)
        val decision = machine.onObservedFen(afterD4Fen)
        assertTrue(decision is StickyArrowDecision.ClearForConfirmedChange)
        assertEquals(afterD4Fen, (decision as StickyArrowDecision.ClearForConfirmedChange).newFen)
        assertFalse(machine.hasActiveArrows)
    }

    @Test
    fun `Mode 2 forceReset immediately clears sticky arrows regardless of board movement`() {
        val machine = StickyArrowStateMachine(requiredStableFrames = 2)
        machine.onArrowsDisplayed(sampleResult(startFen))
        assertTrue(machine.hasActiveArrows)

        machine.forceReset()

        assertFalse(machine.hasActiveArrows)
        assertEquals(StickyArrowDecision.NoArrowsActive, machine.onObservedFen(startFen))
    }

    @Test
    fun `clears old arrows immediately on Bullet opponent premove sequence P0 to P1 to P2`() {
        val machine = StickyArrowStateMachine(requiredStableFrames = 2)
        machine.onArrowsDisplayed(sampleResult(startFen))

        // Frame 1: player moves 1. e4 (P1 != P0)
        assertEquals(StickyArrowDecision.KeepSticky, machine.onObservedFen(afterE4Fen))
        assertTrue(machine.hasActiveArrows)

        // Frame 2: opponent instantly premoves 1... e5 (P2 != P0 and P2 != P1)
        // Must immediately confirm the board left P0 and clear old P0 arrows!
        val decision = machine.onObservedFen(afterE4E5Fen)
        assertTrue("Expected immediate clear on premove sequence, got $decision", decision is StickyArrowDecision.ClearForConfirmedChange)
        assertEquals(afterE4E5Fen, (decision as StickyArrowDecision.ClearForConfirmedChange).newFen)
        assertFalse(machine.hasActiveArrows)
    }

    @Test
    fun `detects stale Stockfish analysis when board changed during search`() {
        assertFalse(StickyArrowStateMachine.isAnalysisStaleForLiveBoard(startFen, startFen))
        assertFalse(StickyArrowStateMachine.isAnalysisStaleForLiveBoard(startFen, "corrupt-frame"))
        assertTrue(StickyArrowStateMachine.isAnalysisStaleForLiveBoard(startFen, afterE4Fen))
        assertTrue(StickyArrowStateMachine.isAnalysisStaleForLiveBoard(startFen, afterE4E5Fen))
    }
}

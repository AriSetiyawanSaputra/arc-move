package com.arcmove.app.vision

import com.arcmove.app.model.PlayerSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BoardStateTrackerTest {

    private fun copyBoard(src: Array<Array<PieceType>>): Array<Array<PieceType>> {
        return Array(8) { r -> src[r].copyOf() }
    }

    private fun feedTwice(
        tracker: BoardStateTracker,
        board: Array<Array<PieceType>>
    ): BoardUpdateResult {
        val first = tracker.onFrame(board)
        assertTrue("First frame of a new board should stabilize, got $first", first is BoardUpdateResult.Stabilizing)
        return tracker.onFrame(board)
    }

    @Test
    fun `enforces 2-frame stability debounce before emitting FEN update`() {
        val tracker = BoardStateTracker()
        tracker.resetToStartingPosition()

        val afterE4 = copyBoard(BoardStateTracker.startingBoard())
        afterE4[6][4] = PieceType.EMPTY
        afterE4[4][4] = PieceType.WP

        // Frame 1: must return Stabilizing (ignores animation mid-slide)
        val r1 = tracker.onFrame(afterE4)
        assertTrue(r1 is BoardUpdateResult.Stabilizing)
        assertEquals(1, (r1 as BoardUpdateResult.Stabilizing).consecutiveFrames)

        // Frame 2 identical: confirms update, switches turn to BLACK, sets en passant e3
        val r2 = tracker.onFrame(afterE4)
        assertTrue(r2 is BoardUpdateResult.Updated)
        val updated = r2 as BoardUpdateResult.Updated
        assertEquals(PlayerSide.BLACK, updated.activeColor)
        assertEquals(
            "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq e3 0 1",
            updated.fen
        )

        // Frame 3 identical: returns Unchanged
        val r3 = tracker.onFrame(afterE4)
        assertTrue(r3 is BoardUpdateResult.Unchanged)
    }

    @Test
    fun `tracks alternating white and black turns and en passant on both sides`() {
        val tracker = BoardStateTracker()
        tracker.resetToStartingPosition()

        // 1. e4
        val board = copyBoard(BoardStateTracker.startingBoard())
        board[6][4] = PieceType.EMPTY
        board[4][4] = PieceType.WP
        val afterWhite = feedTwice(tracker, board) as BoardUpdateResult.Updated
        assertEquals(PlayerSide.BLACK, afterWhite.activeColor)
        assertTrue(afterWhite.fen.contains(" b KQkq e3 "))

        // 1... c5 (double pawn push -> en passant c6, fullmove increments to 2)
        board[1][2] = PieceType.EMPTY
        board[3][2] = PieceType.BP
        val afterBlack = feedTwice(tracker, board) as BoardUpdateResult.Updated
        assertEquals(PlayerSide.WHITE, afterBlack.activeColor)
        assertEquals(
            "rnbqkbnr/pp1ppppp/8/2p5/4P3/8/PPPP1PPP/RNBQKBNR w KQkq c6 0 2",
            afterBlack.fen
        )

        // 2. Nf3 (non-pawn move -> clears en passant to "-", increments halfmove to 1)
        board[7][6] = PieceType.EMPTY
        board[5][5] = PieceType.WN
        val afterNf3 = feedTwice(tracker, board) as BoardUpdateResult.Updated
        assertEquals(PlayerSide.BLACK, afterNf3.activeColor)
        assertEquals(
            "rnbqkbnr/pp1ppppp/8/2p5/4P3/5N2/PPPP1PPP/RNBQKB1R b KQkq - 1 2",
            afterNf3.fen
        )
    }

    @Test
    fun `revokes castling rights permanently when rooks or kings move`() {
        val tracker = BoardStateTracker()
        tracker.resetToStartingPosition()

        val board = copyBoard(BoardStateTracker.startingBoard())

        // Move white h1 rook up to h3 -> revokes K (keeps Qkq)
        board[6][7] = PieceType.EMPTY
        board[4][7] = PieceType.WP
        feedTwice(tracker, board)

        // Black plays a6
        board[1][0] = PieceType.EMPTY
        board[2][0] = PieceType.BP
        feedTwice(tracker, board)

        // White plays Rh3 -> loses K castling right
        board[7][7] = PieceType.EMPTY
        board[5][7] = PieceType.WR
        val afterRh3 = feedTwice(tracker, board) as BoardUpdateResult.Updated
        assertTrue("Expected Qkq castling, got ${afterRh3.fen}", afterRh3.fen.contains(" b Qkq - "))

        // Black moves king e8->e7 (clearing pawn first via move) -> loses both k and q
        board[1][4] = PieceType.EMPTY
        board[2][4] = PieceType.BP
        feedTwice(tracker, board)

        // White moves Rh3 back to h1 -> K MUST remain revoked!
        board[5][7] = PieceType.EMPTY
        board[7][7] = PieceType.WR
        val afterRh1 = feedTwice(tracker, board) as BoardUpdateResult.Updated
        assertTrue("K right must stay revoked after rook returns: ${afterRh1.fen}", afterRh1.fen.contains(" b Qkq - "))

        // Black king moves e8 -> e7 -> loses k and q, only Q remains
        board[0][4] = PieceType.EMPTY
        board[1][4] = PieceType.BK
        val afterKe7 = feedTwice(tracker, board) as BoardUpdateResult.Updated
        assertTrue("Expected only Q castling left, got ${afterKe7.fen}", afterKe7.fen.contains(" w Q - "))
    }

    @Test
    fun `rejects invalid boards without exactly 1 White King and 1 Black King`() {
        val tracker = BoardStateTracker()
        tracker.resetToStartingPosition()

        // Missing Black King
        val noBlackKing = copyBoard(BoardStateTracker.startingBoard())
        noBlackKing[0][4] = PieceType.EMPTY
        val rMissing = tracker.onFrame(noBlackKing)
        assertTrue(rMissing is BoardUpdateResult.Rejected)

        // Two White Kings
        val twoWhiteKings = copyBoard(BoardStateTracker.startingBoard())
        twoWhiteKings[4][4] = PieceType.WK
        val rExtra = tracker.onFrame(twoWhiteKings)
        assertTrue(rExtra is BoardUpdateResult.Rejected)
    }

    @Test
    fun `resets state automatically when starting position reappears`() {
        val tracker = BoardStateTracker()
        tracker.resetToStartingPosition()

        val board = copyBoard(BoardStateTracker.startingBoard())
        board[6][4] = PieceType.EMPTY
        board[4][4] = PieceType.WP
        feedTwice(tracker, board)
        assertEquals(PlayerSide.BLACK, tracker.activeColor)

        val resetResult = feedTwice(tracker, BoardStateTracker.startingBoard()) as BoardUpdateResult.Updated
        assertTrue(resetResult.isStartingPosition)
        assertEquals(PlayerSide.WHITE, resetResult.activeColor)
        assertEquals(
            "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1",
            resetResult.fen
        )
    }

    @Test
    fun `keeps player turn when 2 plies occur within one capture interval (fast bot reply)`() {
        val tracker = BoardStateTracker()
        tracker.resetToStartingPosition()

        // Both White (e2->e4) and Black (e7->e5) move before next scan completes.
        val board = copyBoard(BoardStateTracker.startingBoard())
        board[6][4] = PieceType.EMPTY
        board[4][4] = PieceType.WP
        board[1][4] = PieceType.EMPTY
        board[3][4] = PieceType.BP

        val updated = feedTwice(tracker, board) as BoardUpdateResult.Updated
        assertEquals(PlayerSide.WHITE, updated.activeColor)
        assertEquals(
            "rnbqkbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR w KQkq e6 0 2",
            updated.fen
        )
    }

    @Test
    fun `rejects illegal back-rank pawns and adjacent kings to protect Stockfish`() {
        val tracker = BoardStateTracker()
        tracker.resetToStartingPosition()

        // Pawn on rank 8 (row 0)
        val backRankPawn = copyBoard(BoardStateTracker.startingBoard())
        backRankPawn[0][0] = PieceType.WP
        assertTrue(tracker.onFrame(backRankPawn) is BoardUpdateResult.Rejected)

        // Adjacent kings
        val adjacentKings = Array(8) { Array(8) { PieceType.EMPTY } }
        adjacentKings[4][4] = PieceType.WK
        adjacentKings[4][5] = PieceType.BK
        assertTrue(tracker.onFrame(adjacentKings) is BoardUpdateResult.Rejected)
    }

    @Test
    fun `reconciles active color when a king is in check so Stockfish never receives illegal check FEN`() {
        val tracker = BoardStateTracker()
        tracker.setDefaultActiveColorIfEmpty(PlayerSide.WHITE)

        // White Queen on e7 delivers check to Black King on e8 -> MUST be Black's turn!
        val board = Array(8) { Array(8) { PieceType.EMPTY } }
        board[0][4] = PieceType.BK
        board[1][4] = PieceType.WQ
        board[7][4] = PieceType.WK

        val updated = feedTwice(tracker, board) as BoardUpdateResult.Updated
        assertEquals(PlayerSide.BLACK, updated.activeColor)
        assertTrue(BoardStateTracker.isKingAttacked(board, PlayerSide.BLACK))
    }

    @Test
    fun `rejects Game Over modal overlay and legal-move dot piece inflation while allowing new game reset`() {
        val tracker = BoardStateTracker()
        tracker.resetToStartingPosition()

        // Make a legal opening move 1. e4 first.
        val afterE4 = copyBoard(BoardStateTracker.startingBoard())
        afterE4[6][4] = PieceType.EMPTY
        afterE4[4][4] = PieceType.WP
        feedTwice(tracker, afterE4)

        // Simulate legal-move dots or hallucinated piece increasing White's piece count from 16 -> 17.
        val dotPolluted = copyBoard(afterE4)
        dotPolluted[3][4] = PieceType.WP
        // 1st frame stabilizes, 2nd frame hits transition validation -> Rejected!
        tracker.onFrame(dotPolluted)
        val dotResult = tracker.onFrame(dotPolluted)
        assertTrue("Expected piece-inflation rejection, got $dotResult", dotResult is BoardUpdateResult.Rejected)

        // Simulate Game Over modal covering middle 10 squares while Kings remain visible.
        val modalBoard = copyBoard(afterE4)
        for (c in 0 until 8) modalBoard[3][c] = PieceType.EMPTY
        modalBoard[4][4] = PieceType.EMPTY
        modalBoard[6][0] = PieceType.EMPTY
        modalBoard[6][1] = PieceType.EMPTY
        modalBoard[6][2] = PieceType.EMPTY
        modalBoard[6][3] = PieceType.EMPTY
        modalBoard[6][5] = PieceType.EMPTY
        modalBoard[6][6] = PieceType.EMPTY
        modalBoard[6][7] = PieceType.EMPTY
        modalBoard[1][0] = PieceType.EMPTY
        modalBoard[1][1] = PieceType.EMPTY
        tracker.onFrame(modalBoard)
        val modalResult = tracker.onFrame(modalBoard)
        assertTrue("Expected Game Over modal (>8 squares changed) rejection, got $modalResult", modalResult is BoardUpdateResult.Rejected)

        // Starting a new game (startingBoard) must still reset cleanly!
        val newGame = feedTwice(tracker, BoardStateTracker.startingBoard())
        assertTrue(newGame is BoardUpdateResult.Updated && newGame.isStartingPosition)
    }

    @Test
    fun `pawn move with single-square opponent piece-type flicker still switches turn to opponent`() {
        val tracker = BoardStateTracker()
        tracker.resetToStartingPosition()

        // White plays 1. e4, while 1 Black square (b7) flickers BP -> BB (no Black origin emptied!).
        val afterE4WithBlackFlicker = copyBoard(BoardStateTracker.startingBoard())
        afterE4WithBlackFlicker[6][4] = PieceType.EMPTY
        afterE4WithBlackFlicker[4][4] = PieceType.WP
        afterE4WithBlackFlicker[1][1] = PieceType.BB

        val updated = feedTwice(tracker, afterE4WithBlackFlicker) as BoardUpdateResult.Updated
        assertEquals(
            "Must switch to BLACK (must NOT falsely classify as BOTH_MOVED)",
            PlayerSide.BLACK,
            updated.activeColor
        )
    }

    @Test
    fun `syncToBoard locks tracker to opponent turn so post-move frame does not re-trigger player analysis`() {
        val tracker = BoardStateTracker()
        val afterE4 = copyBoard(BoardStateTracker.startingBoard())
        afterE4[6][4] = PieceType.EMPTY
        afterE4[4][4] = PieceType.WP

        tracker.syncToBoard(afterE4, PlayerSide.BLACK)
        assertEquals(PlayerSide.BLACK, tracker.activeColor)

        val next = tracker.onFrame(afterE4)
        assertTrue(next is BoardUpdateResult.Unchanged)
        assertEquals(PlayerSide.BLACK, (next as BoardUpdateResult.Unchanged).activeColor)
    }

    @Test
    fun `rejects single-square piece disappearance so finger occlusion never flips turn back to player`() {
        val tracker = BoardStateTracker()
        tracker.resetToStartingPosition()

        // White plays 1. e4 -> now BLACK's turn
        val afterE4 = copyBoard(BoardStateTracker.startingBoard())
        afterE4[6][4] = PieceType.EMPTY
        afterE4[4][4] = PieceType.WP
        val afterWhite = feedTwice(tracker, afterE4) as BoardUpdateResult.Updated
        assertEquals(PlayerSide.BLACK, afterWhite.activeColor)

        // Thumb/shadow temporarily hides 1 Black pawn (a7 -> EMPTY) with ZERO destination square!
        val singleSquareOcclusion = copyBoard(afterE4)
        singleSquareOcclusion[1][0] = PieceType.EMPTY
        tracker.onFrame(singleSquareOcclusion)
        val result = tracker.onFrame(singleSquareOcclusion)
        assertTrue("Expected 1-square change to be Rejected, got $result", result is BoardUpdateResult.Rejected)
        assertEquals(PlayerSide.BLACK, tracker.activeColor)
    }

    @Test
    fun `en passant capture and transient opponent occlusion switch turn to opponent instead of BOTH_MOVED`() {
        // 1. En passant by White (e5xd6): e5 (WP->EMPTY), d5 (BP->EMPTY), d6 (EMPTY->WP).
        // Both White and Black origins emptied, but ZERO Black pieces appeared -> MUST switch to BLACK!
        val trackerEp = BoardStateTracker()
        val beforeEp = Array(8) { Array(8) { PieceType.EMPTY } }
        beforeEp[0][4] = PieceType.BK
        beforeEp[7][4] = PieceType.WK
        beforeEp[3][4] = PieceType.WP // e5
        beforeEp[3][3] = PieceType.BP // d5
        trackerEp.syncToBoard(beforeEp, PlayerSide.WHITE)

        val afterEp = copyBoard(beforeEp)
        afterEp[3][4] = PieceType.EMPTY
        afterEp[3][3] = PieceType.EMPTY
        afterEp[2][3] = PieceType.WP // d6
        val epUpdated = feedTwice(trackerEp, afterEp) as BoardUpdateResult.Updated
        assertEquals(PlayerSide.BLACK, epUpdated.activeColor)

        // 2. White move (e2->e4) + 1 Black pawn momentarily occluded (a7->EMPTY, zero Black arrival)
        // -> MUST still switch to BLACK so arrows NEVER reappear after White's move!
        val trackerNoise = BoardStateTracker()
        trackerNoise.resetToStartingPosition()
        val afterMoveWithNoise = copyBoard(BoardStateTracker.startingBoard())
        afterMoveWithNoise[6][4] = PieceType.EMPTY
        afterMoveWithNoise[4][4] = PieceType.WP
        afterMoveWithNoise[1][0] = PieceType.EMPTY
        val noiseUpdated = feedTwice(trackerNoise, afterMoveWithNoise) as BoardUpdateResult.Updated
        assertEquals(PlayerSide.BLACK, noiseUpdated.activeColor)

        // 3. Genuine 2-ply instant premove capture (White e2->e4, Black d5xe4) ->
        // Black piece DID appear on e4 -> MUST keep activeColor == WHITE!
        val trackerPremove = BoardStateTracker()
        val beforePremove = copyBoard(BoardStateTracker.startingBoard())
        beforePremove[1][3] = PieceType.EMPTY
        beforePremove[3][3] = PieceType.BP // d5
        trackerPremove.syncToBoard(beforePremove, PlayerSide.WHITE)

        val afterPremoveCapture = copyBoard(beforePremove)
        afterPremoveCapture[6][4] = PieceType.EMPTY // e2 emptied
        afterPremoveCapture[3][3] = PieceType.EMPTY // d5 emptied
        afterPremoveCapture[4][4] = PieceType.BP    // Black captured on e4!
        val premoveUpdated = feedTwice(trackerPremove, afterPremoveCapture) as BoardUpdateResult.Updated
        assertEquals(PlayerSide.WHITE, premoveUpdated.activeColor)
    }
}

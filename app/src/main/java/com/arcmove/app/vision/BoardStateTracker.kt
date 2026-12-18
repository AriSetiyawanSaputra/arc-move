package com.arcmove.app.vision

import com.arcmove.app.model.PlayerSide
import kotlin.math.abs

/**
 * Outcome of feeding a classified 8x8 board frame into [BoardStateTracker].
 */
sealed class BoardUpdateResult {
    data class Updated(
        val fen: String,
        val activeColor: PlayerSide,
        val isStartingPosition: Boolean = false
    ) : BoardUpdateResult()

    data class Unchanged(
        val fen: String,
        val activeColor: PlayerSide
    ) : BoardUpdateResult()

    data class Stabilizing(
        val consecutiveFrames: Int,
        val requiredFrames: Int
    ) : BoardUpdateResult()

    data class Rejected(val reason: String) : BoardUpdateResult()
}

/**
 * Pure Kotlin stateful chess board tracker (zero Android dependencies for JVM unit testing).
 *
 * Input matrix convention: `board[row][col]` normalized to standard White-at-bottom orientation,
 * where `row = 0` is rank 8 (`a8..h8`), `row = 7` is rank 1 (`a1..h1`), `col = 0` is file `a`.
 *
 * Safeguards preventing illegal Stockfish FENs:
 * - Frame stability debounce (requires [requiredStableFrames] identical consecutive frames, default 2)
 * - Exact 1 White King and 1 Black King, non-adjacent
 * - Zero pawns on rank 1 or rank 8
 * - Maximum piece/pawn counts per side
 * - Check legality verification (`isKingAttacked`): never emits a FEN where the non-moving side's
 *   king is in check (which causes Stockfish to abort)
 * - 2-ply fast-reply detection: if both White and Black moved within one capture tick (e.g., fast
 *   bot reply), keeps `activeColor` synced to the player instead of stalling on the opponent's turn
 */
class BoardStateTracker(
    private val requiredStableFrames: Int = DEFAULT_STABLE_FRAMES
) {

    private var lastStableBoard: Array<Array<PieceType>>? = null
    private var pendingBoard: Array<Array<PieceType>>? = null
    private var pendingStreak: Int = 0

    var activeColor: PlayerSide = PlayerSide.WHITE
        private set

    private var whiteKingSideCastle: Boolean = true
    private var whiteQueenSideCastle: Boolean = true
    private var blackKingSideCastle: Boolean = true
    private var blackQueenSideCastle: Boolean = true

    private var enPassantTarget: String = "-"
    private var halfmoveClock: Int = 0
    private var fullmoveNumber: Int = 1

    val currentFen: String?
        get() = lastStableBoard?.let { buildFen(it) }

    fun resetToStartingPosition(): String {
        val start = startingBoard()
        lastStableBoard = start.deepCopy()
        pendingBoard = start.deepCopy()
        pendingStreak = requiredStableFrames
        activeColor = PlayerSide.WHITE
        whiteKingSideCastle = true
        whiteQueenSideCastle = true
        blackKingSideCastle = true
        blackQueenSideCastle = true
        enPassantTarget = "-"
        halfmoveClock = 0
        fullmoveNumber = 1
        return buildFen(start)
    }

    /**
     * Sets the initial active color used when the first mid-game board is observed
     * without prior game history.
     */
    fun setDefaultActiveColorIfEmpty(side: PlayerSide) {
        if (lastStableBoard == null) {
            activeColor = side
        }
    }

    /**
     * Force-syncs tracker to a confirmed post-move [board] and explicit [nextActiveColor]
     * (used when a player move was confirmed by Sticky Arrows so the tracker stays locked to
     * the opponent's turn and never falsely re-triggers analysis for the player who just moved).
     */
    fun syncToBoard(board: Array<Array<PieceType>>, nextActiveColor: PlayerSide) {
        val whiteInCheck = isKingAttacked(board, PlayerSide.WHITE)
        val blackInCheck = isKingAttacked(board, PlayerSide.BLACK)
        lastStableBoard = board.deepCopy()
        pendingBoard = board.deepCopy()
        pendingStreak = requiredStableFrames
        activeColor = reconcileActiveColorWithChecks(nextActiveColor, whiteInCheck, blackInCheck)
        updateCastlingRights(board)
        enPassantTarget = "-"
    }

    fun clear() {
        lastStableBoard = null
        pendingBoard = null
        pendingStreak = 0
        activeColor = PlayerSide.WHITE
        whiteKingSideCastle = true
        whiteQueenSideCastle = true
        blackKingSideCastle = true
        blackQueenSideCastle = true
        enPassantTarget = "-"
        halfmoveClock = 0
        fullmoveNumber = 1
    }

    /**
     * Processes one classified 8x8 frame and returns a [BoardUpdateResult].
     */
    fun onFrame(board: Array<Array<PieceType>>): BoardUpdateResult {
        val validationError = validateBoard(board)
        if (validationError != null) {
            return BoardUpdateResult.Rejected(validationError)
        }

        val whiteInCheck = isKingAttacked(board, PlayerSide.WHITE)
        val blackInCheck = isKingAttacked(board, PlayerSide.BLACK)
        if (whiteInCheck && blackInCheck) {
            return BoardUpdateResult.Rejected("Posisi tidak legal: kedua Raja dalam posisi skak.")
        }

        val currentPending = pendingBoard
        if (currentPending != null && boardsEqual(currentPending, board)) {
            pendingStreak++
        } else {
            pendingBoard = board.deepCopy()
            pendingStreak = 1
        }

        if (pendingStreak < requiredStableFrames) {
            return BoardUpdateResult.Stabilizing(pendingStreak, requiredStableFrames)
        }

        val prevStable = lastStableBoard
        if (prevStable != null && boardsEqual(prevStable, board)) {
            return BoardUpdateResult.Unchanged(buildFen(prevStable), activeColor)
        }

        // Auto-reset if the standard starting position appears again (new game started).
        if (isStartingPosition(board)) {
            val fen = resetToStartingPosition()
            return BoardUpdateResult.Updated(
                fen = fen,
                activeColor = PlayerSide.WHITE,
                isStartingPosition = true
            )
        }

        // First stable mid-game board seen without prior history.
        if (prevStable == null) {
            lastStableBoard = board.deepCopy()
            activeColor = reconcileActiveColorWithChecks(activeColor, whiteInCheck, blackInCheck)
            inferInitialCastlingFromBoard(board)
            enPassantTarget = "-"
            halfmoveClock = 0
            fullmoveNumber = 1
            return BoardUpdateResult.Updated(
                fen = buildFen(board),
                activeColor = activeColor,
                isStartingPosition = false
            )
        }

        // Transition from previous stable board to new stable board.
        // Chess invariants guard against Game Over modals covering the middle of the board
        // and legal-move dots appearing on empty squares during piece selection:
        // 1) Neither side can ever gain total pieces during a game (even promotion keeps count equal).
        // 2) At most 8 squares can legitimately change in 1 move or a 2-ply fast reply.
        val transitionValidationError = validateTransition(prevStable, board)
        if (transitionValidationError != null) {
            return BoardUpdateResult.Rejected(transitionValidationError)
        }

        val transition = analyzeTransition(prevStable, board)
        val nextColor = when (transition) {
            TransitionKind.WHITE_MOVED -> PlayerSide.BLACK
            TransitionKind.BLACK_MOVED -> PlayerSide.WHITE
            TransitionKind.BOTH_MOVED -> activeColor // 2 plies occurred (e.g., player move + instant bot reply)
        }
        activeColor = reconcileActiveColorWithChecks(nextColor, whiteInCheck, blackInCheck)

        updateCastlingRights(board)
        enPassantTarget = when (transition) {
            TransitionKind.WHITE_MOVED -> detectEnPassantTarget(prevStable, board, PlayerSide.WHITE)
            TransitionKind.BLACK_MOVED -> detectEnPassantTarget(prevStable, board, PlayerSide.BLACK)
            TransitionKind.BOTH_MOVED -> {
                // Only keep en passant for the side that just moved second (the opponent of activeColor).
                val lastMover = if (activeColor == PlayerSide.WHITE) PlayerSide.BLACK else PlayerSide.WHITE
                detectEnPassantTarget(prevStable, board, lastMover)
            }
        }

        val wasPawnMoveOrCapture = isPawnMoveOrCapture(prevStable, board)
        if (wasPawnMoveOrCapture) {
            halfmoveClock = 0
        } else {
            halfmoveClock++
        }
        if (transition == TransitionKind.BLACK_MOVED || transition == TransitionKind.BOTH_MOVED) {
            fullmoveNumber++
        }

        lastStableBoard = board.deepCopy()
        return BoardUpdateResult.Updated(
            fen = buildFen(board),
            activeColor = activeColor,
            isStartingPosition = false
        )
    }

    private enum class TransitionKind {
        WHITE_MOVED,
        BLACK_MOVED,
        BOTH_MOVED
    }

    private fun validateTransition(
        prev: Array<Array<PieceType>>,
        curr: Array<Array<PieceType>>
    ): String? {
        var changedSquares = 0
        var prevWhite = 0
        var prevBlack = 0
        var currWhite = 0
        var currBlack = 0

        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val p = prev[r][c]
                val q = curr[r][c]
                if (p != q) changedSquares++
                if (p.isWhite) prevWhite++
                if (p.isBlack) prevBlack++
                if (q.isWhite) currWhite++
                if (q.isBlack) currBlack++
            }
        }

        if (changedSquares < MIN_LEGAL_CHANGED_SQUARES) {
            return "Perubahan hanya $changedSquares petak (bukan langkah legal; kemungkinan noise atau jari)."
        }
        if (changedSquares > MAX_LEGAL_CHANGED_SQUARES) {
            return "Terlalu banyak petak berubah sekaligus ($changedSquares petak — kemungkinan modal Game Over)."
        }
        if (currWhite > prevWhite || currBlack > prevBlack) {
            return "Jumlah bidak bertambah secara tidak legal (W:$prevWhite->$currWhite, B:$prevBlack->$currBlack)."
        }
        return null
    }

    private fun reconcileActiveColorWithChecks(
        candidate: PlayerSide,
        whiteInCheck: Boolean,
        blackInCheck: Boolean
    ): PlayerSide {
        // In legal chess, the side NOT to move can never be in check.
        return when {
            whiteInCheck && !blackInCheck -> PlayerSide.WHITE
            blackInCheck && !whiteInCheck -> PlayerSide.BLACK
            else -> candidate
        }
    }

    private fun validateBoard(board: Array<Array<PieceType>>): String? {
        if (board.size != 8 || board.any { it.size != 8 }) {
            return "Dimensi matriks papan bukan 8x8."
        }
        var whiteKings = 0
        var blackKings = 0
        var wkR = -1
        var wkC = -1
        var bkR = -1
        var bkC = -1
        var whitePieces = 0
        var blackPieces = 0
        var whitePawns = 0
        var blackPawns = 0

        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val p = board[r][c]
                if (p.isWhite) whitePieces++
                if (p.isBlack) blackPieces++
                when (p) {
                    PieceType.WK -> {
                        whiteKings++
                        wkR = r
                        wkC = c
                    }
                    PieceType.BK -> {
                        blackKings++
                        bkR = r
                        bkC = c
                    }
                    PieceType.WP -> {
                        if (r == 0 || r == 7) {
                            return "Posisi tidak legal: pion Putih pada baris ${8 - r}."
                        }
                        whitePawns++
                    }
                    PieceType.BP -> {
                        if (r == 0 || r == 7) {
                            return "Posisi tidak legal: pion Hitam pada baris ${8 - r}."
                        }
                        blackPawns++
                    }
                    else -> Unit
                }
            }
        }
        if (whiteKings != 1 || blackKings != 1) {
            return "Jumlah Raja tidak valid (WK=$whiteKings, BK=$blackKings); wajib tepat 1 Raja Putih dan 1 Raja Hitam."
        }
        if (abs(wkR - bkR) <= 1 && abs(wkC - bkC) <= 1) {
            return "Posisi tidak legal: kedua Raja bersebelahan."
        }
        if (whitePieces > 16 || blackPieces > 16 || whitePawns > 8 || blackPawns > 8) {
            return "Jumlah bidak melebihi batas legal (W=$whitePieces, B=$blackPieces)."
        }
        return null
    }

    /**
     * Determines whether White moved, Black moved, or BOTH sides moved (2-ply fast reply/premove)
     * between [prev] and [curr].
     *
     * Strictly counts arrivals onto squares NOT previously occupied by the same color, and requires
     * BOTH a White origin square AND a Black origin square to become empty before classifying
     * [TransitionKind.BOTH_MOVED] — preventing single-square same-color misclassifications (e.g.
     * `BP -> BB` while White plays `e2->e4`) from keeping `activeColor` on the player's side.
     */
    private fun analyzeTransition(
        prev: Array<Array<PieceType>>,
        curr: Array<Array<PieceType>>
    ): TransitionKind {
        var whiteAppeared = 0
        var blackAppeared = 0
        var whiteOriginEmptied = 0
        var blackOriginEmptied = 0

        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val p = prev[r][c]
                val q = curr[r][c]
                if (p == q) continue

                if (q.isWhite && !p.isWhite) whiteAppeared++
                if (q.isBlack && !p.isBlack) blackAppeared++
                if (p.isWhite && q.isEmpty) whiteOriginEmptied++
                if (p.isBlack && q.isEmpty) blackOriginEmptied++
            }
        }

        // True 2-ply (player move + instant opponent reply/premove) ALWAYS vacates at least
        // one White origin square, one Black origin square, AND lands the opponent's piece on a
        // destination square (`opponentAppeared >= 1`). Requiring `opponentAppeared >= 1` prevents
        // en passant captures and single-square opponent-piece noise from falsely returning
        // `BOTH_MOVED` and keeping `activeColor` stuck on the player who just moved.
        val opponentAppeared = if (activeColor == PlayerSide.WHITE) blackAppeared else whiteAppeared
        if (whiteOriginEmptied >= 1 && blackOriginEmptied >= 1 && opponentAppeared >= 1) {
            return TransitionKind.BOTH_MOVED
        }

        return when {
            whiteOriginEmptied > blackOriginEmptied -> TransitionKind.WHITE_MOVED
            blackOriginEmptied > whiteOriginEmptied -> TransitionKind.BLACK_MOVED
            whiteAppeared > blackAppeared -> TransitionKind.WHITE_MOVED
            blackAppeared > whiteAppeared -> TransitionKind.BLACK_MOVED
            else -> if (activeColor == PlayerSide.WHITE) TransitionKind.WHITE_MOVED else TransitionKind.BLACK_MOVED
        }
    }

    private fun inferInitialCastlingFromBoard(board: Array<Array<PieceType>>) {
        whiteKingSideCastle = board[7][4] == PieceType.WK && board[7][7] == PieceType.WR
        whiteQueenSideCastle = board[7][4] == PieceType.WK && board[7][0] == PieceType.WR
        blackKingSideCastle = board[0][4] == PieceType.BK && board[0][7] == PieceType.BR
        blackQueenSideCastle = board[0][4] == PieceType.BK && board[0][0] == PieceType.BR
    }

    private fun updateCastlingRights(curr: Array<Array<PieceType>>) {
        if (curr[7][4] != PieceType.WK) {
            whiteKingSideCastle = false
            whiteQueenSideCastle = false
        }
        if (curr[7][7] != PieceType.WR) {
            whiteKingSideCastle = false
        }
        if (curr[7][0] != PieceType.WR) {
            whiteQueenSideCastle = false
        }
        if (curr[0][4] != PieceType.BK) {
            blackKingSideCastle = false
            blackQueenSideCastle = false
        }
        if (curr[0][7] != PieceType.BR) {
            blackKingSideCastle = false
        }
        if (curr[0][0] != PieceType.BR) {
            blackQueenSideCastle = false
        }
    }

    private fun detectEnPassantTarget(
        prev: Array<Array<PieceType>>,
        curr: Array<Array<PieceType>>,
        moverSide: PlayerSide
    ): String {
        if (moverSide == PlayerSide.WHITE) {
            for (c in 0 until 8) {
                if (prev[6][c] == PieceType.WP &&
                    curr[6][c] == PieceType.EMPTY &&
                    prev[5][c] == PieceType.EMPTY &&
                    curr[5][c] == PieceType.EMPTY &&
                    prev[4][c] == PieceType.EMPTY &&
                    curr[4][c] == PieceType.WP
                ) {
                    return "${'a' + c}3"
                }
            }
        } else {
            for (c in 0 until 8) {
                if (prev[1][c] == PieceType.BP &&
                    curr[1][c] == PieceType.EMPTY &&
                    prev[2][c] == PieceType.EMPTY &&
                    curr[2][c] == PieceType.EMPTY &&
                    prev[3][c] == PieceType.EMPTY &&
                    curr[3][c] == PieceType.BP
                ) {
                    return "${'a' + c}6"
                }
            }
        }
        return "-"
    }

    private fun isPawnMoveOrCapture(
        prev: Array<Array<PieceType>>,
        curr: Array<Array<PieceType>>
    ): Boolean {
        var prevPieceCount = 0
        var currPieceCount = 0
        var pawnChanged = false
        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val p = prev[r][c]
                val q = curr[r][c]
                if (!p.isEmpty) prevPieceCount++
                if (!q.isEmpty) currPieceCount++
                if (p != q && (p == PieceType.WP || p == PieceType.BP || q == PieceType.WP || q == PieceType.BP)) {
                    pawnChanged = true
                }
            }
        }
        return pawnChanged || currPieceCount < prevPieceCount
    }

    private fun buildFen(board: Array<Array<PieceType>>): String {
        val sb = StringBuilder(72)
        for (r in 0 until 8) {
            var emptyCount = 0
            for (c in 0 until 8) {
                val piece = board[r][c]
                if (piece == PieceType.EMPTY) {
                    emptyCount++
                } else {
                    if (emptyCount > 0) {
                        sb.append(emptyCount)
                        emptyCount = 0
                    }
                    sb.append(piece.fenChar)
                }
            }
            if (emptyCount > 0) sb.append(emptyCount)
            if (r < 7) sb.append('/')
        }

        val sideChar = if (activeColor == PlayerSide.WHITE) 'w' else 'b'
        val castling = buildString {
            if (whiteKingSideCastle) append('K')
            if (whiteQueenSideCastle) append('Q')
            if (blackKingSideCastle) append('k')
            if (blackQueenSideCastle) append('q')
        }.ifEmpty { "-" }

        sb.append(' ').append(sideChar)
            .append(' ').append(castling)
            .append(' ').append(enPassantTarget)
            .append(' ').append(halfmoveClock)
            .append(' ').append(fullmoveNumber)

        return sb.toString()
    }

    private fun Array<Array<PieceType>>.deepCopy(): Array<Array<PieceType>> {
        return Array(8) { r -> this[r].copyOf() }
    }

    companion object {
        const val DEFAULT_STABLE_FRAMES = 2
        private const val MIN_LEGAL_CHANGED_SQUARES = 2
        private const val MAX_LEGAL_CHANGED_SQUARES = 8

        private val STARTING_BOARD = startingBoard()
        private val KNIGHT_OFFSETS = arrayOf(
            -2 to -1, -2 to 1, -1 to -2, -1 to 2,
            1 to -2, 1 to 2, 2 to -1, 2 to 1
        )
        private val ORTHO_DIRS = arrayOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1)
        private val DIAG_DIRS = arrayOf(-1 to -1, -1 to 1, 1 to -1, 1 to 1)

        fun startingBoard(): Array<Array<PieceType>> = arrayOf(
            arrayOf(PieceType.BR, PieceType.BN, PieceType.BB, PieceType.BQ, PieceType.BK, PieceType.BB, PieceType.BN, PieceType.BR),
            Array(8) { PieceType.BP },
            Array(8) { PieceType.EMPTY },
            Array(8) { PieceType.EMPTY },
            Array(8) { PieceType.EMPTY },
            Array(8) { PieceType.EMPTY },
            Array(8) { PieceType.WP },
            arrayOf(PieceType.WR, PieceType.WN, PieceType.WB, PieceType.WQ, PieceType.WK, PieceType.WB, PieceType.WN, PieceType.WR)
        )

        fun isStartingPosition(board: Array<Array<PieceType>>): Boolean {
            return boardsEqual(board, STARTING_BOARD)
        }

        fun boardsEqual(a: Array<Array<PieceType>>, b: Array<Array<PieceType>>): Boolean {
            if (a.size != b.size) return false
            for (r in a.indices) {
                if (!a[r].contentEquals(b[r])) return false
            }
            return true
        }

        /**
         * Returns true if the king of [kingSide] is currently attacked by any opposing piece.
         */
        fun isKingAttacked(board: Array<Array<PieceType>>, kingSide: PlayerSide): Boolean {
            val targetKing = if (kingSide == PlayerSide.WHITE) PieceType.WK else PieceType.BK
            var kr = -1
            var kc = -1
            for (r in 0 until 8) {
                for (c in 0 until 8) {
                    if (board[r][c] == targetKing) {
                        kr = r
                        kc = c
                        break
                    }
                }
                if (kr >= 0) break
            }
            if (kr < 0) return false

            val enemyPawn = if (kingSide == PlayerSide.WHITE) PieceType.BP else PieceType.WP
            val enemyKnight = if (kingSide == PlayerSide.WHITE) PieceType.BN else PieceType.WN
            val enemyBishop = if (kingSide == PlayerSide.WHITE) PieceType.BB else PieceType.WB
            val enemyRook = if (kingSide == PlayerSide.WHITE) PieceType.BR else PieceType.WR
            val enemyQueen = if (kingSide == PlayerSide.WHITE) PieceType.BQ else PieceType.WQ
            val enemyKing = if (kingSide == PlayerSide.WHITE) PieceType.BK else PieceType.WK

            // 1. Enemy pawn attacks (Black pawns attack downward +1 row; White pawns attack upward -1 row).
            val pawnRow = if (kingSide == PlayerSide.WHITE) kr - 1 else kr + 1
            if (pawnRow in 0..7) {
                if (kc - 1 >= 0 && board[pawnRow][kc - 1] == enemyPawn) return true
                if (kc + 1 <= 7 && board[pawnRow][kc + 1] == enemyPawn) return true
            }

            // 2. Enemy knight attacks.
            for ((dr, dc) in KNIGHT_OFFSETS) {
                val r = kr + dr
                val c = kc + dc
                if (r in 0..7 && c in 0..7 && board[r][c] == enemyKnight) return true
            }

            // 3. Enemy king adjacency.
            for (dr in -1..1) {
                for (dc in -1..1) {
                    if (dr == 0 && dc == 0) continue
                    val r = kr + dr
                    val c = kc + dc
                    if (r in 0..7 && c in 0..7 && board[r][c] == enemyKing) return true
                }
            }

            // 4. Orthogonal sliding rays (Rook / Queen).
            for ((dr, dc) in ORTHO_DIRS) {
                var r = kr + dr
                var c = kc + dc
                while (r in 0..7 && c in 0..7) {
                    val p = board[r][c]
                    if (p != PieceType.EMPTY) {
                        if (p == enemyRook || p == enemyQueen) return true
                        break
                    }
                    r += dr
                    c += dc
                }
            }

            // 5. Diagonal sliding rays (Bishop / Queen).
            for ((dr, dc) in DIAG_DIRS) {
                var r = kr + dr
                var c = kc + dc
                while (r in 0..7 && c in 0..7) {
                    val p = board[r][c]
                    if (p != PieceType.EMPTY) {
                        if (p == enemyBishop || p == enemyQueen) return true
                        break
                    }
                    r += dr
                    c += dc
                }
            }

            return false
        }
    }
}

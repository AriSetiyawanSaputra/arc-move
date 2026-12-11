package com.arcmove.app.util

import com.arcmove.app.model.PlayerSide
import kotlin.math.abs

/**
 * Pure Kotlin axis-aligned board rectangle in screen/overlay pixel coordinates.
 */
data class BoardBounds(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val squareWidth: Float get() = width / 8f
    val squareHeight: Float get() = height / 8f
    val isValid: Boolean get() = width > 0f && height > 0f
}

/**
 * Pure Kotlin 2D point in screen/overlay pixel coordinates.
 */
data class ScreenPoint(
    val x: Float,
    val y: Float
)

/**
 * Parsed algebraic square coordinates: file in 0..7 ('a'..'h'), rank in 0..7 ('1'..'8').
 */
data class ChessSquare(
    val file: Int,
    val rank: Int
) {
    val notation: String
        get() = "${('a' + file)}${('1' + rank)}"
}

/**
 * Fully mapped UCI move ready for canvas rendering or gesture execution.
 */
data class MappedUciMove(
    val uciMove: String,
    val fromSquare: ChessSquare,
    val toSquare: ChessSquare,
    val fromPoint: ScreenPoint,
    val toPoint: ScreenPoint,
    val isKnightMove: Boolean,
    val elbowPoint: ScreenPoint?,
    val promotionPiece: Char? = null
)

/**
 * Pure Kotlin coordinate mapper converting chess squares ('a1'..'h8') and UCI moves
 * (e.g., "e2e4", "g1f3", "e7e8q") into pixel centers for both WHITE and BLACK orientations.
 */
object CoordinateMapper {

    /**
     * Parses a 2-character algebraic square string (case-insensitive), returning null if invalid.
     */
    fun parseSquare(square: String): ChessSquare? {
        val trimmed = square.trim().lowercase()
        if (trimmed.length != 2) return null
        val fileChar = trimmed[0]
        val rankChar = trimmed[1]
        if (fileChar !in 'a'..'h' || rankChar !in '1'..'8') return null
        return ChessSquare(
            file = fileChar - 'a',
            rank = rankChar - '1'
        )
    }

    /**
     * Returns true if the move between [from] and [to] is a standard chess knight L-jump:
     * (|Δfile| == 2 && |Δrank| == 1) || (|Δfile| == 1 && |Δrank| == 2).
     */
    fun isKnightMove(from: ChessSquare, to: ChessSquare): Boolean {
        val dFile = abs(to.file - from.file)
        val dRank = abs(to.rank - from.rank)
        return (dFile == 2 && dRank == 1) || (dFile == 1 && dRank == 2)
    }

    /**
     * Returns true if [uciMove] (4 or 5 characters, e.g. "g1f3") represents a knight move.
     */
    fun isKnightMove(uciMove: String): Boolean {
        val trimmed = uciMove.trim()
        if (trimmed.length < 4) return false
        val from = parseSquare(trimmed.substring(0, 2)) ?: return false
        val to = parseSquare(trimmed.substring(2, 4)) ?: return false
        return isKnightMove(from, to)
    }

    /**
     * Maps a [ChessSquare] to its center pixel coordinate inside [boardBounds] for [playerSide].
     *
     * - [PlayerSide.WHITE]: a8 is top-left, h1 is bottom-right.
     * - [PlayerSide.BLACK]: h1 is top-left, a8 is bottom-right (180-degree rotation).
     */
    fun squareToCenter(
        square: ChessSquare,
        boardBounds: BoardBounds,
        playerSide: PlayerSide
    ): ScreenPoint {
        val col = when (playerSide) {
            PlayerSide.WHITE -> square.file
            PlayerSide.BLACK -> 7 - square.file
        }
        val row = when (playerSide) {
            PlayerSide.WHITE -> 7 - square.rank
            PlayerSide.BLACK -> square.rank
        }
        val cx = boardBounds.left + (col + 0.5f) * boardBounds.squareWidth
        val cy = boardBounds.top + (row + 0.5f) * boardBounds.squareHeight
        return ScreenPoint(cx, cy)
    }

    /**
     * Convenience overload accepting algebraic notation (e.g., "e4", "a1", "h8").
     */
    fun squareToCenter(
        squareNotation: String,
        boardBounds: BoardBounds,
        playerSide: PlayerSide
    ): ScreenPoint? {
        val square = parseSquare(squareNotation) ?: return null
        if (!boardBounds.isValid) return null
        return squareToCenter(square, boardBounds, playerSide)
    }

    /**
     * Computes the 90-degree L-path elbow point for a knight move, following the
     * 2-square long axis first and then turning 1 square toward the destination.
     * Returns null if the move is not a knight move.
     */
    fun computeKnightElbow(
        from: ChessSquare,
        to: ChessSquare,
        fromPoint: ScreenPoint,
        toPoint: ScreenPoint
    ): ScreenPoint? {
        val dFile = abs(to.file - from.file)
        val dRank = abs(to.rank - from.rank)
        return when {
            dFile == 2 && dRank == 1 -> ScreenPoint(x = toPoint.x, y = fromPoint.y)
            dFile == 1 && dRank == 2 -> ScreenPoint(x = fromPoint.x, y = toPoint.y)
            else -> null
        }
    }

    /**
     * Maps a 4- or 5-character UCI move string (e.g., "e2e4", "g1f3", "e7e8q") into pixel
     * endpoints, knight-move flag, and optional 90-degree elbow point.
     */
    fun mapUciMove(
        uciMove: String,
        boardBounds: BoardBounds,
        playerSide: PlayerSide
    ): MappedUciMove? {
        if (!boardBounds.isValid) return null
        val trimmed = uciMove.trim().lowercase()
        if (trimmed.length != 4 && trimmed.length != 5) return null

        val fromSquare = parseSquare(trimmed.substring(0, 2)) ?: return null
        val toSquare = parseSquare(trimmed.substring(2, 4)) ?: return null
        val promotion = if (trimmed.length == 5) {
            trimmed[4].takeIf { it in setOf('q', 'r', 'b', 'n') } ?: return null
        } else {
            null
        }

        val fromPoint = squareToCenter(fromSquare, boardBounds, playerSide)
        val toPoint = squareToCenter(toSquare, boardBounds, playerSide)
        val knight = isKnightMove(fromSquare, toSquare)
        val elbow = if (knight) {
            computeKnightElbow(fromSquare, toSquare, fromPoint, toPoint)
        } else {
            null
        }

        return MappedUciMove(
            uciMove = trimmed,
            fromSquare = fromSquare,
            toSquare = toSquare,
            fromPoint = fromPoint,
            toPoint = toPoint,
            isKnightMove = knight,
            elbowPoint = elbow,
            promotionPiece = promotion
        )
    }
}

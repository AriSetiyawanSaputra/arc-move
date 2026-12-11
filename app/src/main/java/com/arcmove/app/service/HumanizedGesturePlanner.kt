package com.arcmove.app.service

import com.arcmove.app.model.PlayerSide
import com.arcmove.app.util.BoardBounds
import com.arcmove.app.util.CoordinateMapper
import com.arcmove.app.util.ScreenPoint
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.random.Random

enum class GestureStyle {
    TAP_TO_TAP,
    SMOOTH_DRAG
}

data class HumanizedGestureConfig(
    val minDelayMs: Long = DEFAULT_MIN_DELAY_MS,
    val maxDelayMs: Long = DEFAULT_MAX_DELAY_MS,
    val gestureStyle: GestureStyle = GestureStyle.TAP_TO_TAP,
    val maxJitterFraction: Float = MAX_SAFE_JITTER_FRACTION
) {
    companion object {
        const val MIN_ALLOWED_DELAY_MS = 200L
        const val DEFAULT_MIN_DELAY_MS = 600L
        const val DEFAULT_MAX_DELAY_MS = 2000L
        const val MAX_SAFE_JITTER_FRACTION = 0.15f
    }
}

sealed class PlannedGesture {
    data class TapToTap(
        val uciMove: String,
        val thinkDelayMs: Long,
        val fromPoint: ScreenPoint,
        val toPoint: ScreenPoint,
        val tap1DurationMs: Long,
        val interTapGapMs: Long,
        val tap2DurationMs: Long
    ) : PlannedGesture()

    data class SmoothDrag(
        val uciMove: String,
        val thinkDelayMs: Long,
        val fromPoint: ScreenPoint,
        val controlPoint: ScreenPoint,
        val toPoint: ScreenPoint,
        val dragDurationMs: Long
    ) : PlannedGesture()

    data class PromotionAutoPause(
        val uciMove: String
    ) : PlannedGesture()

    data class InvalidMove(
        val reason: String
    ) : PlannedGesture()
}

/**
 * Pure Kotlin planner for Mode 3 Auto-Move gestures (zero Android imports for JVM testing).
 *
 * Guarantees:
 * - Bell-shaped humanized thinking delay strictly bounded to `[minDelayMs, maxDelayMs]`
 * - Random pixel jitter strictly bounded within `±15%` of square width/height so touch points
 *   never spill into adjacent squares
 * - Safe auto-pause on 5-character promotion UCI moves (e.g., `e7e8q`, `a2a1n`)
 */
object HumanizedGesturePlanner {

    private const val TAP_DURATION_MIN_MS = 45L
    private const val TAP_DURATION_MAX_MS = 95L
    private const val INTER_TAP_GAP_MIN_MS = 120L
    private const val INTER_TAP_GAP_MAX_MS = 260L
    private const val DRAG_DURATION_MIN_MS = 180L
    private const val DRAG_DURATION_MAX_MS = 320L

    /**
     * Returns true if [uciMove] is a valid 5-character pawn promotion move (e.g., "e7e8q").
     */
    fun isPromotionMove(uciMove: String): Boolean {
        val trimmed = uciMove.trim().lowercase()
        if (trimmed.length != 5) return false
        val from = CoordinateMapper.parseSquare(trimmed.substring(0, 2)) ?: return false
        val to = CoordinateMapper.parseSquare(trimmed.substring(2, 4)) ?: return false
        val promoChar = trimmed[4]
        return from != to && promoChar in setOf('q', 'r', 'b', 'n')
    }

    /**
     * Samples a pseudo-normal (3-sample Bates distribution) thinking delay strictly inside
     * `[safeMin, safeMax]`.
     */
    fun sampleThinkDelayMs(
        config: HumanizedGestureConfig,
        random: Random = Random.Default
    ): Long {
        val safeMin = config.minDelayMs.coerceAtLeast(HumanizedGestureConfig.MIN_ALLOWED_DELAY_MS)
        val safeMax = config.maxDelayMs.coerceAtLeast(safeMin + 1L)
        val bell = (random.nextDouble() + random.nextDouble() + random.nextDouble()) / 3.0
        val value = safeMin + (safeMax - safeMin) * bell
        return value.roundToLong().coerceIn(safeMin, safeMax)
    }

    /**
     * Applies random pixel jitter bounded strictly to `±maxJitterFraction` (capped at `±15%`)
     * of a single square's dimensions around [squareCenter].
     */
    fun applySquareJitter(
        squareCenter: ScreenPoint,
        boardBounds: BoardBounds,
        maxJitterFraction: Float = HumanizedGestureConfig.MAX_SAFE_JITTER_FRACTION,
        random: Random = Random.Default
    ): ScreenPoint {
        val clampedFraction = maxJitterFraction.coerceIn(0f, HumanizedGestureConfig.MAX_SAFE_JITTER_FRACTION)
        val maxOffsetX = boardBounds.squareWidth * clampedFraction
        val maxOffsetY = boardBounds.squareHeight * clampedFraction

        val dx = ((random.nextDouble() * 2.0 - 1.0) * maxOffsetX).toFloat()
            .coerceIn(-maxOffsetX, maxOffsetX)
        val dy = ((random.nextDouble() * 2.0 - 1.0) * maxOffsetY).toFloat()
            .coerceIn(-maxOffsetY, maxOffsetY)

        val jitteredX = (squareCenter.x + dx).coerceIn(boardBounds.left, boardBounds.right)
        val jitteredY = (squareCenter.y + dy).coerceIn(boardBounds.top, boardBounds.bottom)
        return ScreenPoint(jitteredX, jitteredY)
    }

    /**
     * Builds a complete humanized gesture plan for [uciMove] on [boardBounds].
     */
    fun planMove(
        uciMove: String,
        boardBounds: BoardBounds,
        playerSide: PlayerSide,
        config: HumanizedGestureConfig = HumanizedGestureConfig(),
        random: Random = Random.Default
    ): PlannedGesture {
        if (!boardBounds.isValid) {
            return PlannedGesture.InvalidMove("Koordinat papan kalibrasi tidak valid.")
        }
        val trimmed = uciMove.trim().lowercase()
        if (isPromotionMove(trimmed)) {
            return PlannedGesture.PromotionAutoPause(trimmed)
        }

        val mapped = CoordinateMapper.mapUciMove(trimmed, boardBounds, playerSide)
            ?: return PlannedGesture.InvalidMove("Notasi UCI tidak valid: $uciMove")

        val fromJittered = applySquareJitter(mapped.fromPoint, boardBounds, config.maxJitterFraction, random)
        val toJittered = applySquareJitter(mapped.toPoint, boardBounds, config.maxJitterFraction, random)
        val thinkDelay = sampleThinkDelayMs(config, random)

        return when (config.gestureStyle) {
            GestureStyle.TAP_TO_TAP -> PlannedGesture.TapToTap(
                uciMove = trimmed,
                thinkDelayMs = thinkDelay,
                fromPoint = fromJittered,
                toPoint = toJittered,
                tap1DurationMs = random.nextLong(TAP_DURATION_MIN_MS, TAP_DURATION_MAX_MS + 1),
                interTapGapMs = random.nextLong(INTER_TAP_GAP_MIN_MS, INTER_TAP_GAP_MAX_MS + 1),
                tap2DurationMs = random.nextLong(TAP_DURATION_MIN_MS, TAP_DURATION_MAX_MS + 1)
            )

            GestureStyle.SMOOTH_DRAG -> {
                val midX = (fromJittered.x + toJittered.x) * 0.5f
                val midY = (fromJittered.y + toJittered.y) * 0.5f
                val dx = toJittered.x - fromJittered.x
                val dy = toJittered.y - fromJittered.y
                val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)

                // Subtle organic perpendicular arc (within ±8% of distance, capped to 35% of square size).
                val maxArc = min(dist * 0.08f, boardBounds.squareWidth * 0.35f)
                val arcOffset = ((random.nextDouble() * 2.0 - 1.0) * maxArc).toFloat()
                val perpX = -dy / dist
                val perpY = dx / dist
                val ctrlX = (midX + perpX * arcOffset).coerceIn(boardBounds.left, boardBounds.right)
                val ctrlY = (midY + perpY * arcOffset).coerceIn(boardBounds.top, boardBounds.bottom)

                PlannedGesture.SmoothDrag(
                    uciMove = trimmed,
                    thinkDelayMs = thinkDelay,
                    fromPoint = fromJittered,
                    controlPoint = ScreenPoint(ctrlX, ctrlY),
                    toPoint = toJittered,
                    dragDurationMs = random.nextLong(DRAG_DURATION_MIN_MS, DRAG_DURATION_MAX_MS + 1)
                )
            }
        }
    }
}

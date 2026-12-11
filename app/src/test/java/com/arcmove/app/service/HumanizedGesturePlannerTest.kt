package com.arcmove.app.service

import com.arcmove.app.model.PlayerSide
import com.arcmove.app.util.BoardBounds
import com.arcmove.app.util.CoordinateMapper
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class HumanizedGesturePlannerTest {

    // 800x800 board at (100, 200) -> 100x100 px per square.
    private val board = BoardBounds(left = 100f, top = 200f, right = 900f, bottom = 1000f)

    @Test
    fun `humanized think delay stays strictly within configured bounds`() {
        val config = HumanizedGestureConfig(minDelayMs = 600L, maxDelayMs = 2000L)
        val rng = Random(42)

        repeat(200) {
            val delay = HumanizedGesturePlanner.sampleThinkDelayMs(config, rng)
            assertTrue("Delay $delay out of bounds [600, 2000]", delay in 600L..2000L)
        }
    }

    @Test
    fun `pixel jitter stays within 15 percent and never exits origin or destination square`() {
        val config = HumanizedGestureConfig(
            minDelayMs = 600L,
            maxDelayMs = 1800L,
            gestureStyle = GestureStyle.TAP_TO_TAP,
            maxJitterFraction = 0.25f // Even if caller passes > 15%, planner must cap at 15%!
        )
        val rng = Random(1234)
        val fromCenter = CoordinateMapper.squareToCenter("a1", board, PlayerSide.WHITE)!!
        val toCenter = CoordinateMapper.squareToCenter("h8", board, PlayerSide.WHITE)!!
        val maxAllowedOffset = board.squareWidth * 0.15f + 0.01f

        repeat(200) {
            val plan = HumanizedGesturePlanner.planMove(
                uciMove = "a1h8",
                boardBounds = board,
                playerSide = PlayerSide.WHITE,
                config = config,
                random = rng
            )
            assertTrue(plan is PlannedGesture.TapToTap)
            val tap = plan as PlannedGesture.TapToTap

            assertTrue(abs(tap.fromPoint.x - fromCenter.x) <= maxAllowedOffset)
            assertTrue(abs(tap.fromPoint.y - fromCenter.y) <= maxAllowedOffset)
            assertTrue(abs(tap.toPoint.x - toCenter.x) <= maxAllowedOffset)
            assertTrue(abs(tap.toPoint.y - toCenter.y) <= maxAllowedOffset)

            // Confirm touch points remain well inside the square bounds (±50% from center).
            assertTrue(tap.fromPoint.x in 100f..200f && tap.fromPoint.y in 900f..1000f)
            assertTrue(tap.toPoint.x in 800f..900f && tap.toPoint.y in 200f..300f)

            assertTrue(tap.tap1DurationMs in 45L..95L)
            assertTrue(tap.interTapGapMs in 120L..260L)
            assertTrue(tap.tap2DurationMs in 45L..95L)
        }
    }

    @Test
    fun `detects 5-char promotion moves and returns PromotionAutoPause`() {
        assertTrue(HumanizedGesturePlanner.isPromotionMove("e7e8q"))
        assertTrue(HumanizedGesturePlanner.isPromotionMove("a2a1n"))
        assertTrue(HumanizedGesturePlanner.isPromotionMove("h7h8r"))
        assertTrue(HumanizedGesturePlanner.isPromotionMove("b2b1b"))

        assertFalse(HumanizedGesturePlanner.isPromotionMove("e2e4"))
        assertFalse(HumanizedGesturePlanner.isPromotionMove("g1f3"))
        assertFalse(HumanizedGesturePlanner.isPromotionMove("e7e8x"))

        val planned = HumanizedGesturePlanner.planMove("e7e8q", board, PlayerSide.WHITE)
        assertTrue(planned is PlannedGesture.PromotionAutoPause)
    }

    @Test
    fun `smooth drag produces curved Bezier control point within board bounds and valid duration`() {
        val config = HumanizedGestureConfig(
            minDelayMs = 500L,
            maxDelayMs = 1200L,
            gestureStyle = GestureStyle.SMOOTH_DRAG
        )
        val plan = HumanizedGesturePlanner.planMove(
            uciMove = "e2e4",
            boardBounds = board,
            playerSide = PlayerSide.WHITE,
            config = config,
            random = Random(99)
        )
        assertTrue(plan is PlannedGesture.SmoothDrag)
        val drag = plan as PlannedGesture.SmoothDrag
        assertTrue(drag.thinkDelayMs in 500L..1200L)
        assertTrue(drag.dragDurationMs in 180L..320L)
        assertTrue(drag.controlPoint.x in board.left..board.right)
        assertTrue(drag.controlPoint.y in board.top..board.bottom)
    }
}

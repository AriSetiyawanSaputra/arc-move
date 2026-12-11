package com.arcmove.app.util

import com.arcmove.app.model.PlayerSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoordinateMapperTest {

    // 800x800 board offset at (100, 200) -> each square is exactly 100x100 px.
    private val board = BoardBounds(left = 100f, top = 200f, right = 900f, bottom = 1000f)

    @Test
    fun `maps corner and center squares accurately for WHITE orientation`() {
        // a1 -> bottom-left: col=0, row=7 -> (150, 950)
        val a1 = CoordinateMapper.squareToCenter("a1", board, PlayerSide.WHITE)
        assertNotNull(a1)
        assertEquals(150f, a1!!.x, 0.01f)
        assertEquals(950f, a1.y, 0.01f)

        // h8 -> top-right: col=7, row=0 -> (850, 250)
        val h8 = CoordinateMapper.squareToCenter("h8", board, PlayerSide.WHITE)
        assertNotNull(h8)
        assertEquals(850f, h8!!.x, 0.01f)
        assertEquals(250f, h8.y, 0.01f)

        // e4 -> file=4, rank=3 -> col=4, row=4 -> (550, 650)
        val e4 = CoordinateMapper.squareToCenter("e4", board, PlayerSide.WHITE)
        assertNotNull(e4)
        assertEquals(550f, e4!!.x, 0.01f)
        assertEquals(650f, e4.y, 0.01f)
    }

    @Test
    fun `maps corner and center squares rotated 180 degrees for BLACK orientation`() {
        // a1 -> top-right: col=7, row=0 -> (850, 250)
        val a1 = CoordinateMapper.squareToCenter("a1", board, PlayerSide.BLACK)
        assertNotNull(a1)
        assertEquals(850f, a1!!.x, 0.01f)
        assertEquals(250f, a1.y, 0.01f)

        // h8 -> bottom-left: col=0, row=7 -> (150, 950)
        val h8 = CoordinateMapper.squareToCenter("h8", board, PlayerSide.BLACK)
        assertNotNull(h8)
        assertEquals(150f, h8!!.x, 0.01f)
        assertEquals(950f, h8.y, 0.01f)

        // e4 -> file=4, rank=3 -> col=3, row=3 -> (450, 550)
        val e4 = CoordinateMapper.squareToCenter("e4", board, PlayerSide.BLACK)
        assertNotNull(e4)
        assertEquals(450f, e4!!.x, 0.01f)
        assertEquals(550f, e4.y, 0.01f)
    }

    @Test
    fun `detects all knight move shapes and rejects non-knight moves`() {
        // Vertical 2 + horizontal 1
        assertTrue(CoordinateMapper.isKnightMove("g1f3"))
        assertTrue(CoordinateMapper.isKnightMove("b1c3"))
        assertTrue(CoordinateMapper.isKnightMove("e4d6"))
        assertTrue(CoordinateMapper.isKnightMove("e4f2"))

        // Horizontal 2 + vertical 1
        assertTrue(CoordinateMapper.isKnightMove("e4g5"))
        assertTrue(CoordinateMapper.isKnightMove("e4c3"))
        assertTrue(CoordinateMapper.isKnightMove("d4f3"))

        // Non-knight moves
        assertFalse(CoordinateMapper.isKnightMove("e2e4"))
        assertFalse(CoordinateMapper.isKnightMove("c1f4"))
        assertFalse(CoordinateMapper.isKnightMove("a1a8"))
        assertFalse(CoordinateMapper.isKnightMove("e1g1"))
        assertFalse(CoordinateMapper.isKnightMove("e7e8q"))
    }

    @Test
    fun `computes 90-degree knight elbow following 2-square long axis first`() {
        // g1f3 (WHITE): vertical 2 squares (g1 -> g3), then left 1 square (g3 -> f3)
        val verticalKnight = CoordinateMapper.mapUciMove("g1f3", board, PlayerSide.WHITE)
        assertNotNull(verticalKnight)
        assertTrue(verticalKnight!!.isKnightMove)
        assertNotNull(verticalKnight.elbowPoint)
        val g3White = CoordinateMapper.squareToCenter("g3", board, PlayerSide.WHITE)!!
        assertEquals(g3White.x, verticalKnight.elbowPoint!!.x, 0.01f)
        assertEquals(g3White.y, verticalKnight.elbowPoint!!.y, 0.01f)

        // e4g5 (WHITE): horizontal 2 squares (e4 -> g4), then up 1 square (g4 -> g5)
        val horizontalKnight = CoordinateMapper.mapUciMove("e4g5", board, PlayerSide.WHITE)
        assertNotNull(horizontalKnight)
        assertTrue(horizontalKnight!!.isKnightMove)
        assertNotNull(horizontalKnight.elbowPoint)
        val g4White = CoordinateMapper.squareToCenter("g4", board, PlayerSide.WHITE)!!
        assertEquals(g4White.x, horizontalKnight.elbowPoint!!.x, 0.01f)
        assertEquals(g4White.y, horizontalKnight.elbowPoint!!.y, 0.01f)

        // g1f3 (BLACK): still goes 2 squares along rank axis first (g1 -> g3), then 1 square along file
        val verticalKnightBlack = CoordinateMapper.mapUciMove("g1f3", board, PlayerSide.BLACK)
        assertNotNull(verticalKnightBlack)
        val g3Black = CoordinateMapper.squareToCenter("g3", board, PlayerSide.BLACK)!!
        assertEquals(g3Black.x, verticalKnightBlack!!.elbowPoint!!.x, 0.01f)
        assertEquals(g3Black.y, verticalKnightBlack.elbowPoint!!.y, 0.01f)
    }

    @Test
    fun `handles promotion moves and rejects malformed UCI strings`() {
        val promo = CoordinateMapper.mapUciMove("e7e8q", board, PlayerSide.WHITE)
        assertNotNull(promo)
        assertFalse(promo!!.isKnightMove)
        assertNull(promo.elbowPoint)
        assertEquals('q', promo.promotionPiece)
        assertEquals("e7", promo.fromSquare.notation)
        assertEquals("e8", promo.toSquare.notation)

        assertNull(CoordinateMapper.mapUciMove("e2", board, PlayerSide.WHITE))
        assertNull(CoordinateMapper.mapUciMove("z1a2", board, PlayerSide.WHITE))
        assertNull(CoordinateMapper.mapUciMove("e7e8x", board, PlayerSide.WHITE))
        assertNull(CoordinateMapper.mapUciMove("e2e4", BoardBounds(0f, 0f, 0f, 0f), PlayerSide.WHITE))
    }
}

package com.arcmove.app.engine

import com.arcmove.app.model.PlayerSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FenSanityValidatorTest {

    @Test
    fun `accepts valid starting and midgame FENs`() {
        assertTrue(
            FenSanityValidator.validate(
                "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
            ) is FenValidationResult.Valid
        )
        assertTrue(
            FenSanityValidator.validate(
                "r1bqkb1r/pppp1ppp/2n2n2/4p2Q/2B1P3/8/PPPP1PPP/RNB1K1NR w KQkq - 4 4",
                expectedTurn = PlayerSide.WHITE
            ) is FenValidationResult.Valid
        )
        assertTrue(
            FenSanityValidator.validate(
                "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq e3 0 1",
                expectedTurn = PlayerSide.BLACK
            ) is FenValidationResult.Valid
        )
    }

    @Test
    fun `rejects FEN missing a king or having extra kings`() {
        val missingBlackKing = FenSanityValidator.validate(
            "rnbq1bnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQ - 0 1"
        )
        assertTrue(missingBlackKing is FenValidationResult.Invalid)

        val twoWhiteKings = FenSanityValidator.validate(
            "rnbqkbnr/pppppppp/8/8/4K3/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
        )
        assertTrue(twoWhiteKings is FenValidationResult.Invalid)
    }

    @Test
    fun `rejects FEN with adjacent kings`() {
        val adjacent = FenSanityValidator.validate("8/8/8/3Kk3/8/8/8/8 w - - 0 1")
        assertTrue(adjacent is FenValidationResult.Invalid)
    }

    @Test
    fun `rejects malformed 8x8 rank structure or illegal characters`() {
        // Only 7 ranks
        assertTrue(
            FenSanityValidator.validate("rnbqkbnr/pppppppp/8/8/8/PPPPPPPP/RNBQKBNR w - - 0 1")
                is FenValidationResult.Invalid
        )
        // Rank summing to 9 files
        assertTrue(
            FenSanityValidator.validate("rnbqkbnr/pppppppp/9/8/8/8/PPPPPPPP/RNBQKBNR w - - 0 1")
                is FenValidationResult.Invalid
        )
        // Rank summing to 7 files
        assertTrue(
            FenSanityValidator.validate("rnbqkbnr/ppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w - - 0 1")
                is FenValidationResult.Invalid
        )
        // Unknown character 'X'
        assertTrue(
            FenSanityValidator.validate("rnbqkbnr/pppppppp/7X/8/8/8/PPPPPPPP/RNBQKBNR w - - 0 1")
                is FenValidationResult.Invalid
        )
    }

    @Test
    fun `rejects pawns on rank 1 or rank 8`() {
        assertTrue(
            FenSanityValidator.validate("Pnbqkbnr/1ppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w - - 0 1")
                is FenValidationResult.Invalid
        )
        assertTrue(
            FenSanityValidator.validate("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPP1/RNBQKBNp w - - 0 1")
                is FenValidationResult.Invalid
        )
    }

    @Test
    fun `rejects invalid or inconsistent active turn`() {
        assertTrue(
            FenSanityValidator.validate("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR x - - 0 1")
                is FenValidationResult.Invalid
        )
        assertTrue(
            FenSanityValidator.validate(
                "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1",
                expectedTurn = PlayerSide.WHITE
            ) is FenValidationResult.Invalid
        )
        assertTrue(FenSanityValidator.validate("") is FenValidationResult.Invalid)
        assertTrue(FenSanityValidator.validate("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR") is FenValidationResult.Invalid)
    }

    @Test
    fun `extractBoardPlacement returns field zero cleanly`() {
        assertEquals(
            "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR",
            FenSanityValidator.extractBoardPlacement(
                "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq e3 0 1"
            )
        )
    }
}

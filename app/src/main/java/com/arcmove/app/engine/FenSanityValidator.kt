package com.arcmove.app.engine

import com.arcmove.app.model.PlayerSide
import kotlin.math.abs

sealed class FenValidationResult {
    data object Valid : FenValidationResult()
    data class Invalid(val reason: String) : FenValidationResult()
}

/**
 * Pure Kotlin FEN sanity validator executed BEFORE any FEN is sent to Stockfish.
 *
 * Enforces:
 * - Non-empty, single-line FEN with at least board placement and active turn fields
 * - Exact 8 slash-separated ranks, each summing to exactly 8 files
 * - Only valid chess piece letters (`PNBRQKpnbrqk`) and digits (`1`..`8`)
 * - Exactly 1 White King (`K`) and 1 Black King (`k`), non-adjacent
 * - Zero pawns (`P`/`p`) on rank 1 or rank 8
 * - Legal piece count ceilings (<= 16 per side, <= 8 pawns per side)
 * - Valid active turn (`w` or `b`), and optional consistency check against expected [PlayerSide]
 */
object FenSanityValidator {

    private const val VALID_PIECES = "PNBRQKpnbrqk"

    fun validate(
        fen: String?,
        expectedTurn: PlayerSide? = null
    ): FenValidationResult {
        val raw = fen?.trim().orEmpty()
        if (raw.isEmpty() || raw.contains('\n') || raw.contains('\r')) {
            return FenValidationResult.Invalid("FEN kosong atau mengandung baris baru.")
        }

        val fields = raw.split(Regex("\\s+"))
        if (fields.size < 2) {
            return FenValidationResult.Invalid("Format FEN tidak lengkap (minimal bidang papan & giliran).")
        }

        val placement = fields[0]
        val activeColor = fields[1]
        if (activeColor != "w" && activeColor != "b") {
            return FenValidationResult.Invalid("Giliran langkah tidak valid: '$activeColor' (harus 'w' atau 'b').")
        }

        if (expectedTurn != null) {
            val expectedToken = if (expectedTurn == PlayerSide.WHITE) "w" else "b"
            if (activeColor != expectedToken) {
                return FenValidationResult.Invalid(
                    "Giliran langkah ('$activeColor') tidak konsisten dengan sisi pemain ($expectedTurn)."
                )
            }
        }

        val ranks = placement.split('/')
        if (ranks.size != 8) {
            return FenValidationResult.Invalid("Struktur papan FEN tidak valid: ditemukan ${ranks.size} baris (wajib 8).")
        }

        var whiteKings = 0
        var blackKings = 0
        var wkRow = -1
        var wkCol = -1
        var bkRow = -1
        var bkCol = -1
        var whitePieces = 0
        var blackPieces = 0
        var whitePawns = 0
        var blackPawns = 0

        for (r in 0 until 8) {
            val rankStr = ranks[r]
            if (rankStr.isEmpty()) {
                return FenValidationResult.Invalid("Baris FEN #${8 - r} kosong.")
            }

            var fileCount = 0
            for (ch in rankStr) {
                when {
                    ch in '1'..'8' -> fileCount += (ch - '0')
                    ch in VALID_PIECES -> {
                        if (fileCount >= 8) {
                            return FenValidationResult.Invalid("Baris FEN #${8 - r} melebihi 8 kolom.")
                        }
                        when (ch) {
                            'K' -> {
                                whiteKings++
                                wkRow = r
                                wkCol = fileCount
                                whitePieces++
                            }
                            'k' -> {
                                blackKings++
                                bkRow = r
                                bkCol = fileCount
                                blackPieces++
                            }
                            'P' -> {
                                if (r == 0 || r == 7) {
                                    return FenValidationResult.Invalid("Pion Putih tidak legal pada baris 1 atau 8.")
                                }
                                whitePawns++
                                whitePieces++
                            }
                            'p' -> {
                                if (r == 0 || r == 7) {
                                    return FenValidationResult.Invalid("Pion Hitam tidak legal pada baris 1 atau 8.")
                                }
                                blackPawns++
                                blackPieces++
                            }
                            in 'A'..'Z' -> whitePieces++
                            else -> blackPieces++
                        }
                        fileCount++
                    }
                    else -> {
                        return FenValidationResult.Invalid("Karakter tidak dikenal '$ch' pada baris FEN #${8 - r}.")
                    }
                }
            }

            if (fileCount != 8) {
                return FenValidationResult.Invalid(
                    "Baris FEN #${8 - r} memiliki $fileCount kolom (wajib 8 kolom)."
                )
            }
        }

        if (whiteKings != 1 || blackKings != 1) {
            return FenValidationResult.Invalid(
                "Jumlah Raja tidak valid (Raja Putih=$whiteKings, Raja Hitam=$blackKings; wajib masing-masing 1)."
            )
        }

        if (abs(wkRow - bkRow) <= 1 && abs(wkCol - bkCol) <= 1) {
            return FenValidationResult.Invalid("Posisi tidak legal: kedua Raja bersebelahan.")
        }

        if (whitePawns > 8 || blackPawns > 8 || whitePieces > 16 || blackPieces > 16) {
            return FenValidationResult.Invalid(
                "Jumlah bidak melebihi batas legal (Putih=$whitePieces, Hitam=$blackPieces)."
            )
        }

        return FenValidationResult.Valid
    }

    /**
     * Extracts the 8x8 board placement token (field 0) from a FEN string for board equality checks.
     */
    fun extractBoardPlacement(fen: String?): String? {
        val raw = fen?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return raw.substringBefore(' ').takeIf { it.isNotEmpty() }
    }
}

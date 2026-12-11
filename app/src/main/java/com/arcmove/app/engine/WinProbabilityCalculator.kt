package com.arcmove.app.engine

import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * Pure Kotlin utility for converting Stockfish centipawn and mate evaluations
 * into Win% (0..100) and human-readable tactical labels.
 */
object WinProbabilityCalculator {

    private const val SIGMOID_COEFF = -0.00368208

    /**
     * Converts centipawn score (from side-to-move perspective) to Win% in [0, 100].
     *
     * Formula (PRD.md / AGENTS.md):
     * Win% = round(50 + 50 * (2 / (1 + exp(-0.00368208 * cp)) - 1))
     */
    fun fromCentipawns(cp: Int): Int {
        val raw = 50.0 + 50.0 * ((2.0 / (1.0 + exp(SIGMOID_COEFF * cp))) - 1.0)
        return raw.roundToInt().coerceIn(0, 100)
    }

    /**
     * Converts mate-in-N score to Win%:
     * N > 0 -> 100% (delivering mate), N < 0 -> 0% (getting mated).
     */
    fun fromMate(mateIn: Int): Int = when {
        mateIn > 0 -> 100
        mateIn < 0 -> 0
        else -> 50
    }

    /**
     * Formats short badge text for overlay pills and console badges:
     * "M3", "-M2", or "74%".
     */
    fun formatBadgeLabel(scoreCp: Int?, mateIn: Int?, winProbabilityPercent: Int): String {
        if (mateIn != null) {
            return when {
                mateIn > 0 -> "M$mateIn"
                mateIn < 0 -> "-M${abs(mateIn)}"
                else -> "M0"
            }
        }
        return "${winProbabilityPercent.coerceIn(0, 100)}%"
    }

    /**
     * Formats engine evaluation score for readable display:
     * "+1.45", "-0.82", "0.00", "M3", or "-M2".
     */
    fun formatScoreText(scoreCp: Int?, mateIn: Int?): String {
        if (mateIn != null) {
            return when {
                mateIn > 0 -> "M$mateIn"
                mateIn < 0 -> "-M${abs(mateIn)}"
                else -> "M0"
            }
        }
        if (scoreCp == null) return "--"
        val pawns = scoreCp / 100.0
        return when {
            scoreCp > 0 -> String.format(Locale.US, "+%.2f", pawns)
            scoreCp < 0 -> String.format(Locale.US, "%.2f", pawns)
            else -> "0.00"
        }
    }
}

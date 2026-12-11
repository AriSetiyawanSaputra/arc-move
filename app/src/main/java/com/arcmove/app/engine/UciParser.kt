package com.arcmove.app.engine

import com.arcmove.app.model.MoveCandidate

/**
 * Result of parsing a sequence of UCI output lines for a single search cycle.
 */
data class ParsedUciAnalysis(
    val candidates: List<MoveCandidate>,
    val maxDepth: Int,
    val bestMove: String? = null
)

/**
 * Parsed representation of a single Stockfish `info ... pv ...` line.
 */
data class ParsedUciInfoLine(
    val depth: Int,
    val multiPv: Int,
    val scoreCp: Int?,
    val mateIn: Int?,
    val isBound: Boolean,
    val uciMove: String,
    val pvLine: String
)

/**
 * Pure Kotlin UCI parser for Stockfish MultiPV=3 analysis output.
 */
object UciParser {

    /**
     * Parses a single UCI `info` line. Returns null if the line does not contain
     * valid score and principal variation (`pv`) data (e.g., `info string ...` or `currmove`).
     */
    fun parseInfoLine(line: String): ParsedUciInfoLine? {
        val trimmed = line.trim()
        if (!trimmed.startsWith("info ")) return null

        val tokens = trimmed.split(Regex("\\s+"))
        if (tokens.size < 6) return null

        var depth = 0
        var multiPv = 1
        var scoreCp: Int? = null
        var mateIn: Int? = null
        var isBound = false
        var pvStartIndex = -1

        var i = 1
        while (i < tokens.size) {
            when (tokens[i]) {
                "string" -> return null
                "depth" -> {
                    depth = tokens.getOrNull(i + 1)?.toIntOrNull() ?: depth
                    i += 2
                }
                "multipv" -> {
                    multiPv = tokens.getOrNull(i + 1)?.toIntOrNull() ?: multiPv
                    i += 2
                }
                "score" -> {
                    val scoreType = tokens.getOrNull(i + 1)
                    val scoreVal = tokens.getOrNull(i + 2)?.toIntOrNull()
                    if (scoreVal != null) {
                        when (scoreType) {
                            "cp" -> {
                                scoreCp = scoreVal
                                mateIn = null
                            }
                            "mate" -> {
                                mateIn = scoreVal
                                scoreCp = null
                            }
                        }
                    }
                    val boundToken = tokens.getOrNull(i + 3)
                    if (boundToken == "lowerbound" || boundToken == "upperbound") {
                        isBound = true
                        i += 4
                    } else {
                        i += 3
                    }
                }
                "pv" -> {
                    pvStartIndex = i + 1
                    break
                }
                else -> i++
            }
        }

        if (pvStartIndex < 0 || pvStartIndex >= tokens.size) return null
        if (scoreCp == null && mateIn == null) return null

        val pvMoves = tokens.subList(pvStartIndex, tokens.size)
        val firstMove = pvMoves.firstOrNull()?.takeIf { it.length >= 4 } ?: return null

        return ParsedUciInfoLine(
            depth = depth,
            multiPv = multiPv.coerceAtLeast(1),
            scoreCp = scoreCp,
            mateIn = mateIn,
            isBound = isBound,
            uciMove = firstMove,
            pvLine = pvMoves.joinToString(" ")
        )
    }

    /**
     * Extracts the move token from a `bestmove <move> [ponder <move>]` line.
     * Returns null if not a bestmove line or if the move is `(none)`.
     */
    fun parseBestMove(line: String): String? {
        val trimmed = line.trim()
        if (!trimmed.startsWith("bestmove ")) return null
        val move = trimmed.split(Regex("\\s+")).getOrNull(1) ?: return null
        return move.takeIf { it != "(none)" && it != "0000" && it.length >= 4 }
    }

    /**
     * Parses a complete list of UCI output lines from a single `go` command into
     * sorted MultiPV candidates (up to [maxCandidates], default 3).
     */
    fun parseLines(lines: Iterable<String>, maxCandidates: Int = 3): ParsedUciAnalysis {
        val accumulator = Accumulator(maxCandidates)
        for (line in lines) {
            accumulator.processLine(line)
        }
        return accumulator.build()
    }

    /**
     * Stateful line-by-line accumulator for streaming Stockfish stdout during `go`.
     */
    class Accumulator(private val maxCandidates: Int = 3) {

        private data class RankedEntry(
            val depth: Int,
            val isBound: Boolean,
            val candidate: MoveCandidate
        )

        private val byRank = mutableMapOf<Int, RankedEntry>()
        private var maxDepth = 0
        private var bestMove: String? = null

        fun processLine(line: String) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return

            if (trimmed.startsWith("bestmove ")) {
                bestMove = parseBestMove(trimmed)
                return
            }

            val parsed = parseInfoLine(trimmed) ?: return
            if (parsed.multiPv !in 1..maxCandidates) return

            if (parsed.depth > maxDepth) {
                maxDepth = parsed.depth
            }

            val existing = byRank[parsed.multiPv]
            val shouldReplace = when {
                existing == null -> true
                parsed.depth > existing.depth -> true
                parsed.depth == existing.depth -> !parsed.isBound || existing.isBound
                else -> false
            }

            if (shouldReplace) {
                val winPct = when {
                    parsed.mateIn != null -> WinProbabilityCalculator.fromMate(parsed.mateIn)
                    parsed.scoreCp != null -> WinProbabilityCalculator.fromCentipawns(parsed.scoreCp)
                    else -> 50
                }
                byRank[parsed.multiPv] = RankedEntry(
                    depth = parsed.depth,
                    isBound = parsed.isBound,
                    candidate = MoveCandidate(
                        rank = parsed.multiPv,
                        uciMove = parsed.uciMove,
                        scoreCp = parsed.scoreCp,
                        mateIn = parsed.mateIn,
                        winProbabilityPercent = winPct,
                        pvLine = parsed.pvLine
                    )
                )
            }
        }

        fun build(): ParsedUciAnalysis {
            val sorted = byRank.entries
                .sortedBy { it.key }
                .map { it.value.candidate }
                .take(maxCandidates)

            if (sorted.isEmpty() && bestMove != null) {
                val fallback = MoveCandidate(
                    rank = 1,
                    uciMove = bestMove!!,
                    scoreCp = 0,
                    mateIn = null,
                    winProbabilityPercent = 50,
                    pvLine = bestMove!!
                )
                return ParsedUciAnalysis(
                    candidates = listOf(fallback),
                    maxDepth = maxDepth,
                    bestMove = bestMove
                )
            }

            return ParsedUciAnalysis(
                candidates = sorted,
                maxDepth = maxDepth,
                bestMove = bestMove
            )
        }
    }
}

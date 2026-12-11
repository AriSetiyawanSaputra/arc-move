package com.arcmove.app.vision

/**
 * 13-class chess square label matching PRD.md FR-05 tensor class order:
 * 0=EMPTY, 1..6=White pieces, 7..12=Black pieces.
 */
enum class PieceType(val fenChar: Char?) {
    EMPTY(null),
    WP('P'),
    WN('N'),
    WB('B'),
    WR('R'),
    WQ('Q'),
    WK('K'),
    BP('p'),
    BN('n'),
    BB('b'),
    BR('r'),
    BQ('q'),
    BK('k');

    val isWhite: Boolean
        get() = ordinal in WP.ordinal..WK.ordinal

    val isBlack: Boolean
        get() = ordinal in BP.ordinal..BK.ordinal

    val isEmpty: Boolean
        get() = this == EMPTY

    companion object {
        fun fromIndex(index: Int): PieceType {
            return entries.getOrNull(index) ?: EMPTY
        }

        fun fromFenChar(c: Char): PieceType {
            return entries.firstOrNull { it.fenChar == c } ?: EMPTY
        }
    }
}

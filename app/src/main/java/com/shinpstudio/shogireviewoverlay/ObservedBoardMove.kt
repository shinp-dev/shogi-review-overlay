package com.shinpstudio.shogireviewoverlay

internal object ObservedBoardMove {
    data class Match(val move: ShogiMove, val side: Side, val piece: PieceType)
    fun between(before: ShogiPosition, after: ShogiPosition): Match? {
        if (before.board == after.board || !ReviewStateTracker.inventoryIsValid(before) ||
            !ReviewStateTracker.inventoryIsValid(after)) return null
        // The UI buttons choose which side the engine analyzes; neither one proves
        // which side moved. Require a unique match across both sides instead.
        return Side.entries.asSequence().flatMap { side ->
            val starting = before.copy(turn = side)
            ShogiRules.legalMoves(starting).asSequence().mapNotNull { move ->
                val next = ShogiRules.apply(starting, move)
                if (next.board != after.board || Side.entries.any { s ->
                    PieceType.entries.any { next.handCount(s, it) != after.handCount(s, it) }
                }) null else Match(move, side, move.drop ?: requireNotNull(before.board[requireNotNull(move.from)]).type)
            }
        }.take(2).toList().singleOrNull()
    }
    fun label(m: Match): String = "実測 " + m.piece.kanji + " " +
        (m.move.from?.let(Squares::japanese) ?: "持駒") + "→" + Squares.japanese(m.move.to) +
        if (m.move.promote) "成" else ""
}
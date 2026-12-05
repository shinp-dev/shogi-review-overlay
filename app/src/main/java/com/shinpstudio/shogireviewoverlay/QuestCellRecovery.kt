package com.shinpstudio.shogireviewoverlay

/** One occupied square can explain one excess piece kind and one missing kind. */
internal object QuestCellRecovery {
    data class Plan(val position: ShogiPosition, val missing: PieceType, val squares: List<Int>)
    data class Recovery(val square: Int, val position: ShogiPosition)

    fun plan(position: ShogiPosition): Plan? {
        if (Side.entries.any { side ->
                position.board.count { it?.type == PieceType.KING && it.side == side } != 1
            }) return null
        val delta = ReviewStateTracker.inventoryDelta(position)
        if (delta.size != 2) return null
        val extra = delta.entries.singleOrNull { it.value == 1 }?.key ?: return null
        val missing = delta.entries.singleOrNull { it.value == -1 }?.key ?: return null
        if (extra == PieceType.KING || missing == PieceType.KING) return null
        val squares = position.board.indices.filter { i ->
            val p = position.board[i]
            p != null && p.type == extra && !(extra == PieceType.LANCE && p.promoted)
        }
        return if (squares.isEmpty()) null else Plan(position, missing, squares)
    }

    fun unique(plans: List<Plan>, readings: Map<Int, Piece?>): Recovery? {
        val candidates = plans.flatMap { plan ->
            plan.squares.mapNotNull { square ->
                val original = requireNotNull(plan.position.board[square])
                val proposed = readings[square] ?: return@mapNotNull null
                if (proposed.type != plan.missing || proposed.side != original.side ||
                    (proposed.promoted && (!proposed.type.canPromote || proposed.type == PieceType.LANCE))
                ) return@mapNotNull null
                val board = plan.position.board.toMutableList()
                board[square] = proposed
                val repaired = plan.position.copy(board = board)
                if (ReviewStateTracker.inventoryIsValid(repaired)) Recovery(square, repaired) else null
            }
        }
        return candidates.distinct().singleOrNull()
    }
}

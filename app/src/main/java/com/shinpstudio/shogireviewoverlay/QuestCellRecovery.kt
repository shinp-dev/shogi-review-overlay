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

    /**
     * Recover exactly one independently corroborated +N/+S swap after the
     * per-plate red badge reader has been tried against both complete boards.
     * Neither the remaining inventory nor the other board net is sufficient
     * evidence by itself. If two changes are consistent, accept neither.
     */
    /**
     * Try a bounded translation only for the disputed cell's template. Require
     * two adjacent, strong readings to agree; conflicting evidence fails closed.
     * The original board and capture rectangle are never moved.
     */
    fun stableTemplateMatch(cellSize: Float, read: (Int, Int) -> Piece?): Piece? {
        read(0, 0)?.let { return it }
        val radius = kotlin.math.ceil(cellSize * .045f).toInt().coerceIn(1, 8)
        val points = mutableSetOf<Pair<Int, Int>>()
        var seen: Piece? = null
        var adjacent = false
        for (dy in -radius..radius) for (dx in -radius..radius) {
            if (dx == 0 && dy == 0) continue
            val result = read(dx, dy) ?: continue
            if (seen != null && seen != result) return null
            seen = result
            if ((dx - 1 to dy) in points || (dx to dy - 1) in points) adjacent = true
            points += dx to dy
        }
        return seen?.takeIf { adjacent }
    }

    fun uniquePromotedKnightSilver(
        primary: List<Piece?>,
        comparison: List<Piece?>,
        turn: Side,
        corroborate: (Int) -> Piece?,
        reconcile: (List<Piece?>) -> Map<Side, Map<PieceType, Int>>?
    ): Recovery? {
        if (primary.size != 81 || comparison.size != 81) return null
        return primary.indices.mapNotNull { square ->
            val old = primary[square] ?: return@mapNotNull null
            val proposed = comparison[square] ?: return@mapNotNull null
            if (!old.promoted || !proposed.promoted || old.side != proposed.side) return@mapNotNull null
            val swaps = (old.type == PieceType.KNIGHT && proposed.type == PieceType.SILVER) ||
                (old.type == PieceType.SILVER && proposed.type == PieceType.KNIGHT)
            if (!swaps || corroborate(square) != proposed) return@mapNotNull null
            val corrected = primary.toMutableList().apply { this[square] = proposed }
            val hands = reconcile(corrected) ?: return@mapNotNull null
            val position = ShogiPosition(corrected, turn, hands, 1)
            if (ReviewStateTracker.inventoryIsValid(position)) Recovery(square, position) else null
        }.singleOrNull()
    }

    fun confirmPromotedLanceCrop(cellSize: Float, expected: Piece, read: (Int, Int) -> Piece?): Boolean {
        if (expected.type != PieceType.LANCE || !expected.promoted) return false
        val radius = kotlin.math.ceil(cellSize * .045f).toInt().coerceIn(1, 8)
        val points = mutableSetOf<Pair<Int,Int>>()
        var adjacent = false
        for (dy in -radius..radius) for (dx in -radius..radius) {
            val value = read(dx,dy) ?: continue
            if (value != expected) return false
            if ((dx-1 to dy) in points || (dx to dy-1) in points) adjacent = true
            points += dx to dy
        }
        return adjacent
    }

    /** Only the observed promoted-knight -> promoted-lance confusion, on an
     * otherwise invalid fixed-hand inventory. Never rewrite a valid position. */
    fun uniquePromotedLance(position: ShogiPosition, corroborate: (Int) -> Piece?): Recovery? {
        if (ReviewStateTracker.inventoryIsValid(position)) return null
        val plan = plan(position) ?: return null
        if (plan.missing != PieceType.LANCE) return null
        return plan.squares.mapNotNull { square ->
            val old = position.board[square] ?: return@mapNotNull null
            if (!old.promoted || old.type != PieceType.KNIGHT) return@mapNotNull null
            val expected = Piece(PieceType.LANCE, old.side, true)
            if (corroborate(square) != expected) return@mapNotNull null
            val corrected = position.copy(board = position.board.toMutableList().apply { this[square] = expected })
            if (ReviewStateTracker.inventoryIsValid(corrected)) Recovery(square, corrected) else null
        }.singleOrNull()
    }

    /** Three local reads may outvote one shifted crop, but not two. */
    fun cropConsensus(readings: List<Piece?>): Piece? {
        if (readings.size != 3) return null
        return readings.filterNotNull().groupingBy { it }.eachCount()
            .entries.singleOrNull { it.value >= 2 }?.key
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

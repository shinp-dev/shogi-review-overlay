package com.shinpstudio.shogireviewoverlay

/** Recover one misclassified hand plate, never its count, side or location. */
internal object QuestHandClassRecovery {
    data class Slot(val side: Side, val type: PieceType, val count: Int, val alternatives: List<PieceType>)
    data class Repair(val index: Int, val type: PieceType)

    fun unique(board: List<Piece?>, turn: Side, slots: List<Slot>): Repair? {
        if (board.size != 81 || Side.entries.any { side ->
                board.count { it?.type == PieceType.KING && it.side == side } != 1
            } || slots.any { it.count !in 1..18 || it.type == PieceType.KING }) return null
        fun position(values: List<Slot>): ShogiPosition {
            val hands = Side.entries.associateWith { side ->
                values.filter { it.side == side }.groupBy { it.type }
                    .mapValues { (_, group) -> group.sumOf { it.count } }
            }
            return ShogiPosition(board, turn, hands, 1)
        }
        val delta = ReviewStateTracker.inventoryDelta(position(slots))
        if (delta.size != 2) return null
        val excess = delta.entries.singleOrNull { it.value > 0 } ?: return null
        val missing = delta.entries.singleOrNull { it.value == -excess.value } ?: return null
        if (missing.key == PieceType.KING || excess.key == PieceType.KING) return null
        val repairs = slots.mapIndexedNotNull { i, slot ->
            if (slot.type != excess.key || slot.count != excess.value ||
                missing.key !in slot.alternatives) return@mapIndexedNotNull null
            val corrected = slots.toMutableList()
            corrected[i] = slot.copy(type = missing.key)
            if (corrected.map { it.side to it.type }.distinct().size != corrected.size)
                return@mapIndexedNotNull null
            if (ReviewStateTracker.inventoryIsValid(position(corrected))) Repair(i, missing.key) else null
        }
        return repairs.singleOrNull()
    }
}

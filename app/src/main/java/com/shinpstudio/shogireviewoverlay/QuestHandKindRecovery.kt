package com.shinpstudio.shogireviewoverlay

/** Change at most one observed hand plate, never its owner or digit count.
 * Require a unique inventory-valid result supported by the classifier's top three.
 */
internal object QuestHandKindRecovery {
    data class Slot(val type: PieceType, val count: Int, val alternatives: List<PieceType> = emptyList())
    data class Repair(val sideIndex: Int, val slotIndex: Int, val type: PieceType)

    fun unique(board: List<Piece?>, turn: Side, slots: List<List<Slot>>): Repair? {
        if (board.size != 81 || slots.size != 2 ||
            Side.entries.any { side -> board.count { it?.type == PieceType.KING && it.side == side } != 1 } ||
            slots.flatten().any { it.count !in 1..18 || it.type == PieceType.KING }) return null
        fun valid(repair: Repair?): Boolean {
            val hands = mutableMapOf<Side, Map<PieceType, Int>>()
            for ((i, list) in slots.withIndex()) {
                val hand = mutableMapOf<PieceType, Int>()
                for ((j, slot) in list.withIndex()) {
                    val type = if (repair?.sideIndex == i && repair.slotIndex == j) repair.type else slot.type
                    if (type == PieceType.KING || hand.put(type, slot.count) != null) return false
                }
                hands[if (i == 0) Side.WHITE else Side.BLACK] = hand
            }
            return ReviewStateTracker.inventoryIsValid(ShogiPosition(board, turn, hands, 1))
        }
        if (valid(null)) return null
        var accepted: Repair? = null
        for ((i, list) in slots.withIndex()) for ((j, slot) in list.withIndex()) {
            for (type in slot.alternatives.distinct().take(2)) {
                if (type == slot.type || type == PieceType.KING) continue
                val repair = Repair(i, j, type)
                if (!valid(repair)) continue
                if (accepted != null) return null
                accepted = repair
            }
        }
        return accepted
    }
}

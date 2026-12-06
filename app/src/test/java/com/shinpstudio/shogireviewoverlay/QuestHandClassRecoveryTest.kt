package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.*
import org.junit.Test

class QuestHandClassRecoveryTest {
    private val pawn = PieceType.PAWN
    private val bishop = PieceType.BISHOP
    private fun boardWithout(vararg removals: Pair<PieceType, Int>): List<Piece?> {
        val remaining = removals.toMap().toMutableMap()
        return requireNotNull(Sfen.parse(Sfen.INITIAL)).board.map { piece ->
            val count = remaining[piece?.type] ?: 0
            if (piece != null && count > 0) {
                remaining[piece.type] = count - 1
                null
            } else piece
        }
    }

    @Test fun sixPawnsMisreadAsBishop() {
        val board = boardWithout(pawn to 6)
        val slot = QuestHandClassRecovery.Slot(Side.WHITE, bishop, 6, listOf(pawn, PieceType.GOLD))
        assertEquals(QuestHandClassRecovery.Repair(0, pawn),
            QuestHandClassRecovery.unique(board, Side.BLACK, listOf(slot)))
    }

    @Test fun neverInventAnUnrankedKindOrChangeDigit() {
        val board = boardWithout(pawn to 6)
        val slot = QuestHandClassRecovery.Slot(Side.WHITE, bishop, 6, listOf(PieceType.GOLD))
        assertNull(QuestHandClassRecovery.unique(board, Side.BLACK, listOf(slot)))
        assertNull(QuestHandClassRecovery.unique(board, Side.BLACK,
            listOf(slot.copy(count = 5, alternatives = listOf(pawn)))))
    }

    @Test fun ambiguousSideRejected() {
        val board = boardWithout(pawn to 1, bishop to 1)
        val white = QuestHandClassRecovery.Slot(Side.WHITE, bishop, 1, listOf(pawn))
        assertNull(QuestHandClassRecovery.unique(board, Side.BLACK,
            listOf(white, white.copy(side = Side.BLACK))))
    }

    @Test fun duplicateAfterRepairRejected() {
        val board = boardWithout(pawn to 7)
        val slot = QuestHandClassRecovery.Slot(Side.WHITE, bishop, 6, listOf(pawn))
        val other = QuestHandClassRecovery.Slot(Side.WHITE, pawn, 1, emptyList())
        assertNull(QuestHandClassRecovery.unique(board, Side.BLACK, listOf(slot, other)))
    }

    @Test fun validReadingUnchanged() {
        val board = boardWithout(pawn to 6)
        val slot = QuestHandClassRecovery.Slot(Side.WHITE, pawn, 6, listOf(bishop))
        assertNull(QuestHandClassRecovery.unique(board, Side.BLACK, listOf(slot)))
    }
}

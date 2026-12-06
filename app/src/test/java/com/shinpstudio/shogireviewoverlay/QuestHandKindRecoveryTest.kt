package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.*
import org.junit.Test

class QuestHandKindRecoveryTest {
    private val board = Sfen.parse("lr6l/9/pkp+B2np1/4Gppb1/1p7/3NSP2p/PP3SPP1/6GK1/L2+r3NL b S2gsn6p 1").board
    private fun slot(kind: PieceType, count: Int = 1, vararg alternatives: PieceType) =
        QuestHandKindRecovery.Slot(kind, count, alternatives.toList())
    private val other = listOf(slot(PieceType.KNIGHT),slot(PieceType.SILVER),slot(PieceType.GOLD,2))
    private val bottom = listOf(slot(PieceType.SILVER))

    @Test fun sixPawnsMisreadAsBishop() {
        val slots = listOf(listOf(slot(PieceType.BISHOP,6,PieceType.LANCE,PieceType.PAWN))+other,bottom)
        assertEquals(QuestHandKindRecovery.Repair(0,0,PieceType.PAWN),
            QuestHandKindRecovery.unique(board,Side.BLACK,slots))
    }
    @Test fun noGuessWithoutClassifierEvidence() {
        val slots = listOf(listOf(slot(PieceType.BISHOP,6,PieceType.ROOK,PieceType.LANCE))+other,bottom)
        assertNull(QuestHandKindRecovery.unique(board,Side.BLACK,slots))
    }
    @Test fun doesNotChangeValidReadingOrWrongCount() {
        assertNull(QuestHandKindRecovery.unique(board,Side.BLACK,
            listOf(listOf(slot(PieceType.PAWN,6,PieceType.BISHOP))+other,bottom)))
        assertNull(QuestHandKindRecovery.unique(board,Side.BLACK,
            listOf(listOf(slot(PieceType.BISHOP,5,PieceType.PAWN))+other,bottom)))
    }
    @Test fun ambiguousOwnerIsRejected() {
        val board = Sfen.parse("lnsgkgsnl/1r5b1/ppppppppp/9/9/9/1PPPPPPPP/1B5R1/LNS1KGSNL b - 1").board
        val slot = slot(PieceType.GOLD,1,PieceType.PAWN)
        assertNull(QuestHandKindRecovery.unique(board,Side.BLACK,listOf(listOf(slot),listOf(slot))))
    }
}

package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.*
import org.junit.Test

class QuestPromotedLanceRecoveryTest {
    @Test fun oneMissingLanceRequiresIndependentSameSidePromotedGlyph() {
        val initial = Sfen.parse(Sfen.INITIAL)
        val square = Squares.fromUsi("9i")
        val expected = Piece(PieceType.LANCE, Side.BLACK, true)
        val good = initial.copy(board=initial.board.toMutableList().apply{this[square]=expected})
        val bad = good.copy(board=good.board.toMutableList().apply{this[square]=expected.copy(type=PieceType.KNIGHT)})
        assertTrue(ReviewStateTracker.inventoryIsValid(good))
        assertEquals(good,QuestCellRecovery.uniquePromotedLance(bad){ if(it==square) expected else null }?.position)
        assertNull(QuestCellRecovery.uniquePromotedLance(bad){null})
        assertNull(QuestCellRecovery.uniquePromotedLance(bad){expected.copy(side=Side.WHITE)})
        assertNull(QuestCellRecovery.uniquePromotedLance(good){expected})
        val other = Squares.fromUsi("8i")
        val ambiguous = bad.copy(board=bad.board.toMutableList().apply{this[other]=Piece(PieceType.KNIGHT,Side.BLACK,true)})
        assertNull(QuestCellRecovery.uniquePromotedLance(ambiguous){expected})
    }
    @Test fun adjacentStrongMatchesAndNoContradiction() {
        val expected = Piece(PieceType.LANCE, Side.BLACK, true)
        assertTrue(QuestCellRecovery.confirmPromotedLanceCrop(110f, expected) { x,y ->
            if(y == 0 && x in 0..1) expected else null })
        assertFalse(QuestCellRecovery.confirmPromotedLanceCrop(110f, expected) { x,y ->
            if(y == 0 && x in listOf(-2,2)) expected else null })
        assertFalse(QuestCellRecovery.confirmPromotedLanceCrop(110f, expected) { x,y ->
            if(y == 0 && x in 0..1) expected else if(x==3 && y==3) expected.copy(type=PieceType.KNIGHT) else null })
    }
}

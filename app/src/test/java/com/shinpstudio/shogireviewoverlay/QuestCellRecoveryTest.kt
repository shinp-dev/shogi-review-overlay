package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuestCellRecoveryTest {
    private val original = Sfen.parse("startpos")
    private val bishop = Squares.fromUsi("8h")
    private val silver = Squares.fromUsi("7i")

    private fun ShogiPosition.withPiece(square: Int, piece: Piece?): ShogiPosition =
        copy(board = board.toMutableList().apply { this[square] = piece })

    @Test
    fun cropConsensusNeedsTwoMatchingNonEmptyReadings() {
        val silver = Piece(PieceType.SILVER, Side.BLACK, promoted = true)
        val knight = silver.copy(type = PieceType.KNIGHT)
        assertEquals(silver, QuestCellRecovery.cropConsensus(listOf(silver, silver, knight)))
        assertEquals(silver, QuestCellRecovery.cropConsensus(listOf(null, silver, silver)))
        assertNull(QuestCellRecovery.cropConsensus(listOf(knight, silver, null)))
        assertNull(QuestCellRecovery.cropConsensus(listOf(null, silver, null)))
    }

    @Test
    fun readsOnlyExcessKindAndChangesExactlyOneSquare() {
        val bad = original.withPiece(bishop, Piece(PieceType.SILVER, Side.BLACK))
        val plan = requireNotNull(QuestCellRecovery.plan(bad))
        assertEquals(PieceType.BISHOP, plan.missing)
        assertEquals(5, plan.squares.size)
        assertTrue(plan.squares.all { bad.board[it]?.type == PieceType.SILVER })
        val recovered = requireNotNull(QuestCellRecovery.unique(listOf(plan), mapOf(
            bishop to original.board[bishop],
            silver to Piece(PieceType.PAWN, Side.BLACK),
        )))
        assertEquals(bishop, recovered.square)
        assertEquals(original, recovered.position)
    }

    @Test
    fun acceptsAHorseInsteadOfADragonWithoutTouchingTheOtherDragons() {
        val otherRook = Squares.fromUsi("8b")
        val correct = original
            .withPiece(bishop, Piece(PieceType.BISHOP, Side.BLACK, promoted = true))
            .withPiece(otherRook, Piece(PieceType.ROOK, Side.WHITE, promoted = true))
        val mistaken = correct.withPiece(bishop, Piece(PieceType.ROOK, Side.BLACK, promoted = true))
        val plan = requireNotNull(QuestCellRecovery.plan(mistaken))
        val reading = mapOf(bishop to correct.board[bishop], otherRook to correct.board[otherRook])
        assertEquals(correct, QuestCellRecovery.unique(listOf(plan), reading)?.position)
    }

    @Test
    fun rejectsAmbiguityAndSideChanges() {
        val plan = requireNotNull(QuestCellRecovery.plan(original.withPiece(bishop, Piece(PieceType.SILVER, Side.BLACK))))
        val right = Piece(PieceType.BISHOP, Side.BLACK)
        assertNull(QuestCellRecovery.unique(listOf(plan), mapOf(bishop to right, silver to right)))
        assertNull(QuestCellRecovery.unique(listOf(plan), mapOf(bishop to right.copy(side = Side.WHITE))))
        assertNull(QuestCellRecovery.unique(listOf(plan), mapOf(bishop to null)))
        assertEquals(original, QuestCellRecovery.unique(listOf(plan, plan), mapOf(bishop to right))?.position)
    }

    @Test
    fun rejectsAlreadyValidInventoriesMissingPiecesAndMultipleErrors() {
        assertNull(QuestCellRecovery.plan(original))
        assertNull(QuestCellRecovery.plan(original.withPiece(bishop, null)))
        val otherBishop = Squares.fromUsi("2b")
        val twoErrors = original
            .withPiece(bishop, Piece(PieceType.SILVER, Side.BLACK))
            .withPiece(otherBishop, Piece(PieceType.SILVER, Side.WHITE))
        assertNull(QuestCellRecovery.plan(twoErrors))
    }

    @Test
    fun doesNotUseAnUntrainedPromotedLanceOrChangeAKing() {
        val lance = Squares.fromUsi("9i")
        val bad = original.withPiece(lance, Piece(PieceType.SILVER, Side.BLACK))
        val plan = requireNotNull(QuestCellRecovery.plan(bad))
        assertNull(QuestCellRecovery.unique(listOf(plan), mapOf(lance to Piece(PieceType.LANCE, Side.BLACK, true))))
        val king = Squares.fromUsi("5i")
        assertNull(QuestCellRecovery.plan(original.withPiece(king, Piece(PieceType.SILVER, Side.BLACK))))
    }
}

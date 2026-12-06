package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.*
import org.junit.Test

class QuestAutoReviewTest {
    private val wood = 0xfac34c
    private val pink = 0xf57a58
    private fun read(vararg marks: Int) = QuestAutoReview.read(0f, 0f, 900f, 900f) { x, y ->
        if ((y / 100) * 9 + x / 100 in marks) pink else wood
    }
    private fun cue(square: Int, ink: Int = 0) =
        QuestAutoReview.Frame(square, IntArray(81).also { it[17] = ink })

    @Test fun uniquePinkCellOnly() {
        assertEquals(24, read(24)?.square)
        assertNull(read())
        assertNull(read(24, 34))
        assertNull(QuestAutoReview.read(0f, 0f, 900f, 900f) { _, _ -> 0x111133 })
    }
    @Test fun twoStableSamplesAndOnlyOneClaim() {
        val state = QuestAutoReview.Follow()
        assertTrue(state.observe(cue(24), 100))
        assertFalse(state.observe(cue(24, 1), 220))
        assertNull(state.takeStable(259))
        assertEquals(24, state.takeStable(260)?.square)
        assertNull(state.takeStable(1500))
    }
    @Test fun rapidNavigationWaitsForLatestAndDuplicateSquareCanChange() {
        val state = QuestAutoReview.Follow()
        state.observe(cue(24), 100)
        state.observe(cue(25), 500)
        state.observe(cue(25, 5), 600)
        assertNull(state.takeStable(900))
        state.observe(cue(25, 5), 1000)
        val ticket = state.takeStable(1000)!!
        assertTrue(state.observe(cue(25, 9), 1100))
        assertNotEquals(ticket.revision, state.revision)
        assertNull(state.takeStable(1500))
    }
    @Test fun briefLossDoesNotResetButLeavingBoardInvalidatesTicket() {
        val state = QuestAutoReview.Follow()
        state.observe(cue(24), 100)
        state.observe(cue(24), 600)
        val ticket = state.takeStable(600)!!
        assertFalse(state.observe(null, 700))
        assertTrue(state.observe(null, 1200))
        assertNotEquals(ticket.revision, state.revision)
        assertNull(state.takeStable(2000))
    }
    @Test fun markedPieceInfersNextSideInBothDirections() {
        val board = MutableList<Piece?>(81) { null }
        board[0] = Piece(PieceType.PAWN, Side.BLACK, true)
        board[20] = Piece(PieceType.ROOK, Side.WHITE)
        assertEquals(Side.WHITE, QuestAutoReview.nextTurn(board, 0))
        assertEquals(Side.BLACK, QuestAutoReview.nextTurn(board, 20))
        assertNull(QuestAutoReview.nextTurn(board, 1))
    }
}

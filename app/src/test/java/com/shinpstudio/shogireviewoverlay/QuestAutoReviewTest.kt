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
        QuestAutoReview.Frame(square, IntArray(81).also { it[17] = (1 shl ink) - 1 }, IntArray(81) { (1 shl 25) - 1 })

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
        assertFalse(state.observe(cue(25, 9), 1100))
        assertEquals(ticket.revision, state.revision)
        assertNull(state.takeStable(1150))
        assertTrue(state.observe(cue(25, 9), 1220))
        assertNotEquals(ticket.revision, state.revision)
        assertEquals(25, state.takeStable(1260)?.square)
    }
    @Test fun oneDifferentFrameDoesNotInvalidateTheCurrentResult() {
        val state = QuestAutoReview.Follow()
        state.observe(cue(24), 100)
        state.observe(cue(24), 220)
        val ticket = state.takeStable(260)!!
        assertFalse(state.observe(cue(24, 8), 340))
        assertFalse(state.observe(cue(24), 460))
        assertEquals(ticket.revision, state.revision)
        assertNull(state.takeStable(2000))
    }
    @Test fun overlayInkAndTintDoNotLookLikeANewMove() {
        val square = 24
        fun color(x: Int, y: Int, moved: Boolean): Int {
            val cell = (y / 100) * 9 + x / 100
            return when {
                cell == 17 && moved && x % 100 in 35..61 && y % 100 in 35..61 -> 0x211910
                cell == square -> pink
                else -> wood
            }
        }
        val arrowShadow = 0xff181818.toInt()
        val highlight = 0x34ff992b
        val label = 0xe51f2630.toInt()
        val annotations: (Int, Int) -> Int = { x, y ->
            val cell = (y / 100) * 9 + x / 100
            when {
                x % 100 in 23..26 && y % 100 in 20..75 -> arrowShadow
                cell == 17 && x % 100 in 20..50 && y % 100 in 69..85 -> label
                cell == square -> highlight
                else -> 0
            }
        }
        fun blend(background: Int, foreground: Int): Int {
            val alpha = foreground ushr 24
            fun component(shift: Int): Int =
                (((background ushr shift) and 255) * (255 - alpha) +
                    ((foreground ushr shift) and 255) * alpha + 127) / 255
            return (component(16) shl 16) or (component(8) shl 8) or component(0)
        }
        fun withOverlay(moved: Boolean) = requireNotNull(
            QuestAutoReview.read(0f, 0f, 900f, 900f, annotations) { x, y ->
                blend(color(x, y, moved), annotations(x, y))
            }
        )
        val clear = requireNotNull(QuestAutoReview.read(0f, 0f, 900f, 900f) { x, y -> color(x, y, false) })
        val uncorrected = requireNotNull(QuestAutoReview.read(0f, 0f, 900f, 900f) { x, y ->
            blend(color(x, y, false), annotations(x, y))
        })
        assertFalse(clear.matches(uncorrected))
        assertEquals(square, withOverlay(false).square)
        assertTrue(clear.matches(withOverlay(false)))
        assertFalse(clear.matches(withOverlay(true)))
        assertFalse(withOverlay(false).matches(withOverlay(true)))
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

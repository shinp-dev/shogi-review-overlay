package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.*
import org.junit.Test

class QuestInputSettlementTest {
    @Test fun motionNeverReopensFromOldOrDuplicateFrames() {
        val g = QuestInputSettlement("before")
        assertFalse(g.observe("before", 10))
        assertFalse(g.observe("animation1", 150))
        assertFalse(g.observe("animation2", 300))
        assertFalse(g.observe("animation2", 300))
        assertFalse(g.observe("before", 700))
        assertFalse(g.observe("clean", 850))
        assertFalse(g.observe("clean", 1100))
        assertTrue(g.observe("clean", 1200))
        g.reject()
        assertFalse(g.observe("clean", 1300))
        assertTrue(g.observe("clean", 1650))
    }

    @Test fun stableEffectWithExtraKingStillFailsExactPosition() {
        val before = Sfen.parse(Sfen.INITIAL)
        val expected = ShogiRules.apply(before, MoveParser.fromUsi("7g7f"))
        val g = QuestInputSettlement("before")
        assertFalse(g.observe("effect", 100))
        assertTrue(g.observe("effect", 500))
        val fakeBoard = expected.board.toMutableList()
        fakeBoard[Squares.fromUsi("5f")] = Piece(PieceType.KING, Side.WHITE)
        assertFalse(g.expected(expected.copy(board = fakeBoard), expected))
        assertFalse(g.expected(before, expected))
        assertFalse(g.expected(null, expected))
        assertTrue(g.expected(expected, expected))
    }

    @Test fun handChangesAreCheckedAndNeitherTurnNorPlyIsUsedAsFakeEvidence() {
        val before = Sfen.parse("4k4/9/9/9/4p4/4P4/9/9/4K4 b - 1")
        val expected = ShogiRules.apply(before, MoveParser.fromUsi("5f5e"))
        val g = QuestInputSettlement("before")
        assertFalse(g.expected(expected.copy(hands = before.hands), expected))
        assertTrue(g.expected(expected.copy(ply = 1), expected))
    }
    @Test fun repeatedScreenshotTokenDoesNotCountAsNewEvidence() {
        val g = QuestInputSettlement("before")
        assertFalse(g.observe("new",100,5))
        assertFalse(g.observe("new",500,5))
        assertFalse(g.observe("new",600,4))
        assertTrue(g.observe("new",700,6))
    }
}

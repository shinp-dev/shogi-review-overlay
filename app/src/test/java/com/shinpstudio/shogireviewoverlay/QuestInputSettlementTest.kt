package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.*
import org.junit.Test

class QuestInputSettlementTest {
    @Test fun singleWindowConfirmationRequiresExactProjectionAndBothTrays() {
        val before = Sfen.parse("4k4/9/9/9/4p4/4P4/9/9/4K4 b - 1")
        val after = ShogiRules.apply(before, MoveParser.fromUsi("5f5e"))
        fun matches(position: ShogiPosition?, latest: String?) =
            QuestInputSettlement.confirmsProjection(listOf(after), position, "window", latest)
        assertTrue(matches(after, "window"))
        assertFalse(matches(after, "changed"))
        assertFalse(matches(after, null))
        assertFalse(matches(null, "window"))
        assertFalse(matches(before, "window"))
        assertFalse(matches(after.copy(hands = before.hands), "window"))
    }

    @Test fun motionNeverReopensFromOldOrDuplicateFrames() {
        val g = QuestReviewTurn.Stability("before")
        assertFalse(g.observe("before", 10, 10))
        assertFalse(g.observe("animation1", 150, 150))
        assertFalse(g.observe("animation2", 300, 300))
        assertFalse(g.observe("animation2", 300, 300))
        assertFalse(g.observe("before", 700, 700))
        assertFalse(g.observe("clean", 850, 850))
        assertFalse(g.observe("clean", 1100, 1100))
        assertTrue(g.observe("clean", 1200, 1200))
        g.reject()
        assertFalse(g.observe("clean", 1300, 1300))
        assertTrue(g.observe("clean", 1650, 1650))
    }

    @Test fun stableEffectWithExtraKingStillFailsExactPosition() {
        val before = Sfen.parse(Sfen.INITIAL)
        val expected = ShogiRules.apply(before, MoveParser.fromUsi("7g7f"))
        val g = QuestReviewTurn.Stability("before")
        assertFalse(g.observe("effect", 100, 100))
        assertTrue(g.observe("effect", 500, 500))
        val fakeBoard = expected.board.toMutableList()
        fakeBoard[Squares.fromUsi("5f")] = Piece(PieceType.KING, Side.WHITE)
        assertFalse(QuestInputSettlement.expected(expected.copy(board = fakeBoard), expected))
        assertFalse(QuestInputSettlement.expected(before, expected))
        assertFalse(QuestInputSettlement.expected(null, expected))
        assertTrue(QuestInputSettlement.expected(expected, expected))
    }

    @Test fun handChangesAreCheckedAndNeitherTurnNorPlyIsUsedAsFakeEvidence() {
        val before = Sfen.parse("4k4/9/9/9/4p4/4P4/9/9/4K4 b - 1")
        val expected = ShogiRules.apply(before, MoveParser.fromUsi("5f5e"))
        assertFalse(QuestInputSettlement.expected(expected.copy(hands = before.hands), expected))
        assertTrue(QuestInputSettlement.expected(expected.copy(ply = 1), expected))
    }
    @Test fun repeatedScreenshotTokenDoesNotCountAsNewEvidence() {
        val g = QuestReviewTurn.Stability("before")
        assertFalse(g.observe("new",100,5))
        assertFalse(g.observe("new",500,5))
        assertFalse(g.observe("new",600,4))
        assertTrue(g.observe("new",700,6))
    }

    @Test fun differentCapturePixelsRequireTheSameRecognizedPositionAndTrays() {
        val before = Sfen.parse("4k4/9/9/9/4p4/4P4/9/9/4K4 b - 1")
        val after = ShogiRules.apply(before, MoveParser.fromUsi("5f5e"))
        fun matches(projection: ShogiPosition?) =
            QuestInputSettlement.matches(listOf(after), after, false) { projection }
        assertTrue(matches(after))
        assertFalse(matches(null))
        assertFalse(matches(before))
        assertFalse(matches(after.copy(hands = before.hands)))
        assertTrue(QuestInputSettlement.matches(listOf(after), after, true) { error("redundant recognition") })
        assertFalse(QuestInputSettlement.matches(listOf(after), before, true) { after })
    }

    @Test fun conflictingPromotionOutcomesDoNotConfirm() {
        val before = Sfen.parse("4k4/9/9/4P4/9/9/9/9/4K4 b - 1")
        val choices = QuestReviewInputPlan.outcomes(before, MoveParser.fromUsi("5d5c+"))
        assertEquals(2, choices.size)
        assertFalse(QuestInputSettlement.matches(choices, choices[0], false) { choices[1] })
        for (choice in choices) {
            assertTrue(QuestInputSettlement.matches(choices, choice, false) { choice })
            assertEquals(choice, QuestInputSettlement.matchingOutcome(choices, choice, false) { choice })
        }
        assertNull(QuestInputSettlement.matchingOutcome(choices, choices[0], false) { choices[1] })
    }
}

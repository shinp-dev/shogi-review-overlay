package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.*
import org.junit.Test

class QuestReviewInputPlanTest {
    @Test fun boardTapsAreSeparateAndTrayTimingIsUnchanged() {
        val board = QuestReviewInputPlan.destinationAt(MoveParser.fromUsi("7g7f"))
        val drop = QuestReviewInputPlan.destinationAt(MoveParser.fromUsi("P*5e"))
        assertEquals(38L, QuestReviewInputPlan.TAP_MS)
        assertEquals(76L, board)
        assertEquals(105L, drop)
    }

    @Test fun preflightTimeIncludesWaitingForTheWindowCaptureSlot() {
        assertTrue(QuestReviewInputPlan.fresh(0L, 7580L, 8000L))
        assertFalse(QuestReviewInputPlan.fresh(0L, 7579L, 8000L))
        assertFalse(QuestReviewInputPlan.fresh(0L, 8000L, 8001L))
        assertFalse(QuestReviewInputPlan.fresh(1L, 3L, 2L))
    }

    @Test fun dropUsesOnlyUniqueCountedPieceOnOwnTray() {
        val state = Sfen.parse("4k4/9/9/9/9/9/9/9/4K4 b P 1")
        val move = MoveParser.fromUsi("P*5e")
        val kanji = PieceType.PAWN.kanji
        val tray = HandCropBox(0,100,100,150,"tray")
        val own = HandCropBox(10,110,25,135,"counted-piece",kanji+"1")
        val enemy = own.copy(top=10,bottom=35)
        val wrongCount = own.copy(label=kanji+"2")
        assertEquals(own,QuestReviewInputPlan.dropBox(state,move,listOf(own,enemy),tray))
        assertNull(QuestReviewInputPlan.dropBox(state,move,listOf(enemy,wrongCount),tray))
        assertNull(QuestReviewInputPlan.dropBox(state,move,listOf(own,own.copy(left=30,right=45)),tray))
        assertNull(QuestReviewInputPlan.dropBox(state,move,listOf(own.copy(kind="digit")),tray))
        assertEquals(1,QuestReviewInputPlan.outcomes(state,move).size)
    }

    @Test fun userMayChooseEitherLegalPromotionOutcome() {
        val state = Sfen.parse("4k4/9/9/4P4/9/9/9/9/4K4 b - 1")
        val promoted = MoveParser.fromUsi("5d5c+")
        val regular = MoveParser.fromUsi("5d5c")
        val choices = QuestReviewInputPlan.outcomes(state,promoted)
        assertEquals(2,choices.size)
        assertTrue(choices.any { it.board == ShogiRules.apply(state,promoted).board })
        assertTrue(choices.any { it.board == ShogiRules.apply(state,regular).board })
        assertEquals(choices,QuestReviewInputPlan.outcomes(state,regular))
    }

    @Test fun suppliedLegalSetIsUsedForBothEligibilityAndAlternatives() {
        val state = Sfen.parse("4k4/9/9/4P4/9/9/9/9/4K4 b - 1")
        val move = MoveParser.fromUsi("5d5c+")
        val other = MoveParser.fromUsi("5d5c")
        assertTrue(QuestReviewInputPlan.outcomes(state, move, listOf(other)).isEmpty())
        assertEquals(listOf(ShogiRules.apply(state, move)),
            QuestReviewInputPlan.outcomes(state, move, listOf(move)))
        assertEquals(QuestReviewInputPlan.outcomes(state, move),
            QuestReviewInputPlan.outcomes(state, move, ShogiRules.legalMoves(state)))
    }
}

package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class QuestBadgeAndBoardRecoveryTest {
    private val recognizer = QuestHandRecognizer(
        File("src/main/assets/shogi_quest_hand_icons_v1.txt").readText(),
        File("src/main/assets/shogi_quest_hand_digits_v1.txt").readText()
    )
    // Replay evidence: per-plate red reading sees bottom pawn 5 and lance 2.
    // The upper pawn is unreadable here, not silently defaulted to one.
    private val badges = mapOf(
        Side.WHITE to mapOf(PieceType.PAWN to null, PieceType.KNIGHT to 1, PieceType.GOLD to 2),
        Side.BLACK to mapOf(PieceType.PAWN to 5, PieceType.LANCE to 2, PieceType.SILVER to 1, PieceType.GOLD to 1)
    )
    private val a = Squares.fromUsi("7b")
    private val b = Squares.fromUsi("6g")
    private val primary = Sfen.parse("2+R2R1nl/2+N1kp3/3p3pp/2ps1+bp2/7P1/4+b4/1P1+n+s1P1P/7K1/6GNL b - 1").board
    private val comparison = primary.toMutableList().apply {
        this[a] = Piece(PieceType.SILVER, Side.BLACK, true)
        this[b] = Piece(PieceType.SILVER, Side.WHITE, true)
    }
    @Test fun shiftToleranceNeedsAdjacentAgreementAndRejectsConflict() {
        val silver = Piece(PieceType.SILVER, Side.BLACK, true)
        val knight = Piece(PieceType.KNIGHT, Side.BLACK, true)
        assertEquals(silver, QuestCellRecovery.stableTemplateMatch(100f) { dx, dy ->
            silver.takeIf { dx in -1..1 && dy == -4 }
        })
        assertNull(QuestCellRecovery.stableTemplateMatch(100f) { dx, dy ->
            silver.takeIf { dx == 0 && dy == -4 }
        })
        assertNull(QuestCellRecovery.stableTemplateMatch(100f) { dx, dy ->
            when { dx in -1..1 && dy == -4 -> silver; dx == 1 && dy == 4 -> knight; else -> null }
        })
    }

    @Test fun requiresTemplateEvidenceAndRecoversBothHands() {
        assertNull(recognizer.reconcileCounts(primary, badges))
        assertNull(recognizer.reconcileCounts(comparison, badges))
        val r = requireNotNull(QuestCellRecovery.uniquePromotedKnightSilver(primary, comparison, Side.BLACK,
            { if (it == a) comparison[a] else null }, { recognizer.reconcileCounts(it, badges) }))
        assertEquals(a, r.square)
        assertEquals(primary[b], r.position.board[b])
        assertEquals(3, r.position.hands[Side.WHITE]?.get(PieceType.PAWN))
        assertEquals(5, r.position.hands[Side.BLACK]?.get(PieceType.PAWN))
        assertEquals(2, r.position.hands[Side.BLACK]?.get(PieceType.LANCE))
    }

    @Test fun neverPicksBetweenTwoPlausibleCorrectionsOrGuessesUnreadableCounts() {
        assertNull(QuestCellRecovery.uniquePromotedKnightSilver(primary, comparison, Side.BLACK,
            { null }, { recognizer.reconcileCounts(it, badges) }))
        assertNull(QuestCellRecovery.uniquePromotedKnightSilver(primary, comparison, Side.BLACK,
            { comparison[it] }, { recognizer.reconcileCounts(it, badges) }))
        val ambiguous = badges + (Side.BLACK to (badges.getValue(Side.BLACK) + (PieceType.PAWN to null)))
        assertNull(QuestCellRecovery.uniquePromotedKnightSilver(primary, comparison, Side.BLACK,
            { if (it == a) comparison[a] else null }, { recognizer.reconcileCounts(it, ambiguous) }))
        val conflicting = badges + (Side.WHITE to (badges.getValue(Side.WHITE) + (PieceType.PAWN to 4)))
        assertNull(QuestCellRecovery.uniquePromotedKnightSilver(primary, comparison, Side.BLACK,
            { if (it == a) comparison[a] else null }, { recognizer.reconcileCounts(it, conflicting) }))
    }
}

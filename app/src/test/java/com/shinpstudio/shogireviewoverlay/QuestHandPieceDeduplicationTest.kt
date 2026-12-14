package com.shinpstudio.shogireviewoverlay

import com.shinpstudio.shogireviewoverlay.QuestHandPieceDeduplication.Box
import org.junit.Assert.assertEquals
import org.junit.Test

class QuestHandPieceDeduplicationTest {
    private fun suppress(vararg detections: Box) =
        QuestHandPieceDeduplication.suppress(detections.toList()) { it }

    // Approximate geometry of the two boxes at the upper lance in the 68th-move report.
    private val lance = Box(5, .20f, .46f, .112f, .82f, .88f)
    private val duplicateLance = Box(5, .208f, .35f, .099f, .67f, .41f)

    @Test fun overlappingLanceBoxesRetainOnePiece() {
        val pawn = lance.copy(kind = 6, x = .055f)
        val knight = lance.copy(kind = 4, x = .35f)
        assertEquals(listOf(pawn, lance, knight), suppress(pawn, duplicateLance, lance, knight))
    }

    @Test fun higherScoreWinsAndRemainsInInputOrder() {
        val confidentInner = duplicateLance.copy(score = .95f)
        assertEquals(listOf(confidentInner), suppress(lance, confidentInner))
    }

    @Test fun separateSameKindBoxesAreNotSilentlyDiscarded() {
        val other = lance.copy(x = .30f)
        assertEquals(listOf(lance, other), suppress(lance, other))
    }

    @Test fun onePlateCannotBeCountedAsBothLanceAndGold() {
        val gold = duplicateLance.copy(kind = 2)
        assertEquals(listOf(lance), suppress(gold, lance))
        val silver = lance.copy(kind = 3, x = .35f)
        assertEquals(listOf(lance, silver), suppress(gold, lance, silver))
    }

    @Test fun horizontallyOffsetNeighborIsNotSuppressedEvenWithOverlap() {
        val other = lance.copy(x = .233f, kind = 3)
        assertEquals(listOf(lance, other), suppress(lance, other))
    }
}

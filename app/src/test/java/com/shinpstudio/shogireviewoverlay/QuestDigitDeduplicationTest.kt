package com.shinpstudio.shogireviewoverlay

import com.shinpstudio.shogireviewoverlay.QuestDigitDeduplication.Detection
import org.junit.Assert.assertEquals
import org.junit.Test

class QuestDigitDeduplicationTest {
    private fun suppress(vararg boxes: Detection) =
        QuestDigitDeduplication.suppress(boxes.toList()) { it }

    @Test fun nestedDuplicateFromPawnThreeRetainsHigherScore() {
        val outer = Detection(3, .10473f, .74804f, .05382f, .41976f, .54169f)
        val inner = Detection(3, .11022f, .81532f, .03470f, .27958f, .34976f)
        assertEquals(listOf(outer), suppress(inner, outer))
    }

    @Test fun twoRealOnesRemainInInputOrderEvenWhenBoxesOverlap() {
        val left = Detection(1, .1f, .7f, .05f, .4f, .5f)
        val right = left.copy(x = .13f, score = .9f)
        assertEquals(listOf(left, right), suppress(left, right))
    }

    @Test fun similarlyConfidentLabelsAreNotCollapsed() {
        val three = Detection(3, .1f, .8f, .05f, .4f, .8f)
        val two = three.copy(digit = 2, score = .5f)
        assertEquals(listOf(three, two), suppress(three, two))
    }


    @Test fun weakFourOverlappingSameThreeIsSuppressedAtBothFrameSizes() {
        val frames = listOf(
            Detection(3, .04008f, .25000f, .06215f, .50832f, .59931f) to
                Detection(4, .04711f, .37500f, .04679f, .48997f, .18274f),
            Detection(3, .04024f, .24548f, .05742f, .47062f, .52623f) to
                Detection(4, .04795f, .37500f, .04522f, .45465f, .23141f),
        )
        for ((three, falseFour) in frames) {
            assertEquals(listOf(three), suppress(falseFour, three))
        }
    }

    @Test fun adjacentDifferentDigitsRemainEvenWhenScoresDiffer() {
        val left = Detection(1, .1f, .7f, .05f, .4f, .9f)
        val right = left.copy(digit = 2, x = .12f, score = .2f)
        assertEquals(listOf(left, right), suppress(left, right))
    }

    @Test fun wideFalseBoxDoesNotSuppressOffCenterNeighbor() {
        val broad = Detection(1, .12f, .75f, .09f, .4f, .8f)
        val neighbor = broad.copy(x = .145f, width = .025f, score = .6f)
        assertEquals(listOf(broad, neighbor), suppress(broad, neighbor))
    }
}

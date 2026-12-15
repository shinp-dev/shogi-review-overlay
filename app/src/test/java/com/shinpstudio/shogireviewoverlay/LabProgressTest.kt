package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.*
import org.junit.Test

class LabProgressTest {
    @Test fun firstExactTripleEmitsOnceWithoutATimer() {
        val gate = FirstLabTriple<String>(3)
        assertNull(gate.take(2, listOf("a", "b")))
        assertNull(gate.take(1, listOf("a", "b", "c")))
        assertEquals(listOf("a", "b", "c"), gate.take(2, listOf("a", "b", "c")))
        assertNull(gate.take(4, listOf("d", "e", "f")))
        assertNull(FirstLabTriple<String>(2).take(9, listOf("x", "y", "z")))
    }

    @Test fun oneAndTwoCandidatesAreRespected() {
        val one = FirstLabTriple<String>(1)
        assertEquals(listOf("a"), one.take(2, listOf("a")))
        val two = FirstLabTriple<String>(2)
        assertNull(two.take(2, listOf("a", "a")))
        assertEquals(listOf("a", "b"), two.take(2, listOf("a", "b")))
        val run = LabRun(5L, LabSource.CAPTURE, 10L, previewCount = 1)
        assertNull(run.markDrawn(LabStage.PREVIEW, 2, 25L))
        assertEquals(15L, run.markDrawn(LabStage.PREVIEW, 1, 25L))
    }

    @Test fun delayedPublicationChecksCurrentGenerationIncludingABA() {
        val gate = LabGeneration()
        val firstA = gate.next()
        val delayedA = { gate.isCurrent(firstA) }
        assertTrue(delayedA())
        val b = gate.next()
        val newA = gate.next()
        assertFalse(delayedA())
        assertFalse(gate.invalidate(b))
        assertTrue(gate.isCurrent(newA))
        assertTrue(gate.invalidate(newA))
        assertFalse(gate.isCurrent(newA))
    }

    @Test fun unseenIncompleteOrLatePreviewDoesNotGetDrawTimestamp() {
        val run = LabRun(3L, LabSource.CAPTURE, 1000L)
        assertNull(run.markDrawn(LabStage.PREVIEW, 2, 1006L))
        assertNull(run.markDrawn(LabStage.PREVIEW, 3, 999L))
        assertEquals(6L, run.markDrawn(LabStage.PREVIEW, 3, 1006L))
        assertNull(run.markDrawn(LabStage.PREVIEW, 3, 1020L))
        assertEquals(1003L, run.markDrawn(LabStage.FINAL, 3, 2003L))
        assertNull(run.markDrawn(LabStage.PREVIEW, 3, 2011L))
        assertNull(run.markDrawn(LabStage.FINAL, 3, 2020L))
    }

    @Test fun coalescedPreviewAndBookDoNotCountAsEngineFirstDraw() {
        val coalesced = LabRun(4L, LabSource.CAPTURE, 100L)
        assertEquals(1000L, coalesced.markDrawn(LabStage.FINAL, 3, 1100L))
        assertNull(coalesced.markDrawn(LabStage.PREVIEW, 3, 1101L))
        val book = LabRun(5L, LabSource.MANUAL, 2000L)
        assertEquals(12L, book.markDrawn(LabStage.BOOK, 2, 2012L))
        assertNull(book.markDrawn(LabStage.FINAL, 2, 2020L))
    }
}

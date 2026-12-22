package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LabMultiPvTest {
    @Test fun completeIterationWinsOverLaterIncompleteDepth() {
        val pvs = LabMultiPv<String>(3)
        pvs.record(4, 1, "4a")
        pvs.record(5, 2, "orphan")
        pvs.record(4, 3, "4c")
        assertNull(pvs.complete())
        pvs.record(4, 2, "4b")
        pvs.record(6, 1, "6a")
        assertEquals(4 to listOf("4a", "4b", "4c"), pvs.bestAvailable())
        pvs.record(5, 1, "5a")
        pvs.record(5, 2, "5b")
        pvs.record(5, 3, "5c")
        assertEquals(5 to listOf("5a", "5b", "5c"), pvs.bestAvailable())
    }
    @Test fun incompleteIterationDoesNotMixDepths() {
        val pvs = LabMultiPv<String>(3)
        pvs.record(8, 1, "8a")
        pvs.record(7, 2, "7b")
        pvs.record(8, 3, "8c")
        pvs.record(8, 0, "ignored")
        assertEquals(8 to listOf("8a", "8c"), pvs.bestAvailable())
    }
    @Test fun rankOneRevisionAndDuplicatesNeverCreateAnArtificialTriple() {
        val pvs = LabMultiPv<String>(3)
        listOf("a", "b", "c").forEachIndexed { i, move -> pvs.record(2, i + 1, move) }
        pvs.record(2, 1, "d")
        pvs.record(2, 2, "d")
        pvs.record(2, 3, "f")
        assertEquals(2 to listOf("a", "b", "c"), pvs.complete())
        pvs.record(2, 2, "e")
        assertEquals(2 to listOf("d", "e", "f"), pvs.complete())
    }
}

package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QuestGridAlignmentTest {
    private val w = 900
    private val h = 990

    private fun board(xStart: Int, yStart: Int, count: Int = 8): IntArray {
        val img = IntArray(w * h) { 0xffe0c282.toInt() }
        for (y in 0 until h) for (x in 0 until w) {
            if ((1..count).any { x == xStart + it * 100 || y == yStart + it * 109 })
                img[y * w + x] = 0xff382618.toInt()
        }
        return img
    }

    @Test fun estimatesEdgesFromInteriorRulingsRatherThanSeedBorder() {
        assertEquals(QuestGridAlignment.Bounds(2, 4, 902, 985),
            QuestGridAlignment.find(w, h, board(2, 4)))
        assertEquals(QuestGridAlignment.Bounds(-3, 6, 897, 987),
            QuestGridAlignment.find(w, h, board(-3, 6)))
    }

    @Test fun rejectsBlankAndIncompleteGrids() {
        assertNull(QuestGridAlignment.find(w, h, IntArray(w * h) { 0xffe0c282.toInt() }))
        assertNull(QuestGridAlignment.find(w, h, board(2, 4, 5)))
    }
}

package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.*
import org.junit.Test

class QuestReviewFrameDefaultsTest {
    @Test fun calibratedDefaultsArePreservedAndDoNotOverlap() {
        val b = QuestReviewFrameDefaults.board
        val u = QuestReviewFrameDefaults.upper
        val l = QuestReviewFrameDefaults.lower
        assertEquals(BoardRect(0.008333334f,0.1837069f,0.98010695f,0.49219513f),b)
        assertEquals(BoardRect(0.24044077f,0.124692425f,0.74983704f,0.049477834f),u)
        assertEquals(BoardRect(0.023148147f,0.6839268f,0.73376983f,0.05330419f),l)
        assertTrue(u.top+u.height <= b.top)
        assertTrue(b.top+b.height <= l.top)
        for (box in listOf(b,u,l)) {
            assertTrue(box.left>=0 && box.top>=0 && box.width>0 && box.height>0)
            assertTrue(box.left+box.width<=1 && box.top+box.height<=1)
        }
        assertEquals(u,QuestReviewFrameDefaults.initialHand(b,true))
        assertEquals(l,QuestReviewFrameDefaults.initialHand(b,false))
    }

    @Test fun aCustomBoardDoesNotUseTheStockAbsoluteTrayCoordinates() {
        val moved = QuestReviewFrameDefaults.board.copy(top=.24f)
        assertNull(QuestReviewFrameDefaults.initialHand(moved,true))
        assertNull(QuestReviewFrameDefaults.initialHand(moved,false))
    }
}

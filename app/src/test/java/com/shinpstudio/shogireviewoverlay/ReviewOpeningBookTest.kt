package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.assertEquals
import org.junit.Test

class ReviewOpeningBookTest {
    @Test fun keyIgnoresPlyButNotTurnOrHands() {
        assertEquals("9/9/9/9/9/9/9/9/9 b 2P", ReviewOpeningBook.key("9/9/9/9/9/9/9/9/9 b 2P 52"))
    }

    @Test fun flipIsAnInvolutionForCanonicalSfen() {
        val position = "1+p7/9/9/9/9/9/9/9/6K2 b R2P3p"
        val flipped = ReviewOpeningBook.flippedKey(position)
        assertEquals("2k6/9/9/9/9/9/9/9/7+P1 w 3Pr2p", flipped)
        assertEquals(position, ReviewOpeningBook.flippedKey(flipped))
    }

    @Test fun flipsNormalDropAndPromotionMoves() {
        assertEquals("3c3d", ReviewOpeningBook.flippedMove("7g7f"))
        assertEquals("P*7g", ReviewOpeningBook.flippedMove("P*3c"))
        assertEquals("8h8i+", ReviewOpeningBook.flippedMove("2b2a+"))
    }
}

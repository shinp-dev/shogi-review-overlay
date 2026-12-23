package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.assertEquals
import org.junit.Test

class ReviewOpeningBookTest {
    @Test fun whiteQueriesTheBundledOrientationFirst() {
        assertEquals(listOf(true, false), ReviewOpeningBook.lookupOrder(Side.WHITE))
        assertEquals(listOf(false, true), ReviewOpeningBook.lookupOrder(Side.BLACK))
        val root = ShogiRules.apply(Sfen.parse(Sfen.INITIAL), MoveParser.fromUsi("2g2f"))
        val flipped = ReviewOpeningBook.flippedKey(ReviewStateTracker.format(root))
        val equivalent = Sfen.parse("lnsgkgsnl/1r5b1/p1ppppppp/1p7/9/9/PPPPPPPPP/1B5R1/LNSGKGSNL b - 1")
        assertEquals(ReviewOpeningBook.key(ReviewStateTracker.format(equivalent)), flipped)
        assertEquals("8c8d", ReviewOpeningBook.flippedMove("2g2f"))
    }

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
    @Test fun compactMoveDecodesNormalPromotionAndDrop() {
        assertEquals("7g7f", ReviewOpeningBook.decodeMove((60 shl 8) or (59 shl 1)))
        assertEquals("2b3c+", ReviewOpeningBook.decodeMove((10 shl 8) or (20 shl 1) or 1))
        assertEquals("R*5e", ReviewOpeningBook.decodeMove((87 shl 8) or (40 shl 1)))
        assertEquals(null, ReviewOpeningBook.decodeMove((87 shl 8) or (40 shl 1) or 1))
    }
}

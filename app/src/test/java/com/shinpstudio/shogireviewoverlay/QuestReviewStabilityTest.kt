package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.*
import org.junit.Test

class QuestReviewStabilityTest {
    private fun cue(square: Int = 24, hands: String = "hands-start") =
        QuestAutoReview.Frame(square, IntArray(81), IntArray(81) { (1 shl 25) - 1 }, hands)

    @Test fun recycledImageCannotTurnOneObservationIntoTwo() {
        val f = QuestAutoReview.Follow()
        assertTrue(f.observe(cue(), 0, 100))
        assertFalse(f.observe(cue(), 120, 100))
        assertFalse(f.observe(cue(), 240, 100))
        assertNull(f.takeStable(240))
        assertFalse(f.observe(cue(), 360, 99)) // out of order
        assertNull(f.takeStable(360))
        assertFalse(f.observe(cue(), 480, 101))
        assertEquals(24, f.takeStable(480)?.square)
        assertNull(f.takeStable(700))
    }

    @Test fun distinctFrameStillNeedsOriginal160ms() {
        val f = QuestAutoReview.Follow()
        f.observe(cue(), 0, 100)
        f.observe(cue(), 120, 101)
        assertNull(f.takeStable(159))
        assertNotNull(f.takeStable(160))
    }

    @Test fun stableBoardWithChangingTraysIsNotReady() {
        val f = QuestAutoReview.Follow()
        f.observe(cue(hands = "before"), 0, 100)
        assertFalse(f.observe(cue(hands = "after"), 120, 101))
        assertFalse(f.observe(cue(hands = "after"), 240, 101))
        assertNull(f.takeStable(240))
        assertTrue(f.observe(cue(hands = "after"), 360, 102))
        assertEquals("after", f.takeStable(360)?.frame?.hands)
    }

    @Test fun oneCachedMissingMarkDoesNotClearAnExistingTicket() {
        val f = QuestAutoReview.Follow()
        f.observe(cue(), 0, 100)
        f.observe(cue(), 120, 101)
        val ticket = f.takeStable(160)!!
        assertFalse(f.observe(null, 240, 102))
        assertFalse(f.observe(null, 360, 102))
        assertEquals(ticket.revision, f.revision)
        assertTrue(f.observe(null, 480, 103))
        assertNotEquals(ticket.revision, f.revision)
    }

    @Test fun effectReturningToExactPositionDoesNotRunRecognitionOrSearchAgain() {
        val f = QuestAutoReview.Follow()
        val cache = QuestReviewReuse<String, String>()
        f.observe(cue(), 0, 100)
        f.observe(cue(), 120, 101)
        val old = f.takeStable(160)!!
        cache.record(1, "mini-1000ms", "board-hands", old.square, "same-sfen", "result")
        f.observe(null, 240, 102)
        f.observe(null, 360, 103)
        f.observe(cue(), 480, 104)
        f.observe(cue(), 600, 105)
        val returned = f.takeStable(640)!!
        assertNotEquals(old.revision, returned.revision)
        assertEquals("result", cache.exact(1, "mini-1000ms", "board-hands", returned.square))
        assertNull(cache.exact(1, "mini-1000ms", "slightly-different-effect", returned.square))
        assertEquals("result", cache.position(1, "mini-1000ms", "same-sfen"))
    }

    @Test fun changeOfTurnHandsEngineOrCaptureDoesNotReuseWrongAnswer() {
        val cache = QuestReviewReuse<String, String>()
        cache.record(1, "mini", "rgb", 24, "board b P", "result")
        assertNull(cache.exact(1, "mini", null, 24))
        assertNull(cache.exact(1, "mini", "rgb", 25))
        assertNull(cache.exact(2, "mini", "rgb", 24))
        assertNull(cache.position(1, "material", "board b P"))
        assertNull(cache.position(1, "mini", "board w P"))
        assertNull(cache.position(1, "mini", "board b 2P"))
        cache.clear()
        assertNull(cache.position(1, "mini", "board b P"))
    }
}

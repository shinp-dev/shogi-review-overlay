package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.*
import org.junit.Test

class QuestDeferredHandoffTest {
    private fun cue(square: Int, hands: String = "unchanged") =
        QuestAutoReview.Frame(square, IntArray(81), IntArray(81) { -1 }, hands)

    private fun waiting(): QuestAutoReview.Follow {
        val f = QuestAutoReview.Follow()
        f.observe(cue(25), 0, 100)
        f.observe(cue(25), 120, 101)
        assertNotNull(f.takeStable(160))
        // The current job is still running when the next scene stabilizes.
        f.observe(cue(26), 240, 102)
        f.observe(cue(26), 360, 103)
        f.observe(cue(26), 480, 104)
        f.deferIfReady(480)
        return f
    }

    @Test fun completionOffersOneProbeWithoutClaimingThePosition() {
        val f = waiting()
        assertTrue(f.takeDeferredProbe(510))
        assertFalse(f.takeDeferredProbe(510))
        // Rechecking the retained image does not count another source observation.
        f.observe(cue(26), 510, 104)
        assertEquals(26, f.takeStable(510)?.square)
        assertNull(f.takeStable(510))
    }

    @Test fun doesNotMoveThe160MillisGateAheadOfTheRegularCheck() {
        val f = QuestAutoReview.Follow()
        f.observe(cue(26), 0, 100)
        f.observe(cue(26), 120, 101)
        f.deferIfReady(120)
        assertFalse(f.takeDeferredProbe(159))
        assertFalse(f.takeDeferredProbe(160))
        assertNotNull(f.takeStable(240))  // the ordinary pulse still owns this claim
    }

    @Test fun freshProbeSeesNewPositionAndDoesNotClaimOldTicket() {
        val f = waiting()
        assertTrue(f.takeDeferredProbe(510))
        f.observe(cue(27), 510, 105)
        assertNull(f.takeStable(510))
        f.observe(cue(27), 630, 106)
        assertEquals(27, f.takeStable(750)?.square)
    }

    @Test fun trayChangeAndCaptureResetDisarmTheHandoff() {
        val f = waiting()
        f.observe(cue(26, "different"), 490, 105)
        assertFalse(f.takeDeferredProbe(510))
        val another = waiting()
        another.reset()
        assertFalse(another.takeDeferredProbe(510))
    }

    @Test fun anAlreadyClaimedSceneDoesNotReceiveAnotherProbe() {
        val f = waiting()
        assertEquals(26, f.takeStable(490)?.square)
        f.deferIfReady(500)
        assertFalse(f.takeDeferredProbe(510))
    }
}

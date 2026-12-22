package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class QuestReviewTurnGateTest {
    @Test fun animationCannotInvalidateTheManualSettlementAndAutoResumesAfterRelease() {
        val gate = QuestReviewTurnGate<Any>()
        val attempt = Any()
        val settlement = QuestInputSettlement("before")
        var generation = 1
        assertTrue(gate.reserve(attempt) { generation == 1 })
        assertFalse(settlement.observe("animation", 100, 1))
        assertFalse(gate.automatic { generation++ })
        assertFalse(settlement.observe("clean", 460, 2))
        assertFalse(gate.automatic { generation++ })
        assertTrue(settlement.observe("clean", 820, 3))
        assertEquals(1, generation)
        assertTrue(gate.release(attempt))
        assertTrue(gate.automatic { generation++ })
        assertEquals(2, generation)
    }

    @Test fun staleOrDuplicateRequestsCannotReleaseOrReserveNewAttempt() {
        val gate = QuestReviewTurnGate<Any>()
        val first = Any()
        val second = Any()
        assertFalse(gate.reserve(first) { false })
        assertTrue(gate.reserve(first) { true })
        assertFalse(gate.reserve(second) { true })
        assertFalse(gate.release(second))
        assertSame(first, gate.pending)
        assertTrue(gate.release(first))
        assertTrue(gate.reserve(second) { true })
        assertFalse(gate.release(first))
        assertFalse(gate.automatic { fail("automatic scan during second input") })
        assertTrue(gate.release(second))
        assertTrue(gate.automatic {})
    }

    @Test fun inFlightAutomaticObservationCannotOverlapReservation() {
        val gate = QuestReviewTurnGate<Any>()
        val entered = CountDownLatch(1)
        val exit = CountDownLatch(1)
        val workerStarted = CountDownLatch(1)
        val attempt = Any()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val auto = pool.submit<Boolean> {
                gate.automatic {
                    entered.countDown()
                    assertTrue(exit.await(5, TimeUnit.SECONDS))
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val manual = pool.submit<Boolean> {
                workerStarted.countDown()
                gate.reserve(attempt) { true }
            }
            assertTrue(workerStarted.await(5, TimeUnit.SECONDS))
            assertNull(gate.pending)
            assertFalse(manual.isDone)
            exit.countDown()
            assertTrue(auto.get(5, TimeUnit.SECONDS))
            assertTrue(manual.get(5, TimeUnit.SECONDS))
            assertSame(attempt, gate.pending)
            assertFalse(gate.automatic { fail("automatic overlap") })
        } finally {
            exit.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun timeoutReleasesOnlyItsOwnAttemptAndAllowsFreshAnalysis() {
        val gate = QuestReviewTurnGate<Any>()
        val timedOut = Any()
        val next = Any()
        assertTrue(gate.reserve(timedOut) { true })
        assertTrue(gate.release(timedOut))
        assertTrue(gate.automatic {})
        assertTrue(gate.reserve(next) { true })
        assertFalse(gate.release(timedOut))
        assertSame(next, gate.pending)
    }
}

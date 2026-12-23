package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ReviewForecastTest {
    private val start = Sfen.parse(Sfen.INITIAL)
    private val root = ShogiRules.apply(start, MoveParser.fromUsi("2g2f"))
    private val replies = listOf("8c8d", "4a3b", "9c9d", "3c3d").map(MoveParser::fromUsi)
    private val next = replies.map { ShogiRules.apply(root, it) }
    private val answers = listOf("2f2e", "7g7f", "9g9f").map(MoveParser::fromUsi)
    private val profile = ReviewForecast.Profile(LabEngine.MATERIAL, 300, 8, 128, 1)
    private fun permit() = requireNotNull(ReviewInputSession().apply { setChecked(true) }.permit())
    private val scope = ReviewForecast.Scope(10, permit(), profile)

    private open inner class Fake : ReviewForecast.Search {
        val calls = mutableListOf<Int>()
        val closed = CountDownLatch(1)
        override fun candidates(position: ShogiPosition, count: Int, legal: List<ShogiMove>,
                                current: () -> Boolean): List<Candidate> {
            calls += count
            if (position == root) return replies.mapIndexed { i, m -> Candidate(m, 30 - i, m.usi()) }
            val move = answers[next.indexOf(position)]
            return listOf(Candidate(move, 50, move.usi()))
        }
        override fun close() = closed.countDown()
        fun awaitClose() = assertTrue(closed.await(5, TimeUnit.SECONDS))
    }

    private fun completed(confirmed: ShogiPosition? = root, readScope: ReviewForecast.Scope? = scope):
        ReviewForecast.Ready? {
        val search = Fake()
        return ReviewForecast({ search }).use { cache ->
            cache.start(7, scope, root, null)
            search.awaitClose()
            if (confirmed != null) cache.confirm(7, confirmed)
            val ready = cache.take(readScope)
            assertNull(cache.take(scope))
            ready
        }
    }

    @Test fun oneThenThreeThenOneRegardlessOfVisibleCount() {
        val search = Fake()
        val found = mutableListOf<ReviewForecast.Answer>()
        ReviewForecast.explore(root, search, { true }, found::add)
        assertEquals(listOf(3, 1, 1, 1), search.calls)
        assertEquals(listOf(1, 2, 3), found.map { it.rank })
        assertEquals(next.take(3), found.map { it.position })
        assertEquals(answers, found.map { it.candidate.move })
        assertTrue(found.all { it.position.turn == start.turn })
    }

    @Test fun allThreeBranchesHitButFourthAndOpponentDoNot() {
        val ready = requireNotNull(completed())
        for (i in 0..2) {
            val actual = next[i].copy(ply = 1)
            val answer = requireNotNull(ready.answer(actual, ShogiRules.legalMoves(actual)))
            assertEquals(i + 1, answer.rank)
            assertEquals(answers[i], answer.candidate.move)
        }
        assertNull(ready.answer(next[3], ShogiRules.legalMoves(next[3])))
        assertNull(ready.answer(root, ShogiRules.legalMoves(root)))
    }

    @Test fun exactBoardBothTraysSideAndFreshLegalityAreRequired() {
        val ready = requireNotNull(completed())
        val actual = next.first()
        val legal = ShogiRules.legalMoves(actual)
        assertNull(ready.answer(actual.copy(turn = Side.WHITE), legal))
        assertNull(ready.answer(actual.copy(board = start.board), legal))
        for (side in Side.entries) {
            val changed = actual.copy(hands = mapOf(side to mapOf(PieceType.PAWN to 1)))
            assertNull(ready.answer(changed, legal))
        }
        assertNull(ready.answer(actual, legal - answers.first()))
        assertNotNull(ready.answer(actual.copy(hands = emptyMap()), legal))
    }

    @Test fun invalidScopeUnconfirmedInputOrOtherChoiceCannotBeUsed() {
        assertNull(completed(confirmed = null))
        assertNull(completed(confirmed = start))
        assertNull(completed(confirmed = root.copy(turn = Side.BLACK)))
        assertNull(completed(readScope = null))
        assertNull(completed(readScope = scope.copy(revision = 11)))
        assertNull(completed(readScope = scope.copy(permit = permit())))
        for (p in listOf(profile.copy(engine = LabEngine.MINI), profile.copy(millis = 800),
            profile.copy(threads = 2), profile.copy(hashMb = 16), profile.copy(count = 2))) {
            assertNull(completed(readScope = scope.copy(profile = p)))
        }
    }

    @Test fun takingFirstReadyAnswerCancelsLateWorkWithoutWaiting() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val search = object : Fake() {
            override fun candidates(position: ShogiPosition, count: Int, legal: List<ShogiMove>,
                                    current: () -> Boolean): List<Candidate> {
                if (position == next[1]) {
                    entered.countDown()
                    try { release.await(5, TimeUnit.SECONDS) } catch (_: InterruptedException) { }
                }
                return super.candidates(position, count, legal, current)
            }
        }
        ReviewForecast({ search }).use { cache ->
            cache.start(7, scope, root, null)
            cache.confirm(7, root)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val ready = requireNotNull(cache.take(scope))
            release.countDown()
            search.awaitClose()
            assertNotNull(ready.answer(next[0], answers))
            assertNull(ready.answer(next[1], answers))
            assertNull(cache.take(scope))
            assertEquals(listOf(3, 1, 1), search.calls)
        }
    }

    @Test fun alternatingButtonsKeepOnlyTheActuallyReachedBranch() {
        val previous = requireNotNull(completed())
        val empty = object : Fake() {
            override fun candidates(position: ShogiPosition, count: Int, legal: List<ShogiMove>,
                                    current: () -> Boolean) = emptyList<Candidate>()
        }
        ReviewForecast({ empty }).use { cache ->
            cache.start(8, scope, next[1], previous)
            cache.confirm(7, root)
            cache.confirm(8, next[1])
            empty.awaitClose()
            val ready = requireNotNull(cache.take(scope))
            assertNull(ready.answer(next[0], answers))
            assertEquals(2, ready.answer(next[1], answers)?.rank)
            assertNull(ready.answer(next[2], answers))
        }
    }

    @Test fun illegalDuplicateOrUnscoredRepliesNeverPromoteFourthPlace() {
        val search = object : Fake() {
            override fun candidates(position: ShogiPosition, count: Int, legal: List<ShogiMove>,
                                    current: () -> Boolean): List<Candidate> {
                if (position != root) return super.candidates(position, count, legal, current)
                return listOf(Candidate(replies[0], UNKNOWN_ENGINE_SCORE, ""),
                    Candidate(replies[1], 100, ""), Candidate(replies[1], 90, ""),
                    Candidate(replies[2], 80, ""))
            }
        }
        val found = mutableListOf<ReviewForecast.Answer>()
        ReviewForecast.explore(root, search, { true }, found::add)
        assertEquals(listOf(2), found.map { it.rank })
        val stopped = AtomicBoolean()
        ReviewForecast.explore(root, Fake(), { !stopped.get() }) { stopped.set(true) }
        assertTrue(stopped.get())
    }

    @Test fun failureAndStaleConfirmationDoNotArmAnotherPlan() {
        val failed = CountDownLatch(1)
        val search = object : Fake() {
            override fun candidates(position: ShogiPosition, count: Int, legal: List<ShogiMove>,
                                    current: () -> Boolean): List<Candidate> = error("engine")
        }
        ReviewForecast({ search }, { failed.countDown() }).use { cache ->
            cache.start(20, scope, root, null)
            assertTrue(failed.await(5, TimeUnit.SECONDS))
            cache.confirm(20, root)
            assertNull(cache.take(scope)?.answer(next.first(), answers))
            cache.start(21, scope, root, null)
            cache.confirm(20, root)
            assertNull(cache.take(scope))
            cache.start(22, scope, root, null)
            cache.clear()
            cache.confirm(22, root)
            assertNull(cache.take(scope))
        }
    }
}

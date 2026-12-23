package com.shinpstudio.shogireviewoverlay

import java.util.concurrent.Executors
import java.util.concurrent.Future

/** One reviewed move, up to three opponent moves, a single answer per resulting position.
 * Only immutable shogi values cross this boundary. No screenshot, overlay or gesture API. */
internal class ReviewForecast(
    private val open: (Profile) -> Search,
    private val failure: (Exception) -> Unit = {},
) : AutoCloseable {
    data class Profile(val engine: LabEngine, val millis: Int, val threads: Int, val hashMb: Int, val count: Int)
    data class Scope(val revision: Long, val permit: ReviewInputSession.Permit, val profile: Profile)

    interface Search : AutoCloseable {
        fun candidates(position: ShogiPosition, count: Int, legal: List<ShogiMove>,
                       current: () -> Boolean): List<Candidate>
    }

    data class Answer(val position: ShogiPosition, val rank: Int, val candidate: Candidate) {
        fun covers(actual: ShogiPosition) = position.turn == actual.turn &&
            QuestInputSettlement.expected(actual, position)
    }

    // A read-only snapshot for exactly one accepted press. If the user pressed
    // the opponent's button too, carry just the answer for the move actually played.
    class Ready internal constructor(val scope: Scope, private val answers: List<Answer>) {
        fun answer(position: ShogiPosition, legal: List<ShogiMove>): Answer? =
            answers.firstOrNull { it.covers(position) && it.candidate.move in legal }
        internal fun carry(position: ShogiPosition): Answer? = answers.firstOrNull { it.covers(position) }
    }

    private class Plan(val generation: Long, val scope: Scope, val root: ShogiPosition, val carry: Answer?) {
        var confirmed = false
        val answers = ArrayList<Answer>(3)
        var task: Future<*>? = null
    }

    private val executor = Executors.newSingleThreadExecutor { Thread(it, "quest-three-ply") }
    @Volatile private var active: Plan? = null
    private var closed = false

    @Synchronized fun start(generation: Long, scope: Scope, afterMove: ShogiPosition, previous: Ready?) {
        if (closed) return
        clear()
        val carry = previous?.takeIf { it.scope == scope }?.carry(afterMove)
        val plan = Plan(generation, scope, afterMove, carry)
        active = plan
        plan.task = executor.submit {
            val current = { active === plan && !Thread.currentThread().isInterrupted }
            try {
                if (!current()) return@submit
                open(scope.profile).use { engine ->
                    explore(afterMove, engine, current) { answer ->
                        synchronized(this) {
                            if (current()) plan.answers.add(answer)
                        }
                    }
                }
            } catch (error: Exception) {
                if (current()) failure(error)
            }
        }
    }

    @Synchronized fun confirm(generation: Long, actual: ShogiPosition) {
        val plan = active ?: return
        if (plan.generation != generation) return
        if (actual.turn == plan.root.turn && QuestInputSettlement.expected(actual, plan.root))
            plan.confirmed = true
        else clear()
    }

    // Never wait for a prediction. Discard unfinished work and fence late publications.
    @Synchronized fun take(scope: Scope?): Ready? {
        val plan = active ?: return null
        clear()
        if (!plan.confirmed || plan.scope != scope) return null
        return Ready(plan.scope, plan.answers.toList() + listOfNotNull(plan.carry))
    }

    @Synchronized fun clear() {
        val old = active
        active = null
        old?.task?.cancel(true)
    }

    @Synchronized override fun close() {
        closed = true
        clear()
        executor.shutdownNow()
    }

    companion object {
        internal fun explore(root: ShogiPosition, search: Search, current: () -> Boolean,
                             publish: (Answer) -> Unit) {
            if (!current() || ShogiRules.isInCheck(root, root.turn.opposite)) return
            val legal = ShogiRules.legalMoves(root)
            if (legal.isEmpty() || !current()) return
            val replies = search.candidates(root, 3, legal, current).take(3)
            val seen = mutableSetOf<ShogiMove>()
            for ((index, reply) in replies.withIndex()) {
                if (!current()) return
                if (reply.move !in legal || reply.score == UNKNOWN_ENGINE_SCORE || !seen.add(reply.move)) continue
                val next = ShogiRules.apply(root, reply.move)
                val moves = ShogiRules.legalMoves(next)
                if (moves.isEmpty() || !current()) continue
                val best = search.candidates(next, 1, moves, current).firstOrNull() ?: continue
                if (!current()) return
                if (best.move in moves) publish(Answer(next, index + 1, best))
            }
        }
    }
}

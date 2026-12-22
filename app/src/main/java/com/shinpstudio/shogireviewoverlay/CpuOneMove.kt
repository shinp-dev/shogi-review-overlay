package com.shinpstudio.shogireviewoverlay
/** Planning only. This object cannot inject input or assert the target screen. */
internal object CpuOneMove {
    enum class Screen { VERIFIED_CPU_PLAY, UNKNOWN, ONLINE, MENU, REVIEW }
    data class Seen(val packageName: String, val window: Int, val screen: Screen, val revision: Long,
                    val timestamp: Long, val board: ShogiPosition?, val player: Side?, val reversed: Boolean?)
    data class Request(val window: Int, val revision: Long, val timestamp: Long,
                       val analyzedBoard: ShogiPosition, val move: ShogiMove)
    data class Bounds(val l: Int, val t: Int, val r: Int, val b: Int)
    data class Tap(val x: Float, val y: Float)
    data class Plan(val window: Int, val revision: Long, val from: Tap, val to: Tap)
    fun plan(s: Seen, q: Request, b: Bounds, now: Long): Plan? {
        if (s.packageName != "fm.wars.shogiquest" || s.screen != Screen.VERIFIED_CPU_PLAY ||
            s.window < 0 || s.revision < 0 || s.window != q.window || s.revision != q.revision) return null
        if (!recent(s.timestamp, now) || !recent(q.timestamp, now)) return null
        val p = s.board ?: return null
        val reversed = s.reversed ?: return null
        if (p != q.analyzedBoard || s.player != p.turn) return null
        val f = q.move.from ?: return null
        if (f !in 0..80 || q.move.promote || f == q.move.to) return null
        val moves = ShogiRules.legalMoves(p)
        // No drop or promotion-picker tap until screen geometry is verified.
        if (q.move !in moves || moves.any { it.from == f && it.to == q.move.to && it.promote }) return null
        if (b.l < 0 || b.t < 0 || b.r <= b.l || b.b <= b.t) return null
        fun center(cell: Int): Tap {
            val v = if (reversed) 80-cell else cell
            return Tap(b.l+(v%9+.5f)*(b.r-b.l)/9, b.t+(v/9+.5f)*(b.b-b.t)/9)
        }
        return Plan(s.window,s.revision,center(f),center(q.move.to))
    }
    private fun recent(t: Long,n: Long) = t >= 0 && n >= t && n-t <= 650
    class Once {
        private val consumed = HashSet<Pair<Int,Long>>()
        @Synchronized fun take(p: Plan) = consumed.add(p.window to p.revision)
    }
}

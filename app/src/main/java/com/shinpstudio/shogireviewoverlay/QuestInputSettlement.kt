package com.shinpstudio.shogireviewoverlay

/** Main-thread stability gate; no input and no queued repeat. */
internal class QuestInputSettlement(private val before: String, private val minStableMs: Long = 300L) {
    private var prior: String? = null
    private var firstAt = 0L
    private var lastAt = Long.MIN_VALUE
    private var lastToken = Long.MIN_VALUE
    fun observe(stamp: String?, at: Long, token: Long = at): Boolean {
        if (at <= lastAt || token <= lastToken) return false
        lastAt = at
        lastToken = token
        if (stamp == null || stamp == before) {
            prior = null
            return false
        }
        if (prior != stamp) {
            prior = stamp
            firstAt = at
            return false
        }
        return at - firstAt >= minStableMs
    }
    fun reject() { prior = null }
    fun expected(observed: ShogiPosition?, target: ShogiPosition): Boolean =
        observed != null && observed.board == target.board &&
            Side.entries.all { s -> PieceType.entries.all { p -> observed.handCount(s,p) == target.handCount(s,p) } }
}

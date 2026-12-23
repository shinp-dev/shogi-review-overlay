package com.shinpstudio.shogireviewoverlay

/** Compare recognized contents, never a turn or ply supplied to the recognizer. */
internal object QuestInputSettlement {
    fun expected(observed: ShogiPosition?, target: ShogiPosition): Boolean =
        observed != null && observed.board == target.board &&
            Side.entries.all { s -> PieceType.entries.all { p -> observed.handCount(s, p) == target.handCount(s, p) } }

    // A mixed pair has only one window screenshot. It needs exact agreement
    // with both the earlier direct reading and the latest selected-app image.
    fun confirmsProjection(outcomes: List<ShogiPosition>, early: ShogiPosition?,
                           windowStamp: String, latestStamp: String?): Boolean =
        windowStamp == latestStamp && outcomes.any { expected(early, it) }

    // A color or decoration difference between capture APIs must not by itself
    // reject a move. Both images must independently identify the SAME legal outcome.
    fun matches(
        outcomes: List<ShogiPosition>, window: ShogiPosition?, samePixels: Boolean,
        readProjection: () -> ShogiPosition?,
    ): Boolean {
        val outcome = outcomes.firstOrNull { expected(window, it) } ?: return false
        return samePixels || expected(readProjection(), outcome)
    }
}

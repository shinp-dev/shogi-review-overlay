package com.shinpstudio.shogireviewoverlay

/** Timing and eligibility rules for a single explicitly requested review move. */
internal object QuestReviewInputPlan {
    const val TAP_MS = 38L

    // Keep the existing tray-selection interval for drops. For a board move allow
    // a full tap duration between releasing the source and pressing the destination.
    fun destinationAt(move: ShogiMove): Long = if (move.from == null) 105L else 2 * TAP_MS

    fun fresh(ticketAt: Long, requestedAt: Long, now: Long): Boolean =
        now - ticketAt in 0L..8000L && now - requestedAt in 0L..420L

    fun dropBox(position: ShogiPosition, move: ShogiMove, boxes: List<HandCropBox>,
                tray: HandCropBox): HandCropBox? {
        val type = move.drop ?: return null
        val count = position.handCount(position.turn, type)
        if (count <= 0) return null
        return boxes.filter { box ->
            box.left >= tray.left && box.top >= tray.top && box.right <= tray.right &&
                box.bottom <= tray.bottom && box.right > box.left && box.bottom > box.top &&
                ((box.kind == "counted-piece" && box.label == type.kanji + count) ||
                 (box.kind == "piece" && box.label == type.kanji + "×" + count))
        }.distinct().singleOrNull()
    }

    // If the app asks about promotion, let the user choose. Both legal outcomes
    // of the tapped source/destination pair are accepted, never other moves.
    fun outcomes(position: ShogiPosition, requested: ShogiMove,
                 legal: List<ShogiMove> = ShogiRules.legalMoves(position)): List<ShogiPosition> {
        if (requested !in legal) return emptyList()
        return legal.filter { it.from == requested.from && it.to == requested.to && it.drop == requested.drop }
            .map { ShogiRules.apply(position, it) }
    }
}

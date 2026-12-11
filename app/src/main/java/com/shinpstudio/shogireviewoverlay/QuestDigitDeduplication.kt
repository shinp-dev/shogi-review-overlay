package com.shinpstudio.shogireviewoverlay

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Suppress overlapping boxes for a single glyph without joining neighboring digits. */
internal object QuestDigitDeduplication {
    data class Detection(
        val digit: Int, val x: Float, val y: Float,
        val width: Float, val height: Float, val score: Float,
    )

    fun <T> suppress(values: List<T>, geometry: (T) -> Detection): List<T> {
        if (values.size < 2) return values
        val boxes = values.map(geometry)
        val kept = mutableListOf<Int>()
        for (i in values.indices.sortedByDescending { boxes[it].score }) {
            if (kept.none { duplicates(boxes[it], boxes[i]) }) kept += i
        }
        return kept.sorted().map(values::get)
    }

    private fun duplicates(a: Detection, b: Detection): Boolean {
        val narrow = min(a.width, b.width)
        val short = min(a.height, b.height)
        if (narrow <= 0f || short <= 0f) return false
        val sameClass = a.digit == b.digit
        // Different labels can be the same glyph, but require closer horizontal alignment.
        // Preserve neighboring glyphs and keep ambiguous overlaps for the badge reread.
        val dx = if (sameClass) 0.35f else 0.20f
        val dy = if (sameClass) 0.45f else 0.32f
        if (abs(a.x - b.x) > dx * narrow || abs(a.y - b.y) > dy * short) return false
        if (!sameClass && (min(a.score, b.score) > 0.50f * max(a.score, b.score) ||
                abs(a.score - b.score) < 0.20f)) return false
        val w = min(a.x + a.width / 2, b.x + b.width / 2) -
            max(a.x - a.width / 2, b.x - b.width / 2)
        val h = min(a.y + a.height / 2, b.y + b.height / 2) -
            max(a.y - a.height / 2, b.y - b.height / 2)
        val overlap = if (sameClass) 0.80f else 0.68f
        return w > 0f && h > 0f &&
            w * h >= overlap * min(a.width * a.height, b.width * b.height)
    }
}

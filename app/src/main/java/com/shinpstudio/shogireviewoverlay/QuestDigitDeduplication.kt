package com.shinpstudio.shogireviewoverlay

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Class-aware NMS for single glyphs, including a smaller box nested in a larger one. */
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
        if (a.digit != b.digit) return false
        val narrow = min(a.width, b.width)
        val short = min(a.height, b.height)
        if (narrow <= 0f || short <= 0f) return false
        // A large box should not erase a separate digit in a genuine two-digit count.
        if (abs(a.x - b.x) > 0.35f * narrow || abs(a.y - b.y) > 0.45f * short) return false
        val w = min(a.x + a.width / 2, b.x + b.width / 2) -
            max(a.x - a.width / 2, b.x - b.width / 2)
        val h = min(a.y + a.height / 2, b.y + b.height / 2) -
            max(a.y - a.height / 2, b.y - b.height / 2)
        return w > 0f && h > 0f &&
            w * h >= 0.80f * min(a.width * a.height, b.width * b.height)
    }
}

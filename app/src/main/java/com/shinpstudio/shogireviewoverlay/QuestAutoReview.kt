package com.shinpstudio.shogireviewoverlay

import kotlin.math.abs

/** Small board-only probe. It does not allocate a Bitmap or run a model. */
internal object QuestAutoReview {
    data class Frame(val square: Int, val ink: IntArray) {
        fun matches(other: Frame): Boolean = square == other.square &&
            ink.indices.all { abs(ink[it] - other.ink[it]) < 3 }
    }

    private val edgeX = floatArrayOf(.06f, .10f, .22f, .38f, .62f, .78f, .90f, .94f)
    private val edgeY = floatArrayOf(.06f, .10f, .22f, .36f, .50f, .64f, .78f, .91f, .95f)
    private val glyph = floatArrayOf(.24f, .36f, .48f, .60f, .72f)

    fun read(left: Float, top: Float, right: Float, bottom: Float, rgb: (Int, Int) -> Int): Frame? {
        val cw = (right - left) / 9
        val ch = (bottom - top) / 9
        if (cw < 12 || ch < 12) return null
        var best = -1
        var first = 0
        var second = 0
        val ink = IntArray(81)
        var wood = 0
        for (cell in 0..80) {
            val x = left + (cell % 9) * cw
            val y = top + (cell / 9) * ch
            var pink = 0
            var gold = 0
            for (dy in edgeY) for (dx in edgeX) {
                val p = rgb((x + dx * cw).toInt(), (y + dy * ch).toInt())
                val r = (p ushr 16) and 255
                val g = (p ushr 8) and 255
                val b = p and 255
                if (r >= 205 && g in 91..174 && r - g >= 84 && b in 45..138) pink++
                if (r >= 165 && g >= 115 && r > g + 15 && g > b + 20) gold++
            }
            if (gold >= 10) wood++
            if (pink > first) {
                second = first
                first = pink
                best = cell
            } else if (pink > second) {
                second = pink
            }
            // Black glyph density away from the labels and frames. The tint
            // alone is not enough when two consecutive moves land on one square.
            for (dy in glyph) for (dx in glyph) {
                val p = rgb((x + dx * cw).toInt(), (y + dy * ch).toInt())
                if (((p ushr 16) and 255) < 100 && ((p ushr 8) and 255) < 83 && (p and 255) < 65)
                    ink[cell]++
            }
        }
        return if (wood >= 50 && best >= 0 && first >= 13 && first >= second + 8)
            Frame(best, ink) else null
    }

    fun nextTurn(board: List<Piece?>, lastMoveSquare: Int): Side? =
        board.getOrNull(lastMoveSquare)?.side?.opposite

    /** Main-thread state: debounce animations, coalesce to latest while busy. */
    class Follow {
        private var frame: Frame? = null
        private var since = 0L
        private var samples = 0
        private var claimed = false
        private var missing = 0
        @Volatile var revision: Long = 0
            private set

        fun observe(value: Frame?, now: Long): Boolean {
            if (value == null) {
                if (++missing < 2 || frame == null) return false
            } else {
                missing = 0
                if (frame?.matches(value) == true) {
                    samples = (samples + 1).coerceAtMost(3)
                    return false
                }
            }
            frame = value
            since = now
            samples = 1
            claimed = false
            revision++
            return true
        }

        data class Ticket(val revision: Long, val frame: Frame) {
            val square get() = frame.square
        }

        fun takeStable(now: Long): Ticket? {
            val current = frame ?: return null
            if (claimed || samples < 2 || now - since < 320) return null
            claimed = true
            return Ticket(revision, current)
        }

        fun reset() {
            frame = null
            since = 0
            samples = 0
            claimed = false
            missing = 0
            revision++
        }
    }
}

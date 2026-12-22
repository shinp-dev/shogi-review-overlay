package com.shinpstudio.shogireviewoverlay

import kotlin.math.abs

/** Small board-only probe. It does not allocate a Bitmap or run a model. */
internal object QuestAutoReview {
    data class Frame(val square: Int, val ink: IntArray, val sampled: IntArray, val hands: String? = null) {
        fun matches(other: Frame): Boolean = square == other.square && hands == other.hands &&
            ink.indices.all {
                val common = sampled[it] and other.sampled[it]
                abs(Integer.bitCount(ink[it] and common) - Integer.bitCount(other.ink[it] and common)) < 3
            }
    }

    private const val MASKED_PIXEL = -1
    private const val MAX_RECOVERABLE_ALPHA = 96
    private val edgeX = floatArrayOf(.06f, .10f, .22f, .38f, .62f, .78f, .90f, .94f)
    private val edgeY = floatArrayOf(.06f, .10f, .22f, .36f, .50f, .64f, .78f, .91f, .95f)
    private val glyph = floatArrayOf(.24f, .36f, .48f, .60f, .72f)

    // Screen capture includes our own arrows and labels. Recover the original color under
    // light fills and skip samples where an annotation hides too much of the board.
    private fun boardRgb(captured: Int, overlay: Int): Int {
        val alpha = overlay ushr 24
        if (alpha == 0) return captured
        if (alpha > MAX_RECOVERABLE_ALPHA) return MASKED_PIXEL
        val background = 255 - alpha
        fun component(shift: Int): Int {
            val composite = (captured ushr shift) and 255
            val foreground = (overlay ushr shift) and 255
            return ((composite * 255 - foreground * alpha + background / 2) / background).coerceIn(0, 255)
        }
        return (component(16) shl 16) or (component(8) shl 8) or component(0)
    }

    fun read(
        left: Float, top: Float, right: Float, bottom: Float,
        overlay: ((Int, Int) -> Int)? = null,
        rgb: (Int, Int) -> Int,
    ): Frame? {
        val cw = (right - left) / 9
        val ch = (bottom - top) / 9
        if (cw < 12 || ch < 12) return null
        fun sample(x: Int, y: Int): Int = boardRgb(rgb(x, y), overlay?.invoke(x, y) ?: 0)
        var best = -1
        var first = 0
        var second = 0
        val ink = IntArray(81)
        val sampled = IntArray(81)
        var wood = 0
        for (cell in 0..80) {
            val x = left + (cell % 9) * cw
            val y = top + (cell / 9) * ch
            var pink = 0
            var gold = 0
            for (dy in edgeY) for (dx in edgeX) {
                val p = sample((x + dx * cw).toInt(), (y + dy * ch).toInt())
                if (p == MASKED_PIXEL) continue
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
            for ((row, dy) in glyph.withIndex()) for ((column, dx) in glyph.withIndex()) {
                val p = sample((x + dx * cw).toInt(), (y + dy * ch).toInt())
                if (p == MASKED_PIXEL) continue
                val bit = 1 shl (row * glyph.size + column)
                sampled[cell] = sampled[cell] or bit
                if (((p ushr 16) and 255) < 100 && ((p ushr 8) and 255) < 83 && (p and 255) < 65)
                    ink[cell] = ink[cell] or bit
            }
        }
        return if (wood >= 50 && best >= 0 && first >= 13 && first >= second + 8)
            Frame(best, ink, sampled) else null
    }

    fun nextTurn(board: List<Piece?>, lastMoveSquare: Int): Side? =
        board.getOrNull(lastMoveSquare)?.side?.opposite

    /** Main-thread state: debounce animations, coalesce to latest while busy. */
    class Follow {
        private var frame: Frame? = null
        private var since = 0L
        private var samples = 0
        private var claimed = false
        private var pendingFrame: Frame? = null
        private var pendingSince: Long? = null
        private var lastFrameToken: Long? = null
        private var deferredRevision: Long? = null
        @Volatile var revision: Long = 0
            private set

        fun observe(value: Frame?, now: Long, frameToken: Long? = null): Boolean {
            // Same ImageReader buffer (or an older delivery) is not new evidence.
            if (frameToken != null) {
                if (lastFrameToken?.let { frameToken <= it } == true) return false
                lastFrameToken = frameToken
            }
            val previous = frame
            if (previous == null && value == null) return false
            if (value != null && previous?.matches(value) == true) {
                pendingFrame = null
                pendingSince = null
                samples = (samples + 1).coerceAtMost(3)
                return false
            }

            val firstObservation = pendingSince
            if (previous != null) {
                val pending = pendingFrame
                val agrees = if (value == null) pending == null else pending?.matches(value) == true
                if (firstObservation == null || !agrees) {
                    pendingFrame = value
                    pendingSince = now
                    return false
                }
            }

            frame = value
            since = firstObservation ?: now
            samples = if (firstObservation == null) 1 else 2
            pendingFrame = null
            pendingSince = null
            claimed = false
            revision++
            return true
        }

        data class Ticket(val revision: Long, val frame: Frame) {
            val square get() = frame.square
        }

        private fun ready(now: Long): Boolean =
            frame != null && !claimed && pendingSince == null && samples >= 2 && now - since >= 160

        // Only arm an immediate probe if a regular observation already found
        // this exact revision ready while the previous scan was still busy.
        fun deferIfReady(now: Long) { deferredRevision = revision.takeIf { ready(now) } }
        fun clearDeferred() { deferredRevision = null }

        // This consumes only the request for a fresh probe, not the position.
        // The caller must re-observe the latest image before taking a ticket.
        fun takeDeferredProbe(now: Long): Boolean {
            val deferred = deferredRevision
            deferredRevision = null
            return deferred != null && deferred == revision && ready(now)
        }

        fun takeStable(now: Long): Ticket? {
            if (!ready(now)) return null
            val current = frame ?: return null
            clearDeferred()
            claimed = true
            return Ticket(revision, current)
        }

        fun reset() {
            clearDeferred()
            lastFrameToken = null
            frame = null
            since = 0
            samples = 0
            claimed = false
            pendingFrame = null
            pendingSince = null
            revision++
        }
    }
}

package com.shinpstudio.shogireviewoverlay

import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.min

/**
 * Corrects a small global translation error in a manually aligned 9x9 grid.
 *
 * Search radius is bounded to +/-4 physical pixels (never stretches the grid).
 * 25 coarse candidates at 2px steps followed by 1px refinement around the
 * winning coarse candidate. Only in-memory 32x32 binary masks are compared.
 *
 * The correction is not applied to the saved manual grid; a validated result
 * can be passed to the overlay so arrows are drawn over the *actual* squares.
 */
internal object BoardAlignment {
    private const val LIMIT_PX = 4
    data class Scan(
        val board: List<Piece?>,
        val dx: Int,
        val dy: Int,
        val uncertain: Int,
        val occupied: Int,
        val kings: Boolean,
        val inventory: Boolean,
        val score: Double,
        val lowestScore: Double,
        val uncertainSquares: List<Int> = emptyList()
    ) {
        val reliable: Boolean
            get() = uncertain == 0 && kings && (occupied != 40 || inventory)
        val distance: Int
            get() = abs(dx) + abs(dy)
    }

    /** Cache exact CNN inputs per square and offset. No approximate image match. */
    internal class CnnCache {
        private data class Entry(val input: FloatArray, val result: PieceTemplateModel.Result)
        private val entries = HashMap<Triple<Int, Int, Int>, Entry>()
        var preferred: Pair<Int, Int> = 0 to 0
        fun clear() { entries.clear(); preferred = 0 to 0 }
        fun match(dx: Int, dy: Int, square: Int, input: FloatArray,
                  classifier: CnnPieceModel): PieceTemplateModel.Result {
            val key = Triple(dx, dy, square)
            val previous = entries[key]
            if (previous != null && previous.input.contentEquals(input)) return previous.result
            val result = classifier.match(input)
            entries[key] = Entry(input, result)
            return result
        }
    }

    private fun evaluate(
        pixels: IntArray,
        width: Int,
        height: Int,
        rect: RectF,
        inset: Float,
        classifier: PieceTemplateModel?,
        dx: Int,
        dy: Int,
        cnn: CnnPieceModel? = null,
        cache: CnnCache? = null
    ): Scan {
        val board = MutableList<Piece?>(81) { null }
        val uncertainSquares = mutableListOf<Int>()
        var occupied = 0
        var total = 0.0
        var minScore = 1.0
        for (square in 0..80) {
            val result = if (cnn != null) {
                val input = CnnPieceModel.sample(pixels, width, height, rect.left + dx,
                    rect.top + dy, rect.width(), rect.height(), square, inset)
                cache?.match(dx, dy, square, input, cnn) ?: cnn.match(input)
            } else requireNotNull(classifier).match(PieceTemplateModel.sample(
                pixels, width, height, rect.left + dx, rect.top + dy,
                rect.width(), rect.height(), square, inset
            ))
            if (result.unknown) { uncertainSquares.add(square); continue }
            val code = result.code ?: continue
            board[square] = PieceTemplateModel.pieceForCode(code)
            occupied++
            total += result.score
            minScore = min(minScore, result.score)
        }
        val kings = Side.entries.all { player ->
            board.count { it?.type == PieceType.KING && it.side == player } == 1
        }
        val inventory = if (occupied == 40) {
            ReviewStateTracker.inventoryIsValid(
                ShogiPosition(
                    board, Side.BLACK,
                    mapOf(Side.BLACK to emptyMap(), Side.WHITE to emptyMap()), 1
                )
            )
        } else false
        return Scan(board, dx, dy, uncertainSquares.size, occupied, kings, inventory,
            if (occupied == 0) 0.0 else total / occupied, minScore, uncertainSquares.toList())
    }

    /**
     * Prioritize globally consistent positions, then few uncertain cells,
     * then confidence. Do not take a high similarity average over a broken
     * 40-piece position if another offset satisfies the full inventory.
     */
    internal fun better(a: Scan, b: Scan): Boolean {
        fun level(c: Scan): Int = when {
            c.reliable && c.occupied == 40 && c.inventory -> 3
            c.reliable -> 2
            c.uncertain == 0 && c.kings -> 1
            else -> 0
        }
        if (level(a) != level(b)) return level(a) > level(b)
        if (a.uncertain != b.uncertain) return a.uncertain < b.uncertain
        if (a.occupied != b.occupied) return a.occupied > b.occupied
        if (abs(a.score - b.score) > 0.0001) return a.score > b.score
        return a.distance < b.distance
    }

    fun find(
        pixels: IntArray,
        width: Int,
        height: Int,
        rect: RectF,
        inset: Float,
        classifier: PieceTemplateModel
    ): Scan {
        require(rect.width() > 0 && rect.height() > 0)
        val maxShift = min(LIMIT_PX,
            (min(rect.width(), rect.height()) / 9f * .065f).toInt().coerceAtLeast(1))
        fun inside(x: Int, y: Int): Boolean =
            rect.left + x >= 0f && rect.top + y >= 0f &&
                rect.right + x <= width && rect.bottom + y <= height
        return searchOffsets(maxShift, ::inside) { dx, dy ->
            evaluate(pixels, width, height, rect, inset, classifier, dx, dy)
        }
    }

    /** One CNN pass in the usual case; at most four small corrective passes. */
    fun findCnn(
        pixels: IntArray, width: Int, height: Int, rect: RectF,
        inset: Float, classifier: CnnPieceModel, cache: CnnCache? = null
    ): Scan {
        fun scan(dx: Int, dy: Int) = evaluate(
            pixels, width, height, rect, inset, null, dx, dy, classifier, cache
        )
        fun inside(dx: Int, dy: Int) = rect.left + dx >= 0 && rect.top + dy >= 0 &&
            rect.right + dx <= width && rect.bottom + dy <= height
        val preferred = cache?.preferred ?: (0 to 0)
        val offsets = (listOf(preferred, 0 to 0, 2 to 0, -2 to 0, 0 to 2, 0 to -2))
            .distinct().filter { inside(it.first, it.second) }
        var winner = scan(offsets.first().first, offsets.first().second)
        if (!winner.reliable || winner.occupied < 2) {
            for ((dx, dy) in offsets.drop(1)) {
                val candidate = scan(dx, dy)
                if (better(candidate, winner)) winner = candidate
                if (winner.reliable) break
            }
        }
        if (winner.reliable && winner.occupied >= 2) cache?.preferred = winner.dx to winner.dy
        return winner
    }

    /** Pure search, testable without Android graphics. */
    internal fun searchOffsets(
        maxShift: Int,
        inside: (Int, Int) -> Boolean,
        evaluate: (Int, Int) -> Scan
    ): Scan {
        require(maxShift in 1..LIMIT_PX)
        var winner: Scan? = null
        val visited = HashSet<Pair<Int, Int>>()
        fun tryAt(dx: Int, dy: Int) {
            if (dx !in -maxShift..maxShift || dy !in -maxShift..maxShift ||
                !inside(dx, dy) || !visited.add(dx to dy)) return
            val scan = evaluate(dx, dy)
            if (winner == null || better(scan, requireNotNull(winner))) winner = scan
        }
        tryAt(0, 0)
        for (dy in -maxShift..maxShift step 2)
            for (dx in -maxShift..maxShift step 2) tryAt(dx, dy)
        val coarse = requireNotNull(winner)
        for (dy in coarse.dy - 1..coarse.dy + 1)
            for (dx in coarse.dx - 1..coarse.dx + 1) tryAt(dx, dy)
        // If no reliable candidate emerges, use a bounded exhaustive sweep.
        // This handles glyphs that are so sharp that every even-pixel coarse
        // sample misses an odd-pixel alignment. At most 9*9 total offsets.
        if (!requireNotNull(winner).reliable || requireNotNull(winner).occupied < 8) {
            for (dy in -maxShift..maxShift)
                for (dx in -maxShift..maxShift) tryAt(dx, dy)
        }
        return requireNotNull(winner)

    }
}

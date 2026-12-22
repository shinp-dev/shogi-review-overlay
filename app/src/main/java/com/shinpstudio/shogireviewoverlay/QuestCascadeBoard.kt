package com.shinpstudio.shogireviewoverlay

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln1p
import kotlin.math.max
import kotlin.math.round

/**
 * Quest board only. Classify occupancy, orientation and glyph only for changed cells.
 * Live verification compares the exact classifier input. Replay descriptors stay
 * anchored to the last classification so small changes cannot accumulate unseen.
 */
internal class QuestCascadeBoard(private val exactTiles: Boolean = false) {
    fun interface Classifier {
        fun logits(input: FloatArray, batch: Int): FloatArray
    }

    private val anchors = arrayOfNulls<FloatArray>(CELLS)
    private val tiles = arrayOfNulls<IntArray>(CELLS)
    private val labels = IntArray(CELLS)
    private var frames = 0

    fun reset() {
        anchors.fill(null)
        tiles.fill(null)
        labels.fill(0)
        frames = 0
    }

    private data class Changed(val index: Int, val color: FloatArray,
                               val descriptor: FloatArray? = null, val tile: IntArray? = null)

    fun read(source: V8ImageInput.Rgb, structure: Classifier, glyph: Classifier): IntArray {
        val all = frames % 20 == 0
        val changed = ArrayList<Changed>()
        val w = source.width / 9.0
        val h = source.height / 9.0
        for (cell in 0 until CELLS) {
            val x = cell % 9
            val y = cell / 9
            val left = round((x + .08) * w).toInt()
            val right = round((x + .92) * w).toInt()
            val top = round((y + .08) * h).toInt()
            val bottom = round((y + .92) * h).toInt()
            val tile = V8ImageInput.tile(source, left, top, right, bottom, SIZE)
            if (exactTiles) {
                // Compare every sampled input pixel. Motion labels and subtle changes
                // must not be hidden by the tolerant descriptor used in replay mode.
                if (all || !tile.contentEquals(tiles[cell])) {
                    changed.add(Changed(cell, color(tile), tile = tile))
                }
                continue
            }
            val color = color(tile)
            val descriptor = descriptor(color)
            val previous = anchors[cell]
            if (all || previous == null || distance(descriptor, previous) > .20f) {
                changed.add(Changed(cell, color, descriptor))
            }
        }
        if (changed.isNotEmpty()) {
            val input = FloatArray(changed.size * 3 * AREA)
            changed.forEachIndexed { idx, cell -> cell.color.copyInto(input, idx * 3 * AREA) }
            val layout = structure.logits(input, changed.size)
            require(layout.size == changed.size * 3)
            val occupied = ArrayList<Pair<Int, Boolean>>()
            for (i in changed.indices) {
                val j = i * 3
                val up = layout[j + 1]
                val down = layout[j + 2]
                // Compare P(up) + P(down) with P(empty), then decide the direction.
                val combined = max(up, down) + ln1p(exp(-abs(up - down)))
                if (combined > layout[j]) occupied += i to (down > up)
            }
            val selected = IntArray(changed.size)
            if (occupied.isNotEmpty()) {
                val textInput = FloatArray(occupied.size * 2 * AREA)
                occupied.forEachIndexed { j, (i, flip) ->
                    val c = changed[i].color
                    for (k in 0 until AREA) {
                        val p = if (flip) AREA - 1 - k else k
                        textInput[(j * 2) * AREA + k] = ((.46f - c[p]) * 3.2f).coerceIn(0f, 1f)
                        textInput[(j * 2 + 1) * AREA + k] = c[AREA + p]
                    }
                }
                val logits = glyph.logits(textInput, occupied.size)
                require(logits.size == occupied.size * 14)
                occupied.forEachIndexed { j, (i, flip) ->
                    val start = j * 14
                    var best = 0
                    for (k in 1 until 14) if (logits[start + k] > logits[start + best]) best = k
                    selected[i] = best + 1 + if (flip) 14 else 0
                }
            }
            // Publish atomically only after both model runs succeeded.
            changed.forEachIndexed { i, value ->
                anchors[value.index] = value.descriptor
                tiles[value.index] = value.tile
                labels[value.index] = selected[i]
            }
        }
        frames = (frames + 1) % 20
        return labels.copyOf()
    }

    companion object {
        private const val CELLS = 81
        private const val SIZE = 32
        private const val AREA = SIZE * SIZE
        private const val THUMB = 8
        private const val SMALL = THUMB * THUMB

        internal fun color(rgb: IntArray): FloatArray {
            require(rgb.size == AREA)
            val z = FloatArray(3 * AREA)
            for (i in rgb.indices) {
                val p = rgb[i]
                val r = (p shr 16 and 255) / 255f
                val g = (p shr 8 and 255) / 255f
                val b = (p and 255) / 255f
                z[i] = .30f * r + .59f * g + .11f * b
                z[AREA + i] = (2.3f * (r - g - .18f)).coerceIn(0f, 1f)
                z[2 * AREA + i] = r - b
            }
            return z
        }

        private data class Tap(val index: Int, val weight: Float)
        // Compose Gaussian sigma=1 (reflect boundary, truncate at four sigma)
        // and 4-pixel mean pooling into one separable sampling operation.
        private val taps = run {
            val kernel = DoubleArray(9) { exp(-.5 * (it - 4) * (it - 4)) }
            val norm = kernel.sum() * 4.0
            Array(THUMB) { low ->
                val w = DoubleArray(SIZE)
                for (y in low * 4 until low * 4 + 4) for (d in -4..4) {
                    val raw = y + d
                    val i = when { raw < 0 -> -1 - raw; raw >= SIZE -> 2 * SIZE - 1 - raw; else -> raw }
                    w[i] += kernel[d + 4] / norm
                }
                w.indices.filter { w[it] > 0 }.map { Tap(it, w[it].toFloat()) }.toTypedArray()
            }
        }

        internal fun descriptor(x: FloatArray): FloatArray {
            val horizontal = FloatArray(SIZE * THUMB)
            val out = FloatArray(3 * SMALL)
            for (c in 0..2) {
                for (y in 0 until SIZE) for (u in 0 until THUMB) {
                    val src = c * AREA + y * SIZE
                    var sum = 0f
                    for (tap in taps[u]) sum += x[src + tap.index] * tap.weight
                    horizontal[y * THUMB + u] = sum
                }
                for (v in 0 until THUMB) for (u in 0 until THUMB) {
                    var sum = 0f
                    for (tap in taps[v]) sum += horizontal[tap.index * THUMB + u] * tap.weight
                    out[c * SMALL + v * THUMB + u] = sum
                }
            }
            return out
        }

        internal fun distance(a: FloatArray, b: FloatArray): Float {
            var delta = 0f
            for (i in 0 until SMALL) delta = max(delta,
                .7f * abs(a[i] - b[i]) + .9f * abs(a[SMALL + i] - b[SMALL + i]) +
                    .5f * abs(a[SMALL * 2 + i] - b[SMALL * 2 + i]))
            return delta
        }
    }
}

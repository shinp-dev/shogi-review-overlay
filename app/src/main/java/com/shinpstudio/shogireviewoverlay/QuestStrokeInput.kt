package com.shinpstudio.shogireviewoverlay

import kotlin.math.exp
import kotlin.math.round

/** The Quest recovery model was trained on RGB plus local dark/red strokes. */
internal object QuestStrokeInput {
    private const val tile = 24
    private const val area = tile * tile
    private const val gaussianRadius = 20
    private val gaussian = FloatArray(2 * gaussianRadius + 1) { i ->
        val d = i - gaussianRadius
        exp(-d * d / 50.0).toFloat()
    }.let { a -> val sum = a.sum(); FloatArray(a.size) { a[it] / sum } }

    private val window = FloatArray(tile) { i ->
        val edge = kotlin.math.abs((i + .5f) / tile - .5f)
        (1f - (edge - .29f) / .12f).coerceIn(0f, 1f)
    }

    fun build(source: V8ImageInput.Rgb, rgb: FloatArray, cells: List<Int> = (0 until 81).toList()): FloatArray {
        require(rgb.size == 81 * 3 * area)
        require(cells.isNotEmpty() && cells.all { it in 0 until 81 })
        val ink = V8ImageInput.board(strokePixels(source), 160, cells)
        return FloatArray(cells.size * 5 * area).also { out ->
            for ((slot, cell) in cells.withIndex()) {
                val dst = slot * 5 * area
                val rgbStart = cell * 3 * area
                val inkStart = slot * 3 * area
                rgb.copyInto(out, dst, rgbStart, rgbStart + 3 * area)
                for (i in 0 until area) {
                    val gain = window[i / tile] * window[i % tile]
                    out[dst + 3 * area + i] = ink[inkStart + i] * gain
                    out[dst + 4 * area + i] = ink[inkStart + area + i] * gain
                }
            }
        }
    }

    internal fun strokePixels(rgb: V8ImageInput.Rgb): V8ImageInput.Rgb {
        val w = rgb.width
        val h = rgb.height
        val light = FloatArray(w * h)
        val red = FloatArray(w * h)
        for (i in light.indices) {
            val p = rgb.pixels[i]
            val r = (p shr 16 and 255) / 255f
            val g = (p shr 8 and 255) / 255f
            val b = (p and 255) / 255f
            light[i] = .25f * r + .6f * g + .15f * b
            red[i] = r - g
        }
        val rowMax = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val row = y * w
            var v = 0f
            for (xx in maxOf(0, x - 6)..minOf(w - 1, x + 6)) v = maxOf(v, light[row + xx])
            rowMax[row + x] = v
        }
        val redBlur = blur(red, w, h)
        val out = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            var v = 0f
            for (yy in maxOf(0, y - 6)..minOf(h - 1, y + 6)) v = maxOf(v, rowMax[yy * w + x])
            val dark = unit((v - light[i] - .04f) / .30f) * unit((.61f - light[i]) / .30f)
            val inkRed = unit((red[i] - redBlur[i] - .028f) / .25f) * unit((red[i] - .19f) / .32f)
            out[i] = (round(dark * 255f).toInt() shl 16) or (round(inkRed * 255f).toInt() shl 8)
        }
        return V8ImageInput.Rgb(w, h, out)
    }

    private fun unit(x: Float): Float = x.coerceIn(0f, 1f)

    private fun reflected(ix: Int, length: Int): Int {
        val period = 2 * length
        val p = ((ix % period) + period) % period
        return if (p < length) p else period - 1 - p
    }

    private fun blur(values: FloatArray, w: Int, h: Int): FloatArray {
        val n = gaussian.size
        val columns = IntArray(w * n) { i -> reflected(i / n + i % n - gaussianRadius, w) }
        val rows = IntArray(h * n) { i -> w * reflected(i / n + i % n - gaussianRadius, h) }
        val scratch = FloatArray(w * h)
        val out = FloatArray(w * h)
        // Match scipy gaussian_filter's vertical-then-horizontal order.
        for (y in 0 until h) for (k in 0 until n) {
            val row = y * w
            val source = rows[y * n + k]
            val weight = gaussian[k]
            for (x in 0 until w) scratch[row + x] += values[source + x] * weight
        }
        for (y in 0 until h) for (x in 0 until w) {
            val row = y * w
            val column = x * n
            var v = 0f
            for (k in 0 until n) v += scratch[row + columns[column + k]] * gaussian[k]
            out[row + x] = v
        }
        return out
    }
}

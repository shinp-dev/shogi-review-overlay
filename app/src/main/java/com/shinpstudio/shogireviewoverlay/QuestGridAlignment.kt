package com.shinpstudio.shogireviewoverlay

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Fit the eight interior rulings; the saved rectangle is only a search seed. */
internal object QuestGridAlignment {
    data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int)

    fun find(width: Int, height: Int, pixels: IntArray): Bounds? {
        if (width < 180 || height < 180 || pixels.size != width * height) return null
        val x = axis(width, height) { c, d -> pixels[d * width + c] ushr 8 and 255 } ?: return null
        val y = axis(height, width) { c, d -> pixels[c * width + d] ushr 8 and 255 } ?: return null
        return Bounds(x.first, y.first, x.second, y.second)
    }

    private inline fun axis(length: Int, depth: Int, sample: (Int, Int) -> Int): Pair<Int, Int>? {
        val pitch = length / 9.0
        val shoulder = max(2, (pitch * .034).roundToInt())
        val first = depth / 10
        val last = depth - first
        val spots = DoubleArray(8) { Double.NaN }
        for (i in 1..8) {
            val lo = max(shoulder, ((i - .16) * pitch).roundToInt())
            val hi = min(length - 1 - shoulder, ((i + .16) * pitch).roundToInt())
            if (lo > hi) continue
            val scores = DoubleArray(hi - lo + 1)
            for (c in lo..hi) {
                var sum = 0
                var n = 0
                for (d in first until last step 4) {
                    val border = min(sample(c - shoulder, d), sample(c + shoulder, d))
                    sum += (border - sample(c, d)).coerceIn(0, 100)
                    n++
                }
                scores[c - lo] = sum.toDouble() / n
            }
            val high = scores.maxOrNull() ?: continue
            if (high < 24.0) continue
            var pos = 0.0
            var weight = 0.0
            scores.forEachIndexed { j, v ->
                val w = max(0.0, v - .8 * high)
                weight += w
                pos += w * (j + lo)
            }
            if (weight > 0) spots[i - 1] = pos / weight
        }
        val tolerance = max(1.1, pitch * .013)
        var loss = Double.POSITIVE_INFINITY
        var offset = 0.0
        var step = 0.0
        for (i in 0..3) for (j in i + 4..7) {
            if (!spots[i].isFinite() || !spots[j].isFinite()) continue
            val slope = (spots[j] - spots[i]) / (j - i)
            if (abs(slope - pitch) > pitch * .04) continue
            val start = spots[i] - (i + 1) * slope
            var n = 0
            var e = 0.0
            for (k in spots.indices) {
                val residual = abs(start + (k + 1) * slope - spots[k])
                if (residual <= tolerance) {
                    n++
                    e += residual
                }
            }
            val score = e + 4 * tolerance * (8 - n)
            if (n >= 6 && score < loss) {
                loss = score
                offset = start
                step = slope
            }
        }
        if (!loss.isFinite()) return null
        var n = 0
        var sx = 0.0
        var sy = 0.0
        var sxx = 0.0
        var sxy = 0.0
        for (i in 1..8) {
            val y = spots[i - 1]
            if (!y.isFinite() || abs(y - offset - i * step) > tolerance) continue
            n++
            sx += i
            sy += y
            sxx += i * i
            sxy += i * y
        }
        val slope = (n * sxy - sx * sy) / (n * sxx - sx * sx)
        val start = (sy - slope * sx) / n
        val end = start + 9 * slope
        if (abs(start) > pitch * .16 || abs(end - length) > pitch * .16) return null
        return start.roundToInt() to end.roundToInt()
    }
}

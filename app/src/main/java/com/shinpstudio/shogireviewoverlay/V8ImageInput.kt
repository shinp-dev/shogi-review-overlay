package com.shinpstudio.shogireviewoverlay

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal object V8ImageInput {
    data class Rgb(val width: Int, val height: Int, val pixels: IntArray)

    private const val BOARD_TILE_SIZE = 640
    private const val BOARD_TILE_ORIGIN = 160
    // Keep the original 3:1 sampling grid with enough padding for its triangle filter.
    private const val BOARD_CANVAS_ORIGIN = 156
    private const val BOARD_PADDING = BOARD_TILE_ORIGIN - BOARD_CANVAS_ORIGIN
    private const val BOARD_CANVAS_SIZE = BOARD_TILE_SIZE + 2 * BOARD_PADDING
    private const val CELL_SIZE = 24
    private const val GRID_SIZE = 9 * CELL_SIZE

    fun board(source: Rgb, maxCropWidth: Int? = null, cells: List<Int> = (0 until 81).toList()): FloatArray {
        val reduced = if (maxCropWidth != null && source.width > maxCropWidth) {
            val height = (source.height.toDouble() * maxCropWidth / source.width).roundToInt()
            resize(source, maxCropWidth, height.coerceAtLeast(1))
        } else {
            source
        }
        val crop = fit(reduced, BOARD_TILE_SIZE, BOARD_TILE_SIZE)
        val left = BOARD_PADDING + (BOARD_TILE_SIZE - crop.width) / 2
        val top = BOARD_PADDING + (BOARD_TILE_SIZE - crop.height) / 2
        val canvas = IntArray(BOARD_CANVAS_SIZE * BOARD_CANVAS_SIZE) { 0x727272 }
        for (y in 0 until crop.height) {
            crop.pixels.copyInto(canvas, (top + y) * BOARD_CANVAS_SIZE + left, y * crop.width, (y + 1) * crop.width)
        }
        val size = BOARD_CANVAS_SIZE / 3
        val raster = resize(Rgb(BOARD_CANVAS_SIZE, BOARD_CANVAS_SIZE, canvas), size, size)
        val columns = boardAxis(left, crop.width)
        val rows = boardAxis(top, crop.height)
        val out = FloatArray(cells.size * 3 * CELL_SIZE * CELL_SIZE)
        for ((slot, cell) in cells.withIndex()) {
            for (y in 0 until CELL_SIZE) for (x in 0 until CELL_SIZE) {
                val (xx, fx) = columns[cell % 9 * CELL_SIZE + x]
                val (yy, fy) = rows[cell / 9 * CELL_SIZE + y]
                val offset = yy * size + xx
                for (c in 0..2) {
                    val upper = channel(raster.pixels[offset], c) * (1 - fx) + channel(raster.pixels[offset + 1], c) * fx
                    val lower = channel(raster.pixels[offset + size], c) * (1 - fx) + channel(raster.pixels[offset + size + 1], c) * fx
                    out[((slot * 3 + c) * CELL_SIZE + y) * CELL_SIZE + x] = upper * (1 - fy) + lower * fy
                }
            }
        }
        return out
    }

    private data class GridSample(val offset: Int, val fraction: Float)

    private fun boardAxis(start: Int, length: Int): List<GridSample> = List(GRID_SIZE) { pixel ->
        // Use the original coordinates for align_corners=false, then shift into the smaller canvas.
        val coord = (BOARD_CANVAS_ORIGIN + start + (pixel + .5f) * length / GRID_SIZE) / 3f - .5f
        val base = floor(coord).toInt()
        GridSample(base - BOARD_CANVAS_ORIGIN / 3, coord - base)
    }

    /** Crop and antialias a single board square without allocating a Bitmap. */
    fun tile(source: Rgb, left: Int, top: Int, right: Int, bottom: Int, size: Int): IntArray {
        require(left >= 0 && top >= 0 && right <= source.width && bottom <= source.height &&
            right > left && bottom > top && size > 0)
        val columns = filterAxis(right - left, size)
        val rows = filterAxis(bottom - top, size)
        val tmp = IntArray(size * (bottom - top))
        for (y in top until bottom) for (x in 0 until size) {
            tmp[(y - top) * size + x] = blend(source.pixels, y * source.width + left, 1, columns[x])
        }
        return IntArray(size * size) { i -> blend(tmp, i % size, size, rows[i / size]) }
    }

    fun fitHand(source: Rgb): Rgb = fit(source, 944, 144)

    fun hands(strips: List<Rgb>, width: Int, height: Int): FloatArray {
        val area = width * height
        val out = FloatArray(strips.size * 3 * area)
        for ((index, strip) in strips.withIndex()) {
            val raster = resize(strip, width, height)
            for (c in 0..2) for (pixel in raster.pixels.indices) {
                out[(index * 3 + c) * area + pixel] = channel(raster.pixels[pixel], c)
            }
        }
        return out
    }

    private fun channel(pixel: Int, index: Int) = ((pixel shr (16 - 8 * index)) and 255) / 255f

    private fun fit(source: Rgb, width: Int, height: Int): Rgb {
        val scale = min(width.toDouble() / source.width, height.toDouble() / source.height)
        val fittedWidth = (source.width * scale).roundToInt().coerceIn(1, width)
        val fittedHeight = (source.height * scale).roundToInt().coerceIn(1, height)
        return resize(source, fittedWidth, fittedHeight)
    }

    private data class FilterSample(val start: Int, val weights: FloatArray)

    // Immutable geometry only. Cells often have the same size, including across
    // manual presses. No image data, labels or recognition results enter this cache.
    private val axes = object : LinkedHashMap<Long, List<FilterSample>>(32, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, List<FilterSample>>) = size > 32
    }

    @Synchronized
    private fun filterAxis(sourceSize: Int, targetSize: Int): List<FilterSample> {
        val key = (sourceSize.toLong() shl 32) or targetSize.toLong()
        return axes.getOrPut(key) { buildAxis(sourceSize, targetSize) }
    }

    private fun buildAxis(sourceSize: Int, targetSize: Int): List<FilterSample> = List(targetSize) { index ->
        val scale = sourceSize.toDouble() / targetSize
        val radius = max(1.0, scale)
        val center = (index + .5) * scale - .5
        val first = max(0, ceil(center - radius).toInt())
        val last = min(sourceSize - 1, floor(center + radius).toInt())
        val weights = FloatArray(last - first + 1) { max(0.0, 1 - abs(first + it - center) / radius).toFloat() }
        val sum = weights.sum()
        for (i in weights.indices) weights[i] /= sum
        FilterSample(first, weights)
    }

    private fun blend(pixels: IntArray, offset: Int, stride: Int, sample: FilterSample): Int {
        var r = 0f
        var g = 0f
        var b = 0f
        var index = offset + sample.start * stride
        for (weight in sample.weights) {
            val pixel = pixels[index]
            r += ((pixel shr 16) and 255) * weight
            g += ((pixel shr 8) and 255) * weight
            b += (pixel and 255) * weight
            index += stride
        }
        return (r.roundToInt().coerceIn(0, 255) shl 16) or
            (g.roundToInt().coerceIn(0, 255) shl 8) or b.roundToInt().coerceIn(0, 255)
    }

    /** Separable bilinear filter with antialiasing on downsampling. */
    private fun resize(source: Rgb, width: Int, height: Int): Rgb {
        if (source.width == width && source.height == height) return source
        val columns = filterAxis(source.width, width)
        val rows = filterAxis(source.height, height)
        val tmp = IntArray(width * source.height)
        val out = IntArray(width * height)
        for (y in 0 until source.height) for (x in 0 until width) {
            tmp[y * width + x] = blend(source.pixels, y * source.width, 1, columns[x])
        }
        for (y in 0 until height) for (x in 0 until width) {
            out[y * width + x] = blend(tmp, x, width, rows[y])
        }
        return Rgb(width, height, out)
    }
}

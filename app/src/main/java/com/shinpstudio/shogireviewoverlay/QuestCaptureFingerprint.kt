package com.shinpstudio.shogireviewoverlay

import android.graphics.Bitmap
import android.graphics.Rect
import android.media.Image
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.roundToInt

/** No screenshot copy or storage: hash only the usable crop rows, excluding row padding. */
internal object QuestCaptureFingerprint {
    // Bitmap sources can differ in alpha and row padding. Preserve exact RGB for
    // the pre-gesture check and for stability comparisons within one source.
    fun bitmap(bitmap: Bitmap, areas: List<Rect>): String? {
        if (areas.isEmpty() || areas.any { it.isEmpty || !Rect(0, 0, bitmap.width, bitmap.height).contains(it) }) return null
        val dig = MessageDigest.getInstance("SHA-256")
        val row = IntArray(areas.maxOf { it.width() })
        val bytes = ByteBuffer.allocate(row.size * 4)
        val pixels = bytes.asIntBuffer()
        for (area in areas) for (y in area.top until area.bottom) {
            bitmap.getPixels(row, 0, area.width(), area.left, y, area.width(), 1)
            for (x in 0 until area.width()) row[x] = row[x] and 0xffffff
            pixels.clear()
            pixels.put(row, 0, area.width())
            dig.update(bytes.array(), 0, area.width() * 4)
        }
        return dig.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    data class Region(val l: Int, val t: Int, val r: Int, val b: Int)

    fun regions(image: Image, vararg areas: BoardRect): String? {
        val plane = image.planes.firstOrNull() ?: return null
        val crops = areas.map { area ->
            Region((area.left * image.width).roundToInt(), (area.top * image.height).roundToInt(),
                ((area.left + area.width) * image.width).roundToInt(),
                ((area.top + area.height) * image.height).roundToInt())
        }
        return rgba(plane.buffer, image.width, image.height, plane.rowStride, plane.pixelStride, crops)
    }

    // The normal Quest reader can revisit neighbouring pixels during grid/cell
    // correction. This guard never reuses a key from a smaller nominal crop.
    fun paddedBoard(board: BoardRect, width: Int, height: Int): BoardRect {
        val marginX = (board.width * .02f).coerceAtLeast(8f / width)
        val marginY = (board.height * .02f).coerceAtLeast(8f / height)
        val left = (board.left - marginX).coerceAtLeast(0f)
        val top = (board.top - marginY).coerceAtLeast(0f)
        val right = (board.left + board.width + marginX).coerceAtMost(1f)
        val bottom = (board.top + board.height + marginY).coerceAtMost(1f)
        return BoardRect(left, top, right - left, bottom - top)
    }

    fun rgba(source: ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int,
             areas: List<Region>): String? {
        if (width <= 0 || height <= 0 || pixelStride != 4 || rowStride < width.toLong() * 4 || areas.isEmpty())
            return null
        val buffer = source.duplicate()
        val origin = buffer.position()
        val limit = buffer.limit()
        val digest = MessageDigest.getInstance("SHA-256")
        val header = ByteBuffer.allocate(16)
        for ((l,t,r,b) in areas) {
            if (l < 0 || r > width || t < 0 || b > height || l >= r || t >= b) return null
            if (origin.toLong() + (b - 1).toLong() * rowStride + r * 4L > limit.toLong()) return null
            header.clear()
            header.putInt(l).putInt(t).putInt(r).putInt(b)
            digest.update(header.array())
            for (y in t until b) {
                val row = origin + y * rowStride
                buffer.limit(limit)
                buffer.position(row + l * 4).limit(row + r * 4)
                digest.update(buffer)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}

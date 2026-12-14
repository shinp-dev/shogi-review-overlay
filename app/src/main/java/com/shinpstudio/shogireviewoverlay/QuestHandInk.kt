package com.shinpstudio.shogireviewoverlay

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/** Fixed-slot plate locator and the preprocessor of the Quest-only seven-kind network. */
internal object QuestHandInk {
    const val SIZE = 32
    const val AREA = SIZE * SIZE
    const val KINDS = "PLNSGBR"

    data class Box(val l: Int, val t: Int, val r: Int, val b: Int) {
        val w get() = r - l
        val h get() = b - t
    }
    data class Plate(val bounds: Box, val pixels: IntArray, val upsideDown: Boolean, val slotIndex: Int = -1)

    private fun gold(p: Int): Boolean {
        val r = p shr 16 and 255
        val g = p shr 8 and 255
        val b = p and 255
        val badge = r >= 145 && r - g >= 78 && r - b >= 65 && g <= 125 && b <= 140
        return !badge && r > 130 && g > 70 && b < 180 && r * 100 > g * 116 && g * 100 > b * 112
    }

    /** `rgb` pixels are local to `tray`; all boxes use screenshot coordinates. */
    fun plates(
        rgb: V8ImageInput.Rgb, tray: Box, board: Box, top: Boolean,
        shiftX: Double = 0.0, shiftY: Double = 0.0,
    ): List<Plate> {
        val w = board.w / 9.0
        val h = board.h / 9.0
        val row = (if (top) board.t - 1.17 * h else board.b + .07 * h) + shiftY * h
        return (0..6).mapNotNull { col ->
            val center = board.l + (col + (if (top) 2 else 0) + .5 + shiftX) * w
            val slot = Box(round(center-.46*w).toInt(),round(row-.05*h).toInt(),
                round(center+.46*w).toInt(),round(row+1.15*h).toInt())
            plate(rgb,tray,slot,top)?.copy(slotIndex = col)
        }
    }

    private fun medianSorted(a: IntArray, at: Double): Double {
        val p = at * (a.size - 1)
        val lo = floor(p).toInt()
        return a[lo] + (a[min(a.lastIndex,lo+1)]-a[lo]) * (p-lo)
    }

    private fun plate(rgb: V8ImageInput.Rgb, tray: Box, slot: Box, top: Boolean): Plate? {
        val ww = slot.w
        val hh = slot.h
        if (ww < 12 || hh < 16) return null
        val rows = IntArray(hh)
        val left = IntArray(hh) { ww }
        val right = IntArray(hh) { -1 }
        val cx0 = round(.18*ww).toInt()
        val cx1 = round(.82*ww).toInt()
        val cy0 = round(.23*hh).toInt()
        val cy1 = round(.80*hh).toInt()
        var centerGold = 0
        for (sy in max(slot.t,tray.t) until min(slot.b,tray.b)) {
            val y = sy - slot.t
            val row = (sy-tray.t)*rgb.width
            for (sx in max(slot.l,tray.l) until min(slot.r,tray.r)) {
                if (!gold(rgb.pixels[row + sx-tray.l])) continue
                val x = sx - slot.l
                rows[y]++
                left[y] = min(left[y],x)
                right[y] = max(right[y],x)
                if (y in cy0 until cy1 && x in cx0 until cx1) centerGold++
            }
        }
        if (centerGold < .32*(cx1-cx0)*(cy1-cy0)) return null
        val occupiedRows = rows.indices.filter { rows[it] >= .25*ww }
        // A label or clipped frame edge can interrupt a few wide rows. Keep the
        // center-gold and total-span gates instead of requiring 40% solid rows.
        if (occupiedRows.isEmpty() || occupiedRows.size < .36*hh) return null
        val typical = medianSorted(occupiedRows.map { rows[it] }.sorted().toIntArray(),.60)
        val widest = occupiedRows.filter { rows[it] >= typical }
        val x0 = medianSorted(widest.map { left[it] }.sorted().toIntArray(),.5)
        val x1 = medianSorted(widest.map { right[it] }.sorted().toIntArray(),.5)
        val y0 = occupiedRows.first()
        val y1 = occupiedRows.last()
        if (x1-x0 < .40*ww || y1-y0 < .38*hh) return null
        val dx = (x1-x0+1)*.08
        val dy = (y1-y0+1)*.08
        val core = Box(round(slot.l+x0).toInt(),slot.t+y0,round(slot.l+x1+1).toInt(),slot.t+y1+1)
        val wanted = Box(round(slot.l+x0-dx).toInt(),round(slot.t+y0-dy).toInt(),
            round(slot.l+x1+1+dx).toInt(),round(slot.t+y1+1+dy).toInt())
        val safe = Box(max(wanted.l,tray.l),max(wanted.t,tray.t),min(wanted.r,tray.r),min(wanted.b,tray.b))
        // Use the user's existing hand frame. Do not expand around a failed match.
        if (safe.w < 12 || safe.h < 16 || safe.w < .85*wanted.w || safe.h < .85*wanted.h) return null
        val tile = V8ImageInput.tile(rgb,safe.l-tray.l,safe.t-tray.t,safe.r-tray.l,safe.b-tray.t,SIZE)
        return Plate(core,tile,top)
    }

    fun tensor(plates: List<Plate>): FloatArray {
        val out = FloatArray(plates.size*2*AREA)
        for ((id,plate) in plates.withIndex()) {
            val color = QuestCascadeBoard.color(if (plate.upsideDown) plate.pixels.reversedArray() else plate.pixels)
            val hm = FloatArray(AREA)
            for (y in 0 until SIZE) for (x in 0 until SIZE) {
                var hi = 0f
                for (xx in max(0,x-3)..min(SIZE-1,x+3)) hi = max(hi,color[y*SIZE+xx])
                hm[y*SIZE+x] = hi
            }
            for (y in 0 until SIZE) for (x in 0 until SIZE) {
                val j = y*SIZE+x
                var loc = 0f
                for (yy in max(0,y-3)..min(SIZE-1,y+3)) loc = max(loc,hm[yy*SIZE+x])
                loc -= color[j]
                val red = color[AREA+j]
                val window = ((widths[y]-kotlin.math.abs(x-15.5f)+1.5f)/3f).coerceIn(0f,1f) *
                    (min(y-1,30-y)/3f).coerceIn(0f,1f)
                val ink = ((.59f-color[j])/.32f).coerceIn(0f,1f)*((loc-.03f)/.26f).coerceIn(0f,1f) *
                    (1f-red*2.2f).coerceIn(0f,1f)
                val center = ((.57f-color[j])/.4f).coerceIn(0f,1f)*(1f-red*2f).coerceIn(0f,1f)
                out[id*2*AREA+j] = ink*window
                out[(id*2+1)*AREA+j] = center*window
            }
        }
        return out
    }

    private val widths = FloatArray(SIZE) { y ->
        val knots = intArrayOf(0,3,9,15,27,31)
        val vals = floatArrayOf(5f,8f,12f,12.5f,13.5f,12f)
        val j = (1..knots.lastIndex).first { knots[it]>=y }
        vals[j-1] + (vals[j]-vals[j-1])*(y-knots[j-1])/(knots[j]-knots[j-1])
    }
}

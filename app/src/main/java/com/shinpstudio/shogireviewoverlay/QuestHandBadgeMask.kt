package com.shinpstudio.shogireviewoverlay

/** Only used for a duplicate-kind retry. The number model always keeps the original pixels. */
internal object QuestHandBadgeMask {
    /** Returns null when a reliable local mask cannot be made. */
    fun erase(source: V8ImageInput.Rgb, nearBadge: (x: Int, y: Int) -> Boolean): V8ImageInput.Rgb? {
        val w = source.width
        val h = source.height
        val src = source.pixels
        val wipe = BooleanArray(src.size)
        var count = 0
        fun mark(i: Int) {
            if (!wipe[i]) { wipe[i] = true; count++ }
        }
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            val p = src[i]
            val r = p shr 16 and 255
            val g = p shr 8 and 255
            val b = p and 255
            if (r < 145 || r - g < 79 || r - b < 65 || g > 125 || b > 140 || !nearBadge(x,y)) continue
            mark(i)
            // Include the immediate antialiased edge; do not erase the entire
            // digit rectangle or the neighboring piece's black writing.
            if (x > 0) mark(i - 1)
            if (x + 1 < w) mark(i + 1)
            if (y > 0) mark(i - w)
            if (y + 1 < h) mark(i + w)
        }
        if (count < 4 || count > src.size / 20) return null
        val out = src.copyOf()
        // Fill from the closest unmasked original pixel to preserve both the
        // tray background and the gold outline; keep the work tightly bounded.
        for (i in wipe.indices) {
            if (!wipe[i]) continue
            val x = i % w
            val y = i / w
            var nearest = -1
            var distance = 12 * 12 + 1
            for (yy in maxOf(0,y - 12)..minOf(h - 1,y + 12)) {
                for (xx in maxOf(0,x - 12)..minOf(w - 1,x + 12)) {
                    val ci = yy * w + xx
                    if (wipe[ci]) continue
                    val dx = xx - x
                    val dy = yy - y
                    val d = dx * dx + dy * dy
                    if (d < distance) { nearest = ci; distance = d }
                }
            }
            if (nearest < 0) return null
            out[i] = src[nearest]
        }
        return V8ImageInput.Rgb(w,h,out)
    }
}

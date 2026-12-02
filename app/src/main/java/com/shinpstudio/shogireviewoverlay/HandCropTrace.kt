package com.shinpstudio.shogireviewoverlay

/** Full-display capture pixel coordinates, not overlay-local coordinates. */
data class HandCropBox(
    val left: Int, val top: Int, val right: Int, val bottom: Int,
    val kind: String, val label: String = ""
) {
    fun encode(): String = "$left|$top|$right|$bottom|$kind|$label"
    companion object {
        fun decode(raw: String): HandCropBox? {
            val p = raw.split('|', limit = 6)
            if (p.size != 6) return null
            return HandCropBox(
                p[0].toIntOrNull() ?: return null, p[1].toIntOrNull() ?: return null,
                p[2].toIntOrNull() ?: return null, p[3].toIntOrNull() ?: return null,
                p[4], p[5]
            ).takeIf { it.right > it.left && it.bottom > it.top }
        }
    }
}

internal class HandCropTrace {
    val boxes = mutableListOf<HandCropBox>()
    fun add(left: Int, top: Int, right: Int, bottom: Int, kind: String, label: String = "") {
        if (right > left && bottom > top)
            boxes += HandCropBox(left, top, right, bottom, kind, label)
    }
    fun tray(slots: List<HandCropBox>) {
        if (slots.isEmpty()) return
        add(slots.minOf { it.left }, slots.minOf { it.top },
            slots.maxOf { it.right }, slots.maxOf { it.bottom }, "tray")
        boxes.addAll(slots)
    }
}

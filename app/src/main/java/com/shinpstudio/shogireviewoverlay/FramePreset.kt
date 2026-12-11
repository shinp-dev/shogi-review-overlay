package com.shinpstudio.shogireviewoverlay

/** A named snapshot; live calibration and transient alignment stay separate. */
internal data class FramePreset(
    val name: String,
    val board: BoardRect,
    val upper: BoardRect,
    val lower: BoardRect
) {
    fun encode(): String =
        (listOf(name) + listOf(board, upper, lower).flatMap {
            listOf(it.left, it.top, it.width, it.height).map(Float::toString)
        }).joinToString("\t")

    companion object {
        const val MAX_COUNT = 12
        const val MAX_NAME_LENGTH = 24

        fun validName(name: String): Boolean =
            name.isNotBlank() && name.length <= MAX_NAME_LENGTH && name.none { it.isISOControl() }

        fun decode(raw: String): FramePreset? {
            val pieces = raw.split('\t')
            if (pieces.size != 13 || !validName(pieces[0])) return null
            val coords = pieces.drop(1).map { it.toFloatOrNull() ?: return null }
            if (coords.any { !it.isFinite() || it < 0f || it > 1f }) return null
            val frames = coords.chunked(4).map { (x, y, w, h) ->
                if (w <= 0f || h <= 0f || x + w > 1.000001f || y + h > 1.000001f) return null
                BoardRect(x, y, w, h)
            }
            return FramePreset(pieces[0], frames[0], frames[1], frames[2])
        }
    }
}

package com.shinpstudio.shogireviewoverlay

import android.content.Context
import android.graphics.RectF

data class BoardRect(val left: Float, val top: Float, val width: Float, val height: Float) {
    fun pixels(screenWidth: Int, screenHeight: Int): RectF =
        RectF(
            left * screenWidth, top * screenHeight,
            (left + width) * screenWidth, (top + height) * screenHeight
        )

    companion object {
        /**
         * Saved calibration is normalized to the overlay View, not to the
         * full display. Convert its actual screen-space viewport to the
         * normalized coordinates of the full-display MediaProjection frame.
         * System-bar/cutout insets can make those two rectangles different.
         */
        internal fun fromViewport(
            board: BoardRect, viewX: Int, viewY: Int, viewWidth: Int, viewHeight: Int,
            screenWidth: Int, screenHeight: Int
        ): BoardRect {
            require(viewWidth > 0 && viewHeight > 0 && screenWidth > 0 && screenHeight > 0)
            return BoardRect(
                (viewX + board.left * viewWidth) / screenWidth,
                (viewY + board.top * viewHeight) / screenHeight,
                board.width * viewWidth / screenWidth,
                board.height * viewHeight / screenHeight
            )
        }

        fun fromPixels(rect: RectF, screenWidth: Int, screenHeight: Int): BoardRect =
            BoardRect(
                rect.left / screenWidth, rect.top / screenHeight,
                rect.width() / screenWidth, rect.height() / screenHeight
            )
    }
}

enum class ReviewTarget(val storageValue: String) {
    SHOGI_WARS("wars"),
    SHOGI_QUEST("quest")
}

/** Quest defaults in normalized overlay-viewport coordinates (portrait). */
internal object QuestReviewFrameDefaults {
    val board = BoardRect(0.008333334f, 0.1837069f, 0.98010695f, 0.49219513f)
    val upper = BoardRect(0.24044077f, 0.124692425f, 0.74983704f, 0.049477834f)
    val lower = BoardRect(0.023148147f, 0.6839268f, 0.73376983f, 0.05330419f)

    fun initialHand(board: BoardRect, upperSide: Boolean): BoardRect? =
        if (board != this.board) null else if (upperSide) upper else lower
}

object OverlaySettings {
    private const val PREFS = "shogi_overlay"

    fun preferences(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun target(context: Context): ReviewTarget =
        if (preferences(context).getString("review_target", "wars") == "quest")
            ReviewTarget.SHOGI_QUEST else ReviewTarget.SHOGI_WARS

    fun setTarget(context: Context, selected: ReviewTarget) {
        preferences(context).edit()
            .putString("review_target", selected.storageValue)
            .remove("last_auto_sfen")
            .remove("last_auto_status")
            .apply()
    }

    // Keep the existing Wars preference keys unchanged for existing installs.
    // Quest uses separate calibration and auto-alignment values.
    private fun key(target: ReviewTarget, name: String): String =
        if (target == ReviewTarget.SHOGI_QUEST) "quest_" + name else name

    fun board(context: Context): BoardRect {
        val p = preferences(context)
        val t = target(context)
        val default = if (t == ReviewTarget.SHOGI_QUEST)
            QuestReviewFrameDefaults.board
        else
            BoardRect(0.02f, 0.285f, 0.96f, 0.475f)
        return BoardRect(
            p.getFloat(key(t, "board_left"), default.left),
            p.getFloat(key(t, "board_top"), default.top),
            p.getFloat(key(t, "board_width"), default.width),
            p.getFloat(key(t, "board_height"), default.height)
        )
    }
    fun useV8(context: Context): Boolean = preferences(context).getBoolean("recognition_v8", true)

    fun handFrame(context: Context, upper: Boolean): BoardRect {
        val p = preferences(context)
        val t = target(context)
        val prefix = if (upper) "hand_upper_" else "hand_lower_"
        val board = board(context)
        val room = if (upper) board.top else 1f - board.top - board.height
        val h = (board.height * .18f).coerceAtMost(room.coerceAtLeast(.015f))
        val relative = BoardRect(board.left, if (upper) (board.top-h).coerceAtLeast(0f) else (board.top+board.height).coerceAtMost(1f-h), board.width, h)
        // For an existing custom board without saved hand frames, keep the
        // relative fallback instead of putting a fixed tray over its board.
        val default = if (t == ReviewTarget.SHOGI_QUEST)
            QuestReviewFrameDefaults.initialHand(board, upper) ?: relative
        else relative
        return BoardRect(p.getFloat(key(t,prefix+"left"),default.left),p.getFloat(key(t,prefix+"top"),default.top),p.getFloat(key(t,prefix+"width"),default.width),p.getFloat(key(t,prefix+"height"),default.height))
    }
    fun saveHandFrames(context: Context, upper: BoardRect, lower: BoardRect) {
        val t=target(context); val edit=preferences(context).edit()
        for ((name,box) in listOf("hand_upper_" to upper,"hand_lower_" to lower)) {
            edit.putFloat(key(t,name+"left"),box.left).putFloat(key(t,name+"top"),box.top)
                .putFloat(key(t,name+"width"),box.width).putFloat(key(t,name+"height"),box.height)
        }
        edit.apply()
    }
    fun saveBoard(context: Context, board: BoardRect) {
        val t = target(context)
        preferences(context).edit()
            .putFloat(key(t, "board_left"), board.left)
            .putFloat(key(t, "board_top"), board.top)
            .putFloat(key(t, "board_width"), board.width)
            .putFloat(key(t, "board_height"), board.height)
            .putInt(key(t, "alignment_dx"), 0)
            .putInt(key(t, "alignment_dy"), 0)
            .apply()
    }
    /**
     * Keep the saved calibration untouched, so automatic correction does not
     * accumulate across repeated screenshots.
     */
    fun displayBoard(context: Context, screenWidth: Int, screenHeight: Int): RectF =
        board(context).pixels(screenWidth, screenHeight).apply {
            offset(
                preferences(context).getInt(key(target(context), "alignment_dx"), 0).toFloat(),
                preferences(context).getInt(key(target(context), "alignment_dy"), 0).toFloat()
            )
        }

    fun saveAlignment(context: Context, dx: Int, dy: Int) {
        val t = target(context)
        preferences(context).edit()
            .putInt(key(t, "alignment_dx"), dx)
            .putInt(key(t, "alignment_dy"), dy)
            .apply()
    }

    private fun presetKey(target: ReviewTarget) = key(target, "frame_presets_v1")

    internal fun framePresets(context: Context): List<FramePreset> {
        val target = target(context)
        return preferences(context).getStringSet(presetKey(target), emptySet()).orEmpty()
            .mapNotNull(FramePreset::decode).sortedBy { it.name }
    }

    internal fun currentFrames(context: Context, name: String): FramePreset =
        FramePreset(name, board(context), handFrame(context, true), handFrame(context, false))

    internal fun storeFramePresets(context: Context, presets: List<FramePreset>) {
        preferences(context).edit()
            .putStringSet(presetKey(target(context)), presets.map { it.encode() }.toSet())
            .apply()
    }

    internal fun applyFramePreset(context: Context, preset: FramePreset) {
        val target = target(context)
        val edit = preferences(context).edit()
        for ((prefix, box) in listOf(
            "board_" to preset.board, "hand_upper_" to preset.upper, "hand_lower_" to preset.lower
        )) {
            edit.putFloat(key(target, prefix + "left"), box.left)
                .putFloat(key(target, prefix + "top"), box.top)
                .putFloat(key(target, prefix + "width"), box.width)
                .putFloat(key(target, prefix + "height"), box.height)
        }
        edit.putInt(key(target, "alignment_dx"), 0)
            .putInt(key(target, "alignment_dy"), 0)
            .remove("last_auto_sfen")
            .remove("last_auto_status")
            .apply()
    }

    fun threads(context: Context): Int =
        UsiEngineOptions.threads(preferences(context).getInt("engine_threads", 1))
    fun hashMb(context: Context): Int =
        UsiEngineOptions.hashMb(preferences(context).getInt("engine_hash_mb", 16))

    fun count(context: Context): Int =
        preferences(context).getInt("count", 3).coerceIn(1, 3)
    fun fontSp(context: Context): Int =
        preferences(context).getInt("font_sp", 14).coerceIn(10, 24)
    fun showArrows(context: Context): Boolean =
        preferences(context).getBoolean("arrows", true)
    fun showPanel(context: Context): Boolean =
        preferences(context).getBoolean("panel", true)
    fun sfen(context: Context): String =
        preferences(context).getString("sfen", Sfen.INITIAL) ?: Sfen.INITIAL
}

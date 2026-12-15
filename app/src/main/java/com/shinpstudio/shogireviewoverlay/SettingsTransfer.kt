package com.shinpstudio.shogireviewoverlay

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Transfer only user-visible preferences. Never copy cached positions or diagnostics. */
internal object SettingsTransfer {
    private const val APP = "com.shinpstudio.shogireviewoverlay"
    internal const val MAX_CHARS = 65536
    private val toggles = setOf("arrows", "panel", "recognition_v8", "lab_quick_300", "review_11mini_enabled")
    private val ranges = mapOf("think_ms" to 400..3000, "count" to 1..3,
        "font_sp" to 10..24, "crop_margin_pct" to 6..12)
    private val frames = listOf("", "quest_").flatMap { prefix ->
        listOf("board_", "hand_upper_", "hand_lower_").map { prefix + it }
    }.map { prefix -> listOf("left", "top", "width", "height").map { prefix + it } }
    private val coords = frames.flatten().toSet()
    private val presets = setOf("frame_presets_v1", "quest_frame_presets_v1")
    private val keys = toggles + ranges.keys + coords + presets +
        setOf("review_target", "sfen", "engine_threads", "engine_hash_mb")

    fun encode(values: Map<String, *>): String {
        val payload = JSONObject()
        for (key in keys.sorted()) {
            val value = values[key] ?: continue
            payload.put(key, if (value is Set<*>) JSONArray(value.map { it.toString() }.sorted()) else value)
        }
        return JSONObject().put("app", APP).put("version", 1).put("settings", payload).toString()
    }

    fun decode(raw: String): Map<String, Any> {
        require(raw.length in 1..MAX_CHARS)
        try {
            val tokener = JSONTokener(raw)
            val root = tokener.nextValue() as? JSONObject ?: error("Not an object")
            require(tokener.nextClean() == '\u0000')
            require(root.get("app") == APP && root.get("version") == 1)
            val payload = root.getJSONObject("settings")
            val result = linkedMapOf<String, Any>()
            for (key in payload.keys()) {
                val value = payload.get(key)
                result[key] = when (key) {
                    in toggles -> value as? Boolean ?: error("Invalid switch")
                    in coords -> (value as? Number)?.toFloat()
                        ?.also { require(it.isFinite() && it in 0f..1f) } ?: error("Invalid coordinate")
                    in ranges -> (value as? Int)?.also { require(it in ranges.getValue(key)) }
                        ?: error("Invalid number")
                    "engine_threads" -> (value as? Int)?.also { require(it in UsiEngineOptions.threadChoices) }
                        ?: error("Invalid threads")
                    "engine_hash_mb" -> (value as? Int)?.also { require(it in UsiEngineOptions.hashChoices) }
                        ?: error("Invalid hash")
                    "review_target" -> (value as? String)
                        ?.also { require(ReviewTarget.values().any { target -> target.storageValue == it }) }
                        ?: error("Invalid target")
                    "sfen" -> (value as? String)?.also { require(it.length in 1..512 && it.none(Char::isISOControl)) }
                        ?: error("Invalid SFEN")
                    in presets -> {
                        val array = value as? JSONArray ?: error("Invalid presets")
                        require(array.length() <= FramePreset.MAX_COUNT)
                        val encoded = (0 until array.length()).map { index -> array.get(index) as? String ?: error("Invalid preset") }
                        val decoded = encoded.map { FramePreset.decode(it) ?: error("Invalid frame") }
                        require(decoded.map { it.name }.toSet().size == decoded.size)
                        encoded.toSet()
                    }
                    else -> error("Unrecognized settings key")
                }
            }
            for (frame in frames) {
                if (frame.none { it in result }) continue
                val (x, y, w, h) = frame.map { result[it] as? Float ?: error("Incomplete frame") }
                require(w > 0 && h > 0 && x + w <= 1.000001f && y + h <= 1.000001f)
            }
            return result
        } catch (ex: Exception) {
            throw IllegalArgumentException("Invalid settings backup", ex)
        }
    }

    fun restore(prefs: SharedPreferences, values: Map<String, Any>) {
        val editor = prefs.edit()
        for (key in keys) editor.remove(key)
        for ((key, value) in values) {
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
            }
        }
        for (key in listOf("alignment_dx", "alignment_dy", "quest_alignment_dx", "quest_alignment_dy",
            "last_auto_sfen", "last_auto_status")) editor.remove(key)
        editor.apply()
    }
}

package com.shinpstudio.shogireviewoverlay

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class QuestSettingsMigrationTest {
    @Suppress("UNCHECKED_CAST")
    private fun <T> proxy(type: Class<T>, block: (String, Array<out Any?>?) -> Any?): T =
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, name, args ->
            block(name.name, args)
        } as T

    private fun prefs(state: MutableMap<String, Any?>): SharedPreferences =
        proxy(SharedPreferences::class.java) { method, args -> when (method) {
            "getString" -> state.getOrDefault(args!![0] as String, args[1])
            "edit" -> {
                lateinit var editor: SharedPreferences.Editor
                editor = proxy(SharedPreferences.Editor::class.java) { name, values -> when (name) {
                    "putString" -> editor.also { state[values!![0] as String] = values[1] }
                    "remove" -> editor.also { state.remove(values!![0] as String) }
                    "apply" -> null
                    else -> error(name)
                } }
                editor
            }
            else -> error(method)
        } }

    @Test fun warsSelectionDoesNotOverwriteQuestFramesOrCarryOverWarsPosition() {
        val state = mutableMapOf<String, Any?>(
            "review_target" to "wars", "last_auto_sfen" to "stale",
            "last_auto_status" to "stale", "board_left" to .05f,
            "quest_board_left" to .01f, "quest_hand_upper_top" to .15f,
            "quest_hand_lower_top" to .7f, "quest_frame_presets_v1" to setOf("saved"),
            "quest_alignment_dx" to 2, "sfen" to "manual", "think_ms" to 1200
        )
        val expected = state.toMutableMap().apply {
            this["review_target"] = "quest"; remove("last_auto_sfen"); remove("last_auto_status")
        }
        OverlaySettings.migrateToQuest(prefs(state))
        assertEquals(expected, state)
    }

    @Test fun existingQuestSelectionAndCacheAreUntouched() {
        val initial = mapOf("review_target" to "quest", "last_auto_sfen" to "quest-sfen")
        val state = initial.toMutableMap<String, Any?>()
        OverlaySettings.migrateToQuest(prefs(state))
        assertEquals(initial, state)
    }

    @Test fun freshInstallEntersQuestWithoutAnyCalibrationOverrides() {
        val state = mutableMapOf<String, Any?>()
        OverlaySettings.migrateToQuest(prefs(state))
        assertEquals(mapOf("review_target" to "quest"), state)
    }
}

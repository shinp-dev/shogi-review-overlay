package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.*
import org.junit.Test

class SettingsTransferTest {
    private val coords = mapOf(
        "quest_board_left" to 0.02f, "quest_board_top" to 0.21f,
        "quest_board_width" to 0.95f, "quest_board_height" to 0.48f,
        "quest_hand_upper_left" to 0.24f, "quest_hand_upper_top" to 0.12f,
        "quest_hand_upper_width" to 0.74f, "quest_hand_upper_height" to 0.05f,
        "quest_hand_lower_left" to 0.02f, "quest_hand_lower_top" to 0.69f,
        "quest_hand_lower_width" to 0.73f, "quest_hand_lower_height" to 0.05f
    )

    @Test fun transfersFramesPresetsAndReviewOptionsButNotCachedMetadata() {
        val frame = QuestReviewFrameDefaults
        val settings = coords + mapOf("count" to 1, "font_sp" to 18, "review_11mini_enabled" to true,
            "lab_quick_300" to false, "quest_frame_presets_v1" to setOf(
                FramePreset("棋譜", frame.board, frame.upper, frame.lower).encode()))
        val raw = SettingsTransfer.encode(settings + mapOf("last_auto_sfen" to "private",
            "api_token" to "secret", "quest_alignment_dx" to 3))
        assertEquals(settings, SettingsTransfer.decode(raw))
        assertFalse(raw.contains("private"))
        assertFalse(raw.contains("secret"))
    }

    @Test fun rejectsInvalidOrForeignBackup() {
        val good = SettingsTransfer.encode(coords + ("arrows" to true))
        for (raw in listOf(
            good.replace("shogireviewoverlay", "othelloreviewoverlay"),
            good.replace("\"version\":1", "\"version\":2"),
            good.replace("\"arrows\":true", "\"arrows\":1"),
            good + "{}",
            SettingsTransfer.encode(coords - "quest_board_top"),
            SettingsTransfer.encode(coords + ("quest_board_top" to 0.9f)),
            SettingsTransfer.encode(mapOf("count" to 0)),
            SettingsTransfer.encode(mapOf("quest_frame_presets_v1" to setOf("bad")))
        )) assertTrue(runCatching { SettingsTransfer.decode(raw) }.isFailure)
    }

    @Test fun supportsFreshInstallAndLegacyBoard() {
        assertEquals(emptyMap<String, Any>(), SettingsTransfer.decode(SettingsTransfer.encode(emptyMap<String, Any>())))
        val legacy = coords.filterKeys { it.startsWith("quest_board_") }.mapKeys { it.key.removePrefix("quest_") }
        assertEquals(legacy, SettingsTransfer.decode(SettingsTransfer.encode(legacy)))
    }
}

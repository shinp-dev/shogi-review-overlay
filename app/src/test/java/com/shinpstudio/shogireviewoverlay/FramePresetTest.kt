package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.*
import org.junit.Test

class FramePresetTest {
    private val board = BoardRect(.01f, .2f, .98f, .49f)
    private val upper = BoardRect(.24f, .12f, .75f, .05f)
    private val lower = BoardRect(.02f, .68f, .73f, .054f)

    @Test fun roundTripRetainsAllThreeRegionsAndJapaneseName() {
        val original = FramePreset("クエスト観戦", board, upper, lower)
        assertEquals(original, FramePreset.decode(original.encode()))
    }

    @Test fun presetsWithDifferentNamesAndGeometryStayIndependent() {
        val a = FramePreset("観戦", board, upper, lower)
        val b = FramePreset("振り返り", board.copy(top = .25f), upper, lower)
        assertEquals(setOf(a, b), setOf(a.encode(), b.encode()).mapNotNull(FramePreset::decode).toSet())
    }

    @Test fun rejectsInvalidSavedGeometryAndMalformedNames() {
        val original = FramePreset("枠1", board, upper, lower)
        assertNull(FramePreset.decode(original.copy(board = board.copy(width = 0f)).encode()))
        assertNull(FramePreset.decode(original.copy(upper = upper.copy(top = Float.NaN)).encode()))
        assertNull(FramePreset.decode(original.copy(lower = lower.copy(left = .9f)).encode()))
        assertNull(FramePreset.decode(original.copy(name = "a\tb").encode()))
        assertFalse(FramePreset.validName(" "))
        assertFalse(FramePreset.validName("あ".repeat(FramePreset.MAX_NAME_LENGTH + 1)))
    }
}

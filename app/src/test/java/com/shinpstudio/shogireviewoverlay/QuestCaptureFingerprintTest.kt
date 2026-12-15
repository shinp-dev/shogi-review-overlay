package com.shinpstudio.shogireviewoverlay

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class QuestCaptureFingerprintTest {
    private val top = QuestCaptureFingerprint.Region(1, 0, 3, 2)
    private val bottom = QuestCaptureFingerprint.Region(0, 3, 2, 4)
    private fun frame() = ByteBuffer.allocateDirect(8 + 4 * 24).apply { position(8) }
    private fun hash(pixels: ByteBuffer, vararg areas: QuestCaptureFingerprint.Region) =
        QuestCaptureFingerprint.rgba(pixels, 5, 4, 24, 4, areas.toList())

    @Test fun hashIgnoresPaddingAndPixelsOutsideBothTrays() {
        val pixels = frame()
        val clean = requireNotNull(hash(pixels, top, bottom))
        pixels.put(8 + 24 + 22, 1) // row padding
        pixels.put(8 + 2 * 24 + 4, 2) // outside both trays
        assertEquals(clean, hash(pixels, top, bottom))
        assertEquals(8, pixels.position())
        pixels.put(8 + 3 * 24 + 5, 3) // one color channel in the bottom tray
        assertNotEquals(clean, hash(pixels, top, bottom))
    }

    @Test fun recognitionFingerprintCoversMarginsAndStaysInsideTheImage() {
        val framed = QuestCaptureFingerprint.paddedBoard(BoardRect(.1f, .2f, .8f, .5f), 1080, 2400)
        assertTrue(framed.left < .1f && framed.top < .2f)
        assertTrue(framed.left + framed.width > .9f && framed.top + framed.height > .7f)
        val clipped = QuestCaptureFingerprint.paddedBoard(BoardRect(0f, .9f, 1f, .1f), 1080, 2400)
        assertEquals(0f, clipped.left, .00001f)
        assertEquals(1f, clipped.top + clipped.height, .00001f)
    }

    @Test fun missingCropBytesFailClosedAndRegionOrderIsPartOfTheKey() {
        val pixels = frame()
        assertNotEquals(hash(pixels, top, bottom), hash(pixels, bottom, top))
        pixels.limit(8 + 3 * 24 + 5)
        assertNull(hash(pixels, top, bottom))
        assertNotNull(hash(pixels, top))
        assertNull(hash(pixels, QuestCaptureFingerprint.Region(0, 0, 6, 2)))
    }
}

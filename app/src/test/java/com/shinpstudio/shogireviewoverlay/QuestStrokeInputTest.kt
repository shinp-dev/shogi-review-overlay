package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class QuestStrokeInputTest {
    @Test
    fun separatesDarkAndRedStrokesFromFlatWood() {
        val width = 41
        val pixels = IntArray(width * width) { 0xe3ae65 }
        pixels[20 * width + 14] = 0x241b17
        pixels[20 * width + 26] = 0xb41417
        val strokes = QuestStrokeInput.strokePixels(V8ImageInput.Rgb(width, width, pixels)).pixels
        assertEquals(0, strokes.first())
        assertTrue((strokes[20 * width + 14] shr 16 and 255) > 220)
        assertTrue((strokes[20 * width + 26] shr 8 and 255) > 200)
    }

    @Test
    fun copiesRgbPerCellAndSuppressesInkAtTheTileEdges() {
        val width = 162
        val rgb = V8ImageInput.Rgb(width, width, IntArray(width * width) { 0xe3ae65 })
        val input = V8ImageInput.board(rgb, 160)
        val features = QuestStrokeInput.build(rgb, input)
        val area = 24 * 24
        assertEquals(81 * 5 * area, features.size)
        for (cell in 0 until 81) {
            val ix = cell * 5 * area
            val ref = cell * 3 * area
            assertArrayEquals(input.copyOfRange(ref, ref + 3 * area), features.copyOfRange(ix, ix + 3 * area), 0f)
            assertEquals(0f, features[ix + 3 * area], 0f)
            assertEquals(0f, features[ix + 4 * area], 0f)
        }
    }

    @Test
    fun selectedSquaresEqualTheirFullBoardFeaturesInRequestedOrder() {
        val edge = 162
        val pixels = IntArray(edge * edge) { i -> (i.toLong() * 88513 % 0x1000000).toInt() }
        val rgb = V8ImageInput.Rgb(edge, edge, pixels)
        val fullRgb = V8ImageInput.board(rgb, 160)
        val all = QuestStrokeInput.build(rgb, fullRgb)
        val cells = listOf(40, 0, 80, 2)
        val selected = QuestStrokeInput.build(rgb, fullRgb, cells)
        val n = 5 * 24 * 24
        assertEquals(cells.size * n, selected.size)
        for ((i, cell) in cells.withIndex()) {
            assertArrayEquals(all.copyOfRange(cell * n, (cell + 1) * n), selected.copyOfRange(i * n, (i + 1) * n), 0f)
        }
    }

    @Test
    fun localContrastMatchesTheTrainingPreprocessor() {
        val width = 11
        val height = 9
        val pixels = IntArray(width * height) { i ->
            val r = (i * 933 + 151) % 256
            val g = (i * 211 + 49) % 256
            val b = (i * 13 + 27) % 256
            (r shl 16) or (g shl 8) or b
        }
        val actual = QuestStrokeInput.strokePixels(V8ImageInput.Rgb(width, height, pixels)).pixels
        val expected = intArrayOf(
            0xffa700, 0xff0e00, 0x000000, 0x210000, 0xc10000, 0x8bf900, 0xff6900, 0x000000, 0x000000, 0x310000, 0xd20000,
            0x9cba00, 0xff1d00, 0x000000, 0x000000, 0x440000, 0x0dff00, 0xae7c00, 0xff0000, 0x000000, 0x350000, 0xd60000,
            0xa0cd00, 0xff3000, 0x000000, 0x000000, 0x480000, 0x10ff00, 0xb18e00, 0xff0000, 0x000000, 0x000000, 0x590000,
            0x23e000, 0xc24700, 0xff0000, 0x000000, 0x000000, 0xea0000, 0xb4a100, 0xff0e00, 0x000000, 0x000000, 0x5c0000,
            0x26f200, 0xc66100, 0xff0000, 0x000000, 0x000000, 0x6e0000, 0x38b400, 0xd71f00, 0xff0000, 0x000000, 0x000000,
            0x7f0000, 0x497500, 0xff0000, 0x000000, 0x000000, 0x710000, 0x3bc700, 0xda3400, 0xff0000, 0x000000, 0x000000,
            0x820000, 0x4c8800, 0xec0000, 0xff0000, 0x000000, 0x000000, 0x00d900, 0x5e4a00, 0xfd0000, 0xc7ff00, 0x000000,
            0x860000, 0x509b00, 0xef0600, 0xff0000, 0x000000, 0x000000, 0x970000, 0x615c00, 0xff0000, 0xff0000, 0x000000,
            0x070000, 0x00ae00, 0x721400, 0xff0000, 0xdcff00, 0x000000, 0x170000, 0x006f00, 0x840000, 0xff0000, 0x000000
        )
        assertEquals(expected.size, actual.size)
        for (i in actual.indices) {
            assertTrue("dark mask pixel $i", abs((actual[i] shr 16 and 255) - (expected[i] shr 16 and 255)) <= 1)
            assertTrue("red mask pixel $i", abs((actual[i] shr 8 and 255) - (expected[i] shr 8 and 255)) <= 1)
        }
    }
}

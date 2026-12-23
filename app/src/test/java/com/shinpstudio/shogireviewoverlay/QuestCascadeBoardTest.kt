package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QuestCascadeBoardTest {
    private fun pixels(rgb: Int = 0xb99868) = V8ImageInput.Rgb(360,360,IntArray(360 * 360) { rgb })

    @Test fun unchangedAndBrightnessShiftSkipInferenceButChangedTileDoesNot() {
        val pipeline = QuestCascadeBoard()
        val batches = mutableListOf<Int>()
        val structure = QuestCascadeBoard.Classifier { _, n -> batches += n; FloatArray(n * 3) { if (it % 3 == 0) 10f else 0f } }
        val glyph = QuestCascadeBoard.Classifier { _, _ -> error("Empty squares must skip the glyph CNN") }
        val base = pipeline.read(pixels(),structure,glyph)
        val bright = pixels(0xbf9e6e)
        assertArrayEquals(base,pipeline.read(bright,structure,glyph))
        for (y in 0 until 40) for (x in 0 until 40) bright.pixels[y * 360 + x] = 0x201408
        assertArrayEquals(base,pipeline.read(bright,structure,glyph))
        assertEquals(listOf(81,1),batches)
    }

    @Test fun emptyGateAndDirectionSelectOnlyOccupiedGlyphs() {
        val pipeline = QuestCascadeBoard()
        val p = pixels()
        val out = pipeline.read(p,{ _, n ->
            assertEquals(81,n)
            FloatArray(n * 3) { if (it % 3 == 0) 10f else 0f }.also {
                it[0] = 0f; it[1] = 10f
                it[3] = 0f; it[5] = 10f
            }
        },{ input, n ->
            assertEquals(2,n)
            assertEquals(n * 2 * 32 * 32,input.size)
            FloatArray(n * 14).also { it[7] = 10f; it[14 + 7] = 10f }
        })
        assertEquals(8,out[0])
        assertEquals(22,out[1])
        assertTrue(out.drop(2).all { it == 0 })
    }

    @Test fun resetPeriodicAndFailedReadDoNotLeaveStaleCache() {
        val pipeline = QuestCascadeBoard()
        val p = pixels()
        val batches = mutableListOf<Int>()
        val structure = QuestCascadeBoard.Classifier { _, n -> batches += n; FloatArray(n * 3) { if (it % 3 == 1) 10f else 0f } }
        val glyph = QuestCascadeBoard.Classifier { _, n -> FloatArray(n * 14) }
        assertTrue(runCatching { pipeline.read(p,structure,{ _, _ -> error("inference failed") }) }.isFailure)
        repeat(21) { pipeline.read(p,structure,glyph) }
        pipeline.reset()
        pipeline.read(p,structure,glyph)
        assertEquals(listOf(81,81,81,81),batches)
    }

    @Test fun strictVerificationReusesOnlyIdenticalInputsAndResetForcesAllCells() {
        val pipeline = QuestCascadeBoard(exactTiles = true)
        val batches = mutableListOf<Int>()
        val structure = QuestCascadeBoard.Classifier { _, n ->
            batches += n
            FloatArray(n * 3) { if (it % 3 == 0) 10f else 0f }
        }
        val glyph = QuestCascadeBoard.Classifier { _, _ -> error("empty") }
        val board = pixels()
        pipeline.read(board, structure, glyph)
        pipeline.read(pixels(), structure, glyph)
        for (y in 0 until 40) for (x in 0 until 40) board.pixels[y * 360 + x] = 0xb99869
        pipeline.read(board, structure, glyph)
        pipeline.read(board, structure, glyph)
        pipeline.reset()
        pipeline.read(board, structure, glyph)
        assertEquals(listOf(81, 1, 81), batches)
    }

    @Test fun consecutivePressResamplesTheWholePositionAndReclassifiesBothMovedSquares() {
        val live = QuestCascadeBoard(exactTiles = true)
        val batches = mutableListOf<Int>()
        val structure = QuestCascadeBoard.Classifier { colors, n ->
            batches += n
            FloatArray(n * 3).also { scores ->
                for (i in 0 until n) {
                    val occupied = colors[i * 3 * 32 * 32] < 0.25f
                    scores[i * 3 + if (occupied) 1 else 0] = 12f
                }
            }
        }
        val glyph = QuestCascadeBoard.Classifier { _, n -> FloatArray(n * 14) }
        fun board(row: Int) = pixels().also { input ->
            for (y in row * 40 until (row + 1) * 40) for (x in 0 until 40)
                input.pixels[y * 360 + x] = 0
        }
        val first = live.read(board(6), structure, glyph)
        assertArrayEquals(first, live.read(board(6), structure, glyph))
        val moved = live.read(board(5), structure, glyph)
        assertEquals(listOf(81, 2), batches)
        assertEquals(0, moved[54])
        assertEquals(1, moved[45])
        assertArrayEquals(QuestCascadeBoard(exactTiles = true).read(board(5), structure, glyph), moved)
    }
}

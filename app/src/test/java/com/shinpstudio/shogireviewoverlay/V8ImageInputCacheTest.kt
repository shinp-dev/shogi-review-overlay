package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class V8ImageInputCacheTest {
    @Test fun sameSamplingGridAlwaysReadsTheCurrentPixels() {
        val image = V8ImageInput.Rgb(12, 8, IntArray(96) { 0x183246 })
        val first = V8ImageInput.tile(image, 2, 1, 10, 7, 4)
        image.pixels.fill(0xc47818)
        val next = V8ImageInput.tile(image, 2, 1, 10, 7, 4)
        assertArrayEquals(IntArray(16) { 0x183246 }, first)
        assertArrayEquals(IntArray(16) { 0xc47818 }, next)
    }

    @Test fun filtersDistinguishSourceAndTargetLengthsAcrossEviction() {
        val pixels = IntArray(128 * 128) { (it % 128) * 0x020202 }
        val source = V8ImageInput.Rgb(128, 128, pixels)
        val before = V8ImageInput.tile(source, 2, 3, 105, 98, 32)
        for (n in 4..100) {
            V8ImageInput.tile(source, 0, 0, n, n + 1, 16)
            V8ImageInput.tile(source, 0, 0, n, n + 1, 32)
        }
        assertArrayEquals(before, V8ImageInput.tile(source, 2, 3, 105, 98, 32))
        assertArrayEquals(intArrayOf(0x040404, 0x060606, 0x040404, 0x060606),
            V8ImageInput.tile(source, 2, 3, 4, 5, 2))
    }
}

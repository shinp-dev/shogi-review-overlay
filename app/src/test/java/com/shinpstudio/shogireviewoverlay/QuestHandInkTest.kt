package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.*
import org.junit.Test

class QuestHandInkTest {
    private val navy=0x0c1937
    private val gold=0xffd182
    private val board=QuestHandInk.Box(0,100,360,460)
    @Test fun emptySlotsDoNotProduceModelInputsAndValidPlateStaysBoardAligned() {
        val crop=QuestHandInk.Box(0,460,298,520)
        val image=V8ImageInput.Rgb(crop.w,crop.h,IntArray(crop.w*crop.h){navy})
        assertEquals(0,QuestHandInk.plates(image,crop,board,false).size)
        for (y in 7..40) for (x in 6..33) image.pixels[y*crop.w+x]=gold
        // Isolated gold and a red badge do not become a separate piece.
        image.pixels[23*crop.w+78]=gold
        image.pixels[24*crop.w+77]=0xff3012
        val found=QuestHandInk.plates(image,crop,board,false)
        assertEquals(1,found.size)
        assertTrue(found.single().bounds.l in 5..8)
        assertTrue(found.single().bounds.r in 33..35)
        assertFalse(found.single().upsideDown)
        assertEquals(2*32*32,QuestHandInk.tensor(found).size)
    }
    @Test fun topRotationProducesSameInkAsTheUprightGlyphAndIgnoresVividRed() {
        val pixels=IntArray(1024){gold}
        for (y in 9..20) for (x in 12..15) pixels[y*32+x]=0x221810
        pixels[22*32+23]=0xff3012
        val b=QuestHandInk.Box(0,0,32,32)
        val a=QuestHandInk.tensor(listOf(QuestHandInk.Plate(b,pixels,false)))
        val rotated=QuestHandInk.tensor(listOf(QuestHandInk.Plate(b,pixels.reversedArray(),true)))
        assertArrayEquals(a,rotated,.00001f)
        assertTrue(a[15*32+13]>.8f)
        assertEquals(0f,a[22*32+23],.00001f)
    }
}

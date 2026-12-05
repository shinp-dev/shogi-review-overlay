package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.*
import org.junit.Test

class QuestHandBadgeMaskTest {
    private val gold = 0xffd182
    private val red = 0xf22a13
    private fun image() = V8ImageInput.Rgb(80,50,IntArray(80*50) { gold })
    @Test fun localBadgeIsRemovedButSourceAndNeighborStayUntouched() {
        val img = image()
        for (y in 6..8) for (x in 3..5) img.pixels[y*80+x]=red
        img.pixels[12*80+20]=0x18100e
        img.pixels[25*80+50]=red
        val result = requireNotNull(QuestHandBadgeMask.erase(img) { x,y -> x<10 && y<12 })
        assertEquals(red,img.pixels[7*80+4])
        assertEquals(gold,result.pixels[7*80+4])
        assertEquals(gold,result.pixels[6*80+2])
        assertEquals(0x18100e,result.pixels[12*80+20])
        assertEquals(red,result.pixels[25*80+50])
    }
    @Test fun returnsNoAlternativeForNoBadgeOrBroadRedRegion() {
        assertNull(QuestHandBadgeMask.erase(image()) { _,_ -> true })
        val flooded = image().also { it.pixels.fill(red) }
        assertNull(QuestHandBadgeMask.erase(flooded) { _,_ -> true })
    }
}

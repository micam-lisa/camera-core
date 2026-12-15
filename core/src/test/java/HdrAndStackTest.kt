package org.micam.lisa.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HdrAndStackTest {

    private fun px(r: Int, g: Int, b: Int): Int = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    private fun ch(p: Int, s: Int) = (p shr s) and 0xFF

    @Test
    fun averageStack_meansChannels() {
        val out = HdrAndStack.averageStack(
            listOf(intArrayOf(px(0, 100, 200)), intArrayOf(px(100, 100, 100))),
        )
        assertEquals(50, ch(out[0], 16))
        assertEquals(100, ch(out[0], 8))
        assertEquals(150, ch(out[0], 0))
    }

    @Test
    fun averageStack_singleFrameIsIdentity() {
        val f = intArrayOf(px(12, 34, 56), px(200, 150, 100))
        assertTrue(HdrAndStack.averageStack(listOf(f)).contentEquals(f))
    }

    @Test
    fun mergeHdr_preservesMidExposureDetail() {
        // Under=clipped white, mid=80 grey, over=white: result should stay
        // near mid grey rather than blowing out to 255.
        val under = intArrayOf(px(255, 255, 255))
        val mid = intArrayOf(px(80, 80, 80))
        val over = intArrayOf(px(255, 255, 255))
        val out = HdrAndStack.mergeHdr(listOf(under, mid, over))
        val v = ch(out[0], 16)
        assertTrue("expected mid-grey region, got $v", v in 60..140)
    }

    @Test
    fun mergeHdr_liftsShadows() {
        // All frames dark; result must be >= darkest bracket (no crush to 0).
        val frames = listOf(
            intArrayOf(px(4, 4, 4)), intArrayOf(px(10, 10, 10)), intArrayOf(px(40, 40, 40)),
        )
        val out = HdrAndStack.mergeHdr(frames)
        assertTrue(ch(out[0], 16) >= 4)
    }
}

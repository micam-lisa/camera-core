package org.micam.lisa.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorFiltersTest {

    private fun argb(r: Int, g: Int, b: Int): Int = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    private fun channels(px: Int): Triple<Int, Int, Int> =
        Triple((px shr 16) and 0xFF, (px shr 8) and 0xFF, px and 0xFF)

    @Test
    fun none_isIdentity() {
        val px = argb(10, 20, 30)
        assertEquals(px, ColorFilters.applyToPixel(px, ColorFilter.NONE))
    }

    @Test
    fun mono_equalizesChannels() {
        val (r, g, b) = channels(ColorFilters.applyToPixel(argb(200, 50, 10), ColorFilter.MONO))
        assertEquals(r, g)
        assertEquals(g, b)
    }

    @Test
    fun sepia_warmsRedOverBlue() {
        val (r, _, b) = channels(ColorFilters.applyToPixel(argb(128, 128, 128), ColorFilter.SEPIA))
        assertTrue("sepia should favour red over blue, got r=$r b=$b", r > b)
    }

    @Test
    fun vivid_increasesSaturation() {
        val dull = argb(128, 110, 110)
        val (r1, g1, _) = channels(ColorFilters.applyToPixel(dull, ColorFilter.VIVID))
        val (r0, g0, _) = channels(dull)
        assertTrue("vivid should spread channels", (r1 - g1) > (r0 - g0))
    }

    @Test
    fun coolAndWarm_shiftBalanceOppositely() {
        val base = argb(100, 100, 100)
        val (_, _, bc) = channels(ColorFilters.applyToPixel(base, ColorFilter.COOL))
        val (_, _, bw) = channels(ColorFilters.applyToPixel(base, ColorFilter.WARM))
        assertTrue("cool should raise blue vs warm", bc > bw)
        val (rc, _, _) = channels(ColorFilters.applyToPixel(base, ColorFilter.COOL))
        val (rw, _, _) = channels(ColorFilters.applyToPixel(base, ColorFilter.WARM))
        assertTrue("warm should raise red vs cool", rw > rc)
    }

    @Test
    fun screenBlend_brightensAndIdentities() {
        assertEquals(255, ColorFilters.screenBlend(255, 0))
        assertEquals(128, ColorFilters.screenBlend(128, 0))
        assertEquals(255, ColorFilters.screenBlend(0, 255))
        // GLOW is identity at per-pixel level (blur blend happens in PostProcess).
        val px = argb(10, 20, 30)
        assertEquals(px, ColorFilters.applyToPixel(px, ColorFilter.GLOW))
    }

    @Test
    fun alphaPreservedAndClamped() {
        val px = ColorFilters.applyToPixel(argb(250, 250, 250), ColorFilter.WARM)
        assertEquals(0xFF, (px ushr 24) and 0xFF)
        val (r, _, _) = channels(px)
        assertEquals(255, r) // 250*1.12 clamped, not wrapped
    }
}

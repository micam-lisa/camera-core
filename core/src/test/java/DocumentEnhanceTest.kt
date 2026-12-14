package org.micam.lisa.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentEnhanceTest {

    private fun gray(v: Int): Int = (0xFF shl 24) or (v shl 16) or (v shl 8) or v

    @Test
    fun enhance_stretchesContrastToFullRange() {
        val out = DocumentEnhance.enhance(intArrayOf(gray(50), gray(150)))
        assertEquals(0, out[0] and 0xFF)
        assertEquals(255, out[1] and 0xFF)
    }

    @Test
    fun enhance_grayscaleChannelsEqual() {
        val px = intArrayOf((0xFF shl 24) or (200 shl 16) or (40 shl 8) or 90)
        val out = DocumentEnhance.enhance(px)
        val r = (out[0] shr 16) and 0xFF
        val g = (out[0] shr 8) and 0xFF
        val b = out[0] and 0xFF
        assertTrue(r == g && g == b)
    }

    @Test
    fun enhance_thresholdBinarizes() {
        val out = DocumentEnhance.enhance(intArrayOf(gray(40), gray(210)), threshold = 128)
        assertEquals(0, out[0] and 0xFF)
        assertEquals(255, out[1] and 0xFF)
    }

    @Test
    fun enhance_emptyIsEmpty() {
        assertEquals(0, DocumentEnhance.enhance(intArrayOf()).size)
    }
}

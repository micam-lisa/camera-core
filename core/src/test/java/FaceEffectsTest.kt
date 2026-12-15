package org.micam.lisa.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FaceEffectsTest {

    private fun px(r: Int, g: Int, b: Int): Int = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    @Test
    fun smoothRegion_blendsTowardNeighbourhoodMean() {
        // 5x5 grey field with a bright spike at centre; smoothing inside the
        // rect should pull the spike down toward its neighbours.
        val w = 5; val h = 5
        val img = IntArray(w * h) { px(100, 100, 100) }
        img[2 * w + 2] = px(255, 255, 255)
        val out = FaceEffects.smoothRegion(img, w, h, 1, 1, 3, 3)
        val centre = (out[2 * w + 2] shr 16) and 0xFF
        assertTrue("spike should be reduced, got $centre", centre < 255)
        // Outside-rect pixel untouched.
        assertEquals(px(100, 100, 100), out[0])
    }

    @Test
    fun autoZoomRatio_scalesWithFaceFraction() {
        // Face occupies 10% width -> need ~4.5x to reach 45%.
        val r = FaceEffects.autoZoomRatio(100f, 1000)
        assertTrue("expected ~4.5x, got $r", r in 4f..5f)
        // Huge face -> clamp at >= 1x.
        assertEquals(1f, FaceEffects.autoZoomRatio(900f, 1000), 0.01f)
    }

    @Test
    fun cloneComposite_keepsPlateExceptChangedPixels() {
        val plate = intArrayOf(px(10, 10, 10), px(200, 200, 200))
        val subject = intArrayOf(px(12, 12, 12), px(30, 30, 30))
        val out = CloneComposite.composite(plate, subject, threshold = 28)
        assertEquals(plate[0], out[0])   // unchanged -> plate
        assertEquals(subject[1], out[1]) // changed -> subject
    }
}

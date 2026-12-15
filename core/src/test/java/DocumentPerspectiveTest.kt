package org.micam.lisa.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentPerspectiveTest {

    @Test
    fun detectQuad_findsBrightRectangle() {
        val w = 40; val h = 40
        val img = IntArray(w * h) { 10 } // dark background
        for (y in 10..29) for (x in 8..31) img[y * w + x] = 220 // bright quad
        val q = DocumentPerspective.detectQuad(img, w, h)
        assertNotNull(q)
        q!!
        assertTrue("TL near (8,10), got (${q.x1},${q.y1})", q.x1 in 6..10 && q.y1 in 8..12)
        assertTrue("BR near (31,29), got (${q.x3},${q.y3})", q.x3 in 29..33 && q.y3 in 27..31)
    }

    @Test
    fun detectQuad_uniformImageReturnsNull() {
        val img = IntArray(20 * 20) { 128 }
        assertNull(DocumentPerspective.detectQuad(img, 20, 20))
    }

    @Test
    fun warp_producesFilledRectangle() {
        val w = 40; val h = 40
        val img = IntArray(w * h) { 10 }
        for (y in 10..29) for (x in 8..31) img[y * w + x] = 220
        val q = DocumentPerspective.detectQuad(img, w, h)!!
        val (out, size) = DocumentPerspective.warp(img, w, h, q)!!
        assertTrue("warped width ~23 (corner distance), got ${size.first}", size.first in 22..24)
        // Centre of warped output should be bright (inside the document).
        val centre = out[(size.second / 2) * size.first + size.first / 2]
        assertTrue("centre should be bright, got $centre", centre > 180)
    }
}

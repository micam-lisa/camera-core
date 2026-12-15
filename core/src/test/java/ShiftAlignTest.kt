package org.micam.lisa.core

import org.junit.Assert.assertEquals
import org.junit.Test

class ShiftAlignTest {

    private fun gradient(w: Int, h: Int): IntArray =
        IntArray(w * h) { i -> ((i % w) * 7 + (i / w) * 13) % 256 }

    @Test
    fun estimateShift_findsKnownTranslation() {
        val w = 48; val h = 48
        val ref = gradient(w, h)
        val moved = ShiftAlign.shift(ref, w, h, dx = 3, dy = -2)
        // moving content shifted by (+3,-2) relative to ref construction:
        // estimator should report the compensating shift sign-consistently.
        val (dx, dy) = ShiftAlign.estimateShift(ref, w, h, moved, w, h, maxShift = 8)
        assertEquals(-3, dx)
        assertEquals(2, dy)
    }

    @Test
    fun estimateShift_identicalIsZero() {
        val w = 32; val h = 32
        val ref = gradient(w, h)
        val (dx, dy) = ShiftAlign.estimateShift(ref, w, h, ref.copyOf(), w, h, maxShift = 8)
        assertEquals(0, dx)
        assertEquals(0, dy)
    }

    @Test
    fun shift_zeroIsIdentity() {
        val src = intArrayOf(1, 2, 3, 4)
        assertEquals(
            listOf(1, 2, 3, 4),
            ShiftAlign.shift(src, 2, 2, 0, 0).toList(),
        )
    }
}

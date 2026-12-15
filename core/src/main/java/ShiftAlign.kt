package org.micam.lisa.core

import kotlin.math.abs

/**
 * Integer translational alignment for multi-frame merges (night stack,
 * HDR brackets): finds the (dx, dy) shift of [moving] relative to [reference]
 * minimizing mean absolute luma difference over the overlap, searching
 * ±[maxShift] on a downscaled grayscale pair. Handheld drift between burst
 * frames otherwise ghosts the merged output.
 *
 * Pure math on grayscale IntArrays (0..255) for JVM testability.
 */
object ShiftAlign {

    fun estimateShift(
        reference: IntArray, refW: Int, refH: Int,
        moving: IntArray, movW: Int, movH: Int,
        maxShift: Int = 12,
    ): Pair<Int, Int> {
        require(reference.size == refW * refH && moving.size == movW * movH)
        var bestDx = 0
        var bestDy = 0
        var bestCost = Long.MAX_VALUE
        for (dy in -maxShift..maxShift) {
            for (dx in -maxShift..maxShift) {
                var cost = 0L
                var n = 0
                val y0 = maxOf(0, dy)
                val y1 = minOf(refH, movH + dy)
                val x0 = maxOf(0, dx)
                val x1 = minOf(refW, movW + dx)
                if (y1 - y0 < 8 || x1 - x0 < 8) continue
                // Sample every 4th pixel for speed (still deterministic).
                for (y in y0 until y1 step 2) {
                    val ry = y
                    val my = y - dy
                    for (x in x0 until x1 step 2) {
                        val rv = reference[ry * refW + x]
                        val mv = moving[my * movW + (x - dx)]
                        cost += abs(rv - mv)
                        n++
                    }
                }
                if (n == 0) continue
                val meanCost = cost / n
                if (meanCost < bestCost) {
                    bestCost = meanCost
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        return bestDx to bestDy
    }

    /** Shift [src] by (dx, dy) into a new array; exposed borders replicate edges. */
    fun shift(src: IntArray, width: Int, height: Int, dx: Int, dy: Int): IntArray {
        if (dx == 0 && dy == 0) return src.copyOf()
        val out = IntArray(src.size)
        for (y in 0 until height) {
            val sy = (y - dy).coerceIn(0, height - 1)
            for (x in 0 until width) {
                val sx = (x - dx).coerceIn(0, width - 1)
                out[y * width + x] = src[sy * width + sx]
            }
        }
        return out
    }
}

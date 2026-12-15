package org.micam.lisa.core

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Clean-room document perspective correction (feature-matrix row 8):
 * detects the dominant bright quadrilateral on a downscaled grayscale
 * buffer and warps it to a rectangle. This replaces the proprietary
 * `libDocumentProcess` edge/correction behaviour at the app layer with an
 * original, deterministic algorithm:
 *
 * 1. Threshold at Otsu-lite (midpoint of min/max after stretch).
 * 2. Quad corners = extreme points of the bright mask
 *    (min x+y, max x−y, max x+y, min x−y) — robust for convex documents.
 * 3. Bilinear (Coons) warp onto a rectangle sized from the quad edges.
 *
 * Pure math on grayscale `IntArray`s (0..255) for JVM testability.
 * Returns null when no plausible quad exists (caller falls back to plain
 * enhancement). Not a port of Xiaomi's algorithm — behaviour documented.
 */
object DocumentPerspective {

    data class Quad(val x1: Int, val y1: Int, val x2: Int, val y2: Int,
                    val x3: Int, val y3: Int, val x4: Int, val y4: Int)

    fun toGrayscale(argb: IntArray): IntArray {
        val out = IntArray(argb.size)
        for (i in argb.indices) {
            val px = argb[i]
            out[i] = (0.299 * ((px shr 16) and 0xFF) +
                0.587 * ((px shr 8) and 0xFF) +
                0.114 * (px and 0xFF)).roundToInt()
        }
        return out
    }

    /** Detect dominant bright quad; null if mask is empty/degenerate. */
    fun detectQuad(gray: IntArray, width: Int, height: Int): Quad? {
        if (gray.isEmpty() || width <= 0 || height <= 0) return null
        var min = 255; var max = 0
        for (v in gray) { if (v < min) min = v; if (v > max) max = v }
        if (max - min < 40) return null
        val threshold = (min + max) / 2
        var tl = intArrayOf(Int.MAX_VALUE, 0)       // min x+y
        var tr = intArrayOf(0, Int.MIN_VALUE)       // max x−y
        var br = intArrayOf(0, 0)                   // max x+y
        var bl = intArrayOf(Int.MAX_VALUE, 0)       // min x−y
        var found = false
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (gray[y * width + x] < threshold) continue
                found = true
                if (x + y < tl[0] + tl[1]) tl = intArrayOf(x, y)
                if (x - y > tr[0] - tr[1]) tr = intArrayOf(x, y)
                if (x + y > br[0] + br[1]) br = intArrayOf(x, y)
                if (x - y < bl[0] - bl[1]) bl = intArrayOf(x, y)
            }
        }
        if (!found) return null
        val q = Quad(tl[0], tl[1], tr[0], tr[1], br[0], br[1], bl[0], bl[1])
        // Shoelace quad area; reject implausibly small masks.
        val areaTwice = abs(
            (q.x1 * q.y2 - q.x2 * q.y1) + (q.x2 * q.y3 - q.x3 * q.y2) +
                (q.x3 * q.y4 - q.x4 * q.y3) + (q.x4 * q.y1 - q.x1 * q.y4),
        )
        if (areaTwice < width * height / 10) return null
        return q
    }

    /** Warp [gray] quad region to an axis-aligned rectangle. */
    fun warp(gray: IntArray, width: Int, height: Int, q: Quad): Pair<IntArray, Pair<Int, Int>>? {
        fun dist(x1: Int, y1: Int, x2: Int, y2: Int) =
            kotlin.math.hypot((x1 - x2).toDouble(), (y1 - y2).toDouble()).toInt()
        val outW = maxOf(dist(q.x1, q.y1, q.x2, q.y2), dist(q.x4, q.y4, q.x3, q.y3)).coerceAtLeast(2)
        val outH = maxOf(dist(q.x1, q.y1, q.x4, q.y4), dist(q.x2, q.y2, q.x3, q.y3)).coerceAtLeast(2)
        val out = IntArray(outW * outH)
        for (oy in 0 until outH) {
            val v = oy.toFloat() / (outH - 1)
            for (ox in 0 until outW) {
                val u = ox.toFloat() / (outW - 1)
                // Coons patch interpolation between quad edges.
                val topX = q.x1 + (q.x2 - q.x1) * u
                val topY = q.y1 + (q.y2 - q.y1) * u
                val botX = q.x4 + (q.x3 - q.x4) * u
                val botY = q.y4 + (q.y3 - q.y4) * u
                val leftX = q.x1 + (q.x4 - q.x1) * v
                val leftY = q.y1 + (q.y4 - q.y1) * v
                val rightX = q.x2 + (q.x3 - q.x2) * v
                val rightY = q.y2 + (q.y3 - q.y2) * v
                val sx = ((1 - v) * topX + v * botX + (1 - u) * leftX + u * rightX -
                    ((1 - u) * (1 - v) * q.x1 + u * (1 - v) * q.x2 + u * v * q.x3 + (1 - u) * v * q.x4))
                val sy = ((1 - v) * topY + v * botY + (1 - u) * leftY + u * rightY -
                    ((1 - u) * (1 - v) * q.y1 + u * (1 - v) * q.y2 + u * v * q.y3 + (1 - u) * v * q.y4))
                val ix = sx.roundToInt().coerceIn(0, width - 1)
                val iy = sy.roundToInt().coerceIn(0, height - 1)
                out[oy * outW + ox] = gray[iy * width + ix]
            }
        }
        return out to (outW to outH)
    }
}

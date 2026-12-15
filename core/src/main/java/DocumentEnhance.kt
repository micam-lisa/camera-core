package org.micam.lisa.core

import kotlin.math.roundToInt

/**
 * App-layer document enhancement (feature-matrix row 8, App-Layer class;
 * clean-room partial port of stock `libDocumentProcess` behaviour —
 * grayscale + contrast stretch + optional binarisation. Perspective
 * correction is NOT reproduced; see camera-core docs/app-layer-gaps.md.
 * Reference implementation also lives in micam-lisa/native-ports.
 */
object DocumentEnhance {

    fun enhance(pixels: IntArray, threshold: Int? = null): IntArray {
        if (pixels.isEmpty()) return pixels
        val gray = IntArray(pixels.size)
        var min = 255
        var max = 0
        for (i in pixels.indices) {
            val px = pixels[i]
            val lum = (0.299 * ((px shr 16) and 0xFF) +
                0.587 * ((px shr 8) and 0xFF) +
                0.114 * (px and 0xFF)).roundToInt()
            gray[i] = lum
            if (lum < min) min = lum
            if (lum > max) max = lum
        }
        val range = (max - min).coerceAtLeast(1)
        val stretch = range >= 16 // near-flat scans: keep luma (avoid crush-to-black)
        val out = IntArray(pixels.size)
        for (i in pixels.indices) {
            val alpha = pixels[i] and 0xFF000000.toInt()
            var v = if (stretch) ((gray[i] - min) * 255 / range).coerceIn(0, 255) else gray[i]
            if (threshold != null) {
                v = if (v >= threshold.coerceIn(0, 255)) 255 else 0
            }
            out[i] = alpha or (v shl 16) or (v shl 8) or v
        }
        return out
    }
}

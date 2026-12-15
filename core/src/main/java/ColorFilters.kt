package org.micam.lisa.core

import kotlin.math.roundToInt

/**
 * App-layer colour filters (feature-matrix row 13, App-Layer class).
 *
 * Pure per-pixel math on ARGB ints — no Android types, JVM-unit-testable.
 * `PostProcess.applyColorFilter` feeds decoded JPEG pixels through
 * [applyToPixel]. This is the app-layer equivalent of stock MiCam's
 * renderengine/LUT styles (exact stock LUTs are proprietary and not copied).
 */
enum class ColorFilter(val label: String) {
    NONE("Off"),
    MONO("Mono"),
    SEPIA("Sepia"),
    VIVID("Vivid"),
    COOL("Cool"),
    WARM("Warm"),
    /** Film-dream glow: screen-blend with a blurred copy (PostProcess). */
    GLOW("Glow"),
}

object ColorFilters {

    fun applyToPixel(argb: Int, filter: ColorFilter): Int {
        if (filter == ColorFilter.NONE || filter == ColorFilter.GLOW) return argb
        val a = (argb ushr 24) and 0xFF
        var r = (argb shr 16) and 0xFF
        var g = (argb shr 8) and 0xFF
        var b = argb and 0xFF
        when (filter) {
            ColorFilter.NONE, ColorFilter.GLOW -> Unit
            ColorFilter.MONO -> {
                val lum = (0.299 * r + 0.587 * g + 0.114 * b).roundToInt()
                r = lum; g = lum; b = lum
            }
            ColorFilter.SEPIA -> {
                val tr = (0.393 * r + 0.769 * g + 0.189 * b).roundToInt()
                val tg = (0.349 * r + 0.686 * g + 0.168 * b).roundToInt()
                val tb = (0.272 * r + 0.534 * g + 0.131 * b).roundToInt()
                r = tr; g = tg; b = tb
            }
            ColorFilter.VIVID -> {
                // Saturation boost around luma: +35%.
                val lum = 0.299 * r + 0.587 * g + 0.114 * b
                r = (lum + (r - lum) * 1.35).roundToInt()
                g = (lum + (g - lum) * 1.35).roundToInt()
                b = (lum + (b - lum) * 1.35).roundToInt()
            }
            ColorFilter.COOL -> {
                r = (r * 0.88).roundToInt()
                b = (b * 1.12).roundToInt()
            }
            ColorFilter.WARM -> {
                r = (r * 1.12).roundToInt()
                b = (b * 0.82).roundToInt()
            }
        }
        val cr = r.coerceIn(0, 255)
        val cg = g.coerceIn(0, 255)
        val cb = b.coerceIn(0, 255)
        return (a shl 24) or (cr shl 16) or (cg shl 8) or cb
    }

    /** Screen blend per channel (255 - (255-a)(255-b)/255), used by GLOW. */
    fun screenBlend(a: Int, b: Int): Int = 255 - (255 - a.coerceIn(0, 255)) * (255 - b.coerceIn(0, 255)) / 255

    fun applyToPixels(pixels: IntArray, filter: ColorFilter) {
        if (filter == ColorFilter.NONE) return
        for (i in pixels.indices) {
            pixels[i] = applyToPixel(pixels[i], filter)
        }
    }
}

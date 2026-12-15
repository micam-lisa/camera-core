package org.micam.lisa.core

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure pixel engines for face/clone app-layer effects (feature-matrix rows
 * 39 Beauty, 33 Clone, 30 Auto-zoom helper math). No Android types.
 * Stock uses proprietary SDKs (`libmiuiblursdk`, CamX sessions) — these are
 * clean-room equivalents, labelled as such in the UI/docs.
 */
object FaceEffects {

    /**
     * Skin-smoothing blend inside [rect] (x0,y0,x1,y1 in pixels): each pixel
     * is blended toward its 3×3 neighbourhood mean by [strength] (0..1),
     * feathered at the rect border by falling strength near edges.
     */
    fun smoothRegion(
        pixels: IntArray, width: Int, height: Int,
        x0: Int, y0: Int, x1: Int, y1: Int,
        strength: Float = 0.55f,
    ): IntArray {
        require(pixels.size == width * height)
        val out = pixels.copyOf()
        val cx0 = x0.coerceIn(0, width - 1); val cx1 = x1.coerceIn(cx0, width - 1)
        val cy0 = y0.coerceIn(0, height - 1); val cy1 = y1.coerceIn(cy0, height - 1)
        for (y in cy0..cy1) {
            for (x in cx0..cx1) {
                var r = 0; var g = 0; var b = 0; var n = 0
                for (dy in -1..1) for (dx in -1..1) {
                    val sx = (x + dx).coerceIn(0, width - 1)
                    val sy = (y + dy).coerceIn(0, height - 1)
                    val px = pixels[sy * width + sx]
                    r += (px shr 16) and 0xFF; g += (px shr 8) and 0xFF; b += px and 0xFF; n++
                }
                val edge = minOf(x - cx0, cx1 - x, y - cy0, cy1 - y).coerceAtMost(6)
                val s = strength * (edge / 6f).coerceIn(0f, 1f)
                if (s <= 0f) continue
                val orig = pixels[y * width + x]
                val or = (orig shr 16) and 0xFF; val og = (orig shr 8) and 0xFF; val ob = orig and 0xFF
                val nr = (or + (r / n - or) * s).roundToInt().coerceIn(0, 255)
                val ng = (og + (g / n - og) * s).roundToInt().coerceIn(0, 255)
                val nb = (ob + (b / n - ob) * s).roundToInt().coerceIn(0, 255)
                out[y * width + x] = (orig and 0xFF000000.toInt()) or (nr shl 16) or (ng shl 8) or nb
            }
        }
        return out
    }

    /** Zoom ratio that frames a face of [faceWidthPx] in [imageWidthPx] at ~45% width. */
    fun autoZoomRatio(faceWidthPx: Float, imageWidthPx: Int, currentRatio: Float = 1f): Float {
        if (faceWidthPx <= 0f || imageWidthPx <= 0) return currentRatio
        val fraction = faceWidthPx / imageWidthPx
        val target = (0.45f / fraction.coerceAtLeast(0.05f)).coerceIn(1f, 8f)
        return target
    }
}

/**
 * Two-shot clone composite (row 33): pixels that changed between plate and
 * subject shots (luminance delta > [threshold]) come from the subject,
 * everything else from the plate. Classic static-camera trick; tripod
 * assumed. Pure math.
 */
object CloneComposite {

    fun composite(plate: IntArray, subject: IntArray, threshold: Int = 28): IntArray {
        require(plate.size == subject.size) { "plate/subject size mismatch" }
        val out = IntArray(plate.size)
        for (i in plate.indices) {
            val p = plate[i]; val s = subject[i]
            val lp = (0.299 * ((p shr 16) and 0xFF) + 0.587 * ((p shr 8) and 0xFF) +
                0.114 * (p and 0xFF)).roundToInt()
            val ls = (0.299 * ((s shr 16) and 0xFF) + 0.587 * ((s shr 8) and 0xFF) +
                0.114 * (s and 0xFF)).roundToInt()
            out[i] = if (abs(lp - ls) > threshold) s else p
        }
        return out
    }
}

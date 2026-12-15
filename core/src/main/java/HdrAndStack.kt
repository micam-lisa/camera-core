package org.micam.lisa.core

/**
 * Software multi-frame engines (app-layer equivalents of HAL-private paths):
 * - [averageStack]: MFNR-lite mean stack for Super Night (row 5) — replaces
 *   in-HAL multi-frame fusion with a static-scene mean (tripod assumed).
 * - [mergeHdr]: EV-bracket weighted merge for HDR photo (row 11) — replaces
 *   AlgoUp HDR with −2/0/+2 EV captures merged at the app layer.
 * Pure ARGB-int math for JVM testability. Stock algorithms (MiVi2/MFNR,
 * AlgoUp HDR) are CamX-private and never claimed reproduced.
 */
object HdrAndStack {

    /** Per-channel mean of equally-sized frames. */
    fun averageStack(frames: List<IntArray>): IntArray {
        require(frames.isNotEmpty()) { "at least one frame required" }
        val size = frames.first().size
        require(frames.all { it.size == size }) { "frames must share dimensions" }
        val out = IntArray(size)
        for (i in 0 until size) {
            var r = 0L; var g = 0L; var b = 0L
            for (f in frames) {
                val px = f[i]
                r += (px shr 16) and 0xFF
                g += (px shr 8) and 0xFF
                b += px and 0xFF
            }
            val n = frames.size
            out[i] = (0xFF shl 24) or
                ((r / n).toInt() shl 16) or ((g / n).toInt() shl 8) or (b / n).toInt()
        }
        return out
    }

    /**
     * Weighted EV merge. [frames] ordered [under, normal, over]; weights
     * favour the mid exposure (0.5) over brackets (0.25 each), with
     * per-pixel well-exposedness favouring mid-tones. Highlights roll off
     * from the under frame, shadows lift from the over frame.
     */
    fun mergeHdr(frames: List<IntArray>): IntArray {
        require(frames.size == 3) { "HDR merge needs exactly 3 brackets (-2/0/+2 EV)" }
        val size = frames.first().size
        require(frames.all { it.size == size }) { "frames must share dimensions" }
        val baseWeights = doubleArrayOf(0.25, 0.5, 0.25)
        val out = IntArray(size)
        for (i in 0 until size) {
            var rAcc = 0.0; var gAcc = 0.0; var bAcc = 0.0; var wSum = 0.0
            for (f in 0..2) {
                val px = frames[f][i]
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                val lum = (0.299 * r + 0.587 * g + 0.114 * b) / 255.0
                // Triangle well-exposedness peaked at mid-grey.
                val w = baseWeights[f] * (1.0 - kotlin.math.abs(lum - 0.5) * 2.0).coerceAtLeast(0.05)
                rAcc += r * w; gAcc += g * w; bAcc += b * w; wSum += w
            }
            val rr = (rAcc / wSum).toInt().coerceIn(0, 255)
            val gg = (gAcc / wSum).toInt().coerceIn(0, 255)
            val bb = (bAcc / wSum).toInt().coerceIn(0, 255)
            out[i] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
        }
        return out
    }
}

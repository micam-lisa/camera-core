package org.micam.lisa.core

import android.media.Image
import android.util.Log

/**
 * Clean-room hand/palm trigger (stock: ArcSoft HandGesture engine).
 * Converts YUV_420_888 analysis frames to RGBA and runs the micam-native
 * skin-blob detector (JNI with Kotlin fallback). Callback fires with the
 * palm bounding rect when a palm-like blob sustains detection; UI-side
 * debouncing decides capture. Rotation: analysis frames are sensor-native;
 * skin segmentation is rotation-invariant, rects are in frame coordinates.
 */
class GestureAnalyzer(
    private val onPalm: (left: Int, top: Int, right: Int, bottom: Int, frameW: Int, frameH: Int) -> Unit,
) {
    private var lastLogMs = 0L

    fun analyze(image: Image) {
        try {
            val w = image.width
            val h = image.height
            val rgba = yuvToRgba(image, w, h)
            val result = org.micam.lisa.nativelib.NativeKernels.detectHand(rgba, w, h)
            if (result.count > 0) {
                val now = System.currentTimeMillis()
                if (now - lastLogMs > 1000) {
                    lastLogMs = now
                    VerboseLog.i(TAG, "palm rect=${result.left},${result.top}-${result.right},${result.bottom}")
                }
                onPalm(result.left, result.top, result.right, result.bottom, w, h)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "gesture analyze failed: ${t.message}")
        } finally {
            image.close()
        }
    }

    private fun yuvToRgba(image: Image, w: Int, h: Int): ByteArray {
        val out = ByteArray(w * h * 4)
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        for (yy in 0 until h) {
            val yRow = yy * yPlane.rowStride
            for (xx in 0 until w) {
                val yv = (yBuf[yRow + xx].toInt() and 0xFF) - 16
                val uIdx = yRow / 2 + (xx / 2) * uPlane.pixelStride
                // plane buffers share row layout via rowStride/2 for chroma rows:
                val uRow = (yy / 2) * uPlane.rowStride
                val vRow = (yy / 2) * vPlane.rowStride
                val u = (uBuf[uRow + (xx / 2) * uPlane.pixelStride].toInt() and 0xFF) - 128
                val v = (vBuf[vRow + (xx / 2) * vPlane.pixelStride].toInt() and 0xFF) - 128
                val r = ((298 * yv + 409 * v + 128) shr 8).coerceIn(0, 255)
                val g = ((298 * yv - 100 * u - 208 * v + 128) shr 8).coerceIn(0, 255)
                val b = ((298 * yv + 516 * u + 128) shr 8).coerceIn(0, 255)
                val o = (yy * w + xx) * 4
                out[o] = r.toByte(); out[o + 1] = g.toByte(); out[o + 2] = b.toByte(); out[o + 3] = 0xFF.toByte()
                @Suppress("UNUSED_EXPRESSION") uIdx
            }
        }
        return out
    }

    private companion object { const val TAG = "GestureAnalyzer" }
}

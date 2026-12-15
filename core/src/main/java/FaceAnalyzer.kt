package org.micam.lisa.core

import android.annotation.SuppressLint
import android.graphics.Rect
import android.media.Image
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions

/**
 * Face analysis for smile trigger / beauty rect / auto-zoom framing.
 * Camera2 YUV_420_888 reader -> ML Kit face detection. If ML Kit is
 * unavailable (no Play services), the feature disables gracefully.
 */
class FaceAnalyzer(
    private val onFace: (boundingBox: Rect, smilingProbability: Float, imageWidth: Int, imageHeight: Int) -> Unit,
) {

    // Lazy: getClient() can block (Dynamite load) — never run it on the
    // main thread or during session setup. First analyze() call (camera
    // thread) initializes; until then frames are dropped.
    @Volatile private var detector: com.google.mlkit.vision.face.FaceDetector? = null
    @Volatile private var initTried = false

    val isAvailable: Boolean get() = detector != null

    private fun detectorOrNull(): com.google.mlkit.vision.face.FaceDetector? {
        if (detector != null || initTried) return detector
        synchronized(this) {
            if (detector == null && !initTried) {
                initTried = true
                detector = runCatching {
                    FaceDetection.getClient(
                        FaceDetectorOptions.Builder()
                            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
                            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
                            .build(),
                    )
                }.onFailure { Log.w(TAG, "face detector unavailable: ${it.message}") }.getOrNull()
            }
        }
        return detector
    }

    private var analyzedFrames = 0

    @SuppressLint("UnsafeOptInUsageError")
    fun analyze(image: Image, rotationDegrees: Int) {
        analyzedFrames++
        val det = detectorOrNull()
        if (det == null) {
            image.close()
            return
        }
        val input = InputImage.fromMediaImage(image, rotationDegrees)
        det.process(input)
            .addOnSuccessListener { faces ->
                if (analyzedFrames % 60 == 1) {
                    VerboseLog.d(TAG, "frame #$analyzedFrames ${image.width}x${image.height} rot=$rotationDegrees faces=${faces.size}")
                }
                val face = faces.firstOrNull() ?: return@addOnSuccessListener
                onFace(face.boundingBox, face.getSmilingProbability() ?: 0f, image.width, image.height)
            }
            .addOnFailureListener { e -> Log.w(TAG, "face scan failed: ${e.message}") }
            .addOnCompleteListener { image.close() }
    }

    fun close() {
        detector?.close()
    }

    private companion object { const val TAG = "FaceAnalyzer" }
}

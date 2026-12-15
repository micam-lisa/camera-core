package org.micam.lisa.core

import android.annotation.SuppressLint
import android.graphics.Rect
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions

/**
 * Face analysis for app-layer smile trigger (row: voice-shutter class),
 * beauty smoothing rect (row 39) and auto-zoom framing (row 30).
 * ML Kit face-detection may require Play services; initialisation failure
 * disables the feature gracefully (logged, callback never fires).
 */
class FaceAnalyzer(
    private val onFace: (boundingBox: Rect, smilingProbability: Float, imageWidth: Int, imageHeight: Int) -> Unit,
) : ImageAnalysis.Analyzer {

    private val detector = runCatching {
        FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
                .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
                .build(),
        )
    }.onFailure { Log.w(TAG, "face detector unavailable: ${it.message}") }.getOrNull()

    val isAvailable: Boolean get() = detector != null

    @SuppressLint("UnsafeOptInUsageError")
    override fun analyze(imageProxy: ImageProxy) {
        val det = detector
        val mediaImage = imageProxy.image
        if (det == null || mediaImage == null) {
            imageProxy.close()
            return
        }
        val input = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
        det.process(input)
            .addOnSuccessListener { faces ->
                val face = faces.firstOrNull() ?: return@addOnSuccessListener
                onFace(
                    face.boundingBox,
                    face.getSmilingProbability() ?: 0f,
                    mediaImage.width, mediaImage.height,
                )
            }
            .addOnFailureListener { e -> Log.w(TAG, "face scan failed: ${e.message}") }
            .addOnCompleteListener { imageProxy.close() }
    }

    fun close() {
        detector?.close()
    }

    private companion object { const val TAG = "FaceAnalyzer" }
}

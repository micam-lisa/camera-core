package org.micam.lisa.core

import android.annotation.SuppressLint
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage

/**
 * Live barcode/QR analysis (feature-matrix row 18, App-Layer class; stock
 * bundles ML Kit + `libbarhopper_v3`). Uses the standalone ML Kit barcode
 * artifact — no Play services required. Callback fires on the analysis
 * executor; callers must hop threads for UI work.
 */
class BarcodeAnalyzer(
    private val onBarcode: (String) -> Unit,
) : ImageAnalysis.Analyzer {

    private val scanner = BarcodeScanning.getClient()

    @SuppressLint("UnsafeOptInUsageError")
    override fun analyze(imageProxy: ImageProxy) {
        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }
        val input = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
        scanner.process(input)
            .addOnSuccessListener { barcodes ->
                for (barcode in barcodes) {
                    barcode.rawValue?.let { value ->
                        Log.i(TAG, "barcode: $value")
                        onBarcode(value)
                    }
                }
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "barcode scan failed: ${e.message}")
            }
            .addOnCompleteListener {
                imageProxy.close()
            }
    }

    fun close() {
        scanner.close()
    }

    private companion object { const val TAG = "BarcodeAnalyzer" }
}

package org.micam.lisa.core

import android.annotation.SuppressLint
import android.media.Image
import android.util.Log
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage

/**
 * Live barcode/QR analysis (feature-matrix row 18, App-Layer class).
 * Camera2 ImageReader (YUV_420_888) -> ML Kit standalone barcode client.
 * Caller owns Image lifetime: this analyzer closes the image on completion.
 */
class BarcodeAnalyzer(
    private val onBarcode: (String) -> Unit,
) {

    private val scanner = BarcodeScanning.getClient()

    @SuppressLint("UnsafeOptInUsageError")
    fun analyze(image: Image, rotationDegrees: Int) {
        val input = InputImage.fromMediaImage(image, rotationDegrees)
        scanner.process(input)
            .addOnSuccessListener { barcodes ->
                for (barcode in barcodes) {
                    barcode.rawValue?.let { value ->
                        VerboseLog.i(TAG, "barcode: $value")
                        onBarcode(value)
                    }
                }
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "barcode scan failed: ${e.message}")
            }
            .addOnCompleteListener {
                image.close()
            }
    }

    fun close() {
        scanner.close()
    }

    private companion object { const val TAG = "BarcodeAnalyzer" }
}

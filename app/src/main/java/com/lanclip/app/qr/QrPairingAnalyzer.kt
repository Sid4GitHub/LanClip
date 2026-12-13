package com.lanclip.app.qr

import androidx.annotation.OptIn
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.lanclip.app.crypto.HybridKemHandshake
import com.lanclip.app.crypto.PairingQrData
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class QrPairingAnalyzer(
    private val onQrDecoded: (PairingQrData) -> Unit,
    private val onQrInvalid: (String) -> Unit,
) : ImageAnalysis.Analyzer {

    companion object {
        private const val INVALID_FEEDBACK_COOLDOWN_MS = 1500L
    }

    private val scannerInitialized = AtomicBoolean(false)
    private val scanner by lazy {
        scannerInitialized.set(true)
        BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .build(),
        )
    }
    private val handled = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val lastInvalidAtMs = AtomicLong(0L)

    fun reset() {
        handled.set(false)
    }

    fun close() {
        if (closed.compareAndSet(false, true) && scannerInitialized.get()) {
            scanner.close()
        }
    }

    @OptIn(ExperimentalGetImage::class)
    override fun analyze(imageProxy: ImageProxy) {
        if (closed.get() || handled.get()) {
            imageProxy.close()
            return
        }
        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }

        val inputImage = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
        try {
            scanner.process(inputImage)
                .addOnSuccessListener { barcodes ->
                    if (closed.get() || handled.get()) return@addOnSuccessListener
                    for (barcode in barcodes) {
                        val raw = barcode.rawValue
                            ?: barcode.rawBytes?.toString(Charsets.UTF_8)
                            ?: continue
                        try {
                            val parsed = HybridKemHandshake.parseQrJson(raw)
                            if (handled.compareAndSet(false, true)) {
                                onQrDecoded(parsed)
                            }
                            break
                        } catch (e: Exception) {
                            // Only surface error if it looks like a LanClip QR payload
                            if (raw.contains("\"x25519\"") && raw.contains("\"kem\"")) {
                                val now = System.currentTimeMillis()
                                val prev = lastInvalidAtMs.get()
                                if (now - prev >= INVALID_FEEDBACK_COOLDOWN_MS &&
                                    lastInvalidAtMs.compareAndSet(prev, now)
                                ) {
                                    onQrInvalid(e.message ?: "Invalid pairing QR")
                                }
                            }
                        }
                    }
                }
                .addOnCompleteListener {
                    imageProxy.close()
                }
        } catch (_: Exception) {
            imageProxy.close()
        }
    }
}

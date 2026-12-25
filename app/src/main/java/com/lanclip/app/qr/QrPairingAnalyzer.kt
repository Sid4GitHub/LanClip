package com.lanclip.app.qr

import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.lanclip.app.crypto.HybridKemHandshake
import com.lanclip.app.crypto.PairingQrData
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Decodes frames on the analysis thread and reports results through [callbackExecutor]. */
class QrPairingAnalyzer(
    private val callbackExecutor: Executor,
    private val onQrDecoded: (PairingQrData) -> Unit,
    private val onQrInvalid: (String) -> Unit,
) : ImageAnalysis.Analyzer {

    companion object {
        private const val INVALID_FEEDBACK_COOLDOWN_MS = 1500L
    }

    private val handled = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val lastInvalidAtMs = AtomicLong(0L)

    fun reset() {
        handled.set(false)
    }

    fun close() {
        closed.set(true)
    }

    override fun analyze(imageProxy: ImageProxy) {
        val raw = imageProxy.use { frame ->
            if (closed.get() || handled.get()) return
            try {
                val luma = frame.planes[0]
                val buffer = luma.buffer
                val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
                QrLumaDecoder.decode(bytes, luma.rowStride, frame.width, frame.height)
            } catch (_: Exception) {
                null
            }
        } ?: return

        try {
            val parsed = HybridKemHandshake.parseQrJson(raw)
            if (handled.compareAndSet(false, true)) {
                callbackExecutor.execute { if (!closed.get()) onQrDecoded(parsed) }
            }
        } catch (e: Exception) {
            // Only surface error if it looks like a LanClip QR payload
            if (raw.contains("\"x25519\"") && raw.contains("\"kem\"")) {
                val now = System.currentTimeMillis()
                val prev = lastInvalidAtMs.get()
                if (now - prev >= INVALID_FEEDBACK_COOLDOWN_MS && lastInvalidAtMs.compareAndSet(prev, now)) {
                    val message = e.message ?: "Invalid pairing QR"
                    callbackExecutor.execute { if (!closed.get()) onQrInvalid(message) }
                }
            }
        }
    }
}

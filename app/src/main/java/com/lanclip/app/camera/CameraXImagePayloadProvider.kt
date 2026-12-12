package com.lanclip.app.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.core.graphics.scale
import com.lanclip.app.crypto.FrameCipher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.Arrays
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class CameraXImagePayloadProvider(
    private val imageCapture: ImageCapture,
    private val captureExecutor: Executor,
) : ImagePayloadProvider {

    companion object {
        const val ORIGINAL_MAX_EDGE_PX = 4096
        const val ORIGINAL_JPEG_QUALITY = 90
        const val MIN_SCALED_EDGE_PX = 320

        fun targetMaxEdgeForKb(maxKb: Int): Int {
            val clamped = maxKb.coerceIn(50, 2900)
            return 720 + ((clamped - 50) * (2048 - 720)) / (2900 - 50)
        }

        /**
         * Selects quality and proportional downscale edges to fit within [maxKb] KB while wiping
         * rejected intermediate byte buffers.
         */
        internal fun fitWithinByteBudget(
            sourceLongestEdge: Int,
            maxKb: Int,
            encodeAtEdgeAndQuality: (targetEdge: Int, quality: Int) -> ByteArray,
        ): ByteArray {
            val maxBytes = maxKb.coerceIn(50, 2900) * 1024
            var currentEdge = min(sourceLongestEdge.coerceAtLeast(1), targetMaxEdgeForKb(maxKb))

            var bestBytes: ByteArray? = null
            val initialQualities = intArrayOf(82, 68, 55, 42)
            for (q in initialQualities) {
                val candidate = encodeAtEdgeAndQuality(currentEdge, q)
                if (candidate.size <= maxBytes) {
                    bestBytes?.let { Arrays.fill(it, 0.toByte()) }
                    return candidate
                }
                bestBytes?.let { Arrays.fill(it, 0.toByte()) }
                bestBytes = candidate
            }

            val shrinkQualities = intArrayOf(68, 52, 38)
            while (currentEdge > MIN_SCALED_EDGE_PX) {
                val nextEdge = (currentEdge * 0.8f).roundToInt().coerceIn(MIN_SCALED_EDGE_PX, currentEdge - 1)
                currentEdge = nextEdge
                for (q in shrinkQualities) {
                    val candidate = encodeAtEdgeAndQuality(currentEdge, q)
                    if (candidate.size <= maxBytes) {
                        bestBytes?.let { Arrays.fill(it, 0.toByte()) }
                        return candidate
                    }
                    bestBytes?.let { Arrays.fill(it, 0.toByte()) }
                    bestBytes = candidate
                }
            }

            return bestBytes ?: encodeAtEdgeAndQuality(currentEdge, 38)
        }
    }

    override suspend fun captureImage(maxImageKb: Int?): ImagePayload {
        val rawCapture = takePictureInMemory()
        return withContext(Dispatchers.Default) {
            encodeAndResize(rawCapture, maxImageKb)
        }
    }

    private data class RawCapturedFrame(
        val jpegBytes: ByteArray?,
        val fallbackBitmap: Bitmap?,
        val rotationDegrees: Int,
    )

    private suspend fun takePictureInMemory(): RawCapturedFrame =
        suspendCancellableCoroutine { cont ->
            imageCapture.takePicture(
                captureExecutor,
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        try {
                            if (!cont.isActive) return
                            val rotation = image.imageInfo.rotationDegrees
                            if (image.format == ImageFormat.JPEG && image.planes.isNotEmpty()) {
                                val buf = image.planes[0].buffer
                                val bytes = ByteArray(buf.remaining())
                                buf.get(bytes)
                                cont.resume(RawCapturedFrame(bytes, null, rotation))
                            } else {
                                val bmp = image.toBitmap()
                                cont.resume(RawCapturedFrame(null, bmp, rotation))
                            }
                        } catch (t: Throwable) {
                            if (cont.isActive) {
                                cont.resumeWithException(t)
                            }
                        } finally {
                            image.close()
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        if (cont.isActive) {
                            cont.resumeWithException(exception)
                        }
                    }
                },
            )
        }

    private fun encodeAndResize(raw: RawCapturedFrame, maxImageKb: Int?): ImagePayload {
        var decoded: Bitmap? = raw.fallbackBitmap
        var upright: Bitmap? = null
        val decodeTargetEdge = maxImageKb?.let { targetMaxEdgeForKb(it) } ?: ORIGINAL_MAX_EDGE_PX

        try {
            if (decoded == null && raw.jpegBytes != null) {
                try {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(raw.jpegBytes, 0, raw.jpegBytes.size, bounds)
                    val sampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, decodeTargetEdge)
                    val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
                    decoded = BitmapFactory.decodeByteArray(raw.jpegBytes, 0, raw.jpegBytes.size, decodeOpts)
                        ?: error("Failed to decode captured JPEG frame")
                } finally {
                    // Wipe raw JPEG immediately after decoding so compressed + uncompressed frames don't co-reside.
                    Arrays.fill(raw.jpegBytes, 0.toByte())
                }
            }

            val base = decoded ?: error("Captured frame was empty")

            val activeUpright = if (raw.rotationDegrees != 0) {
                val matrix = Matrix().apply { postRotate(raw.rotationDegrees.toFloat()) }
                val rotated = Bitmap.createBitmap(base, 0, 0, base.width, base.height, matrix, true)
                if (rotated !== base) {
                    base.recycle()
                    decoded = null
                }
                rotated
            } else {
                base
            }
            upright = activeUpright

            val uprightLongest = max(activeUpright.width, activeUpright.height)
            val jpegBytes = if (maxImageKb == null) {
                val scaledOriginal = scaleBitmapToMaxEdge(activeUpright, ORIGINAL_MAX_EDGE_PX)
                try {
                    compressJpeg(scaledOriginal, ORIGINAL_JPEG_QUALITY)
                } finally {
                    if (scaledOriginal !== activeUpright) {
                        scaledOriginal.recycle()
                    }
                }
            } else {
                var cachedScaledEdge = -1
                var cachedScaledBitmap: Bitmap? = null
                try {
                    fitWithinByteBudget(uprightLongest, maxImageKb) { edge, quality ->
                        val bmpForEncode = if (edge < uprightLongest) {
                            val existing = cachedScaledBitmap
                            if (existing == null || cachedScaledEdge != edge) {
                                existing?.recycle()
                                val newlyScaled = scaleBitmapToMaxEdge(activeUpright, edge)
                                cachedScaledBitmap = newlyScaled
                                cachedScaledEdge = edge
                                newlyScaled
                            } else {
                                existing
                            }
                        } else {
                            activeUpright
                        }
                        compressJpeg(bmpForEncode, quality)
                    }
                } finally {
                    val leftover = cachedScaledBitmap
                    if (leftover != null && leftover !== activeUpright) {
                        leftover.recycle()
                    }
                }
            }

            return ImagePayload(jpegBytes, FrameCipher.FLAG_JPEG)
        } finally {
            raw.jpegBytes?.let { Arrays.fill(it, 0.toByte()) }
            val currentUpright = upright
            if (currentUpright != null && !currentUpright.isRecycled) {
                currentUpright.recycle()
            }
            val currentDecoded = decoded
            if (currentDecoded != null && !currentDecoded.isRecycled) {
                currentDecoded.recycle()
            }
        }
    }

    private fun scaleBitmapToMaxEdge(source: Bitmap, maxEdge: Int): Bitmap {
        val longest = max(source.width, source.height)
        if (longest <= maxEdge) return source
        val ratio = maxEdge.toFloat() / longest.toFloat()
        val targetW = (source.width * ratio).roundToInt().coerceAtLeast(1)
        val targetH = (source.height * ratio).roundToInt().coerceAtLeast(1)
        return source.scale(targetW, targetH)
    }

    private fun compressJpeg(bitmap: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream(128 * 1024)
        check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
            "JPEG compression failed"
        }
        return out.toByteArray()
    }

    private fun computeInSampleSize(width: Int, height: Int, maxEdge: Int): Int {
        var inSampleSize = 1
        var longest = max(width, height)
        while (longest / 2 >= maxEdge) {
            inSampleSize *= 2
            longest /= 2
        }
        return inSampleSize
    }
}

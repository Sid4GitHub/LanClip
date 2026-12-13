package com.lanclip.app.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Arrays
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class CameraXImagePayloadProvider(
    private val imageCapture: ImageCapture,
    private val captureExecutor: Executor,
) : ImagePayloadProvider {

    companion object {
        const val ORIGINAL_MAX_EDGE_PX = ImagePayloadEncoder.ORIGINAL_MAX_EDGE_PX
        const val ORIGINAL_JPEG_QUALITY = ImagePayloadEncoder.ORIGINAL_JPEG_QUALITY
        const val MIN_SCALED_EDGE_PX = ImagePayloadEncoder.MIN_SCALED_EDGE_PX

        fun targetMaxEdgeForKb(maxKb: Int): Int = ImagePayloadEncoder.targetMaxEdgeForKb(maxKb)

        internal fun fitWithinByteBudget(
            sourceLongestEdge: Int,
            maxKb: Int,
            encodeAtEdgeAndQuality: (targetEdge: Int, quality: Int) -> ByteArray,
        ): ByteArray = ImagePayloadEncoder.fitWithinByteBudget(
            sourceLongestEdge,
            maxKb,
            encodeAtEdgeAndQuality,
        )
    }

    override suspend fun captureImage(maxImageKb: Int?): ImagePayload {
        val rawCapture = takePictureInMemory()
        val decodeTargetEdge = maxImageKb?.let { targetMaxEdgeForKb(it) } ?: ORIGINAL_MAX_EDGE_PX
        return withContext(Dispatchers.Default) {
            val upright = decodeToUprightBitmap(rawCapture, decodeTargetEdge)
            try {
                ImagePayloadEncoder.encodeBitmap(upright, maxImageKb = maxImageKb)
            } finally {
                if (!upright.isRecycled) {
                    upright.recycle()
                }
            }
        }
    }

    override suspend fun captureBitmapForCrop(): Bitmap {
        val rawCapture = takePictureInMemory()
        return withContext(Dispatchers.Default) {
            val upright = decodeToUprightBitmap(rawCapture, ORIGINAL_MAX_EDGE_PX)
            val scaled = ImagePayloadEncoder.scaleBitmapToMaxEdge(upright, ORIGINAL_MAX_EDGE_PX)
            if (scaled !== upright && !upright.isRecycled) {
                upright.recycle()
            }
            scaled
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

    private fun decodeToUprightBitmap(raw: RawCapturedFrame, decodeTargetEdge: Int): Bitmap {
        var decoded: Bitmap? = raw.fallbackBitmap
        try {
            if (decoded == null && raw.jpegBytes != null) {
                try {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(raw.jpegBytes, 0, raw.jpegBytes.size, bounds)
                    val sampleSize = ImagePayloadEncoder.computeInSampleSize(
                        bounds.outWidth,
                        bounds.outHeight,
                        decodeTargetEdge,
                    )
                    val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
                    decoded = BitmapFactory.decodeByteArray(raw.jpegBytes, 0, raw.jpegBytes.size, decodeOpts)
                        ?: error("Failed to decode captured JPEG frame")
                } finally {
                    // Wipe raw JPEG immediately after decoding so compressed + uncompressed frames don't co-reside.
                    Arrays.fill(raw.jpegBytes, 0.toByte())
                }
            }

            val base = decoded ?: error("Captured frame was empty")
            return if (raw.rotationDegrees != 0) {
                val matrix = Matrix().apply { postRotate(raw.rotationDegrees.toFloat()) }
                val rotated = Bitmap.createBitmap(base, 0, 0, base.width, base.height, matrix, true)
                if (rotated !== base && !base.isRecycled) {
                    base.recycle()
                }
                rotated
            } else {
                base
            }
        } catch (t: Throwable) {
            raw.jpegBytes?.let { Arrays.fill(it, 0.toByte()) }
            decoded?.takeIf { !it.isRecycled }?.recycle()
            throw t
        }
    }
}

package com.lanclip.app.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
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
        return try {
            withContext(Dispatchers.Default) {
                val upright = decodeToUprightBitmap(rawCapture, decodeTargetEdge)
                try {
                    ImagePayloadEncoder.encodeBitmap(upright, maxImageKb = maxImageKb)
                } finally {
                    if (!upright.isRecycled) {
                        upright.recycle()
                    }
                }
            }
        } finally {
            rawCapture.wipeCompressed()
            rawCapture.recycleFallbackIfUnused()
        }
    }

    override suspend fun captureBitmapForCrop(): Bitmap {
        val rawCapture = takePictureInMemory()
        var handedOff = false
        return try {
            withContext(Dispatchers.Default) {
                val upright = decodeToUprightBitmap(rawCapture, ORIGINAL_MAX_EDGE_PX)
                val scaled = ImagePayloadEncoder.scaleBitmapToMaxEdge(upright, ORIGINAL_MAX_EDGE_PX)
                if (scaled !== upright && !upright.isRecycled) {
                    upright.recycle()
                }
                handedOff = true
                scaled
            }
        } finally {
            rawCapture.wipeCompressed()
            if (!handedOff) {
                rawCapture.recycleFallbackIfUnused()
            }
        }
    }

    private class RawCapturedFrame(
        val jpegBytes: ByteArray?,
        val fallbackBitmap: Bitmap?,
        val rotationDegrees: Int,
        val cropRect: Rect,
        val proxyWidth: Int,
        val proxyHeight: Int,
    ) {
        fun wipeCompressed() {
            jpegBytes?.let { Arrays.fill(it, 0.toByte()) }
        }

        fun recycleFallbackIfUnused() {
            if (fallbackBitmap != null && !fallbackBitmap.isRecycled) {
                fallbackBitmap.recycle()
            }
        }
    }

    private suspend fun takePictureInMemory(): RawCapturedFrame =
        suspendCancellableCoroutine { cont ->
            imageCapture.takePicture(
                captureExecutor,
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        try {
                            if (!cont.isActive) return
                            val rotation = image.imageInfo.rotationDegrees
                            val cropRect = Rect(image.cropRect)
                            val proxyW = image.width
                            val proxyH = image.height
                            if (image.format == ImageFormat.JPEG && image.planes.isNotEmpty()) {
                                val buf = image.planes[0].buffer
                                val bytes = ByteArray(buf.remaining())
                                buf[bytes]
                                cont.resume(RawCapturedFrame(bytes, null, rotation, cropRect, proxyW, proxyH))
                            } else {
                                val bmp = image.toBitmap()
                                cont.resume(RawCapturedFrame(null, bmp, rotation, cropRect, proxyW, proxyH))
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
        var cropped: Bitmap? = null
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

            val viewportCrop = CropGeometry.normalizeCapturedCropRect(
                cropLeft = raw.cropRect.left,
                cropTop = raw.cropRect.top,
                cropRight = raw.cropRect.right,
                cropBottom = raw.cropRect.bottom,
                proxyWidth = raw.proxyWidth,
                proxyHeight = raw.proxyHeight,
                targetWidth = base.width,
                targetHeight = base.height,
            )
            val croppedBase = if (viewportCrop != null) {
                Bitmap.createBitmap(
                    base,
                    viewportCrop.left,
                    viewportCrop.top,
                    viewportCrop.width,
                    viewportCrop.height,
                ).also {
                    cropped = it
                    if (it !== base && !base.isRecycled) {
                        base.recycle()
                        decoded = null
                    }
                }
            } else {
                base
            }

            return if (raw.rotationDegrees != 0) {
                val matrix = Matrix().apply { postRotate(raw.rotationDegrees.toFloat()) }
                val rotated = Bitmap.createBitmap(
                    croppedBase,
                    0,
                    0,
                    croppedBase.width,
                    croppedBase.height,
                    matrix,
                    true,
                )
                if (rotated !== croppedBase && !croppedBase.isRecycled) {
                    croppedBase.recycle()
                }
                rotated
            } else {
                croppedBase
            }
        } catch (t: Throwable) {
            raw.jpegBytes?.let { Arrays.fill(it, 0.toByte()) }
            cropped?.takeIf { !it.isRecycled }?.recycle()
            decoded?.takeIf { !it.isRecycled }?.recycle()
            throw t
        }
    }
}

package com.lanclip.app.camera

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import androidx.exifinterface.media.ExifInterface
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import com.lanclip.app.crypto.FrameCipher
import java.io.ByteArrayOutputStream
import java.util.Arrays
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Shared JPEG encoding, adaptive KB budget compression, alpha white-compositing, and
 * cropping helpers shared by CameraX captures and Gallery shared images.
 */
object ImagePayloadEncoder {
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

    /**
     * Applies [cropRect] (when non-full) and [rotationDegrees] (clockwise 0/90/180/270),
     * composites transparent images onto opaque white to match the Windows clipboard behavior,
     * and encodes to JPEG honoring [maxImageKb]. Caller owns [source] lifecycle.
     */
    fun encodeBitmap(
        source: Bitmap,
        maxImageKb: Int? = null,
        cropRect: NormalizedCropRect = NormalizedCropRect.FULL,
        rotationDegrees: Int = 0,
    ): ImagePayload {
        var cropped: Bitmap? = null
        var rotated: Bitmap? = null
        var flattened: Bitmap? = null
        try {
            val deg = CropGeometry.normalizeRotationDegrees(rotationDegrees)
            val (rotW, rotH) = CropGeometry.rotatedDimensions(source.width, source.height, deg)

            val croppedUnrotated = if (!cropRect.isFull) {
                val pxInRotated = cropRect.toPixelRect(rotW, rotH)
                val pxInSource = CropGeometry.unrotatePixelCropRect(
                    rotatedRect = pxInRotated,
                    sourceWidth = source.width,
                    sourceHeight = source.height,
                    rotationDegrees = deg,
                )
                if (
                    pxInSource.left == 0 &&
                    pxInSource.top == 0 &&
                    pxInSource.width == source.width &&
                    pxInSource.height == source.height
                ) {
                    source
                } else {
                    Bitmap.createBitmap(
                        source,
                        pxInSource.left,
                        pxInSource.top,
                        pxInSource.width,
                        pxInSource.height,
                    ).also { cropped = it }
                }
            } else {
                source
            }

            val opaque = if (croppedUnrotated.hasAlpha()) {
                val (outW, outH) = CropGeometry.rotatedDimensions(
                    croppedUnrotated.width,
                    croppedUnrotated.height,
                    deg,
                )
                val whiteBg = createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(whiteBg)
                canvas.drawColor(Color.WHITE)
                if (deg != 0) {
                    val matrix = Matrix().apply {
                        postRotate(deg.toFloat())
                        when (deg) {
                            90 -> postTranslate(croppedUnrotated.height.toFloat(), 0f)
                            180 -> postTranslate(
                                croppedUnrotated.width.toFloat(),
                                croppedUnrotated.height.toFloat(),
                            )
                            270 -> postTranslate(0f, croppedUnrotated.width.toFloat())
                        }
                    }
                    canvas.drawBitmap(croppedUnrotated, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
                } else {
                    canvas.drawBitmap(croppedUnrotated, 0f, 0f, null)
                }
                flattened = whiteBg
                whiteBg
            } else if (deg != 0) {
                val matrix = Matrix().apply { postRotate(deg.toFloat()) }
                val outBmp = Bitmap.createBitmap(
                    croppedUnrotated,
                    0,
                    0,
                    croppedUnrotated.width,
                    croppedUnrotated.height,
                    matrix,
                    true,
                )
                if (outBmp !== croppedUnrotated) {
                    rotated = outBmp
                }
                outBmp
            } else {
                croppedUnrotated
            }

            val longest = max(opaque.width, opaque.height)
            val jpegBytes = if (maxImageKb == null) {
                val scaledOriginal = scaleBitmapToMaxEdge(opaque, ORIGINAL_MAX_EDGE_PX)
                try {
                    compressJpeg(scaledOriginal, ORIGINAL_JPEG_QUALITY)
                } finally {
                    if (scaledOriginal !== opaque && !scaledOriginal.isRecycled) {
                        scaledOriginal.recycle()
                    }
                }
            } else {
                var cachedScaledEdge = -1
                var cachedScaledBitmap: Bitmap? = null
                try {
                    fitWithinByteBudget(longest, maxImageKb) { edge, quality ->
                        val bmpForEncode = if (edge < longest) {
                            val existing = cachedScaledBitmap
                            if (existing == null || cachedScaledEdge != edge) {
                                existing?.takeIf { !it.isRecycled }?.recycle()
                                val newlyScaled = scaleBitmapToMaxEdge(opaque, edge)
                                cachedScaledBitmap = newlyScaled
                                cachedScaledEdge = edge
                                newlyScaled
                            } else {
                                existing
                            }
                        } else {
                            opaque
                        }
                        compressJpeg(bmpForEncode, quality)
                    }
                } finally {
                    val leftover = cachedScaledBitmap
                    if (leftover != null && leftover !== opaque && !leftover.isRecycled) {
                        leftover.recycle()
                    }
                }
            }

            return ImagePayload(jpegBytes, FrameCipher.FLAG_JPEG)
        } finally {
            flattened?.takeIf { !it.isRecycled }?.recycle()
            rotated?.takeIf { !it.isRecycled }?.recycle()
            cropped?.takeIf { !it.isRecycled }?.recycle()
        }
    }

    fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }
        val transformed = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (transformed !== bitmap && !bitmap.isRecycled) {
            bitmap.recycle()
        }
        return transformed
    }

    fun scaleBitmapToMaxEdge(source: Bitmap, maxEdge: Int): Bitmap {
        val longest = max(source.width, source.height)
        if (longest <= maxEdge) return source
        val ratio = maxEdge.toFloat() / longest.toFloat()
        val targetW = (source.width * ratio).roundToInt().coerceAtLeast(1)
        val targetH = (source.height * ratio).roundToInt().coerceAtLeast(1)
        return source.scale(targetW, targetH)
    }

    fun computeInSampleSize(width: Int, height: Int, maxEdge: Int): Int {
        var inSampleSize = 1
        var longest = max(width, height)
        while (longest / 2 >= maxEdge) {
            inSampleSize *= 2
            longest /= 2
        }
        return inSampleSize
    }

    private fun compressJpeg(bitmap: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream(128 * 1024)
        check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
            "JPEG compression failed"
        }
        return out.toByteArray()
    }
}

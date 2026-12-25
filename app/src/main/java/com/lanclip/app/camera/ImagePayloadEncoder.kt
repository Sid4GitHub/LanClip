package com.lanclip.app.camera

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import androidx.exifinterface.media.ExifInterface
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import androidx.core.graphics.withMatrix
import androidx.core.graphics.withTranslation
import com.lanclip.app.crypto.FrameCipher
import java.io.OutputStream
import java.util.Arrays
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Shared JPEG encoding, adaptive KB budget compression, alpha white-compositing, and
 * cropping helpers shared by CameraX captures and Gallery shared images.
 */
object ImagePayloadEncoder {
    const val ORIGINAL_MAX_EDGE_PX = 4096
    const val ORIGINAL_JPEG_QUALITY = 90
    const val MIN_SCALED_EDGE_PX = 320

    /** About 128 MB and 68 MB as ARGB_8888. The smaller one still fits a 4096 x 4096 image. */
    const val DEFAULT_MAX_DECODE_PIXELS = 32_000_000L
    const val LOW_MEMORY_MAX_DECODE_PIXELS = 17_000_000L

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
            // File size follows the pixel count, so skip sizes that even the lowest quality cannot fit.
            val lowestQualitySize = bestBytes?.size ?: maxBytes
            val scale = min(0.8f, sqrt(maxBytes.toFloat() / lowestQualitySize))
            val nextEdge = (currentEdge * scale).roundToInt().coerceIn(MIN_SCALED_EDGE_PX, currentEdge - 1)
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
        strokes: List<BrushStroke> = emptyList(),
    ): ImagePayload {
        require(!source.isRecycled) { "Source bitmap is recycled" }
        require(source.config != Bitmap.Config.HARDWARE) {
            "Hardware bitmaps cannot be encoded on a software Canvas"
        }
        var cropped: Bitmap? = null
        var painted: Bitmap? = null
        var rotated: Bitmap? = null
        var flattened: Bitmap? = null
        try {
            val deg = CropGeometry.normalizeRotationDegrees(rotationDegrees)
            val (rotW, rotH) = CropGeometry.rotatedDimensions(source.width, source.height, deg)

            var cropOffsetLeft = 0
            var cropOffsetTop = 0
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
                    cropOffsetLeft = pxInSource.left
                    cropOffsetTop = pxInSource.top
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

            val hasStrokes = strokes.any { it.points.isNotEmpty() }
            val opaque = if (hasStrokes) {
                // Single-pass crop-paint-rotate into one ARGB_8888 bitmap (avoids extra rotated copy)
                val (outW, outH) = CropGeometry.rotatedDimensions(
                    croppedUnrotated.width,
                    croppedUnrotated.height,
                    deg,
                )
                val working = createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                painted = working
                val canvas = Canvas(working)
                if (croppedUnrotated.hasAlpha()) {
                    canvas.drawColor(Color.WHITE)
                }
                val matrix = Matrix().apply {
                    if (deg != 0) {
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
                }
                canvas.withMatrix(matrix) {
                    drawBitmap(
                        croppedUnrotated,
                        0f,
                        0f,
                        if (deg != 0) Paint(Paint.FILTER_BITMAP_FLAG) else null,
                    )
                    drawBrushStrokes(
                        canvas = this,
                        strokes = strokes,
                        sourceWidth = source.width,
                        sourceHeight = source.height,
                        offsetLeftPx = cropOffsetLeft,
                        offsetTopPx = cropOffsetTop,
                    )
                }
                // Release intermediate cropped bitmap early before scaling/JPEG compression
                cropped?.takeIf { !it.isRecycled }?.recycle()
                cropped = null
                working
            } else if (croppedUnrotated.hasAlpha()) {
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
            painted?.takeIf { !it.isRecycled }?.recycle()
            cropped?.takeIf { !it.isRecycled }?.recycle()
        }
    }

    private fun drawBrushStrokes(
        canvas: Canvas,
        strokes: List<BrushStroke>,
        sourceWidth: Int,
        sourceHeight: Int,
        offsetLeftPx: Int,
        offsetTopPx: Int,
    ) {
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        val path = Path()
        val w = sourceWidth.toFloat()
        val h = sourceHeight.toFloat()

        canvas.withTranslation(-offsetLeftPx.toFloat(), -offsetTopPx.toFloat()) {
            for (stroke in strokes) {
                val pts = stroke.points.filter { it.x.isFinite() && it.y.isFinite() }
                if (pts.isEmpty()) continue
                val opaqueColor = stroke.colorArgb or Color.BLACK
                val sw = BrushGeometry.strokeWidthPx(
                    widthFraction = stroke.widthFraction,
                    sourceWidth = sourceWidth,
                    sourceHeight = sourceHeight,
                )
                if (pts.size == 1) {
                    dotPaint.color = opaqueColor
                    drawCircle(pts[0].x * w, pts[0].y * h, sw / 2f, dotPaint)
                } else {
                    path.reset()
                    path.moveTo(pts[0].x * w, pts[0].y * h)
                    if (pts.size == 2) {
                        path.lineTo(pts[1].x * w, pts[1].y * h)
                    } else {
                        for (i in 1 until pts.size - 1) {
                            val currX = pts[i].x * w
                            val currY = pts[i].y * h
                            val midX = (currX + pts[i + 1].x * w) / 2f
                            val midY = (currY + pts[i + 1].y * h) / 2f
                            path.quadTo(currX, currY, midX, midY)
                        }
                        val last = pts.last()
                        path.lineTo(last.x * w, last.y * h)
                    }
                    strokePaint.color = opaqueColor
                    strokePaint.strokeWidth = sw
                    drawPath(path, strokePaint)
                }
            }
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

    /** Most pixels a decode may allocate. Lowered at startup on devices with little memory. */
    @Volatile
    var maxDecodePixels: Long = DEFAULT_MAX_DECODE_PIXELS

    /** Smallest power-of-two sample that reaches [maxEdge] and stays within [maxPixels]. */
    fun computeInSampleSize(
        width: Int,
        height: Int,
        maxEdge: Int,
        maxPixels: Long = maxDecodePixels,
    ): Int {
        var inSampleSize = 1
        var longest = max(width, height)
        while (
            longest / 2 >= maxEdge ||
            (width.toLong() / inSampleSize) * (height.toLong() / inSampleSize) > maxPixels
        ) {
            inSampleSize *= 2
            longest /= 2
        }
        return inSampleSize
    }

    /** Runs [decode] once more at double the sample size if the first try runs out of memory. */
    internal inline fun <T> retrySmallerOnOutOfMemory(sampleSize: Int, decode: (Int) -> T): T =
        try {
            decode(sampleSize)
        } catch (_: OutOfMemoryError) {
            decode(sampleSize * 2)
        }

    private fun compressJpeg(bitmap: Bitmap, quality: Int): ByteArray {
        val out = WipingOutputStream(128 * 1024)
        try {
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                "JPEG compression failed"
            }
            return out.toByteArray()
        } finally {
            out.wipe()
        }
    }
}

/** Like [java.io.ByteArrayOutputStream], but leaves no photo data behind when it grows or is done with. */
internal class WipingOutputStream(initialSize: Int) : OutputStream() {
    private var buffer = ByteArray(initialSize.coerceAtLeast(1))
    private var size = 0

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (size + len > buffer.size) {
            val old = buffer
            buffer = old.copyOf(max(old.size * 2, size + len))
            Arrays.fill(old, 0.toByte())
        }
        System.arraycopy(b, off, buffer, size, len)
        size += len
    }

    fun toByteArray(): ByteArray = buffer.copyOf(size)

    fun wipe() {
        Arrays.fill(buffer, 0.toByte())
        size = 0
    }
}

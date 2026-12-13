package com.lanclip.app.camera

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Resolution-independent normalized crop rectangle within [0f, 1f] bounds.
 */
data class NormalizedCropRect(
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 1f,
    val bottom: Float = 1f,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top

    val isFull: Boolean
        get() = abs(left) < 0.001f &&
            abs(top) < 0.001f &&
            abs(right - 1f) < 0.001f &&
            abs(bottom - 1f) < 0.001f

    fun toPixelRect(bitmapWidth: Int, bitmapHeight: Int): PixelCropRect {
        val safeW = bitmapWidth.coerceAtLeast(1)
        val safeH = bitmapHeight.coerceAtLeast(1)
        val pxLeft = (left.coerceIn(0f, 1f) * safeW).roundToInt().coerceIn(0, safeW - 1)
        val pxTop = (top.coerceIn(0f, 1f) * safeH).roundToInt().coerceIn(0, safeH - 1)
        val pxRight = (right.coerceIn(0f, 1f) * safeW).roundToInt().coerceIn(pxLeft + 1, safeW)
        val pxBottom = (bottom.coerceIn(0f, 1f) * safeH).roundToInt().coerceIn(pxTop + 1, safeH)
        return PixelCropRect(
            left = pxLeft,
            top = pxTop,
            width = (pxRight - pxLeft).coerceAtLeast(1),
            height = (pxBottom - pxTop).coerceAtLeast(1),
        )
    }

    fun rotate90Clockwise(): NormalizedCropRect = NormalizedCropRect(
        left = (1f - bottom).coerceIn(0f, 1f),
        top = left.coerceIn(0f, 1f),
        right = (1f - top).coerceIn(0f, 1f),
        bottom = right.coerceIn(0f, 1f),
    )

    fun rotate90CounterClockwise(): NormalizedCropRect = NormalizedCropRect(
        left = top.coerceIn(0f, 1f),
        top = (1f - right).coerceIn(0f, 1f),
        right = bottom.coerceIn(0f, 1f),
        bottom = (1f - left).coerceIn(0f, 1f),
    )

    companion object {
        val FULL = NormalizedCropRect(0f, 0f, 1f, 1f)
    }
}

data class PixelCropRect(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
)

enum class CropDragHandle {
    NONE,
    TOP_LEFT,
    TOP_RIGHT,
    BOTTOM_LEFT,
    BOTTOM_RIGHT,
    LEFT_EDGE,
    RIGHT_EDGE,
    TOP_EDGE,
    BOTTOM_EDGE,
    MOVE,
}

object CropGeometry {
    const val MIN_CROP_FRACTION = 0.08f

    fun normalizeRotationDegrees(degrees: Int): Int {
        return when (((degrees % 360) + 360) % 360) {
            90, 180, 270 -> ((degrees % 360) + 360) % 360
            else -> 0
        }
    }

    fun rotatedDimensions(sourceWidth: Int, sourceHeight: Int, rotationDegrees: Int): Pair<Int, Int> {
        val w = sourceWidth.coerceAtLeast(1)
        val h = sourceHeight.coerceAtLeast(1)
        return if (normalizeRotationDegrees(rotationDegrees) % 180 != 0) {
            h to w
        } else {
            w to h
        }
    }

    fun unrotatePixelCropRect(
        rotatedRect: PixelCropRect,
        sourceWidth: Int,
        sourceHeight: Int,
        rotationDegrees: Int,
    ): PixelCropRect {
        val w = sourceWidth.coerceAtLeast(1)
        val h = sourceHeight.coerceAtLeast(1)
        val raw = when (normalizeRotationDegrees(rotationDegrees)) {
            90 -> PixelCropRect(
                left = rotatedRect.top,
                top = h - (rotatedRect.left + rotatedRect.width),
                width = rotatedRect.height,
                height = rotatedRect.width,
            )
            180 -> PixelCropRect(
                left = w - (rotatedRect.left + rotatedRect.width),
                top = h - (rotatedRect.top + rotatedRect.height),
                width = rotatedRect.width,
                height = rotatedRect.height,
            )
            270 -> PixelCropRect(
                left = w - (rotatedRect.top + rotatedRect.height),
                top = rotatedRect.left,
                width = rotatedRect.height,
                height = rotatedRect.width,
            )
            else -> rotatedRect
        }
        val clampedLeft = raw.left.coerceIn(0, w - 1)
        val clampedTop = raw.top.coerceIn(0, h - 1)
        val clampedW = raw.width.coerceIn(1, w - clampedLeft)
        val clampedH = raw.height.coerceIn(1, h - clampedTop)
        return PixelCropRect(clampedLeft, clampedTop, clampedW, clampedH)
    }

    /**
     * Maps CameraX `ImageProxy.cropRect` (in [proxyWidth] x [proxyHeight] coordinates) onto an
     * optionally subsampled decoded bitmap ([targetWidth] x [targetHeight]). Returns null if the
     * crop covers the entire frame or dimensions are invalid.
     */
    fun normalizeCapturedCropRect(
        cropLeft: Int,
        cropTop: Int,
        cropRight: Int,
        cropBottom: Int,
        proxyWidth: Int,
        proxyHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
    ): PixelCropRect? {
        if (proxyWidth <= 0 || proxyHeight <= 0 || targetWidth <= 0 || targetHeight <= 0) {
            return null
        }
        val cLeft = cropLeft.coerceIn(0, proxyWidth - 1)
        val cTop = cropTop.coerceIn(0, proxyHeight - 1)
        val cRight = cropRight.coerceIn(cLeft + 1, proxyWidth)
        val cBottom = cropBottom.coerceIn(cTop + 1, proxyHeight)
        if (cLeft == 0 && cTop == 0 && cRight == proxyWidth && cBottom == proxyHeight) {
            return null
        }

        val scaleX = targetWidth.toFloat() / proxyWidth.toFloat()
        val scaleY = targetHeight.toFloat() / proxyHeight.toFloat()
        val tLeft = (cLeft * scaleX).roundToInt().coerceIn(0, targetWidth - 1)
        val tTop = (cTop * scaleY).roundToInt().coerceIn(0, targetHeight - 1)
        val tRight = (cRight * scaleX).roundToInt().coerceIn(tLeft + 1, targetWidth)
        val tBottom = (cBottom * scaleY).roundToInt().coerceIn(tTop + 1, targetHeight)
        val tW = (tRight - tLeft).coerceAtLeast(1)
        val tH = (tBottom - tTop).coerceAtLeast(1)
        if (tLeft == 0 && tTop == 0 && tW == targetWidth && tH == targetHeight) {
            return null
        }
        return PixelCropRect(tLeft, tTop, tW, tH)
    }

    fun applyDrag(
        rect: NormalizedCropRect,
        handle: CropDragHandle,
        deltaNormX: Float,
        deltaNormY: Float,
        minFraction: Float = MIN_CROP_FRACTION,
    ): NormalizedCropRect {
        if (handle == CropDragHandle.NONE) return rect
        val dx = if (deltaNormX.isFinite()) deltaNormX else 0f
        val dy = if (deltaNormY.isFinite()) deltaNormY else 0f
        val minSpan = minFraction.coerceIn(0.02f, 0.9f)

        return when (handle) {
            CropDragHandle.MOVE -> {
                val w = rect.width.coerceIn(minSpan, 1f)
                val h = rect.height.coerceIn(minSpan, 1f)
                val newLeft = (rect.left + dx).coerceIn(0f, 1f - w)
                val newTop = (rect.top + dy).coerceIn(0f, 1f - h)
                NormalizedCropRect(
                    left = newLeft,
                    top = newTop,
                    right = newLeft + w,
                    bottom = newTop + h,
                )
            }
            CropDragHandle.LEFT_EDGE -> rect.copy(
                left = (rect.left + dx).coerceIn(0f, rect.right - minSpan),
            )
            CropDragHandle.RIGHT_EDGE -> rect.copy(
                right = (rect.right + dx).coerceIn(rect.left + minSpan, 1f),
            )
            CropDragHandle.TOP_EDGE -> rect.copy(
                top = (rect.top + dy).coerceIn(0f, rect.bottom - minSpan),
            )
            CropDragHandle.BOTTOM_EDGE -> rect.copy(
                bottom = (rect.bottom + dy).coerceIn(rect.top + minSpan, 1f),
            )
            CropDragHandle.TOP_LEFT -> NormalizedCropRect(
                left = (rect.left + dx).coerceIn(0f, rect.right - minSpan),
                top = (rect.top + dy).coerceIn(0f, rect.bottom - minSpan),
                right = rect.right,
                bottom = rect.bottom,
            )
            CropDragHandle.TOP_RIGHT -> NormalizedCropRect(
                left = rect.left,
                top = (rect.top + dy).coerceIn(0f, rect.bottom - minSpan),
                right = (rect.right + dx).coerceIn(rect.left + minSpan, 1f),
                bottom = rect.bottom,
            )
            CropDragHandle.BOTTOM_LEFT -> NormalizedCropRect(
                left = (rect.left + dx).coerceIn(0f, rect.right - minSpan),
                top = rect.top,
                right = rect.right,
                bottom = (rect.bottom + dy).coerceIn(rect.top + minSpan, 1f),
            )
            CropDragHandle.BOTTOM_RIGHT -> NormalizedCropRect(
                left = rect.left,
                top = rect.top,
                right = (rect.right + dx).coerceIn(rect.left + minSpan, 1f),
                bottom = (rect.bottom + dy).coerceIn(rect.top + minSpan, 1f),
            )
        }
    }
}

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

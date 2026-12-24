package com.lanclip.app.camera

import java.util.Locale
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

data class NormalizedPoint(
    val x: Float,
    val y: Float,
)

data class BrushStroke(
    val points: List<NormalizedPoint>,
    val colorArgb: Int,
    val widthFraction: Float,
)

data class CropEditSnapshot(
    val cropRect: NormalizedCropRect,
    val rotationDegrees: Int,
    val strokes: List<BrushStroke>,
)

object BrushGeometry {
    const val MAX_UNDO_STEPS = 50
    const val MAX_CUSTOM_SWATCHES = 2
    const val MAX_STROKES = 200
    const val MAX_POINTS_PER_STROKE = 2000

    // Screen-relative sizing (fraction of fitted image's shorter edge at 1x zoom)
    const val MIN_SCREEN_WIDTH_FRACTION = 0.012f
    const val DEFAULT_SCREEN_WIDTH_FRACTION = 0.045f
    const val MAX_SCREEN_WIDTH_FRACTION = 0.180f

    // Stored canvas-space clamp (allows tight 10% crop + 5x zoom micro-strokes down to ~0.00024)
    const val MIN_CANVAS_WIDTH_FRACTION = 0.0002f
    const val MAX_CANVAS_WIDTH_FRACTION = 0.200f

    const val MIN_ZOOM = 1f
    const val MAX_ZOOM = 5f
    const val MAX_EFFECTIVE_ZOOM = 50f
    const val BASE_MIN_POINT_DISTANCE_NORM = 0.002f

    /**
     * Preset opaque ARGB colors: White (default whitener) + 3 Uni-ball Air Micro ink shades
     * sampled from the user's reference notebook photo under indoor lighting.
     */
    val PRESET_COLORS_ARGB: List<Int> = listOf(
        0xFFFFFFFF.toInt(), // White (whitener)
        0xFF171513.toInt(), // Uni-ball Air Micro Black
        0xFF3C5CA4.toInt(), // Uni-ball Air Micro Blue
        0xFFBF481C.toInt(), // Uni-ball Air Micro Red
    )

    fun sanitizeUnit(value: Float): Float =
        if (value.isFinite()) value.coerceIn(0f, 1f) else 0f

    /** Guards pinch zoom factors against NaN/0/Infinity when two fingers overlap. */
    fun sanitizeZoomChange(zoomChange: Float): Float =
        if (zoomChange.isFinite() && zoomChange > 0f) {
            zoomChange.coerceIn(0.2f, 5f)
        } else {
            1f
        }

    /** Maps normalized slider position [0, 1] logarithmically to screen-relative brush fraction. */
    fun sliderToScreenWidthFraction(sliderValue: Float): Float {
        val t = sanitizeUnit(sliderValue).toDouble()
        val ratio = (MAX_SCREEN_WIDTH_FRACTION / MIN_SCREEN_WIDTH_FRACTION).toDouble()
        return (MIN_SCREEN_WIDTH_FRACTION * ratio.pow(t)).toFloat()
            .coerceIn(MIN_SCREEN_WIDTH_FRACTION, MAX_SCREEN_WIDTH_FRACTION)
    }

    /** Inverse of [sliderToScreenWidthFraction] for initializing the slider thumb. */
    fun screenWidthFractionToSlider(widthFraction: Float): Float {
        val clamped = widthFraction.coerceIn(MIN_SCREEN_WIDTH_FRACTION, MAX_SCREEN_WIDTH_FRACTION)
        val num = ln((clamped / MIN_SCREEN_WIDTH_FRACTION).toDouble())
        val den = ln((MAX_SCREEN_WIDTH_FRACTION / MIN_SCREEN_WIDTH_FRACTION).toDouble())
        return (num / den).toFloat().coerceIn(0f, 1f)
    }

    /**
     * Converts screen-relative brush width into zoom- and crop-viewport-compensated canvas-space width.
     * [viewportToFullRatio] is `min(viewportW, viewportH) / min(fullImageW, fullImageH)`.
     */
    fun screenToCanvasWidthFraction(
        screenWidthFraction: Float,
        zoomScale: Float,
        viewportToFullRatio: Float = 1f,
    ): Float {
        val safeZoom = if (zoomScale.isFinite()) zoomScale.coerceIn(MIN_ZOOM, MAX_ZOOM) else 1f
        val safeRatio = if (viewportToFullRatio.isFinite()) {
            viewportToFullRatio.coerceIn(0.01f, 1f)
        } else {
            1f
        }
        return (screenWidthFraction * safeRatio / safeZoom)
            .coerceIn(MIN_CANVAS_WIDTH_FRACTION, MAX_CANVAS_WIDTH_FRACTION)
    }

    /**
     * Converts a normalized point in the displayed (clockwise-rotated) image
     * back to unrotated source [0, 1] coordinates. Matches [CropGeometry.unrotatePixelCropRect].
     */
    fun unrotatePoint(
        rotatedNormX: Float,
        rotatedNormY: Float,
        rotationDegrees: Int,
    ): NormalizedPoint {
        val rx = sanitizeUnit(rotatedNormX)
        val ry = sanitizeUnit(rotatedNormY)
        return when (CropGeometry.normalizeRotationDegrees(rotationDegrees)) {
            90 -> NormalizedPoint(x = ry, y = 1f - rx)
            180 -> NormalizedPoint(x = 1f - rx, y = 1f - ry)
            270 -> NormalizedPoint(x = 1f - ry, y = rx)
            else -> NormalizedPoint(x = rx, y = ry)
        }
    }

    /** Scales minimum point spacing inversely with effective zoom so zoomed/cropped strokes stay smooth. */
    fun shouldAppendPoint(
        last: NormalizedPoint,
        next: NormalizedPoint,
        effectiveZoom: Float = 1f,
    ): Boolean {
        val safeZoom = if (effectiveZoom.isFinite()) {
            effectiveZoom.coerceIn(MIN_ZOOM, MAX_EFFECTIVE_ZOOM)
        } else {
            1f
        }
        val minDist = BASE_MIN_POINT_DISTANCE_NORM / safeZoom
        return hypot(next.x - last.x, next.y - last.y) >= minDist
    }

    fun strokeWidthPx(
        widthFraction: Float,
        sourceWidth: Int,
        sourceHeight: Int,
    ): Float {
        val base = min(sourceWidth.coerceAtLeast(1), sourceHeight.coerceAtLeast(1)).toFloat()
        return widthFraction.coerceIn(MIN_CANVAS_WIDTH_FRACTION, MAX_CANVAS_WIDTH_FRACTION) * base
    }

    /**
     * Picks the 85th-percentile luminance pixel from a local sample patch, forced opaque.
     * Ignores dark ink strokes and isolated glare specks to match local paper lighting.
     */
    fun pickPaperColorArgb(samplesArgb: IntArray): Int {
        if (samplesArgb.isEmpty()) return PRESET_COLORS_ARGB.first()
        val sorted = sortByLuminanceOpaque(samplesArgb)
        val idx = ((sorted.size - 1) * 0.85f).roundToInt().coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    /**
     * Picks the median-luminance pixel from a tight local patch (e.g. 3x3), forced opaque.
     * Used by the '+' color picker to sample exact ink/surface colors without JPEG speckle noise.
     */
    fun pickExactColorArgb(samplesArgb: IntArray): Int {
        if (samplesArgb.isEmpty()) return PRESET_COLORS_ARGB.first()
        val sorted = sortByLuminanceOpaque(samplesArgb)
        return sorted[sorted.size / 2]
    }

    /** Adds a picked color to the custom swatch row (deduplicated, bounded FIFO). */
    fun addCustomColor(
        existing: List<Int>,
        colorArgb: Int,
        maxCount: Int = MAX_CUSTOM_SWATCHES,
    ): List<Int> {
        val opaque = colorArgb or 0xFF000000.toInt()
        val updated = existing.map { it or 0xFF000000.toInt() }.filter { it != opaque } + opaque
        val cap = maxCount.coerceAtLeast(1)
        return if (updated.size > cap) updated.drop(updated.size - cap) else updated
    }

    /** Encodes custom ARGB swatches to compact comma-separated hex strings for DataStore. */
    fun encodeCustomColors(colors: List<Int>): String =
        colors.takeLast(MAX_CUSTOM_SWATCHES).joinToString(",") {
            "%08X".format(Locale.US, it or 0xFF000000.toInt())
        }

    /** Parses comma-separated ARGB hex strings from DataStore, ignoring malformed or signed tokens. */
    fun decodeCustomColors(encoded: String?): List<Int> {
        if (encoded.isNullOrBlank()) return emptyList()
        val parsed = encoded.split(",").mapNotNull { raw ->
            val token = raw.trim()
            if (token.length !in 6..8 || !token.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
                return@mapNotNull null
            }
            token.toLongOrNull(16)?.toInt()?.or(0xFF000000.toInt())
        }
        return parsed.distinct().takeLast(MAX_CUSTOM_SWATCHES)
    }

    /** Appends an immutable edit snapshot while capping history at [maxSteps]. */
    fun pushUndoSnapshot(
        stack: List<CropEditSnapshot>,
        snapshot: CropEditSnapshot,
        maxSteps: Int = MAX_UNDO_STEPS,
    ): List<CropEditSnapshot> {
        val cap = maxSteps.coerceAtLeast(1)
        val appended = stack + snapshot
        return if (appended.size > cap) {
            appended.drop(appended.size - cap)
        } else {
            appended
        }
    }

    private fun sortByLuminanceOpaque(samplesArgb: IntArray): List<Int> =
        samplesArgb
            .map { it or 0xFF000000.toInt() }
            .sortedBy { color ->
                val r = (color ushr 16) and 0xFF
                val g = (color ushr 8) and 0xFF
                val b = color and 0xFF
                0.299 * r + 0.587 * g + 0.114 * b
            }
}

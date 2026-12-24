package com.lanclip.app

import com.lanclip.app.camera.BrushGeometry
import com.lanclip.app.camera.BrushStroke
import com.lanclip.app.camera.CropEditSnapshot
import com.lanclip.app.camera.CropGeometry
import com.lanclip.app.camera.NormalizedCropRect
import com.lanclip.app.camera.NormalizedPoint
import com.lanclip.app.camera.PixelCropRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrushGeometryTest {

    @Test
    fun presetColorsMatchWhitePlusThreeUniballAirMicroInks() {
        val presets = BrushGeometry.PRESET_COLORS_ARGB
        assertEquals(4, presets.size)
        assertEquals(0xFFFFFFFF.toInt(), presets[0]) // White (whitener)
        assertEquals(0xFF171513.toInt(), presets[1]) // Uni-ball Air Micro Black
        assertEquals(0xFF3C5CA4.toInt(), presets[2]) // Uni-ball Air Micro Blue
        assertEquals(0xFFBF481C.toInt(), presets[3]) // Uni-ball Air Micro Red
        assertTrue(presets.all { (it ushr 24) == 0xFF })
    }

    @Test
    fun unrotatePointMatchesCropGeometryAcrossAllQuarterTurns() {
        val srcW = 400
        val srcH = 300
        val rotNormX = 0.80f
        val rotNormY = 0.25f

        for (deg in listOf(0, 90, 180, 270)) {
            val pt = BrushGeometry.unrotatePoint(rotNormX, rotNormY, deg)
            val (rotW, rotH) = CropGeometry.rotatedDimensions(srcW, srcH, deg)
            val pxInRot = PixelCropRect(
                left = (rotNormX * rotW).toInt(),
                top = (rotNormY * rotH).toInt(),
                width = 1,
                height = 1,
            )
            val pxInSrc = CropGeometry.unrotatePixelCropRect(pxInRot, srcW, srcH, deg)
            assertEquals("x mismatch at $deg deg", pxInSrc.left / srcW.toFloat(), pt.x, 0.01f)
            assertEquals("y mismatch at $deg deg", pxInSrc.top / srcH.toFloat(), pt.y, 0.01f)
        }
    }

    @Test
    fun sanitizeUnitClampsAndHandlesNonFiniteValues() {
        assertEquals(0f, BrushGeometry.sanitizeUnit(Float.NaN), 0f)
        assertEquals(0f, BrushGeometry.sanitizeUnit(Float.POSITIVE_INFINITY), 0f)
        assertEquals(0f, BrushGeometry.sanitizeUnit(Float.NEGATIVE_INFINITY), 0f)
        assertEquals(0f, BrushGeometry.sanitizeUnit(-0.5f), 0f)
        assertEquals(1f, BrushGeometry.sanitizeUnit(1.5f), 0f)
        assertEquals(0.42f, BrushGeometry.sanitizeUnit(0.42f), 0.0001f)
    }

    @Test
    fun logarithmicSliderRoundTripsAndFavorsFineSizes() {
        for (t in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
            val width = BrushGeometry.sliderToScreenWidthFraction(t)
            val back = BrushGeometry.screenWidthFractionToSlider(width)
            assertEquals(t, back, 0.0001f)
        }

        val midWidth = BrushGeometry.sliderToScreenWidthFraction(0.5f)
        val linearMid = (BrushGeometry.MIN_SCREEN_WIDTH_FRACTION + BrushGeometry.MAX_SCREEN_WIDTH_FRACTION) / 2f
        assertTrue("midpoint $midWidth should be much finer than linear midpoint $linearMid", midWidth < linearMid * 0.6f)
        assertEquals(0.0465f, midWidth, 0.002f)
    }

    @Test
    fun screenToCanvasWidthScalesInverselyWithZoomAndCropViewport() {
        val screenFrac = 0.050f
        assertEquals(0.050f, BrushGeometry.screenToCanvasWidthFraction(screenFrac, 1f), 0.0001f)
        assertEquals(0.010f, BrushGeometry.screenToCanvasWidthFraction(screenFrac, 5f), 0.0001f)
        // Tight crop (25% viewport ratio) at 1x -> 4x finer canvas stroke matching preview ring
        assertEquals(
            0.0125f,
            BrushGeometry.screenToCanvasWidthFraction(screenFrac, zoomScale = 1f, viewportToFullRatio = 0.25f),
            0.0001f,
        )
        // Very tight crop (10% viewport ratio) at 5x zoom stays accurate above MIN_CANVAS_WIDTH_FRACTION (0.0002f)
        assertEquals(
            0.00024f,
            BrushGeometry.screenToCanvasWidthFraction(0.012f, zoomScale = 5f, viewportToFullRatio = 0.10f),
            0.00001f,
        )
        assertEquals(
            BrushGeometry.MIN_CANVAS_WIDTH_FRACTION,
            BrushGeometry.screenToCanvasWidthFraction(0.001f, zoomScale = 5f, viewportToFullRatio = 0.01f),
            0.00001f,
        )
        assertEquals(
            BrushGeometry.MAX_CANVAS_WIDTH_FRACTION,
            BrushGeometry.screenToCanvasWidthFraction(0.5f, 1f),
            0.0001f,
        )
        assertEquals(
            screenFrac,
            BrushGeometry.screenToCanvasWidthFraction(screenFrac, Float.NaN, Float.NaN),
            0.0001f,
        )
    }

    @Test
    fun shouldAppendPointScalesMinimumDistanceWithEffectiveZoom() {
        val a = NormalizedPoint(0.5f, 0.5f)
        val close = NormalizedPoint(0.5008f, 0.5f) // distance = 0.0008 < 0.002, > 0.0004 (at 5x)
        assertFalse(BrushGeometry.shouldAppendPoint(a, close, effectiveZoom = 1f))
        assertTrue(BrushGeometry.shouldAppendPoint(a, close, effectiveZoom = 5f))

        // Tight crop + pinch zoom (effectiveZoom = 20x -> minDist = 0.0001)
        val tiny = NormalizedPoint(0.5002f, 0.5f)
        assertFalse(BrushGeometry.shouldAppendPoint(a, tiny, effectiveZoom = 5f))
        assertTrue(BrushGeometry.shouldAppendPoint(a, tiny, effectiveZoom = 20f))
    }

    @Test
    fun strokeWidthPxUsesShorterEdgeRegardlessOfOrientation() {
        val land = BrushGeometry.strokeWidthPx(0.05f, 4000, 3000)
        val port = BrushGeometry.strokeWidthPx(0.05f, 3000, 4000)
        assertEquals(150f, land, 0.01f)
        assertEquals(150f, port, 0.01f)
    }

    @Test
    fun pickPaperColorIgnoresDarkInkAndIsolatedGlare() {
        val ink = 0xFF171513.toInt()
        val paper = 0xFFBFB3A1.toInt()
        val glare = 0xFFFFFFFF.toInt()
        val samples = IntArray(20) { i ->
            when {
                i < 7 -> ink
                i == 19 -> glare
                else -> paper
            }
        }
        assertEquals(paper, BrushGeometry.pickPaperColorArgb(samples))
        assertEquals(0xFFFFFFFF.toInt(), BrushGeometry.pickPaperColorArgb(intArrayOf()))
    }

    @Test
    fun pickExactColorFiltersSpeckleAndForcesOpacity() {
        val darkSpeck = 0x00000000
        val blueInk = 0x803C5CA4.toInt() // translucent input should be forced opaque
        val brightSpeck = 0xFFFFFFFF.toInt()
        val samples = intArrayOf(darkSpeck, blueInk, blueInk, blueInk, blueInk, blueInk, brightSpeck)
        assertEquals(0xFF3C5CA4.toInt(), BrushGeometry.pickExactColorArgb(samples))
        assertEquals(0xFFFFFFFF.toInt(), BrushGeometry.pickExactColorArgb(intArrayOf()))
    }

    @Test
    fun addCustomColorDeduplicatesPromotesAndCapsFifo() {
        val c1 = 0xFF112233.toInt()
        val c2 = 0xFF445566.toInt()
        val c3 = 0xFF778899.toInt()

        var list = BrushGeometry.addCustomColor(emptyList(), 0x55112233)
        assertEquals(listOf(c1), list)

        list = BrushGeometry.addCustomColor(list, c2)
        assertEquals(listOf(c1, c2), list)

        // Re-adding c1 promotes it without duplicating
        list = BrushGeometry.addCustomColor(list, c1)
        assertEquals(listOf(c2, c1), list)

        // Adding c3 drops oldest (c2) to keep max 2
        list = BrushGeometry.addCustomColor(list, c3)
        assertEquals(listOf(c1, c3), list)
    }

    @Test
    fun encodeDecodeCustomColorsRoundTripsAndIgnoresMalformedTokens() {
        val colors = listOf(0xFF3C5CA4.toInt(), 0xFF2E7D32.toInt())
        val encoded = BrushGeometry.encodeCustomColors(colors)
        assertEquals("FF3C5CA4,FF2E7D32", encoded)
        assertEquals(colors, BrushGeometry.decodeCustomColors(encoded))

        val messy = "bad, ,-123456,ABC,123456789,3C5CA4,FF2E7D32,FF3C5CA4,FFBF481C"
        val decoded = BrushGeometry.decodeCustomColors(messy)
        assertEquals(listOf(0xFF2E7D32.toInt(), 0xFFBF481C.toInt()), decoded)
        assertTrue(BrushGeometry.decodeCustomColors(null).isEmpty())
        assertTrue(BrushGeometry.decodeCustomColors("   ").isEmpty())
    }

    @Test
    fun sanitizeZoomChangeGuardsAgainstOverlapNaNAndInvalidValues() {
        assertEquals(1f, BrushGeometry.sanitizeZoomChange(Float.NaN), 0f)
        assertEquals(1f, BrushGeometry.sanitizeZoomChange(Float.POSITIVE_INFINITY), 0f)
        assertEquals(1f, BrushGeometry.sanitizeZoomChange(Float.NEGATIVE_INFINITY), 0f)
        assertEquals(1f, BrushGeometry.sanitizeZoomChange(0f), 0f)
        assertEquals(1f, BrushGeometry.sanitizeZoomChange(-2f), 0f)
        assertEquals(0.2f, BrushGeometry.sanitizeZoomChange(0.05f), 0.0001f)
        assertEquals(5f, BrushGeometry.sanitizeZoomChange(99f), 0.0001f)
        assertEquals(1.4f, BrushGeometry.sanitizeZoomChange(1.4f), 0.0001f)
    }

    @Test
    fun pushUndoSnapshotPreservesOrderAndCapsAtMaxSteps() {
        val stroke1 = BrushStroke(
            points = listOf(NormalizedPoint(0.1f, 0.1f)),
            colorArgb = BrushGeometry.PRESET_COLORS_ARGB.first(),
            widthFraction = 0.04f,
        )
        var stack = emptyList<CropEditSnapshot>()
        for (i in 0 until BrushGeometry.MAX_UNDO_STEPS + 5) {
            val snap = CropEditSnapshot(
                cropRect = NormalizedCropRect(0f, 0f, (i + 1) / 100f, 1f),
                rotationDegrees = (i % 4) * 90,
                strokes = if (i % 2 == 0) listOf(stroke1) else emptyList(),
            )
            stack = BrushGeometry.pushUndoSnapshot(stack, snap)
        }
        assertEquals(BrushGeometry.MAX_UNDO_STEPS, stack.size)
        // Oldest 5 entries (i=0..4) dropped -> first remaining is i=5 (right=0.06), last is i=54 (right=0.55)
        assertEquals(0.06f, stack.first().cropRect.right, 0.0001f)
        assertEquals(0.55f, stack.last().cropRect.right, 0.0001f)
    }
}

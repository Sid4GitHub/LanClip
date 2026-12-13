package com.lanclip.app

import com.lanclip.app.camera.CropDragHandle
import com.lanclip.app.camera.CropGeometry
import com.lanclip.app.camera.NormalizedCropRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CropGeometryTest {

    @Test
    fun cornerDragResizesAndEnforcesMinFraction() {
        val start = NormalizedCropRect.FULL
        assertTrue(start.isFull)

        val dragged = CropGeometry.applyDrag(
            rect = start,
            handle = CropDragHandle.TOP_LEFT,
            deltaNormX = 0.25f,
            deltaNormY = 0.20f,
        )
        assertFalse(dragged.isFull)
        assertEquals(0.25f, dragged.left, 0.0001f)
        assertEquals(0.20f, dragged.top, 0.0001f)
        assertEquals(1.0f, dragged.right, 0.0001f)
        assertEquals(1.0f, dragged.bottom, 0.0001f)

        // Pushing past right/bottom clamps strictly to MIN_CROP_FRACTION
        val clamped = CropGeometry.applyDrag(
            rect = dragged,
            handle = CropDragHandle.TOP_LEFT,
            deltaNormX = 0.99f,
            deltaNormY = 0.99f,
        )
        assertEquals(1.0f - CropGeometry.MIN_CROP_FRACTION, clamped.left, 0.0001f)
        assertEquals(1.0f - CropGeometry.MIN_CROP_FRACTION, clamped.top, 0.0001f)
    }

    @Test
    fun edgeAndMoveHandlesPreserveBoundsAndDimensions() {
        val cropped = NormalizedCropRect(0.2f, 0.3f, 0.7f, 0.8f)

        val moved = CropGeometry.applyDrag(
            rect = cropped,
            handle = CropDragHandle.MOVE,
            deltaNormX = 0.5f,
            deltaNormY = -0.5f,
        )
        // Clamps neatly at right=1.0 and top=0.0 while keeping 0.5x0.5 span
        assertEquals(0.5f, moved.width, 0.0001f)
        assertEquals(0.5f, moved.height, 0.0001f)
        assertEquals(1.0f, moved.right, 0.0001f)
        assertEquals(0.0f, moved.top, 0.0001f)

        val shrunkRight = CropGeometry.applyDrag(
            rect = cropped,
            handle = CropDragHandle.RIGHT_EDGE,
            deltaNormX = -0.15f,
            deltaNormY = 0.3f,
        )
        assertEquals(0.55f, shrunkRight.right, 0.0001f)
        assertEquals(0.3f, shrunkRight.top, 0.0001f)
        assertEquals(0.8f, shrunkRight.bottom, 0.0001f)
    }

    @Test
    fun toPixelRectConvertsNormalizedBoundsSafely() {
        val rect = NormalizedCropRect(0.25f, 0.5f, 0.75f, 1.0f)
        val px = rect.toPixelRect(1000, 800)
        assertEquals(250, px.left)
        assertEquals(400, px.top)
        assertEquals(500, px.width)
        assertEquals(400, px.height)

        val degenerate = NormalizedCropRect(1f, 1f, 1f, 1f).toPixelRect(100, 100)
        assertTrue(degenerate.width >= 1 && degenerate.height >= 1)
    }

    @Test
    fun rotate90ClockwiseFourTimesRestoresOriginalSelection() {
        val original = NormalizedCropRect(0.1f, 0.0f, 0.3f, 0.2f)
        val r90 = original.rotate90Clockwise()
        assertEquals(0.8f, r90.left, 0.0001f)
        assertEquals(0.1f, r90.top, 0.0001f)
        assertEquals(1.0f, r90.right, 0.0001f)
        assertEquals(0.3f, r90.bottom, 0.0001f)

        val r360 = r90.rotate90Clockwise().rotate90Clockwise().rotate90Clockwise()
        assertEquals(original.left, r360.left, 0.0001f)
        assertEquals(original.top, r360.top, 0.0001f)
        assertEquals(original.right, r360.right, 0.0001f)
        assertEquals(original.bottom, r360.bottom, 0.0001f)

        assertTrue(NormalizedCropRect.FULL.rotate90Clockwise().isFull)
    }

    @Test
    fun unrotatePixelCropRectMapsAllQuarterTurnsBackToSourceBounds() {
        val srcW = 400
        val srcH = 300

        // Full image rotated 90/270 swaps bounds cleanly back to 400x300
        val full90 = CropGeometry.unrotatePixelCropRect(
            rotatedRect = com.lanclip.app.camera.PixelCropRect(0, 0, srcH, srcW),
            sourceWidth = srcW,
            sourceHeight = srcH,
            rotationDegrees = 90,
        )
        assertEquals(0, full90.left)
        assertEquals(0, full90.top)
        assertEquals(srcW, full90.width)
        assertEquals(srcH, full90.height)

        // Region at top-right of 90° CW rotated view (x'=200..300, y'=0..100) came from top-left (x=0..100, y=0..100)
        val sub90 = CropGeometry.unrotatePixelCropRect(
            rotatedRect = com.lanclip.app.camera.PixelCropRect(200, 0, 100, 100),
            sourceWidth = srcW,
            sourceHeight = srcH,
            rotationDegrees = 90,
        )
        assertEquals(0, sub90.left)
        assertEquals(0, sub90.top)
        assertEquals(100, sub90.width)
        assertEquals(100, sub90.height)

        // 180° flips both axes
        val sub180 = CropGeometry.unrotatePixelCropRect(
            rotatedRect = com.lanclip.app.camera.PixelCropRect(300, 200, 100, 100),
            sourceWidth = srcW,
            sourceHeight = srcH,
            rotationDegrees = 180,
        )
        assertEquals(0, sub180.left)
        assertEquals(0, sub180.top)
        assertEquals(100, sub180.width)
        assertEquals(100, sub180.height)

        // 270° CW maps bottom-left (x'=0..100, y'=300..400) back to top-left (0, 0, 100, 100)
        val sub270 = CropGeometry.unrotatePixelCropRect(
            rotatedRect = com.lanclip.app.camera.PixelCropRect(0, 300, 100, 100),
            sourceWidth = srcW,
            sourceHeight = srcH,
            rotationDegrees = 270,
        )
        assertEquals(0, sub270.left)
        assertEquals(0, sub270.top)
        assertEquals(100, sub270.width)
        assertEquals(100, sub270.height)
    }

    @Test
    fun rotate90CounterClockwiseInvertsClockwise() {
        val original = NormalizedCropRect(0.15f, 0.25f, 0.55f, 0.70f)
        val ccw = original.rotate90CounterClockwise()
        val roundtrip = ccw.rotate90Clockwise()
        assertEquals(original.left, roundtrip.left, 0.0001f)
        assertEquals(original.top, roundtrip.top, 0.0001f)
        assertEquals(original.right, roundtrip.right, 0.0001f)
        assertEquals(original.bottom, roundtrip.bottom, 0.0001f)

        val fourCcw = ccw.rotate90CounterClockwise().rotate90CounterClockwise().rotate90CounterClockwise()
        assertEquals(original.left, fourCcw.left, 0.0001f)
        assertEquals(original.top, fourCcw.top, 0.0001f)
        assertEquals(original.right, fourCcw.right, 0.0001f)
        assertEquals(original.bottom, fourCcw.bottom, 0.0001f)
    }

    @Test
    fun normalizeCapturedCropRectScalesAndSkipsFullFrame() {
        // Full-frame cropRect needs no extra bitmap copy
        val full = CropGeometry.normalizeCapturedCropRect(
            cropLeft = 0,
            cropTop = 0,
            cropRight = 4080,
            cropBottom = 3060,
            proxyWidth = 4080,
            proxyHeight = 3060,
            targetWidth = 2040,
            targetHeight = 1530,
        )
        assertEquals(null, full)

        // Centered tall-phone ViewPort crop (trims vertical rows on landscape 4080x3060 sensor)
        val trimmed = CropGeometry.normalizeCapturedCropRect(
            cropLeft = 0,
            cropTop = 612,
            cropRight = 4080,
            cropBottom = 2448,
            proxyWidth = 4080,
            proxyHeight = 3060,
            targetWidth = 2040,
            targetHeight = 1530,
        )
        assertTrue(trimmed != null)
        assertEquals(0, trimmed!!.left)
        assertEquals(306, trimmed.top)
        assertEquals(2040, trimmed.width)
        assertEquals(918, trimmed.height)
    }
}

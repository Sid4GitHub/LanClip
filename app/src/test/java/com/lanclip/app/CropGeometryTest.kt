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
}

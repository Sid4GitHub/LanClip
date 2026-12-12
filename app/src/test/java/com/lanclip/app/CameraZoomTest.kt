package com.lanclip.app

import com.lanclip.app.ui.computePinchZoomRatio
import com.lanclip.app.ui.formatZoomRatio
import org.junit.Assert.assertEquals
import org.junit.Test

class CameraZoomTest {

    @Test
    fun pinchZoomScalesUpSmoothlyWithinBounds() {
        val next = computePinchZoomRatio(
            currentRatio = 1.0f,
            scaleFactor = 1.35f,
            minRatio = 1.0f,
            maxRatio = 8.0f,
        )
        assertEquals(1.35f, next, 0.0001f)
    }

    @Test
    fun pinchZoomClampsToHardwareMaxRatio() {
        val next = computePinchZoomRatio(
            currentRatio = 6.0f,
            scaleFactor = 2.0f,
            minRatio = 1.0f,
            maxRatio = 8.0f,
        )
        assertEquals(8.0f, next, 0.0001f)
    }

    @Test
    fun pinchZoomScalesDownToStandardFloor() {
        val next = computePinchZoomRatio(
            currentRatio = 2.0f,
            scaleFactor = 0.4f,
            minRatio = 1.0f,
            maxRatio = 8.0f,
        )
        assertEquals(1.0f, next, 0.0001f)
    }

    @Test
    fun pinchZoomSupportsUltraWideZoomOutFloor() {
        val zoomedOut = computePinchZoomRatio(
            currentRatio = 2.0f,
            scaleFactor = 0.75f,
            minRatio = 0.6f,
            maxRatio = 10.0f,
        )
        assertEquals(1.5f, zoomedOut, 0.0001f)

        val clampedFloor = computePinchZoomRatio(
            currentRatio = 1.0f,
            scaleFactor = 0.5f,
            minRatio = 0.6f,
            maxRatio = 10.0f,
        )
        assertEquals(0.6f, clampedFloor, 0.0001f)
    }

    @Test
    fun pinchZoomIgnoresInvalidScaleFactors() {
        assertEquals(2.4f, computePinchZoomRatio(2.4f, 0f, 1.0f, 8.0f), 0.0001f)
        assertEquals(2.4f, computePinchZoomRatio(2.4f, -1.5f, 1.0f, 8.0f), 0.0001f)
        assertEquals(2.4f, computePinchZoomRatio(2.4f, Float.NaN, 1.0f, 8.0f), 0.0001f)
        assertEquals(2.4f, computePinchZoomRatio(2.4f, Float.POSITIVE_INFINITY, 1.0f, 8.0f), 0.0001f)
    }

    @Test
    fun pinchZoomHandlesNonFiniteCurrentRatioAndInvertedBoundsSafely() {
        assertEquals(1.0f, computePinchZoomRatio(Float.NaN, 1.2f, 1.0f, 8.0f), 0.0001f)
        assertEquals(2.0f, computePinchZoomRatio(2.0f, 1.2f, 2.0f, 1.5f), 0.0001f)
    }

    @Test
    fun formatZoomRatioFormatsWithSingleDecimal() {
        assertEquals("0.6x", formatZoomRatio(0.6f))
        assertEquals("1.0x", formatZoomRatio(1.0f))
        assertEquals("2.4x", formatZoomRatio(2.44f))
        assertEquals("8.0x", formatZoomRatio(8.0f))
        assertEquals("1.0x", formatZoomRatio(Float.NaN))
    }
}

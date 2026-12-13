package com.lanclip.app

import com.lanclip.app.network.ImageSendResult
import com.lanclip.app.ui.CameraMode
import com.lanclip.app.ui.ConnectionStatus
import com.lanclip.app.ui.CropSource
import com.lanclip.app.ui.LanClipStateTransitions
import com.lanclip.app.ui.LanClipUiState
import com.lanclip.app.ui.computeThreeByFourFramePx
import com.lanclip.app.ui.isThreeByFourViewport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LanClipStateTest {

    @Test
    fun defaultStateStartsWithCameraOffAndCropCheckboxesUnchecked() {
        val initial = LanClipUiState()
        assertEquals(CameraMode.OFF, initial.cameraMode)
        assertFalse(initial.flashEnabled)
        assertFalse(initial.isShutterCooldown)
        assertEquals(0, initial.totalPendingCaptures)
        assertFalse(initial.cropAfterCameraCapture)
        assertFalse(initial.cropAfterGalleryShare)
        assertNull(initial.pendingCrop)
    }

    @Test
    fun openCameraRequiresConnectedStatus() {
        val unpaired = LanClipUiState(status = ConnectionStatus.Unpaired)
        val blocked = LanClipStateTransitions.openCamera(unpaired)
        assertEquals(CameraMode.OFF, blocked.cameraMode)
        assertNotNull(blocked.feedbackMessage)

        val connected = LanClipUiState(status = ConnectionStatus.Connected("SIDDHARTHA", "copy_only"))
        val opened = LanClipStateTransitions.openCamera(connected)
        assertEquals(CameraMode.CAPTURE, opened.cameraMode)
    }

    @Test
    fun closeCameraResetsModeFlashAndCooldown() {
        val active = LanClipUiState(
            status = ConnectionStatus.Connected("SIDDHARTHA", "copy_only"),
            cameraMode = CameraMode.CAPTURE,
            flashEnabled = true,
            isShutterCooldown = true,
            queuedUploadCount = 3,
        )
        val closed = LanClipStateTransitions.closeCamera(active, "Camera closed to save battery")
        assertEquals(CameraMode.OFF, closed.cameraMode)
        assertFalse(closed.flashEnabled)
        assertFalse(closed.isShutterCooldown)
        // Background queue remains intact when closing camera.
        assertEquals(3, closed.queuedUploadCount)
        assertEquals("Camera closed to save battery", closed.feedbackMessage)
    }

    @Test
    fun openQrScannerDisablesFlash() {
        val captureWithFlash = LanClipUiState(
            status = ConnectionStatus.Connected("SIDDHARTHA", "copy_only"),
            cameraMode = CameraMode.CAPTURE,
            flashEnabled = true,
        )
        val qrMode = LanClipStateTransitions.openQrScanner(captureWithFlash)
        assertEquals(CameraMode.QR_SCAN, qrMode.cameraMode)
        assertFalse(qrMode.flashEnabled)
    }

    @Test
    fun confirmCropAlwaysReturnsToMainPageAndCancelReturnsToCameraWhenConnected() {
        assertEquals(CameraMode.OFF, LanClipStateTransitions.cameraModeAfterCropConfirm())

        val connected = ConnectionStatus.Connected("SIDDHARTHA", "copy_only")
        assertEquals(
            CameraMode.CAPTURE,
            LanClipStateTransitions.cameraModeAfterCropCancel(CropSource.CAMERA, connected),
        )
        assertEquals(
            CameraMode.OFF,
            LanClipStateTransitions.cameraModeAfterCropCancel(CropSource.GALLERY_SHARE, connected),
        )
        assertEquals(
            CameraMode.OFF,
            LanClipStateTransitions.cameraModeAfterCropCancel(CropSource.CAMERA, ConnectionStatus.Unpaired),
        )
    }

    @Test
    fun totalPendingCapturesSumsHardwareAndQueuedUploads() {
        val state = LanClipUiState(
            hardwareCapturesPending = 2,
            queuedUploadCount = 3,
        )
        assertEquals(5, state.totalPendingCaptures)
    }

    @Test
    fun backgroundSendOutcomePreservesActiveCropUnlessSessionExpiredOrCropConfirm() {
        assertFalse(
            LanClipStateTransitions.shouldClearPendingCrop(
                cropSourceForReturn = null,
                sendResult = ImageSendResult.Success("copied", 500),
            ),
        )
        assertFalse(
            LanClipStateTransitions.shouldClearPendingCrop(
                cropSourceForReturn = null,
                sendResult = ImageSendResult.Unreachable,
            ),
        )
        assertFalse(
            LanClipStateTransitions.shouldClearPendingCrop(
                cropSourceForReturn = null,
                sendResult = ImageSendResult.Rejected("Disabled"),
            ),
        )
        assertTrue(
            LanClipStateTransitions.shouldClearPendingCrop(
                cropSourceForReturn = null,
                sendResult = ImageSendResult.SessionExpired,
            ),
        )
        assertTrue(
            LanClipStateTransitions.shouldClearPendingCrop(
                cropSourceForReturn = CropSource.CAMERA,
                sendResult = ImageSendResult.Success("pasted", null),
            ),
        )

        val base = LanClipUiState(
            status = ConnectionStatus.Connected("SIDDHARTHA", "copy_only"),
            cameraMode = CameraMode.CAPTURE,
            flashEnabled = true,
        )
        val afterQueuedSuccess = LanClipStateTransitions.applySendResult(
            state = base,
            host = "SIDDHARTHA",
            sendResult = ImageSendResult.Success("pasted", 400),
            summaryNoun = "snap",
            cropSourceForReturn = null,
        )
        assertEquals(CameraMode.CAPTURE, afterQueuedSuccess.cameraMode)
        assertTrue(afterQueuedSuccess.flashEnabled)
        assertEquals(400, afterQueuedSuccess.maxImageKb)
        assertEquals("Pasted to PC", afterQueuedSuccess.feedbackMessage)
        assertEquals(1L, afterQueuedSuccess.captureSuccessTick)
    }

    @Test
    fun threeByFourViewfinderFitsWithinTallAndCompactBounds() {
        val (s23W, s23H) = computeThreeByFourFramePx(1080, 1600)
        assertEquals(1080, s23W)
        assertEquals(1440, s23H)

        val (compactW, compactH) = computeThreeByFourFramePx(1080, 1200)
        assertEquals(900, compactW)
        assertEquals(1200, compactH)
    }

    @Test
    fun threeByFourViewportValidationRejectsStaleOrZeroBounds() {
        assertTrue(isThreeByFourViewport(1080, 1440))
        assertTrue(isThreeByFourViewport(900, 1200))
        assertFalse(isThreeByFourViewport(0, 0))
        assertFalse(isThreeByFourViewport(1080, 2100))
        assertFalse(isThreeByFourViewport(1440, 1080))
    }
}

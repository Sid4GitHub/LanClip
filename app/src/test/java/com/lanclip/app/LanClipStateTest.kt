package com.lanclip.app

import com.lanclip.app.ui.CameraMode
import com.lanclip.app.ui.ConnectionStatus
import com.lanclip.app.ui.LanClipStateTransitions
import com.lanclip.app.ui.LanClipUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test

class LanClipStateTest {

    @Test
    fun defaultStateStartsWithCameraOffToSaveBattery() {
        val initial = LanClipUiState()
        assertEquals(CameraMode.OFF, initial.cameraMode)
        assertFalse(initial.flashEnabled)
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
    fun closeCameraResetsModeAndFlash() {
        val active = LanClipUiState(
            status = ConnectionStatus.Connected("SIDDHARTHA", "copy_only"),
            cameraMode = CameraMode.CAPTURE,
            flashEnabled = true,
        )
        val closed = LanClipStateTransitions.closeCamera(active, "Camera closed to save battery")
        assertEquals(CameraMode.OFF, closed.cameraMode)
        assertFalse(closed.flashEnabled)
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
}

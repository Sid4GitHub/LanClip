package com.lanclip.app

import com.lanclip.app.network.HostErrorKind
import com.lanclip.app.network.ImageSendResult
import com.lanclip.app.network.PingResult
import com.lanclip.app.ui.CameraMode
import com.lanclip.app.ui.ConnectionStatus
import com.lanclip.app.ui.CropSource
import com.lanclip.app.ui.LanClipStateTransitions
import com.lanclip.app.ui.LanClipUiState
import com.lanclip.app.ui.PendingCropState
import com.lanclip.app.ui.QueueStep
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
    fun onlyASuccessfulSendFromTheEditorClosesIt() {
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
        val failures = listOf(
            ImageSendResult.Unverified,
            ImageSendResult.Unreachable,
            ImageSendResult.Unconfirmed,
            ImageSendResult.Rejected("off", "DISABLED"),
            ImageSendResult.HostError(HostErrorKind.BUSY),
        )
        val item = PendingCropState(id = 1L, bitmap = null, source = CropSource.AUDIO_ONLY)
        for (failure in failures) {
            for (source in listOf(null, CropSource.CAMERA)) {
                val after = LanClipStateTransitions.applySendResult(
                    LanClipUiState(pendingCrop = item), "PC", failure, "snap", source,
                )
                assertTrue("$failure", after.pendingCrop === item)
            }
        }
        assertTrue(LanClipStateTransitions.applyMissingSession(LanClipUiState(pendingCrop = item)).pendingCrop === item)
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
        assertEquals("Paste sent to PC", afterQueuedSuccess.feedbackMessage)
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

    @Test
    fun openCameraBlockedForAllDisconnectedStates() {
        val disconnectedStates = listOf(
            ConnectionStatus.Checking,
            ConnectionStatus.Unpaired,
            ConnectionStatus.Pairing("HOST"),
            ConnectionStatus.SessionExpired("HOST"),
            ConnectionStatus.Unreachable("HOST", "Timeout"),
        )
        for (status in disconnectedStates) {
            val result = LanClipStateTransitions.openCamera(LanClipUiState(status = status))
            assertEquals(CameraMode.OFF, result.cameraMode)
            assertNotNull(result.feedbackMessage)
        }
    }

    @Test
    fun openQrScannerAllowedWhenDisconnected() {
        val disconnectedStates = listOf(
            ConnectionStatus.Checking,
            ConnectionStatus.Unpaired,
            ConnectionStatus.SessionExpired("HOST"),
            ConnectionStatus.Unreachable("HOST", "No active Wi-Fi"),
        )
        for (status in disconnectedStates) {
            val result = LanClipStateTransitions.openQrScanner(
                LanClipUiState(status = status, flashEnabled = true),
            )
            assertEquals(CameraMode.QR_SCAN, result.cameraMode)
            assertFalse(result.flashEnabled)
        }
    }

    @Test
    fun applyConnectionStatusClosesCaptureButPreservesQrScanner() {
        val disconnectedTargets = listOf(
            ConnectionStatus.Checking,
            ConnectionStatus.Unpaired,
            ConnectionStatus.SessionExpired("HOST"),
            ConnectionStatus.Unreachable("HOST", "Timeout"),
        )

        for (target in disconnectedTargets) {
            val captureActive = LanClipUiState(
                status = ConnectionStatus.Connected("HOST", "copy_only"),
                cameraMode = CameraMode.CAPTURE,
                flashEnabled = true,
                isShutterCooldown = true,
            )
            val closedCapture = LanClipStateTransitions.applyConnectionStatus(
                state = captureActive,
                newStatus = target,
                disconnectFeedback = "PC disconnected — camera closed",
            )
            assertEquals(target, closedCapture.status)
            assertEquals(CameraMode.OFF, closedCapture.cameraMode)
            assertFalse(closedCapture.flashEnabled)
            assertFalse(closedCapture.isShutterCooldown)
            assertEquals("PC disconnected — camera closed", closedCapture.feedbackMessage)

            val qrActive = LanClipUiState(
                status = ConnectionStatus.Connected("HOST", "copy_only"),
                cameraMode = CameraMode.QR_SCAN,
            )
            val preservedQr = LanClipStateTransitions.applyConnectionStatus(
                state = qrActive,
                newStatus = target,
                disconnectFeedback = "PC disconnected — camera closed",
            )
            assertEquals(target, preservedQr.status)
            assertEquals(CameraMode.QR_SCAN, preservedQr.cameraMode)
        }

        val stillConnected = LanClipStateTransitions.applyConnectionStatus(
            state = LanClipUiState(
                status = ConnectionStatus.Connected("HOST", "copy_only"),
                cameraMode = CameraMode.CAPTURE,
                flashEnabled = true,
            ),
            newStatus = ConnectionStatus.Connected("HOST", "auto_paste"),
            disconnectFeedback = "Should not appear",
        )
        assertEquals(CameraMode.CAPTURE, stillConnected.cameraMode)
        assertTrue(stillConnected.flashEnabled)
        assertNull(stillConnected.feedbackMessage)
    }

    @Test
    fun applySendResultUnreachableClosesCaptureCamera() {
        val captureActive = LanClipUiState(
            status = ConnectionStatus.Connected("HOST", "copy_only"),
            cameraMode = CameraMode.CAPTURE,
            flashEnabled = true,
            isShutterCooldown = true,
        )
        val afterUnreachable = LanClipStateTransitions.applySendResult(
            state = captureActive,
            host = "HOST",
            sendResult = ImageSendResult.Unreachable,
            summaryNoun = "snap",
            cropSourceForReturn = null,
        )
        assertEquals(ConnectionStatus.Unreachable("HOST", "Unreachable"), afterUnreachable.status)
        assertEquals(CameraMode.OFF, afterUnreachable.cameraMode)
        assertFalse(afterUnreachable.flashEnabled)
        assertFalse(afterUnreachable.isShutterCooldown)

        val qrActive = LanClipUiState(
            status = ConnectionStatus.Connected("HOST", "copy_only"),
            cameraMode = CameraMode.QR_SCAN,
        )
        val qrAfterUnreachable = LanClipStateTransitions.applySendResult(
            state = qrActive,
            host = "HOST",
            sendResult = ImageSendResult.Unreachable,
            summaryNoun = "snap",
            cropSourceForReturn = null,
        )
        assertEquals(CameraMode.QR_SCAN, qrAfterUnreachable.cameraMode)
    }

    @Test
    fun cannotDisableBothCameraAndAudioSimultaneously() {
        val camOnly = LanClipUiState(cameraEnabled = true, audioEnabled = false)
        val (blockedCam, okCam) = LanClipStateTransitions.toggleCameraEnabled(camOnly, false)
        assertFalse(okCam)
        assertTrue(blockedCam.cameraEnabled)
        assertNotNull(blockedCam.feedbackMessage)

        val (enabledAudio, okAudioOn) = LanClipStateTransitions.toggleAudioEnabled(camOnly, true)
        assertTrue(okAudioOn)
        assertTrue(enabledAudio.cameraEnabled && enabledAudio.audioEnabled)

        val (audioOnly, okCamOff) = LanClipStateTransitions.toggleCameraEnabled(enabledAudio, false)
        assertTrue(okCamOff)
        assertFalse(audioOnly.cameraEnabled)
        assertTrue(audioOnly.audioEnabled)

        val (blockedAudio, okAudioOff) = LanClipStateTransitions.toggleAudioEnabled(audioOnly, false)
        assertFalse(okAudioOff)
        assertTrue(blockedAudio.audioEnabled)
        assertNotNull(blockedAudio.feedbackMessage)
    }

    @Test
    fun disabledHostModeBlocksCaptureOnPingAndSend() {
        val disabledStatus = LanClipStateTransitions.mapPingResult(
            host = "WIN-PC",
            res = PingResult.Connected(
                hostMode = "disabled",
                maxImageKb = 500,
                hostAudioEnabled = true,
                hostAudioWriteEnabled = true,
            ),
        )
        assertEquals(ConnectionStatus.Unreachable("WIN-PC", "DISABLED"), disabledStatus)

        val blocked = LanClipStateTransitions.openCamera(
            LanClipUiState(status = disabledStatus, cameraEnabled = false, audioEnabled = true),
        )
        assertEquals(CameraMode.OFF, blocked.cameraMode)
        assertNotNull(blocked.feedbackMessage)

        val afterDisabledSend = LanClipStateTransitions.applySendResult(
            state = LanClipUiState(
                status = ConnectionStatus.Connected("WIN-PC", "copy_only"),
                cameraMode = CameraMode.CAPTURE,
                flashEnabled = true,
            ),
            host = "WIN-PC",
            sendResult = ImageSendResult.Rejected("Host is currently in Disabled mode", errorCode = "DISABLED"),
            summaryNoun = "voice note",
            cropSourceForReturn = CropSource.AUDIO_ONLY,
        )
        assertEquals(ConnectionStatus.Unreachable("WIN-PC", "DISABLED"), afterDisabledSend.status)
        assertEquals(CameraMode.OFF, afterDisabledSend.cameraMode)
        assertFalse(afterDisabledSend.flashEnabled)
        assertEquals("Host disabled on PC", afterDisabledSend.feedbackMessage)
    }

    @Test
    fun audioOnlyCancelAndOpenKeepCameraOff() {
        val connectedAudioOnly = LanClipUiState(
            status = ConnectionStatus.Connected("HOST", "copy_only"),
            cameraEnabled = false,
            audioEnabled = true,
        )
        val afterOpen = LanClipStateTransitions.openCamera(connectedAudioOnly)
        assertEquals(CameraMode.OFF, afterOpen.cameraMode)
        assertNull(afterOpen.feedbackMessage)

        assertEquals(
            CameraMode.OFF,
            LanClipStateTransitions.cameraModeAfterCropCancel(
                source = CropSource.AUDIO_ONLY,
                status = ConnectionStatus.Connected("HOST", "copy_only"),
                cameraEnabled = true,
            ),
        )
        assertEquals(
            CameraMode.OFF,
            LanClipStateTransitions.cameraModeAfterCropCancel(
                source = CropSource.CAMERA,
                status = ConnectionStatus.Connected("HOST", "copy_only"),
                cameraEnabled = false,
            ),
        )
    }

    @Test
    fun applySendResultReportsAudioOutcomesAccurately() {
        val base = LanClipUiState(status = ConnectionStatus.Connected("PC", "copy_only"))

        val transcribedBundle = LanClipStateTransitions.applySendResult(
            state = base,
            host = "PC",
            sendResult = ImageSendResult.Success("pasted", 500, audioStatus = "transcribed"),
            summaryNoun = "snap",
            cropSourceForReturn = CropSource.CAMERA,
        )
        assertEquals("Paste sent: image + text", transcribedBundle.feedbackMessage)

        val transcribedAudioOnly = LanClipStateTransitions.applySendResult(
            state = base,
            host = "PC",
            sendResult = ImageSendResult.Success("copied", 500, audioStatus = "transcribed"),
            summaryNoun = "voice note",
            cropSourceForReturn = CropSource.AUDIO_ONLY,
        )
        assertEquals("Copied: voice text", transcribedAudioOnly.feedbackMessage)

        val ignoredBundle = LanClipStateTransitions.applySendResult(
            state = base,
            host = "PC",
            sendResult = ImageSendResult.Success("copied", 500, audioStatus = "ignored"),
            summaryNoun = "snap",
            cropSourceForReturn = CropSource.CAMERA,
        )
        assertEquals("Copied to PC (audio ignored)", ignoredBundle.feedbackMessage)

        val silenceOnly = LanClipStateTransitions.applySendResult(
            state = base,
            host = "PC",
            sendResult = ImageSendResult.Success("skipped", 500, audioStatus = "silence"),
            summaryNoun = "voice note",
            cropSourceForReturn = CropSource.AUDIO_ONLY,
        )
        assertEquals("No speech detected — skipped", silenceOnly.feedbackMessage)
        assertEquals("Last voice note skipped (no speech)", silenceOnly.lastCaptureSummary)

        val audioDisabled = LanClipStateTransitions.applySendResult(
            state = base,
            host = "PC",
            sendResult = ImageSendResult.Rejected("disabled", errorCode = "AUDIO_DISABLED"),
            summaryNoun = "voice note",
            cropSourceForReturn = CropSource.AUDIO_ONLY,
        )
        assertEquals("Audio transcription is disabled on PC", audioDisabled.feedbackMessage)
    }

    private fun afterSend(base: LanClipUiState, result: ImageSendResult) =
        LanClipStateTransitions.applySendResult(base, "PC", result, "snap", CropSource.CAMERA)

    @Test
    fun aSendReportsTheRealHostSettings() {
        val base = LanClipUiState(status = ConnectionStatus.Connected("PC", "auto_paste"), maxImageKb = 100)
        // Back to Original.
        assertNull(afterSend(base, ImageSendResult.Success("pasted", null)).maxImageKb)
        // A 2.0.0 host does not say its mode, so a copy does not mean Copy Only.
        val old = afterSend(base, ImageSendResult.Success("skipped", null, "silence"))
        assertEquals(ConnectionStatus.Connected("PC", "auto_paste"), old.status)

        val now = afterSend(
            base,
            ImageSendResult.Success("copied", null, mode = "copy_only", audioEnabled = true, audioWriteEnabled = true),
        )
        assertEquals(ConnectionStatus.Connected("PC", "copy_only"), now.status)
        assertTrue(now.hostAudioEnabled && now.hostAudioWriteEnabled)
        val off = afterSend(base, ImageSendResult.Success("copied", null, mode = "disabled"))
        assertEquals(ConnectionStatus.Unreachable("PC", "DISABLED"), off.status)
    }

    @Test
    fun partialAndCopyOnlyDeliveriesAreExplained() {
        val base = LanClipUiState(status = ConnectionStatus.Connected("PC", "auto_paste"))
        fun message(result: ImageSendResult.Success) = afterSend(base, result).feedbackMessage
        assertEquals(
            "Image pasted, text failed",
            message(
                ImageSendResult.Success("pasted", null, "transcribed", imageStatus = "pasted", textStatus = "failed"),
            ),
        )
        assertEquals(
            "Window changed — press Ctrl+V",
            message(ImageSendResult.Success("copied", null, "transcribed", copyReason = "window_changed")),
        )
        assertTrue(message(ImageSendResult.Success("copied", null, copyReason = "elevated"))!!.contains("administrator"))
    }

    @Test
    fun theQueueSkipsOnlyPhotosThatCanNeverBeSent() {
        assertEquals(QueueStep.Continue, LanClipStateTransitions.queueStep(ImageSendResult.Success("copied", null)))
        for (code in listOf("INVALID_IMAGE", "TOO_LARGE")) {
            val step = LanClipStateTransitions.queueStep(ImageSendResult.Rejected("x", code))
            assertTrue(code, step is QueueStep.Skip)
        }
        val pausing = listOf(
            null,
            ImageSendResult.Unreachable,
            ImageSendResult.Unconfirmed,
            ImageSendResult.Unverified,
            ImageSendResult.Rejected("x", "CLIPBOARD_BUSY"),
            ImageSendResult.Rejected("x", "DISABLED"),
            ImageSendResult.Rejected("x", "INTERNAL_ERROR"),
        ) + HostErrorKind.entries.map { ImageSendResult.HostError(it) }
        for (result in pausing) {
            assertEquals("$result", QueueStep.Pause, LanClipStateTransitions.queueStep(result))
        }
    }

    @Test
    fun pairingIsReportedOnlyAfterThePcAnswersTheConfirmingPing() {
        val pairing = LanClipUiState(status = ConnectionStatus.Pairing("PC"))

        val ok = LanClipStateTransitions.applyPairingConfirmation(
            pairing, "PC", ConnectionStatus.Connected("PC", "copy_only"),
        )
        assertEquals(1L, ok.pairedSuccessTick)
        assertEquals("Paired with PC — tap Capture to begin", ok.feedbackMessage)

        val silent = LanClipStateTransitions.applyPairingConfirmation(
            pairing, "PC", ConnectionStatus.Unreachable("PC", "Timeout"),
        )
        assertEquals(0L, silent.pairedSuccessTick)
        assertEquals(ConnectionStatus.Unreachable("PC", "Timeout"), silent.status)

        val expired = LanClipStateTransitions.applyPairingConfirmation(
            pairing, "PC", ConnectionStatus.SessionExpired("PC"),
        )
        assertEquals(0L, expired.pairedSuccessTick)
        assertEquals("Pairing failed — scan the QR code again", expired.feedbackMessage)
    }

    @Test
    fun handshakeRetriesOnceOnlyAfterNetworkFailure() = kotlinx.coroutines.runBlocking {
        var calls = 0
        val answer = com.lanclip.app.network.retryOnceOnIoFailure {
            calls++
            if (calls == 1) throw java.io.IOException("answer lost")
            "ok"
        }
        assertEquals("ok", answer)
        assertEquals(2, calls)

        calls = 0
        val failure = runCatching {
            com.lanclip.app.network.retryOnceOnIoFailure<Unit> {
                calls++
                throw IllegalStateException("not a network failure")
            }
        }
        assertEquals(true, failure.isFailure)
        assertEquals(1, calls)
    }

    @Test
    fun screenshotsAreBlockedOnlyOnCaptureScreensWhenEnabled() {
        val on = LanClipUiState(hideFromScreenshots = true)
        assertEquals(false, on.shouldBlockScreenshots)
        assertEquals(true, on.copy(cameraMode = CameraMode.CAPTURE).shouldBlockScreenshots)
        val review = PendingCropState(id = 1L, bitmap = null, source = CropSource.AUDIO_ONLY)
        assertEquals(true, on.copy(pendingCrop = review).shouldBlockScreenshots)
        assertEquals(false, LanClipUiState(cameraMode = CameraMode.CAPTURE).shouldBlockScreenshots)
    }
}

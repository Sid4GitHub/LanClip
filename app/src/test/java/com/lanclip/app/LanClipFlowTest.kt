package com.lanclip.app

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Network
import androidx.lifecycle.viewModelScope
import com.lanclip.app.audio.AudioPayload
import com.lanclip.app.audio.AudioRecordOutcome
import com.lanclip.app.audio.VoiceRecorder
import com.lanclip.app.audio.StopToken
import com.lanclip.app.camera.CapturedRawFrame
import com.lanclip.app.camera.CropEditSnapshot
import com.lanclip.app.camera.ImagePayload
import com.lanclip.app.camera.ImagePayloadProvider
import com.lanclip.app.camera.PhotoPipeline
import com.lanclip.app.crypto.CropPreferences
import com.lanclip.app.crypto.FrameCipher
import com.lanclip.app.crypto.HostHello
import com.lanclip.app.crypto.PairedSession
import com.lanclip.app.crypto.PairingQrData
import com.lanclip.app.crypto.SessionRepository
import com.lanclip.app.crypto.SessionVault
import com.lanclip.app.network.Endpoint
import com.lanclip.app.network.HandshakeOutcome
import com.lanclip.app.network.HostErrorKind
import com.lanclip.app.network.HostLink
import com.lanclip.app.network.ImageSendResult
import com.lanclip.app.network.PingResult
import com.lanclip.app.network.WifiSource
import com.lanclip.app.ui.CameraMode
import com.lanclip.app.ui.ConnectionStatus
import com.lanclip.app.ui.CropSource
import com.lanclip.app.ui.ItemDelivery
import com.lanclip.app.ui.LanClipDependencies
import com.lanclip.app.ui.LanClipViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Runs the real view model with fake storage, network and microphone. */
@OptIn(ExperimentalCoroutinesApi::class)
class LanClipFlowTest {
    private val storage = MemorySessionStorage().apply { stored = testSession() }

    /** Voice notes only, unless a test needs photos. */
    private var preferences = CropPreferences(cameraEnabled = false, audioEnabled = true)
    private var now = 10_000L

    private inner class FakeRepository : SessionRepository {
        private val vault = SessionVault(storage)

        override val cropPreferencesFlow = MutableStateFlow(preferences)
        override suspend fun getSession() = vault.get()
        override suspend fun saveSession(session: PairedSession) = vault.replace(session)
        override suspend fun allocateNextSeqNum() = vault.allocate()
        override suspend fun moveTo(sid: ByteArray, endpoint: Endpoint) = vault.moveTo(sid, endpoint)
        override suspend fun removeOutdatedSession() = false
        override suspend fun clearSession() = vault.clear()
        override suspend fun setCropAfterCameraCapture(enabled: Boolean) = Unit
        override suspend fun setCropAfterGalleryShare(enabled: Boolean) = Unit
        override suspend fun setCameraEnabled(enabled: Boolean) = Unit
        override suspend fun setAudioEnabled(enabled: Boolean) = Unit
        override suspend fun setHideFromScreenshots(enabled: Boolean) = Unit
        override suspend fun setLastBrushColor(colorArgb: Int, isPaperColor: Boolean, customColorsArgb: List<Int>) = Unit
    }

    private class FakeWifi : WifiSource {
        override val wifiNetwork = MutableStateFlow<Network?>(testNetwork())
        override fun start() = Unit
        override fun stop() = Unit
        override fun currentWifiNetwork(): Network? = wifiNetwork.value
        override fun syncCurrentNetwork(): Network? = wifiNetwork.value
    }

    private class FakeHost : HostLink {
        var pingAnswer: (PairedSession) -> PingResult = { PingResult.Connected("copy_only", null, hostAudioEnabled = true) }
        var pings = 0
        var handshakeDelayMs = 0L
        val sendAnswers = ArrayDeque<ImageSendResult>()
        var sendDelayMs = 0L
        val sent = mutableListOf<Pair<Long, ByteArray>>()
        val sentFlags = mutableListOf<Byte>()
        var handshakeAnswer: Result<HandshakeOutcome> = Result.failure(IllegalStateException("closed"))
        var confirmsUnpair = true
        val unpaired = mutableListOf<Long>()

        override suspend fun performHandshake(
            wifiNetwork: Network,
            qrData: PairingQrData,
            clientName: String,
        ): Result<HandshakeOutcome> {
            delay(handshakeDelayMs)
            return handshakeAnswer
        }

        override suspend fun ping(wifiNetwork: Network, session: PairedSession, seqNum: Long): PingResult {
            pings++
            return pingAnswer(session)
        }

        override suspend fun sendMedia(
            wifiNetwork: Network,
            session: PairedSession,
            seqNum: Long,
            flag: Byte,
            plaintext: ByteArray,
        ): ImageSendResult {
            sent += seqNum to plaintext.copyOf()
            sentFlags += flag
            delay(sendDelayMs)
            return sendAnswers.removeFirst()
        }

        override suspend fun unpair(wifiNetwork: Network, session: PairedSession, seqNum: Long): Boolean {
            assertFalse("the key must not be wiped yet", session.keys.c2s.all { it == 0.toByte() })
            unpaired += seqNum
            return confirmsUnpair
        }

        override fun resetConnectionPool() = Unit
        override fun shutdown() = Unit
    }

    private class FakeRecorder : VoiceRecorder {
        override val amplitude = MutableStateFlow(0f)
        override val elapsedMs = MutableStateFlow(0L)
        override suspend fun recordUntilStopped(context: Context, stop: StopToken): AudioRecordOutcome =
            if (stop.isStopped) {
                AudioRecordOutcome.Cancelled
            } else {
                AudioRecordOutcome.Recorded(AudioPayload(ByteArray(100) { 7 }, durationMs = 1_000L))
            }
    }

    private class FakePhotos : PhotoPipeline {
        val decoded = mutableListOf<String>()

        override suspend fun encodeFrame(frame: CapturedRawFrame, maxImageKb: Int?) =
            ImagePayload(frame.jpegBytes.copyOf(), FrameCipher.FLAG_JPEG)

        override suspend fun encode(bitmap: Bitmap, maxImageKb: Int?, edits: CropEditSnapshot) =
            ImagePayload(byteArrayOf(9), FrameCipher.FLAG_JPEG)

        override suspend fun decodeShared(context: Context, uri: String, maxEdgePx: Int): Bitmap {
            decoded += uri
            return testBitmap()
        }
    }

    /** Numbers its photos from 1. */
    private class FakeCamera : ImagePayloadProvider {
        private var shots = 0
        override suspend fun captureRawFrame() = CapturedRawFrame(byteArrayOf((++shots).toByte()), 0, Rect(), 4, 4)
        override suspend fun captureImage(maxImageKb: Int?): ImagePayload = error("not used")
        override suspend fun captureBitmapForCrop(): Bitmap = testBitmap()
    }

    private val host = FakeHost()
    private val wifi = FakeWifi()
    private val photos = FakePhotos()
    private val camera = FakeCamera()
    private var foundAt: Endpoint? = null
    private var searches = 0
    private val success = ImageSendResult.Success("copied", null, "transcribed")

    @Before
    fun setUp() = Dispatchers.setMain(StandardTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun flowTest(body: suspend TestScope.(LanClipViewModel) -> Unit) = runTest {
        val viewModel = LanClipViewModel(
            Application(),
            LanClipDependencies(
                FakeRepository(), wifi, host, { _, _ -> searches++; foundAt }, FakeRecorder(), photos,
            ) { now },
        )
        try {
            advanceUntilIdle()
            body(viewModel)
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }

    private fun TestScope.recordNote(viewModel: LanClipViewModel) {
        viewModel.openCapture()
        advanceUntilIdle()
        viewModel.startAudioRecording()
        advanceUntilIdle()
        assertEquals(100, viewModel.uiState.value.recordedAudioBytes)
    }

    private fun TestScope.send(viewModel: LanClipViewModel, vararg answers: ImageSendResult) {
        host.sendAnswers += answers
        viewModel.confirmCrop()
        advanceUntilIdle()
    }

    private fun deliveryIds() = host.sent.map { it.second.take(16) }

    @Test
    fun aFailedSendKeepsTheItemAndRetryWorks() = flowTest { viewModel ->
        recordNote(viewModel)
        send(viewModel, ImageSendResult.Unreachable)
        val item = viewModel.uiState.value.pendingCrop!!
        assertTrue(viewModel.uiState.value.status is ConnectionStatus.Unreachable)
        assertTrue(item.delivery is ItemDelivery.Failed)
        assertEquals(100, viewModel.uiState.value.recordedAudioBytes)

        send(viewModel, success)
        assertTrue(viewModel.uiState.value.status is ConnectionStatus.Connected)
        assertNull(viewModel.uiState.value.pendingCrop)
        assertEquals(ItemDelivery.OnPc, item.delivery)
        // The audio was not wiped in between, and the PC can recognise the repeat.
        assertArrayEquals(host.sent[0].second, host.sent[1].second)
        assertTrue(host.sent[1].second.drop(16).all { it == 7.toByte() })
    }

    @Test
    fun aRetryIsNotSentWhileThePcIsAway() = flowTest { viewModel ->
        recordNote(viewModel)
        send(viewModel, ImageSendResult.Unreachable)
        host.pingAnswer = { PingResult.Unreachable }
        send(viewModel)
        assertEquals(1, host.sent.size)
        assertNotNull(viewModel.uiState.value.pendingCrop)
        assertFalse(viewModel.uiState.value.isCapturing)
    }

    @Test
    fun aRejectionOrAnEditNeedsANewDeliveryId() = flowTest { viewModel ->
        recordNote(viewModel)
        send(viewModel, ImageSendResult.Rejected("busy", "CLIPBOARD_BUSY"))
        send(viewModel, ImageSendResult.Unreachable)
        // An unsealed answer proves nothing about the attempt before it.
        send(viewModel, ImageSendResult.HostError(HostErrorKind.BUSY))
        viewModel.uiState.value.pendingCrop!!.editor.rotationDegrees = 90
        send(viewModel, success)
        val ids = deliveryIds()
        assertNotEquals(ids[0], ids[1])
        assertEquals(ids[1], ids[2])
        assertNotEquals(ids[2], ids[3])
    }

    private fun TestScope.openCamera(viewModel: LanClipViewModel) {
        viewModel.openCapture()
        advanceTimeBy(1_000L)
        assertEquals(CameraMode.CAPTURE, viewModel.uiState.value.cameraMode)
    }

    private fun TestScope.shoot(viewModel: LanClipViewModel) {
        now += 1_000L
        viewModel.captureAndSend(camera)
        advanceTimeBy(1_000L)
    }

    @Test
    fun anOldVoiceNoteIsNeverSentWithALaterPhoto() {
        preferences = CropPreferences(cropAfterCameraCapture = true, audioEnabled = true)
        flowTest { viewModel ->
            openCamera(viewModel)
            shoot(viewModel)
            viewModel.startAudioRecording()
            advanceTimeBy(100L)
            val first = viewModel.uiState.value.pendingCrop!!
            send(viewModel, ImageSendResult.Unreachable)
            assertEquals(FrameCipher.FLAG_BUNDLE_MEDIA, host.sentFlags.last())
            viewModel.cancelCrop()
            assertNull(first.voiceNote)

            viewModel.refreshConnectionStatus()
            advanceTimeBy(1_000L)
            openCamera(viewModel)
            shoot(viewModel)
            send(viewModel, success)
            assertEquals(FrameCipher.FLAG_JPEG, host.sentFlags.last())
        }
    }

    @Test
    fun turningAudioOffRemovesTheNote() {
        preferences = CropPreferences(cropAfterCameraCapture = true, audioEnabled = true)
        flowTest { viewModel ->
            openCamera(viewModel)
            shoot(viewModel)
            viewModel.startAudioRecording()
            advanceTimeBy(100L)
            assertEquals(100, viewModel.uiState.value.recordedAudioBytes)
            viewModel.setAudioEnabled(false)
            assertEquals(0, viewModel.uiState.value.recordedAudioBytes)
            send(viewModel, success)
            assertEquals(listOf(FrameCipher.FLAG_JPEG), host.sentFlags)
        }
    }

    @Test
    fun lockingBeforeTheMicrophoneOpensRecordsNothing() = flowTest { viewModel ->
        viewModel.openCapture()
        advanceUntilIdle()
        viewModel.startAudioRecording()
        viewModel.onDeviceLocked()
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.isRecordingAudio)
        assertEquals(0, viewModel.uiState.value.recordedAudioBytes)
        assertNotNull(viewModel.uiState.value.pendingCrop)
    }

    /** Two photos, the first of which fails. */
    private fun TestScope.pauseQueue(viewModel: LanClipViewModel) {
        openCamera(viewModel)
        host.sendDelayMs = 3_000L
        host.sendAnswers += ImageSendResult.Unreachable
        shoot(viewModel)
        shoot(viewModel)
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.isQueuePaused)
        assertEquals(2, viewModel.uiState.value.totalPendingCaptures)
        assertEquals(1, host.sent.size)
    }

    @Test
    fun aFailedUploadPausesTheQueueAndRetrySendsEverythingInOrder() {
        preferences = CropPreferences()
        flowTest { viewModel ->
            pauseQueue(viewModel)
            viewModel.refreshConnectionStatus()
            advanceUntilIdle()
            shoot(viewModel)
            assertEquals("Retry or discard unsent photos first", viewModel.uiState.value.feedbackMessage)

            host.sendAnswers += listOf(success, success)
            viewModel.retryUnsentPhotos()
            advanceUntilIdle()
            assertEquals(listOf<Byte>(1, 1, 2), host.sent.map { it.second.last() })
            assertEquals(deliveryIds()[0], deliveryIds()[1])
            assertEquals(0, viewModel.uiState.value.totalPendingCaptures)
            assertFalse(viewModel.uiState.value.isQueuePaused)
        }
    }

    @Test
    fun discardingUnsentPhotosFreesTheCamera() {
        preferences = CropPreferences()
        flowTest { viewModel ->
            pauseQueue(viewModel)
            viewModel.discardUnsentPhotos()
            assertEquals(0, viewModel.uiState.value.totalPendingCaptures)
            viewModel.refreshConnectionStatus()
            advanceUntilIdle()
            openCamera(viewModel)
            host.sendAnswers += success
            shoot(viewModel)
            advanceUntilIdle()
            assertEquals(3.toByte(), host.sent.last().second.last())
        }
    }

    @Test
    fun aPhotoThePcCannotReadIsSkippedAndTheRestIsSent() {
        preferences = CropPreferences()
        flowTest { viewModel ->
            openCamera(viewModel)
            host.sendDelayMs = 3_000L
            host.sendAnswers += listOf(ImageSendResult.Rejected("bad", "INVALID_IMAGE"), success)
            shoot(viewModel)
            shoot(viewModel)
            advanceTimeBy(5_500L)
            assertEquals(2, host.sent.size)
            assertFalse(viewModel.uiState.value.isQueuePaused)
            assertTrue(viewModel.uiState.value.feedbackMessage!!.startsWith("1 photo skipped"))
        }
    }

    private fun qrCode(looksExpired: Boolean = false) = PairingQrData(
        2, "NEW-PC", "192.168.1.20", 54821, ByteArray(16), ByteArray(32), ByteArray(1184), 0L, looksExpired,
    )

    @Test
    fun aFailedRepairKeepsTheWorkingPairing() = flowTest { viewModel ->
        viewModel.onQrDecoded(qrCode(looksExpired = true))
        advanceTimeBy(1_000L)
        assertTrue(viewModel.uiState.value.status is ConnectionStatus.Connected)
        val message = viewModel.uiState.value.feedbackMessage!!
        assertTrue(message, message.contains("still paired with PC") && message.contains("date and time"))
        advanceUntilIdle()
        assertNull(viewModel.uiState.value.feedbackMessage)
    }

    @Test
    fun aNewPcGetsUnsentItemsOnlyWhenAsked() {
        preferences = CropPreferences()
        flowTest { viewModel ->
            pauseQueue(viewModel)
            val hello = HostHello("2.1.0", "copy_only", null, audioEnabled = false, audioWriteEnabled = false)
            host.handshakeAnswer = Result.success(HandshakeOutcome(testSession(), hello))
            viewModel.onQrDecoded(qrCode())
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.status is ConnectionStatus.Connected)
            assertEquals(1, host.sent.size)
            assertEquals(2, viewModel.uiState.value.totalPendingCaptures)

            host.sendAnswers += listOf(success, success)
            viewModel.retryUnsentPhotos()
            advanceUntilIdle()
            assertEquals(3, host.sent.size)
        }
    }

    @Test
    fun theScannerOpensOverAnItemAndLeavesItInPlace() = flowTest { viewModel ->
        recordNote(viewModel)
        send(viewModel, ImageSendResult.Unverified)
        assertTrue(viewModel.uiState.value.status is ConnectionStatus.SessionExpired)
        viewModel.openQrScanner()
        assertEquals(CameraMode.QR_SCAN, viewModel.uiState.value.cameraMode)
        viewModel.onStop()
        assertEquals(CameraMode.OFF, viewModel.uiState.value.cameraMode)
        assertEquals(100, viewModel.uiState.value.recordedAudioBytes)
    }

    @Test
    fun aShareWaitsForTheOpenItem() = flowTest { viewModel ->
        recordNote(viewModel)
        val item = viewModel.uiState.value.pendingCrop
        viewModel.handleSharedImage("content://old")
        viewModel.handleSharedImage("content://a")
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.askToReplaceItem)
        assertTrue(viewModel.uiState.value.pendingCrop === item)
        assertEquals(100, viewModel.uiState.value.recordedAudioBytes)
        assertTrue(photos.decoded.isEmpty())

        // Kept, then opened directly once the item is sent.
        viewModel.keepEditing()
        send(viewModel, success)
        assertEquals(listOf("content://a"), photos.decoded)
        assertEquals(CropSource.GALLERY_SHARE, viewModel.uiState.value.pendingCrop?.source)

        viewModel.handleSharedImage("content://b")
        viewModel.replaceWithWaitingShare()
        advanceUntilIdle()
        assertEquals(listOf("content://a", "content://b"), photos.decoded)
        assertNull(viewModel.uiState.value.waitingShare)
        assertFalse(viewModel.uiState.value.askToReplaceItem)
    }

    @Test
    fun aDirectShareThatFailsOpensInTheEditor() {
        preferences = CropPreferences()
        flowTest { viewModel ->
            host.sendAnswers += ImageSendResult.Unreachable
            viewModel.handleSharedImage("content://a")
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.pendingCrop!!.needsRetry)
            send(viewModel, success)
            assertNull(viewModel.uiState.value.pendingCrop)
            assertEquals(deliveryIds()[0], deliveryIds()[1])
        }
    }

    @Test
    fun aHostErrorKeepsTheCameraOpenButIsShownOnTheHomeScreen() {
        preferences = CropPreferences()
        flowTest { viewModel ->
            openCamera(viewModel)
            host.pingAnswer = { PingResult.HostError(HostErrorKind.RATE_LIMITED) }
            viewModel.refreshConnectionStatus()
            advanceTimeBy(1_000L)
            assertEquals(CameraMode.CAPTURE, viewModel.uiState.value.cameraMode)
            assertTrue(viewModel.uiState.value.status is ConnectionStatus.Connected)
            assertEquals(HostErrorKind.RATE_LIMITED.message, viewModel.uiState.value.feedbackMessage)

            viewModel.closeCamera()
            viewModel.refreshConnectionStatus()
            advanceTimeBy(1_000L)
            assertEquals(
                ConnectionStatus.HostProblem("PC", HostErrorKind.RATE_LIMITED),
                viewModel.uiState.value.status,
            )
        }
    }

    @Test
    fun aLostAnswerIsRetriedWithTheSameIdAndANewNumber() = flowTest { viewModel ->
        recordNote(viewModel)
        host.sendAnswers += listOf(ImageSendResult.Unconfirmed, success)
        viewModel.confirmCrop()
        advanceUntilIdle()
        val (first, second) = host.sent
        assertArrayEquals(first.second, second.second)
        assertEquals(first.first + 1L, second.first)
        assertNull(viewModel.uiState.value.pendingCrop)
    }

    @Test
    fun lockingClearsConnectedUntilThePcAnswersAgain() = flowTest { viewModel ->
        assertTrue(viewModel.uiState.value.status is ConnectionStatus.Connected)
        viewModel.onDeviceLocked()
        assertEquals(ConnectionStatus.Checking, viewModel.uiState.value.status)
        viewModel.onAppOpenedOrUnlocked(forceReconnect = true)
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.status is ConnectionStatus.Connected)
    }

    @Test
    fun unpairingDuringASendStaysUnpaired() = flowTest { viewModel ->
        recordNote(viewModel)
        host.sendDelayMs = 5_000L
        host.sendAnswers += success
        viewModel.confirmCrop()
        advanceTimeBy(1_000L)
        assertEquals(1, host.sent.size)
        viewModel.unpairDevice()
        advanceUntilIdle()
        assertEquals(ConnectionStatus.Unpaired, viewModel.uiState.value.status)
        assertNull(storage.stored)
        assertEquals(1, host.unpaired.size)
    }

    @Test
    fun unpairingWithoutThePcStillClearsTheKeysAndSaysWhatToDo() = flowTest { viewModel ->
        host.confirmsUnpair = false
        viewModel.unpairDevice()
        advanceTimeBy(1_000L)
        assertNull(storage.stored)
        assertTrue(viewModel.uiState.value.feedbackMessage!!.contains("Unpair Device on your PC"))
    }

    @Test
    fun aRefusalWithoutProofKeepsThePairing() = flowTest { viewModel ->
        host.pingAnswer = { PingResult.Unverified }
        viewModel.refreshConnectionStatus()
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.status is ConnectionStatus.SessionExpired)
        assertNotNull(storage.stored)
    }

    @Test
    fun aMovedPcIsFoundAndRememberedOnlyIfItConfirmsTheAddress() = flowTest { viewModel ->
        val moved = Endpoint("192.168.1.77", 54821)
        foundAt = moved
        host.pingAnswer = { PingResult.Unreachable }
        viewModel.refreshConnectionStatus()
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.status is ConnectionStatus.Connected)
        assertEquals("192.168.1.10", storage.stored!!.ip)

        host.pingAnswer = { session ->
            if (session.ip == moved.ip) PingResult.Connected("copy_only", null, endpoint = moved) else PingResult.Unreachable
        }
        viewModel.refreshConnectionStatus()
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.status is ConnectionStatus.Connected)
        assertEquals("192.168.1.77", storage.stored!!.ip)
    }

    /** Locks, lets [whileLocked] change the world, and unlocks. Only pings after the unlock count. */
    private fun TestScope.unlock(viewModel: LanClipViewModel, whileLocked: () -> Unit = {}) {
        viewModel.onDeviceLocked()
        whileLocked()
        advanceUntilIdle()
        host.pings = 0
        searches = 0
        viewModel.onAppOpenedOrUnlocked(forceReconnect = true)
    }

    @Test
    fun anUnlockBeforeWifiIsUsableConnectsWithoutATap() = flowTest { viewModel ->
        val seen = mutableListOf<ConnectionStatus>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect { seen += it.status }
        }
        unlock(viewModel) {
            host.pingAnswer = {
                if (host.pings < 5) PingResult.Unreachable else PingResult.Connected("copy_only", null)
            }
        }
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.status is ConnectionStatus.Connected)
        assertEquals(5, host.pings)
        assertTrue(seen.toString(), seen.all { it is ConnectionStatus.Connected || it is ConnectionStatus.Checking })
    }

    @Test
    fun retriesEndWhenThePcStaysAway() = flowTest { viewModel ->
        unlock(viewModel) { host.pingAnswer = { PingResult.Unreachable } }
        advanceTimeBy(3_000L)
        assertEquals(ConnectionStatus.Checking, viewModel.uiState.value.status)
        advanceUntilIdle()
        assertEquals(ConnectionStatus.Unreachable("PC", "Timeout"), viewModel.uiState.value.status)
        assertEquals(5, host.pings)
        assertEquals(2, searches)
        assertFalse(viewModel.uiState.value.isRefreshing)
        assertNotNull(storage.stored)
    }

    @Test
    fun wifiThatArrivesAfterAnUnlockConnects() = flowTest { viewModel ->
        for (arrivesAfterMs in listOf(1_000L, 10_000L)) {
            unlock(viewModel) { wifi.wifiNetwork.value = null }
            advanceTimeBy(arrivesAfterMs)
            val expected = if (arrivesAfterMs < 3_000L) {
                ConnectionStatus.Checking
            } else {
                ConnectionStatus.Unreachable("PC", "No active Wi-Fi")
            }
            assertEquals(expected, viewModel.uiState.value.status)
            wifi.wifiNetwork.value = testNetwork()
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.status is ConnectionStatus.Connected)
        }
    }

    @Test
    fun wifiThatDropsDuringRetriesCountsAsAFailedAttempt() = flowTest { viewModel ->
        unlock(viewModel) { host.pingAnswer = { PingResult.Unreachable } }
        advanceTimeBy(500L)
        wifi.wifiNetwork.value = null
        advanceUntilIdle()
        assertEquals(ConnectionStatus.Unreachable("PC", "No active Wi-Fi"), viewModel.uiState.value.status)
        assertFalse(viewModel.uiState.value.isRefreshing)
    }

    @Test
    fun lockingOrLeavingStopsTheRetriesUntilTheNextUnlock() = flowTest { viewModel ->
        for (leave in listOf(viewModel::onDeviceLocked, viewModel::onStop)) {
            unlock(viewModel) { host.pingAnswer = { PingResult.Unreachable } }
            advanceTimeBy(1_500L)
            assertEquals(3, host.pings)
            leave()
            advanceUntilIdle()
            assertEquals(3, host.pings)
            assertTrue(viewModel.uiState.value.status is ConnectionStatus.Unreachable)

            unlock(viewModel) { host.pingAnswer = { PingResult.Connected("copy_only", null) } }
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.status is ConnectionStatus.Connected)
        }
    }

    @Test
    fun aScanDuringRetriesIsNotOverwritten() = flowTest { viewModel ->
        unlock(viewModel) { host.pingAnswer = { PingResult.Unreachable } }
        advanceTimeBy(1_500L)
        val pingsBefore = host.pings
        val hello = HostHello("2.1.0", "copy_only", null, audioEnabled = false, audioWriteEnabled = false)
        host.handshakeDelayMs = 20_000L
        host.handshakeAnswer = Result.success(HandshakeOutcome(testSession(), hello))
        viewModel.onQrDecoded(qrCode())
        advanceTimeBy(15_000L)
        assertEquals(ConnectionStatus.Pairing("NEW-PC"), viewModel.uiState.value.status)
        assertEquals(pingsBefore, host.pings)

        host.pingAnswer = { PingResult.Connected("copy_only", null) }
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.status is ConnectionStatus.Connected)
        assertFalse(viewModel.uiState.value.isRefreshing)
    }

    @Test
    fun aMovedPcIsFoundByTheSecondSearch() = flowTest { viewModel ->
        val moved = Endpoint("192.168.1.77", 54821)
        unlock(viewModel) {
            host.pingAnswer = { session ->
                if (session.ip == moved.ip) {
                    PingResult.Connected("copy_only", null, endpoint = moved)
                } else {
                    PingResult.Unreachable
                }
            }
        }
        advanceTimeBy(1_500L)
        assertEquals(1, searches)
        foundAt = moved
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.status is ConnectionStatus.Connected)
        assertEquals(moved.ip, storage.stored!!.ip)
    }

    @Test
    fun anAnswerFromThePcIsNotRetried() = flowTest { viewModel ->
        unlock(viewModel) { host.pingAnswer = { PingResult.Unverified } }
        advanceUntilIdle()
        assertEquals(ConnectionStatus.SessionExpired("PC"), viewModel.uiState.value.status)
        assertEquals(1, host.pings)

        unlock(viewModel) { host.pingAnswer = { PingResult.Connected("disabled", null) } }
        advanceUntilIdle()
        assertEquals(ConnectionStatus.Unreachable("PC", "DISABLED"), viewModel.uiState.value.status)
        assertEquals(1, host.pings)
    }
}

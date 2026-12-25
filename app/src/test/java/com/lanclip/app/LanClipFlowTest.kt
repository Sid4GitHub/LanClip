package com.lanclip.app

import android.app.Application
import android.content.Context
import android.net.Network
import androidx.lifecycle.viewModelScope
import com.lanclip.app.audio.AudioPayload
import com.lanclip.app.audio.AudioRecordOutcome
import com.lanclip.app.audio.VoiceRecorder
import com.lanclip.app.camera.NormalizedCropRect
import com.lanclip.app.crypto.CropPreferences
import com.lanclip.app.crypto.PairedSession
import com.lanclip.app.crypto.PairingQrData
import com.lanclip.app.crypto.SessionRepository
import com.lanclip.app.crypto.SessionVault
import com.lanclip.app.network.Endpoint
import com.lanclip.app.network.HandshakeOutcome
import com.lanclip.app.network.HostLink
import com.lanclip.app.network.ImageSendResult
import com.lanclip.app.network.PingResult
import com.lanclip.app.network.WifiSource
import com.lanclip.app.ui.ConnectionStatus
import com.lanclip.app.ui.LanClipDependencies
import com.lanclip.app.ui.LanClipViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Runs the real view model with fake storage, network and microphone. */
@OptIn(ExperimentalCoroutinesApi::class)
class LanClipFlowTest {
    private val storage = MemorySessionStorage().apply { stored = testSession() }

    private inner class FakeRepository : SessionRepository {
        private val vault = SessionVault(storage)

        // Voice notes only, so no camera or bitmap is needed.
        override val cropPreferencesFlow = MutableStateFlow(CropPreferences(cameraEnabled = false, audioEnabled = true))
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
        private val network = testNetwork()
        override val wifiNetwork = MutableStateFlow<Network?>(network)
        override fun start() = Unit
        override fun stop() = Unit
        override fun currentWifiNetwork(): Network = network
        override fun syncCurrentNetwork(): Network = network
    }

    private class FakeHost : HostLink {
        var pingAnswer: (PairedSession) -> PingResult = { PingResult.Connected("copy_only", null, hostAudioEnabled = true) }
        val sendAnswers = ArrayDeque<ImageSendResult>()
        var sendDelayMs = 0L
        val sent = mutableListOf<Pair<Long, ByteArray>>()

        override suspend fun performHandshake(
            wifiNetwork: Network,
            qrData: PairingQrData,
            clientName: String,
        ): Result<HandshakeOutcome> = error("not used")

        override suspend fun ping(wifiNetwork: Network, session: PairedSession, seqNum: Long): PingResult =
            pingAnswer(session)

        override suspend fun sendMedia(
            wifiNetwork: Network,
            session: PairedSession,
            seqNum: Long,
            flag: Byte,
            plaintext: ByteArray,
        ): ImageSendResult {
            sent += seqNum to plaintext.copyOf()
            delay(sendDelayMs)
            return sendAnswers.removeFirst()
        }

        override fun resetConnectionPool() = Unit
        override fun shutdown() = Unit
    }

    private class FakeRecorder : VoiceRecorder {
        override val amplitude = MutableStateFlow(0f)
        override val elapsedMs = MutableStateFlow(0L)
        override suspend fun recordUntilStopped(context: Context): AudioRecordOutcome =
            AudioRecordOutcome.Recorded(AudioPayload(ByteArray(100) { 7 }, durationMs = 1_000L))

        override fun requestStop() = Unit
    }

    private val host = FakeHost()
    private var foundAt: Endpoint? = null
    private val success = ImageSendResult.Success("copied", null, "transcribed")

    @Before
    fun setUp() = Dispatchers.setMain(StandardTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun flowTest(body: suspend TestScope.(LanClipViewModel) -> Unit) = runTest {
        val viewModel = LanClipViewModel(
            Application(),
            LanClipDependencies(FakeRepository(), FakeWifi(), host, { _, _ -> foundAt }, FakeRecorder()),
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

    /**
     * Closing the review after a failed send is BUG-04 in FUNCTIONAL_IMPROVEMENTS.md, not a goal. When that is
     * fixed, the review should stay open here.
     */
    @Test
    fun aFailedSendIsReportedAndANewNoteCanBeSent() = flowTest { viewModel ->
        recordNote(viewModel)
        host.sendAnswers += ImageSendResult.Unreachable
        viewModel.confirmCrop(NormalizedCropRect())
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.status is ConnectionStatus.Unreachable)
        assertNull(viewModel.uiState.value.pendingCrop)
        assertNotNull(storage.stored)

        viewModel.refreshConnectionStatus()
        advanceUntilIdle()
        recordNote(viewModel)
        host.sendAnswers += success
        viewModel.confirmCrop(NormalizedCropRect())
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.status is ConnectionStatus.Connected)
        assertNull(viewModel.uiState.value.pendingCrop)
        assertEquals(0, viewModel.uiState.value.recordedAudioBytes)
        // The second send still had the audio, not a wiped buffer.
        assertTrue(host.sent.last().second.drop(16).all { it == 7.toByte() })
    }

    @Test
    fun aLostAnswerIsRetriedWithTheSameIdAndANewNumber() = flowTest { viewModel ->
        recordNote(viewModel)
        host.sendAnswers += listOf(ImageSendResult.Unconfirmed, success)
        viewModel.confirmCrop(NormalizedCropRect())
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
        viewModel.confirmCrop(NormalizedCropRect())
        advanceTimeBy(1_000L)
        assertEquals(1, host.sent.size)
        viewModel.unpairDevice()
        advanceUntilIdle()
        assertEquals(ConnectionStatus.Unpaired, viewModel.uiState.value.status)
        assertNull(storage.stored)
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
}

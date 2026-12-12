package com.lanclip.app.ui

import android.app.Application
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lanclip.app.camera.ImagePayloadProvider
import com.lanclip.app.crypto.PairingQrData
import com.lanclip.app.crypto.SessionStore
import com.lanclip.app.network.ImageSendResult
import com.lanclip.app.network.LanClipClient
import com.lanclip.app.network.PingResult
import com.lanclip.app.network.WifiNetworkMonitor
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class CameraMode {
    OFF,
    CAPTURE,
    QR_SCAN,
}

sealed class ConnectionStatus {
    data object Checking : ConnectionStatus()
    data object Unpaired : ConnectionStatus()
    data class Pairing(val host: String) : ConnectionStatus()
    data class Connected(val host: String, val hostMode: String) : ConnectionStatus()
    data class SessionExpired(val host: String) : ConnectionStatus()
    data class Unreachable(val host: String, val reason: String) : ConnectionStatus()
}

data class LanClipUiState(
    val status: ConnectionStatus = ConnectionStatus.Checking,
    val cameraMode: CameraMode = CameraMode.OFF,
    val isCapturing: Boolean = false,
    val isRefreshing: Boolean = false,
    val flashEnabled: Boolean = false,
    val maxImageKb: Int? = null,
    val shutterFlashTick: Long = 0L,
    val feedbackMessage: String? = null,
    val lastCaptureSummary: String? = null,
    val pairedSuccessTick: Long = 0L,
    val captureSuccessTick: Long = 0L,
)

internal object LanClipStateTransitions {
    fun openCamera(state: LanClipUiState): LanClipUiState =
        if (state.status is ConnectionStatus.Connected) {
            state.copy(cameraMode = CameraMode.CAPTURE)
        } else {
            state.copy(feedbackMessage = "Pair and connect to your PC before opening the camera")
        }

    fun openQrScanner(state: LanClipUiState): LanClipUiState =
        state.copy(cameraMode = CameraMode.QR_SCAN, flashEnabled = false)

    fun closeCamera(state: LanClipUiState, reasonFeedback: String? = null): LanClipUiState =
        state.copy(
            cameraMode = CameraMode.OFF,
            flashEnabled = false,
            feedbackMessage = reasonFeedback ?: state.feedbackMessage,
        )
}

class LanClipViewModel(application: Application) : AndroidViewModel(application) {
    companion object {
        const val CAMERA_IDLE_TIMEOUT_MS = 60_000L
        private const val FEEDBACK_DURATION_MS = 2800L
    }

    private val sessionStore = SessionStore(application)
    private val wifiMonitor = WifiNetworkMonitor(application)
    private val client = LanClipClient()

    private val _uiState = MutableStateFlow(LanClipUiState())
    val uiState: StateFlow<LanClipUiState> = _uiState.asStateFlow()

    private var idleCloseJob: Job? = null
    private var feedbackJob: Job? = null
    private var refreshJob: Job? = null

    init {
        wifiMonitor.start()
        viewModelScope.launch {
            wifiMonitor.wifiNetwork.collect {
                refreshConnectionStatus()
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        idleCloseJob?.cancel()
        feedbackJob?.cancel()
        refreshJob?.cancel()
        wifiMonitor.stop()
        client.shutdown()
    }

    fun onResume() {
        refreshConnectionStatus()
    }

    fun onStop() {
        if (_uiState.value.cameraMode != CameraMode.OFF) {
            closeCamera()
        }
    }

    fun refreshConnectionStatus() {
        if (refreshJob?.isActive == true) return
        val currentStatus = _uiState.value.status
        if (currentStatus is ConnectionStatus.Pairing) return

        refreshJob = viewModelScope.launch {
            _uiState.update { it.copy(isRefreshing = true) }
            try {
                val session = sessionStore.getSession()
                if (session == null) {
                    _uiState.update { state ->
                        val next = if (state.status is ConnectionStatus.SessionExpired) {
                            state.status
                        } else {
                            ConnectionStatus.Unpaired
                        }
                        state.copy(status = next)
                    }
                    return@launch
                }
                val wifi = wifiMonitor.currentWifiNetwork()
                if (wifi == null) {
                    session.wipeInMemory()
                    _uiState.update {
                        it.copy(status = ConnectionStatus.Unreachable(session.host, "No active Wi-Fi"))
                    }
                    return@launch
                }

                val alloc = sessionStore.allocateNextSeqNum()
                session.wipeInMemory()
                if (alloc == null) {
                    _uiState.update { it.copy(status = ConnectionStatus.Unpaired) }
                    return@launch
                }

                val (activeSession, seqNum) = alloc
                var clearExpiredSession = false
                try {
                    val res = client.ping(wifi, activeSession, seqNum)
                    if (res is PingResult.SessionExpired) {
                        clearExpiredSession = true
                    }
                    _uiState.update { state ->
                        val nextStatus = when (res) {
                            is PingResult.Connected -> ConnectionStatus.Connected(activeSession.host, res.hostMode)
                            PingResult.SessionExpired -> ConnectionStatus.SessionExpired(activeSession.host)
                            is PingResult.Forbidden -> ConnectionStatus.Unreachable(activeSession.host, res.reason)
                            PingResult.Unreachable -> ConnectionStatus.Unreachable(activeSession.host, "Timeout")
                        }
                        val nextMaxKb = if (res is PingResult.Connected) res.maxImageKb else state.maxImageKb
                        state.copy(status = nextStatus, maxImageKb = nextMaxKb)
                    }
                } finally {
                    activeSession.wipeInMemory()
                }
                if (clearExpiredSession) {
                    sessionStore.clearSession()
                }
            } finally {
                _uiState.update { it.copy(isRefreshing = false) }
            }
        }
    }

    fun openCamera() {
        val prev = _uiState.value
        val next = LanClipStateTransitions.openCamera(prev)
        _uiState.value = next
        if (next.cameraMode == CameraMode.CAPTURE) {
            refreshConnectionStatus()
            restartIdleCloseTimer()
        } else if (next.feedbackMessage != null) {
            scheduleFeedbackClear()
        }
    }

    fun openQrScanner() {
        _uiState.update { LanClipStateTransitions.openQrScanner(it) }
        restartIdleCloseTimer()
    }

    fun closeCamera(reasonFeedback: String? = null) {
        idleCloseJob?.cancel()
        idleCloseJob = null
        _uiState.update { LanClipStateTransitions.closeCamera(it, reasonFeedback) }
        if (reasonFeedback != null) {
            scheduleFeedbackClear()
        }
    }

    fun onCameraInteraction() {
        if (_uiState.value.cameraMode != CameraMode.OFF && !_uiState.value.isCapturing) {
            restartIdleCloseTimer()
        }
    }

    fun toggleFlash() {
        _uiState.update { it.copy(flashEnabled = !it.flashEnabled) }
        onCameraInteraction()
    }

    fun onQrDecoded(qrData: PairingQrData) {
        idleCloseJob?.cancel()
        idleCloseJob = null

        viewModelScope.launch {
            val wifi = wifiMonitor.currentWifiNetwork()
            if (wifi == null) {
                _uiState.update {
                    it.copy(
                        cameraMode = CameraMode.OFF,
                        flashEnabled = false,
                        feedbackMessage = "Connect to the same private Wi-Fi first",
                    )
                }
                scheduleFeedbackClear()
                return@launch
            }

            _uiState.update {
                it.copy(
                    cameraMode = CameraMode.OFF,
                    flashEnabled = false,
                    status = ConnectionStatus.Pairing(qrData.host),
                )
            }

            val deviceLabel = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
            val result = client.performHandshake(wifi, qrData, deviceLabel)
            result.fold(
                onSuccess = { outcome ->
                    val newSession = outcome.session
                    try {
                        sessionStore.saveSession(newSession)
                        _uiState.update {
                            it.copy(
                                status = ConnectionStatus.Connected(newSession.host, "copy_only"),
                                maxImageKb = outcome.maxImageKb,
                                cameraMode = CameraMode.OFF,
                                feedbackMessage = "Paired with ${newSession.host} — tap Open Camera to snap",
                                pairedSuccessTick = it.pairedSuccessTick + 1L,
                            )
                        }
                    } finally {
                        newSession.wipeInMemory()
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            status = ConnectionStatus.Unpaired,
                            cameraMode = CameraMode.OFF,
                            feedbackMessage = "Pairing failed: ${err.message ?: "Error"}",
                        )
                    }
                },
            )
            scheduleFeedbackClear()
        }
    }

    fun onQrInvalid(message: String) {
        onCameraInteraction()
        showFeedback(message)
    }

    fun captureAndSend(provider: ImagePayloadProvider?) {
        if (provider == null || _uiState.value.isCapturing) return

        viewModelScope.launch {
            val wifi = wifiMonitor.currentWifiNetwork()
            if (wifi == null) {
                showFeedback("Check Wi-Fi connection")
                return@launch
            }

            val alloc = sessionStore.allocateNextSeqNum()
            if (alloc == null) {
                closeCamera("Scan PC QR code to pair first")
                _uiState.update { it.copy(status = ConnectionStatus.Unpaired) }
                return@launch
            }

            idleCloseJob?.cancel()
            val (session, seqNum) = alloc
            _uiState.update {
                it.copy(
                    isCapturing = true,
                    shutterFlashTick = it.shutterFlashTick + 1L,
                )
            }

            var payloadBytesWiper: (() -> Unit)? = null
            try {
                val targetMaxKb = _uiState.value.maxImageKb
                val payload = provider.captureImage(maxImageKb = targetMaxKb)
                payloadBytesWiper = { payload.wipe() }

                val sendResult = client.sendImage(
                    wifiNetwork = wifi,
                    session = session,
                    seqNum = seqNum,
                    imageFlag = payload.frameFlag,
                    compressedPlaintext = payload.bytes,
                )

                if (sendResult is ImageSendResult.SessionExpired) {
                    sessionStore.clearSession()
                }
                _uiState.update { state ->
                    when (sendResult) {
                        is ImageSendResult.Success -> {
                            val isPasted = sendResult.status == "pasted"
                            val msg = if (isPasted) "Pasted to PC" else "Copied to PC"
                            val summary = if (isPasted) {
                                "Last snap pasted to ${session.host}"
                            } else {
                                "Last snap copied to ${session.host}"
                            }
                            state.copy(
                                status = ConnectionStatus.Connected(
                                    session.host,
                                    if (isPasted) "auto_paste" else "copy_only",
                                ),
                                maxImageKb = sendResult.maxImageKb,
                                feedbackMessage = msg,
                                lastCaptureSummary = summary,
                                captureSuccessTick = state.captureSuccessTick + 1L,
                            )
                        }
                        ImageSendResult.SessionExpired -> state.copy(
                            status = ConnectionStatus.SessionExpired(session.host),
                            cameraMode = CameraMode.OFF,
                            flashEnabled = false,
                            feedbackMessage = "Session expired — scan QR to re-pair",
                        )
                        is ImageSendResult.Rejected -> state.copy(
                            feedbackMessage = "Host rejected: ${sendResult.message}",
                        )
                        ImageSendResult.Unreachable -> state.copy(
                            status = ConnectionStatus.Unreachable(session.host, "Unreachable"),
                            feedbackMessage = "PC unreachable — check Wi-Fi or re-scan",
                        )
                    }
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(feedbackMessage = "Capture error: ${e.message ?: "Failed"}")
                }
            } finally {
                payloadBytesWiper?.invoke()
                session.wipeInMemory()
                _uiState.update { it.copy(isCapturing = false) }
                if (_uiState.value.cameraMode != CameraMode.OFF) {
                    restartIdleCloseTimer()
                }
            }
            scheduleFeedbackClear()
        }
    }

    fun unpairDevice() {
        viewModelScope.launch {
            idleCloseJob?.cancel()
            idleCloseJob = null
            sessionStore.clearSession()
            _uiState.update {
                it.copy(
                    status = ConnectionStatus.Unpaired,
                    cameraMode = CameraMode.OFF,
                    flashEnabled = false,
                    lastCaptureSummary = null,
                    feedbackMessage = "Session keys wiped",
                )
            }
            scheduleFeedbackClear()
        }
    }

    private fun restartIdleCloseTimer() {
        idleCloseJob?.cancel()
        idleCloseJob = viewModelScope.launch {
            delay(CAMERA_IDLE_TIMEOUT_MS)
            if (_uiState.value.cameraMode != CameraMode.OFF && !_uiState.value.isCapturing) {
                closeCamera("Camera closed to save battery")
            }
        }
    }

    private fun showFeedback(message: String) {
        _uiState.update { it.copy(feedbackMessage = message) }
        scheduleFeedbackClear()
    }

    private fun scheduleFeedbackClear() {
        feedbackJob?.cancel()
        feedbackJob = viewModelScope.launch {
            delay(FEEDBACK_DURATION_MS)
            _uiState.update { it.copy(feedbackMessage = null) }
        }
    }
}

package com.lanclip.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.net.Network
import android.net.Uri
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lanclip.app.camera.ImagePayload
import com.lanclip.app.camera.ImagePayloadEncoder
import com.lanclip.app.camera.ImagePayloadProvider
import com.lanclip.app.camera.NormalizedCropRect
import com.lanclip.app.camera.SharedImageDecoder
import com.lanclip.app.crypto.PairingQrData
import com.lanclip.app.crypto.SessionStore
import com.lanclip.app.network.ImageSendResult
import com.lanclip.app.network.LanClipClient
import com.lanclip.app.network.PingResult
import com.lanclip.app.network.WifiNetworkMonitor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

enum class CameraMode {
    OFF,
    CAPTURE,
    QR_SCAN,
}

enum class CropSource {
    CAMERA,
    GALLERY_SHARE,
}

class PendingCropState(
    val id: Long,
    val bitmap: Bitmap,
    val source: CropSource,
)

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
    val isProcessingSharedImage: Boolean = false,
    val flashEnabled: Boolean = false,
    val cropAfterCameraCapture: Boolean = false,
    val cropAfterGalleryShare: Boolean = false,
    val pendingCrop: PendingCropState? = null,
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

    fun cameraModeAfterCropConfirm(): CameraMode = CameraMode.OFF

    fun cameraModeAfterCropCancel(source: CropSource, status: ConnectionStatus): CameraMode =
        if (source == CropSource.CAMERA && status is ConnectionStatus.Connected) {
            CameraMode.CAPTURE
        } else {
            CameraMode.OFF
        }
}

class LanClipViewModel(application: Application) : AndroidViewModel(application) {
    companion object {
        const val CAMERA_IDLE_TIMEOUT_MS = 60_000L
        private const val FEEDBACK_DURATION_MS = 2800L
        private const val WIFI_COLD_START_WAIT_MS = 3_000L
    }

    private val sessionStore = SessionStore(application)
    private val wifiMonitor = WifiNetworkMonitor(application)
    private val client = LanClipClient()

    private val _uiState = MutableStateFlow(LanClipUiState())
    val uiState: StateFlow<LanClipUiState> = _uiState.asStateFlow()

    private var idleCloseJob: Job? = null
    private var feedbackJob: Job? = null
    private var refreshJob: Job? = null
    private var shareJob: Job? = null
    private var captureJob: Job? = null
    private var pairingJob: Job? = null
    private var nextCropId: Long = 1L

    init {
        wifiMonitor.start()
        viewModelScope.launch {
            sessionStore.cropPreferencesFlow.collect { prefs ->
                _uiState.update {
                    it.copy(
                        cropAfterCameraCapture = prefs.cropAfterCameraCapture,
                        cropAfterGalleryShare = prefs.cropAfterGalleryShare,
                    )
                }
            }
        }
        viewModelScope.launch {
            wifiMonitor.wifiNetwork.collect {
                refreshConnectionStatus()
            }
        }
    }

    override fun onCleared() {
        idleCloseJob?.cancel()
        feedbackJob?.cancel()
        refreshJob?.cancel()
        shareJob?.cancel()
        captureJob?.cancel()
        pairingJob?.cancel()
        _uiState.update { it.copy(pendingCrop = null) }
        wifiMonitor.stop()
        client.shutdown()
    }

    fun onResume() {
        refreshConnectionStatus()
    }

    fun onStop() {
        if (_uiState.value.cameraMode != CameraMode.OFF && _uiState.value.pendingCrop == null) {
            closeCamera()
        }
    }

    fun setCropAfterCameraCapture(enabled: Boolean) {
        _uiState.update { it.copy(cropAfterCameraCapture = enabled) }
        viewModelScope.launch {
            sessionStore.setCropAfterCameraCapture(enabled)
        }
    }

    fun setCropAfterGalleryShare(enabled: Boolean) {
        _uiState.update { it.copy(cropAfterGalleryShare = enabled) }
        viewModelScope.launch {
            sessionStore.setCropAfterGalleryShare(enabled)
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
                session.wipeInMemory()
                pingHostWithSession(wifi)
            } finally {
                _uiState.update { it.copy(isRefreshing = false) }
            }
        }
    }

    private suspend fun pingHostWithSession(wifi: Network): ConnectionStatus {
        val alloc = sessionStore.allocateNextSeqNum()
        if (alloc == null) {
            _uiState.update { it.copy(status = ConnectionStatus.Unpaired) }
            return ConnectionStatus.Unpaired
        }

        val (activeSession, seqNum) = alloc
        var clearExpiredSession = false
        val computedStatus: ConnectionStatus
        try {
            val res = client.ping(wifi, activeSession, seqNum)
            if (res is PingResult.SessionExpired) {
                clearExpiredSession = true
            }
            computedStatus = when (res) {
                is PingResult.Connected -> ConnectionStatus.Connected(activeSession.host, res.hostMode)
                PingResult.SessionExpired -> ConnectionStatus.SessionExpired(activeSession.host)
                is PingResult.Forbidden -> ConnectionStatus.Unreachable(activeSession.host, res.reason)
                PingResult.Unreachable -> ConnectionStatus.Unreachable(activeSession.host, "Timeout")
            }
            _uiState.update { state ->
                val nextMaxKb = if (res is PingResult.Connected) res.maxImageKb else state.maxImageKb
                state.copy(status = computedStatus, maxImageKb = nextMaxKb)
            }
        } finally {
            activeSession.wipeInMemory()
        }
        if (clearExpiredSession) {
            sessionStore.clearSession()
        }
        return computedStatus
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
        val st = _uiState.value
        if (st.cameraMode != CameraMode.OFF && st.pendingCrop == null && !st.isCapturing) {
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
        pairingJob?.cancel()

        pairingJob = viewModelScope.launch {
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
        val snapshot = _uiState.value
        if (provider == null || snapshot.isCapturing || snapshot.pendingCrop != null) return

        captureJob?.cancel()
        captureJob = viewModelScope.launch {
            val wifi = wifiMonitor.currentWifiNetwork()
            if (wifi == null) {
                showFeedback("Check Wi-Fi connection")
                return@launch
            }

            val existingSession = sessionStore.getSession()
            if (existingSession == null) {
                closeCamera("Scan PC QR code to pair first")
                _uiState.update { it.copy(status = ConnectionStatus.Unpaired) }
                return@launch
            }
            existingSession.wipeInMemory()

            idleCloseJob?.cancel()
            idleCloseJob = null
            _uiState.update {
                it.copy(
                    isCapturing = true,
                    shutterFlashTick = it.shutterFlashTick + 1L,
                )
            }

            try {
                if (_uiState.value.cropAfterCameraCapture) {
                    val cropBitmap = provider.captureBitmapForCrop()
                    val cropState = PendingCropState(
                        id = nextCropId++,
                        bitmap = cropBitmap,
                        source = CropSource.CAMERA,
                    )
                    _uiState.update {
                        it.copy(
                            isCapturing = false,
                            pendingCrop = cropState,
                        )
                    }
                    return@launch
                }

                val targetMaxKb = _uiState.value.maxImageKb
                val payload = provider.captureImage(maxImageKb = targetMaxKb)
                sendPreparedPayload(
                    wifi = wifi,
                    payload = payload,
                    summaryNoun = "snap",
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _uiState.update {
                    it.copy(feedbackMessage = "Capture error: ${e.message ?: "Failed"}")
                }
            } finally {
                _uiState.update { it.copy(isCapturing = false) }
                val st = _uiState.value
                if (st.cameraMode != CameraMode.OFF && st.pendingCrop == null) {
                    restartIdleCloseTimer()
                }
            }
            scheduleFeedbackClear()
        }
    }

    fun confirmCrop(cropRect: NormalizedCropRect, rotationDegrees: Int = 0) {
        val currentState = _uiState.value
        val crop = currentState.pendingCrop ?: return
        if (currentState.isCapturing) return

        captureJob?.cancel()
        captureJob = viewModelScope.launch {
            val wifi = wifiMonitor.currentWifiNetwork()
            if (wifi == null) {
                showFeedback("Check Wi-Fi connection")
                return@launch
            }

            _uiState.update { it.copy(isCapturing = true) }
            try {
                val targetMaxKb = _uiState.value.maxImageKb
                val payload = withContext(Dispatchers.Default) {
                    ImagePayloadEncoder.encodeBitmap(
                        source = crop.bitmap,
                        maxImageKb = targetMaxKb,
                        cropRect = cropRect,
                        rotationDegrees = rotationDegrees,
                    )
                }
                val summaryNoun = if (crop.source == CropSource.CAMERA) "snap" else "shared photo"
                sendPreparedPayload(
                    wifi = wifi,
                    payload = payload,
                    summaryNoun = summaryNoun,
                    cropSourceForReturn = crop.source,
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _uiState.update {
                    it.copy(feedbackMessage = "Crop error: ${e.message ?: "Failed"}")
                }
            } finally {
                _uiState.update { it.copy(isCapturing = false) }
                val st = _uiState.value
                if (st.cameraMode != CameraMode.OFF && st.pendingCrop == null) {
                    restartIdleCloseTimer()
                }
            }
            scheduleFeedbackClear()
        }
    }

    fun cancelCrop() {
        val currentState = _uiState.value
        val crop = currentState.pendingCrop ?: return
        if (currentState.isCapturing) return

        _uiState.update { state ->
            val nextMode = LanClipStateTransitions.cameraModeAfterCropCancel(crop.source, state.status)
            state.copy(
                pendingCrop = null,
                cameraMode = nextMode,
                flashEnabled = nextMode != CameraMode.OFF && state.flashEnabled,
            )
        }
        val st = _uiState.value
        if (st.cameraMode != CameraMode.OFF) {
            restartIdleCloseTimer()
        }
    }

    fun handleSharedImage(uri: Uri) {
        shareJob?.cancel()
        captureJob?.cancel()
        shareJob = viewModelScope.launch {
            idleCloseJob?.cancel()
            idleCloseJob = null
            _uiState.update {
                it.copy(
                    isProcessingSharedImage = true,
                    isCapturing = false,
                    pendingCrop = null,
                    cameraMode = CameraMode.OFF,
                    flashEnabled = false,
                )
            }

            try {
                val existingSession = sessionStore.getSession()
                if (existingSession == null) {
                    _uiState.update {
                        it.copy(
                            status = ConnectionStatus.Unpaired,
                            feedbackMessage = "Scan PC QR code to pair first",
                        )
                    }
                    return@launch
                }
                val savedHost = existingSession.host
                existingSession.wipeInMemory()

                val wifi = wifiMonitor.currentWifiNetwork()
                    ?: withTimeoutOrNull(WIFI_COLD_START_WAIT_MS.milliseconds) {
                        wifiMonitor.wifiNetwork.filterNotNull().first()
                    }
                if (wifi == null) {
                    _uiState.update {
                        it.copy(
                            status = ConnectionStatus.Unreachable(savedHost, "No active Wi-Fi"),
                            feedbackMessage = "Check Wi-Fi connection",
                        )
                    }
                    return@launch
                }

                // Ensure host status and max_image_kb are fresh on cold launch before encoding/cropping.
                if (_uiState.value.status !is ConnectionStatus.Connected) {
                    val refreshedStatus = pingHostWithSession(wifi)
                    if (refreshedStatus !is ConnectionStatus.Connected) {
                        val msg = when (refreshedStatus) {
                            ConnectionStatus.Unpaired,
                            is ConnectionStatus.SessionExpired -> "Session expired — scan QR to re-pair"
                            is ConnectionStatus.Unreachable -> if (refreshedStatus.reason == "DISABLED") {
                                "Host disabled on PC"
                            } else {
                                "PC unreachable — check Wi-Fi or re-scan"
                            }
                            else -> "Could not reach PC"
                        }
                        _uiState.update { it.copy(feedbackMessage = msg) }
                        return@launch
                    }
                }

                val decodedBitmap = SharedImageDecoder.decodeUriToUprightBitmap(getApplication(), uri)
                if (_uiState.value.cropAfterGalleryShare) {
                    val cropState = PendingCropState(
                        id = nextCropId++,
                        bitmap = decodedBitmap,
                        source = CropSource.GALLERY_SHARE,
                    )
                    _uiState.update { it.copy(pendingCrop = cropState) }
                    return@launch
                }

                val targetMaxKb = _uiState.value.maxImageKb
                val payload = try {
                    withContext(Dispatchers.Default) {
                        ImagePayloadEncoder.encodeBitmap(decodedBitmap, maxImageKb = targetMaxKb)
                    }
                } finally {
                    if (!decodedBitmap.isRecycled) {
                        decodedBitmap.recycle()
                    }
                }

                sendPreparedPayload(
                    wifi = wifi,
                    payload = payload,
                    summaryNoun = "shared photo",
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _uiState.update {
                    it.copy(feedbackMessage = "Share error: ${e.message ?: "Failed"}")
                }
            } finally {
                _uiState.update { it.copy(isProcessingSharedImage = false) }
            }
            scheduleFeedbackClear(durationMs = 4500L)
        }
    }

    private suspend fun sendPreparedPayload(
        wifi: Network,
        payload: ImagePayload,
        summaryNoun: String,
        cropSourceForReturn: CropSource? = null,
    ) {
        val alloc = sessionStore.allocateNextSeqNum()
        if (alloc == null) {
            payload.wipe()
            _uiState.update {
                it.copy(
                    status = ConnectionStatus.Unpaired,
                    cameraMode = CameraMode.OFF,
                    flashEnabled = false,
                    pendingCrop = null,
                    feedbackMessage = "Scan PC QR code to pair first",
                )
            }
            return
        }

        val (session, seqNum) = alloc
        try {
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
                val returnCameraMode = cropSourceForReturn?.let {
                    LanClipStateTransitions.cameraModeAfterCropConfirm()
                }
                val returnFlashEnabled = if (returnCameraMode == CameraMode.OFF) false else state.flashEnabled

                when (sendResult) {
                    is ImageSendResult.Success -> {
                        val isPasted = sendResult.status == "pasted"
                        val msg = if (isPasted) "Pasted to PC" else "Copied to PC"
                        val summary = if (isPasted) {
                            "Last $summaryNoun pasted to ${session.host}"
                        } else {
                            "Last $summaryNoun copied to ${session.host}"
                        }
                        state.copy(
                            status = ConnectionStatus.Connected(
                                session.host,
                                if (isPasted) "auto_paste" else "copy_only",
                            ),
                            maxImageKb = sendResult.maxImageKb,
                            pendingCrop = null,
                            cameraMode = returnCameraMode ?: state.cameraMode,
                            flashEnabled = returnFlashEnabled,
                            feedbackMessage = msg,
                            lastCaptureSummary = summary,
                            captureSuccessTick = state.captureSuccessTick + 1L,
                        )
                    }
                    ImageSendResult.SessionExpired -> state.copy(
                        status = ConnectionStatus.SessionExpired(session.host),
                        pendingCrop = null,
                        cameraMode = CameraMode.OFF,
                        flashEnabled = false,
                        feedbackMessage = "Session expired — scan QR to re-pair",
                    )
                    is ImageSendResult.Rejected -> state.copy(
                        pendingCrop = null,
                        cameraMode = returnCameraMode ?: state.cameraMode,
                        flashEnabled = returnFlashEnabled,
                        feedbackMessage = "Host rejected: ${sendResult.message}",
                    )
                    ImageSendResult.Unreachable -> state.copy(
                        status = ConnectionStatus.Unreachable(session.host, "Unreachable"),
                        pendingCrop = null,
                        cameraMode = returnCameraMode ?: state.cameraMode,
                        flashEnabled = returnFlashEnabled,
                        feedbackMessage = "PC unreachable — check Wi-Fi or re-scan",
                    )
                }
            }
        } finally {
            payload.wipe()
            session.wipeInMemory()
        }
    }

    fun unpairDevice() {
        idleCloseJob?.cancel()
        idleCloseJob = null
        shareJob?.cancel()
        shareJob = null
        captureJob?.cancel()
        captureJob = null
        pairingJob?.cancel()
        pairingJob = null
        viewModelScope.launch {
            sessionStore.clearSession()
            _uiState.update {
                it.copy(
                    status = ConnectionStatus.Unpaired,
                    cameraMode = CameraMode.OFF,
                    flashEnabled = false,
                    pendingCrop = null,
                    isCapturing = false,
                    isProcessingSharedImage = false,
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
            val st = _uiState.value
            if (st.cameraMode != CameraMode.OFF && st.pendingCrop == null && !st.isCapturing) {
                closeCamera("Camera closed to save battery")
            }
        }
    }

    private fun showFeedback(message: String) {
        _uiState.update { it.copy(feedbackMessage = message) }
        scheduleFeedbackClear()
    }

    private fun scheduleFeedbackClear(durationMs: Long = FEEDBACK_DURATION_MS) {
        feedbackJob?.cancel()
        feedbackJob = viewModelScope.launch {
            delay(durationMs)
            _uiState.update { it.copy(feedbackMessage = null) }
        }
    }
}

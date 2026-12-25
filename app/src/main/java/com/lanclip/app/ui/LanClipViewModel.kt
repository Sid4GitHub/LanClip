package com.lanclip.app.ui

import android.app.ActivityManager
import android.app.Application
import android.graphics.Bitmap
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lanclip.app.audio.AudioPayload
import com.lanclip.app.audio.AudioPayloadRecorder
import com.lanclip.app.audio.AudioRecordOutcome
import com.lanclip.app.audio.MediaBundleEncoder
import com.lanclip.app.audio.VoiceRecorder
import com.lanclip.app.camera.BrushGeometry
import com.lanclip.app.camera.BrushStroke
import com.lanclip.app.camera.CameraXImagePayloadProvider
import com.lanclip.app.camera.CaptureQueue
import com.lanclip.app.camera.CapturedRawFrame
import com.lanclip.app.camera.ImagePayload
import com.lanclip.app.camera.ImagePayloadEncoder
import com.lanclip.app.camera.ImagePayloadProvider
import com.lanclip.app.camera.MAX_CAPTURE_QUEUE_SIZE
import com.lanclip.app.camera.NormalizedCropRect
import com.lanclip.app.camera.ReserveOutcome
import com.lanclip.app.camera.SHUTTER_COOLDOWN_MS
import com.lanclip.app.camera.SharedImageDecoder
import com.lanclip.app.crypto.FrameCipher
import com.lanclip.app.crypto.PairingQrData
import com.lanclip.app.crypto.SessionRepository
import com.lanclip.app.crypto.SessionStore
import com.lanclip.app.network.Endpoint
import com.lanclip.app.network.HostAnnouncement
import com.lanclip.app.network.HostDiscovery
import com.lanclip.app.network.HostFinder
import com.lanclip.app.network.HostLink
import com.lanclip.app.network.ImageSendResult
import com.lanclip.app.network.LanClipClient
import com.lanclip.app.network.PingResult
import com.lanclip.app.network.WifiNetworkMonitor
import com.lanclip.app.network.WifiSource
import com.lanclip.app.network.deliverOnce
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    AUDIO_ONLY,
}

class PendingCropState(
    val id: Long,
    val bitmap: Bitmap?,
    val source: CropSource,
)

sealed class ConnectionStatus {
    data object Checking : ConnectionStatus()
    data object Unpaired : ConnectionStatus()
    data class Pairing(val host: String) : ConnectionStatus()
    data class Connected(val host: String, val hostMode: String) : ConnectionStatus()

    /** Something refused this phone without proving it is the PC. The saved pairing is kept. */
    data class SessionExpired(val host: String) : ConnectionStatus()
    data class Unreachable(val host: String, val reason: String) : ConnectionStatus()
}

data class LanClipUiState(
    val status: ConnectionStatus = ConnectionStatus.Checking,
    val cameraMode: CameraMode = CameraMode.OFF,
    val isCapturing: Boolean = false,
    val isShutterCooldown: Boolean = false,
    val hardwareCapturesPending: Int = 0,
    val queuedUploadCount: Int = 0,
    val isRefreshing: Boolean = false,
    val isOpeningCamera: Boolean = false,
    val isProcessingSharedImage: Boolean = false,
    val flashEnabled: Boolean = false,
    val cropAfterCameraCapture: Boolean = false,
    val cropAfterGalleryShare: Boolean = false,
    val cameraEnabled: Boolean = true,
    val audioEnabled: Boolean = false,
    val hideFromScreenshots: Boolean = false,
    val hostAudioEnabled: Boolean = false,
    val hostAudioWriteEnabled: Boolean = false,
    val isRecordingAudio: Boolean = false,
    val audioDurationMs: Long = 0L,
    val audioAmplitude: Float = 0f,
    val recordedAudioBytes: Int = 0,
    val pendingCrop: PendingCropState? = null,
    val lastBrushColorArgb: Int = BrushGeometry.PRESET_COLORS_ARGB.first(),
    val lastBrushColorIsPaper: Boolean = false,
    val customBrushColorsArgb: List<Int> = emptyList(),
    val maxImageKb: Int? = null,
    val shutterFlashTick: Long = 0L,
    val feedbackMessage: String? = null,
    val lastCaptureSummary: String? = null,
    val pairedSuccessTick: Long = 0L,
    val captureSuccessTick: Long = 0L,
) {
    /** Camera, scanner and review screens can show private content. */
    val shouldBlockScreenshots: Boolean
        get() = hideFromScreenshots && (cameraMode != CameraMode.OFF || pendingCrop != null)

    val totalPendingCaptures: Int
        get() = hardwareCapturesPending + queuedUploadCount
}

internal object LanClipStateTransitions {
    fun openCamera(state: LanClipUiState): LanClipUiState =
        if (state.status is ConnectionStatus.Connected) {
            if (state.cameraEnabled) {
                state.copy(cameraMode = CameraMode.CAPTURE)
            } else {
                state.copy(cameraMode = CameraMode.OFF)
            }
        } else {
            state.copy(feedbackMessage = "Pair and connect to your PC before capturing")
        }

    fun toggleCameraEnabled(state: LanClipUiState, enabled: Boolean): Pair<LanClipUiState, Boolean> {
        if (!enabled && !state.audioEnabled) {
            return state.copy(feedbackMessage = "Keep at least Camera or Audio enabled") to false
        }
        return state.copy(cameraEnabled = enabled) to true
    }

    fun toggleAudioEnabled(state: LanClipUiState, enabled: Boolean): Pair<LanClipUiState, Boolean> {
        if (!enabled && !state.cameraEnabled) {
            return state.copy(feedbackMessage = "Keep at least Camera or Audio enabled") to false
        }
        return state.copy(audioEnabled = enabled) to true
    }

    fun mapPingResult(host: String, res: PingResult): ConnectionStatus = when (res) {
        is PingResult.Connected -> {
            if (res.hostMode == "disabled") {
                ConnectionStatus.Unreachable(host, "DISABLED")
            } else {
                ConnectionStatus.Connected(host, res.hostMode)
            }
        }
        PingResult.Unverified -> ConnectionStatus.SessionExpired(host)
        is PingResult.Forbidden -> ConnectionStatus.Unreachable(host, res.reason)
        PingResult.Unreachable -> ConnectionStatus.Unreachable(host, "Timeout")
    }

    fun openQrScanner(state: LanClipUiState): LanClipUiState =
        state.copy(cameraMode = CameraMode.QR_SCAN, flashEnabled = false)

    fun closeCamera(state: LanClipUiState, reasonFeedback: String? = null): LanClipUiState =
        state.copy(
            cameraMode = CameraMode.OFF,
            flashEnabled = false,
            isShutterCooldown = false,
            feedbackMessage = reasonFeedback ?: state.feedbackMessage,
        )

    fun cameraModeAfterCropConfirm(): CameraMode = CameraMode.OFF

    fun cameraModeAfterCropCancel(
        source: CropSource,
        status: ConnectionStatus,
        cameraEnabled: Boolean = true,
    ): CameraMode =
        if (source == CropSource.CAMERA && status is ConnectionStatus.Connected && cameraEnabled) {
            CameraMode.CAPTURE
        } else {
            CameraMode.OFF
        }

    fun shouldClearPendingCrop(
        cropSourceForReturn: CropSource?,
        sendResult: ImageSendResult,
    ): Boolean = cropSourceForReturn != null || sendResult is ImageSendResult.Unverified

    fun applyConnectionStatus(
        state: LanClipUiState,
        newStatus: ConnectionStatus,
        disconnectFeedback: String? = null,
    ): LanClipUiState {
        val shouldCloseCapture = state.cameraMode == CameraMode.CAPTURE &&
            newStatus !is ConnectionStatus.Connected
        return state.copy(
            status = newStatus,
            cameraMode = if (shouldCloseCapture) CameraMode.OFF else state.cameraMode,
            flashEnabled = !shouldCloseCapture && state.flashEnabled,
            isShutterCooldown = !shouldCloseCapture && state.isShutterCooldown,
            feedbackMessage = if (shouldCloseCapture && disconnectFeedback != null) {
                disconnectFeedback
            } else {
                state.feedbackMessage
            },
        )
    }

    /** Final pairing state, once the PC has answered (or not) the confirming ping. */
    fun applyPairingConfirmation(
        state: LanClipUiState,
        host: String,
        pingStatus: ConnectionStatus,
    ): LanClipUiState {
        val message = when {
            pingStatus is ConnectionStatus.Connected -> "Paired with $host — tap Capture to begin"
            pingStatus is ConnectionStatus.Unreachable && pingStatus.reason == "DISABLED" ->
                "Paired with $host — LanClip is disabled on PC"
            pingStatus is ConnectionStatus.Unreachable ->
                "PC did not confirm pairing — tap refresh within a minute"
            else -> "Pairing failed — scan the QR code again"
        }
        val paired = pingStatus is ConnectionStatus.Connected
        return state.copy(
            status = pingStatus,
            cameraMode = CameraMode.OFF,
            feedbackMessage = message,
            pairedSuccessTick = if (paired) state.pairedSuccessTick + 1L else state.pairedSuccessTick,
        )
    }

    fun applySendResult(
        state: LanClipUiState,
        host: String,
        sendResult: ImageSendResult,
        summaryNoun: String,
        cropSourceForReturn: CropSource?,
    ): LanClipUiState {
        val returnCameraMode = cropSourceForReturn?.let { cameraModeAfterCropConfirm() }
        val returnFlashEnabled = if (returnCameraMode == CameraMode.OFF) false else state.flashEnabled
        // Preserve an active CropImageScreen when a background non-crop queue item completes.
        val nextPendingCrop = if (shouldClearPendingCrop(cropSourceForReturn, sendResult)) {
            null
        } else {
            state.pendingCrop
        }

        return when (sendResult) {
            is ImageSendResult.Success -> {
                val isPasted = sendResult.status == "pasted"
                val isSkipped = sendResult.status == "skipped"
                val audioStatus = sendResult.audioStatus
                val msg = when {
                    isSkipped && audioStatus == "silence" -> "No speech detected — skipped"
                    audioStatus == "transcribed" && summaryNoun == "voice note" ->
                        if (isPasted) "Pasted voice text" else "Copied voice text"
                    audioStatus == "transcribed" ->
                        if (isPasted) "Pasted image + text" else "Copied image + text"
                    audioStatus == "ignored" ->
                        if (isPasted) "Pasted to PC (audio ignored)" else "Copied to PC (audio ignored)"
                    audioStatus == "key_missing" -> "Image sent (Groq key missing)"
                    audioStatus == "failed" -> "Image sent (audio failed)"
                    audioStatus == "silence" -> "Image sent (no speech)"
                    isPasted -> "Pasted to PC"
                    else -> "Copied to PC"
                }
                val summary = when {
                    isSkipped && audioStatus == "silence" -> "Last voice note skipped (no speech)"
                    audioStatus == "transcribed" && summaryNoun == "voice note" ->
                        if (isPasted) "Last voice note pasted to $host" else "Last voice note copied to $host"
                    audioStatus == "transcribed" ->
                        if (isPasted) "Last $summaryNoun + voice pasted to $host" else "Last $summaryNoun + voice copied to $host"
                    isPasted -> "Last $summaryNoun pasted to $host"
                    else -> "Last $summaryNoun copied to $host"
                }
                state.copy(
                    status = ConnectionStatus.Connected(
                        host,
                        if (isPasted) "auto_paste" else "copy_only",
                    ),
                    maxImageKb = sendResult.maxImageKb ?: state.maxImageKb,
                    pendingCrop = nextPendingCrop,
                    cameraMode = returnCameraMode ?: state.cameraMode,
                    flashEnabled = returnFlashEnabled,
                    feedbackMessage = msg,
                    lastCaptureSummary = summary,
                    captureSuccessTick = state.captureSuccessTick + 1L,
                )
            }
            ImageSendResult.Unverified -> state.copy(
                status = ConnectionStatus.SessionExpired(host),
                pendingCrop = null,
                cameraMode = CameraMode.OFF,
                flashEnabled = false,
                isShutterCooldown = false,
                feedbackMessage = "Could not verify PC — scan its QR code if you unpaired it",
            )
            is ImageSendResult.Rejected -> {
                if (sendResult.errorCode == "DISABLED") {
                    state.copy(
                        status = ConnectionStatus.Unreachable(host, "DISABLED"),
                        pendingCrop = if (cropSourceForReturn != null) null else state.pendingCrop,
                        cameraMode = CameraMode.OFF,
                        flashEnabled = false,
                        isShutterCooldown = false,
                        feedbackMessage = "Host disabled on PC",
                    )
                } else {
                    val rejectedMsg = when (sendResult.errorCode) {
                        "AUDIO_DISABLED" -> "Audio transcription is disabled on PC"
                        "GROQ_KEY_MISSING" -> "Set GROQ_API_KEY_LANCLIP on your PC first"
                        else -> "Host rejected: ${sendResult.message}"
                    }
                    state.copy(
                        pendingCrop = nextPendingCrop,
                        cameraMode = returnCameraMode ?: state.cameraMode,
                        flashEnabled = returnFlashEnabled,
                        feedbackMessage = rejectedMsg,
                    )
                }
            }
            ImageSendResult.Unreachable, ImageSendResult.Unconfirmed -> {
                val shouldCloseCapture = state.cameraMode == CameraMode.CAPTURE
                val nextCameraMode = when {
                    returnCameraMode != null -> returnCameraMode
                    shouldCloseCapture -> CameraMode.OFF
                    else -> state.cameraMode
                }
                val nextFlashEnabled = if (nextCameraMode == CameraMode.OFF) false else returnFlashEnabled
                val nextCooldown = if (nextCameraMode == CameraMode.OFF) false else state.isShutterCooldown
                state.copy(
                    status = ConnectionStatus.Unreachable(host, "Unreachable"),
                    pendingCrop = nextPendingCrop,
                    cameraMode = nextCameraMode,
                    flashEnabled = nextFlashEnabled,
                    isShutterCooldown = nextCooldown,
                    feedbackMessage = if (sendResult == ImageSendResult.Unconfirmed) {
                        "Sent, but the PC did not confirm — check your PC"
                    } else {
                        "PC unreachable — check Wi-Fi or re-scan"
                    },
                )
            }
        }
    }
}

/** What the view model needs from the outside, replaceable in tests. */
class LanClipDependencies(
    val sessions: SessionRepository,
    val wifi: WifiSource,
    val host: HostLink,
    val finder: HostFinder,
    val recorder: VoiceRecorder,
) {
    companion object {
        private const val LOW_MEMORY_CLASS_MB = 192

        fun create(application: Application): LanClipDependencies {
            val activityManager = application.getSystemService(ActivityManager::class.java)
            if (activityManager.isLowRamDevice || activityManager.memoryClass < LOW_MEMORY_CLASS_MB) {
                ImagePayloadEncoder.maxDecodePixels = ImagePayloadEncoder.LOW_MEMORY_MAX_DECODE_PIXELS
            }
            val version = application.packageManager.getPackageInfo(application.packageName, 0).versionName
            return LanClipDependencies(
                sessions = SessionStore(application),
                wifi = WifiNetworkMonitor(application),
                host = LanClipClient(appVersion = version.orEmpty()),
                finder = HostDiscovery(),
                recorder = AudioPayloadRecorder(),
            )
        }
    }
}

class LanClipViewModel(
    application: Application,
    dependencies: LanClipDependencies,
) : AndroidViewModel(application) {
    /** Used by the default view model factory. */
    constructor(application: Application) : this(application, LanClipDependencies.create(application))

    companion object {
        const val CAMERA_IDLE_TIMEOUT_MS = 60_000L
        private const val FEEDBACK_DURATION_MS = 2800L
        private const val WIFI_COLD_START_WAIT_MS = 3_000L
        private const val TRANSIENT_RETRY_DELAY_MS = 300L
        private const val PAIRING_CONFIRM_ATTEMPTS = 3
        private const val LOW_MEMORY_MESSAGE = "Not enough memory for this photo — close other apps and retry"
        /** Long enough for the screen to stop drawing a closed photo. */
        private const val RECYCLE_DELAY_MS = 1_000L
    }

    private val sessionStore = dependencies.sessions
    private val wifiMonitor = dependencies.wifi
    private val client = dependencies.host
    private val hostDiscovery = dependencies.finder
    private val audioRecorder = dependencies.recorder

    private val cameraCaptureExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "lanclip-capture").apply {
            isDaemon = true
        }
    }
    val captureExecutor: Executor
        get() = cameraCaptureExecutor

    private val captureQueue = CaptureQueue<CapturedRawFrame>(
        maxQueueSize = MAX_CAPTURE_QUEUE_SIZE,
        cooldownMs = SHUTTER_COOLDOWN_MS,
    )
    private val hardwareCaptureMutex = Mutex()
    /** Keeps photos in order. Pings do not wait for it; the PC accepts frames slightly out of order. */
    private val mediaMutex = Mutex()
    private val hardwareJobsLock = Any()
    private val hardwareCaptureJobs = LinkedHashSet<Job>()

    private val _uiState = MutableStateFlow(LanClipUiState())
    val uiState: StateFlow<LanClipUiState> = _uiState.asStateFlow()

    private var idleCloseJob: Job? = null
    private var feedbackJob: Job? = null
    private var cooldownJob: Job? = null
    private var refreshJob: Job? = null
    private var openCameraJob: Job? = null
    private var shareJob: Job? = null
    private var captureJob: Job? = null
    private var queueWorkerJob: Job? = null
    private var pairingJob: Job? = null
    private var audioRecordJob: Job? = null
    private var recordedAudio: AudioPayload? = null
    private var refreshGeneration: Long = 0L
    private var openCameraGeneration: Long = 0L
    private var activeRefreshNetworkHandle: Long? = null
    private var nextCropId: Long = 1L
    private var lastCropTriggerElapsedMs: Long = 0L
    private var hasCropTrigger: Boolean = false

    init {
        wifiMonitor.start()
        viewModelScope.launch { recycleClosedPhotos() }
        viewModelScope.launch {
            if (sessionStore.removeOutdatedSession()) {
                _uiState.update { it.copy(feedbackMessage = "LanClip was updated — scan your PC's QR code once more") }
                scheduleFeedbackClear(durationMs = 8000L)
            }
        }
        viewModelScope.launch {
            sessionStore.cropPreferencesFlow.collect { prefs ->
                _uiState.update {
                    it.copy(
                        cropAfterCameraCapture = prefs.cropAfterCameraCapture,
                        cropAfterGalleryShare = prefs.cropAfterGalleryShare,
                        cameraEnabled = prefs.cameraEnabled,
                        audioEnabled = prefs.audioEnabled,
                        hideFromScreenshots = prefs.hideFromScreenshots,
                        lastBrushColorArgb = prefs.lastBrushColorArgb,
                        lastBrushColorIsPaper = prefs.lastBrushColorIsPaper,
                        customBrushColorsArgb = prefs.customBrushColorsArgb,
                    )
                }
            }
        }
        viewModelScope.launch {
            audioRecorder.amplitude.collect { amp ->
                if (_uiState.value.isRecordingAudio) {
                    _uiState.update { it.copy(audioAmplitude = amp) }
                }
            }
        }
        viewModelScope.launch {
            audioRecorder.elapsedMs.collect { ms ->
                if (_uiState.value.isRecordingAudio) {
                    _uiState.update { it.copy(audioDurationMs = ms) }
                }
            }
        }
        viewModelScope.launch {
            var isFirstEmission = true
            wifiMonitor.wifiNetwork.collect { network ->
                val isInitial = isFirstEmission
                isFirstEmission = false
                if (!isInitial && refreshJob?.isActive == true && activeRefreshNetworkHandle == network?.networkHandle) {
                    return@collect
                }
                refreshConnectionStatus(
                    force = !isInitial,
                    markCheckingIfPaired = isInitial || network != null,
                    retryOnTransientFailure = isInitial,
                )
            }
        }
    }

    /** Frees a reviewed photo soon after it leaves the screen, instead of at the next collection. */
    private suspend fun recycleClosedPhotos() = coroutineScope {
        var open: Bitmap? = null
        _uiState.map { it.pendingCrop?.bitmap }.distinctUntilChanged { a, b -> a === b }.collect { next ->
            val closed = open
            open = next
            if (closed != null) {
                launch {
                    // It may still be being encoded.
                    captureJob?.join()
                    delay(RECYCLE_DELAY_MS)
                    if (!closed.isRecycled) closed.recycle()
                }
            }
        }
    }

    override fun onCleared() {
        discardAudioRecording()
        idleCloseJob?.cancel()
        feedbackJob?.cancel()
        cooldownJob?.cancel()
        refreshJob?.cancel()
        openCameraJob?.cancel()
        shareJob?.cancel()
        captureJob?.cancel()
        cancelHardwareCaptureJobs()
        queueWorkerJob?.cancel()
        queueWorkerJob = null
        captureQueue.drainAndWipe { it.wipe() }
        pairingJob?.cancel()
        _uiState.update {
            it.copy(
                pendingCrop = null,
                isCapturing = false,
                isOpeningCamera = false,
                isShutterCooldown = false,
                hardwareCapturesPending = 0,
                queuedUploadCount = 0,
            )
        }
        wifiMonitor.stop()
        client.shutdown()
        cameraCaptureExecutor.shutdown()
    }

    fun onAppOpenedOrUnlocked(forceReconnect: Boolean) {
        client.resetConnectionPool()
        wifiMonitor.syncCurrentNetwork()
        refreshConnectionStatus(
            force = forceReconnect,
            markCheckingIfPaired = forceReconnect || _uiState.value.status !is ConnectionStatus.Connected,
            retryOnTransientFailure = true,
        )
    }

    fun onDeviceLocked() {
        stopAudioRecording()
        openCameraJob?.cancel()
        openCameraJob = null
        openCameraGeneration++
        _uiState.update { it.copy(isOpeningCamera = false) }
        if (_uiState.value.cameraMode == CameraMode.CAPTURE && _uiState.value.pendingCrop == null) {
            closeCamera()
        }
        // Clear stale Connected status while locked so unlock must re-verify PC reachability.
        if (_uiState.value.status is ConnectionStatus.Connected) {
            _uiState.update { state ->
                if (state.status is ConnectionStatus.Connected && state.cameraMode != CameraMode.CAPTURE) {
                    state.copy(status = ConnectionStatus.Checking)
                } else {
                    state
                }
            }
        }
    }

    fun onStop() {
        stopAudioRecording()
        openCameraJob?.cancel()
        openCameraJob = null
        openCameraGeneration++
        _uiState.update { it.copy(isOpeningCamera = false) }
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

    fun setHideFromScreenshots(enabled: Boolean) {
        _uiState.update { it.copy(hideFromScreenshots = enabled) }
        viewModelScope.launch { sessionStore.setHideFromScreenshots(enabled) }
    }

    fun setCameraEnabled(enabled: Boolean) {
        var accepted = false
        _uiState.update { state ->
            val (next, ok) = LanClipStateTransitions.toggleCameraEnabled(state, enabled)
            accepted = ok
            next
        }
        if (accepted) {
            viewModelScope.launch { sessionStore.setCameraEnabled(enabled) }
        } else {
            scheduleFeedbackClear()
        }
    }

    fun setAudioEnabled(enabled: Boolean) {
        var accepted = false
        _uiState.update { state ->
            val (next, ok) = LanClipStateTransitions.toggleAudioEnabled(state, enabled)
            accepted = ok
            next
        }
        if (accepted) {
            viewModelScope.launch { sessionStore.setAudioEnabled(enabled) }
        } else {
            scheduleFeedbackClear()
        }
    }

    fun setLastBrushColor(
        colorArgb: Int,
        isPaperColor: Boolean,
        customColorsArgb: List<Int>,
    ) {
        val opaque = colorArgb or 0xFF000000.toInt()
        val boundedCustom = customColorsArgb
            .map { it or 0xFF000000.toInt() }
            .distinct()
            .takeLast(BrushGeometry.MAX_CUSTOM_SWATCHES)
        _uiState.update {
            it.copy(
                lastBrushColorArgb = opaque,
                lastBrushColorIsPaper = isPaperColor,
                customBrushColorsArgb = boundedCustom,
            )
        }
        viewModelScope.launch {
            sessionStore.setLastBrushColor(
                colorArgb = opaque,
                isPaperColor = isPaperColor,
                customColorsArgb = boundedCustom,
            )
        }
    }

    fun refreshConnectionStatus() {
        refreshConnectionStatus(
            force = false,
            markCheckingIfPaired = false,
            retryOnTransientFailure = false,
        )
    }

    fun refreshConnectionStatus(
        force: Boolean,
        markCheckingIfPaired: Boolean,
        retryOnTransientFailure: Boolean,
    ) {
        val currentStatus = _uiState.value.status
        if (currentStatus is ConnectionStatus.Pairing) return
        if (!force && refreshJob?.isActive == true) return
        if (force) {
            refreshJob?.cancel()
        }

        val generation = ++refreshGeneration
        refreshJob = viewModelScope.launch {
            _uiState.update { it.copy(isRefreshing = true) }
            try {
                val session = sessionStore.getSession()
                if (session == null) {
                    activeRefreshNetworkHandle = null
                    val fallbackStatus = if (_uiState.value.status is ConnectionStatus.SessionExpired) {
                        _uiState.value.status
                    } else {
                        ConnectionStatus.Unpaired
                    }
                    updateStatusAndCloseCaptureIfDisconnected(
                        newStatus = fallbackStatus,
                        disconnectFeedback = "Scan PC QR code to pair first",
                    )
                    return@launch
                }
                val savedHost = session.host
                session.wipeInMemory()

                if (markCheckingIfPaired && _uiState.value.cameraMode != CameraMode.CAPTURE) {
                    _uiState.update { state ->
                        if (state.status is ConnectionStatus.Pairing) {
                            state
                        } else {
                            state.copy(status = ConnectionStatus.Checking)
                        }
                    }
                }

                val wifi = wifiMonitor.syncCurrentNetwork()
                activeRefreshNetworkHandle = wifi?.networkHandle
                if (wifi == null) {
                    updateStatusAndCloseCaptureIfDisconnected(
                        newStatus = ConnectionStatus.Unreachable(savedHost, "No active Wi-Fi"),
                        disconnectFeedback = "Wi-Fi disconnected — camera closed",
                    )
                    return@launch
                }

                if (force) {
                    client.resetConnectionPool()
                }
                var outcome = pingHostWithSession(
                    wifi = wifi,
                    commitUnreachable = !retryOnTransientFailure,
                )
                if (retryOnTransientFailure && outcome is ConnectionStatus.Unreachable && outcome.reason == "Timeout") {
                    delay(TRANSIENT_RETRY_DELAY_MS.milliseconds)
                    client.resetConnectionPool()
                    val retryWifi = wifiMonitor.syncCurrentNetwork()
                    activeRefreshNetworkHandle = retryWifi?.networkHandle
                    outcome = if (retryWifi == null) {
                        val noWifi = ConnectionStatus.Unreachable(savedHost, "No active Wi-Fi")
                        _uiState.update { it.copy(status = noWifi) }
                        noWifi
                    } else {
                        pingHostWithSession(wifi = retryWifi, commitUnreachable = true)
                    }
                }

                if (outcome is ConnectionStatus.Unreachable && outcome.reason == "Timeout") {
                    outcome = findMovedHost() ?: outcome
                }

                if (outcome !is ConnectionStatus.Connected && _uiState.value.cameraMode == CameraMode.CAPTURE) {
                    updateStatusAndCloseCaptureIfDisconnected(
                        newStatus = outcome,
                        disconnectFeedback = disconnectFeedbackMessage(outcome),
                    )
                }
            } finally {
                if (refreshGeneration == generation) {
                    activeRefreshNetworkHandle = null
                    _uiState.update { it.copy(isRefreshing = false) }
                }
            }
        }
    }

    /** Searches for the PC at a new address. Returns its status, or null if it was not found. */
    private suspend fun findMovedHost(): ConnectionStatus? {
        val wifi = wifiMonitor.currentWifiNetwork() ?: return null
        val saved = sessionStore.getSession() ?: return null
        val known = Endpoint(saved.ip, saved.port)
        val candidate = try {
            hostDiscovery.find(wifi, saved.discoveryKey)
        } finally {
            saved.wipeInMemory()
        }
        if (candidate == null || candidate == known) return null
        return pingHostWithSession(wifi, commitUnreachable = false, candidate = candidate)
            .takeUnless { it is ConnectionStatus.Unreachable && it.reason == "Timeout" }
    }

    private suspend fun pingHostWithSession(
        wifi: Network,
        commitUnreachable: Boolean = true,
        candidate: Endpoint? = null,
    ): ConnectionStatus {
        val alloc = sessionStore.allocateNextSeqNum()
        if (alloc == null) {
            updateStatusAndCloseCaptureIfDisconnected(
                newStatus = ConnectionStatus.Unpaired,
                disconnectFeedback = "Scan PC QR code to pair first",
            )
            return ConnectionStatus.Unpaired
        }

        val (activeSession, seqNum) = alloc
        try {
            val target = candidate?.let(activeSession::at) ?: activeSession
            val res = client.ping(wifi, target, seqNum)
            if (candidate != null) {
                if (!HostAnnouncement.isConfirmedBy(res, candidate)) {
                    return ConnectionStatus.Unreachable(activeSession.host, "Timeout")
                }
                sessionStore.moveTo(activeSession.sid, candidate)
            }
            val computedStatus = LanClipStateTransitions.mapPingResult(activeSession.host, res)
            if (commitUnreachable || res !is PingResult.Unreachable) {
                _uiState.update { state ->
                    if (res is PingResult.Connected) {
                        state.copy(
                            status = computedStatus,
                            maxImageKb = res.maxImageKb,
                            hostAudioEnabled = res.hostAudioEnabled,
                            hostAudioWriteEnabled = res.hostAudioWriteEnabled,
                        )
                    } else {
                        state.copy(status = computedStatus)
                    }
                }
            }
            return computedStatus
        } finally {
            activeSession.wipeInMemory()
        }
    }

    private fun updateStatusAndCloseCaptureIfDisconnected(
        newStatus: ConnectionStatus,
        disconnectFeedback: String,
    ) {
        var closedCapture = false
        _uiState.update { state ->
            val next = LanClipStateTransitions.applyConnectionStatus(
                state = state,
                newStatus = newStatus,
                disconnectFeedback = disconnectFeedback,
            )
            closedCapture = state.cameraMode == CameraMode.CAPTURE && next.cameraMode == CameraMode.OFF
            next
        }
        if (closedCapture) {
            idleCloseJob?.cancel()
            idleCloseJob = null
            cooldownJob?.cancel()
            cooldownJob = null
            cancelHardwareCaptureJobs()
            scheduleFeedbackClear()
        }
    }

    private fun disconnectFeedbackMessage(status: ConnectionStatus): String =
        when (status) {
            is ConnectionStatus.SessionExpired,
            ConnectionStatus.Unpaired -> "Could not verify PC — scan its QR code if you unpaired it"
            is ConnectionStatus.Unreachable -> when (status.reason) {
                "No active Wi-Fi" -> "Wi-Fi disconnected — check Wi-Fi connection"
                "DISABLED" -> "Host disabled on PC"
                else -> "PC disconnected — check Wi-Fi or scan QR"
            }
            else -> "Pair and connect to your PC before opening the camera"
        }

    fun openCapture() {
        val prev = _uiState.value
        if (prev.status !is ConnectionStatus.Connected) {
            val blocked = LanClipStateTransitions.openCamera(prev)
            _uiState.value = blocked
            if (blocked.feedbackMessage != null) {
                scheduleFeedbackClear()
            }
            return
        }
        if (prev.pendingCrop != null || openCameraJob?.isActive == true) return

        val generation = ++openCameraGeneration
        openCameraJob = viewModelScope.launch {
            _uiState.update { it.copy(isOpeningCamera = true) }
            try {
                if (refreshJob?.isActive != true) {
                    client.resetConnectionPool()
                    refreshConnectionStatus(
                        force = false,
                        markCheckingIfPaired = false,
                        retryOnTransientFailure = false,
                    )
                }
                refreshJob?.join()

                val latest = _uiState.value
                if (latest.status !is ConnectionStatus.Connected) {
                    val message = disconnectFeedbackMessage(latest.status)
                    _uiState.update { state ->
                        state.copy(
                            cameraMode = if (state.cameraMode == CameraMode.QR_SCAN) {
                                CameraMode.QR_SCAN
                            } else {
                                CameraMode.OFF
                            },
                            flashEnabled = false,
                            isShutterCooldown = false,
                            feedbackMessage = message,
                        )
                    }
                    scheduleFeedbackClear()
                    return@launch
                }

                if (latest.cameraEnabled) {
                    val next = LanClipStateTransitions.openCamera(latest)
                    val remainingCooldown = captureQueue.remainingCooldownMs(SystemClock.elapsedRealtime())
                    _uiState.value = next.copy(
                        isShutterCooldown = next.cameraMode == CameraMode.CAPTURE && remainingCooldown > 0L,
                    )
                    if (next.cameraMode == CameraMode.CAPTURE) {
                        if (remainingCooldown > 0L) {
                            startCooldownTimer(remainingCooldown)
                        }
                        restartIdleCloseTimer()
                    }
                } else if (latest.audioEnabled && latest.pendingCrop == null) {
                    discardAudioRecording()
                    val audioOnlyState = PendingCropState(
                        id = nextCropId++,
                        bitmap = null,
                        source = CropSource.AUDIO_ONLY,
                    )
                    _uiState.update {
                        it.copy(
                            cameraMode = CameraMode.OFF,
                            flashEnabled = false,
                            pendingCrop = audioOnlyState,
                        )
                    }
                }
            } finally {
                if (openCameraGeneration == generation) {
                    _uiState.update { it.copy(isOpeningCamera = false) }
                }
            }
        }
    }

    fun openQrScanner() {
        openCameraJob?.cancel()
        openCameraJob = null
        openCameraGeneration++
        cancelHardwareCaptureJobs()
        cooldownJob?.cancel()
        cooldownJob = null
        _uiState.update {
            LanClipStateTransitions.openQrScanner(it).copy(
                isShutterCooldown = false,
                isOpeningCamera = false,
            )
        }
        restartIdleCloseTimer()
    }

    fun closeCamera(reasonFeedback: String? = null) {
        openCameraJob?.cancel()
        openCameraJob = null
        openCameraGeneration++
        idleCloseJob?.cancel()
        idleCloseJob = null
        cooldownJob?.cancel()
        cooldownJob = null
        // Stop incomplete sensor captures, but preserve already-captured queue items in background.
        cancelHardwareCaptureJobs()
        _uiState.update {
            LanClipStateTransitions.closeCamera(it, reasonFeedback).copy(
                isOpeningCamera = false,
            )
        }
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
        openCameraJob?.cancel()
        openCameraJob = null
        openCameraGeneration++
        idleCloseJob?.cancel()
        idleCloseJob = null
        cooldownJob?.cancel()
        cooldownJob = null
        cancelHardwareCaptureJobs()
        pairingJob?.cancel()
        _uiState.update { it.copy(isOpeningCamera = false) }

        pairingJob = viewModelScope.launch {
            val wifi = wifiMonitor.currentWifiNetwork()
            if (wifi == null) {
                _uiState.update {
                    it.copy(
                        cameraMode = CameraMode.OFF,
                        flashEnabled = false,
                        isShutterCooldown = false,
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
                    isShutterCooldown = false,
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
                                maxImageKb = outcome.hello.maxImageKb,
                                hostAudioEnabled = outcome.hello.audioEnabled,
                                hostAudioWriteEnabled = outcome.hello.audioWriteEnabled,
                            )
                        }
                        // The PC drops a pairing that is not confirmed by an authenticated frame.
                        val confirmed = confirmPairing(wifi)
                        _uiState.update {
                            LanClipStateTransitions.applyPairingConfirmation(it, newSession.host, confirmed)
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

    private suspend fun confirmPairing(wifi: Network): ConnectionStatus {
        repeat(PAIRING_CONFIRM_ATTEMPTS - 1) {
            val status = pingHostWithSession(wifi, commitUnreachable = false)
            if (status !is ConnectionStatus.Unreachable || status.reason != "Timeout") return status
            delay(TRANSIENT_RETRY_DELAY_MS.milliseconds)
        }
        return pingHostWithSession(wifi, commitUnreachable = false)
    }

    fun onQrInvalid(message: String) {
        onCameraInteraction()
        showFeedback(message)
    }

    fun captureAndSend(provider: ImagePayloadProvider?) {
        val snapshot = _uiState.value
        if (provider == null || snapshot.isCapturing || snapshot.pendingCrop != null) return
        if (snapshot.status !is ConnectionStatus.Connected) {
            showFeedback("Pair and connect to your PC before capturing")
            return
        }

        if (snapshot.cropAfterCameraCapture || snapshot.audioEnabled) {
            captureForCrop(provider)
        } else {
            enqueueNonCropCapture(provider)
        }
    }

    private fun captureForCrop(provider: ImagePayloadProvider) {
        val nowMs = SystemClock.elapsedRealtime()
        if (hasCropTrigger && (nowMs - lastCropTriggerElapsedMs) in 0L until SHUTTER_COOLDOWN_MS) {
            return
        }
        hasCropTrigger = true
        lastCropTriggerElapsedMs = nowMs

        captureJob?.cancel()
        captureJob = viewModelScope.launch {
            val wifi = wifiMonitor.syncCurrentNetwork()
            if (wifi == null) {
                val hostLabel = sessionStore.getSession()?.also { it.wipeInMemory() }?.host
                    ?: (_uiState.value.status as? ConnectionStatus.Connected)?.host
                    ?: "PC"
                closeCamera("Wi-Fi disconnected — camera closed")
                _uiState.update { state ->
                    LanClipStateTransitions.applyConnectionStatus(
                        state,
                        ConnectionStatus.Unreachable(hostLabel, "No active Wi-Fi"),
                    )
                }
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
            } catch (_: OutOfMemoryError) {
                _uiState.update { it.copy(feedbackMessage = LOW_MEMORY_MESSAGE) }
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

    private fun enqueueNonCropCapture(provider: ImagePayloadProvider) {
        val wifiAtTap = wifiMonitor.syncCurrentNetwork()
        if (wifiAtTap == null) {
            val hostLabel = (_uiState.value.status as? ConnectionStatus.Connected)?.host ?: "PC"
            closeCamera("Wi-Fi disconnected — camera closed")
            _uiState.update { state ->
                LanClipStateTransitions.applyConnectionStatus(
                    state,
                    ConnectionStatus.Unreachable(hostLabel, "No active Wi-Fi"),
                )
            }
            return
        }

        val reservation = captureQueue.tryReserveCapture(SystemClock.elapsedRealtime())
        when (reservation.outcome) {
            ReserveOutcome.COOLDOWN -> return
            ReserveOutcome.QUEUE_FULL -> {
                showFeedback("Queue full ($MAX_CAPTURE_QUEUE_SIZE/$MAX_CAPTURE_QUEUE_SIZE) — sending to PC")
                return
            }
            ReserveOutcome.RESERVED -> Unit
        }

        val queueSnapshot = captureQueue.snapshot()
        _uiState.update {
            it.copy(
                isShutterCooldown = true,
                hardwareCapturesPending = queueSnapshot.hardwareCapturesPending,
                queuedUploadCount = queueSnapshot.queuedUploadCount,
                shutterFlashTick = it.shutterFlashTick + 1L,
            )
        }
        startCooldownTimer(SHUTTER_COOLDOWN_MS)
        restartIdleCloseTimer()

        lateinit var hardwareJob: Job
        hardwareJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            var rawFrame: CapturedRawFrame? = null
            var handedOff = false
            try {
                val existingSession = sessionStore.getSession()
                if (existingSession == null) {
                    captureQueue.abortReservation(reservation.generation)
                    syncQueueUiState()
                    closeCamera("Scan PC QR code to pair first")
                    _uiState.update { it.copy(status = ConnectionStatus.Unpaired) }
                    return@launch
                }
                existingSession.wipeInMemory()

                rawFrame = hardwareCaptureMutex.withLock {
                    provider.captureRawFrame()
                }
                val captured = rawFrame
                val enqueueResult = captureQueue.completeReservation(reservation.generation, captured)
                if (enqueueResult.accepted) {
                    handedOff = true
                    syncQueueUiState()
                    if (enqueueResult.shouldStartWorker) {
                        startQueueWorker()
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _uiState.update {
                    it.copy(feedbackMessage = "Capture error: ${e.message ?: "Failed"}")
                }
                scheduleFeedbackClear()
            } finally {
                if (!handedOff) {
                    rawFrame?.wipe()
                    captureQueue.abortReservation(reservation.generation)
                    syncQueueUiState()
                }
                synchronized(hardwareJobsLock) {
                    hardwareCaptureJobs.remove(hardwareJob)
                }
                val st = _uiState.value
                if (st.cameraMode != CameraMode.OFF && st.pendingCrop == null) {
                    restartIdleCloseTimer()
                }
            }
        }
        synchronized(hardwareJobsLock) {
            hardwareCaptureJobs.add(hardwareJob)
        }
        hardwareJob.start()
    }

    private fun startQueueWorker() {
        queueWorkerJob = viewModelScope.launch {
            try {
                while (true) {
                    val nextFrame = captureQueue.pollNextOrStopWorker() ?: break
                    syncQueueUiState()

                    var stopQueueAfterError = false
                    try {
                        val targetMaxKb = _uiState.value.maxImageKb
                        val payload = try {
                            withContext(Dispatchers.Default) {
                                CameraXImagePayloadProvider.encodeRawFrame(nextFrame, targetMaxKb)
                            }
                        } finally {
                            nextFrame.wipe()
                        }

                        val wifi = wifiMonitor.syncCurrentNetwork()
                        if (wifi == null) {
                            payload.wipe()
                            stopQueueAfterError = true
                            val discarded = drainAndAbortBatch()
                            idleCloseJob?.cancel()
                            idleCloseJob = null
                            _uiState.update { state ->
                                val hostLabel = (state.status as? ConnectionStatus.Connected)?.host
                                    ?: (state.status as? ConnectionStatus.Unreachable)?.host
                                    ?: "PC"
                                val suffix = if (discarded > 0) " ($discarded queued discarded)" else ""
                                LanClipStateTransitions.applyConnectionStatus(
                                    state = state,
                                    newStatus = ConnectionStatus.Unreachable(hostLabel, "No active Wi-Fi"),
                                    disconnectFeedback = "Wi-Fi disconnected — camera closed$suffix",
                                ).copy(
                                    feedbackMessage = "Wi-Fi disconnected — camera closed$suffix",
                                )
                            }
                            scheduleFeedbackClear(durationMs = 4000L)
                            break
                        }

                        val outcome = sendPreparedPayload(
                            wifi = wifi,
                            payload = payload,
                            summaryNoun = "snap",
                            cropSourceForReturn = null,
                        )
                        if (outcome !is ImageSendResult.Success) {
                            stopQueueAfterError = true
                            val discarded = drainAndAbortBatch()
                            if (_uiState.value.cameraMode == CameraMode.OFF) {
                                idleCloseJob?.cancel()
                                idleCloseJob = null
                            }
                            if (discarded > 0) {
                                val baseMsg = _uiState.value.feedbackMessage ?: "Transfer failed"
                                showFeedback("$baseMsg ($discarded queued discarded)")
                            } else {
                                scheduleFeedbackClear()
                            }
                            break
                        } else {
                            scheduleFeedbackClear()
                        }
                    } catch (e: CancellationException) {
                        nextFrame.wipe()
                        throw e
                    } catch (_: OutOfMemoryError) {
                        nextFrame.wipe()
                        showFeedback("Low memory — photo skipped")
                    } catch (e: Exception) {
                        nextFrame.wipe()
                        showFeedback("Capture error: ${e.message ?: "Failed"}")
                    } finally {
                        if (!stopQueueAfterError) {
                            captureQueue.finishCurrentItem()
                        }
                        syncQueueUiState()
                    }
                }
            } finally {
                captureQueue.markWorkerStopped()
                syncQueueUiState()
            }
        }
    }

    private fun drainAndAbortBatch(): Int {
        cancelHardwareCaptureJobs()
        cooldownJob?.cancel()
        cooldownJob = null
        val discarded = captureQueue.drainAndWipe { it.wipe() }
        val snap = captureQueue.snapshot()
        _uiState.update {
            it.copy(
                isShutterCooldown = false,
                hardwareCapturesPending = snap.hardwareCapturesPending,
                queuedUploadCount = snap.queuedUploadCount,
            )
        }
        return discarded
    }

    private fun startCooldownTimer(durationMs: Long) {
        cooldownJob?.cancel()
        cooldownJob = viewModelScope.launch {
            delay(durationMs.milliseconds)
            val remaining = captureQueue.remainingCooldownMs(SystemClock.elapsedRealtime())
            if (remaining > 0L) {
                delay(remaining.milliseconds)
            }
            _uiState.update { it.copy(isShutterCooldown = false) }
        }
    }

    private fun syncQueueUiState() {
        val snap = captureQueue.snapshot()
        _uiState.update {
            it.copy(
                hardwareCapturesPending = snap.hardwareCapturesPending,
                queuedUploadCount = snap.queuedUploadCount,
            )
        }
    }

    private fun cancelHardwareCaptureJobs() {
        val jobsSnapshot = synchronized(hardwareJobsLock) {
            hardwareCaptureJobs.toList()
        }
        for (job in jobsSnapshot) {
            job.cancel()
        }
    }

    fun startAudioRecording() {
        val st = _uiState.value
        if (st.pendingCrop == null || st.isCapturing || st.isRecordingAudio) return

        discardAudioRecording()
        _uiState.update {
            it.copy(
                isRecordingAudio = true,
                audioDurationMs = 0L,
                audioAmplitude = 0f,
                recordedAudioBytes = 0,
            )
        }
        audioRecordJob = viewModelScope.launch {
            try {
                when (val outcome = audioRecorder.recordUntilStopped(getApplication())) {
                    is AudioRecordOutcome.Recorded -> {
                        recordedAudio = outcome.payload
                        _uiState.update {
                            it.copy(
                                isRecordingAudio = false,
                                audioDurationMs = outcome.payload.durationMs,
                                audioAmplitude = 0f,
                                recordedAudioBytes = outcome.payload.wavBytes.size,
                                feedbackMessage = if (outcome.silencedBySystem) {
                                    "Microphone paused by another app"
                                } else {
                                    it.feedbackMessage
                                },
                            )
                        }
                        if (outcome.silencedBySystem) {
                            scheduleFeedbackClear()
                        }
                    }
                    is AudioRecordOutcome.Failed -> {
                        _uiState.update {
                            it.copy(
                                isRecordingAudio = false,
                                audioAmplitude = 0f,
                                audioDurationMs = 0L,
                                recordedAudioBytes = 0,
                                feedbackMessage = outcome.message,
                            )
                        }
                        scheduleFeedbackClear()
                    }
                    AudioRecordOutcome.Cancelled -> {
                        _uiState.update {
                            it.copy(
                                isRecordingAudio = false,
                                audioAmplitude = 0f,
                            )
                        }
                    }
                }
            } finally {
                _uiState.update { it.copy(isRecordingAudio = false, audioAmplitude = 0f) }
            }
        }
    }

    fun stopAudioRecording() {
        audioRecorder.requestStop()
    }

    fun discardAudioRecording() {
        audioRecorder.requestStop()
        audioRecordJob?.cancel()
        audioRecordJob = null
        recordedAudio?.wipe()
        recordedAudio = null
        _uiState.update {
            it.copy(
                isRecordingAudio = false,
                audioDurationMs = 0L,
                audioAmplitude = 0f,
                recordedAudioBytes = 0,
            )
        }
    }

    fun onAudioPermissionDenied() {
        showFeedback("Microphone permission is required to record voice notes")
    }

    fun confirmCrop(
        cropRect: NormalizedCropRect,
        rotationDegrees: Int = 0,
        strokes: List<BrushStroke> = emptyList(),
    ) {
        val currentState = _uiState.value
        val crop = currentState.pendingCrop ?: return
        if (currentState.isCapturing || currentState.isRecordingAudio) return

        val audioSnapshot = recordedAudio
        if (crop.bitmap == null && audioSnapshot == null) {
            showFeedback("Record audio before sending")
            return
        }

        captureJob?.cancel()
        captureJob = viewModelScope.launch {
            val wifi = wifiMonitor.syncCurrentNetwork()
            if (wifi == null) {
                showFeedback("Check Wi-Fi connection")
                return@launch
            }

            _uiState.update { it.copy(isCapturing = true) }
            try {
                val bitmap = crop.bitmap
                if (bitmap == null) {
                    val wavCopy = audioSnapshot!!.wavBytes.copyOf()
                    val result = sendFrameBytes(
                        wifi = wifi,
                        frameFlag = FrameCipher.FLAG_AUDIO_WAV,
                        plaintextBytes = wavCopy,
                        summaryNoun = "voice note",
                        cropSourceForReturn = crop.source,
                    )
                    if (result is ImageSendResult.Success || result is ImageSendResult.Unverified ||
                        (result is ImageSendResult.Rejected && result.errorCode == "DISABLED")
                    ) {
                        discardAudioRecording()
                    }
                } else if (bitmap.isRecycled) {
                    _uiState.update {
                        it.copy(
                            pendingCrop = null,
                            cameraMode = LanClipStateTransitions.cameraModeAfterCropCancel(
                                source = crop.source,
                                status = it.status,
                                cameraEnabled = it.cameraEnabled,
                            ),
                            feedbackMessage = "Image is no longer available — please recapture",
                        )
                    }
                } else {
                    val targetMaxKb = _uiState.value.maxImageKb
                    val imgPayload = withContext(Dispatchers.Default) {
                        ImagePayloadEncoder.encodeBitmap(
                            source = bitmap,
                            maxImageKb = targetMaxKb,
                            cropRect = cropRect,
                            rotationDegrees = rotationDegrees,
                            strokes = strokes,
                        )
                    }
                    val summaryNoun = if (crop.source == CropSource.CAMERA) "snap" else "shared photo"
                    if (audioSnapshot != null) {
                        val bundleBytes = try {
                            withContext(Dispatchers.Default) {
                                MediaBundleEncoder.encode(
                                    imageFlag = imgPayload.frameFlag,
                                    imageBytes = imgPayload.bytes,
                                    wavBytes = audioSnapshot.wavBytes,
                                )
                            }
                        } finally {
                            imgPayload.wipe()
                        }
                        val result = sendFrameBytes(
                            wifi = wifi,
                            frameFlag = FrameCipher.FLAG_BUNDLE_MEDIA,
                            plaintextBytes = bundleBytes,
                            summaryNoun = summaryNoun,
                            cropSourceForReturn = crop.source,
                        )
                        if (result is ImageSendResult.Success || result is ImageSendResult.Unverified ||
                            (result is ImageSendResult.Rejected && result.errorCode == "DISABLED")
                        ) {
                            discardAudioRecording()
                        }
                    } else {
                        sendPreparedPayload(
                            wifi = wifi,
                            payload = imgPayload,
                            summaryNoun = summaryNoun,
                            cropSourceForReturn = crop.source,
                        )
                    }
                }
            } catch (_: OutOfMemoryError) {
                _uiState.update {
                    it.copy(feedbackMessage = "Low memory — try cropping smaller or lowering size")
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _uiState.update {
                    it.copy(feedbackMessage = "Send error: ${e.message ?: "Failed"}")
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

        discardAudioRecording()
        _uiState.update { state ->
            val nextMode = LanClipStateTransitions.cameraModeAfterCropCancel(
                source = crop.source,
                status = state.status,
                cameraEnabled = state.cameraEnabled,
            )
            state.copy(
                pendingCrop = null,
                cameraMode = nextMode,
                flashEnabled = nextMode != CameraMode.OFF && state.flashEnabled,
            )
        }
        val st = _uiState.value
        if (st.cameraMode != CameraMode.OFF) {
            if (st.cameraMode == CameraMode.CAPTURE) {
                refreshConnectionStatus(force = true, markCheckingIfPaired = false, retryOnTransientFailure = false)
            }
            restartIdleCloseTimer()
        }
    }

    fun handleSharedImage(uri: Uri) {
        discardAudioRecording()
        shareJob?.cancel()
        captureJob?.cancel()
        cancelHardwareCaptureJobs()
        cooldownJob?.cancel()
        cooldownJob = null
        shareJob = viewModelScope.launch {
            idleCloseJob?.cancel()
            idleCloseJob = null
            _uiState.update {
                it.copy(
                    isProcessingSharedImage = true,
                    isCapturing = false,
                    isShutterCooldown = false,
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
                            is ConnectionStatus.SessionExpired -> "Could not verify PC — scan its QR code if you unpaired it"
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

                val opensEditor = _uiState.value.cropAfterGalleryShare || _uiState.value.audioEnabled
                // Without the editor, decode straight to the size the PC's limit allows.
                val decodeEdge = _uiState.value.maxImageKb
                    ?.takeUnless { opensEditor }
                    ?.let(ImagePayloadEncoder::targetMaxEdgeForKb)
                    ?: ImagePayloadEncoder.ORIGINAL_MAX_EDGE_PX
                val decodedBitmap = SharedImageDecoder.decodeUriToUprightBitmap(getApplication(), uri, decodeEdge)
                if (opensEditor) {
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
            } catch (_: OutOfMemoryError) {
                _uiState.update { it.copy(feedbackMessage = LOW_MEMORY_MESSAGE) }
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
    ): ImageSendResult? {
        return try {
            sendFrameBytes(
                wifi = wifi,
                frameFlag = payload.frameFlag,
                plaintextBytes = payload.bytes,
                summaryNoun = summaryNoun,
                cropSourceForReturn = cropSourceForReturn,
            )
        } finally {
            payload.wipe()
        }
    }

    private suspend fun sendFrameBytes(
        wifi: Network,
        frameFlag: Byte,
        plaintextBytes: ByteArray,
        summaryNoun: String,
        cropSourceForReturn: CropSource? = null,
    ): ImageSendResult? {
        return try {
            mediaMutex.withLock {
                var host = ""
                val sendResult = deliverOnce(plaintextBytes) { tagged ->
                    val (session, seqNum) = sessionStore.allocateNextSeqNum() ?: return@deliverOnce null
                    host = session.host
                    try {
                        client.sendMedia(wifi, session, seqNum, frameFlag, tagged)
                    } finally {
                        session.wipeInMemory()
                    }
                }
                _uiState.update { state ->
                    if (sendResult == null) {
                        state.copy(
                            status = ConnectionStatus.Unpaired,
                            cameraMode = CameraMode.OFF,
                            flashEnabled = false,
                            isShutterCooldown = false,
                            pendingCrop = null,
                            feedbackMessage = "Scan PC QR code to pair first",
                        )
                    } else {
                        LanClipStateTransitions.applySendResult(
                            state = state,
                            host = host,
                            sendResult = sendResult,
                            summaryNoun = summaryNoun,
                            cropSourceForReturn = cropSourceForReturn,
                        )
                    }
                }
                sendResult
            }
        } finally {
            java.util.Arrays.fill(plaintextBytes, 0.toByte())
        }
    }

    fun unpairDevice() {
        discardAudioRecording()
        openCameraJob?.cancel()
        openCameraJob = null
        openCameraGeneration++
        idleCloseJob?.cancel()
        idleCloseJob = null
        cooldownJob?.cancel()
        cooldownJob = null
        refreshJob?.cancel()
        refreshJob = null
        shareJob?.cancel()
        shareJob = null
        captureJob?.cancel()
        cancelHardwareCaptureJobs()
        queueWorkerJob?.cancel()
        queueWorkerJob = null
        captureQueue.drainAndWipe { it.wipe() }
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
                    isOpeningCamera = false,
                    isShutterCooldown = false,
                    hardwareCapturesPending = 0,
                    queuedUploadCount = 0,
                    isProcessingSharedImage = false,
                    hostAudioEnabled = false,
                    hostAudioWriteEnabled = false,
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
            if (
                st.cameraMode != CameraMode.OFF &&
                st.pendingCrop == null &&
                !st.isCapturing &&
                st.hardwareCapturesPending == 0
            ) {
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

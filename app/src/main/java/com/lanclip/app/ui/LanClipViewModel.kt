package com.lanclip.app.ui

import android.app.ActivityManager
import android.app.Application
import android.graphics.Bitmap
import android.net.Network
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lanclip.app.audio.AudioPayload
import com.lanclip.app.audio.AudioPayloadRecorder
import com.lanclip.app.audio.AudioRecordOutcome
import com.lanclip.app.audio.MediaBundleEncoder
import com.lanclip.app.audio.StopToken
import com.lanclip.app.audio.VoiceRecorder
import com.lanclip.app.camera.AndroidPhotoPipeline
import com.lanclip.app.camera.BrushGeometry
import com.lanclip.app.camera.CaptureQueue
import com.lanclip.app.camera.CapturedRawFrame
import com.lanclip.app.camera.CropEditSnapshot
import com.lanclip.app.camera.ImagePayloadEncoder
import com.lanclip.app.camera.ImagePayloadProvider
import com.lanclip.app.camera.MAX_CAPTURE_QUEUE_SIZE
import com.lanclip.app.camera.PhotoPipeline
import com.lanclip.app.camera.ReserveOutcome
import com.lanclip.app.camera.SHUTTER_COOLDOWN_MS
import com.lanclip.app.crypto.FrameCipher
import com.lanclip.app.crypto.PairingQrData
import com.lanclip.app.crypto.SessionRepository
import com.lanclip.app.crypto.SessionStore
import com.lanclip.app.network.Endpoint
import com.lanclip.app.network.HostAnnouncement
import com.lanclip.app.network.HostDiscovery
import com.lanclip.app.network.HostErrorKind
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
import kotlinx.coroutines.ensureActive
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

sealed class ConnectionStatus {
    data object Checking : ConnectionStatus()
    data object Unpaired : ConnectionStatus()
    data class Pairing(val host: String) : ConnectionStatus()
    data class Connected(val host: String, val hostMode: String) : ConnectionStatus()

    /** Something refused this phone without proving it is the PC. The saved pairing is kept. */
    data class SessionExpired(val host: String) : ConnectionStatus()
    data class Unreachable(val host: String, val reason: String) : ConnectionStatus()

    /** Something answered with an error. It may not even have been the PC. */
    data class HostProblem(val host: String, val kind: HostErrorKind) : ConnectionStatus()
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
    val pendingCrop: PendingCropState? = null,
    /** Queued photos wait for the user after a failed send. */
    val isQueuePaused: Boolean = false,
    /** URI of an image shared while another item was open. */
    val waitingShare: String? = null,
    val askToReplaceItem: Boolean = false,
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

    val recordedAudioBytes: Int
        get() = pendingCrop?.voiceNote?.wavBytes?.size ?: 0

    /** The scanner can lie over an open item, but the capture view cannot. */
    val isCameraOnScreen: Boolean
        get() = cameraMode == CameraMode.QR_SCAN || (cameraMode == CameraMode.CAPTURE && pendingCrop == null)

    /** Retry checks the connection first, so it only needs a chance of success. */
    val canRetryUnsentPhotos: Boolean
        get() = when (status) {
            is ConnectionStatus.Connected, is ConnectionStatus.HostProblem -> !isRefreshing
            is ConnectionStatus.Unreachable -> !isRefreshing && status.reason != "DISABLED"
            else -> false
        }

    val hasUnsentItems: Boolean
        get() = pendingCrop != null || waitingShare != null || totalPendingCaptures > 0
}

/** What the queue does after one photo. */
internal sealed class QueueStep {
    data object Continue : QueueStep()

    /** This photo can never be sent, but the next one may. */
    data class Skip(val reason: String) : QueueStep()

    /** Keep this photo and all others until the user decides. */
    data object Pause : QueueStep()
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
        is PingResult.HostError -> ConnectionStatus.HostProblem(host, res.kind)
        PingResult.Unreachable -> ConnectionStatus.Unreachable(host, "Timeout")
    }

    /** Null means that nothing was paired. */
    fun queueStep(result: ImageSendResult?): QueueStep = when {
        result is ImageSendResult.Success -> QueueStep.Continue
        result is ImageSendResult.Rejected && result.errorCode in setOf("INVALID_IMAGE", "TOO_LARGE") ->
            QueueStep.Skip(sendFailureMessage(result))
        else -> QueueStep.Pause
    }

    /** Text for anything but a success. */
    fun sendFailureMessage(result: ImageSendResult?): String = when (result) {
        null, is ImageSendResult.Success -> "Scan PC QR code to pair first"
        ImageSendResult.Unverified -> "Could not verify PC — scan its QR code if you unpaired it"
        ImageSendResult.Unconfirmed -> "Sent, but the PC did not confirm — check your PC"
        ImageSendResult.Unreachable -> "PC unreachable — check Wi-Fi and reconnect"
        is ImageSendResult.HostError -> result.kind.message
        is ImageSendResult.Rejected -> when {
            // Says where the image is, which matters more than the short text.
            "saved to Documents" in result.message -> result.message
            result.errorCode == "DISABLED" -> "Host disabled on PC"
            result.errorCode == "AUDIO_DISABLED" -> "Audio transcription is disabled on PC"
            result.errorCode == "GROQ_KEY_MISSING" -> "Set GROQ_API_KEY_LANCLIP on your PC first"
            result.errorCode == "CLIPBOARD_BUSY" -> "Another program is using the PC clipboard — try again"
            else -> "Host rejected: ${result.message}"
        }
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
    ): Boolean = cropSourceForReturn != null && sendResult is ImageSendResult.Success

    /** Closes the capture view but leaves an open scanner alone. */
    private fun closeCapture(state: LanClipUiState): LanClipUiState =
        if (state.cameraMode == CameraMode.QR_SCAN) {
            state
        } else {
            state.copy(cameraMode = CameraMode.OFF, flashEnabled = false, isShutterCooldown = false)
        }

    /** The pairing was gone when an item should have been sent. The item stays. */
    fun applyMissingSession(state: LanClipUiState): LanClipUiState = closeCapture(state).copy(
        status = ConnectionStatus.Unpaired,
        feedbackMessage = sendFailureMessage(null),
    )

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
            pingStatus is ConnectionStatus.Unreachable || pingStatus is ConnectionStatus.HostProblem ->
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

        return when (sendResult) {
            is ImageSendResult.Success -> {
                val done = state.copy(
                    status = statusAfterSend(state, host, sendResult),
                    maxImageKb = sendResult.maxImageKb,
                    hostAudioEnabled = sendResult.audioEnabled ?: state.hostAudioEnabled,
                    hostAudioWriteEnabled = sendResult.audioWriteEnabled ?: state.hostAudioWriteEnabled,
                    // A photo from the queue must not close an open editor.
                    pendingCrop = if (shouldClearPendingCrop(cropSourceForReturn, sendResult)) null else state.pendingCrop,
                    cameraMode = returnCameraMode ?: state.cameraMode,
                    flashEnabled = returnFlashEnabled,
                    feedbackMessage = successMessage(sendResult, summaryNoun),
                    lastCaptureSummary = successSummary(sendResult, summaryNoun, host),
                    captureSuccessTick = state.captureSuccessTick + 1L,
                )
                if (done.status is ConnectionStatus.Connected) done else closeCapture(done)
            }
            ImageSendResult.Unverified -> closeCapture(state).copy(
                status = ConnectionStatus.SessionExpired(host),
                feedbackMessage = sendFailureMessage(sendResult),
            )
            is ImageSendResult.Rejected, is ImageSendResult.HostError -> {
                val message = sendFailureMessage(sendResult)
                if (sendResult is ImageSendResult.Rejected && sendResult.errorCode == "DISABLED") {
                    closeCapture(state).copy(
                        status = ConnectionStatus.Unreachable(host, "DISABLED"),
                        feedbackMessage = message,
                    )
                } else {
                    state.copy(
                        cameraMode = returnCameraMode ?: state.cameraMode,
                        flashEnabled = returnFlashEnabled,
                        feedbackMessage = message,
                    )
                }
            }
            ImageSendResult.Unreachable, ImageSendResult.Unconfirmed -> closeCapture(state).copy(
                status = ConnectionStatus.Unreachable(host, "Unreachable"),
                feedbackMessage = sendFailureMessage(sendResult),
            )
        }
    }

    private fun statusAfterSend(
        state: LanClipUiState,
        host: String,
        result: ImageSendResult.Success,
    ): ConnectionStatus {
        // A 2.0.0 host does not report its mode, so keep showing what the last ping said.
        val mode = result.mode
            ?: (state.status as? ConnectionStatus.Connected)?.hostMode
            ?: if (result.status == "pasted") "auto_paste" else "copy_only"
        return if (mode == "disabled") {
            ConnectionStatus.Unreachable(host, "DISABLED")
        } else {
            ConnectionStatus.Connected(host, mode)
        }
    }

    private fun successMessage(result: ImageSendResult.Success, noun: String): String {
        val isPasted = result.status == "pasted"
        val verb = if (isPasted) "Paste sent" else "Copied"
        return when {
            result.status == "skipped" && result.audioStatus == "silence" -> "No speech detected — skipped"
            result.textStatus == "failed" ->
                if (result.imageStatus == "pasted") "Image pasted, text failed" else "Image copied, text failed"
            result.imageStatus == "pasted" && result.textStatus == "copied" ->
                "Image paste sent — press Ctrl+V for the text"
            result.copyReason == "window_changed" -> "Window changed — press Ctrl+V"
            result.copyReason == "elevated" -> "Copied — that window runs as administrator, press Ctrl+V"
            result.copyReason != null -> "Copied — auto-paste was blocked, press Ctrl+V"
            result.audioStatus == "transcribed" && noun == "voice note" -> "$verb: voice text"
            result.audioStatus == "transcribed" -> "$verb: image + text"
            result.audioStatus == "ignored" -> "$verb to PC (audio ignored)"
            result.audioStatus == "key_missing" -> "Image sent (Groq key missing)"
            result.audioStatus == "failed" -> "Image sent (audio failed)"
            result.audioStatus == "silence" -> "Image sent (no speech)"
            else -> "$verb to PC"
        }
    }

    private fun successSummary(result: ImageSendResult.Success, noun: String, host: String): String {
        val verb = if (result.status == "pasted") "paste sent" else "copied"
        val withVoice = result.audioStatus == "transcribed" && noun != "voice note" && result.textStatus != "failed"
        return when {
            result.status == "skipped" && result.audioStatus == "silence" -> "Last voice note skipped (no speech)"
            withVoice -> "Last $noun + voice $verb to $host"
            else -> "Last $noun $verb to $host"
        }
    }
}

/** A photo waiting to be sent, with the ID of an attempt that may have arrived. */
private class QueuedPhoto(val frame: CapturedRawFrame) {
    val deliveryIds = DeliveryIds()

    fun wipe() = frame.wipe()
}

/** What the view model needs from the outside, replaceable in tests. */
class LanClipDependencies(
    val sessions: SessionRepository,
    val wifi: WifiSource,
    val host: HostLink,
    val finder: HostFinder,
    val recorder: VoiceRecorder,
    val photos: PhotoPipeline = AndroidPhotoPipeline,
    val elapsedMs: () -> Long = SystemClock::elapsedRealtime,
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
        private val RECOVERY_DELAYS_MS = listOf(1_000L, 2_000L, 3_000L)
        private const val PAIRING_CONFIRM_ATTEMPTS = 3
        /** For messages that ask the user to do something. */
        private const val LONG_FEEDBACK_DURATION_MS = 8000L
        private const val LOW_MEMORY_MESSAGE = "Not enough memory for this photo — close other apps and retry"
        private const val QUEUE_PAUSED_MESSAGE = "Retry or discard unsent photos first"
        /** Long enough for the screen to stop drawing a closed photo. */
        private const val RECYCLE_DELAY_MS = 1_000L
    }

    private val sessionStore = dependencies.sessions
    private val wifiMonitor = dependencies.wifi
    private val client = dependencies.host
    private val hostDiscovery = dependencies.finder
    private val audioRecorder = dependencies.recorder
    private val photos = dependencies.photos
    private val elapsedMs = dependencies.elapsedMs

    private val cameraCaptureExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "lanclip-capture").apply {
            isDaemon = true
        }
    }
    val captureExecutor: Executor
        get() = cameraCaptureExecutor

    private val captureQueue = CaptureQueue<QueuedPhoto>(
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
    private var recordingStop: StopToken? = null
    private var retryQueueJob: Job? = null
    private var refreshGeneration: Long = 0L
    private var openCameraGeneration: Long = 0L
    private var activeRefreshNetworkHandle: Long? = null
    /** Failed checks repeat for a while only when the app is open and unlocked. */
    private var mayAutoReconnect = false
    private var nextCropId: Long = 1L
    private var lastCropTriggerElapsedMs: Long = 0L
    private var hasCropTrigger: Boolean = false

    init {
        wifiMonitor.start()
        viewModelScope.launch { recycleClosedPhotos() }
        viewModelScope.launch {
            if (sessionStore.removeOutdatedSession()) {
                _uiState.update { it.copy(feedbackMessage = "LanClip was updated — scan your PC's QR code once more") }
                scheduleFeedbackClear(LONG_FEEDBACK_DURATION_MS)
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
                    retryOnTransientFailure = isInitial || network != null,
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
        retryQueueJob?.cancel()
        pairingJob?.cancel()
        _uiState.update {
            it.copy(
                pendingCrop = null,
                waitingShare = null,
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
        mayAutoReconnect = true
        client.resetConnectionPool()
        wifiMonitor.syncCurrentNetwork()
        refreshConnectionStatus(
            force = forceReconnect,
            markCheckingIfPaired = forceReconnect || _uiState.value.status !is ConnectionStatus.Connected,
            retryOnTransientFailure = true,
        )
    }

    fun onDeviceLocked() {
        mayAutoReconnect = false
        stopAudioRecording()
        openCameraJob?.cancel()
        openCameraJob = null
        openCameraGeneration++
        _uiState.update { it.copy(isOpeningCamera = false) }
        if (_uiState.value.isCameraOnScreen) {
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
        mayAutoReconnect = false
        stopAudioRecording()
        openCameraJob?.cancel()
        openCameraJob = null
        openCameraGeneration++
        _uiState.update { it.copy(isOpeningCamera = false) }
        if (_uiState.value.isCameraOnScreen) {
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
            // A note nobody can see any more must not be sent.
            if (!enabled) discardAudioRecording()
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

                val retries = retryOnTransientFailure || isRecovering()
                var wifi = wifiMonitor.syncCurrentNetwork()
                activeRefreshNetworkHandle = wifi?.networkHandle
                if (wifi == null && isRecovering()) {
                    // Wi-Fi often needs a moment after an unlock.
                    wifi = withTimeoutOrNull(WIFI_COLD_START_WAIT_MS.milliseconds) {
                        wifiMonitor.wifiNetwork.filterNotNull().first()
                    }
                    activeRefreshNetworkHandle = wifi?.networkHandle
                }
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
                    commitUnreachable = !retries,
                )
                if (retries && outcome is ConnectionStatus.Unreachable && outcome.reason == "Timeout") {
                    delay(TRANSIENT_RETRY_DELAY_MS.milliseconds)
                    outcome = pingAgain(savedHost, commitUnreachable = !isRecovering())
                }
                if (mayHaveMoved(outcome)) {
                    outcome = findMovedHost() ?: outcome
                }
                if (hadNoAnswer(outcome) && isRecovering()) {
                    outcome = keepTrying(savedHost, outcome)
                }

                // Failures were held back while retrying. Anything newer than this check wins.
                ensureActive()
                _uiState.update { state ->
                    if (state.status is ConnectionStatus.Checking && hadNoAnswer(outcome)) {
                        state.copy(status = outcome)
                    } else {
                        state
                    }
                }

                if (
                    outcome !is ConnectionStatus.Connected &&
                    // Pings that fail this way leave an open camera alone.
                    outcome !is ConnectionStatus.HostProblem &&
                    _uiState.value.cameraMode == CameraMode.CAPTURE
                ) {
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

    /** True while the app is open and unlocked and nothing has settled the connection yet. */
    private fun isRecovering(): Boolean {
        val state = _uiState.value
        return mayAutoReconnect && state.status is ConnectionStatus.Checking && state.cameraMode != CameraMode.CAPTURE
    }

    private fun hadNoAnswer(status: ConnectionStatus): Boolean =
        status is ConnectionStatus.Unreachable && status.reason in setOf("Timeout", "No active Wi-Fi")

    /** An answer without proof may come from another device that now has the PC's old address. */
    private fun mayHaveMoved(status: ConnectionStatus): Boolean = when (status) {
        is ConnectionStatus.Unreachable -> status.reason == "Timeout"
        is ConnectionStatus.HostProblem -> status.kind == HostErrorKind.OTHER
        is ConnectionStatus.SessionExpired -> true
        else -> false
    }

    /** Pings over a new connection, on whichever Wi-Fi network is there now. */
    private suspend fun pingAgain(savedHost: String, commitUnreachable: Boolean): ConnectionStatus {
        client.resetConnectionPool()
        val wifi = wifiMonitor.syncCurrentNetwork()
        activeRefreshNetworkHandle = wifi?.networkHandle
        if (wifi != null) return pingHostWithSession(wifi, commitUnreachable)
        val noWifi = ConnectionStatus.Unreachable(savedHost, "No active Wi-Fi")
        if (commitUnreachable) _uiState.update { it.copy(status = noWifi) }
        return noWifi
    }

    /** A few more attempts after an unlock, when Wi-Fi can be attached but not usable yet. */
    private suspend fun keepTrying(savedHost: String, firstOutcome: ConnectionStatus): ConnectionStatus {
        var outcome = firstOutcome
        for (delayMs in RECOVERY_DELAYS_MS) {
            delay(delayMs.milliseconds)
            if (!isRecovering()) return outcome
            outcome = pingAgain(savedHost, commitUnreachable = false)
            if (!hadNoAnswer(outcome)) break
        }
        // The first search may have run before Wi-Fi was usable.
        val shouldSearch = hadNoAnswer(outcome) || mayHaveMoved(outcome)
        return if (shouldSearch) findMovedHost() ?: outcome else outcome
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
                var onlyMentioned = false
                _uiState.update { state ->
                    onlyMentioned = res is PingResult.HostError && state.status is ConnectionStatus.Connected &&
                        state.cameraMode == CameraMode.CAPTURE && state.isCameraOnScreen
                    when {
                        res is PingResult.Connected -> state.copy(
                            status = computedStatus,
                            maxImageKb = res.maxImageKb,
                            hostAudioEnabled = res.hostAudioEnabled,
                            hostAudioWriteEnabled = res.hostAudioWriteEnabled,
                        )
                        // One odd answer is no reason to close the camera.
                        onlyMentioned -> state.copy(feedbackMessage = (res as PingResult.HostError).kind.message)
                        else -> state.copy(status = computedStatus)
                    }
                }
                if (onlyMentioned) scheduleFeedbackClear()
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
                else -> "PC disconnected — check Wi-Fi and reconnect"
            }
            is ConnectionStatus.HostProblem -> status.kind.message
            else -> "Pair and connect to your PC first"
        }

    /** Checks the connection again, looking for a moved PC, and waits for the outcome. */
    private suspend fun reconnect(): ConnectionStatus {
        refreshConnectionStatus(force = true, markCheckingIfPaired = false, retryOnTransientFailure = true)
        // A Wi-Fi change may replace the check with a newer one.
        while (refreshJob?.isActive == true) refreshJob?.join()
        return _uiState.value.status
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
                    val remainingCooldown = captureQueue.remainingCooldownMs(elapsedMs())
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

    /** Can open over an item under review, which is still there afterwards. */
    fun openQrScanner() {
        if (_uiState.value.isCapturing) return
        stopAudioRecording()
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
        if (st.isCameraOnScreen && !st.isCapturing) {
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
        retryQueueJob?.cancel()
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

            // This may be another PC, so photos taken for the old one wait until the user says so.
            captureQueue.pause()
            syncQueueUiState()
            // A check of the old pairing must not overwrite the status of this one.
            refreshJob?.cancel()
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
                    onPairingFailed(err.message ?: "Error", qrData.looksExpired)
                    return@launch
                },
            )
            scheduleFeedbackClear()
        }
    }

    /** The previous pairing, if any, is untouched and may still work. */
    private suspend fun onPairingFailed(reason: String, clockLooksWrong: Boolean) {
        val savedHost = savedHostName()
        val hint = if (clockLooksWrong) ". Check your phone's date and time" else ""
        _uiState.update {
            it.copy(
                status = if (savedHost == null) ConnectionStatus.Unpaired else ConnectionStatus.Checking,
                cameraMode = CameraMode.OFF,
                feedbackMessage = if (savedHost == null) {
                    "Pairing failed: $reason$hint"
                } else {
                    "Pairing failed — still paired with $savedHost$hint"
                },
            )
        }
        scheduleFeedbackClear(LONG_FEEDBACK_DURATION_MS)
        if (savedHost != null) {
            refreshConnectionStatus(force = true, markCheckingIfPaired = true, retryOnTransientFailure = false)
        }
    }

    private suspend fun savedHostName(): String? = sessionStore.getSession()?.let { session ->
        session.wipeInMemory()
        session.host
    }

    private suspend fun confirmPairing(wifi: Network): ConnectionStatus {
        repeat(PAIRING_CONFIRM_ATTEMPTS - 1) {
            val status = pingHostWithSession(wifi, commitUnreachable = false)
            val isTransient = status is ConnectionStatus.HostProblem ||
                (status is ConnectionStatus.Unreachable && status.reason == "Timeout")
            if (!isTransient) return status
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
        if (snapshot.isQueuePaused) {
            showFeedback(QUEUE_PAUSED_MESSAGE)
            return
        }

        if (snapshot.cropAfterCameraCapture || snapshot.audioEnabled) {
            captureForCrop(provider)
        } else {
            enqueueNonCropCapture(provider)
        }
    }

    private fun captureForCrop(provider: ImagePayloadProvider) {
        val nowMs = elapsedMs()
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
                        audioDurationMs = 0L,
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
                if (_uiState.value.isCameraOnScreen) {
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

        val reservation = captureQueue.tryReserveCapture(elapsedMs())
        when (reservation.outcome) {
            ReserveOutcome.COOLDOWN -> return
            ReserveOutcome.QUEUE_FULL -> {
                showFeedback("Queue full ($MAX_CAPTURE_QUEUE_SIZE/$MAX_CAPTURE_QUEUE_SIZE) — sending to PC")
                return
            }
            ReserveOutcome.PAUSED -> {
                showFeedback(QUEUE_PAUSED_MESSAGE)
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
                val enqueueResult = captureQueue.completeReservation(reservation.generation, QueuedPhoto(captured))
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
                if (_uiState.value.isCameraOnScreen) {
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
            var skipped = 0
            var skipReason = ""
            try {
                while (true) {
                    val photo = captureQueue.pollNextOrStopWorker() ?: break
                    syncQueueUiState()
                    var isHeld = true
                    try {
                        val step = sendQueuedPhoto(photo)
                        if (step is QueueStep.Skip) {
                            skipped++
                            skipReason = step.reason
                        }
                        if (step == QueueStep.Pause) {
                            isHeld = !captureQueue.requeueAndPause(photo)
                            if (_uiState.value.cameraMode == CameraMode.OFF) {
                                idleCloseJob?.cancel()
                                idleCloseJob = null
                            }
                        }
                        scheduleFeedbackClear()
                    } finally {
                        if (isHeld) {
                            photo.wipe()
                            captureQueue.finishCurrentItem()
                        }
                        syncQueueUiState()
                    }
                }
                if (skipped > 0) {
                    val count = if (skipped == 1) "1 photo" else "$skipped photos"
                    showFeedback("$count skipped — $skipReason")
                }
            } finally {
                captureQueue.markWorkerStopped()
                syncQueueUiState()
            }
        }
    }

    /** One photo from the queue. Leaves its raw frame intact, whatever happens. */
    private suspend fun sendQueuedPhoto(photo: QueuedPhoto): QueueStep {
        try {
            val payload = try {
                photos.encodeFrame(photo.frame, _uiState.value.maxImageKb)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return QueueStep.Skip(e.message ?: "the photo could not be read")
            }
            try {
                // A new pairing may have started while this photo was being encoded.
                if (captureQueue.snapshot().paused) return QueueStep.Pause
                val wifi = wifiMonitor.syncCurrentNetwork()
                if (wifi == null) {
                    val message = "Wi-Fi disconnected — photos are kept"
                    _uiState.update { state ->
                        val host = when (val status = state.status) {
                            is ConnectionStatus.Connected -> status.host
                            is ConnectionStatus.Unreachable -> status.host
                            else -> "PC"
                        }
                        LanClipStateTransitions.applyConnectionStatus(
                            state = state,
                            newStatus = ConnectionStatus.Unreachable(host, "No active Wi-Fi"),
                        ).copy(feedbackMessage = message)
                    }
                    return QueueStep.Pause
                }
                val result = sendFrameBytes(
                    wifi = wifi,
                    frameFlag = payload.frameFlag,
                    plaintextBytes = payload.bytes,
                    deliveryId = photo.deliveryIds.idFor(null),
                    summaryNoun = "snap",
                )
                photo.deliveryIds.settle(result)
                return LanClipStateTransitions.queueStep(result)
            } finally {
                payload.wipe()
            }
        } catch (_: OutOfMemoryError) {
            return QueueStep.Skip("not enough memory")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _uiState.update { it.copy(feedbackMessage = "Send error: ${e.message ?: "Failed"}") }
            return QueueStep.Pause
        }
    }

    /** Checks the connection first, which also finds a PC that moved. */
    fun retryUnsentPhotos() {
        if (!_uiState.value.isQueuePaused || retryQueueJob?.isActive == true) return
        retryQueueJob = viewModelScope.launch {
            val status = reconnect()
            if (status !is ConnectionStatus.Connected) {
                showFeedback(disconnectFeedbackMessage(status))
                return@launch
            }
            val shouldStart = captureQueue.resume()
            syncQueueUiState()
            if (shouldStart) startQueueWorker()
        }
    }

    fun discardUnsentPhotos() {
        retryQueueJob?.cancel()
        // One photo may still be on its way if the pause came from a new pairing.
        queueWorkerJob?.cancel()
        cancelHardwareCaptureJobs()
        cooldownJob?.cancel()
        cooldownJob = null
        captureQueue.drainAndWipe { it.wipe() }
        _uiState.update { it.copy(isShutterCooldown = false) }
        syncQueueUiState()
    }

    private fun startCooldownTimer(durationMs: Long) {
        cooldownJob?.cancel()
        cooldownJob = viewModelScope.launch {
            delay(durationMs.milliseconds)
            val remaining = captureQueue.remainingCooldownMs(elapsedMs())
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
                isQueuePaused = snap.paused,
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
        val item = st.pendingCrop ?: return
        if (st.isCapturing || st.isRecordingAudio) return

        discardAudioRecording()
        val stop = StopToken()
        recordingStop = stop
        _uiState.update { it.copy(isRecordingAudio = true) }
        audioRecordJob = viewModelScope.launch {
            var message: String? = null
            try {
                when (val outcome = audioRecorder.recordUntilStopped(getApplication(), stop)) {
                    is AudioRecordOutcome.Recorded -> {
                        if (_uiState.value.pendingCrop === item) {
                            item.attachVoiceNote(outcome.payload)
                        } else {
                            outcome.payload.wipe()
                        }
                        if (outcome.silencedBySystem) message = "Microphone paused by another app"
                    }
                    is AudioRecordOutcome.Failed -> message = outcome.message
                    AudioRecordOutcome.Cancelled -> Unit
                }
            } finally {
                if (recordingStop === stop) {
                    recordingStop = null
                    _uiState.update { it.copy(isRecordingAudio = false, audioAmplitude = 0f, audioDurationMs = 0L) }
                }
            }
            message?.let { showFeedback(it) }
        }
    }

    fun stopAudioRecording() {
        recordingStop?.stop()
    }

    fun discardAudioRecording() {
        stopAudioRecording()
        recordingStop = null
        audioRecordJob?.cancel()
        audioRecordJob = null
        _uiState.value.pendingCrop?.wipeVoiceNote()
        _uiState.update {
            it.copy(
                isRecordingAudio = false,
                audioDurationMs = 0L,
                audioAmplitude = 0f,
            )
        }
    }

    fun onAudioPermissionDenied() {
        showFeedback("Microphone permission is required to record voice notes")
    }

    /** Sends the open item, or tries again. The item stays open until the PC has it. */
    fun confirmCrop() {
        val currentState = _uiState.value
        val item = currentState.pendingCrop ?: return
        if (currentState.isCapturing || currentState.isRecordingAudio) return

        val note = item.voiceNote?.takeIf { currentState.audioEnabled || item.source == CropSource.AUDIO_ONLY }
        if (item.bitmap == null && note == null) {
            showFeedback("Record audio before sending")
            return
        }

        captureJob?.cancel()
        captureJob = viewModelScope.launch {
            _uiState.update { it.copy(isCapturing = true) }
            try {
                val status = if (item.needsRetry) reconnect() else null
                if (item.bitmap?.isRecycled == true) {
                    item.wipeVoiceNote()
                    _uiState.update {
                        it.copy(
                            pendingCrop = null,
                            cameraMode = CameraMode.OFF,
                            feedbackMessage = "Image is no longer available — please recapture",
                        )
                    }
                } else if (status == null || status is ConnectionStatus.Connected) {
                    deliverItem(item, note, closesEditor = true)
                } else {
                    val message = disconnectFeedbackMessage(status)
                    // An unconfirmed item may be on the PC, so do not claim that it failed.
                    if (item.delivery != ItemDelivery.Unconfirmed) item.delivery = ItemDelivery.Failed(message)
                    _uiState.update { it.copy(feedbackMessage = message) }
                }
            } finally {
                _uiState.update { it.copy(isCapturing = false) }
                if (_uiState.value.isCameraOnScreen) restartIdleCloseTimer()
            }
            scheduleFeedbackClear()
            if (_uiState.value.pendingCrop == null) openWaitingShare()
        }
    }

    /** Sends [item] and records how it went. Returns true once it is on the PC. */
    private suspend fun deliverItem(item: PendingCropState, note: AudioPayload?, closesEditor: Boolean): Boolean {
        fun failed(message: String): Boolean {
            item.delivery = ItemDelivery.Failed(message)
            _uiState.update { it.copy(feedbackMessage = message) }
            return false
        }
        item.delivery = ItemDelivery.Queued
        return try {
            val wifi = wifiMonitor.syncCurrentNetwork() ?: return failed("Check Wi-Fi connection")
            val edits = item.editor.snapshot()
            val deliveryId = item.deliveryIds.idFor(ItemContent(edits, note))
            val (flag, bytes) = encodeItem(item, edits, note)
            val result = sendFrameBytes(
                wifi = wifi,
                frameFlag = flag,
                plaintextBytes = bytes,
                deliveryId = deliveryId,
                summaryNoun = when (item.source) {
                    CropSource.CAMERA -> "snap"
                    CropSource.GALLERY_SHARE -> "shared photo"
                    CropSource.AUDIO_ONLY -> "voice note"
                },
                cropSourceForReturn = item.source.takeIf { closesEditor },
                onSending = { item.delivery = ItemDelivery.Sending },
            )
            item.deliveryIds.settle(result)
            item.delivery = when (result) {
                is ImageSendResult.Success -> ItemDelivery.OnPc
                ImageSendResult.Unconfirmed -> ItemDelivery.Unconfirmed
                else -> ItemDelivery.Failed(LanClipStateTransitions.sendFailureMessage(result))
            }
            if (result is ImageSendResult.Success) item.wipeVoiceNote()
            result is ImageSendResult.Success
        } catch (_: OutOfMemoryError) {
            failed("Low memory — try cropping smaller or lowering size")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed("Send error: ${e.message ?: "Failed"}")
        }
    }

    /** Frame flag and content. The caller wipes the bytes. */
    private suspend fun encodeItem(
        item: PendingCropState,
        edits: CropEditSnapshot,
        note: AudioPayload?,
    ): Pair<Byte, ByteArray> {
        val bitmap = item.bitmap
            ?: return FrameCipher.FLAG_AUDIO_WAV to checkNotNull(note).wavBytes.copyOf()
        val image = photos.encode(bitmap, _uiState.value.maxImageKb, edits)
        if (note == null) return image.frameFlag to image.bytes
        return try {
            FrameCipher.FLAG_BUNDLE_MEDIA to MediaBundleEncoder.encode(
                imageFlag = image.frameFlag,
                imageBytes = image.bytes,
                wavBytes = note.wavBytes,
            )
        } finally {
            image.wipe()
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
        if (_uiState.value.waitingShare != null) {
            openWaitingShare()
            return
        }
        if (_uiState.value.cameraMode == CameraMode.CAPTURE) {
            refreshConnectionStatus(force = true, markCheckingIfPaired = false, retryOnTransientFailure = false)
            restartIdleCloseTimer()
        }
    }

    /** Opens or sends a shared image. Asks first if that would replace an open item. */
    fun handleSharedImage(uri: String) {
        val isItemOpen = _uiState.value.pendingCrop != null
        if (isItemOpen || shareJob?.isActive == true) {
            _uiState.update { it.copy(waitingShare = uri, askToReplaceItem = isItemOpen) }
            return
        }
        startShare(uri)
    }

    fun replaceWithWaitingShare() {
        if (_uiState.value.isCapturing) return
        discardAudioRecording()
        _uiState.update { it.copy(pendingCrop = null) }
        openWaitingShare()
    }

    /** The shared image stays waiting and opens when the current item is done. */
    fun keepEditing() {
        _uiState.update { it.copy(askToReplaceItem = false) }
    }

    private fun openWaitingShare() {
        val state = _uiState.value
        val uri = state.waitingShare ?: return
        if (state.pendingCrop != null) {
            _uiState.update { it.copy(askToReplaceItem = true) }
            return
        }
        _uiState.update { it.copy(waitingShare = null, askToReplaceItem = false) }
        startShare(uri)
    }

    private fun startShare(uri: String) {
        captureJob?.cancel()
        cancelHardwareCaptureJobs()
        cooldownJob?.cancel()
        cooldownJob = null
        idleCloseJob?.cancel()
        idleCloseJob = null
        _uiState.update {
            it.copy(
                isProcessingSharedImage = true,
                isCapturing = false,
                isShutterCooldown = false,
                cameraMode = CameraMode.OFF,
                flashEnabled = false,
            )
        }
        shareJob = viewModelScope.launch {
            try {
                processShare(uri)
            } catch (_: OutOfMemoryError) {
                _uiState.update { it.copy(feedbackMessage = LOW_MEMORY_MESSAGE) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(feedbackMessage = "Share error: ${e.message ?: "Failed"}") }
            } finally {
                _uiState.update { it.copy(isProcessingSharedImage = false) }
            }
            scheduleFeedbackClear(durationMs = 4500L)
            openWaitingShare()
        }
    }

    private suspend fun processShare(uri: String) {
        val savedHost = savedHostName()
        if (savedHost == null) {
            _uiState.update {
                it.copy(
                    status = ConnectionStatus.Unpaired,
                    feedbackMessage = "Scan PC QR code to pair first",
                )
            }
            return
        }

        val problem = connectForShare(savedHost)
        val opensEditor = problem != null || _uiState.value.cropAfterGalleryShare || _uiState.value.audioEnabled
        // Without the editor, decode straight to the size the PC's limit allows.
        val decodeEdge = _uiState.value.maxImageKb
            ?.takeUnless { opensEditor }
            ?.let(ImagePayloadEncoder::targetMaxEdgeForKb)
            ?: ImagePayloadEncoder.ORIGINAL_MAX_EDGE_PX
        val bitmap = photos.decodeShared(getApplication(), uri, decodeEdge)
        val item = PendingCropState(id = nextCropId++, bitmap = bitmap, source = CropSource.GALLERY_SHARE)
        if (opensEditor) {
            item.delivery = problem?.let { ItemDelivery.Failed(it) }
            openSharedItem(item, uri)
        } else if (deliverItem(item, note = null, closesEditor = false)) {
            if (!bitmap.isRecycled) bitmap.recycle()
        } else {
            // Not sent, so let the user retry instead of sharing it again.
            openSharedItem(item, uri)
        }
    }

    /** Waits for Wi-Fi and the PC after a cold start. Returns why the image cannot be sent, or null. */
    private suspend fun connectForShare(savedHost: String): String? {
        val wifi = wifiMonitor.currentWifiNetwork()
            ?: withTimeoutOrNull(WIFI_COLD_START_WAIT_MS.milliseconds) {
                wifiMonitor.wifiNetwork.filterNotNull().first()
            }
        if (wifi == null) {
            _uiState.update { it.copy(status = ConnectionStatus.Unreachable(savedHost, "No active Wi-Fi")) }
            return "Check Wi-Fi connection"
        }
        // The size limit must be fresh before encoding or cropping.
        if (_uiState.value.status is ConnectionStatus.Connected) return null
        val status = pingHostWithSession(wifi)
        return if (status is ConnectionStatus.Connected) null else disconnectFeedbackMessage(status)
    }

    private fun openSharedItem(item: PendingCropState, uri: String) {
        _uiState.update { state ->
            if (state.pendingCrop == null) {
                state.copy(
                    pendingCrop = item,
                    cameraMode = if (state.cameraMode == CameraMode.CAPTURE) CameraMode.OFF else state.cameraMode,
                )
            } else {
                // The user opened something else while this image was loading.
                state.copy(waitingShare = state.waitingShare ?: uri)
            }
        }
        if (_uiState.value.pendingCrop !== item) item.bitmap?.recycle()
    }

    /** Null means nothing was paired. Wipes [plaintextBytes]. */
    private suspend fun sendFrameBytes(
        wifi: Network,
        frameFlag: Byte,
        plaintextBytes: ByteArray,
        deliveryId: ByteArray,
        summaryNoun: String,
        cropSourceForReturn: CropSource? = null,
        onSending: () -> Unit = {},
    ): ImageSendResult? {
        return try {
            mediaMutex.withLock {
                onSending()
                var host = ""
                var firstSid: ByteArray? = null
                val sendResult = deliverOnce(plaintextBytes, deliveryId) { tagged ->
                    val (session, seqNum) = sessionStore.allocateNextSeqNum() ?: return@deliverOnce null
                    try {
                        // Never repeat an item to a PC that was paired between the two attempts.
                        if (firstSid?.contentEquals(session.sid) == false) {
                            return@deliverOnce ImageSendResult.Unconfirmed
                        }
                        firstSid = session.sid.copyOf()
                        host = session.host
                        client.sendMedia(wifi, session, seqNum, frameFlag, tagged)
                    } finally {
                        session.wipeInMemory()
                    }
                }
                _uiState.update { state ->
                    if (sendResult == null) {
                        LanClipStateTransitions.applyMissingSession(state)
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

    /** Wipes the keys and every unsent item, then tells the PC if it can be reached. */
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
        retryQueueJob?.cancel()
        pairingJob?.cancel()
        pairingJob = null
        viewModelScope.launch {
            // Only the vault can hand out a number, so take one while it still has the session.
            val last = try {
                sessionStore.allocateNextSeqNum()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            // Before the call, so the keys are gone even if the app is closed while it runs.
            sessionStore.clearSession()
            _uiState.update {
                it.copy(
                    status = ConnectionStatus.Unpaired,
                    cameraMode = CameraMode.OFF,
                    flashEnabled = false,
                    pendingCrop = null,
                    waitingShare = null,
                    askToReplaceItem = false,
                    isCapturing = false,
                    isOpeningCamera = false,
                    isShutterCooldown = false,
                    hardwareCapturesPending = 0,
                    queuedUploadCount = 0,
                    isQueuePaused = false,
                    isProcessingSharedImage = false,
                    hostAudioEnabled = false,
                    hostAudioWriteEnabled = false,
                    lastCaptureSummary = null,
                    feedbackMessage = "Session keys wiped",
                )
            }
            scheduleFeedbackClear()
            if (last == null) return@launch
            val (session, seqNum) = last
            val confirmed = try {
                val wifi = wifiMonitor.currentWifiNetwork()
                wifi != null && client.unpair(wifi, session, seqNum)
            } finally {
                session.wipeInMemory()
            }
            val message = if (confirmed) {
                "Unpaired from ${session.host}"
            } else {
                "Phone unpaired. Also choose Unpair Device on your PC"
            }
            _uiState.update { it.copy(feedbackMessage = message) }
            scheduleFeedbackClear(LONG_FEEDBACK_DURATION_MS)
        }
    }

    private fun restartIdleCloseTimer() {
        idleCloseJob?.cancel()
        idleCloseJob = viewModelScope.launch {
            delay(CAMERA_IDLE_TIMEOUT_MS)
            val st = _uiState.value
            if (
                st.isCameraOnScreen &&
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

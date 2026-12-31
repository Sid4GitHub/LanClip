package com.lanclip.app

import android.Manifest
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lanclip.app.ui.CameraMode
import com.lanclip.app.ui.ConnectionStatus
import com.lanclip.app.ui.LanClipScreen
import com.lanclip.app.ui.LanClipViewModel

class MainActivity : ComponentActivity() {
    companion object {
        private const val RECONNECT_DEDUPE_WINDOW_MS = 500L
    }

    private val viewModel: LanClipViewModel by viewModels()
    private val keyguardManager: KeyguardManager? by lazy {
        getSystemService(KeyguardManager::class.java)
    }
    private val powerManager: PowerManager? by lazy {
        getSystemService(PowerManager::class.java)
    }

    private var hasCompletedInitialResume = false
    private var wasStopped = false
    private var wasScreenOffOrLocked = false
    private var isUnlockReceiverRegistered = false
    private var lastReconnectTriggerMs = 0L

    private val screenLockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    wasScreenOffOrLocked = true
                    viewModel.onDeviceLocked()
                }
                Intent.ACTION_USER_PRESENT -> {
                    if (!isDeviceLocked()) {
                        triggerReconnect(forceReconnect = true)
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        wasScreenOffOrLocked = isDeviceLocked()
        // A recreated activity, or one opened from Recents, still carries the old share.
        val fromHistory = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (savedInstanceState == null && !fromHistory) {
            dispatchIncomingShareIntent(intent)
        }

        setContent {
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            var hasCameraPermission by remember {
                mutableStateOf(
                    ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED
                )
            }
            var hasAudioPermission by remember {
                mutableStateOf(
                    ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED
                )
            }
            var pendingCameraModeName by rememberSaveable { mutableStateOf<String?>(null) }
            var pendingAudioAction by rememberSaveable { mutableStateOf<String?>(null) }
            var permissionDenied by remember { mutableStateOf(false) }
            var audioPermissionDenied by remember { mutableStateOf(false) }

            val cameraPermissionLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestPermission(),
                onResult = { granted ->
                    hasCameraPermission = granted
                    permissionDenied = !granted
                    val requested = pendingCameraModeName?.let { name ->
                        CameraMode.entries.firstOrNull { it.name == name }
                    }
                    pendingCameraModeName = null
                    if (granted) {
                        when (requested) {
                            CameraMode.CAPTURE -> viewModel.openCapture()
                            CameraMode.QR_SCAN -> viewModel.openQrScanner()
                            CameraMode.OFF, null -> Unit
                        }
                    }
                },
            )

            val audioPermissionLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestPermission(),
                onResult = { granted ->
                    hasAudioPermission = granted
                    audioPermissionDenied = !granted
                    val action = pendingAudioAction
                    pendingAudioAction = null
                    if (granted) {
                        when (action) {
                            "OPEN_AUDIO_ONLY" -> viewModel.openCapture()
                            "START_RECORD" -> viewModel.startAudioRecording()
                        }
                    } else {
                        viewModel.onAudioPermissionDenied()
                    }
                },
            )

            val launchCapture = {
                when {
                    uiState.status !is ConnectionStatus.Connected -> viewModel.openCapture()
                    uiState.cameraEnabled -> {
                        if (hasCameraPermission) {
                            viewModel.openCapture()
                        } else {
                            pendingCameraModeName = CameraMode.CAPTURE.name
                            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                        }
                    }
                    uiState.audioEnabled -> {
                        if (hasAudioPermission) {
                            viewModel.openCapture()
                        } else {
                            pendingAudioAction = "OPEN_AUDIO_ONLY"
                            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    }
                    else -> viewModel.openCapture()
                }
            }

            val launchQrScan = {
                if (hasCameraPermission) {
                    viewModel.openQrScanner()
                } else {
                    pendingCameraModeName = CameraMode.QR_SCAN.name
                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                }
            }

            val launchStartRecording = {
                if (hasAudioPermission) {
                    viewModel.startAudioRecording()
                } else {
                    pendingAudioAction = "START_RECORD"
                    audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }

            val openAppSettings = {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)),
                )
            }

            val lifecycleOwner = LocalLifecycleOwner.current
            DisposableEffect(lifecycleOwner) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME) {
                        val camGranted = ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.CAMERA,
                        ) == PackageManager.PERMISSION_GRANTED
                        hasCameraPermission = camGranted
                        if (camGranted) {
                            permissionDenied = false
                        }
                        val audioGranted = ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.RECORD_AUDIO,
                        ) == PackageManager.PERMISSION_GRANTED
                        hasAudioPermission = audioGranted
                        if (audioGranted) {
                            audioPermissionDenied = false
                        }
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose {
                    lifecycleOwner.lifecycle.removeObserver(observer)
                }
            }

            val blockScreenshots = uiState.shouldBlockScreenshots
            LaunchedEffect(blockScreenshots) {
                if (blockScreenshots) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
            }

            MaterialTheme(colorScheme = darkColorScheme()) {
                LanClipScreen(
                    uiState = uiState,
                    hasCameraPermission = hasCameraPermission,
                    permissionDenied = permissionDenied,
                    hasAudioPermission = hasAudioPermission,
                    audioPermissionDenied = audioPermissionDenied,
                    onOpenCamera = launchCapture,
                    onOpenQrScan = launchQrScan,
                    onCloseCamera = { viewModel.closeCamera() },
                    onCameraError = { msg -> viewModel.closeCamera(msg) },
                    onCameraInteraction = viewModel::onCameraInteraction,
                    onToggleFlash = viewModel::toggleFlash,
                    onCapture = viewModel::captureAndSend,
                    onToggleCameraEnabled = viewModel::setCameraEnabled,
                    onToggleAudioEnabled = viewModel::setAudioEnabled,
                    onToggleCropCamera = viewModel::setCropAfterCameraCapture,
                    onToggleCropGallery = viewModel::setCropAfterGalleryShare,
                    onToggleHideFromScreenshots = viewModel::setHideFromScreenshots,
                    onStartRecording = launchStartRecording,
                    onStopRecording = viewModel::stopAudioRecording,
                    onDiscardRecording = viewModel::discardAudioRecording,
                    onSelectBrushColor = viewModel::setLastBrushColor,
                    onConfirmCrop = viewModel::confirmCrop,
                    onCancelCrop = viewModel::cancelCrop,
                    onQrDecoded = viewModel::onQrDecoded,
                    onQrInvalid = viewModel::onQrInvalid,
                    onRefreshStatus = viewModel::refreshConnectionStatus,
                    onUnpair = viewModel::unpairDevice,
                    onOpenAppSettings = openAppSettings,
                    onRetryUnsentPhotos = viewModel::retryUnsentPhotos,
                    onDiscardUnsentPhotos = viewModel::discardUnsentPhotos,
                    onReplaceWithShare = viewModel::replaceWithWaitingShare,
                    onKeepEditing = viewModel::keepEditing,
                    captureExecutor = viewModel.captureExecutor,
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!isUnlockReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            ContextCompat.registerReceiver(
                this,
                screenLockReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            isUnlockReceiverRegistered = true
        }
    }

    override fun onResume() {
        super.onResume()
        if (isDeviceLocked()) {
            wasScreenOffOrLocked = true
            viewModel.onDeviceLocked()
            return
        }
        if (!hasCompletedInitialResume) {
            triggerReconnect(forceReconnect = false)
        } else if (wasStopped || wasScreenOffOrLocked) {
            triggerReconnect(forceReconnect = true)
        } else {
            viewModel.refreshConnectionStatus()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            if (isDeviceLocked()) {
                wasScreenOffOrLocked = true
                viewModel.onDeviceLocked()
            }
        } else if (wasScreenOffOrLocked && !isDeviceLocked()) {
            triggerReconnect(forceReconnect = true)
        }
    }

    override fun onStop() {
        super.onStop()
        wasStopped = true
        if (isDeviceLocked()) {
            wasScreenOffOrLocked = true
        }
        if (isUnlockReceiverRegistered) {
            unregisterReceiver(screenLockReceiver)
            isUnlockReceiverRegistered = false
        }
        viewModel.onStop()
    }

    private fun isDeviceLocked(): Boolean {
        val keyguardLocked = keyguardManager?.isKeyguardLocked == true
        val screenOff = powerManager?.isInteractive == false
        return keyguardLocked || screenOff
    }

    private fun triggerReconnect(forceReconnect: Boolean) {
        val now = SystemClock.elapsedRealtime()
        // A lock since the last check cleared the status, so that check no longer counts.
        if (!wasScreenOffOrLocked && now - lastReconnectTriggerMs < RECONNECT_DEDUPE_WINDOW_MS) {
            wasStopped = false
            hasCompletedInitialResume = true
            return
        }
        lastReconnectTriggerMs = now
        wasStopped = false
        wasScreenOffOrLocked = false
        hasCompletedInitialResume = true
        viewModel.onAppOpenedOrUnlocked(forceReconnect = forceReconnect)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        dispatchIncomingShareIntent(intent)
    }

    private fun dispatchIncomingShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val mime = intent.type
        if (mime != null && !mime.startsWith("image/", ignoreCase = true)) {
            intent.action = null
            return
        }
        val streamUri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
        intent.action = null
        if (streamUri != null) {
            viewModel.handleSharedImage(streamUri.toString())
        }
    }
}

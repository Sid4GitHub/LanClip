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
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.DisposableEffect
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
        dispatchIncomingShareIntent(intent)

        setContent {
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            var hasCameraPermission by remember {
                mutableStateOf(
                    ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED
                )
            }
            var pendingCameraModeName by rememberSaveable { mutableStateOf<String?>(null) }
            var permissionDenied by remember { mutableStateOf(false) }

            val permissionLauncher = rememberLauncherForActivityResult(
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
                            CameraMode.CAPTURE -> viewModel.openCamera()
                            CameraMode.QR_SCAN -> viewModel.openQrScanner()
                            CameraMode.OFF, null -> Unit
                        }
                    }
                },
            )

            val launchWithCameraPermission = { targetMode: CameraMode ->
                if (targetMode == CameraMode.CAPTURE && uiState.status !is ConnectionStatus.Connected) {
                    viewModel.openCamera()
                } else if (hasCameraPermission) {
                    when (targetMode) {
                        CameraMode.CAPTURE -> viewModel.openCamera()
                        CameraMode.QR_SCAN -> viewModel.openQrScanner()
                        CameraMode.OFF -> viewModel.closeCamera()
                    }
                } else {
                    pendingCameraModeName = targetMode.name
                    permissionLauncher.launch(Manifest.permission.CAMERA)
                }
            }

            val lifecycleOwner = LocalLifecycleOwner.current
            DisposableEffect(lifecycleOwner) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME) {
                        val granted = ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.CAMERA,
                        ) == PackageManager.PERMISSION_GRANTED
                        hasCameraPermission = granted
                        if (granted) {
                            permissionDenied = false
                        }
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose {
                    lifecycleOwner.lifecycle.removeObserver(observer)
                }
            }

            MaterialTheme(colorScheme = darkColorScheme()) {
                LanClipScreen(
                    uiState = uiState,
                    hasCameraPermission = hasCameraPermission,
                    permissionDenied = permissionDenied,
                    onOpenCamera = { launchWithCameraPermission(CameraMode.CAPTURE) },
                    onOpenQrScan = { launchWithCameraPermission(CameraMode.QR_SCAN) },
                    onCloseCamera = { viewModel.closeCamera() },
                    onCameraError = { msg -> viewModel.closeCamera(msg) },
                    onCameraInteraction = viewModel::onCameraInteraction,
                    onToggleFlash = viewModel::toggleFlash,
                    onCapture = viewModel::captureAndSend,
                    onToggleCropCamera = viewModel::setCropAfterCameraCapture,
                    onToggleCropGallery = viewModel::setCropAfterGalleryShare,
                    onConfirmCrop = viewModel::confirmCrop,
                    onCancelCrop = viewModel::cancelCrop,
                    onQrDecoded = viewModel::onQrDecoded,
                    onQrInvalid = viewModel::onQrInvalid,
                    onRefreshStatus = viewModel::refreshConnectionStatus,
                    onUnpair = viewModel::unpairDevice,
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
                ContextCompat.RECEIVER_EXPORTED,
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
        if (now - lastReconnectTriggerMs < RECONNECT_DEDUPE_WINDOW_MS) {
            wasStopped = false
            wasScreenOffOrLocked = false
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
            viewModel.handleSharedImage(streamUri)
        }
    }
}

package com.lanclip.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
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
import com.lanclip.app.ui.LanClipScreen
import com.lanclip.app.ui.LanClipViewModel

class MainActivity : ComponentActivity() {
    private val viewModel: LanClipViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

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
                if (hasCameraPermission) {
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
                    when (event) {
                        Lifecycle.Event.ON_RESUME -> {
                            val granted = ContextCompat.checkSelfPermission(
                                this@MainActivity,
                                Manifest.permission.CAMERA,
                            ) == PackageManager.PERMISSION_GRANTED
                            hasCameraPermission = granted
                            if (granted) {
                                permissionDenied = false
                            }
                            viewModel.onResume()
                        }
                        Lifecycle.Event.ON_STOP -> viewModel.onStop()
                        else -> Unit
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

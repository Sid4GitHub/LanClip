package com.lanclip.app.ui

import android.os.Looper
import android.util.Size
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.core.ZoomState
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.lanclip.app.camera.CameraXImagePayloadProvider
import com.lanclip.app.camera.ImagePayloadProvider
import com.lanclip.app.camera.MAX_CAPTURE_QUEUE_SIZE
import com.lanclip.app.qr.QrPairingAnalyzer
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine

@Composable
fun LanClipScreen(
    uiState: LanClipUiState,
    hasCameraPermission: Boolean,
    permissionDenied: Boolean,
    hasAudioPermission: Boolean = false,
    audioPermissionDenied: Boolean = false,
    onOpenCamera: () -> Unit,
    onOpenQrScan: () -> Unit,
    onCloseCamera: () -> Unit,
    onCameraError: (String) -> Unit = { _ -> onCloseCamera() },
    onCameraInteraction: () -> Unit,
    onToggleFlash: () -> Unit,
    onCapture: (ImagePayloadProvider?) -> Unit,
    onToggleCameraEnabled: (Boolean) -> Unit = {},
    onToggleAudioEnabled: (Boolean) -> Unit = {},
    onToggleCropCamera: (Boolean) -> Unit,
    onToggleCropGallery: (Boolean) -> Unit,
    onToggleHideFromScreenshots: (Boolean) -> Unit,
    onStartRecording: () -> Unit = {},
    onStopRecording: () -> Unit = {},
    onDiscardRecording: () -> Unit = {},
    onSelectBrushColor: (Int, Boolean, List<Int>) -> Unit = { _, _, _ -> },
    onConfirmCrop: () -> Unit,
    onCancelCrop: () -> Unit,
    onQrDecoded: (com.lanclip.app.crypto.PairingQrData) -> Unit,
    onQrInvalid: (String) -> Unit,
    onRefreshStatus: () -> Unit,
    onUnpair: () -> Unit,
    onOpenAppSettings: () -> Unit = {},
    onRetryUnsentPhotos: () -> Unit = {},
    onDiscardUnsentPhotos: () -> Unit = {},
    onReplaceWithShare: () -> Unit = {},
    onKeepEditing: () -> Unit = {},
    captureExecutor: Executor = remember { Dispatchers.IO.asExecutor() },
) {
    val haptics = LocalHapticFeedback.current

    LaunchedEffect(uiState.pairedSuccessTick, uiState.captureSuccessTick) {
        if (uiState.pairedSuccessTick > 0L || uiState.captureSuccessTick > 0L) {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        }
    }

    var confirmUnpair by remember { mutableStateOf(false) }
    if (confirmUnpair) {
        UnpairDialog(
            hasUnsentItems = uiState.hasUnsentItems,
            onConfirm = {
                confirmUnpair = false
                onUnpair()
            },
            onDismiss = { confirmUnpair = false },
        )
    }

    val pendingCrop = uiState.pendingCrop
    if (pendingCrop != null && uiState.askToReplaceItem) {
        ReplaceItemDialog(
            canReplace = !uiState.isCapturing,
            onReplace = onReplaceWithShare,
            onKeepEditing = onKeepEditing,
        )
    }
    // The scanner goes on top of an open item, so the user can pair again without losing it.
    val showScanner = uiState.cameraMode == CameraMode.QR_SCAN && hasCameraPermission
    val isCaptureBlockedByDisconnect =
        uiState.cameraMode == CameraMode.CAPTURE && uiState.status !is ConnectionStatus.Connected
    if (pendingCrop != null && !showScanner) {
        CropImageScreen(
            pendingCrop = pendingCrop,
            audioEnabled = uiState.audioEnabled,
            cropEnabled = when (pendingCrop.source) {
                CropSource.CAMERA -> uiState.cropAfterCameraCapture
                CropSource.GALLERY_SHARE -> uiState.cropAfterGalleryShare
                CropSource.AUDIO_ONLY -> false
            },
            hostAudioEnabled = uiState.hostAudioEnabled,
            hostAudioWriteEnabled = uiState.hostAudioWriteEnabled,
            isRecordingAudio = uiState.isRecordingAudio,
            audioDurationMs = if (uiState.isRecordingAudio) {
                uiState.audioDurationMs
            } else {
                pendingCrop.voiceNote?.durationMs ?: 0L
            },
            audioAmplitude = uiState.audioAmplitude,
            recordedAudioBytes = uiState.recordedAudioBytes,
            isSending = uiState.isCapturing,
            status = uiState.status,
            micPermissionDenied = audioPermissionDenied && !hasAudioPermission,
            cameraPermissionDenied = permissionDenied && !hasCameraPermission,
            feedbackMessage = uiState.feedbackMessage,
            onStartRecording = onStartRecording,
            onStopRecording = onStopRecording,
            onDiscardRecording = onDiscardRecording,
            brushColorArgb = uiState.lastBrushColorArgb,
            isPaperColorActive = uiState.lastBrushColorIsPaper,
            customColorsArgb = uiState.customBrushColorsArgb,
            onSelectBrushColor = onSelectBrushColor,
            onConfirmCrop = onConfirmCrop,
            onCancelCrop = onCancelCrop,
            onOpenQrScan = onOpenQrScan,
            onOpenAppSettings = onOpenAppSettings,
        )
    } else if (uiState.cameraMode == CameraMode.OFF || isCaptureBlockedByDisconnect || !hasCameraPermission) {
        StandbyHomeContent(
            uiState = uiState,
            hasCameraPermission = hasCameraPermission,
            permissionDenied = permissionDenied,
            hasAudioPermission = hasAudioPermission,
            audioPermissionDenied = audioPermissionDenied,
            onOpenCamera = onOpenCamera,
            onOpenQrScan = onOpenQrScan,
            onToggleCameraEnabled = onToggleCameraEnabled,
            onToggleAudioEnabled = onToggleAudioEnabled,
            onToggleCropCamera = onToggleCropCamera,
            onToggleCropGallery = onToggleCropGallery,
            onToggleHideFromScreenshots = onToggleHideFromScreenshots,
            onRefreshStatus = onRefreshStatus,
            onUnpair = { confirmUnpair = true },
            onOpenAppSettings = onOpenAppSettings,
            onRetryUnsentPhotos = onRetryUnsentPhotos,
            onDiscardUnsentPhotos = onDiscardUnsentPhotos,
        )
    } else {
        ActiveCameraContent(
            uiState = uiState,
            captureExecutor = captureExecutor,
            onOpenQrScan = onOpenQrScan,
            onOpenCamera = onOpenCamera,
            onCloseCamera = onCloseCamera,
            onCameraError = onCameraError,
            onCameraInteraction = onCameraInteraction,
            onToggleFlash = onToggleFlash,
            onCapture = onCapture,
            onQrDecoded = onQrDecoded,
            onQrInvalid = onQrInvalid,
            onUnpair = { confirmUnpair = true },
            onRetryUnsentPhotos = onRetryUnsentPhotos,
            onDiscardUnsentPhotos = onDiscardUnsentPhotos,
        )
    }
}

@Composable
private fun UnpairDialog(hasUnsentItems: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Unpair from your PC?") },
        text = {
            Text(
                if (hasUnsentItems) {
                    "You will need to scan a new QR code to connect again. Items that were not sent yet will be deleted."
                } else {
                    "You will need to scan a new QR code to connect again."
                },
            )
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Unpair") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ReplaceItemDialog(canReplace: Boolean, onReplace: () -> Unit, onKeepEditing: () -> Unit) {
    AlertDialog(
        onDismissRequest = onKeepEditing,
        title = { Text("Open the shared image?") },
        text = {
            Text(
                "Replace deletes the item you are editing. If you keep editing, the shared image opens " +
                    "when you are done.",
            )
        },
        confirmButton = {
            TextButton(onClick = onReplace, enabled = canReplace) { Text("Replace") }
        },
        dismissButton = { TextButton(onClick = onKeepEditing) { Text("Keep editing") } },
    )
}

/** Photos that wait for the user after a failed send. Shown on the home and camera screens. */
@Composable
internal fun UnsentPhotosBanner(
    count: Int,
    canRetry: Boolean,
    onRetry: () -> Unit,
    onDiscard: () -> Unit,
) {
    Surface(
        color = Color(0xE6451A03),
        shape = RoundedCornerShape(20.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (count == 1) "1 photo not sent" else "$count photos not sent",
                color = Color(0xFFFDE68A),
                style = MaterialTheme.typography.labelLarge,
            )
            TextButton(onClick = onRetry, enabled = canRetry) { Text("Retry") }
            TextButton(onClick = onDiscard) { Text("Discard") }
        }
    }
}

@Composable
private fun StandbyHomeContent(
    uiState: LanClipUiState,
    hasCameraPermission: Boolean,
    permissionDenied: Boolean,
    hasAudioPermission: Boolean,
    audioPermissionDenied: Boolean,
    onOpenCamera: () -> Unit,
    onOpenQrScan: () -> Unit,
    onToggleCameraEnabled: (Boolean) -> Unit,
    onToggleAudioEnabled: (Boolean) -> Unit,
    onToggleCropCamera: (Boolean) -> Unit,
    onToggleCropGallery: (Boolean) -> Unit,
    onToggleHideFromScreenshots: (Boolean) -> Unit,
    onRefreshStatus: () -> Unit,
    onUnpair: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onRetryUnsentPhotos: () -> Unit,
    onDiscardUnsentPhotos: () -> Unit,
) {
    val status = uiState.status
    val isConnected = status is ConnectionStatus.Connected
    // Scanning again would not help here: a PC that is still paired refuses a new pairing.
    val keepsPairing = status is ConnectionStatus.Checking || status is ConnectionStatus.Unreachable ||
        status is ConnectionStatus.HostProblem
    val showUnpair = status !is ConnectionStatus.Unpaired && status !is ConnectionStatus.Checking
    var showSettingsSheet by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF090D16))
            .safeDrawingPadding()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        // Top bar: Connection status pill + refresh/unpair
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatusPill(
                status = status,
                modifier = Modifier.weight(1f, fill = false),
            )

            Spacer(modifier = Modifier.width(8.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (status !is ConnectionStatus.Unpaired && status !is ConnectionStatus.Pairing) {
                    FilledTonalIconButton(
                        onClick = onRefreshStatus,
                        enabled = !uiState.isRefreshing,
                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = Color(0xFF1E293B),
                            contentColor = Color.White,
                        ),
                    ) {
                        if (uiState.isRefreshing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = Color(0xFF2DD4BF),
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "Refresh connection",
                            )
                        }
                    }
                }

                if (showUnpair) {
                    FilledTonalIconButton(
                        onClick = onUnpair,
                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = Color(0xFF1E293B),
                            contentColor = Color(0xFFF87171),
                        ),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.LinkOff,
                            contentDescription = "Unpair and wipe keys",
                        )
                    }
                }

                FilledTonalIconButton(
                    onClick = { showSettingsSheet = true },
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = Color(0xFF1E293B),
                        contentColor = Color.White,
                    ),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Settings,
                        contentDescription = "Settings",
                    )
                }
            }
        }

        // Center standby status card
        Surface(
            color = Color(0xFF111827),
            shape = RoundedCornerShape(28.dp),
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(28.dp)),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val (badgeBg, badgeTint, icon) = when (status) {
                    is ConnectionStatus.Connected -> Triple(
                        Color(0xFF134E4A),
                        Color(0xFF2DD4BF),
                        if (!uiState.cameraEnabled && uiState.audioEnabled) {
                            Icons.Rounded.Mic
                        } else {
                            Icons.Rounded.PhotoCamera
                        },
                    )
                    is ConnectionStatus.Unreachable,
                    is ConnectionStatus.HostProblem,
                    is ConnectionStatus.SessionExpired -> Triple(
                        Color(0xFF451A03),
                        Color(0xFFFBBF24),
                        Icons.Rounded.WarningAmber,
                    )
                    else -> Triple(
                        Color(0xFF0C4A6E),
                        Color(0xFF38BDF8),
                        Icons.Rounded.QrCodeScanner,
                    )
                }

                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(badgeBg),
                    contentAlignment = Alignment.Center,
                ) {
                    if (status is ConnectionStatus.Checking || status is ConnectionStatus.Pairing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(32.dp),
                            color = badgeTint,
                            strokeWidth = 3.dp,
                        )
                    } else {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = badgeTint,
                            modifier = Modifier.size(34.dp),
                        )
                    }
                }

                Spacer(modifier = Modifier.height(18.dp))

                val headline = when (status) {
                    is ConnectionStatus.Connected -> "Ready to Capture"
                    is ConnectionStatus.SessionExpired -> "Could Not Verify PC"
                    is ConnectionStatus.Unreachable -> if (status.reason == "DISABLED") {
                        "Host Disabled on PC"
                    } else {
                        "PC Unreachable"
                    }
                    is ConnectionStatus.HostProblem -> "PC Reported a Problem"
                    is ConnectionStatus.Pairing -> "Pairing with ${status.host}..."
                    ConnectionStatus.Checking -> "Checking Connection..."
                    ConnectionStatus.Unpaired -> "Pair with Windows PC"
                }

                Text(
                    text = headline,
                    style = MaterialTheme.typography.headlineSmall,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                )

                Spacer(modifier = Modifier.height(8.dp))

                val subtitle = when (status) {
                    is ConnectionStatus.Connected -> {
                        val modeLabel = if (status.hostMode == "auto_paste") {
                            "Copy & Auto-Paste"
                        } else {
                            "Copy Only"
                        }
                        val sizeLabel = uiState.maxImageKb?.let { "$it KB" } ?: "Original"
                        val pcAudioLabel = when {
                            !uiState.hostAudioEnabled -> "Off"
                            uiState.hostAudioWriteEnabled -> "On + Write"
                            else -> "On (Audio-only)"
                        }
                        val activeModes = when {
                            uiState.cameraEnabled && uiState.audioEnabled -> "Camera + Audio"
                            uiState.audioEnabled -> "Audio only"
                            else -> "Camera only"
                        }
                        "PC: $modeLabel • Max: $sizeLabel\nPC Audio: $pcAudioLabel • Mode: $activeModes"
                    }
                    is ConnectionStatus.SessionExpired -> {
                        "An answer came back, but not provably from ${status.host}. Retry, or scan the QR code if you unpaired it."
                    }
                    is ConnectionStatus.Unreachable -> if (status.reason == "DISABLED") {
                        "Select Copy Only or Copy & Auto-Paste from the Windows tray menu, then retry."
                    } else {
                        "Could not reach ${status.host} (${status.reason}). Your pairing is saved. " +
                            "Check that both devices are on the same Wi-Fi, then tap Reconnect."
                    }
                    is ConnectionStatus.HostProblem -> "${status.kind.message}."
                    is ConnectionStatus.Pairing -> {
                        "Verifying post-quantum keys over local Wi-Fi..."
                    }
                    ConnectionStatus.Checking -> {
                        "Pinging paired PC over private Wi-Fi..."
                    }
                    ConnectionStatus.Unpaired -> {
                        "Click Show Pairing QR in the LanClip Windows tray menu, then tap Scan Pairing QR."
                    }
                }

                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFF94A3B8),
                    textAlign = TextAlign.Center,
                )

                if (uiState.lastCaptureSummary != null) {
                    Spacer(modifier = Modifier.height(16.dp))
                    Surface(
                        color = Color(0xFF0F2922),
                        shape = RoundedCornerShape(16.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = Color(0xFF22C55E),
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = uiState.lastCaptureSummary,
                                color = Color(0xFFD1FAE5),
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }
                }

                if ((permissionDenied && !hasCameraPermission) || (audioPermissionDenied && !hasAudioPermission)) {
                    Spacer(modifier = Modifier.height(14.dp))
                    Surface(
                        color = Color(0xFF451A03),
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        val permText = when {
                            permissionDenied && !hasCameraPermission && audioPermissionDenied && !hasAudioPermission ->
                                "Camera and microphone permissions are required for the selected modes."
                            audioPermissionDenied && !hasAudioPermission ->
                                "Microphone permission is required to record voice notes."
                            else ->
                                "Camera permission is required to scan QR codes and snap photos."
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = permText,
                                color = Color(0xFFFDE68A),
                                style = MaterialTheme.typography.bodySmall,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 10.dp),
                            )
                            TextButton(onClick = onOpenAppSettings) { Text("Open Settings") }
                        }
                    }
                }
            }
        }

        // Bottom thumb-zone dock + crop options
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (uiState.isProcessingSharedImage) {
                Surface(
                    color = Color(0xFF0F172A),
                    shape = RoundedCornerShape(20.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = Color(0xFF2DD4BF),
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = "Sending shared image...",
                            color = Color.White,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(10.dp))
            } else {
                if (uiState.isQueuePaused) {
                    UnsentPhotosBanner(
                        count = uiState.totalPendingCaptures,
                        canRetry = uiState.canRetryUnsentPhotos,
                        onRetry = onRetryUnsentPhotos,
                        onDiscard = onDiscardUnsentPhotos,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                } else if (uiState.totalPendingCaptures > 0) {
                    QueueProgressPill(pendingCount = uiState.totalPendingCaptures)
                    Spacer(modifier = Modifier.height(8.dp))
                }
                FeedbackBanner(message = uiState.feedbackMessage)
                if (uiState.feedbackMessage != null) {
                    Spacer(modifier = Modifier.height(10.dp))
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            if (isConnected) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        onClick = onOpenCamera,
                        enabled = !uiState.isOpeningCamera,
                        shape = RoundedCornerShape(28.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF14B8A6),
                            contentColor = Color(0xFF042F2E),
                            disabledContainerColor = Color(0xFF0D9488),
                            disabledContentColor = Color(0xFF042F2E),
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(58.dp),
                    ) {
                        if (uiState.isOpeningCamera) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.5.dp,
                                color = Color(0xFF042F2E),
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = "Checking PC...",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                        } else {
                            when {
                                uiState.cameraEnabled && uiState.audioEnabled -> {
                                    Icon(
                                        imageVector = Icons.Rounded.PhotoCamera,
                                        contentDescription = null,
                                        modifier = Modifier.size(20.dp),
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Icon(
                                        imageVector = Icons.Rounded.Mic,
                                        contentDescription = null,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                                uiState.audioEnabled -> Icon(
                                    imageVector = Icons.Rounded.Mic,
                                    contentDescription = null,
                                    modifier = Modifier.size(22.dp),
                                )
                                else -> Icon(
                                    imageVector = Icons.Rounded.PhotoCamera,
                                    contentDescription = null,
                                    modifier = Modifier.size(22.dp),
                                )
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = "Capture",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }

                    ScanQrIconButton(onClick = onOpenQrScan)
                }
            } else if (keepsPairing) {
                val isBusy = status is ConnectionStatus.Checking || uiState.isRefreshing
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        onClick = onRefreshStatus,
                        enabled = !isBusy,
                        shape = RoundedCornerShape(28.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF14B8A6),
                            contentColor = Color(0xFF042F2E),
                            disabledContainerColor = Color(0xFF0D9488),
                            disabledContentColor = Color(0xFF042F2E),
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(58.dp),
                    ) {
                        if (isBusy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.5.dp,
                                color = Color(0xFF042F2E),
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = if (isBusy) "Reconnecting..." else "Reconnect",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }

                    ScanQrIconButton(onClick = onOpenQrScan)
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        onClick = onOpenQrScan,
                        enabled = status !is ConnectionStatus.Pairing,
                        shape = RoundedCornerShape(28.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF14B8A6),
                            contentColor = Color(0xFF042F2E),
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(58.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.QrCodeScanner,
                            contentDescription = null,
                            modifier = Modifier.size(22.dp),
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = if (status is ConnectionStatus.SessionExpired) {
                                "Scan QR to Re-pair"
                            } else {
                                "Scan Pairing QR"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }

                    if (status is ConnectionStatus.SessionExpired) {
                        FilledTonalButton(
                            onClick = onRefreshStatus,
                            enabled = !uiState.isRefreshing,
                            shape = RoundedCornerShape(28.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = Color(0xFF1E293B),
                                contentColor = Color.White,
                            ),
                            modifier = Modifier.height(58.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "Retry connection",
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
        }
    }

    if (showSettingsSheet) {
        LanClipSettingsSheet(
            cameraEnabled = uiState.cameraEnabled,
            audioEnabled = uiState.audioEnabled,
            cropAfterCameraCapture = uiState.cropAfterCameraCapture,
            cropAfterGalleryShare = uiState.cropAfterGalleryShare,
            hideFromScreenshots = uiState.hideFromScreenshots,
            onToggleCameraEnabled = onToggleCameraEnabled,
            onToggleAudioEnabled = onToggleAudioEnabled,
            onToggleCropCamera = onToggleCropCamera,
            onToggleCropGallery = onToggleCropGallery,
            onToggleHideFromScreenshots = onToggleHideFromScreenshots,
            onDismiss = { showSettingsSheet = false },
        )
    }
}

@Composable
private fun ScanQrIconButton(onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick,
        shape = RoundedCornerShape(28.dp),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = Color(0xFF1E293B),
            contentColor = Color.White,
        ),
        modifier = Modifier.height(58.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.QrCodeScanner,
            contentDescription = "Scan pairing QR",
            modifier = Modifier.size(22.dp),
        )
    }
}

@Composable
private fun ActiveCameraContent(
    uiState: LanClipUiState,
    captureExecutor: Executor,
    onOpenQrScan: () -> Unit,
    onOpenCamera: () -> Unit,
    onCloseCamera: () -> Unit,
    onCameraError: (String) -> Unit,
    onCameraInteraction: () -> Unit,
    onToggleFlash: () -> Unit,
    onCapture: (ImagePayloadProvider?) -> Unit,
    onQrDecoded: (com.lanclip.app.crypto.PairingQrData) -> Unit,
    onQrInvalid: (String) -> Unit,
    onUnpair: () -> Unit,
    onRetryUnsentPhotos: () -> Unit,
    onDiscardUnsentPhotos: () -> Unit,
) {
    BackHandler(enabled = true) {
        onCloseCamera()
    }

    val haptics = LocalHapticFeedback.current
    val isScanningQr = uiState.cameraMode == CameraMode.QR_SCAN
    val shutterFlashAlpha = remember { Animatable(0f) }
    val shutterBounceScale = remember { Animatable(1f) }
    LaunchedEffect(uiState.shutterFlashTick) {
        if (uiState.shutterFlashTick > 0L) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            shutterBounceScale.snapTo(0.90f)
            shutterBounceScale.animateTo(1f, animationSpec = tween(durationMillis = 120))
            shutterFlashAlpha.snapTo(0.65f)
            shutterFlashAlpha.animateTo(0f, animationSpec = tween(durationMillis = 180))
        }
    }

    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val analysisExecutor = remember { newNamedQrAnalysisExecutor() }
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }
    var cameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var imageCapture by remember { mutableStateOf<ImageCapture?>(null) }
    var payloadProvider by remember { mutableStateOf<ImagePayloadProvider?>(null) }
    var focusTapPoint by remember { mutableStateOf<Offset?>(null) }
    var zoomRatio by remember { mutableFloatStateOf(1.0f) }
    val currentOnCameraInteraction by rememberUpdatedState(onCameraInteraction)
    val currentOnCameraError by rememberUpdatedState(onCameraError)
    val canResetZoom = abs(zoomRatio - 1.0f) >= 0.05f

    val isDisposed = remember { AtomicBoolean(false) }

    val qrAnalyzer = remember {
        QrPairingAnalyzer(
            callbackExecutor = ContextCompat.getMainExecutor(context),
            onQrDecoded = onQrDecoded,
            onQrInvalid = onQrInvalid,
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            isDisposed.set(true)
            cameraProvider?.unbindAll()
            cameraProvider = null
            camera = null
            imageCapture = null
            payloadProvider = null
            qrAnalyzer.close()
            analysisExecutor.shutdown()
        }
    }

    val activeCameraMode = if (
        uiState.cameraMode == CameraMode.CAPTURE &&
        uiState.status !is ConnectionStatus.Connected
    ) {
        CameraMode.OFF
    } else {
        uiState.cameraMode
    }

    LaunchedEffect(activeCameraMode, lifecycleOwner) {
        var provider: ProcessCameraProvider? = null
        try {
            provider = ProcessCameraProvider.awaitInstance(context)
            if (isDisposed.get() || analysisExecutor.isShutdown) {
                provider.unbindAll()
                return@LaunchedEffect
            }

            cameraProvider = provider
            provider.unbindAll()
            camera = null
            imageCapture = null
            payloadProvider = null

            if (activeCameraMode == CameraMode.QR_SCAN) {
                qrAnalyzer.reset()
                // Dense Version 31-32 pairing QR (~145x145 modules) requires >=1080p frames;
                // CameraX ImageAnalysis otherwise defaults to 640x480.
                val qrResolutionSelector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(1440, 1080),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                        ),
                    )
                    .build()

                val qrPreview = Preview.Builder()
                    .setResolutionSelector(qrResolutionSelector)
                    .build()
                    .also { it.surfaceProvider = previewView.surfaceProvider }

                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(qrResolutionSelector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also { it.setAnalyzer(analysisExecutor, qrAnalyzer) }

                val boundCamera = provider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    qrPreview,
                    analysis,
                )
                camera = boundCamera

                val centerPoint = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(0.5f, 0.5f)
                val afAction = FocusMeteringAction.Builder(centerPoint, FocusMeteringAction.FLAG_AF)
                    .setAutoCancelDuration(3, TimeUnit.SECONDS)
                    .build()
                boundCamera.cameraControl.startFocusAndMetering(afAction)
            } else if (activeCameraMode == CameraMode.CAPTURE) {
                val captureResolutionSelector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .build()

                val preview = Preview.Builder()
                    .setResolutionSelector(captureResolutionSelector)
                    .build()
                    .also { it.surfaceProvider = previewView.surfaceProvider }

                val capture = ImageCapture.Builder()
                    .setResolutionSelector(captureResolutionSelector)
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setFlashMode(
                        if (uiState.flashEnabled) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF,
                    )
                    .build()

                val viewPort = previewView.awaitValidViewPort(requireThreeByFour = true)
                if (isDisposed.get()) {
                    provider.unbindAll()
                    return@LaunchedEffect
                }
                imageCapture = capture
                payloadProvider = CameraXImagePayloadProvider(capture, captureExecutor)
                val group = UseCaseGroup.Builder()
                    .setViewPort(viewPort)
                    .addUseCase(preview)
                    .addUseCase(capture)
                    .build()
                camera = provider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    group,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            runCatching { provider?.unbindAll() }
            camera = null
            imageCapture = null
            payloadProvider = null
            if (!isDisposed.get()) {
                currentOnCameraError("Camera unavailable — close other camera apps and retry")
            }
        }
    }

    LaunchedEffect(uiState.flashEnabled, imageCapture) {
        imageCapture?.flashMode =
            if (uiState.flashEnabled) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
    }

    DisposableEffect(camera, lifecycleOwner) {
        val activeCamera = camera
        if (activeCamera == null) {
            zoomRatio = 1.0f
            return@DisposableEffect onDispose {}
        }
        zoomRatio = activeCamera.cameraInfo.zoomState.value?.zoomRatio ?: 1.0f
        val observer = Observer<ZoomState> { state ->
            zoomRatio = state.zoomRatio
        }
        activeCamera.cameraInfo.zoomState.observe(lifecycleOwner, observer)
        onDispose {
            activeCamera.cameraInfo.zoomState.removeObserver(observer)
        }
    }

    LaunchedEffect(focusTapPoint) {
        if (focusTapPoint != null) {
            delay(850.milliseconds)
            focusTapPoint = null
        }
    }

    val resetZoom: () -> Unit = {
        currentOnCameraInteraction()
        val state = camera?.cameraInfo?.zoomState?.value
        val resetRatio = if (state != null) {
            1.0f.coerceIn(state.minZoomRatio, maxOf(state.minZoomRatio, state.maxZoomRatio))
        } else {
            1.0f
        }
        camera?.cameraControl?.setZoomRatio(resetRatio)
    }

    if (isScanningQr) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
        ) {
            CameraPreviewSurface(
                previewView = previewView,
                camera = camera,
                focusTapPoint = focusTapPoint,
                shutterFlashAlpha = shutterFlashAlpha.value,
                onCameraInteraction = currentOnCameraInteraction,
                onFocusPointChange = { focusTapPoint = it },
                modifier = Modifier.fillMaxSize(),
            )

            // QR Reticle Overlay
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Canvas(modifier = Modifier.size(280.dp)) {
                        drawRect(
                            color = Color(0xFF2DD4BF),
                            style = Stroke(width = 4.dp.toPx()),
                        )
                    }
                    Spacer(modifier = Modifier.height(16.dp))
                    Surface(
                        color = Color(0xCC0F172A),
                        shape = RoundedCornerShape(16.dp),
                    ) {
                        Text(
                            text = "Fill box with LanClip QR • Tap to focus",
                            color = Color.White,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                CameraTopBar(
                    uiState = uiState,
                    isScanningQr = true,
                    onCloseCamera = onCloseCamera,
                    onOpenQrScan = onOpenQrScan,
                    onOpenCamera = onOpenCamera,
                    onUnpair = onUnpair,
                )

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    FeedbackBanner(message = uiState.feedbackMessage)
                    if (uiState.feedbackMessage != null) {
                        Spacer(modifier = Modifier.height(10.dp))
                    }
                    ZoomPill(
                        zoomRatio = zoomRatio,
                        canReset = canResetZoom && camera != null,
                        onResetZoom = resetZoom,
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                    FilledTonalButton(
                        onClick = onCloseCamera,
                        shape = RoundedCornerShape(26.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = Color(0xCC0F172A),
                            contentColor = Color.White,
                        ),
                        modifier = Modifier.height(50.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = "Close Camera")
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                }
            }
        }
    } else {
        // Samsung Camera 3:4 WYSIWYG layout: top HUD and bottom dock frame an exact 3:4 viewfinder
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .safeDrawingPadding()
                .padding(vertical = 10.dp),
            verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CameraTopBar(
                uiState = uiState,
                isScanningQr = false,
                onCloseCamera = onCloseCamera,
                onOpenQrScan = onOpenQrScan,
                onOpenCamera = onOpenCamera,
                onUnpair = onUnpair,
                modifier = Modifier.padding(horizontal = 16.dp),
            )

            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                val (frameW, frameH) = computeThreeByFourFramePx(
                    maxWidthPx = constraints.maxWidth,
                    maxHeightPx = constraints.maxHeight,
                )
                val density = LocalDensity.current
                Box(
                    modifier = Modifier
                        .size(
                            width = with(density) { frameW.toDp() },
                            height = with(density) { frameH.toDp() },
                        )
                        .clip(RoundedCornerShape(12.dp)),
                ) {
                    CameraPreviewSurface(
                        previewView = previewView,
                        camera = camera,
                        focusTapPoint = focusTapPoint,
                        shutterFlashAlpha = shutterFlashAlpha.value,
                        onCameraInteraction = currentOnCameraInteraction,
                        onFocusPointChange = { focusTapPoint = it },
                        modifier = Modifier.fillMaxSize(),
                    )

                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        FeedbackBanner(message = uiState.feedbackMessage)
                        if (uiState.feedbackMessage != null) {
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                        if (uiState.isQueuePaused) {
                            UnsentPhotosBanner(
                                count = uiState.totalPendingCaptures,
                                canRetry = uiState.canRetryUnsentPhotos,
                                onRetry = onRetryUnsentPhotos,
                                onDiscard = onDiscardUnsentPhotos,
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                        } else if (uiState.totalPendingCaptures > 0) {
                            QueueProgressPill(pendingCount = uiState.totalPendingCaptures)
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                        ZoomPill(
                            zoomRatio = zoomRatio,
                            canReset = canResetZoom && camera != null,
                            onResetZoom = resetZoom,
                        )
                    }
                }
            }

            CameraCaptureDock(
                isConnected = uiState.status is ConnectionStatus.Connected,
                isBlockingCapturing = uiState.isCapturing,
                isShutterCooldown = uiState.isShutterCooldown,
                queuedCount = uiState.totalPendingCaptures,
                shutterScale = shutterBounceScale.value,
                flashEnabled = uiState.flashEnabled,
                onCloseCamera = onCloseCamera,
                onCapture = { onCapture(payloadProvider) },
                onToggleFlash = onToggleFlash,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun CameraPreviewSurface(
    previewView: PreviewView,
    camera: Camera?,
    focusTapPoint: Offset?,
    shutterFlashAlpha: Float,
    onCameraInteraction: () -> Unit,
    onFocusPointChange: (Offset) -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestCamera by rememberUpdatedState(camera)
    val latestOnInteraction by rememberUpdatedState(onCameraInteraction)
    val latestOnFocusPoint by rememberUpdatedState(onFocusPointChange)

    Box(modifier = modifier) {
        AndroidView(
            factory = {
                (previewView.parent as? ViewGroup)?.removeView(previewView)
                var multiTouchActive = false
                var singleTapDetected = false
                val scaleListener = object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                        multiTouchActive = true
                        latestOnInteraction()
                        return true
                    }

                    override fun onScale(detector: ScaleGestureDetector): Boolean {
                        val activeCamera = latestCamera ?: return true
                        val state = activeCamera.cameraInfo.zoomState.value ?: return true
                        val nextRatio = computePinchZoomRatio(
                            currentRatio = state.zoomRatio,
                            scaleFactor = detector.scaleFactor,
                            minRatio = state.minZoomRatio,
                            maxRatio = state.maxZoomRatio,
                        )
                        activeCamera.cameraControl.setZoomRatio(nextRatio)
                        latestOnInteraction()
                        return true
                    }
                }
                val scaleGestureDetector = ScaleGestureDetector(previewView.context, scaleListener).apply {
                    isQuickScaleEnabled = false
                }
                val tapGestureDetector = GestureDetector(
                    previewView.context,
                    object : GestureDetector.SimpleOnGestureListener() {
                        override fun onDown(e: MotionEvent): Boolean = true

                        override fun onSingleTapUp(e: MotionEvent): Boolean {
                            if (multiTouchActive || scaleGestureDetector.isInProgress) {
                                return false
                            }
                            latestOnInteraction()
                            val point = previewView.meteringPointFactory.createPoint(e.x, e.y)
                            val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF)
                                .setAutoCancelDuration(3, TimeUnit.SECONDS)
                                .build()
                            latestCamera?.cameraControl?.startFocusAndMetering(action)
                            latestOnFocusPoint(Offset(e.x, e.y))
                            singleTapDetected = true
                            return true
                        }
                    },
                )

                previewView.apply {
                    setOnTouchListener { v, event ->
                        if (event.pointerCount > 1) {
                            multiTouchActive = true
                        }
                        scaleGestureDetector.onTouchEvent(event)
                        tapGestureDetector.onTouchEvent(event)
                        if (singleTapDetected) {
                            singleTapDetected = false
                            v.performClick()
                        }
                        if (
                            (event.actionMasked == MotionEvent.ACTION_UP ||
                                event.actionMasked == MotionEvent.ACTION_CANCEL) &&
                            event.pointerCount <= 1
                        ) {
                            multiTouchActive = false
                        }
                        true
                    }
                }
            },
            modifier = Modifier.fillMaxSize(),
        )

        focusTapPoint?.let { pt ->
            Box(
                modifier = Modifier
                    .offset { IntOffset((pt.x - 32.dp.toPx()).roundToInt(), (pt.y - 32.dp.toPx()).roundToInt()) }
                    .size(64.dp)
                    .border(2.dp, Color(0xFF2DD4BF), CircleShape),
            )
        }

        if (shutterFlashAlpha > 0.01f) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.White.copy(alpha = shutterFlashAlpha)),
            )
        }
    }
}

@Composable
private fun CameraTopBar(
    uiState: LanClipUiState,
    isScanningQr: Boolean,
    onCloseCamera: () -> Unit,
    onOpenQrScan: () -> Unit,
    onOpenCamera: () -> Unit,
    onUnpair: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f, fill = false),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilledTonalIconButton(
                onClick = onCloseCamera,
                colors = IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = Color(0xAA0F172A),
                    contentColor = Color.White,
                ),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Close camera",
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            StatusPill(status = uiState.status)
        }

        Spacer(modifier = Modifier.width(8.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!isScanningQr) {
                FilledTonalIconButton(
                    onClick = onOpenQrScan,
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = Color(0xAA0F172A),
                        contentColor = Color.White,
                    ),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.QrCodeScanner,
                        contentDescription = "Scan QR",
                    )
                }
            } else if (uiState.status is ConnectionStatus.Connected && uiState.pendingCrop == null) {
                FilledTonalIconButton(
                    onClick = onOpenCamera,
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = Color(0xAA0F172A),
                        contentColor = Color.White,
                    ),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PhotoCamera,
                        contentDescription = "Switch to capture",
                    )
                }
            }

            if (uiState.status !is ConnectionStatus.Unpaired && !isScanningQr) {
                FilledTonalIconButton(
                    onClick = onUnpair,
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = Color(0xAA0F172A),
                        contentColor = Color(0xFFF87171),
                    ),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.LinkOff,
                        contentDescription = "Unpair and wipe keys",
                    )
                }
            }
        }
    }
}

@Composable
private fun CameraCaptureDock(
    isConnected: Boolean,
    isBlockingCapturing: Boolean,
    isShutterCooldown: Boolean,
    queuedCount: Int,
    shutterScale: Float,
    flashEnabled: Boolean,
    onCloseCamera: () -> Unit,
    onCapture: () -> Unit,
    onToggleFlash: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilledTonalButton(
            onClick = onCloseCamera,
            shape = RoundedCornerShape(24.dp),
            colors = ButtonDefaults.filledTonalButtonColors(
                containerColor = Color(0xCC0F172A),
                contentColor = Color.White,
            ),
            modifier = Modifier.height(48.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(text = "Close")
        }

        ShutterButtonWithQueueGauge(
            isConnected = isConnected,
            isBlockingCapturing = isBlockingCapturing,
            isShutterCooldown = isShutterCooldown,
            queuedCount = queuedCount,
            maxQueueSize = MAX_CAPTURE_QUEUE_SIZE,
            shutterScale = shutterScale,
            onCapture = onCapture,
        )

        FilledTonalIconButton(
            onClick = onToggleFlash,
            colors = IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = Color(0xCC0F172A),
                contentColor = if (flashEnabled) Color(0xFFFACC15) else Color.White,
            ),
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                imageVector = if (flashEnabled) Icons.Rounded.FlashOn else Icons.Rounded.FlashOff,
                contentDescription = "Toggle flash",
            )
        }
    }
}

@Composable
internal fun ShutterButtonWithQueueGauge(
    isConnected: Boolean,
    isBlockingCapturing: Boolean,
    isShutterCooldown: Boolean,
    queuedCount: Int,
    maxQueueSize: Int = MAX_CAPTURE_QUEUE_SIZE,
    shutterScale: Float = 1f,
    onCapture: () -> Unit,
) {
    val clampedQueued = queuedCount.coerceIn(0, maxQueueSize)
    val queueFull = clampedQueued >= maxQueueSize
    val shutterClickable = isConnected && !isBlockingCapturing && !isShutterCooldown && !queueFull

    val centerColor = when {
        !isConnected || queueFull -> Color(0xFF475569)
        isShutterCooldown -> Color.White.copy(alpha = 0.55f)
        else -> Color.White
    }

    Box(
        modifier = Modifier
            .size(84.dp)
            .graphicsLayer {
                scaleX = shutterScale
                scaleY = shutterScale
            },
        contentAlignment = Alignment.Center,
    ) {
        // Segmented outer ring: each queued capture occupies 20% (72 deg) of the perimeter.
        Canvas(modifier = Modifier.fillMaxSize()) {
            val strokePx = 5.dp.toPx()
            val inset = strokePx / 2f
            val arcSize = androidx.compose.ui.geometry.Size(
                width = size.width - strokePx,
                height = size.height - strokePx,
            )
            val sweepPerSegment = 360f / maxQueueSize
            val gapDegrees = 6f
            val arcSweep = sweepPerSegment - gapDegrees
            val activeColor = if (queueFull) Color(0xFFF59E0B) else Color(0xFF14B8A6)
            val trackColor = Color(0xFF334155)

            for (slot in 0 until maxQueueSize) {
                val startAngle = -90f + slot * sweepPerSegment + (gapDegrees / 2f)
                drawArc(
                    color = if (slot < clampedQueued) activeColor else trackColor,
                    startAngle = startAngle,
                    sweepAngle = arcSweep,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round),
                )
            }
        }

        Surface(
            onClick = onCapture,
            enabled = shutterClickable,
            shape = CircleShape,
            color = centerColor,
            modifier = Modifier
                .size(64.dp)
                .clip(CircleShape)
                .semantics {
                    contentDescription = "Capture and send photo, queue $clampedQueued of $maxQueueSize"
                },
        ) {
            Box(contentAlignment = Alignment.Center) {
                if (isBlockingCapturing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(28.dp),
                        color = Color(0xFF0D9488),
                        strokeWidth = 3.dp,
                    )
                }
            }
        }
    }
}

@Composable
internal fun QueueProgressPill(
    pendingCount: Int,
) {
    val maxCount = MAX_CAPTURE_QUEUE_SIZE
    val isFull = pendingCount >= maxCount
    val label = if (isFull) {
        "Queue full ($pendingCount/$maxCount) — sending..."
    } else {
        "Sending queue • $pendingCount/$maxCount"
    }
    Surface(
        color = Color(0xDD0F172A),
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(
            width = 1.dp,
            color = if (isFull) Color(0xFFF59E0B) else Color(0xFF1E293B),
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 2.dp,
                color = if (isFull) Color(0xFFF59E0B) else Color(0xFF2DD4BF),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = label,
                color = Color.White,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

internal fun computeThreeByFourFramePx(
    maxWidthPx: Int,
    maxHeightPx: Int,
): Pair<Int, Int> {
    val safeW = maxWidthPx.coerceAtLeast(1)
    val safeH = maxHeightPx.coerceAtLeast(1)
    val targetW = minOf(safeW, (safeH * 3f / 4f).roundToInt()).coerceAtLeast(1)
    val targetH = (targetW * 4f / 3f).roundToInt().coerceIn(1, safeH)
    return targetW to targetH
}

internal fun isThreeByFourViewport(widthPx: Int, heightPx: Int): Boolean {
    if (widthPx <= 0 || heightPx <= 0) return false
    return abs(widthPx * 4 - heightPx * 3) <= 8
}

private fun newNamedQrAnalysisExecutor() =
    Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "lanclip-qr-analysis").apply {
            isDaemon = true
        }
    }

private suspend fun PreviewView.awaitValidViewPort(
    requireThreeByFour: Boolean,
): ViewPort {
    val initial = viewPort
    if (
        isAttachedToWindow &&
        initial != null &&
        (!requireThreeByFour || isThreeByFourViewport(width, height))
    ) {
        return initial
    }

    return suspendCancellableCoroutine { cont ->
        var layoutListener: View.OnLayoutChangeListener? = null
        var attachListener: View.OnAttachStateChangeListener? = null

        fun cleanupListeners() {
            val l = layoutListener
            val a = attachListener
            layoutListener = null
            attachListener = null
            val detach: () -> Unit = {
                if (l != null) removeOnLayoutChangeListener(l)
                if (a != null) removeOnAttachStateChangeListener(a)
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                detach()
            } else {
                post(detach)
            }
        }

        fun tryResolve() {
            if (!cont.isActive) {
                cleanupListeners()
                return
            }
            val current = viewPort
            if (
                isAttachedToWindow &&
                current != null &&
                (!requireThreeByFour || isThreeByFourViewport(width, height))
            ) {
                cleanupListeners()
                cont.resume(current)
            }
        }

        layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            tryResolve()
        }.also(::addOnLayoutChangeListener)

        attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = tryResolve()
            override fun onViewDetachedFromWindow(v: View) = Unit
        }.also(::addOnAttachStateChangeListener)

        cont.invokeOnCancellation { cleanupListeners() }
        tryResolve()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LanClipSettingsSheet(
    cameraEnabled: Boolean,
    audioEnabled: Boolean,
    cropAfterCameraCapture: Boolean,
    cropAfterGalleryShare: Boolean,
    hideFromScreenshots: Boolean,
    onToggleCameraEnabled: (Boolean) -> Unit,
    onToggleAudioEnabled: (Boolean) -> Unit,
    onToggleCropCamera: (Boolean) -> Unit,
    onToggleCropGallery: (Boolean) -> Unit,
    onToggleHideFromScreenshots: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Color(0xFF111827),
        contentColor = Color.White,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
        ) {
            Text(
                text = "Settings",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Choose capture, cropping and privacy options.",
                style = MaterialTheme.typography.bodyMedium,
                color = Color(0xFF94A3B8),
            )

            Spacer(modifier = Modifier.height(16.dp))

            // Only the options scroll, so Done stays reachable on short screens and large fonts.
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
            ) {
                SettingsSection(title = "Capture Modes") {
                    SettingsSwitchRow(
                        checked = cameraEnabled,
                        title = "Camera",
                        subtitle = "Capture photos to send to your PC",
                        onCheckedChange = onToggleCameraEnabled,
                    )
                    HorizontalDivider(color = Color(0xFF1E293B), thickness = 1.dp)
                    SettingsSwitchRow(
                        checked = audioEnabled,
                        title = "Audio",
                        subtitle = "Record optional voice notes transcribed on PC",
                        onCheckedChange = onToggleAudioEnabled,
                    )
                }
                Text(
                    text = "At least one capture mode must stay enabled.",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF64748B),
                    modifier = Modifier.padding(top = 6.dp, start = 4.dp),
                )

                Spacer(modifier = Modifier.height(16.dp))

                SettingsSection(title = "Cropping") {
                    SettingsSwitchRow(
                        checked = cropAfterCameraCapture,
                        title = "Crop after camera capture",
                        subtitle = "Review and crop after snapping a photo",
                        onCheckedChange = onToggleCropCamera,
                    )
                    HorizontalDivider(color = Color(0xFF1E293B), thickness = 1.dp)
                    SettingsSwitchRow(
                        checked = cropAfterGalleryShare,
                        title = "Crop shared image from gallery",
                        subtitle = "Open crop editor when sharing to LanClip",
                        onCheckedChange = onToggleCropGallery,
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                SettingsSection(title = "Privacy") {
                    SettingsSwitchRow(
                        checked = hideFromScreenshots,
                        title = "Hide camera and review screens",
                        subtitle = "Block screenshots and hide them in Recents",
                        onCheckedChange = onToggleHideFromScreenshots,
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Button(
                onClick = onDismiss,
                shape = RoundedCornerShape(26.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF14B8A6),
                    contentColor = Color(0xFF042F2E),
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
            ) {
                Text(
                    text = "Done",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun SettingsSection(title: String, content: @Composable () -> Unit) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        color = Color(0xFF5EEAD4),
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(bottom = 6.dp, start = 4.dp),
    )
    Surface(
        color = Color(0xFF0B1120),
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(20.dp)),
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
            content()
        }
    }
}

@Composable
private fun SettingsSwitchRow(
    checked: Boolean,
    title: String,
    subtitle: String,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(role = Role.Switch) { onCheckedChange(!checked) }
            .padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
        ) {
            Text(
                text = title,
                color = Color(0xFFF1F5F9),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                color = Color(0xFF94A3B8),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color(0xFF042F2E),
                checkedTrackColor = Color(0xFF14B8A6),
                uncheckedThumbColor = Color(0xFF94A3B8),
                uncheckedTrackColor = Color(0xFF1E293B),
                uncheckedBorderColor = Color(0xFF334155),
            ),
        )
    }
}

@Composable
private fun FeedbackBanner(message: String?) {
    AnimatedVisibility(
        visible = message != null,
        enter = fadeIn(),
        exit = fadeOut(),
    ) {
        Surface(
            color = Color(0xDD0F172A),
            shape = RoundedCornerShape(20.dp),
        ) {
            Text(
                text = message.orEmpty(),
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
            )
        }
    }
}

@Composable
private fun StatusPill(
    status: ConnectionStatus,
    modifier: Modifier = Modifier,
) {
    val (dotColor, label) = when (status) {
        is ConnectionStatus.Connected -> Color(0xFF22C55E) to "Connected: ${status.host}"
        is ConnectionStatus.SessionExpired -> Color(0xFFEF4444) to "Could Not Verify PC"
        is ConnectionStatus.Unreachable -> if (status.reason == "DISABLED") {
            Color(0xFFF59E0B) to "Host Disabled on PC"
        } else {
            Color(0xFFF59E0B) to "PC Unreachable"
        }
        is ConnectionStatus.HostProblem -> Color(0xFFF59E0B) to "PC Problem"
        is ConnectionStatus.Pairing -> Color(0xFF38BDF8) to "Pairing with ${status.host}..."
        ConnectionStatus.Checking -> Color(0xFF94A3B8) to "Checking PC..."
        ConnectionStatus.Unpaired -> Color(0xFF94A3B8) to "Not Paired"
    }

    Surface(
        color = Color(0xCC0F172A),
        shape = RoundedCornerShape(24.dp),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = label,
                color = Color.White,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ZoomPill(
    zoomRatio: Float,
    canReset: Boolean,
    onResetZoom: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = formatZoomRatio(zoomRatio)
    val shape = RoundedCornerShape(20.dp)
    Surface(
        onClick = onResetZoom,
        enabled = canReset,
        color = Color(0xCC0F172A),
        shape = shape,
        border = BorderStroke(
            width = 1.dp,
            color = if (canReset) Color(0xFF14B8A6) else Color(0x44FFFFFF),
        ),
        modifier = modifier.semantics {
            contentDescription = if (canReset) {
                "Camera zoom $label, tap to reset to 1.0x"
            } else {
                "Camera zoom $label"
            }
        },
    ) {
        Text(
            text = label,
            color = if (canReset) Color(0xFF5EEAD4) else Color.White,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
        )
    }
}

internal fun computePinchZoomRatio(
    currentRatio: Float,
    scaleFactor: Float,
    minRatio: Float,
    maxRatio: Float,
): Float {
    val effectiveMax = maxOf(minRatio, maxRatio)
    if (!currentRatio.isFinite() || currentRatio <= 0f) {
        return 1.0f.coerceIn(minRatio, effectiveMax)
    }
    val clampedCurrent = currentRatio.coerceIn(minRatio, effectiveMax)
    if (!scaleFactor.isFinite() || scaleFactor <= 0f) {
        return clampedCurrent
    }
    return (clampedCurrent * scaleFactor).coerceIn(minRatio, effectiveMax)
}

internal fun formatZoomRatio(ratio: Float): String {
    val safeRatio = if (ratio.isFinite() && ratio > 0f) ratio else 1.0f
    return String.format(Locale.US, "%.1fx", safeRatio)
}

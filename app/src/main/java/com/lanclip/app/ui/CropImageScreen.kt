package com.lanclip.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.RotateLeft
import androidx.compose.material.icons.automirrored.rounded.RotateRight
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.lanclip.app.audio.AUDIO_MAX_DURATION_MS
import com.lanclip.app.camera.CropDragHandle
import com.lanclip.app.camera.CropGeometry
import com.lanclip.app.camera.NormalizedCropRect
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import androidx.compose.foundation.gestures.detectDragGestures

@Composable
fun CropImageScreen(
    pendingCrop: PendingCropState,
    audioEnabled: Boolean,
    cropEnabled: Boolean,
    hostAudioEnabled: Boolean,
    hostAudioWriteEnabled: Boolean,
    isRecordingAudio: Boolean,
    audioDurationMs: Long,
    audioAmplitude: Float,
    recordedAudioBytes: Int,
    isSending: Boolean,
    feedbackMessage: String?,
    onStartRecording: () -> Unit,
    onStopRecording: () -> Unit,
    onDiscardRecording: () -> Unit,
    onConfirmCrop: (NormalizedCropRect, Int) -> Unit,
    onCancelCrop: () -> Unit,
) {
    BackHandler(enabled = !isSending, onBack = onCancelCrop)

    // Keep display awake during voice note recording so screen timeout doesn't kill AudioRecord.
    val view = LocalView.current
    DisposableEffect(isRecordingAudio, view) {
        val previous = view.keepScreenOn
        if (isRecordingAudio) {
            view.keepScreenOn = true
        }
        onDispose {
            view.keepScreenOn = previous
        }
    }

    val bitmap = pendingCrop.bitmap
    val isAudioOnly = bitmap == null
    val hasRecordedAudio = recordedAudioBytes > 0

    var cropRect by remember(pendingCrop.id) { mutableStateOf(NormalizedCropRect.FULL) }
    var rotationDegrees by remember(pendingCrop.id) { mutableIntStateOf(0) }
    val imageBitmap = remember(pendingCrop.id, bitmap) { bitmap?.asImageBitmap() }
    val (effWidth, effHeight) = if (imageBitmap != null) {
        CropGeometry.rotatedDimensions(imageBitmap.width, imageBitmap.height, rotationDegrees)
    } else {
        0 to 0
    }
    val canReset = (!cropRect.isFull) || (rotationDegrees != 0)
    val showCropControls = bitmap != null && (!audioEnabled || cropEnabled)

    val density = LocalDensity.current
    val cornerHitRadiusPx = with(density) { 30.dp.toPx() }
    val edgeHitRadiusPx = with(density) { 22.dp.toPx() }

    val screenTitle = when {
        isAudioOnly -> "Voice Note"
        audioEnabled -> "Review & Voice"
        else -> "Crop Image"
    }

    val canSend = !isSending && !isRecordingAudio && (!isAudioOnly || hasRecordedAudio)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF090D16))
            .safeDrawingPadding()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        // Top bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilledTonalIconButton(
                    onClick = onCancelCrop,
                    enabled = !isSending,
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = Color(0xFF1E293B),
                        contentColor = Color.White,
                    ),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Cancel",
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = screenTitle,
                    style = MaterialTheme.typography.titleLarge,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            if (isAudioOnly) {
                Surface(
                    color = Color(0xFF111827),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.border(1.dp, Color(0xFF1E293B), RoundedCornerShape(16.dp)),
                ) {
                    Text(
                        text = "16 kHz • RAM-only",
                        color = Color(0xFF5EEAD4),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            } else {
                TextButton(
                    onClick = {
                        cropRect = NormalizedCropRect.FULL
                        rotationDegrees = 0
                    },
                    enabled = !isSending && canReset,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.RestartAlt,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = if (canReset && !isSending) Color(0xFF2DD4BF) else Color(0xFF64748B),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "Reset",
                        color = if (canReset && !isSending) Color(0xFF2DD4BF) else Color(0xFF64748B),
                    )
                }
            }
        }

        // Center content tailored per mode
        if (isAudioOnly) {
            AudioOnlyStudioCard(
                isRecording = isRecordingAudio,
                audioDurationMs = audioDurationMs,
                audioAmplitude = audioAmplitude,
                recordedAudioBytes = recordedAudioBytes,
                hostAudioEnabled = hostAudioEnabled,
                isSending = isSending,
                onStartRecording = onStartRecording,
                onStopRecording = onStopRecording,
                onDiscardRecording = onDiscardRecording,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(vertical = 20.dp),
            )
        } else if (imageBitmap != null) {
            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                val fittedImageRect = computeFittedImageRect(
                    containerWidth = constraints.maxWidth.toFloat(),
                    containerHeight = constraints.maxHeight.toFloat(),
                    bitmapWidth = effWidth.toFloat(),
                    bitmapHeight = effHeight.toFloat(),
                )

                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .semantics { contentDescription = "Captured image preview" }
                        .then(
                            if (showCropControls) {
                                Modifier.pointerInput(pendingCrop.id, fittedImageRect, isSending) {
                                    if (isSending || fittedImageRect.width <= 1f || fittedImageRect.height <= 1f) {
                                        return@pointerInput
                                    }
                                    var activeHandle = CropDragHandle.NONE
                                    detectDragGestures(
                                        onDragStart = { startOffset ->
                                            activeHandle = hitTestCropHandle(
                                                touch = startOffset,
                                                imageRect = fittedImageRect,
                                                cropRect = cropRect,
                                                cornerRadiusPx = cornerHitRadiusPx,
                                                edgeRadiusPx = edgeHitRadiusPx,
                                            )
                                        },
                                        onDragEnd = { activeHandle = CropDragHandle.NONE },
                                        onDragCancel = { activeHandle = CropDragHandle.NONE },
                                        onDrag = { change, dragAmount ->
                                            if (activeHandle != CropDragHandle.NONE) {
                                                change.consume()
                                                val dxNorm = dragAmount.x / fittedImageRect.width
                                                val dyNorm = dragAmount.y / fittedImageRect.height
                                                cropRect = CropGeometry.applyDrag(
                                                    rect = cropRect,
                                                    handle = activeHandle,
                                                    deltaNormX = dxNorm,
                                                    deltaNormY = dyNorm,
                                                )
                                            }
                                        },
                                    )
                                }
                            } else {
                                Modifier
                            },
                        ),
                ) {
                    if (fittedImageRect.width <= 1f || fittedImageRect.height <= 1f) return@Canvas

                    withTransform({
                        rotate(
                            degrees = rotationDegrees.toFloat(),
                            pivot = fittedImageRect.center,
                        )
                    }) {
                        val drawW = if (rotationDegrees % 180 != 0) fittedImageRect.height else fittedImageRect.width
                        val drawH = if (rotationDegrees % 180 != 0) fittedImageRect.width else fittedImageRect.height
                        drawImage(
                            image = imageBitmap,
                            dstOffset = IntOffset(
                                (fittedImageRect.center.x - drawW / 2f).roundToInt(),
                                (fittedImageRect.center.y - drawH / 2f).roundToInt(),
                            ),
                            dstSize = IntSize(
                                drawW.roundToInt().coerceAtLeast(1),
                                drawH.roundToInt().coerceAtLeast(1),
                            ),
                        )
                    }

                    if (!showCropControls) return@Canvas

                    val cLeft = fittedImageRect.left + cropRect.left * fittedImageRect.width
                    val cTop = fittedImageRect.top + cropRect.top * fittedImageRect.height
                    val cRight = fittedImageRect.left + cropRect.right * fittedImageRect.width
                    val cBottom = fittedImageRect.top + cropRect.bottom * fittedImageRect.height
                    val cW = cRight - cLeft
                    val cH = cBottom - cTop

                    val scrimColor = Color(0x9E000000)
                    if (cTop > fittedImageRect.top) {
                        drawRect(scrimColor, Offset(fittedImageRect.left, fittedImageRect.top), Size(fittedImageRect.width, cTop - fittedImageRect.top))
                    }
                    if (cBottom < fittedImageRect.bottom) {
                        drawRect(scrimColor, Offset(fittedImageRect.left, cBottom), Size(fittedImageRect.width, fittedImageRect.bottom - cBottom))
                    }
                    if (cLeft > fittedImageRect.left) {
                        drawRect(scrimColor, Offset(fittedImageRect.left, cTop), Size(cLeft - fittedImageRect.left, cH))
                    }
                    if (cRight < fittedImageRect.right) {
                        drawRect(scrimColor, Offset(cRight, cTop), Size(fittedImageRect.right - cRight, cH))
                    }

                    val gridColor = Color.White.copy(alpha = 0.28f)
                    val gridStroke = 1.dp.toPx()
                    for (i in 1..2) {
                        val x = cLeft + cW * (i / 3f)
                        val y = cTop + cH * (i / 3f)
                        drawLine(gridColor, Offset(x, cTop), Offset(x, cBottom), strokeWidth = gridStroke)
                        drawLine(gridColor, Offset(cLeft, y), Offset(cRight, y), strokeWidth = gridStroke)
                    }

                    val borderColor = Color(0xFF2DD4BF)
                    drawRect(borderColor, Offset(cLeft, cTop), Size(cW, cH), style = Stroke(width = 1.5.dp.toPx()))

                    val bracketLen = min(24.dp.toPx(), min(cW, cH) * 0.35f)
                    val handleStroke = 3.5.dp.toPx()
                    drawLine(borderColor, Offset(cLeft, cTop), Offset(cLeft + bracketLen, cTop), handleStroke, StrokeCap.Round)
                    drawLine(borderColor, Offset(cLeft, cTop), Offset(cLeft, cTop + bracketLen), handleStroke, StrokeCap.Round)
                    drawLine(borderColor, Offset(cRight, cTop), Offset(cRight - bracketLen, cTop), handleStroke, StrokeCap.Round)
                    drawLine(borderColor, Offset(cRight, cTop), Offset(cRight, cTop + bracketLen), handleStroke, StrokeCap.Round)
                    drawLine(borderColor, Offset(cLeft, cBottom), Offset(cLeft + bracketLen, cBottom), handleStroke, StrokeCap.Round)
                    drawLine(borderColor, Offset(cLeft, cBottom), Offset(cLeft, cBottom - bracketLen), handleStroke, StrokeCap.Round)
                    drawLine(borderColor, Offset(cRight, cBottom), Offset(cRight - bracketLen, cBottom), handleStroke, StrokeCap.Round)
                    drawLine(borderColor, Offset(cRight, cBottom), Offset(cRight, cBottom - bracketLen), handleStroke, StrokeCap.Round)

                    val edgeBarHalf = min(14.dp.toPx(), min(cW, cH) * 0.2f)
                    val midX = (cLeft + cRight) / 2f
                    val midY = (cTop + cBottom) / 2f
                    drawLine(borderColor, Offset(midX - edgeBarHalf, cTop), Offset(midX + edgeBarHalf, cTop), handleStroke, StrokeCap.Round)
                    drawLine(borderColor, Offset(midX - edgeBarHalf, cBottom), Offset(midX + edgeBarHalf, cBottom), handleStroke, StrokeCap.Round)
                    drawLine(borderColor, Offset(cLeft, midY - edgeBarHalf), Offset(cLeft, midY + edgeBarHalf), handleStroke, StrokeCap.Round)
                    drawLine(borderColor, Offset(cRight, midY - edgeBarHalf), Offset(cRight, midY + edgeBarHalf), handleStroke, StrokeCap.Round)
                }
            }
        }

        // Bottom controls
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (feedbackMessage != null) {
                Text(
                    text = feedbackMessage,
                    color = Color(0xFFFBBF24),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }

            if (!isAudioOnly && imageBitmap != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val (pxW, pxH) = cropRect.toPixelRect(effWidth, effHeight).let { it.width to it.height }
                    Text(
                        text = "$pxW × $pxH px • ${rotationDegrees}°",
                        color = Color(0xFF94A3B8),
                        style = MaterialTheme.typography.bodySmall,
                    )

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FilledTonalButton(
                            onClick = {
                                rotationDegrees = (rotationDegrees + 270) % 360
                                cropRect = cropRect.rotate90CounterClockwise()
                            },
                            enabled = !isSending,
                            shape = RoundedCornerShape(20.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = Color(0xFF1E293B),
                                contentColor = Color(0xFF5EEAD4),
                            ),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            modifier = Modifier
                                .height(38.dp)
                                .semantics { contentDescription = "Rotate 90 degrees counter-clockwise" },
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.RotateLeft,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(text = "-90°", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                        }

                        FilledTonalButton(
                            onClick = {
                                rotationDegrees = (rotationDegrees + 90) % 360
                                cropRect = cropRect.rotate90Clockwise()
                            },
                            enabled = !isSending,
                            shape = RoundedCornerShape(20.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = Color(0xFF1E293B),
                                contentColor = Color(0xFF5EEAD4),
                            ),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            modifier = Modifier
                                .height(38.dp)
                                .semantics { contentDescription = "Rotate 90 degrees clockwise" },
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.RotateRight,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(text = "+90°", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            if (!isAudioOnly && audioEnabled) {
                DockedVoiceNoteStrip(
                    isRecording = isRecordingAudio,
                    audioDurationMs = audioDurationMs,
                    audioAmplitude = audioAmplitude,
                    recordedAudioBytes = recordedAudioBytes,
                    hostAudioEnabled = hostAudioEnabled,
                    hostAudioWriteEnabled = hostAudioWriteEnabled,
                    isSending = isSending,
                    onStartRecording = onStartRecording,
                    onStopRecording = onStopRecording,
                    onDiscardRecording = onDiscardRecording,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp),
                )
            }

            if (isAudioOnly && !hasRecordedAudio && !isRecordingAudio) {
                Text(
                    text = "Record audio to enable Send",
                    color = Color(0xFF64748B),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilledTonalButton(
                    onClick = onCancelCrop,
                    enabled = !isSending,
                    shape = RoundedCornerShape(28.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = Color(0xFF1E293B),
                        contentColor = Color.White,
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp),
                ) {
                    Icon(imageVector = Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(text = "Cancel", style = MaterialTheme.typography.titleMedium)
                }

                Button(
                    onClick = { onConfirmCrop(cropRect, rotationDegrees) },
                    enabled = canSend,
                    shape = RoundedCornerShape(28.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF14B8A6),
                        contentColor = Color(0xFF042F2E),
                        disabledContainerColor = Color(0xFF1E293B),
                        disabledContentColor = Color(0xFF64748B),
                    ),
                    modifier = Modifier
                        .weight(1.4f)
                        .height(54.dp),
                ) {
                    if (isSending) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            color = Color(0xFF042F2E),
                            strokeWidth = 2.5.dp,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = "Sending...", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    } else {
                        Icon(imageVector = Icons.AutoMirrored.Rounded.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = "Send to PC", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun AudioOnlyStudioCard(
    isRecording: Boolean,
    audioDurationMs: Long,
    audioAmplitude: Float,
    recordedAudioBytes: Int,
    hostAudioEnabled: Boolean,
    isSending: Boolean,
    onStartRecording: () -> Unit,
    onStopRecording: () -> Unit,
    onDiscardRecording: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hasRecorded = recordedAudioBytes > 0
    val pulseTransition = rememberInfiniteTransition(label = "micPulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 0.25f,
        targetValue = 0.7f,
        animationSpec = infiniteRepeatable(animation = tween(700), repeatMode = RepeatMode.Reverse),
        label = "pulseAlpha",
    )

    Surface(
        color = Color(0xFF111827),
        shape = RoundedCornerShape(28.dp),
        modifier = modifier.border(1.dp, Color(0xFF1E293B), RoundedCornerShape(28.dp)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            if (!hostAudioEnabled) {
                Surface(
                    color = Color(0xFF451A03),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.padding(bottom = 20.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = Color(0xFFFBBF24), modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "PC Audio Transcription is currently OFF",
                            color = Color(0xFFFDE68A),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }

            // Live amplitude meter bars
            WaveformLevelBars(
                isActive = isRecording,
                amplitude = audioAmplitude,
                barCount = 15,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .padding(horizontal = 8.dp),
            )

            Spacer(modifier = Modifier.height(22.dp))

            // Monospace elapsed / max timer
            Text(
                text = "${formatDurationMs(audioDurationMs)} / ${formatDurationMs(AUDIO_MAX_DURATION_MS)}",
                style = MaterialTheme.typography.headlineMedium,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                color = if (isRecording) Color(0xFFFCA5A5) else Color.White,
            )

            Spacer(modifier = Modifier.height(6.dp))

            val stateLabel = when {
                isRecording -> "Listening... tap stop when done"
                hasRecorded -> "Ready to send • ${formatAudioSizeKb(recordedAudioBytes)}"
                else -> "Tap microphone to record voice note"
            }
            Text(
                text = stateLabel,
                style = MaterialTheme.typography.bodyMedium,
                color = if (hasRecorded && !isRecording) Color(0xFF5EEAD4) else Color(0xFF94A3B8),
                textAlign = TextAlign.Center,
            )

            Spacer(modifier = Modifier.height(28.dp))

            // Prominent record/stop trigger
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(104.dp),
            ) {
                if (isRecording) {
                    Box(
                        modifier = Modifier
                            .size(104.dp)
                            .clip(CircleShape)
                            .background(Color(0xFFEF4444).copy(alpha = pulseAlpha)),
                    )
                }
                Button(
                    onClick = if (isRecording) onStopRecording else onStartRecording,
                    enabled = !isSending,
                    shape = CircleShape,
                    contentPadding = PaddingValues(0.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isRecording) Color(0xFFEF4444) else Color(0xFF14B8A6),
                        contentColor = if (isRecording) Color.White else Color(0xFF042F2E),
                    ),
                    modifier = Modifier
                        .size(80.dp)
                        .semantics {
                            contentDescription = if (isRecording) "Stop recording" else "Start recording"
                        },
                ) {
                    Icon(
                        imageVector = if (isRecording) Icons.Rounded.Stop else Icons.Rounded.Mic,
                        contentDescription = null,
                        modifier = Modifier.size(36.dp),
                    )
                }
            }

            if (hasRecorded && !isRecording) {
                Spacer(modifier = Modifier.height(20.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FilledTonalButton(
                        onClick = onStartRecording,
                        enabled = !isSending,
                        shape = RoundedCornerShape(20.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = Color(0xFF1E293B),
                            contentColor = Color(0xFF5EEAD4),
                        ),
                    ) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Re-record")
                    }
                    FilledTonalButton(
                        onClick = onDiscardRecording,
                        enabled = !isSending,
                        shape = RoundedCornerShape(20.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = Color(0xFF1E293B),
                            contentColor = Color(0xFFF87171),
                        ),
                    ) {
                        Icon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Discard")
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            Text(
                text = "Encrypted with post-quantum LCLP • wiped from RAM after send.",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF64748B),
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun DockedVoiceNoteStrip(
    isRecording: Boolean,
    audioDurationMs: Long,
    audioAmplitude: Float,
    recordedAudioBytes: Int,
    hostAudioEnabled: Boolean,
    hostAudioWriteEnabled: Boolean,
    isSending: Boolean,
    onStartRecording: () -> Unit,
    onStopRecording: () -> Unit,
    onDiscardRecording: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hasRecorded = recordedAudioBytes > 0
    val hostWarning = when {
        !hostAudioEnabled -> "PC Audio is off — voice note will be ignored"
        !hostAudioWriteEnabled -> "PC Write-with-Image is off — only image will be sent"
        else -> null
    }

    Surface(
        color = Color(0xFF111827),
        shape = RoundedCornerShape(20.dp),
        modifier = modifier.border(
            1.dp,
            when {
                isRecording -> Color(0xFFEF4444)
                hasRecorded -> Color(0xFF14B8A6)
                else -> Color(0xFF1E293B)
            },
            RoundedCornerShape(20.dp),
        ),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    when {
                        isRecording -> {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFFEF4444)),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            WaveformLevelBars(
                                isActive = true,
                                amplitude = audioAmplitude,
                                barCount = 7,
                                modifier = Modifier
                                    .width(64.dp)
                                    .height(22.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = formatDurationMs(audioDurationMs),
                                fontFamily = FontFamily.Monospace,
                                color = Color(0xFFFCA5A5),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        hasRecorded -> {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = Color(0xFF22C55E),
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Voice • ${formatDurationMs(audioDurationMs)} (${formatAudioSizeKb(recordedAudioBytes)})",
                                color = Color(0xFFD1FAE5),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        else -> {
                            Icon(
                                imageVector = Icons.Rounded.Mic,
                                contentDescription = null,
                                tint = Color(0xFF5EEAD4),
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Add optional voice note",
                                color = Color(0xFFCBD5E1),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                when {
                    isRecording -> {
                        Button(
                            onClick = onStopRecording,
                            shape = RoundedCornerShape(18.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFFEF4444),
                                contentColor = Color.White,
                            ),
                            modifier = Modifier.height(34.dp),
                        ) {
                            Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Stop", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                    hasRecorded -> {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            FilledTonalIconButton(
                                onClick = onStartRecording,
                                enabled = !isSending,
                                modifier = Modifier.size(34.dp),
                                colors = IconButtonDefaults.filledTonalIconButtonColors(
                                    containerColor = Color(0xFF1E293B),
                                    contentColor = Color(0xFF5EEAD4),
                                ),
                            ) {
                                Icon(Icons.Rounded.Refresh, contentDescription = "Re-record", modifier = Modifier.size(16.dp))
                            }
                            FilledTonalIconButton(
                                onClick = onDiscardRecording,
                                enabled = !isSending,
                                modifier = Modifier.size(34.dp),
                                colors = IconButtonDefaults.filledTonalIconButtonColors(
                                    containerColor = Color(0xFF1E293B),
                                    contentColor = Color(0xFFF87171),
                                ),
                            ) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete voice note", modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                    else -> {
                        FilledTonalButton(
                            onClick = onStartRecording,
                            enabled = !isSending,
                            shape = RoundedCornerShape(18.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = Color(0xFF134E4A),
                                contentColor = Color(0xFF5EEAD4),
                            ),
                            modifier = Modifier.height(34.dp),
                        ) {
                            Icon(Icons.Rounded.Mic, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Record", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }

            if (hostWarning != null) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = hostWarning,
                    color = Color(0xFFFBBF24),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
}

@Composable
private fun WaveformLevelBars(
    isActive: Boolean,
    amplitude: Float,
    barCount: Int,
    modifier: Modifier = Modifier,
) {
    val barColor = if (isActive) Color(0xFF2DD4BF) else Color(0xFF334155)
    val clampedAmp = amplitude.coerceIn(0f, 1f)
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val mid = (barCount - 1) / 2f
        for (i in 0 until barCount) {
            val distance = abs(i - mid) / maxOf(1f, mid)
            val profile = 1f - distance * 0.55f
            val frac = if (isActive) {
                (0.18f + clampedAmp * 0.82f * profile).coerceIn(0.16f, 1f)
            } else {
                0.18f
            }
            Box(
                modifier = Modifier
                    .width(5.dp)
                    .height((48 * frac).dp.coerceAtLeast(6.dp))
                    .clip(RoundedCornerShape(3.dp))
                    .background(barColor),
            )
        }
    }
}

internal fun formatDurationMs(durationMs: Long): String {
    val totalSec = (durationMs.coerceAtLeast(0L)) / 1000L
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return String.format(Locale.US, "%02d:%02d", mins, secs)
}

internal fun formatAudioSizeKb(byteCount: Int): String {
    if (byteCount <= 0) return "0 KB"
    val kb = (byteCount + 1023) / 1024
    return "$kb KB"
}

private fun computeFittedImageRect(
    containerWidth: Float,
    containerHeight: Float,
    bitmapWidth: Float,
    bitmapHeight: Float,
): Rect {
    if (containerWidth <= 0f || containerHeight <= 0f || bitmapWidth <= 0f || bitmapHeight <= 0f) {
        return Rect.Zero
    }
    val scale = min(containerWidth / bitmapWidth, containerHeight / bitmapHeight)
    val drawnW = bitmapWidth * scale
    val drawnH = bitmapHeight * scale
    val left = (containerWidth - drawnW) / 2f
    val top = (containerHeight - drawnH) / 2f
    return Rect(left, top, left + drawnW, top + drawnH)
}

private fun hitTestCropHandle(
    touch: Offset,
    imageRect: Rect,
    cropRect: NormalizedCropRect,
    cornerRadiusPx: Float,
    edgeRadiusPx: Float,
): CropDragHandle {
    val cLeft = imageRect.left + cropRect.left * imageRect.width
    val cTop = imageRect.top + cropRect.top * imageRect.height
    val cRight = imageRect.left + cropRect.right * imageRect.width
    val cBottom = imageRect.top + cropRect.bottom * imageRect.height

    val corners = listOf(
        CropDragHandle.TOP_LEFT to Offset(cLeft, cTop),
        CropDragHandle.TOP_RIGHT to Offset(cRight, cTop),
        CropDragHandle.BOTTOM_LEFT to Offset(cLeft, cBottom),
        CropDragHandle.BOTTOM_RIGHT to Offset(cRight, cBottom),
    )
    var bestCorner = CropDragHandle.NONE
    var bestCornerDist = Float.MAX_VALUE
    for ((handle, pt) in corners) {
        val d = hypot(touch.x - pt.x, touch.y - pt.y)
        if (d <= cornerRadiusPx && d < bestCornerDist) {
            bestCornerDist = d
            bestCorner = handle
        }
    }
    if (bestCorner != CropDragHandle.NONE) return bestCorner

    val inVerticalRange = touch.y >= cTop - edgeRadiusPx && touch.y <= cBottom + edgeRadiusPx
    val inHorizontalRange = touch.x >= cLeft - edgeRadiusPx && touch.x <= cRight + edgeRadiusPx

    var bestEdge = CropDragHandle.NONE
    var bestEdgeDist = Float.MAX_VALUE
    fun considerEdge(handle: CropDragHandle, dist: Float) {
        if (dist <= edgeRadiusPx && dist < bestEdgeDist) {
            bestEdgeDist = dist
            bestEdge = handle
        }
    }
    if (inVerticalRange) {
        considerEdge(CropDragHandle.LEFT_EDGE, abs(touch.x - cLeft))
        considerEdge(CropDragHandle.RIGHT_EDGE, abs(touch.x - cRight))
    }
    if (inHorizontalRange) {
        considerEdge(CropDragHandle.TOP_EDGE, abs(touch.y - cTop))
        considerEdge(CropDragHandle.BOTTOM_EDGE, abs(touch.y - cBottom))
    }
    if (bestEdge != CropDragHandle.NONE) return bestEdge

    if (touch.x in cLeft..cRight && touch.y in cTop..cBottom) {
        return CropDragHandle.MOVE
    }
    return CropDragHandle.NONE
}

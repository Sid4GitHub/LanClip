package com.lanclip.app.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Brush
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Colorize
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.get
import com.lanclip.app.audio.AUDIO_MAX_DURATION_MS
import com.lanclip.app.camera.BrushGeometry
import com.lanclip.app.camera.BrushStroke
import com.lanclip.app.camera.CropDragHandle
import com.lanclip.app.camera.CropEditSnapshot
import com.lanclip.app.camera.CropGeometry
import com.lanclip.app.camera.NormalizedCropRect
import com.lanclip.app.camera.NormalizedPoint
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private enum class BrushSamplerMode {
    NONE,
    MATCH_PAPER,
    EXACT_PICKER,
}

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
    status: ConnectionStatus,
    micPermissionDenied: Boolean,
    cameraPermissionDenied: Boolean,
    feedbackMessage: String?,
    onStartRecording: () -> Unit,
    onStopRecording: () -> Unit,
    onDiscardRecording: () -> Unit,
    brushColorArgb: Int = BrushGeometry.PRESET_COLORS_ARGB.first(),
    isPaperColorActive: Boolean = false,
    customColorsArgb: List<Int> = emptyList(),
    onSelectBrushColor: (Int, Boolean, List<Int>) -> Unit = { _, _, _ -> },
    onConfirmCrop: () -> Unit,
    onCancelCrop: () -> Unit,
    onOpenQrScan: () -> Unit,
    onOpenAppSettings: () -> Unit,
) {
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

    // Held by the view model, so a theme or font change does not erase the edits.
    val editor = pendingCrop.editor
    var cropRect by editor::cropRect
    var rotationDegrees by editor::rotationDegrees
    var strokes by editor::strokes
    var undoStack by editor::undoStack

    // Brush always starts disabled on every newly opened photo; last selected color comes from props.
    var isBrushMode by remember(pendingCrop.id) { mutableStateOf(false) }
    var samplerMode by remember(pendingCrop.id) { mutableStateOf(BrushSamplerMode.NONE) }
    var sliderPosition by remember(pendingCrop.id) {
        mutableFloatStateOf(
            BrushGeometry.screenWidthFractionToSlider(BrushGeometry.DEFAULT_SCREEN_WIDTH_FRACTION),
        )
    }
    var isAdjustingSize by remember(pendingCrop.id) { mutableStateOf(false) }
    var zoomScale by remember(pendingCrop.id) { mutableFloatStateOf(BrushGeometry.MIN_ZOOM) }
    var panOffset by remember(pendingCrop.id) { mutableStateOf(Offset.Zero) }

    val activePoints = remember(pendingCrop.id) { mutableStateListOf<NormalizedPoint>() }
    var activeColorArgb by remember(pendingCrop.id) { mutableIntStateOf(brushColorArgb) }
    var activeWidthFraction by remember(pendingCrop.id) {
        mutableFloatStateOf(BrushGeometry.DEFAULT_SCREEN_WIDTH_FRACTION)
    }
    var isStrokeActive by remember(pendingCrop.id) { mutableStateOf(false) }
    var eyedropperTouchPos by remember(pendingCrop.id) { mutableStateOf<Offset?>(null) }
    var eyedropperPreviewColorArgb by remember(pendingCrop.id) { mutableStateOf<Int?>(null) }
    val strokePath = remember { Path() }

    val brushScreenWidthFraction = BrushGeometry.sliderToScreenWidthFraction(sliderPosition)
    val imageBitmap = remember(pendingCrop.id, bitmap) { bitmap?.asImageBitmap() }
    val (effWidth, effHeight) = if (imageBitmap != null) {
        CropGeometry.rotatedDimensions(imageBitmap.width, imageBitmap.height, rotationDegrees)
    } else {
        0 to 0
    }
    val canUndo = undoStack.isNotEmpty()
    val canReset = (!cropRect.isFull) || (rotationDegrees != 0) || strokes.isNotEmpty()
    val showCropControls = bitmap != null && (!audioEnabled || cropEnabled)

    val delivery = pendingCrop.delivery
    val needsRetry = pendingCrop.needsRetry
    var confirmDiscard by remember(pendingCrop.id) { mutableStateOf(false) }
    val requestClose = { if (needsRetry) confirmDiscard = true else onCancelCrop() }

    BackHandler(enabled = !isSending) {
        when {
            samplerMode != BrushSamplerMode.NONE -> {
                samplerMode = BrushSamplerMode.NONE
                eyedropperTouchPos = null
                eyedropperPreviewColorArgb = null
            }
            isBrushMode -> {
                isBrushMode = false
                isAdjustingSize = false
                zoomScale = BrushGeometry.MIN_ZOOM
                panOffset = Offset.Zero
            }
            else -> requestClose()
        }
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard this item?") },
            text = { Text("It was not confirmed by your PC. Discarding removes it from this phone.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDiscard = false
                        onCancelCrop()
                    },
                ) { Text("Discard") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = false }) { Text("Keep") }
            },
        )
    }

    val density = LocalDensity.current
    val cornerHitRadiusPx = with(density) { 42.dp.toPx() }
    val edgeHitRadiusPx = with(density) { 32.dp.toPx() }
    val minCornerHitRadiusPx = with(density) { 22.dp.toPx() }
    val minEdgeHitRadiusPx = with(density) { 16.dp.toPx() }
    val tightCropThresholdPx = with(density) { 120.dp.toPx() }
    val cropHandleInsetPx = with(density) { 12.dp.toPx() }
    val bubbleOffsetPx = with(density) { 56.dp.toPx() }
    val bubbleTopFlipPx = with(density) { 78.dp.toPx() }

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
                    onClick = requestClose,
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
                        undoStack = BrushGeometry.pushUndoSnapshot(
                            stack = undoStack,
                            snapshot = CropEditSnapshot(cropRect, rotationDegrees, strokes),
                        )
                        activePoints.clear()
                        isStrokeActive = false
                        cropRect = NormalizedCropRect.FULL
                        rotationDegrees = 0
                        strokes = emptyList()
                        zoomScale = BrushGeometry.MIN_ZOOM
                        panOffset = Offset.Zero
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
                    .padding(vertical = 8.dp)
                    .clipToBounds(),
                contentAlignment = Alignment.Center,
            ) {
                val containerW = constraints.maxWidth.toFloat()
                val containerH = constraints.maxHeight.toFloat()
                val (viewportRect, fullImageRect) = when {
                    isBrushMode && showCropControls && !cropRect.isFull -> {
                        computeCropViewportRects(
                            containerWidth = containerW,
                            containerHeight = containerH,
                            rotatedImageWidth = effWidth.toFloat(),
                            rotatedImageHeight = effHeight.toFloat(),
                            cropRect = cropRect,
                        )
                    }
                    showCropControls && !isBrushMode -> {
                        // Inset Crop mode slightly so all 8 handles stay unclipped and clear of edge-back gestures.
                        val insetW = (containerW - cropHandleInsetPx * 2f).coerceAtLeast(1f)
                        val insetH = (containerH - cropHandleInsetPx * 2f).coerceAtLeast(1f)
                        val fitted = computeFittedImageRect(
                            containerWidth = insetW,
                            containerHeight = insetH,
                            bitmapWidth = effWidth.toFloat(),
                            bitmapHeight = effHeight.toFloat(),
                        ).translate(cropHandleInsetPx, cropHandleInsetPx)
                        fitted to fitted
                    }
                    else -> {
                        val fitted = computeFittedImageRect(
                            containerWidth = containerW,
                            containerHeight = containerH,
                            bitmapWidth = effWidth.toFloat(),
                            bitmapHeight = effHeight.toFloat(),
                        )
                        fitted to fitted
                    }
                }

                val latestViewportRect by rememberUpdatedState(viewportRect)
                val latestFullImageRect by rememberUpdatedState(fullImageRect)
                val latestContainerW by rememberUpdatedState(containerW)
                val latestContainerH by rememberUpdatedState(containerH)
                val latestZoom by rememberUpdatedState(zoomScale)
                val latestPan by rememberUpdatedState(panOffset)
                val latestRotation by rememberUpdatedState(rotationDegrees)
                val latestCropRect by rememberUpdatedState(cropRect)
                val latestStrokes by rememberUpdatedState(strokes)
                val latestUndoStack by rememberUpdatedState(undoStack)
                val latestBrushColor by rememberUpdatedState(brushColorArgb)
                val latestCustomColors by rememberUpdatedState(customColorsArgb)
                val latestSamplerMode by rememberUpdatedState(samplerMode)
                val latestScreenBrushFrac by rememberUpdatedState(brushScreenWidthFraction)
                val latestOnSelectColor by rememberUpdatedState(onSelectBrushColor)

                // Re-clamp panOffset whenever viewport bounds change (e.g. Undo restoring cropRect or resize).
                LaunchedEffect(viewportRect, containerW, containerH, zoomScale) {
                    val clamped = clampPanOffset(
                        rawPan = panOffset,
                        zoomScale = zoomScale,
                        fittedRect = viewportRect,
                        containerW = containerW,
                        containerH = containerH,
                    )
                    if (clamped != panOffset) {
                        panOffset = clamped
                    }
                }

                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .clipToBounds()
                        .semantics { contentDescription = "Captured image preview" }
                        .then(
                            when {
                                isBrushMode && !isSending -> {
                                    Modifier.pointerInput(pendingCrop.id, "brush") {
                                        awaitEachGesture {
                                            val down = awaitFirstDown(requireUnconsumed = false)
                                            val vpRect = latestViewportRect
                                            val imgRect = latestFullImageRect
                                            if (vpRect.width <= 1f || vpRect.height <= 1f ||
                                                imgRect.width <= 1f || imgRect.height <= 1f
                                            ) {
                                                return@awaitEachGesture
                                            }
                                            val modeAtDown = latestSamplerMode
                                            if (modeAtDown != BrushSamplerMode.NONE) {
                                                var lastSampled: Int? = null
                                                try {
                                                    val (pt, inside) = screenToUnrotatedNormalized(
                                                        touch = down.position,
                                                        viewportRect = vpRect,
                                                        fullImageRect = imgRect,
                                                        zoomScale = latestZoom,
                                                        panOffset = latestPan,
                                                        rotationDegrees = latestRotation,
                                                    )
                                                    if (inside) {
                                                        lastSampled = sampleBitmapColor(bitmap, pt, modeAtDown)
                                                        eyedropperTouchPos = down.position
                                                        eyedropperPreviewColorArgb = lastSampled
                                                    }
                                                    down.consume()
                                                    while (true) {
                                                        val event = awaitPointerEvent()
                                                        val pressed = event.changes.filter { it.pressed }
                                                        if (pressed.isEmpty()) break
                                                        val p = pressed.first()
                                                        val (movePt, moveInside) = screenToUnrotatedNormalized(
                                                            touch = p.position,
                                                            viewportRect = latestViewportRect,
                                                            fullImageRect = latestFullImageRect,
                                                            zoomScale = latestZoom,
                                                            panOffset = latestPan,
                                                            rotationDegrees = latestRotation,
                                                        )
                                                        if (moveInside) {
                                                            lastSampled = sampleBitmapColor(bitmap, movePt, modeAtDown)
                                                            eyedropperTouchPos = p.position
                                                            eyedropperPreviewColorArgb = lastSampled
                                                        }
                                                        p.consume()
                                                    }
                                                    val picked = lastSampled
                                                    if (picked != null) {
                                                        if (modeAtDown == BrushSamplerMode.MATCH_PAPER) {
                                                            latestOnSelectColor(picked, true, latestCustomColors)
                                                        } else {
                                                            val updated = if (picked in BrushGeometry.PRESET_COLORS_ARGB) {
                                                                latestCustomColors
                                                            } else {
                                                                BrushGeometry.addCustomColor(
                                                                    existing = latestCustomColors,
                                                                    colorArgb = picked,
                                                                )
                                                            }
                                                            latestOnSelectColor(picked, false, updated)
                                                        }
                                                        samplerMode = BrushSamplerMode.NONE
                                                    }
                                                } finally {
                                                    eyedropperTouchPos = null
                                                    eyedropperPreviewColorArgb = null
                                                }
                                                return@awaitEachGesture
                                            }

                                            // Unified brush drawing (1 finger) + pinch-zoom/pan (2+ fingers) inside crop viewport
                                            var hadMultiTouch = false
                                            var startedStroke = false
                                            try {
                                                val (startPt, insideStart) = screenToUnrotatedNormalized(
                                                    touch = down.position,
                                                    viewportRect = vpRect,
                                                    fullImageRect = imgRect,
                                                    zoomScale = latestZoom,
                                                    panOffset = latestPan,
                                                    rotationDegrees = latestRotation,
                                                )
                                                if (insideStart && latestStrokes.size < BrushGeometry.MAX_STROKES) {
                                                    val vpMin = min(vpRect.width, vpRect.height)
                                                    val imgMin = min(imgRect.width, imgRect.height).coerceAtLeast(1f)
                                                    val viewportToFullRatio = vpMin / imgMin
                                                    activePoints.clear()
                                                    activePoints.add(startPt)
                                                    activeColorArgb = latestBrushColor or 0xFF000000.toInt()
                                                    activeWidthFraction = BrushGeometry.screenToCanvasWidthFraction(
                                                        screenWidthFraction = latestScreenBrushFrac,
                                                        zoomScale = latestZoom,
                                                        viewportToFullRatio = viewportToFullRatio,
                                                    )
                                                    isStrokeActive = true
                                                    startedStroke = true
                                                }
                                                down.consume()

                                                while (true) {
                                                    val event = awaitPointerEvent()
                                                    val pressed = event.changes.filter { it.pressed }
                                                    if (pressed.isEmpty()) break

                                                    if (pressed.size >= 2) {
                                                        if (!hadMultiTouch) {
                                                            // Cancel any accidental starting dot before pinch-zooming
                                                            activePoints.clear()
                                                            isStrokeActive = false
                                                            startedStroke = false
                                                            hadMultiTouch = true
                                                        }
                                                        val zoomChange = BrushGeometry.sanitizeZoomChange(event.calculateZoom())
                                                        val rawPanChange = event.calculatePan()
                                                        val panChange = if (rawPanChange.x.isFinite() && rawPanChange.y.isFinite()) {
                                                            rawPanChange
                                                        } else {
                                                            Offset.Zero
                                                        }
                                                        val centroid = event.calculateCentroid(useCurrent = true)
                                                        val curZoom = latestZoom.coerceIn(
                                                            BrushGeometry.MIN_ZOOM,
                                                            BrushGeometry.MAX_ZOOM,
                                                        )
                                                        val newZoom = (curZoom * zoomChange).coerceIn(
                                                            BrushGeometry.MIN_ZOOM,
                                                            BrushGeometry.MAX_ZOOM,
                                                        )
                                                        val effectiveZoom = newZoom / curZoom
                                                        val curVp = latestViewportRect
                                                        val c = curVp.center
                                                        val safeCentroid = if (centroid.x.isFinite() && centroid.y.isFinite()) {
                                                            centroid
                                                        } else {
                                                            c
                                                        }
                                                        val relCentroid = safeCentroid - c
                                                        val rawPan = (latestPan - relCentroid) * effectiveZoom +
                                                            relCentroid + panChange
                                                        zoomScale = newZoom
                                                        panOffset = clampPanOffset(
                                                            rawPan = rawPan,
                                                            zoomScale = newZoom,
                                                            fittedRect = curVp,
                                                            containerW = latestContainerW,
                                                            containerH = latestContainerH,
                                                        )
                                                        event.changes.forEach { it.consume() }
                                                    } else if (!hadMultiTouch && startedStroke) {
                                                        val p = pressed.first()
                                                        val curVp = latestViewportRect
                                                        val curImg = latestFullImageRect
                                                        val (nextPt, _) = screenToUnrotatedNormalized(
                                                            touch = p.position,
                                                            viewportRect = curVp,
                                                            fullImageRect = curImg,
                                                            zoomScale = latestZoom,
                                                            panOffset = latestPan,
                                                            rotationDegrees = latestRotation,
                                                        )
                                                        val vpMin = min(curVp.width, curVp.height).coerceAtLeast(1f)
                                                        val imgMin = min(curImg.width, curImg.height).coerceAtLeast(1f)
                                                        val effectiveZoom = latestZoom * (imgMin / vpMin)
                                                        val last = activePoints.lastOrNull()
                                                        if (activePoints.size < BrushGeometry.MAX_POINTS_PER_STROKE &&
                                                            (last == null || BrushGeometry.shouldAppendPoint(last, nextPt, effectiveZoom))
                                                        ) {
                                                            activePoints.add(nextPt)
                                                        }
                                                        p.consume()
                                                    }
                                                }

                                                if (!hadMultiTouch && startedStroke && activePoints.isNotEmpty() &&
                                                    latestStrokes.size < BrushGeometry.MAX_STROKES
                                                ) {
                                                    val snapshot = CropEditSnapshot(
                                                        cropRect = latestCropRect,
                                                        rotationDegrees = latestRotation,
                                                        strokes = latestStrokes,
                                                    )
                                                    undoStack = BrushGeometry.pushUndoSnapshot(latestUndoStack, snapshot)
                                                    val committed = BrushStroke(
                                                        points = activePoints.toList(),
                                                        colorArgb = activeColorArgb,
                                                        widthFraction = activeWidthFraction,
                                                    )
                                                    strokes = latestStrokes + committed
                                                }
                                            } finally {
                                                activePoints.clear()
                                                isStrokeActive = false
                                            }
                                        }
                                    }
                                }
                                showCropControls && !isSending -> {
                                    Modifier.pointerInput(pendingCrop.id, "crop") {
                                        var activeHandle = CropDragHandle.NONE
                                        var dragStartSnapshot: CropEditSnapshot? = null
                                        detectDragGestures(
                                            onDragStart = { startOffset ->
                                                val rect = latestFullImageRect
                                                if (rect.width <= 1f || rect.height <= 1f) {
                                                    activeHandle = CropDragHandle.NONE
                                                    return@detectDragGestures
                                                }
                                                activeHandle = hitTestCropHandle(
                                                    touch = startOffset,
                                                    imageRect = rect,
                                                    cropRect = latestCropRect,
                                                    cornerRadiusPx = cornerHitRadiusPx,
                                                    edgeRadiusPx = edgeHitRadiusPx,
                                                    minCornerRadiusPx = minCornerHitRadiusPx,
                                                    minEdgeRadiusPx = minEdgeHitRadiusPx,
                                                    tightCropThresholdPx = tightCropThresholdPx,
                                                )
                                                if (activeHandle != CropDragHandle.NONE) {
                                                    dragStartSnapshot = CropEditSnapshot(
                                                        cropRect = latestCropRect,
                                                        rotationDegrees = latestRotation,
                                                        strokes = latestStrokes,
                                                    )
                                                }
                                            },
                                            onDragEnd = {
                                                val start = dragStartSnapshot
                                                if (start != null && latestCropRect != start.cropRect) {
                                                    undoStack = BrushGeometry.pushUndoSnapshot(latestUndoStack, start)
                                                }
                                                dragStartSnapshot = null
                                                activeHandle = CropDragHandle.NONE
                                            },
                                            onDragCancel = {
                                                val start = dragStartSnapshot
                                                if (start != null && latestCropRect != start.cropRect) {
                                                    undoStack = BrushGeometry.pushUndoSnapshot(latestUndoStack, start)
                                                }
                                                dragStartSnapshot = null
                                                activeHandle = CropDragHandle.NONE
                                            },
                                            onDrag = { change, dragAmount ->
                                                val rect = latestFullImageRect
                                                if (activeHandle != CropDragHandle.NONE && rect.width > 1f && rect.height > 1f) {
                                                    change.consume()
                                                    val dxNorm = dragAmount.x / rect.width
                                                    val dyNorm = dragAmount.y / rect.height
                                                    cropRect = CropGeometry.applyDrag(
                                                        rect = latestCropRect,
                                                        handle = activeHandle,
                                                        deltaNormX = dxNorm,
                                                        deltaNormY = dyNorm,
                                                    )
                                                }
                                            },
                                        )
                                    }
                                }
                                else -> Modifier
                            },
                        ),
                ) {
                    if (viewportRect.width <= 1f || viewportRect.height <= 1f ||
                        fullImageRect.width <= 1f || fullImageRect.height <= 1f
                    ) {
                        return@Canvas
                    }

                    withTransform({
                        translate(left = panOffset.x, top = panOffset.y)
                        scale(scaleX = zoomScale, scaleY = zoomScale, pivot = viewportRect.center)
                    }) {
                        clipRect(
                            left = viewportRect.left,
                            top = viewportRect.top,
                            right = viewportRect.right,
                            bottom = viewportRect.bottom,
                        ) {
                            withTransform({
                                rotate(
                                    degrees = rotationDegrees.toFloat(),
                                    pivot = fullImageRect.center,
                                )
                            }) {
                                val drawW = if (rotationDegrees % 180 != 0) fullImageRect.height else fullImageRect.width
                                val drawH = if (rotationDegrees % 180 != 0) fullImageRect.width else fullImageRect.height
                                val dstLeft = fullImageRect.center.x - drawW / 2f
                                val dstTop = fullImageRect.center.y - drawH / 2f

                                clipRect(
                                    left = dstLeft,
                                    top = dstTop,
                                    right = dstLeft + drawW,
                                    bottom = dstTop + drawH,
                                ) {
                                    drawImage(
                                        image = imageBitmap,
                                        dstOffset = IntOffset(dstLeft.roundToInt(), dstTop.roundToInt()),
                                        dstSize = IntSize(
                                            drawW.roundToInt().coerceAtLeast(1),
                                            drawH.roundToInt().coerceAtLeast(1),
                                        ),
                                    )
                                    for (stroke in strokes) {
                                        drawNormalizedStroke(
                                            points = stroke.points,
                                            colorArgb = stroke.colorArgb,
                                            widthFraction = stroke.widthFraction,
                                            dstLeft = dstLeft,
                                            dstTop = dstTop,
                                            drawW = drawW,
                                            drawH = drawH,
                                            reusablePath = strokePath,
                                        )
                                    }
                                    if (isStrokeActive && activePoints.isNotEmpty()) {
                                        drawNormalizedStroke(
                                            points = activePoints,
                                            colorArgb = activeColorArgb,
                                            widthFraction = activeWidthFraction,
                                            dstLeft = dstLeft,
                                            dstTop = dstTop,
                                            drawW = drawW,
                                            drawH = drawH,
                                            reusablePath = strokePath,
                                        )
                                    }
                                }
                            }
                        }

                        if (showCropControls) {
                            if (isBrushMode) {
                                if (!cropRect.isFull) {
                                    drawRect(
                                        color = Color(0xFF2DD4BF).copy(alpha = 0.55f),
                                        topLeft = Offset(viewportRect.left, viewportRect.top),
                                        size = Size(viewportRect.width, viewportRect.height),
                                        style = Stroke(width = 1.dp.toPx() / zoomScale),
                                    )
                                }
                            } else {
                                val cLeft = fullImageRect.left + cropRect.left * fullImageRect.width
                                val cTop = fullImageRect.top + cropRect.top * fullImageRect.height
                                val cRight = fullImageRect.left + cropRect.right * fullImageRect.width
                                val cBottom = fullImageRect.top + cropRect.bottom * fullImageRect.height
                                val cW = cRight - cLeft
                                val cH = cBottom - cTop

                                val scrimColor = Color(0x9E000000)
                                if (cTop > fullImageRect.top) {
                                    drawRect(scrimColor, Offset(fullImageRect.left, fullImageRect.top), Size(fullImageRect.width, cTop - fullImageRect.top))
                                }
                                if (cBottom < fullImageRect.bottom) {
                                    drawRect(scrimColor, Offset(fullImageRect.left, cBottom), Size(fullImageRect.width, fullImageRect.bottom - cBottom))
                                }
                                if (cLeft > fullImageRect.left) {
                                    drawRect(scrimColor, Offset(fullImageRect.left, cTop), Size(cLeft - fullImageRect.left, cH))
                                }
                                if (cRight < fullImageRect.right) {
                                    drawRect(scrimColor, Offset(cRight, cTop), Size(fullImageRect.right - cRight, cH))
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

                                val bracketLen = min(32.dp.toPx(), min(cW, cH) * 0.38f)
                                val edgeBarHalf = min(22.dp.toPx(), min(cW, cH) * 0.24f)
                                val midX = (cLeft + cRight) / 2f
                                val midY = (cTop + cBottom) / 2f
                                val haloColor = Color(0x80090D16)
                                val haloStroke = 7.dp.toPx()
                                val handleStroke = 5.dp.toPx()
                                fun drawHandles(color: Color, strokeWidth: Float) {
                                    drawLine(color, Offset(cLeft, cTop), Offset(cLeft + bracketLen, cTop), strokeWidth, StrokeCap.Round)
                                    drawLine(color, Offset(cLeft, cTop), Offset(cLeft, cTop + bracketLen), strokeWidth, StrokeCap.Round)
                                    drawLine(color, Offset(cRight, cTop), Offset(cRight - bracketLen, cTop), strokeWidth, StrokeCap.Round)
                                    drawLine(color, Offset(cRight, cTop), Offset(cRight, cTop + bracketLen), strokeWidth, StrokeCap.Round)
                                    drawLine(color, Offset(cLeft, cBottom), Offset(cLeft + bracketLen, cBottom), strokeWidth, StrokeCap.Round)
                                    drawLine(color, Offset(cLeft, cBottom), Offset(cLeft, cBottom - bracketLen), strokeWidth, StrokeCap.Round)
                                    drawLine(color, Offset(cRight, cBottom), Offset(cRight - bracketLen, cBottom), strokeWidth, StrokeCap.Round)
                                    drawLine(color, Offset(cRight, cBottom), Offset(cRight, cBottom - bracketLen), strokeWidth, StrokeCap.Round)
                                    drawLine(color, Offset(midX - edgeBarHalf, cTop), Offset(midX + edgeBarHalf, cTop), strokeWidth, StrokeCap.Round)
                                    drawLine(color, Offset(midX - edgeBarHalf, cBottom), Offset(midX + edgeBarHalf, cBottom), strokeWidth, StrokeCap.Round)
                                    drawLine(color, Offset(cLeft, midY - edgeBarHalf), Offset(cLeft, midY + edgeBarHalf), strokeWidth, StrokeCap.Round)
                                    drawLine(color, Offset(cRight, midY - edgeBarHalf), Offset(cRight, midY + edgeBarHalf), strokeWidth, StrokeCap.Round)
                                }
                                drawHandles(haloColor, haloStroke)
                                drawHandles(borderColor, handleStroke)
                            }
                        }
                    }

                    // Screen-space live double-ring preview while dragging brush thickness slider
                    if (isAdjustingSize) {
                        val previewDiameterPx = brushScreenWidthFraction * min(viewportRect.width, viewportRect.height)
                        val radiusPx = (previewDiameterPx / 2f).coerceAtLeast(3.dp.toPx())
                        val center = Offset(size.width / 2f, size.height / 2f)
                        val previewColor = Color(brushColorArgb or 0xFF000000.toInt())
                        drawCircle(color = previewColor.copy(alpha = 0.55f), radius = radiusPx, center = center)
                        drawCircle(
                            color = Color(0xB30F172A),
                            radius = radiusPx + 1.5.dp.toPx(),
                            center = center,
                            style = Stroke(width = 2.dp.toPx()),
                        )
                        drawCircle(
                            color = Color.White,
                            radius = radiusPx,
                            center = center,
                            style = Stroke(width = 1.5.dp.toPx()),
                        )
                    }

                    // Floating offset swatch bubble while using Match Paper or '+' color picker
                    val touchPos = eyedropperTouchPos
                    val sampledArgb = eyedropperPreviewColorArgb
                    if (samplerMode != BrushSamplerMode.NONE && touchPos != null && sampledArgb != null) {
                        val bubbleAbove = touchPos.y >= bubbleTopFlipPx
                        val bubbleCenter = Offset(
                            x = touchPos.x.coerceIn(28.dp.toPx(), size.width - 28.dp.toPx()),
                            y = if (bubbleAbove) touchPos.y - bubbleOffsetPx else touchPos.y + bubbleOffsetPx,
                        )
                        val sampledColor = Color(sampledArgb or 0xFF000000.toInt())
                        val tealRing = Color(0xFF2DD4BF)
                        drawCircle(color = Color.White, radius = 8.dp.toPx(), center = touchPos, style = Stroke(2.dp.toPx()))
                        drawCircle(color = Color(0xFF0F172A), radius = 10.dp.toPx(), center = touchPos, style = Stroke(1.5.dp.toPx()))
                        drawCircle(color = Color(0xFF0F172A), radius = 25.dp.toPx(), center = bubbleCenter)
                        drawCircle(color = sampledColor, radius = 22.dp.toPx(), center = bubbleCenter)
                        drawCircle(color = tealRing, radius = 22.dp.toPx(), center = bubbleCenter, style = Stroke(2.5.dp.toPx()))
                        val connectorTop = if (bubbleAbove) bubbleCenter.y + 24.dp.toPx() else touchPos.y + 10.dp.toPx()
                        val connectorBottom = if (bubbleAbove) touchPos.y - 10.dp.toPx() else bubbleCenter.y - 24.dp.toPx()
                        if (connectorBottom > connectorTop) {
                            drawRoundRect(
                                color = tealRing.copy(alpha = 0.7f),
                                topLeft = Offset(bubbleCenter.x - 1.dp.toPx(), connectorTop),
                                size = Size(2.dp.toPx(), connectorBottom - connectorTop),
                                cornerRadius = CornerRadius(2f, 2f),
                            )
                        }
                    }
                }

                // Zoom reset pill (only visible while pinched in)
                if (isBrushMode && zoomScale > 1.05f) {
                    Surface(
                        color = Color(0xD90F172A),
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(10.dp)
                            .clip(RoundedCornerShape(20.dp))
                            .border(1.dp, Color(0xFF2DD4BF).copy(alpha = 0.6f), RoundedCornerShape(20.dp))
                            .clickable(role = Role.Button) {
                                zoomScale = BrushGeometry.MIN_ZOOM
                                panOffset = Offset.Zero
                            }
                            .semantics { contentDescription = "Reset zoom to fit image" },
                    ) {
                        Text(
                            text = "${String.format(Locale.US, "%.1f", zoomScale)}× • Fit",
                            color = Color(0xFF5EEAD4),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }

                // Sampler mode instruction pill
                if (samplerMode != BrushSamplerMode.NONE) {
                    val hintText = if (samplerMode == BrushSamplerMode.MATCH_PAPER) {
                        "Tap paper to match color"
                    } else {
                        "Tap image to pick exact color"
                    }
                    Surface(
                        color = Color(0xE60F172A),
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 10.dp)
                            .border(1.dp, Color(0xFF334155), RoundedCornerShape(20.dp)),
                    ) {
                        Text(
                            text = hintText,
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }

        // Bottom controls
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val failureMessage = when {
                isSending -> null
                delivery is ItemDelivery.Failed -> delivery.message
                delivery == ItemDelivery.Unconfirmed -> "Sent, but the PC did not confirm — check your PC"
                else -> null
            }
            if (failureMessage != null) {
                DeliveryFailureCard(
                    message = failureMessage,
                    status = status,
                    onOpenQrScan = onOpenQrScan,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                )
            }
            val canScanQr = status is ConnectionStatus.SessionExpired || status is ConnectionStatus.Unpaired
            val missingPermission = when {
                cameraPermissionDenied && canScanQr -> "Camera permission is off"
                micPermissionDenied && (audioEnabled || isAudioOnly) -> "Microphone permission is off"
                else -> null
            }
            if (missingPermission != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = missingPermission,
                        color = Color(0xFFFBBF24),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(onClick = onOpenAppSettings) { Text("Open Settings") }
                }
            }
            if (feedbackMessage != null && feedbackMessage != failureMessage) {
                Text(
                    text = feedbackMessage,
                    color = Color(0xFFFBBF24),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }

            if (!isAudioOnly && imageBitmap != null) {
                val (pxW, pxH) = cropRect.toPixelRect(effWidth, effHeight).let { it.width to it.height }
                Text(
                    text = "$pxW × $pxH px • ${rotationDegrees}°",
                    color = Color(0xFF94A3B8),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(bottom = 8.dp),
                )

                if (isBrushMode) {
                    CropBrushControlsCard(
                        brushColorArgb = brushColorArgb,
                        isPaperColorActive = isPaperColorActive,
                        customColorsArgb = customColorsArgb,
                        samplerMode = samplerMode,
                        sliderPosition = sliderPosition,
                        enabled = !isSending,
                        onToggleMatchPaper = {
                            activePoints.clear()
                            isStrokeActive = false
                            samplerMode = if (samplerMode == BrushSamplerMode.MATCH_PAPER) {
                                BrushSamplerMode.NONE
                            } else {
                                BrushSamplerMode.MATCH_PAPER
                            }
                            eyedropperTouchPos = null
                            eyedropperPreviewColorArgb = null
                        },
                        onToggleExactPicker = {
                            activePoints.clear()
                            isStrokeActive = false
                            samplerMode = if (samplerMode == BrushSamplerMode.EXACT_PICKER) {
                                BrushSamplerMode.NONE
                            } else {
                                BrushSamplerMode.EXACT_PICKER
                            }
                            eyedropperTouchPos = null
                            eyedropperPreviewColorArgb = null
                        },
                        onSelectPresetOrCustom = { color ->
                            activePoints.clear()
                            isStrokeActive = false
                            samplerMode = BrushSamplerMode.NONE
                            onSelectBrushColor(color, false, customColorsArgb)
                        },
                        onSliderChange = { next ->
                            sliderPosition = next
                            isAdjustingSize = true
                        },
                        onSliderChangeFinished = {
                            isAdjustingSize = false
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 10.dp),
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FilledTonalButton(
                            onClick = {
                                activePoints.clear()
                                isStrokeActive = false
                                if (isBrushMode) {
                                    isBrushMode = false
                                    samplerMode = BrushSamplerMode.NONE
                                    isAdjustingSize = false
                                    zoomScale = BrushGeometry.MIN_ZOOM
                                    panOffset = Offset.Zero
                                } else {
                                    isBrushMode = true
                                }
                            },
                            enabled = !isSending,
                            shape = RoundedCornerShape(20.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = if (isBrushMode) Color(0xFF14B8A6) else Color(0xFF1E293B),
                                contentColor = if (isBrushMode) Color(0xFF042F2E) else Color(0xFF5EEAD4),
                            ),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            modifier = Modifier
                                .height(38.dp)
                                .semantics {
                                    selected = isBrushMode
                                    contentDescription = if (isBrushMode) "Exit brush mode" else "Open brush tool"
                                },
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Brush,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(text = "Brush", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                        }

                        FilledTonalIconButton(
                            onClick = {
                                if (undoStack.isNotEmpty()) {
                                    activePoints.clear()
                                    isStrokeActive = false
                                    val prev = undoStack.last()
                                    undoStack = undoStack.dropLast(1)
                                    cropRect = prev.cropRect
                                    rotationDegrees = prev.rotationDegrees
                                    strokes = prev.strokes
                                }
                            },
                            enabled = !isSending && canUndo,
                            modifier = Modifier.size(38.dp),
                            colors = IconButtonDefaults.filledTonalIconButtonColors(
                                containerColor = Color(0xFF1E293B),
                                contentColor = Color(0xFF5EEAD4),
                                disabledContainerColor = Color(0xFF1E293B).copy(alpha = 0.55f),
                                disabledContentColor = Color(0xFF64748B),
                            ),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.Undo,
                                contentDescription = "Undo last edit",
                                modifier = Modifier.size(19.dp),
                            )
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FilledTonalButton(
                            onClick = {
                                undoStack = BrushGeometry.pushUndoSnapshot(
                                    stack = undoStack,
                                    snapshot = CropEditSnapshot(cropRect, rotationDegrees, strokes),
                                )
                                rotationDegrees = (rotationDegrees + 270) % 360
                                cropRect = cropRect.rotate90CounterClockwise()
                                zoomScale = BrushGeometry.MIN_ZOOM
                                panOffset = Offset.Zero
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
                                undoStack = BrushGeometry.pushUndoSnapshot(
                                    stack = undoStack,
                                    snapshot = CropEditSnapshot(cropRect, rotationDegrees, strokes),
                                )
                                rotationDegrees = (rotationDegrees + 90) % 360
                                cropRect = cropRect.rotate90Clockwise()
                                zoomScale = BrushGeometry.MIN_ZOOM
                                panOffset = Offset.Zero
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
                    onClick = requestClose,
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
                    Text(
                        text = if (needsRetry) "Discard" else "Cancel",
                        style = MaterialTheme.typography.titleMedium,
                    )
                }

                Button(
                    onClick = onConfirmCrop,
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
                        Text(
                            text = when (delivery) {
                                ItemDelivery.Sending -> "Sending..."
                                ItemDelivery.Queued -> "Waiting..."
                                else -> "Checking PC..."
                            },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    } else {
                        Icon(imageVector = Icons.AutoMirrored.Rounded.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (needsRetry) "Retry" else "Send to PC",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }
    }
}

/** Why the last send failed, and the way out if the pairing is the problem. */
@Composable
private fun DeliveryFailureCard(
    message: String,
    status: ConnectionStatus,
    onOpenQrScan: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = Color(0xFF451A03),
        shape = RoundedCornerShape(14.dp),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (status is ConnectionStatus.Pairing) "Pairing with ${status.host}..." else message,
                color = Color(0xFFFDE68A),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            if (status is ConnectionStatus.SessionExpired || status is ConnectionStatus.Unpaired) {
                TextButton(onClick = onOpenQrScan) { Text("Scan QR") }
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
    minCornerRadiusPx: Float,
    minEdgeRadiusPx: Float,
    tightCropThresholdPx: Float,
): CropDragHandle {
    val cLeft = imageRect.left + cropRect.left * imageRect.width
    val cTop = imageRect.top + cropRect.top * imageRect.height
    val cRight = imageRect.left + cropRect.right * imageRect.width
    val cBottom = imageRect.top + cropRect.bottom * imageRect.height
    val minSpan = min(cRight - cLeft, cBottom - cTop)
    val effectiveCornerRadius = if (minSpan < tightCropThresholdPx) {
        max(minCornerRadiusPx, min(cornerRadiusPx, minSpan * 0.38f))
    } else {
        cornerRadiusPx
    }
    val effectiveEdgeRadius = if (minSpan < tightCropThresholdPx) {
        max(minEdgeRadiusPx, min(edgeRadiusPx, minSpan * 0.28f))
    } else {
        edgeRadiusPx
    }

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
        if (d <= effectiveCornerRadius && d < bestCornerDist) {
            bestCornerDist = d
            bestCorner = handle
        }
    }
    if (bestCorner != CropDragHandle.NONE) return bestCorner

    val inVerticalRange = touch.y >= cTop - effectiveEdgeRadius && touch.y <= cBottom + effectiveEdgeRadius
    val inHorizontalRange = touch.x >= cLeft - effectiveEdgeRadius && touch.x <= cRight + effectiveEdgeRadius

    var bestEdge = CropDragHandle.NONE
    var bestEdgeDist = Float.MAX_VALUE
    fun considerEdge(handle: CropDragHandle, dist: Float) {
        if (dist <= effectiveEdgeRadius && dist < bestEdgeDist) {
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

@Composable
private fun CropBrushControlsCard(
    brushColorArgb: Int,
    isPaperColorActive: Boolean,
    customColorsArgb: List<Int>,
    samplerMode: BrushSamplerMode,
    sliderPosition: Float,
    enabled: Boolean,
    onToggleMatchPaper: () -> Unit,
    onToggleExactPicker: () -> Unit,
    onSelectPresetOrCustom: (Int) -> Unit,
    onSliderChange: (Float) -> Unit,
    onSliderChangeFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeOpaqueArgb = brushColorArgb or 0xFF000000.toInt()
    val activeColor = Color(activeOpaqueArgb)
    val presets = BrushGeometry.PRESET_COLORS_ARGB
    val presetSelected = !isPaperColorActive && presets.any { it == activeOpaqueArgb }
    val paperFillColor = if (isPaperColorActive) activeColor else Color.Transparent
    val pipetteIconTint = when {
        samplerMode == BrushSamplerMode.MATCH_PAPER -> Color(0xFF2DD4BF)
        isPaperColorActive -> {
            val lum = 0.299f * activeColor.red + 0.587f * activeColor.green + 0.114f * activeColor.blue
            if (lum > 0.55f) Color(0xFF0F172A) else Color.White
        }
        else -> Color(0xFF5EEAD4)
    }

    Surface(
        color = Color(0xFF111827),
        shape = RoundedCornerShape(20.dp),
        modifier = modifier.border(1.dp, Color(0xFF1E293B), RoundedCornerShape(20.dp)),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Smart Match Paper pipette (11x11 patch, 85th-percentile luminance)
                val paperHighlighted = samplerMode == BrushSamplerMode.MATCH_PAPER || isPaperColorActive
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(if (paperHighlighted) Color(0xFF134E4A) else Color(0xFF1E293B))
                        .border(
                            width = if (paperHighlighted) 2.dp else 1.dp,
                            color = if (paperHighlighted) Color(0xFF2DD4BF) else Color(0xFF334155),
                            shape = CircleShape,
                        )
                        .clickable(enabled = enabled, role = Role.Button, onClick = onToggleMatchPaper)
                        .semantics {
                            selected = paperHighlighted
                            contentDescription = "Match paper color"
                        },
                ) {
                    if (isPaperColorActive && samplerMode != BrushSamplerMode.MATCH_PAPER) {
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .background(paperFillColor),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Colorize,
                                contentDescription = null,
                                tint = pipetteIconTint,
                                modifier = Modifier.size(13.dp),
                            )
                        }
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Colorize,
                            contentDescription = null,
                            tint = pipetteIconTint,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                // 4 preset swatches: White (whitener) + Uni-ball Air Micro Black, Blue, Red
                presets.forEachIndexed { idx, argb ->
                    val selected = !isPaperColorActive && samplerMode == BrushSamplerMode.NONE &&
                        activeOpaqueArgb == argb
                    val isDarkPreset = idx == 1 // Black needs slightly brighter outline on dark card
                    val label = when (idx) {
                        0 -> "White brush"
                        1 -> "Black brush"
                        2 -> "Blue brush"
                        else -> "Red brush"
                    }
                    ColorSwatchCircle(
                        color = Color(argb),
                        selected = selected,
                        borderColor = if (isDarkPreset) Color(0xFF64748B) else Color(0xFF475569),
                        borderWidthDp = if (isDarkPreset) 1.5f else 1f,
                        enabled = enabled,
                        description = label,
                        onClick = { onSelectPresetOrCustom(argb) },
                    )
                }

                // Up to 2 custom swatches picked via '+'
                customColorsArgb.forEachIndexed { idx, argb ->
                    val selected = !isPaperColorActive && !presetSelected &&
                        samplerMode == BrushSamplerMode.NONE && activeOpaqueArgb == argb
                    val swatchColor = Color(argb)
                    val lum = 0.299f * swatchColor.red + 0.587f * swatchColor.green + 0.114f * swatchColor.blue
                    ColorSwatchCircle(
                        color = swatchColor,
                        selected = selected,
                        borderColor = if (lum < 0.2f) Color(0xFF64748B) else Color(0xFF475569),
                        borderWidthDp = if (lum < 0.2f) 1.5f else 1f,
                        enabled = enabled,
                        description = "Custom color ${idx + 1}",
                        onClick = { onSelectPresetOrCustom(argb) },
                    )
                }

                // '+' exact color picker from image (3x3 median luminance)
                val pickerActive = samplerMode == BrushSamplerMode.EXACT_PICKER
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(if (pickerActive) Color(0xFF134E4A) else Color(0xFF1E293B))
                        .border(
                            width = if (pickerActive) 2.dp else 1.dp,
                            color = if (pickerActive) Color(0xFF2DD4BF) else Color(0xFF334155),
                            shape = CircleShape,
                        )
                        .clickable(enabled = enabled, role = Role.Button, onClick = onToggleExactPicker)
                        .semantics {
                            selected = pickerActive
                            contentDescription = "Pick exact color from image"
                        },
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = null,
                        tint = if (pickerActive) Color(0xFF2DD4BF) else Color(0xFF5EEAD4),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF1E293B)),
                ) {
                    val dotDp = (6f + sliderPosition * 20f).dp
                    Box(
                        modifier = Modifier
                            .size(dotDp)
                            .clip(CircleShape)
                            .background(activeColor)
                            .border(0.75.dp, Color(0xFF64748B), CircleShape),
                    )
                }

                Slider(
                    value = sliderPosition,
                    onValueChange = onSliderChange,
                    onValueChangeFinished = onSliderChangeFinished,
                    enabled = enabled,
                    colors = SliderDefaults.colors(
                        thumbColor = Color(0xFF5EEAD4),
                        activeTrackColor = Color(0xFF2DD4BF),
                        inactiveTrackColor = Color(0xFF334155),
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(40.dp)
                        .semantics { contentDescription = "Brush thickness" },
                )

                Text(
                    text = when {
                        sliderPosition < 0.35f -> "Fine"
                        sliderPosition < 0.7f -> "Med"
                        else -> "Wide"
                    },
                    color = Color(0xFF94A3B8),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.width(30.dp),
                    textAlign = TextAlign.End,
                )
            }
        }
    }
}

@Composable
private fun ColorSwatchCircle(
    color: Color,
    selected: Boolean,
    borderColor: Color,
    borderWidthDp: Float,
    enabled: Boolean,
    description: String,
    onClick: () -> Unit,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(38.dp)
            .clip(CircleShape)
            .border(
                width = if (selected) 2.dp else 0.dp,
                color = if (selected) Color(0xFF2DD4BF) else Color.Transparent,
                shape = CircleShape,
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics {
                this.selected = selected
                contentDescription = description
            },
    ) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(color)
                .border(borderWidthDp.dp, borderColor, CircleShape),
        )
    }
}

private fun computeCropViewportRects(
    containerWidth: Float,
    containerHeight: Float,
    rotatedImageWidth: Float,
    rotatedImageHeight: Float,
    cropRect: NormalizedCropRect,
): Pair<Rect, Rect> {
    val cropW = (rotatedImageWidth * cropRect.width).coerceAtLeast(1f)
    val cropH = (rotatedImageHeight * cropRect.height).coerceAtLeast(1f)
    val viewportRect = computeFittedImageRect(
        containerWidth = containerWidth,
        containerHeight = containerHeight,
        bitmapWidth = cropW,
        bitmapHeight = cropH,
    )
    if (cropRect.isFull || viewportRect.width <= 0f || viewportRect.height <= 0f) {
        return viewportRect to viewportRect
    }
    val fullW = viewportRect.width / cropRect.width.coerceAtLeast(0.001f)
    val fullH = viewportRect.height / cropRect.height.coerceAtLeast(0.001f)
    val fullLeft = viewportRect.left - cropRect.left * fullW
    val fullTop = viewportRect.top - cropRect.top * fullH
    return viewportRect to Rect(fullLeft, fullTop, fullLeft + fullW, fullTop + fullH)
}

private fun clampPanOffset(
    rawPan: Offset,
    zoomScale: Float,
    fittedRect: Rect,
    containerW: Float,
    containerH: Float,
): Offset {
    val halfW = fittedRect.width * zoomScale / 2f
    val halfH = fittedRect.height * zoomScale / 2f
    val maxPanX = (halfW - containerW / 2f).coerceAtLeast(0f)
    val maxPanY = (halfH - containerH / 2f).coerceAtLeast(0f)
    return Offset(
        x = rawPan.x.coerceIn(-maxPanX, maxPanX),
        y = rawPan.y.coerceIn(-maxPanY, maxPanY),
    )
}

private fun screenToUnrotatedNormalized(
    touch: Offset,
    viewportRect: Rect,
    fullImageRect: Rect,
    zoomScale: Float,
    panOffset: Offset,
    rotationDegrees: Int,
): Pair<NormalizedPoint, Boolean> {
    val vc = viewportRect.center
    val unzoomedX = (touch.x - panOffset.x - vc.x) / zoomScale + vc.x
    val unzoomedY = (touch.y - panOffset.y - vc.y) / zoomScale + vc.y
    val inside = unzoomedX in viewportRect.left..viewportRect.right &&
        unzoomedY in viewportRect.top..viewportRect.bottom
    val rx = ((unzoomedX - fullImageRect.left) / fullImageRect.width).coerceIn(0f, 1f)
    val ry = ((unzoomedY - fullImageRect.top) / fullImageRect.height).coerceIn(0f, 1f)
    return BrushGeometry.unrotatePoint(rx, ry, rotationDegrees) to inside
}

private fun sampleBitmapColor(
    bitmap: Bitmap,
    normPoint: NormalizedPoint,
    mode: BrushSamplerMode,
): Int {
    if (bitmap.isRecycled || bitmap.config == Bitmap.Config.HARDWARE) {
        return BrushGeometry.PRESET_COLORS_ARGB.first()
    }
    val w = bitmap.width
    val h = bitmap.height
    if (w <= 0 || h <= 0) return BrushGeometry.PRESET_COLORS_ARGB.first()

    val cx = (normPoint.x * (w - 1)).roundToInt().coerceIn(0, w - 1)
    val cy = (normPoint.y * (h - 1)).roundToInt().coerceIn(0, h - 1)

    return if (mode == BrushSamplerMode.MATCH_PAPER) {
        val radius = 5
        val step = max(1, min(w, h) / 400)
        val samples = IntArray((radius * 2 + 1) * (radius * 2 + 1))
        var idx = 0
        for (dy in -radius..radius) {
            val py = (cy + dy * step).coerceIn(0, h - 1)
            for (dx in -radius..radius) {
                val px = (cx + dx * step).coerceIn(0, w - 1)
                samples[idx++] = bitmap[px, py]
            }
        }
        BrushGeometry.pickPaperColorArgb(samples)
    } else {
        val samples = IntArray(9)
        var idx = 0
        for (dy in -1..1) {
            val py = (cy + dy).coerceIn(0, h - 1)
            for (dx in -1..1) {
                val px = (cx + dx).coerceIn(0, w - 1)
                samples[idx++] = bitmap[px, py]
            }
        }
        BrushGeometry.pickExactColorArgb(samples)
    }
}

private fun DrawScope.drawNormalizedStroke(
    points: List<NormalizedPoint>,
    colorArgb: Int,
    widthFraction: Float,
    dstLeft: Float,
    dstTop: Float,
    drawW: Float,
    drawH: Float,
    reusablePath: Path,
) {
    if (points.isEmpty()) return
    val opaqueColor = Color(colorArgb or 0xFF000000.toInt())
    val strokeWidthPx = widthFraction.coerceIn(
        BrushGeometry.MIN_CANVAS_WIDTH_FRACTION,
        BrushGeometry.MAX_CANVAS_WIDTH_FRACTION,
    ) * min(drawW, drawH)

    if (points.size == 1) {
        drawCircle(
            color = opaqueColor,
            radius = strokeWidthPx / 2f,
            center = Offset(dstLeft + points[0].x * drawW, dstTop + points[0].y * drawH),
        )
        return
    }

    reusablePath.reset()
    reusablePath.moveTo(dstLeft + points[0].x * drawW, dstTop + points[0].y * drawH)
    if (points.size == 2) {
        reusablePath.lineTo(dstLeft + points[1].x * drawW, dstTop + points[1].y * drawH)
    } else {
        for (i in 1 until points.size - 1) {
            val currX = dstLeft + points[i].x * drawW
            val currY = dstTop + points[i].y * drawH
            val midX = (currX + dstLeft + points[i + 1].x * drawW) / 2f
            val midY = (currY + dstTop + points[i + 1].y * drawH) / 2f
            reusablePath.quadraticTo(currX, currY, midX, midY)
        }
        val last = points.last()
        reusablePath.lineTo(dstLeft + last.x * drawW, dstTop + last.y * drawH)
    }

    drawPath(
        path = reusablePath,
        color = opaqueColor,
        style = Stroke(
            width = strokeWidthPx,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        ),
    )
}

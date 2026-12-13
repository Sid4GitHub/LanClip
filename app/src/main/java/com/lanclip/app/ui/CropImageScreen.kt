package com.lanclip.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.RotateLeft
import androidx.compose.material.icons.automirrored.rounded.RotateRight
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.lanclip.app.camera.CropDragHandle
import com.lanclip.app.camera.CropGeometry
import com.lanclip.app.camera.NormalizedCropRect
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

@Composable
fun CropImageScreen(
    pendingCrop: PendingCropState,
    isSending: Boolean,
    feedbackMessage: String?,
    onConfirmCrop: (NormalizedCropRect, Int) -> Unit,
    onCancelCrop: () -> Unit,
) {
    BackHandler(enabled = !isSending, onBack = onCancelCrop)

    var cropRect by remember(pendingCrop.id) { mutableStateOf(NormalizedCropRect.FULL) }
    var rotationDegrees by remember(pendingCrop.id) { mutableIntStateOf(0) }
    val imageBitmap = remember(pendingCrop.id) { pendingCrop.bitmap.asImageBitmap() }
    val (effWidth, effHeight) = CropGeometry.rotatedDimensions(
        imageBitmap.width,
        imageBitmap.height,
        rotationDegrees,
    )
    val canReset = (!cropRect.isFull) || (rotationDegrees != 0)

    val density = LocalDensity.current
    val cornerHitRadiusPx = with(density) { 30.dp.toPx() }
    val edgeHitRadiusPx = with(density) { 22.dp.toPx() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF090D16))
            .safeDrawingPadding()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        // Top bar: Back + Title + Reset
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
                        contentDescription = "Cancel crop",
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = "Crop Image",
                    style = MaterialTheme.typography.titleLarge,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                )
            }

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

        // Interactive Rotated Image & Crop Canvas
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(vertical = 12.dp),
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
                    .pointerInput(pendingCrop.id, fittedImageRect, isSending) {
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
                    },
            ) {
                if (fittedImageRect.width <= 1f || fittedImageRect.height <= 1f) return@Canvas

                // Zero-copy rotated image preview aligned 1:1 with fittedImageRect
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

                val cLeft = fittedImageRect.left + cropRect.left * fittedImageRect.width
                val cTop = fittedImageRect.top + cropRect.top * fittedImageRect.height
                val cRight = fittedImageRect.left + cropRect.right * fittedImageRect.width
                val cBottom = fittedImageRect.top + cropRect.bottom * fittedImageRect.height
                val cW = cRight - cLeft
                val cH = cBottom - cTop

                // 4-strip dimmed scrim outside crop region inside fitted image bounds
                val scrimColor = Color(0x9E000000)
                if (cTop > fittedImageRect.top) {
                    drawRect(
                        color = scrimColor,
                        topLeft = Offset(fittedImageRect.left, fittedImageRect.top),
                        size = Size(fittedImageRect.width, cTop - fittedImageRect.top),
                    )
                }
                if (cBottom < fittedImageRect.bottom) {
                    drawRect(
                        color = scrimColor,
                        topLeft = Offset(fittedImageRect.left, cBottom),
                        size = Size(fittedImageRect.width, fittedImageRect.bottom - cBottom),
                    )
                }
                if (cLeft > fittedImageRect.left) {
                    drawRect(
                        color = scrimColor,
                        topLeft = Offset(fittedImageRect.left, cTop),
                        size = Size(cLeft - fittedImageRect.left, cH),
                    )
                }
                if (cRight < fittedImageRect.right) {
                    drawRect(
                        color = scrimColor,
                        topLeft = Offset(cRight, cTop),
                        size = Size(fittedImageRect.right - cRight, cH),
                    )
                }

                // Rule-of-thirds lines
                val gridColor = Color.White.copy(alpha = 0.28f)
                val gridStroke = 1.dp.toPx()
                for (i in 1..2) {
                    val x = cLeft + cW * (i / 3f)
                    val y = cTop + cH * (i / 3f)
                    drawLine(gridColor, Offset(x, cTop), Offset(x, cBottom), strokeWidth = gridStroke)
                    drawLine(gridColor, Offset(cLeft, y), Offset(cRight, y), strokeWidth = gridStroke)
                }

                // Crop rectangle border
                val borderColor = Color(0xFF2DD4BF)
                drawRect(
                    color = borderColor,
                    topLeft = Offset(cLeft, cTop),
                    size = Size(cW, cH),
                    style = Stroke(width = 1.5.dp.toPx()),
                )

                // L-shaped corner brackets
                val bracketLen = min(24.dp.toPx(), min(cW, cH) * 0.35f)
                val handleStroke = 3.5.dp.toPx()
                // Top-left
                drawLine(borderColor, Offset(cLeft, cTop), Offset(cLeft + bracketLen, cTop), handleStroke, StrokeCap.Round)
                drawLine(borderColor, Offset(cLeft, cTop), Offset(cLeft, cTop + bracketLen), handleStroke, StrokeCap.Round)
                // Top-right
                drawLine(borderColor, Offset(cRight, cTop), Offset(cRight - bracketLen, cTop), handleStroke, StrokeCap.Round)
                drawLine(borderColor, Offset(cRight, cTop), Offset(cRight, cTop + bracketLen), handleStroke, StrokeCap.Round)
                // Bottom-left
                drawLine(borderColor, Offset(cLeft, cBottom), Offset(cLeft + bracketLen, cBottom), handleStroke, StrokeCap.Round)
                drawLine(borderColor, Offset(cLeft, cBottom), Offset(cLeft, cBottom - bracketLen), handleStroke, StrokeCap.Round)
                // Bottom-right
                drawLine(borderColor, Offset(cRight, cBottom), Offset(cRight - bracketLen, cBottom), handleStroke, StrokeCap.Round)
                drawLine(borderColor, Offset(cRight, cBottom), Offset(cRight, cBottom - bracketLen), handleStroke, StrokeCap.Round)

                // Edge midpoint grips
                val edgeBarHalf = min(14.dp.toPx(), min(cW, cH) * 0.2f)
                val midX = (cLeft + cRight) / 2f
                val midY = (cTop + cBottom) / 2f
                drawLine(borderColor, Offset(midX - edgeBarHalf, cTop), Offset(midX + edgeBarHalf, cTop), handleStroke, StrokeCap.Round)
                drawLine(borderColor, Offset(midX - edgeBarHalf, cBottom), Offset(midX + edgeBarHalf, cBottom), handleStroke, StrokeCap.Round)
                drawLine(borderColor, Offset(cLeft, midY - edgeBarHalf), Offset(cLeft, midY + edgeBarHalf), handleStroke, StrokeCap.Round)
                drawLine(borderColor, Offset(cRight, midY - edgeBarHalf), Offset(cRight, midY + edgeBarHalf), handleStroke, StrokeCap.Round)
            }
        }

        // Bottom controls: dimension readout + Rotate 90° + Cancel / Send to PC
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (feedbackMessage != null) {
                Text(
                    text = feedbackMessage,
                    color = Color(0xFFFBBF24),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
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
                        Text(
                            text = "-90°",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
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
                        Text(
                            text = "+90°",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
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
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(text = "Cancel", style = MaterialTheme.typography.titleMedium)
                }

                Button(
                    onClick = { onConfirmCrop(cropRect, rotationDegrees) },
                    enabled = !isSending,
                    shape = RoundedCornerShape(28.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF14B8A6),
                        contentColor = Color(0xFF042F2E),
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
                            text = "Sending...",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.Send,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Send to PC",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }
    }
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

package com.lanclip.app.camera

import android.graphics.Bitmap
import android.graphics.Rect
import java.util.Arrays

class ImagePayload(
    val bytes: ByteArray,
    val frameFlag: Byte,
) {
    fun wipe() {
        Arrays.fill(bytes, 0.toByte())
    }
}

/**
 * Compressed in-memory frame captured by CameraX so queued background uploads hold only
 * compressed JPEG bytes (~2-6 MB) rather than ~48 MB uncompressed bitmaps.
 */
class CapturedRawFrame(
    val jpegBytes: ByteArray,
    val rotationDegrees: Int,
    val cropRect: Rect,
    val proxyWidth: Int,
    val proxyHeight: Int,
) {
    fun wipe() {
        Arrays.fill(jpegBytes, 0.toByte())
    }

    /** An independent copy that can be wiped on its own. */
    fun copy(): CapturedRawFrame =
        CapturedRawFrame(jpegBytes.copyOf(), rotationDegrees, cropRect, proxyWidth, proxyHeight)
}

/**
 * Abstracts ephemeral in-memory image capture so fast non-crop queued captures, blocking direct
 * encodes, and in-memory crop editing work without touching cryptography or LAN transport.
 */
interface ImagePayloadProvider {
    suspend fun captureRawFrame(): CapturedRawFrame
    suspend fun captureImage(maxImageKb: Int? = null): ImagePayload
    suspend fun captureBitmapForCrop(): Bitmap
}

package com.lanclip.app.camera

import android.graphics.Bitmap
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
 * Abstracts ephemeral in-memory image capture so both fast direct encoding and
 * in-memory crop editing work without touching cryptography or LAN transport.
 */
interface ImagePayloadProvider {
    suspend fun captureImage(maxImageKb: Int? = null): ImagePayload
    suspend fun captureBitmapForCrop(): Bitmap
}

package com.lanclip.app.camera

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
 * Abstracts ephemeral in-memory image capture so alternative sources (e.g. a future
 * scoped picker) can be introduced without touching cryptography or LAN transport.
 */
interface ImagePayloadProvider {
    suspend fun captureImage(maxImageKb: Int? = null): ImagePayload
}

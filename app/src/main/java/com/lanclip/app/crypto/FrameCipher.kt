package com.lanclip.app.crypto

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.Arrays
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object FrameCipher {
    const val HEADER_LEN = 46
    const val GCM_TAG_LEN = 16
    const val PROTOCOL_VERSION: Byte = 0x02

    const val FLAG_JPEG: Byte = 0x01
    const val FLAG_WEBP: Byte = 0x02
    const val FLAG_PING: Byte = 0x04
    const val FLAG_AUDIO_WAV: Byte = 0x08
    const val FLAG_BUNDLE_MEDIA: Byte = 0x10
    const val FLAG_UNPAIR: Byte = 0x20

    private val MAGIC = byteArrayOf(0x4C, 0x43, 0x4C, 0x50) // "LCLP"
    private val secureRandom = SecureRandom()

    fun buildEncryptedFrame(
        flags: Byte,
        sid: ByteArray,
        seqNum: Long,
        kC2s: ByteArray,
        plaintext: ByteArray,
        noncePrefixOverride: ByteArray? = null,
    ): ByteArray {
        require(sid.size == 16) { "sid must be 16 bytes" }
        require(kC2s.size == 32) { "kC2s must be 32 bytes" }
        require(seqNum >= 1L) { "seqNum must be >= 1" }

        val prefix = noncePrefixOverride ?: ByteArray(4).also { secureRandom.nextBytes(it) }
        require(prefix.size == 4) { "nonce prefix must be 4 bytes" }

        val nonce = ByteArray(12)
        System.arraycopy(prefix, 0, nonce, 0, 4)
        ByteBuffer.wrap(nonce, 4, 8).order(ByteOrder.BIG_ENDIAN).putLong(seqNum)

        val ciphertextLen = plaintext.size + GCM_TAG_LEN
        val header = ByteBuffer.allocate(HEADER_LEN).order(ByteOrder.BIG_ENDIAN).apply {
            put(MAGIC)
            put(PROTOCOL_VERSION)
            put(flags)
            put(sid)
            putLong(seqNum)
            put(nonce)
            putInt(ciphertextLen)
        }.array()

        var encrypted: ByteArray? = null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(kC2s, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(header)
            val sealed = cipher.doFinal(plaintext)
            encrypted = sealed

            val frame = ByteArray(HEADER_LEN + sealed.size)
            System.arraycopy(header, 0, frame, 0, HEADER_LEN)
            System.arraycopy(sealed, 0, frame, HEADER_LEN, sealed.size)
            frame
        } finally {
            Arrays.fill(nonce, 0.toByte())
            Arrays.fill(header, 0.toByte())
            encrypted?.let { Arrays.fill(it, 0.toByte()) }
        }
    }
}

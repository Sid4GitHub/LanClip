package com.lanclip.app.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.Arrays
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed AndroidKeyStore AES-256-GCM envelope used to seal Jetpack DataStore session JSON.
 */
object KeystoreCipher {
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "lanclip_session_master_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_LEN_BYTES = 12
    private const val TAG_LEN_BITS = 128

    private val keystoreLock = Any()

    private fun getOrCreateKey(forceRegenerate: Boolean = false): SecretKey = synchronized(keystoreLock) {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        if (forceRegenerate) {
            if (ks.containsAlias(KEY_ALIAS)) {
                ks.deleteEntry(KEY_ALIAS)
            }
        } else {
            val existing = ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
            if (existing != null) {
                return existing.secretKey
            }
        }
        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    private fun createEncryptCipher(): Cipher {
        return try {
            Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.ENCRYPT_MODE, getOrCreateKey(forceRegenerate = false))
            }
        } catch (_: GeneralSecurityException) {
            // Recover once if the OS invalidated or corrupted an older hardware-backed alias.
            Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.ENCRYPT_MODE, getOrCreateKey(forceRegenerate = true))
            }
        }
    }

    fun encrypt(plaintextUtf8: String): String {
        val plainBytes = plaintextUtf8.toByteArray(Charsets.UTF_8)
        return try {
            val cipher = createEncryptCipher()
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(plainBytes)
            val combined = ByteArray(iv.size + ciphertext.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
            Base64.getEncoder().encodeToString(combined)
        } finally {
            Arrays.fill(plainBytes, 0.toByte())
        }
    }

    fun decrypt(encodedBase64: String): String {
        val combined = Base64.getDecoder().decode(encodedBase64)
        require(combined.size > IV_LEN_BYTES + 16) { "Corrupt encrypted session blob" }
        val iv = combined.copyOfRange(0, IV_LEN_BYTES)
        val ciphertext = combined.copyOfRange(IV_LEN_BYTES, combined.size)
        val plainBytes = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_LEN_BITS, iv))
        }.doFinal(ciphertext)
        return try {
            String(plainBytes, Charsets.UTF_8)
        } finally {
            Arrays.fill(plainBytes, 0.toByte())
        }
    }
}

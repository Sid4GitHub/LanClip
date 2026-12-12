package com.lanclip.app.crypto

import com.lanclip.app.network.Rfc1918Validator
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.kems.MLKEMGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters
import org.bouncycastle.crypto.params.X25519KeyGenerationParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Arrays
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class PairingQrData(
    val version: Int,
    val host: String,
    val ip: String,
    val port: Int,
    val sid: ByteArray,
    val pkX25519Server: ByteArray,
    val ekKemServer: ByteArray,
    val expiresUnix: Long,
)

data class PreparedHandshake(
    val qrData: PairingQrData,
    val requestJson: String,
    val transcriptHash: ByteArray,
    val kC2s: ByteArray,
    val kS2c: ByteArray,
) {
    fun wipeSecrets() {
        Arrays.fill(kC2s, 0.toByte())
        Arrays.fill(kS2c, 0.toByte())
        Arrays.fill(transcriptHash, 0.toByte())
    }
}

object HybridKemHandshake {
    const val PROTOCOL_VERSION = 1
    const val SID_LEN = 16
    const val X25519_KEY_LEN = 32
    const val MLKEM768_EK_LEN = 1184
    const val MLKEM768_CT_LEN = 1088
    const val SHARED_SECRET_LEN = 32
    const val NONCE_LEN = 12

    private val HKDF_INFO_C2S = "lanclip-v1-c2s".toByteArray(Charsets.US_ASCII)
    private val HKDF_INFO_S2C = "lanclip-v1-s2c".toByteArray(Charsets.US_ASCII)
    private val CLIENT_PROOF_PLAINTEXT = "HANDSHAKE_OK".toByteArray(Charsets.US_ASCII)
    private val SERVER_PROOF_PLAINTEXT = "HANDSHAKE_ACK".toByteArray(Charsets.US_ASCII)

    private val secureRandom = SecureRandom()

    fun parseQrJson(rawJson: String, nowUnixSeconds: Long = System.currentTimeMillis() / 1000L): PairingQrData {
        val obj = JSONObject(rawJson)
        val version = obj.getInt("v")
        require(version == PROTOCOL_VERSION) { "Unsupported pairing version: $version" }

        val host = obj.getString("host").trim()
        require(host.isNotEmpty()) { "Missing host name" }

        val ip = obj.getString("ip").trim()
        val port = obj.getInt("port")
        Rfc1918Validator.requireRfc1918(ip, port)

        val exp = obj.getLong("exp")
        require(exp >= nowUnixSeconds) { "Pairing QR code has expired" }

        val decoder = Base64.getUrlDecoder()
        val sid = decoder.decode(obj.getString("sid"))
        val x25519 = decoder.decode(obj.getString("x25519"))
        val kem = decoder.decode(obj.getString("kem"))

        require(sid.size == SID_LEN) { "Invalid sid length: ${sid.size}" }
        require(x25519.size == X25519_KEY_LEN) { "Invalid x25519 key length: ${x25519.size}" }
        require(kem.size == MLKEM768_EK_LEN) { "Invalid ML-KEM-768 key length: ${kem.size}" }

        return PairingQrData(
            version = version,
            host = host,
            ip = ip,
            port = port,
            sid = sid,
            pkX25519Server = x25519,
            ekKemServer = kem,
            expiresUnix = exp,
        )
    }

    fun prepareClientHandshake(qr: PairingQrData, clientName: String): PreparedHandshake {
        // 1. Ephemeral X25519 keypair + DH shared secret
        val xGen = X25519KeyPairGenerator().apply {
            init(X25519KeyGenerationParameters(secureRandom))
        }
        val xPair = xGen.generateKeyPair()
        val skClientX = xPair.private as X25519PrivateKeyParameters
        val pkClientX = (xPair.public as X25519PublicKeyParameters).encoded
        val pkServerX = X25519PublicKeyParameters(qr.pkX25519Server, 0)

        val ssX25519 = ByteArray(SHARED_SECRET_LEN)
        val agreement = X25519Agreement()
        agreement.init(skClientX)
        agreement.calculateAgreement(pkServerX, ssX25519, 0)

        // 2. Final NIST FIPS 203 ML-KEM-768 encapsulation
        val kemPub = MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, qr.ekKemServer)
        val kemGen = MLKEMGenerator(secureRandom)
        val secEnc = kemGen.generateEncapsulated(kemPub)
        val ctKem = secEnc.encapsulation
        val ssKem = secEnc.secret

        try {
            require(ctKem.size == MLKEM768_CT_LEN) { "Unexpected ct_kem length: ${ctKem.size}" }
            require(ssKem.size == SHARED_SECRET_LEN) { "Unexpected ss_kem length: ${ssKem.size}" }

            val transcriptHash = computeTranscriptHash(
                version = qr.version,
                sid = qr.sid,
                ip = qr.ip,
                port = qr.port,
                pkX25519Server = qr.pkX25519Server,
                ekKemServer = qr.ekKemServer,
                pkX25519Client = pkClientX,
                ctKem = ctKem,
            )

            val (kC2s, kS2c) = deriveSessionKeys(qr.sid, transcriptHash, ssKem, ssX25519)

            val clientNonce = ByteArray(NONCE_LEN).also { secureRandom.nextBytes(it) }
            val clientProof = aesGcmEncrypt(kC2s, clientNonce, CLIENT_PROOF_PLAINTEXT, transcriptHash)

            val b64 = Base64.getUrlEncoder().withoutPadding()
            val reqJson = try {
                JSONObject().apply {
                    put("sid", b64.encodeToString(qr.sid))
                    put("pk_x25519_c", b64.encodeToString(pkClientX))
                    put("ct_kem", b64.encodeToString(ctKem))
                    put("client_name", clientName.take(48).ifBlank { "Android" })
                    put("client_nonce", b64.encodeToString(clientNonce))
                    put("client_proof", b64.encodeToString(clientProof))
                }.toString()
            } finally {
                Arrays.fill(clientNonce, 0.toByte())
                Arrays.fill(clientProof, 0.toByte())
            }

            return PreparedHandshake(
                qrData = qr,
                requestJson = reqJson,
                transcriptHash = transcriptHash,
                kC2s = kC2s,
                kS2c = kS2c,
            )
        } finally {
            Arrays.fill(ssX25519, 0.toByte())
            Arrays.fill(ssKem, 0.toByte())
            secEnc.destroy()
        }
    }

    fun verifyServerProof(prepared: PreparedHandshake, responseJson: String): PairedSession {
        val obj = JSONObject(responseJson)
        val decoder = Base64.getUrlDecoder()
        val serverNonce = decoder.decode(obj.getString("server_nonce"))
        val serverProof = decoder.decode(obj.getString("server_proof"))

        require(serverNonce.size == NONCE_LEN) { "Invalid server_nonce length" }
        require(serverProof.size == SERVER_PROOF_PLAINTEXT.size + 16) { "Invalid server_proof length" }

        val decrypted = aesGcmDecrypt(
            key = prepared.kS2c,
            nonce = serverNonce,
            ciphertextAndTag = serverProof,
            aad = prepared.transcriptHash,
        )
        try {
            require(MessageDigest.isEqual(decrypted, SERVER_PROOF_PLAINTEXT)) {
                "Server proof content mismatch"
            }
        } finally {
            Arrays.fill(decrypted, 0.toByte())
        }

        return PairedSession(
            host = prepared.qrData.host,
            ip = prepared.qrData.ip,
            port = prepared.qrData.port,
            sid = prepared.qrData.sid.copyOf(),
            kC2s = prepared.kC2s.copyOf(),
            kS2c = prepared.kS2c.copyOf(),
            seqNum = 0L,
        )
    }

    fun computeTranscriptHash(
        version: Int,
        sid: ByteArray,
        ip: String,
        port: Int,
        pkX25519Server: ByteArray,
        ekKemServer: ByteArray,
        pkX25519Client: ByteArray,
        ctKem: ByteArray,
    ): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(byteArrayOf(version.toByte()))
        digest.update(sid)
        digest.update(ip.toByteArray(Charsets.UTF_8))
        val portBytes = ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(port.toShort()).array()
        digest.update(portBytes)
        digest.update(pkX25519Server)
        digest.update(ekKemServer)
        digest.update(pkX25519Client)
        digest.update(ctKem)
        return digest.digest()
    }

    fun deriveSessionKeys(
        sid: ByteArray,
        transcriptHash: ByteArray,
        ssKem: ByteArray,
        ssX25519: ByteArray,
    ): Pair<ByteArray, ByteArray> {
        val salt = ByteArray(sid.size + transcriptHash.size)
        val ikm = ByteArray(ssKem.size + ssX25519.size)
        return try {
            System.arraycopy(sid, 0, salt, 0, sid.size)
            System.arraycopy(transcriptHash, 0, salt, sid.size, transcriptHash.size)
            System.arraycopy(ssKem, 0, ikm, 0, ssKem.size)
            System.arraycopy(ssX25519, 0, ikm, ssKem.size, ssX25519.size)

            val kC2s = ByteArray(32)
            val kS2c = ByteArray(32)
            HKDFBytesGenerator(SHA256Digest()).apply {
                init(HKDFParameters(ikm, salt, HKDF_INFO_C2S))
                generateBytes(kC2s, 0, 32)
            }
            HKDFBytesGenerator(SHA256Digest()).apply {
                init(HKDFParameters(ikm, salt, HKDF_INFO_S2C))
                generateBytes(kS2c, 0, 32)
            }
            Pair(kC2s, kS2c)
        } finally {
            Arrays.fill(salt, 0.toByte())
            Arrays.fill(ikm, 0.toByte())
        }
    }

    internal fun aesGcmEncrypt(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    internal fun aesGcmDecrypt(
        key: ByteArray,
        nonce: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertextAndTag)
    }
}

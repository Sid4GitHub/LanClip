package com.lanclip.app.crypto

import com.lanclip.app.network.Rfc1918Validator
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.kems.MLKEMGenerator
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
    /** Expired by this phone's clock. Only a hint: the PC enforces the limit with its own clock. */
    val looksExpired: Boolean = false,
)

class PreparedHandshake(
    val qrData: PairingQrData,
    val requestJson: String,
    val transcriptHash: ByteArray,
    val keys: SessionKeys.Handshake,
) {
    fun wipeSecrets() {
        keys.wipe()
        Arrays.fill(transcriptHash, 0.toByte())
    }
}

/** Settings the PC sent inside its encrypted proof. */
data class HostHello(
    val appVersion: String,
    val mode: String,
    val maxImageKb: Int?,
    val audioEnabled: Boolean,
    val audioWriteEnabled: Boolean,
)
object HybridKemHandshake {
    const val PROTOCOL_VERSION = SessionKeys.VERSION
    const val SID_LEN = 16
    const val X25519_KEY_LEN = 32
    const val MLKEM768_EK_LEN = 1184
    const val MLKEM768_CT_LEN = 1088
    const val SHARED_SECRET_LEN = 32
    const val NONCE_LEN = 12

    private val secureRandom = SecureRandom()

    fun parseQrJson(rawJson: String, nowUnixSeconds: Long = System.currentTimeMillis() / 1000L): PairingQrData {
        val obj = JSONObject(rawJson)
        val version = obj.getInt("v")
        require(version >= PROTOCOL_VERSION) { "Update LanClip on your PC, then scan again" }
        require(version == PROTOCOL_VERSION) { "Update LanClip on this phone, then scan again" }

        val host = obj.getString("host").trim()
        require(host.isNotEmpty()) { "Missing host name" }

        val ip = obj.getString("ip").trim()
        val port = obj.getInt("port")
        Rfc1918Validator.requireRfc1918(ip, port)

        val exp = obj.getLong("exp")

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
            looksExpired = exp < nowUnixSeconds,
        )
    }

    fun prepareClientHandshake(
        qr: PairingQrData,
        clientName: String,
        appVersion: String,
    ): PreparedHandshake {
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

            val keys = SessionKeys.deriveHandshake(qr.sid, transcriptHash, ssKem, ssX25519)
            val hello = JSONObject().apply {
                put("client_name", clientName.take(48).ifBlank { "Android" })
                put("app_version", appVersion.take(24))
            }.toString().toByteArray(Charsets.UTF_8)

            val clientNonce = ByteArray(NONCE_LEN).also { secureRandom.nextBytes(it) }
            val clientProof = aesGcmEncrypt(keys.proofC2s, clientNonce, hello, transcriptHash)

            val b64 = Base64.getUrlEncoder().withoutPadding()
            val reqJson = try {
                JSONObject().apply {
                    put("sid", b64.encodeToString(qr.sid))
                    put("pk_x25519_c", b64.encodeToString(pkClientX))
                    put("ct_kem", b64.encodeToString(ctKem))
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
                keys = keys,
            )
        } finally {
            Arrays.fill(ssX25519, 0.toByte())
            Arrays.fill(ssKem, 0.toByte())
            secEnc.destroy()
        }
    }

    /** Throws unless the PC proved it holds the keys from the scanned QR code. */
    fun verifyServerProof(prepared: PreparedHandshake, responseJson: String): Pair<PairedSession, HostHello> {
        val obj = JSONObject(responseJson)
        val decoder = Base64.getUrlDecoder()
        val serverNonce = decoder.decode(obj.getString("server_nonce"))
        val serverProof = decoder.decode(obj.getString("server_proof"))
        require(serverNonce.size == NONCE_LEN) { "Invalid server_nonce length" }

        val hello = JSONObject(
            String(
                aesGcmDecrypt(
                    key = prepared.keys.proofS2c,
                    nonce = serverNonce,
                    ciphertextAndTag = serverProof,
                    aad = prepared.transcriptHash,
                ),
                Charsets.UTF_8,
            ),
        )
        val session = PairedSession(
            host = prepared.qrData.host,
            ip = prepared.qrData.ip,
            port = prepared.qrData.port,
            sid = prepared.qrData.sid.copyOf(),
            discoveryKey = prepared.keys.discovery.copyOf(),
            keys = SessionKeys.firstEpoch(prepared.keys.chain),
            seqNum = 0L,
        )
        return session to HostHello(
            appVersion = hello.optString("app_version"),
            mode = hello.optString("mode", "copy_only"),
            maxImageKb = parseMaxImageKb(hello),
            audioEnabled = hello.optBoolean("audio_enabled", false),
            audioWriteEnabled = hello.optBoolean("audio_write_enabled", false),
        )
    }

    internal fun parseMaxImageKb(json: JSONObject): Int? {
        if (!json.has("max_image_kb") || json.isNull("max_image_kb")) return null
        return json.optInt("max_image_kb", -1).takeIf { it > 0 }?.coerceIn(50, 2900)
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

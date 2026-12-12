package com.lanclip.app

import com.lanclip.app.crypto.FrameCipher
import com.lanclip.app.crypto.HybridKemHandshake
import com.lanclip.app.crypto.PairingQrData
import org.bouncycastle.crypto.generators.MLKEMKeyPairGenerator
import org.bouncycastle.crypto.kems.MLKEMExtractor
import org.bouncycastle.crypto.params.MLKEMKeyGenerationParameters
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.SecureRandom
import java.util.Base64

class CryptoProtocolTest {

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    @Test
    fun matchesRustCrossPlatformVectorBitForBit() {
        val sid = ByteArray(16) { 0x11 }
        val ip = "192.168.1.42"
        val port = 54821
        val pkS = ByteArray(32) { 0x22 }
        val ekKem = ByteArray(1184) { 0x33 }
        val pkC = ByteArray(32) { 0x44 }
        val ctKem = ByteArray(1088) { 0x55 }
        val ssKem = ByteArray(32) { 0x66 }
        val ssX = ByteArray(32) { 0x77 }

        val th = HybridKemHandshake.computeTranscriptHash(
            version = 1,
            sid = sid,
            ip = ip,
            port = port,
            pkX25519Server = pkS,
            ekKemServer = ekKem,
            pkX25519Client = pkC,
            ctKem = ctKem,
        )
        assertEquals(
            "81c37c4ccf16fc64b0c29be3f77ae318218d88d1fbc84ea2e83e8e1597869dd2",
            th.toHex(),
        )

        val (kC2s, kS2c) = HybridKemHandshake.deriveSessionKeys(sid, th, ssKem, ssX)
        assertEquals(
            "e274d702c689ba01e005d75aa992a927cd58260596da357867f540c2c0002436",
            kC2s.toHex(),
        )
        assertEquals(
            "95782f7f9a9fc31deae63eef385257ecd85543083ea1f16cc0f2f30b247de328",
            kS2c.toHex(),
        )

        val frame = FrameCipher.buildEncryptedFrame(
            flags = FrameCipher.FLAG_JPEG,
            sid = sid,
            seqNum = 1L,
            kC2s = kC2s,
            plaintext = "IMG".toByteArray(Charsets.US_ASCII),
            noncePrefixOverride = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte()),
        )
        assertEquals(
            "4c434c500101111111111111111111111111111111110000000000000001aabbccdd000000000000000100000013e687a79c709d2158e6d87dbb81a26fbdf48962",
            frame.toHex(),
        )
    }

    @Test
    fun bouncyCastleMlKem768SizesAndEncapsRoundtrip() {
        val rand = SecureRandom()
        val kpGen = MLKEMKeyPairGenerator().apply {
            init(MLKEMKeyGenerationParameters(rand, MLKEMParameters.ml_kem_768))
        }
        val kp = kpGen.generateKeyPair()
        val pub = kp.public as MLKEMPublicKeyParameters
        val priv = kp.private as MLKEMPrivateKeyParameters

        assertEquals(1184, pub.encoded.size)

        val qrData = PairingQrData(
            version = 1,
            host = "WIN-TEST",
            ip = "192.168.1.42",
            port = 54821,
            sid = ByteArray(16) { 0x42 },
            pkX25519Server = ByteArray(32) { 0x05 },
            ekKemServer = pub.encoded,
            expiresUnix = 9999999999L,
        )
        val prepared = HybridKemHandshake.prepareClientHandshake(qrData, "Pixel")
        val reqObj = JSONObject(prepared.requestJson)
        val ctBytes = Base64.getUrlDecoder().decode(reqObj.getString("ct_kem"))
        assertEquals(1088, ctBytes.size)

        val extractor = MLKEMExtractor(priv)
        val extracted = extractor.extractSecret(ctBytes)
        assertEquals(32, extracted.size)

        // Verify ping frame header layout (46B header + 16B tag = 62B)
        val pingFrame = FrameCipher.buildEncryptedFrame(
            flags = FrameCipher.FLAG_PING,
            sid = qrData.sid,
            seqNum = 1L,
            kC2s = prepared.kC2s,
            plaintext = ByteArray(0),
        )
        assertEquals(62, pingFrame.size)
        prepared.wipeSecrets()
        assertArrayEquals(ByteArray(32), prepared.kC2s)
    }

    @Test
    fun parseQrRejectsExpiredOrNonPrivateIp() {
        val b64 = Base64.getUrlEncoder().withoutPadding()
        val badIpJson = JSONObject().apply {
            put("v", 1)
            put("host", "PC")
            put("ip", "8.8.8.8")
            put("port", 54821)
            put("sid", b64.encodeToString(ByteArray(16)))
            put("x25519", b64.encodeToString(ByteArray(32)))
            put("kem", b64.encodeToString(ByteArray(1184)))
            put("exp", 9999999999L)
        }.toString()

        assertThrows(SecurityException::class.java) {
            HybridKemHandshake.parseQrJson(badIpJson, nowUnixSeconds = 1000L)
        }

        val expiredJson = JSONObject().apply {
            put("v", 1)
            put("host", "PC")
            put("ip", "192.168.1.42")
            put("port", 54821)
            put("sid", b64.encodeToString(ByteArray(16)))
            put("x25519", b64.encodeToString(ByteArray(32)))
            put("kem", b64.encodeToString(ByteArray(1184)))
            put("exp", 500L)
        }.toString()

        assertThrows(IllegalArgumentException::class.java) {
            HybridKemHandshake.parseQrJson(expiredJson, nowUnixSeconds = 1000L)
        }
    }
}

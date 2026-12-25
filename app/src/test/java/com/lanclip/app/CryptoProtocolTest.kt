package com.lanclip.app

import com.lanclip.app.crypto.FrameCipher
import com.lanclip.app.crypto.HybridKemHandshake
import com.lanclip.app.crypto.PairingQrData
import com.lanclip.app.crypto.SessionKeys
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
            version = 2,
            sid = sid,
            ip = ip,
            port = port,
            pkX25519Server = pkS,
            ekKemServer = ekKem,
            pkX25519Client = pkC,
            ctKem = ctKem,
        )
        assertEquals("00e84177ccd7c99877b37c5795ee94e1f04fb26392a344cbfc07e5fe3966147f", th.toHex())

        val chain = SessionKeys.deriveHandshake(sid, th, ssKem, ssX).chain
        fun frame(seqNum: Long): String = FrameCipher.buildEncryptedFrame(
            flags = FrameCipher.FLAG_JPEG,
            sid = sid,
            seqNum = seqNum,
            kC2s = SessionKeys.firstEpoch(chain).advanceTo(SessionKeys.epochOf(seqNum)).c2s,
            plaintext = "IMG".toByteArray(Charsets.US_ASCII),
            noncePrefixOverride = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte()),
        ).toHex()
        assertEquals("4c434c500201111111111111111111111111111111110000000000000001aabbccdd0000000000000001000000132e6fe2471a688a666e26f62b512ac93136c283", frame(1L))
        assertEquals("4c434c500201111111111111111111111111111111110000000000000101aabbccdd0000000000000101000000130ae38592a6d5915e69b001e6972516bd094c57", frame(257L))
    }

    @Test
    fun qrFromAnotherProtocolVersionSaysWhichAppToUpdate() {
        fun messageFor(version: Int): String? = assertThrows(IllegalArgumentException::class.java) {
            HybridKemHandshake.parseQrJson("""{"v":$version}""", nowUnixSeconds = 1000L)
        }.message
        assertEquals("Update LanClip on your PC, then scan again", messageFor(1))
        assertEquals("Update LanClip on this phone, then scan again", messageFor(3))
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
            version = 2,
            host = "WIN-TEST",
            ip = "192.168.1.42",
            port = 54821,
            sid = ByteArray(16) { 0x42 },
            pkX25519Server = ByteArray(32) { 0x05 },
            ekKemServer = pub.encoded,
            expiresUnix = 9999999999L,
        )
        val prepared = HybridKemHandshake.prepareClientHandshake(qrData, "Pixel", "1.0")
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
            kC2s = SessionKeys.firstEpoch(prepared.keys.chain).c2s,
            plaintext = ByteArray(0),
        )
        assertEquals(62, pingFrame.size)
        prepared.wipeSecrets()
        assertArrayEquals(ByteArray(32), prepared.keys.chain)
    }

    @Test
    fun parseQrRejectsNonPrivateIpAndOnlyFlagsAnExpiredCode() {
        val b64 = Base64.getUrlEncoder().withoutPadding()
        val badIpJson = JSONObject().apply {
            put("v", 2)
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
            put("v", 2)
            put("host", "PC")
            put("ip", "192.168.1.42")
            put("port", 54821)
            put("sid", b64.encodeToString(ByteArray(16)))
            put("x25519", b64.encodeToString(ByteArray(32)))
            put("kem", b64.encodeToString(ByteArray(1184)))
            put("exp", 500L)
        }.toString()

        // The phone's clock may be wrong, so the PC decides.
        assertEquals(true, HybridKemHandshake.parseQrJson(expiredJson, nowUnixSeconds = 1000L).looksExpired)
        assertEquals(false, HybridKemHandshake.parseQrJson(expiredJson, nowUnixSeconds = 500L).looksExpired)
    }

    @Test
    fun audioAndBundleFramesUseSamePqDerivedKeysAndLclpHeaderFormat() {
        val sid = ByteArray(16) { 0x11 }
        val kC2s = byteArrayOf(
            0xe2.toByte(), 0x74, 0xd7.toByte(), 0x02, 0xc6.toByte(), 0x89.toByte(), 0xba.toByte(), 0x01,
            0xe0.toByte(), 0x05, 0xd7.toByte(), 0x5a, 0xa9.toByte(), 0x92.toByte(), 0xa9.toByte(), 0x27,
            0xcd.toByte(), 0x58, 0x26, 0x05, 0x96.toByte(), 0xda.toByte(), 0x35, 0x78,
            0x67, 0xf5.toByte(), 0x40, 0xc2.toByte(), 0xc0.toByte(), 0x00, 0x24, 0x36,
        )

        val audioFrame = FrameCipher.buildEncryptedFrame(
            flags = FrameCipher.FLAG_AUDIO_WAV,
            sid = sid,
            seqNum = 2L,
            kC2s = kC2s,
            plaintext = "WAV".toByteArray(Charsets.US_ASCII),
            noncePrefixOverride = byteArrayOf(0x10, 0x20, 0x30, 0x40),
        )
        assertEquals("4c434c500208", audioFrame.copyOfRange(0, 6).toHex())
        assertEquals(46 + 3 + 16, audioFrame.size)

        val bundleFrame = FrameCipher.buildEncryptedFrame(
            flags = FrameCipher.FLAG_BUNDLE_MEDIA,
            sid = sid,
            seqNum = 3L,
            kC2s = kC2s,
            plaintext = "BND".toByteArray(Charsets.US_ASCII),
            noncePrefixOverride = byteArrayOf(0x50, 0x60, 0x70, 0x80.toByte()),
        )
        assertEquals("4c434c500210", bundleFrame.copyOfRange(0, 6).toHex())
        assertEquals(46 + 3 + 16, bundleFrame.size)
    }
}

package com.lanclip.app

import com.lanclip.app.crypto.HybridKemHandshake
import com.lanclip.app.crypto.PairedSession
import com.lanclip.app.crypto.SessionKeys
import com.lanclip.app.network.HostErrorKind
import com.lanclip.app.network.ImageSendResult
import com.lanclip.app.network.PingResult
import com.lanclip.app.network.ResponseReader
import com.lanclip.app.network.deliverOnce
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class ResponseReaderTest {
    private val session = PairedSession(
        host = "PC",
        ip = "192.168.1.10",
        port = 54821,
        sid = ByteArray(16) { 0x11 },
        discoveryKey = ByteArray(32),
        keys = SessionKeys.firstEpoch(ByteArray(32) { 0x0C }),
        seqNum = 5L,
    )

    private fun sealed(route: String, status: Int, body: String, seqNum: Long = 5L): ByteArray {
        val nonce = ByteArray(12) { 3 }
        val plain = body.toByteArray()
        val header = ByteBuffer.allocate(48).apply {
            put("LCLP".toByteArray())
            put(2.toByte())
            put(0x80.toByte())
            putShort(status.toShort())
            put(session.sid)
            putLong(seqNum)
            put(nonce)
            putInt(plain.size + 16)
        }.array()
        return header + HybridKemHandshake.aesGcmEncrypt(session.keys.s2c, nonce, plain, header + route.toByteArray())
    }

    @Test
    fun sealedAnswersAreBelieved() {
        val ping = sealed("/v2/ping", 200, """{"mode":"auto_paste","max_image_kb":300,"audio_enabled":true}""")
        assertEquals(
            PingResult.Connected("auto_paste", 300, hostAudioEnabled = true),
            ResponseReader.ping(200, ping, session, 5L),
        )
        val disabled = sealed("/v2/image", 403, """{"error":"DISABLED","message":"off"}""")
        assertEquals(
            ImageSendResult.Rejected("off", "DISABLED"),
            ResponseReader.send(403, disabled, session, 5L),
        )
    }

    @Test
    fun fakedOrReplayedAnswersNeverCountAsSuccessOrShowTheirText() {
        val fake = """{"status":"copied","mode":"copy_only","message":"visit evil.example"}""".toByteArray()
        assertEquals(PingResult.HostError(HostErrorKind.OTHER), ResponseReader.ping(200, fake, session, 5L))
        assertEquals(ImageSendResult.HostError(HostErrorKind.OTHER), ResponseReader.send(200, fake, session, 5L))
        assertEquals(ImageSendResult.Unverified, ResponseReader.send(401, fake, session, 5L))
        val tooLarge = ResponseReader.send(413, fake, session, 5L) as ImageSendResult.Rejected
        assertFalse(tooLarge.message.contains("evil"))
        assertFalse(ResponseReader.unpaired(fake, session, 5L))

        // A genuine answer to the previous request.
        val old = sealed("/v2/image", 200, """{"status":"copied"}""", seqNum = 4L)
        assertEquals(ImageSendResult.HostError(HostErrorKind.OTHER), ResponseReader.send(200, old, session, 5L))
    }

    @Test
    fun plainErrorsKeepTheirMeaningInsteadOfLookingUnreachable() {
        val kinds = mapOf(
            409 to HostErrorKind.REPLAY_REJECTED,
            429 to HostErrorKind.RATE_LIMITED,
            503 to HostErrorKind.BUSY,
            400 to HostErrorKind.OTHER,
            500 to HostErrorKind.OTHER,
        )
        for ((code, kind) in kinds) {
            assertEquals(PingResult.HostError(kind), ResponseReader.ping(code, ByteArray(0), session, 5L))
            assertEquals(ImageSendResult.HostError(kind), ResponseReader.send(code, ByteArray(0), session, 5L))
        }
        assertEquals(PingResult.Unverified, ResponseReader.ping(401, ByteArray(0), session, 5L))
    }

    @Test
    fun deliveryDetailsAreReadAndMissingFromAnOlderHost() {
        val full = sealed(
            "/v2/image",
            200,
            """{"status":"pasted","max_image_kb":null,"audio_status":"transcribed","mode":"auto_paste",
                "audio_enabled":true,"audio_write_enabled":false,"image_status":"pasted","text_status":"failed",
                "copy_reason":null,"saved":false}""",
        )
        assertEquals(
            ImageSendResult.Success(
                "pasted", null, "transcribed", "auto_paste", true, false, "pasted", "failed", null,
            ),
            ResponseReader.send(200, full, session, 5L),
        )
        val old = sealed("/v2/image", 200, """{"status":"copied","max_image_kb":300,"audio_status":null}""")
        assertEquals(ImageSendResult.Success("copied", 300), ResponseReader.send(200, old, session, 5L))

        // Unpaired while the PC worked on the item.
        val gone = sealed("/v2/image", 401, """{"error":"UNAUTHORIZED","message":"x"}""")
        assertEquals(ImageSendResult.Unverified, ResponseReader.send(401, gone, session, 5L))
        assertTrue(ResponseReader.unpaired(sealed("/v2/unpair", 200, """{"status":"ok"}"""), session, 5L))
    }

    @Test
    fun lostAnswerIsRetriedOnceWithTheSameDeliveryId() {
        val photo = byteArrayOf(1, 2, 3)
        fun run(vararg results: ImageSendResult): Pair<ImageSendResult?, List<ByteArray>> {
            val seen = mutableListOf<ByteArray>()
            val result = runBlocking {
                deliverOnce(photo) {
                    seen += it.copyOf()
                    results[seen.size - 1]
                }
            }
            return result to seen
        }

        val success = ImageSendResult.Success("copied", null)
        val (result, seen) = run(ImageSendResult.Unconfirmed, success)
        assertEquals(success, result)
        assertEquals(2, seen.size)
        assertArrayEquals(seen[0], seen[1])
        assertArrayEquals(photo, seen[0].copyOfRange(16, 19))

        assertEquals(ImageSendResult.Unconfirmed, run(ImageSendResult.Unconfirmed, ImageSendResult.Unreachable).first)
        assertEquals(1, run(ImageSendResult.Unreachable).second.size)
    }
}

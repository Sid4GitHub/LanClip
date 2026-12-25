package com.lanclip.app

import com.lanclip.app.crypto.HybridKemHandshake
import com.lanclip.app.crypto.ResponseCipher
import com.lanclip.app.crypto.SessionKeys
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SessionKeysTest {
    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
    private fun String.fromHex(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private val sid = ByteArray(16) { 0x11 }

    /** The same values are asserted in Rust by `shared_v2_vectors`. */
    private val sealedPing =
        "4c434c50028000c8111111111111111111111111111111110000000000000001a5a5a5a5a5a5a5a5a5a5a5a5" +
            "0000001f723c0c527e080bb0264b7bc0578deccc467a4794fbda2627c6f9cf9a6a5608"

    private fun handshakeKeys(): SessionKeys.Handshake {
        val transcript = HybridKemHandshake.computeTranscriptHash(
            version = 2,
            sid = sid,
            ip = "192.168.1.42",
            port = 54821,
            pkX25519Server = ByteArray(32) { 0x22 },
            ekKemServer = ByteArray(1184) { 0x33 },
            pkX25519Client = ByteArray(32) { 0x44 },
            ctKem = ByteArray(1088) { 0x55 },
        )
        return SessionKeys.deriveHandshake(sid, transcript, ByteArray(32) { 0x66 }, ByteArray(32) { 0x77 })
    }

    @Test
    fun matchesRustV2Vectors() {
        val keys = handshakeKeys()
        assertEquals("4bedf03189526c8535cb722cd558f6491f0ef4882144e6ad2e6f71e53a94e7cd", keys.proofC2s.toHex())
        assertEquals("59947c4e3f1f3d6f8c18bee09f8ef112ad88df037078aa6625eebb2bd8c1f2f1", keys.proofS2c.toHex())
        assertEquals("3929c3df910ff54f1dc3c4e40050815bd9ef0f0bc61a597e6455cf2b2b071da7", keys.discovery.toHex())
        assertEquals("0d20799adb6b599fa8b0d20a855e4e089348480a602e4f6bc8db2a7ebdd98e8e", keys.chain.toHex())

        var state = SessionKeys.firstEpoch(keys.chain)
        val expected = listOf(
            "488b6c06431ae6e020ece993c1388d3c1f0097a92fe764914d762d3de5f5fcfd" to
                "b1b27b18f579a5e83509bc5671f42132966d22134c1f997c48b3529cd6c3eb74",
            "7713e035e8587a36950876c246d8230897cba365f0865e689999dc3edcc0fd0b" to
                "2830ff3977af5ab03ea84a5439b9692d15a939f0cdc5681b9034ed06857f6a59",
            "2416850785755eda3c003b8404a2ace426bbd0c3b89ebeb7e68f777fd3455889" to
                "531e64d154158c506587eb529d9a71608b09a7dc35a208e07af59cefe77eb1c2",
        )
        expected.forEachIndexed { epoch, (c2s, s2c) ->
            state = state.advanceTo(epoch.toLong())
            assertEquals(c2s, state.c2s.toHex())
            assertEquals(s2c, state.s2c.toHex())
        }
    }

    @Test
    fun opensRustSealedResponseOnlyForItsOwnRequestAndRoute() {
        val key = SessionKeys.firstEpoch(handshakeKeys().chain).s2c
        val frame = sealedPing.fromHex()
        fun open(bytes: ByteArray, seq: Long = 1L, route: String = "/v2/ping", id: ByteArray = sid) =
            ResponseCipher.open(bytes, key, id, seq, route)

        val opened = open(frame)
        assertNotNull(opened)
        assertEquals(200, opened!!.status)
        assertEquals("""{"status":"ok"}""", opened.body)

        assertNull(open(frame, seq = 2L))
        assertNull(open(frame, route = "/v2/image"))
        assertNull(open(frame, id = ByteArray(16)))
        assertNull(open("""{"error":"UNAUTHORIZED"}""".toByteArray()))
        assertNull(open(ByteArray(0)))
        for (index in frame.indices) {
            val altered = frame.copyOf()
            altered[index] = (altered[index].toInt() xor 1).toByte()
            assertNull("byte $index", open(altered))
        }
    }

    @Test
    fun epochsChangeEvery256NumbersAndNeverRunBackwards() {
        assertEquals(0L, SessionKeys.epochOf(1L))
        assertEquals(0L, SessionKeys.epochOf(256L))
        assertEquals(1L, SessionKeys.epochOf(257L))

        val first = SessionKeys.firstEpoch(handshakeKeys().chain)
        val later = first.copy().advanceTo(2L)
        assertThrows(IllegalArgumentException::class.java) { later.advanceTo(1L) }
        first.advanceTo(1L)
        assertArrayEquals(ByteArray(32), first.c2s)
        assertArrayEquals(ByteArray(32), first.nextChain)
    }
}

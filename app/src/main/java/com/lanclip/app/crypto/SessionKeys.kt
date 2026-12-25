package com.lanclip.app.crypto

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.Arrays

/** LCLP v2 key schedule. Mirrors `session_keys.rs`; both share the vectors in SessionKeysTest. */
object SessionKeys {
    const val VERSION = 2

    /** Sequence numbers covered by one set of keys. */
    const val EPOCH_LEN = 256L

    private const val KEY_LEN = 32
    private val INFO_PROOF_C2S = "lanclip-v2-proof-c2s".toByteArray(Charsets.US_ASCII)
    private val INFO_PROOF_S2C = "lanclip-v2-proof-s2c".toByteArray(Charsets.US_ASCII)
    private val INFO_DISCOVERY = "lanclip-v2-discovery".toByteArray(Charsets.US_ASCII)
    private val INFO_CHAIN = "lanclip-v2-chain".toByteArray(Charsets.US_ASCII)
    private val INFO_EPOCH_C2S = "lanclip-v2-epoch-c2s".toByteArray(Charsets.US_ASCII)
    private val INFO_EPOCH_S2C = "lanclip-v2-epoch-s2c".toByteArray(Charsets.US_ASCII)
    private val INFO_EPOCH_NEXT = "lanclip-v2-epoch-next".toByteArray(Charsets.US_ASCII)

    /** Separate keys for each purpose, so a handshake proof never shares a key with traffic. */
    class Handshake(
        val proofC2s: ByteArray,
        val proofS2c: ByteArray,
        val discovery: ByteArray,
        val chain: ByteArray,
    ) {
        fun wipe() {
            listOf(proofC2s, proofS2c, discovery, chain).forEach { Arrays.fill(it, 0) }
        }
    }

    fun deriveHandshake(
        sid: ByteArray,
        transcriptHash: ByteArray,
        ssKem: ByteArray,
        ssX25519: ByteArray,
    ): Handshake {
        val ikm = ssKem + ssX25519
        try {
            val params = { info: ByteArray -> HKDFParameters(ikm, sid + transcriptHash, info) }
            return Handshake(
                proofC2s = generate(params(INFO_PROOF_C2S)),
                proofS2c = generate(params(INFO_PROOF_S2C)),
                discovery = generate(params(INFO_DISCOVERY)),
                chain = generate(params(INFO_CHAIN)),
            )
        } finally {
            Arrays.fill(ikm, 0)
        }
    }

    fun epochOf(seqNum: Long): Long {
        require(seqNum >= 1L) { "seqNum must be >= 1" }
        return (seqNum - 1L) / EPOCH_LEN
    }

    internal fun firstEpoch(chain: ByteArray): EpochState = stateFrom(0L, chain)

    internal fun stateFrom(epoch: Long, chain: ByteArray): EpochState = EpochState(
        epoch = epoch,
        c2s = generate(HKDFParameters.skipExtractParameters(chain, INFO_EPOCH_C2S)),
        s2c = generate(HKDFParameters.skipExtractParameters(chain, INFO_EPOCH_S2C)),
        nextChain = generate(HKDFParameters.skipExtractParameters(chain, INFO_EPOCH_NEXT)),
    )

    private fun generate(params: HKDFParameters): ByteArray = ByteArray(KEY_LEN).also {
        HKDFBytesGenerator(SHA256Digest()).apply {
            init(params)
            generateBytes(it, 0, it.size)
        }
    }
}

/**
 * Keys for one epoch plus the chain key for the next. The chain only runs forwards, so stealing
 * today's state cannot open past traffic.
 */
class EpochState(
    val epoch: Long,
    val c2s: ByteArray,
    val s2c: ByteArray,
    val nextChain: ByteArray,
) {
    fun copy(): EpochState = EpochState(epoch, c2s.copyOf(), s2c.copyOf(), nextChain.copyOf())

    /** Returns the state for [target], wiping this one and any in between. */
    fun advanceTo(target: Long): EpochState {
        require(target >= epoch) { "The key chain cannot go backwards" }
        var state = this
        while (state.epoch < target) {
            val next = SessionKeys.stateFrom(state.epoch + 1L, state.nextChain)
            state.wipe()
            state = next
        }
        return state
    }

    fun wipe() {
        Arrays.fill(c2s, 0)
        Arrays.fill(s2c, 0)
        Arrays.fill(nextChain, 0)
    }
}

/** An answer proven to come from the paired PC, for one request and route. */
class VerifiedResponse(val status: Int, val body: String)

object ResponseCipher {
    private const val HEADER_LEN = 48
    private const val TAG_LEN = 16
    private val PREFIX = byteArrayOf(0x4C, 0x43, 0x4C, 0x50, SessionKeys.VERSION.toByte(), 0x80.toByte())

    /** Returns null unless [frame] was sealed by the PC for exactly this request. */
    fun open(
        frame: ByteArray,
        kS2c: ByteArray,
        sid: ByteArray,
        seqNum: Long,
        route: String,
    ): VerifiedResponse? {
        if (frame.size < HEADER_LEN + TAG_LEN) return null
        val header = ByteBuffer.wrap(frame, 0, HEADER_LEN)
        val prefix = ByteArray(PREFIX.size).also(header::get)
        val status = header.short.toInt() and 0xFFFF
        val frameSid = ByteArray(16).also(header::get)
        val frameSeq = header.long
        val nonce = ByteArray(12).also(header::get)
        val sealedLen = header.int
        if (
            !prefix.contentEquals(PREFIX) ||
            !MessageDigest.isEqual(frameSid, sid) ||
            frameSeq != seqNum ||
            sealedLen != frame.size - HEADER_LEN
        ) {
            return null
        }
        return try {
            val body = HybridKemHandshake.aesGcmDecrypt(
                key = kS2c,
                nonce = nonce,
                ciphertextAndTag = frame.copyOfRange(HEADER_LEN, frame.size),
                aad = frame.copyOfRange(0, HEADER_LEN) + route.toByteArray(Charsets.US_ASCII),
            )
            VerifiedResponse(status, String(body, Charsets.UTF_8))
        } catch (_: GeneralSecurityException) {
            null
        }
    }
}

package com.lanclip.app.crypto

import com.lanclip.app.network.Endpoint
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Encrypted storage for the single pairing. */
interface SessionStorage {
    suspend fun read(): PairedSession?
    suspend fun write(session: PairedSession)
    suspend fun clear()
}

/**
 * Hands out sequence numbers. They are reserved on disk in blocks, so most frames need no write.
 * After a crash the rest of the block is skipped, so a number is never used twice.
 */
class SessionVault(private val storage: SessionStorage) {
    companion object {
        /** Divides [SessionKeys.EPOCH_LEN], so blocks normally line up with epochs. */
        const val BLOCK_LEN = 32L
    }

    private val mutex = Mutex()

    /** The pairing with the last number used, or null if it must be read from storage. */
    private var live: PairedSession? = null
    private var reservedThrough = 0L

    /** Returns a copy that the caller should wipe. */
    suspend fun get(): PairedSession? = mutex.withLock { live?.copy() ?: storage.read() }

    /** Uses the next number and returns the pairing with its keys. The caller should wipe it. */
    suspend fun allocate(): Pair<PairedSession, Long>? = mutex.withLock {
        val current = takeCurrent() ?: return@withLock null
        val next = current.seqNum + 1L
        val advanced = current.advancedTo(next)
        if (next > reservedThrough) {
            val epochEnd = (SessionKeys.epochOf(next) + 1L) * SessionKeys.EPOCH_LEN
            val blockEnd = minOf(next + BLOCK_LEN - 1L, epochEnd)
            // On disk before use. A new epoch always starts a new block, so its keys are saved too.
            storage.write(advanced.withSeqNum(blockEnd))
            reservedThrough = blockEnd
        }
        live = advanced
        advanced.copy() to next
    }

    suspend fun replace(session: PairedSession) = mutex.withLock {
        forget()
        storage.write(session)
    }

    /** Stores the PC's new address, unless the pairing was replaced in the meantime. */
    suspend fun moveTo(sid: ByteArray, endpoint: Endpoint) = mutex.withLock {
        val current = takeCurrent() ?: return@withLock
        if (!current.sid.contentEquals(sid)) {
            live = current
            return@withLock
        }
        val moved = current.at(endpoint)
        storage.write(moved.withSeqNum(reservedThrough))
        live = moved
    }

    suspend fun clear() = mutex.withLock {
        forget()
        storage.clear()
    }

    /**
     * Leaves [live] empty until the caller has finished, so a failed write falls back to storage,
     * which already counts the whole block as used.
     */
    private suspend fun takeCurrent(): PairedSession? {
        val current = live ?: storage.read()?.also { reservedThrough = it.seqNum }
        live = null
        return current
    }

    private fun forget() {
        live?.wipeInMemory()
        live = null
    }
}

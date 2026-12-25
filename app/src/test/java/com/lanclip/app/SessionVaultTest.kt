package com.lanclip.app

import com.lanclip.app.crypto.SessionKeys
import com.lanclip.app.crypto.SessionVault
import com.lanclip.app.network.Endpoint
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionVaultTest {
    private val storage = MemorySessionStorage()

    private suspend fun SessionVault.next(): Long = allocate()!!.let { (session, seq) ->
        session.wipeInMemory()
        seq
    }

    @Test
    fun numbersAreReservedInBlocksAndNeverReusedAfterACrash() = runTest {
        storage.stored = testSession()
        val vault = SessionVault(storage)
        assertEquals((1L..40L).toList(), List(40) { vault.next() })
        assertEquals(2, storage.writes)

        // The app died: a new vault only knows what is on disk.
        assertEquals(65L, SessionVault(storage).next())
    }

    @Test
    fun keysFollowTheEpochAndWipingACopyIsHarmless() = runTest {
        storage.stored = testSession()
        val vault = SessionVault(storage)
        val expected = SessionKeys.firstEpoch(ByteArray(32) { 0x0C })
        repeat(256) { vault.next() }
        val (session, seq) = vault.allocate()!!
        assertEquals(257L, seq)
        assertArrayEquals(expected.advanceTo(1L).c2s, session.keys.c2s)
        // The new epoch was on disk before it was used.
        assertEquals(1L, storage.stored!!.keys.epoch)
    }

    @Test
    fun aFailedWriteUsesNoNumber() = runTest {
        storage.stored = testSession()
        val vault = SessionVault(storage)
        repeat(32) { vault.next() }
        storage.failNextWrite = true
        assertTrue(runCatching { vault.next() }.isFailure)
        assertEquals(33L, vault.next())
    }

    @Test
    fun movingKeepsNumbersAndIgnoresAnotherPairing() = runTest {
        storage.stored = testSession()
        val vault = SessionVault(storage)
        repeat(3) { vault.next() }
        val moved = Endpoint("192.168.1.77", 54821)
        vault.moveTo(ByteArray(16), moved)
        assertEquals("192.168.1.10", vault.get()!!.ip)
        vault.moveTo(testSession().sid, moved)
        assertEquals("192.168.1.77", vault.get()!!.ip)
        assertEquals("192.168.1.77", storage.stored!!.ip)
        assertEquals(4L, vault.next())

        vault.clear()
        assertNull(vault.get())
        assertNull(vault.allocate())
    }
}

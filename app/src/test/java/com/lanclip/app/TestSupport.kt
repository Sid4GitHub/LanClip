package com.lanclip.app

import android.graphics.Bitmap
import android.net.Network
import com.lanclip.app.crypto.PairedSession
import com.lanclip.app.crypto.SessionKeys
import com.lanclip.app.crypto.SessionStorage

/** In-memory storage that counts writes and can fail. */
class MemorySessionStorage : SessionStorage {
    var stored: PairedSession? = null
    var writes = 0
    var failNextWrite = false

    override suspend fun read(): PairedSession? = stored?.copy()

    override suspend fun write(session: PairedSession) {
        if (failNextWrite) {
            failNextWrite = false
            throw java.io.IOException("disk full")
        }
        writes++
        stored = session.copy()
    }

    override suspend fun clear() {
        stored = null
    }
}

fun testSession(): PairedSession = PairedSession(
    host = "PC",
    ip = "192.168.1.10",
    port = 54821,
    sid = ByteArray(16) { 0x11 },
    discoveryKey = ByteArray(32) { 0x0D },
    keys = SessionKeys.firstEpoch(ByteArray(32) { 0x0C }),
    seqNum = 0L,
)

/** The unit test version of android.jar has no public way to create a Network. */
fun testNetwork(): Network = Network::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()

/** Has no pixels. Its methods return default values. */
fun testBitmap(): Bitmap = Bitmap::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()

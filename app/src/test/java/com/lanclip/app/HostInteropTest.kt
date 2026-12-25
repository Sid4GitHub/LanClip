package com.lanclip.app

import com.lanclip.app.crypto.FrameCipher
import com.lanclip.app.crypto.HybridKemHandshake
import com.lanclip.app.crypto.SessionVault
import com.lanclip.app.network.Endpoint
import com.lanclip.app.network.HostErrorKind
import com.lanclip.app.network.ImageSendResult
import com.lanclip.app.network.LanClipClient
import com.lanclip.app.network.PingResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory

/** The real client against the real Rust host. Started by `scripts/interop-test.ps1`. */
class HostInteropTest {
    /** Sends connections for any address to this PC. */
    private object LoopbackSockets : SocketFactory() {
        override fun createSocket(): Socket = object : Socket() {
            override fun connect(endpoint: SocketAddress, timeout: Int) {
                val port = (endpoint as InetSocketAddress).port
                super.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), timeout)
            }
        }

        override fun createSocket(host: String?, port: Int): Socket = error("not used")
        override fun createSocket(host: String?, port: Int, local: InetAddress?, localPort: Int): Socket = error("not used")
        override fun createSocket(host: InetAddress?, port: Int): Socket = error("not used")
        override fun createSocket(host: InetAddress?, port: Int, local: InetAddress?, localPort: Int): Socket =
            error("not used")
    }

    @Test
    fun pairsPingsAndSendsToTheRustHost() = runBlocking {
        val path = System.getenv("LANCLIP_INTEROP_DIR")
        assumeTrue("only runs from scripts/interop-test.ps1", path != null)
        val dir = File(path!!)
        val qr = HybridKemHandshake.parseQrJson(File(dir, "qr.json").readText())
        val client = LanClipClient(appVersion = "interop", socketFactoryFor = { LoopbackSockets })
        val network = testNetwork()

        val outcome = client.performHandshake(network, qr, "Interop Phone").getOrThrow()
        assertEquals(300, outcome.hello.maxImageKb)
        val vault = SessionVault(MemorySessionStorage())
        vault.replace(outcome.session)

        val (first, firstSeq) = vault.allocate()!!
        val ping = client.ping(network, first, firstSeq) as PingResult.Connected
        assertEquals("copy_only", ping.hostMode)
        assertEquals(Endpoint("127.0.0.1", qr.port), ping.endpoint)

        // The second copy is damaged after the ID, so only a remembered result can say "copied".
        val photo = ByteArray(16) { 9 } + File(dir, "photo.jpg").readBytes()
        val damaged = photo.copyOf().also { it.fill(0, 16) }
        for (bytes in listOf(photo, damaged)) {
            val (session, seq) = vault.allocate()!!
            val sent = client.sendMedia(network, session, seq, FrameCipher.FLAG_JPEG, bytes)
            sent as ImageSendResult.Success
            assertEquals("copied", sent.status)
            assertEquals("copied", sent.imageStatus)
            assertEquals("copy_only", sent.mode)
            assertEquals(true, sent.audioEnabled)
        }

        // Into the next epoch, where both sides must have moved to new keys.
        var last = vault.allocate()!!
        while (last.second < 300L) last = vault.allocate()!!
        assertTrue(client.ping(network, last.first, last.second) is PingResult.Connected)
        // A used number is refused, and the refusal is not mistaken for the PC's own answer.
        assertEquals(
            PingResult.HostError(HostErrorKind.REPLAY_REJECTED),
            client.ping(network, last.first, last.second),
        )

        File(dir, "done").writeText("ok")
        // The host checks the pairing before it is removed.
        withTimeout(30_000L) {
            while (!File(dir, "checked").exists()) delay(50L)
        }
        val (session, seq) = vault.allocate()!!
        assertTrue(client.unpair(network, session, seq))
        assertFalse(client.unpair(network, session, seq + 1L))
        client.shutdown()
        Unit
    }
}

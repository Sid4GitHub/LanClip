package com.lanclip.app

import com.lanclip.app.network.Endpoint
import com.lanclip.app.network.HostAnnouncement
import com.lanclip.app.network.MdnsReply
import com.lanclip.app.network.PingResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostAnnouncementTest {
    private val key = ByteArray(32) { 0x0D }
    private val nonce = "a5".repeat(16)
    private val home = Endpoint("192.168.1.42", 54821)

    /** The same value is asserted in Rust by `shared_tag_vector_covers_address_and_port`. */
    private val tag = "975d49dda789cac225f270dd450f6d9b"

    @Test
    fun acceptsOnlyTheRecordThePcMadeForThatAddress() {
        fun verify(ip: String = home.ip, port: Int = home.port, k: ByteArray = key, t: String? = tag) =
            HostAnnouncement.verify(k, nonce, t, ip, port)

        assertEquals(home, verify())
        // Relayed: a genuine record re-published from the attacker's own address.
        assertNull(verify(ip = "192.168.1.66"))
        assertNull(verify(port = 54822))
        // Spoofed without the key, or malformed.
        assertNull(verify(k = ByteArray(32)))
        assertNull(verify(t = null))
        assertNull(verify(t = "zz".repeat(16)))
        assertNull(verify(ip = "8.8.8.8"))
    }

    @Test
    fun replayedRecordDoesNotMoveThePairingWithoutASealedAnswerNamingTheAddress() {
        fun connected(endpoint: Endpoint?) = PingResult.Connected("copy_only", null, endpoint = endpoint)

        assertTrue(HostAnnouncement.isConfirmedBy(connected(home), home))
        assertFalse(HostAnnouncement.isConfirmedBy(PingResult.Unreachable, home))
        assertFalse(HostAnnouncement.isConfirmedBy(PingResult.Unverified, home))
        // The PC answered through a relay, but it lives somewhere else.
        assertFalse(HostAnnouncement.isConfirmedBy(connected(Endpoint("192.168.1.50", 54821)), home))
        assertFalse(HostAnnouncement.isConfirmedBy(connected(null), home))
    }

    /** A real reply from the Windows mDNS service, captured from the test in `announce.rs`. */
    private val windowsReply = "000084000000000100000002085f6c616e636c6970045f746370056c6f63616c00000c00010000119400250f6c632d663635373930383065383364085f6c616e636c6970045f746370056c6f63616c000f6c632d663635373930383065383364085f6c616e636c6970045f746370056c6f63616c000021000100000078001d00000000d6250f6c632d663635373930383065383364056c6f63616c00c0500010000100001194004e226e3d666434616261633038336532386539663962373866623039663562663738636122743d396362653966376633393832363561613932646165653639633431613034626107703d3534383231".chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun findsThePcInARealWindowsReplyOnlyFromItsOwnAddress() {
        assertEquals(Endpoint("192.168.1.2", 54821), MdnsReply.findHost(windowsReply, "192.168.1.2", key))
        assertNull(MdnsReply.findHost(windowsReply, "192.168.1.66", key))
        assertNull(MdnsReply.findHost(windowsReply, "192.168.1.2", ByteArray(32)))
        assertNull(MdnsReply.findHost(windowsReply.copyOf(60), "192.168.1.2", key))
        assertNull(MdnsReply.findHost(ByteArray(0), "192.168.1.2", key))
    }
}

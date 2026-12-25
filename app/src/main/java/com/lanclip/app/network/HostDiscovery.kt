package com.lanclip.app.network

import android.net.Network
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class Endpoint(val ip: String, val port: Int)

/** Checks mDNS records made by `announce.rs`. */
internal object HostAnnouncement {
    private const val TAG_LEN = 16
    private val CONTEXT = "lanclip-v2-announce".toByteArray(Charsets.US_ASCII)
    private val HEX = Regex("[0-9a-f]{32}")

    /** The announced address, if the paired PC made this record for exactly that address. */
    fun verify(discoveryKey: ByteArray, nonceHex: String?, tagHex: String?, ip: String, port: Int): Endpoint? {
        if (nonceHex?.matches(HEX) != true || tagHex?.matches(HEX) != true || port !in 1..65535) return null
        val octets = Rfc1918Validator.parsePrivateIpv4Octets(ip) ?: return null
        val expected = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(discoveryKey, "HmacSHA256"))
            update(CONTEXT)
            update(decodeHex(nonceHex))
            update(octets)
            update(byteArrayOf((port shr 8).toByte(), port.toByte()))
            doFinal().copyOf(TAG_LEN)
        }
        return Endpoint(ip, port).takeIf { MessageDigest.isEqual(expected, decodeHex(tagHex)) }
    }

    /**
     * An old record can be replayed by whoever holds that address now, so a new address is stored
     * only after the PC itself names it in a sealed answer.
     */
    fun isConfirmedBy(answer: PingResult, candidate: Endpoint): Boolean =
        answer is PingResult.Connected && answer.endpoint == candidate

    private fun decodeHex(text: String): ByteArray =
        ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

fun interface HostFinder {
    suspend fun find(wifi: Network, discoveryKey: ByteArray): Endpoint?
}

/**
 * Looks for the paired PC on the local network after its address changed. NsdManager cannot be used:
 * it needs an address record, which Windows does not publish for the PC's random name.
 */
class HostDiscovery : HostFinder {
    private companion object {
        const val ATTEMPTS = 3
        const val ATTEMPT_MS = 1_000L
        const val MAX_REPLY_BYTES = 9_000
        const val MDNS_PORT = 5353
        val MDNS_GROUP: InetAddress = InetAddress.getByAddress(byteArrayOf(224.toByte(), 0, 0, 251.toByte()))
    }

    override suspend fun find(wifi: Network, discoveryKey: ByteArray): Endpoint? = withContext(Dispatchers.IO) {
        try {
            DatagramSocket().use { socket ->
                wifi.bindSocket(socket)
                val query = MdnsReply.QUERY
                val buffer = ByteArray(MAX_REPLY_BYTES)
                repeat(ATTEMPTS) {
                    socket.send(DatagramPacket(query, query.size, MDNS_GROUP, MDNS_PORT))
                    val deadline = System.nanoTime() + ATTEMPT_MS * 1_000_000L
                    while (true) {
                        ensureActive()
                        val leftMs = (deadline - System.nanoTime()) / 1_000_000L
                        if (leftMs <= 0L) break
                        socket.soTimeout = leftMs.toInt()
                        val packet = DatagramPacket(buffer, buffer.size)
                        try {
                            socket.receive(packet)
                        } catch (_: SocketTimeoutException) {
                            break
                        }
                        val sender = packet.address.hostAddress ?: continue
                        MdnsReply.findHost(buffer.copyOf(packet.length), sender, discoveryKey)
                            ?.let { return@withContext it }
                    }
                }
                null
            }
        } catch (_: IOException) {
            null
        }
    }
}

internal object MdnsReply {
    private val FIELDS = Regex("n=([0-9a-f]{32}).{1,2}t=([0-9a-f]{32}).{1,2}p=([0-9]{1,5})", RegexOption.DOT_MATCHES_ALL)

    /** Asks for `_lanclip._tcp.local` services, with the answer sent directly back to this phone. */
    val QUERY: ByteArray = ByteArrayOutputStream().apply {
        write(byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        for (label in listOf("_lanclip", "_tcp", "local")) {
            write(label.length)
            write(label.toByteArray(Charsets.US_ASCII))
        }
        write(byteArrayOf(0, 0, 12, 0x80.toByte(), 1))
    }.toByteArray()

    /**
     * Picks the record out of the packet by its text fields. A strict DNS parser would add nothing:
     * whatever is found counts only if its tag matches the address that sent it.
     */
    fun findHost(packet: ByteArray, sender: String, discoveryKey: ByteArray): Endpoint? =
        FIELDS.findAll(String(packet, Charsets.ISO_8859_1)).firstNotNullOfOrNull { match ->
            val (nonce, tag, port) = match.destructured
            HostAnnouncement.verify(discoveryKey, nonce, tag, sender, port.toInt())
        }
}

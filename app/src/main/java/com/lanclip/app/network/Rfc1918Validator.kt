package com.lanclip.app.network

object Rfc1918Validator {

    /**
     * Strictly parses a dotted-quad IPv4 literal and accepts ONLY RFC 1918 private addresses:
     * 10.0.0.0/8, 172.16.0.0/12, or 192.168.0.0/16.
     */
    fun parsePrivateIpv4Octets(ip: String): ByteArray? {
        val parts = ip.split('.')
        if (parts.size != 4) return null

        val octets = IntArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3) return null
            if (part.length > 1 && part[0] == '0') return null
            if (!part.all { it in '0'..'9' }) return null
            val v = part.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            octets[i] = v
        }

        val isPrivate = when (octets[0]) {
            10 -> true
            172 -> octets[1] in 16..31
            192 -> octets[1] == 168
            else -> false
        }
        if (!isPrivate) return null

        return byteArrayOf(
            octets[0].toByte(),
            octets[1].toByte(),
            octets[2].toByte(),
            octets[3].toByte(),
        )
    }

    fun isPrivateRfc1918(ip: String): Boolean = parsePrivateIpv4Octets(ip) != null

    fun requireRfc1918(ip: String, port: Int): ByteArray {
        require(port in 1..65535) { "Invalid port: $port" }
        return parsePrivateIpv4Octets(ip)
            ?: throw SecurityException("Refused non-RFC 1918 IP address: $ip")
    }
}

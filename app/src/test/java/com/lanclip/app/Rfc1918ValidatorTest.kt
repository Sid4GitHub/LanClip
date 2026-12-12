package com.lanclip.app

import com.lanclip.app.network.Rfc1918Validator
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class Rfc1918ValidatorTest {

    @Test
    fun acceptsValidRfc1918Addresses() {
        assertTrue(Rfc1918Validator.isPrivateRfc1918("192.168.1.42"))
        assertTrue(Rfc1918Validator.isPrivateRfc1918("10.0.0.1"))
        assertTrue(Rfc1918Validator.isPrivateRfc1918("172.16.0.1"))
        assertTrue(Rfc1918Validator.isPrivateRfc1918("172.31.255.254"))
    }

    @Test
    fun rejectsPublicLoopbackApipaHostnamesAndIpv6() {
        assertFalse(Rfc1918Validator.isPrivateRfc1918("127.0.0.1"))
        assertFalse(Rfc1918Validator.isPrivateRfc1918("169.254.10.20"))
        assertFalse(Rfc1918Validator.isPrivateRfc1918("172.15.255.255"))
        assertFalse(Rfc1918Validator.isPrivateRfc1918("172.32.0.1"))
        assertFalse(Rfc1918Validator.isPrivateRfc1918("8.8.8.8"))
        assertFalse(Rfc1918Validator.isPrivateRfc1918("192.168.01.1"))
        assertFalse(Rfc1918Validator.isPrivateRfc1918("evil.example"))
        assertFalse(Rfc1918Validator.isPrivateRfc1918("::1"))

        assertThrows(SecurityException::class.java) {
            Rfc1918Validator.requireRfc1918("1.1.1.1", 54821)
        }
    }
}

package com.checkpointvpn.oneclick.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TotpTest {
    @Test
    fun rfc6238Sha1AtT59() {
        val key = "12345678901234567890".toByteArray(Charsets.UTF_8)
        assertEquals("94287082", Totp.generate(key, digits = 8, period = 30, epochSeconds = 59))
        assertEquals("287082", Totp.generate(key, digits = 6, period = 30, epochSeconds = 59))
    }

    @Test
    fun base32DecodeFoobar() {
        assertArrayEquals("foobar".toByteArray(Charsets.UTF_8), Totp.decodeBase32("MZXW6YTBOI"))
        assertArrayEquals("foobar".toByteArray(Charsets.UTF_8), Totp.decodeBase32("mzxw 6ytb oi=="))
    }

    @Test
    fun parseOtpauthUri() {
        val secret = Totp.parseSecret("otpauth://totp/Work:user?secret=JBSWY3DPEHPK3PXP&period=30&digits=6")
        assertEquals(30, secret.period)
        assertEquals(6, secret.digits)
        assertEquals(10, secret.key.size)
    }

    @Test
    fun rejectsMigrationAndInvalidBase32() {
        assertThrows(Totp.TotpException::class.java) {
            Totp.normalizedSecret("otpauth-migration://offline?data=abc")
        }
        assertThrows(Totp.TotpException::class.java) {
            Totp.parseSecret("NOT-VALID-BASE32!!!")
        }
    }
}

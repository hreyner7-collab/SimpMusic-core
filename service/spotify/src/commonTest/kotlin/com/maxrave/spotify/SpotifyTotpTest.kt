package com.maxrave.spotify

import com.maxrave.spotify.auth.SpotifyTotp
import com.maxrave.spotify.auth.generateTotp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SpotifyTotpTest {
    @Test
    fun rfc6238Sha1VectorsMatchExactSixDigitOtp() {
        // ASCII "12345678901234567890" encoded in RFC 4648 Base32
        val base32Secret = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
        assertEquals("287082", SpotifyTotp.computeRfc6238Totp(base32Secret, 59_000L))
        assertEquals("081804", SpotifyTotp.computeRfc6238Totp(base32Secret, 1_111_111_109_000L))
        assertEquals("050471", SpotifyTotp.computeRfc6238Totp(base32Secret, 1_111_111_111_000L))
        assertEquals("005924", SpotifyTotp.computeRfc6238Totp(base32Secret, 1_234_567_890_000L))
    }

    @Test
    fun pureKmpTotpMatchesPlatformGoogleAuthenticatorBitForBit() {
        val secrets =
            listOf(
                "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ",
                "JBSWY3DPEHPK3PXP",
                "MFRGGZDFMZTWQ2LKNNWG23Q",
            )
        val timestamps =
            listOf(
                59_000L,
                1_111_111_109_000L,
                1_234_567_890_000L,
                1_700_000_000_000L,
                1_765_000_000_000L,
            )
        for (secret in secrets) {
            for (ts in timestamps) {
                assertEquals(
                    generateTotp(secret, ts),
                    SpotifyTotp.computeRfc6238Totp(secret, ts),
                    "Mismatch for secret=$secret ts=$ts",
                )
            }
        }
    }

    @Test
    fun spotifyV22SecretProducesRealSixDigitTotpNotStubZeros() {
        val otp = SpotifyTotp.at(1_765_000_000_000L, SpotifyTotp.TOTP_SECRET_V22)
        assertEquals(6, otp.length)
        assertTrue(otp.all { it.isDigit() }, "OTP must be 6 digits: $otp")
        assertNotEquals("000000", otp)
    }
}

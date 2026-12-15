package com.maxrave.ktorext.crypto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HmacTest {
    @Test
    fun hmacSha256MatchesStandardVector() {
        val hmac = Hmac("HmacSHA256", "key")
        val digest = hmac.generateHmac("The quick brown fox jumps over the lazy dog")
        assertEquals("97yD9DBThCSxMpjmqm+xQ+9NWaFJRhdZl0edvC0aPNg=", digest)
        assertTrue(hmac.validateHmac("The quick brown fox jumps over the lazy dog", digest))
        assertFalse(hmac.validateHmac("The quick brown fox jumps over the lazy dog", "invalid"))
    }

    @Test
    fun macTimestampPairProducesValidSignatureAndFreshTimestamp() {
        val hmac = Hmac("HmacSHA256", "simpmusic-lyrics")
        val (mac, ts) = hmac.getMacTimestampPair(HmacUri.BASE_HMAC_URI)
        assertTrue(mac.isNotBlank())
        assertTrue(ts.toLongOrNull() != null && ts.toLong() > 1_700_000_000_000L)
        assertTrue(hmac.isValidTimestamp(ts))
        assertTrue(hmac.validateHmac("$ts${HmacUri.BASE_HMAC_URI}", mac))
    }
}

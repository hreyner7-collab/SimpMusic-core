package com.maxrave.data

import com.maxrave.domain.extension.normalizeNetscapeCookieTimestamps
import com.maxrave.kotlinytmusicscraper.utils.normalizeCookieString
import com.maxrave.kotlinytmusicscraper.utils.parseCookieString
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CookieTimestampNormalizationTest {
    @Test
    fun normalizes17DigitWebKitMicrosecondsToUnixSeconds() {
        val raw =
            buildString {
                appendLine("# Netscape HTTP Cookie File")
                appendLine("#HttpOnly_.youtube.com\tTRUE\t/\tTRUE\t13467491652836597\tSID\tabc123")
                appendLine(".youtube.com\tTRUE\t/\tTRUE\t1823018052\tSAPISID\txyz789")
            }
        val normalized = normalizeNetscapeCookieTimestamps(raw)
        val lines = normalized.lines().filter { it.isNotBlank() }
        assertEquals("# Netscape HTTP Cookie File", lines[0])
        val sidExpiry = lines[1].split("\t")[4].toLong()
        assertTrue(sidExpiry in 1_700_000_000L..2_100_000_000L, "Expected 10-digit Unix seconds, got $sidExpiry")
        assertEquals("1823018052", lines[2].split("\t")[4])
    }

    @Test
    fun parseAndNormalizeCookieStringHandlesBase64EqualsAndMalformedSegments() {
        val raw = "SAPISID=abc/def;VISITOR_PRIVACY_METADATA=CgJVUxIEGgAgWg%3D%3D==;brokenSegment; PREF=f1=50000000&hl=en"
        val map = parseCookieString(raw)
        assertEquals("abc/def", map["SAPISID"])
        assertEquals("CgJVUxIEGgAgWg%3D%3D==", map["VISITOR_PRIVACY_METADATA"])
        assertEquals("f1=50000000&hl=en", map["PREF"])
        assertFalse(map.containsKey("brokenSegment"))

        val cleaned = normalizeCookieString(raw)
        assertFalse(cleaned.contains("brokenSegment"))
        assertTrue(cleaned.contains("VISITOR_PRIVACY_METADATA=CgJVUxIEGgAgWg%3D%3D=="))
    }
}

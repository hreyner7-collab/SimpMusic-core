package com.maxrave.domain.data.player

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class HeadChunkCacheTest {
    @AfterTest
    fun tearDown() {
        HeadChunkCache.onEvict = null
        HeadChunkCache.clear()
    }

    @Test
    fun matchesAcrossCpnAndRangeQueryMutations() {
        val rawUrl = "https://rr2---sn-abc.googlevideo.com/videoplayback?expire=1800000000&itag=251&c=ANDROID_VR"
        val payload = ByteArray(4096) { (it and 0x7F).toByte() }
        HeadChunkCache.put(rawUrl, payload, totalLength = 3_850_000L)

        val withCpnAndRange = "$rawUrl&cpn=AbCdEf1234567890&range=0-3849999"
        val withOnlyCpn = "$rawUrl&cpn=AbCdEf1234567890"

        val hit1 = HeadChunkCache.get(withCpnAndRange)
        assertNotNull(hit1)
        assertContentEquals(payload, hit1.bytes)
        assertEquals(3_850_000L, hit1.totalLength)

        val hit2 = HeadChunkCache.get(withOnlyCpn)
        assertNotNull(hit2)
        assertContentEquals(payload, hit2.bytes)
    }

    @Test
    fun enforcesBoundedEntryAndMemoryCap() {
        val oversized = ByteArray(200_000) { 0x4F }
        val totalPuts = HeadChunkCache.MAX_ENTRIES + 2
        for (i in 0 until totalPuts) {
            HeadChunkCache.put("https://cdn.example.com/track_$i.webm", oversized, totalLength = 5_000_000L)
        }

        assertNull(HeadChunkCache.get("https://cdn.example.com/track_0.webm"))
        assertNull(HeadChunkCache.get("https://cdn.example.com/track_1.webm"))
        val hitFirstKept = HeadChunkCache.get("https://cdn.example.com/track_2.webm")
        val hitLastKept = HeadChunkCache.get("https://cdn.example.com/track_${totalPuts - 1}.webm")
        assertNotNull(hitFirstKept)
        assertNotNull(hitLastKept)
        assertEquals(HeadChunkCache.MAX_CHUNK_BYTES, hitFirstKept.bytes.size)
        assertEquals(HeadChunkCache.MAX_CHUNK_BYTES, hitLastKept.bytes.size)
        assertTrue(HeadChunkCache.totalBufferedBytes() <= HeadChunkCache.MAX_ENTRIES * HeadChunkCache.MAX_CHUNK_BYTES)
    }

    @Test
    fun evictsExpiredEntriesCleanly() {
        val clock = TestTimeSource()
        val url = "https://aac.saavncdn.com/123/track_320.mp4"
        HeadChunkCache.put(
            url = url,
            bytes = ByteArray(1024) { 1 },
            totalLength = 8_000_000L,
            timeSource = clock,
            ttl = 90.seconds,
        )
        assertNotNull(HeadChunkCache.get(url))

        clock += 91.seconds
        assertNull(HeadChunkCache.get(url))
    }

    @Test
    fun invokesOnEvictHookOnRemoveAndClear() {
        val evicted = mutableListOf<String>()
        HeadChunkCache.onEvict = { evicted.add(it) }

        val rawUrl = "https://rr2---sn-abc.googlevideo.com/videoplayback?expire=1800000000&itag=251"
        val withParams = "$rawUrl&cpn=TestCpn&range=0-131071"
        HeadChunkCache.put(rawUrl, ByteArray(128) { 7 }, totalLength = 1_000_000L)

        HeadChunkCache.remove(withParams)
        assertEquals(listOf(rawUrl), evicted)
        assertNull(HeadChunkCache.get(rawUrl))

        // Removing a URL not present in Kotlin cache still notifies the hook (e.g. native cache eviction)
        val nativeOnlyUrl = "https://aac.saavncdn.com/999/native_only.mp4"
        HeadChunkCache.remove(nativeOnlyUrl)
        assertEquals(listOf(rawUrl, nativeOnlyUrl), evicted)

        // clear() notifies for remaining entries
        evicted.clear()
        HeadChunkCache.put(rawUrl, ByteArray(128) { 9 }, totalLength = 1_000_000L)
        HeadChunkCache.clear()
        assertEquals(listOf(rawUrl), evicted)
    }
}

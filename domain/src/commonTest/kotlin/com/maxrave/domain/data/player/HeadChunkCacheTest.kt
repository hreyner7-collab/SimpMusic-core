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
    @OptIn(kotlin.time.ExperimentalTime::class)
    @AfterTest
    fun tearDown() {
        HeadChunkCache.onEvict = null
        HeadChunkCache.wallClockEpochMs = { kotlin.time.Clock.System.now().toEpochMilliseconds() }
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

    @Test
    fun sanitizesPoisonedTotalLengthOnPut() {
        val fullCap = ByteArray(HeadChunkCache.MAX_CHUNK_BYTES) { 0x2A }
        val urlPoisonedCap = "https://rr1---sn.googlevideo.com/videoplayback?itag=251&id=poisoned_cap"
        HeadChunkCache.put(urlPoisonedCap, fullCap, totalLength = HeadChunkCache.MAX_CHUNK_BYTES.toLong())
        val capEntry = HeadChunkCache.get(urlPoisonedCap)
        assertNotNull(capEntry)
        assertNull(capEntry.totalLength, "128 KiB head chunk with totalLength == 128 KiB must be sanitized to null")

        val urlShorterThanBytes = "https://rr1---sn.googlevideo.com/videoplayback?itag=251&id=shorter"
        HeadChunkCache.put(urlShorterThanBytes, ByteArray(4096) { 1 }, totalLength = 2048L)
        val shortEntry = HeadChunkCache.get(urlShorterThanBytes)
        assertNotNull(shortEntry)
        assertNull(shortEntry.totalLength, "totalLength < head bytes size must be sanitized to null")

        val urlGenuineSmall = "https://rr1---sn.googlevideo.com/videoplayback?itag=251&id=small"
        HeadChunkCache.put(urlGenuineSmall, ByteArray(4096) { 1 }, totalLength = 4096L)
        val smallEntry = HeadChunkCache.get(urlGenuineSmall)
        assertNotNull(smallEntry)
        assertEquals(4096L, smallEntry.totalLength)

        val urlValidLarge = "https://rr1---sn.googlevideo.com/videoplayback?itag=251&id=large"
        HeadChunkCache.put(urlValidLarge, fullCap, totalLength = 4_500_000L)
        val largeEntry = HeadChunkCache.get(urlValidLarge)
        assertNotNull(largeEntry)
        assertEquals(4_500_000L, largeEntry.totalLength)
    }

    @Test
    fun promotesAccessedEntryToMruAndNotifiesOnEvictOnCapacityOverflow() {
        val evicted = mutableListOf<String>()
        HeadChunkCache.onEvict = { evicted.add(it) }

        val chunk = ByteArray(1024) { 0x33 }
        for (i in 0 until HeadChunkCache.MAX_ENTRIES) {
            HeadChunkCache.put("https://cdn.example.com/lru_$i.webm", chunk, totalLength = 3_000_000L)
        }
        assertTrue(evicted.isEmpty())

        // Touch entry 0 so it becomes MRU; entry 1 is now LRU and should be evicted next.
        assertNotNull(HeadChunkCache.get("https://cdn.example.com/lru_0.webm"))

        HeadChunkCache.put("https://cdn.example.com/lru_new.webm", chunk, totalLength = 3_000_000L)

        assertNotNull(HeadChunkCache.get("https://cdn.example.com/lru_0.webm"), "Recently accessed entry must survive LRU eviction")
        assertNull(HeadChunkCache.get("https://cdn.example.com/lru_1.webm"), "Least recently used entry must be evicted")
        assertEquals(listOf("https://cdn.example.com/lru_1.webm"), evicted)
    }

    @Test
    fun notifiesOnEvictWhenExpiredEntriesArePrunedDuringPut() {
        val clock = TestTimeSource()
        val evicted = mutableListOf<String>()
        HeadChunkCache.onEvict = { evicted.add(it) }

        val expiredUrl = "https://cdn.example.com/short_ttl.webm"
        HeadChunkCache.put(expiredUrl, ByteArray(512) { 2 }, totalLength = 2_000_000L, timeSource = clock, ttl = 30.seconds)

        clock += 31.seconds
        HeadChunkCache.put("https://cdn.example.com/fresh.webm", ByteArray(512) { 3 }, totalLength = 2_000_000L, timeSource = clock)

        assertEquals(listOf(expiredUrl), evicted)
    }

    @Test
    fun evictsEntriesWhenWallClockAdvancesPastTtlDuringDozeSleep() {
        val frozenMonotonic = TestTimeSource()
        var wallMs = 1_750_000_000_000L
        HeadChunkCache.wallClockEpochMs = { wallMs }
        val evicted = mutableListOf<String>()
        HeadChunkCache.onEvict = { evicted.add(it) }

        val url = "https://aac.saavncdn.com/doze/track_320.mp4"
        HeadChunkCache.put(
            url = url,
            bytes = ByteArray(1024) { 5 },
            totalLength = 5_000_000L,
            timeSource = frozenMonotonic,
            ttl = 180.seconds,
        )
        assertNotNull(HeadChunkCache.get(url))

        // Simulate Android Doze overnight: monotonic clock stays frozen while wall clock advances 12h.
        wallMs += 12L * 60L * 60L * 1000L
        assertNull(HeadChunkCache.get(url), "Overnight Doze entry must expire even when monotonic clock is frozen")
        assertEquals(listOf(url), evicted)
    }

    @Test
    fun rejectsAndEvictsGoogleVideoUrlsExpiredByQueryParam() {
        val clock = TestTimeSource()
        var wallMs = 1_750_000_000_000L
        val nowSec = wallMs / 1000L
        HeadChunkCache.wallClockEpochMs = { wallMs }

        // Already-expired URL must never be stored in HeadChunkCache
        val alreadyExpired = "https://rr1---sn.googlevideo.com/videoplayback?expire=${nowSec - 10}&itag=251"
        HeadChunkCache.put(alreadyExpired, ByteArray(1024) { 1 }, totalLength = 2_000_000L, timeSource = clock)
        assertNull(HeadChunkCache.get(alreadyExpired))

        // Fresh URL becomes invalid once wall clock enters the 30s safety margin before expire=
        val soonExpiring = "https://rr1---sn.googlevideo.com/videoplayback?expire=${nowSec + 60}&itag=251"
        HeadChunkCache.put(soonExpiring, ByteArray(1024) { 2 }, totalLength = 2_000_000L, timeSource = clock)
        assertNotNull(HeadChunkCache.get(soonExpiring))

        wallMs += 35_000L
        assertNull(
            HeadChunkCache.get(soonExpiring),
            "URL within 30s of googlevideo expire= must be evicted even before monotonic TTL elapses",
        )
    }

    @Test
    fun normalizesCaseInsensitiveCpnAndRangeParams() {
        val baseUrl = "https://rr2---sn-abc.googlevideo.com/videoplayback?expire=1800000000&itag=251&c=ANDROID_VR"
        val payload = ByteArray(1024) { 0x55 }
        HeadChunkCache.put("$baseUrl&RANGE=0-131071&CPN=UpperCaseCpn", payload, totalLength = 2_000_000L)

        val hit = HeadChunkCache.get("$baseUrl&cpn=LowerCaseCpn")
        assertNotNull(hit)
        assertContentEquals(payload, hit.bytes)
    }

    @Test
    fun removeNotifiesOnEvictForPrunedExpiredEntriesToo() {
        val clock = TestTimeSource()
        val evicted = mutableListOf<String>()
        HeadChunkCache.onEvict = { evicted.add(it) }

        val expiredUrl = "https://cdn.example.com/expired_during_remove.webm"
        val activeUrl = "https://cdn.example.com/explicitly_removed.webm"
        HeadChunkCache.put(expiredUrl, ByteArray(512) { 1 }, totalLength = 2_000_000L, timeSource = clock, ttl = 20.seconds)
        HeadChunkCache.put(activeUrl, ByteArray(512) { 2 }, totalLength = 2_000_000L, timeSource = clock, ttl = 180.seconds)

        clock += 25.seconds
        HeadChunkCache.remove(activeUrl)

        assertTrue(activeUrl in evicted, "Explicitly removed URL must trigger onEvict")
        assertTrue(expiredUrl in evicted, "Expired entry pruned during remove() must also trigger onEvict")
    }
}

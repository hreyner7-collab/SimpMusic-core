package com.maxrave.data.mediaservice

import kotlin.test.Test
import kotlin.test.assertEquals

class IosDurationAccuracyTest {
    @Test
    fun clampsCoreMediaDoubleDurationBackToAuthoritativeMetadata() {
        // Real bug observed on iPhone 11: "Chasing That Feeling" (3:41 = 221s) reported as 7:22 (442s)
        assertEquals(221_000L, resolveAccurateIosDurationMs(rawPlayerMs = 442_000L, knownMetadataMs = 221_000L))
        // Real bug observed on iPhone 11: "Sprinter" (3:49 = 229s) reported as 7:38 (458s)
        assertEquals(229_000L, resolveAccurateIosDurationMs(rawPlayerMs = 458_000L, knownMetadataMs = 229_000L))
        // Normal close duration keeps precise player timing
        assertEquals(222_500L, resolveAccurateIosDurationMs(rawPlayerMs = 222_500L, knownMetadataMs = 221_000L))
        // Unresolved player duration falls back immediately to metadata
        assertEquals(221_000L, resolveAccurateIosDurationMs(rawPlayerMs = 0L, knownMetadataMs = 221_000L))
    }

    @Test
    fun extractsExactDurationFromYoutubeStreamUrl() {
        val url = "https://rr5---sn-abc.googlevideo.com/videoplayback?expire=179&itag=140&dur=221.345&range=0-3591234"
        assertEquals(221_345L, extractStreamUrlDurationMs(url))
        assertEquals(0L, extractStreamUrlDurationMs("https://aac.saavncdn.com/123/audio_320.mp4"))
    }
}

package com.maxrave.data

import com.maxrave.data.repository.StreamRepositoryImpl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StreamRepositoryUrlAndRefreshTest {
    @Test
    fun buildPlayableStreamUrlNeverAppendsConflictingRangeAndStripsExistingRange() {
        val rawTvUrl =
            "https://rr2---sn-abc.googlevideo.com/videoplayback?expire=1800000000&itag=251&clen=3850000&c=TVHTML5_SIMPLY"
        val resolved = StreamRepositoryImpl.buildPlayableStreamUrl(rawTvUrl, cpnValue = "AbCdEf1234", isManifest = false)
        assertFalse(resolved.contains("range="), "Progressive stream URL must never contain conflicting range= query param: $resolved")
        assertTrue(resolved.contains("&cpn=AbCdEf1234"), "Expected cpn= to be appended: $resolved")

        val withPreexistingRange =
            "https://rr2---sn-abc.googlevideo.com/videoplayback?range=0-3849999&expire=1800000000&itag=251&c=WEB_REMIX"
        val cleaned = StreamRepositoryImpl.buildPlayableStreamUrl(withPreexistingRange, cpnValue = "XyZ987", isManifest = false)
        assertFalse(cleaned.contains("range="), "Pre-existing range= query param must be stripped: $cleaned")
        assertEquals(
            "https://rr2---sn-abc.googlevideo.com/videoplayback?expire=1800000000&itag=251&c=WEB_REMIX&cpn=XyZ987",
            cleaned,
        )
    }

    @Test
    fun buildPlayableStreamUrlDoesNotDuplicateCpnAndPreservesManifestUrls() {
        val alreadyHasCpn =
            "https://rr1---sn-abc.googlevideo.com/videoplayback?expire=1800000000&itag=140&cpn=OriginalCpn&range=0-131071"
        val cleaned = StreamRepositoryImpl.buildPlayableStreamUrl(alreadyHasCpn, cpnValue = "NewCpn", isManifest = false)
        assertEquals(
            "https://rr1---sn-abc.googlevideo.com/videoplayback?expire=1800000000&itag=140&cpn=OriginalCpn",
            cleaned,
        )

        val hlsManifest = "https://manifest.googlevideo.com/api/manifest/hls_playlist/range=0-100/index.m3u8"
        val manifestResult = StreamRepositoryImpl.buildPlayableStreamUrl(hlsManifest, cpnValue = null, isManifest = true)
        assertEquals(hlsManifest, manifestResult)
    }

    @Test
    fun isUrlExpiredByQueryParamDetectsExpiredAndNearExpiryGoogleVideoUrls() {
        val nowEpoch = 1_800_000_000L
        val expiredUrl = "https://rr2---sn-abc.googlevideo.com/videoplayback?expire=${nowEpoch - 10}&itag=251"
        val nearExpiryUrl = "https://rr2---sn-abc.googlevideo.com/videoplayback?expire=${nowEpoch + 60}&itag=251"
        val freshUrl = "https://rr2---sn-abc.googlevideo.com/videoplayback?expire=${nowEpoch + 3600}&itag=251"
        val externalUrl = "https://aac.saavncdn.com/123/track_320.mp4"

        assertTrue(StreamRepositoryImpl.isUrlExpiredByQueryParam(expiredUrl, nowEpochSeconds = nowEpoch))
        assertTrue(StreamRepositoryImpl.isUrlExpiredByQueryParam(nearExpiryUrl, nowEpochSeconds = nowEpoch))
        assertFalse(StreamRepositoryImpl.isUrlExpiredByQueryParam(freshUrl, nowEpochSeconds = nowEpoch))
        assertFalse(StreamRepositoryImpl.isUrlExpiredByQueryParam(externalUrl, nowEpochSeconds = nowEpoch))
        assertFalse(StreamRepositoryImpl.isUrlExpiredByQueryParam(null, nowEpochSeconds = nowEpoch))
        // Proactive 15-min refresh threshold check
        val within15MinUrl = "https://rr2---sn-abc.googlevideo.com/videoplayback?expire=${nowEpoch + 600}&itag=251"
        assertTrue(
            StreamRepositoryImpl.isUrlExpiredByQueryParam(
                within15MinUrl,
                nowEpochSeconds = nowEpoch,
                safetyMarginSeconds = 15L * 60L,
            ),
        )
    }

    @Test
    fun invalidationTrackerRotatesExtractorOnSameTrackRepeatAndCrossTrackBurst() {
        val tracker = StreamRepositoryImpl.InvalidationRotationTracker()
        val t0 = 1_750_000_000_000L

        // Same-track repeat within 5 min triggers rotation on 2nd failure
        assertFalse(tracker.recordAndShouldRotate("trackA", t0))
        assertTrue(tracker.recordAndShouldRotate("trackA", t0 + 12_000L))

        // Cross-track 24h session rot: 3 distinct tracks failing within 5 min triggers rotation
        val burstTracker = StreamRepositoryImpl.InvalidationRotationTracker()
        assertFalse(burstTracker.recordAndShouldRotate("song1", t0))
        assertFalse(burstTracker.recordAndShouldRotate("song2", t0 + 15_000L))
        assertTrue(burstTracker.recordAndShouldRotate("song3", t0 + 30_000L))

        // Failures spaced outside the 5-min window do not trigger false rotations
        val spacedTracker = StreamRepositoryImpl.InvalidationRotationTracker()
        assertFalse(spacedTracker.recordAndShouldRotate("songX", t0))
        assertFalse(spacedTracker.recordAndShouldRotate("songX", t0 + StreamRepositoryImpl.REPEATED_INVALIDATION_WINDOW_MS + 1_000L))
    }
}

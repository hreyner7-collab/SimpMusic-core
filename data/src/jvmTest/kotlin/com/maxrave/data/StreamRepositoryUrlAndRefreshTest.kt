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

    @Test
    fun invalidationTrackerDeduplicatesPairedVideoPrefixCalls() {
        val tracker = StreamRepositoryImpl.InvalidationRotationTracker()
        val t0 = 1_750_000_000_000L

        // Paired audio + video_<id> invalidations from CrossfadeExoPlayerAdapter count as 1 event
        assertFalse(tracker.recordAndShouldRotate("song1", t0))
        assertFalse(tracker.recordAndShouldRotate("${com.maxrave.common.MERGING_DATA_TYPE.VIDEO}song1", t0 + 10L))

        // Second distinct track with paired video_<id> still only brings distinct failures to 2 (< 3 burst threshold)
        assertFalse(tracker.recordAndShouldRotate("song2", t0 + 5_000L))
        assertFalse(tracker.recordAndShouldRotate("${com.maxrave.common.MERGING_DATA_TYPE.VIDEO}song2", t0 + 5_010L))

        // Third distinct track triggers cross-track burst rotation
        assertTrue(tracker.recordAndShouldRotate("song3", t0 + 10_000L))

        // Genuine repeat on the same track after the paired dedup window still rotates
        val repeatTracker = StreamRepositoryImpl.InvalidationRotationTracker()
        assertFalse(repeatTracker.recordAndShouldRotate("trackZ", t0))
        assertFalse(repeatTracker.recordAndShouldRotate("${com.maxrave.common.MERGING_DATA_TYPE.VIDEO}trackZ", t0 + 5L))
        assertTrue(repeatTracker.recordAndShouldRotate("trackZ", t0 + 3_000L))
    }

    @Test
    fun buildPlayableStreamUrlPreservesClientQueryParamForUserAgentMatching() {
        val clients = listOf("ANDROID_VR", "VISIONOS", "IOS", "TVHTML5_SIMPLY", "WEB_REMIX")
        for (client in clients) {
            val raw = "https://rr3---sn-xyz.googlevideo.com/videoplayback?expire=1800000000&itag=251&c=$client&RANGE=0-131071"
            val cleaned = StreamRepositoryImpl.buildPlayableStreamUrl(raw, cpnValue = "Cpn123", isManifest = false)
            assertTrue(cleaned.contains("c=$client"), "Client param c=$client must be preserved: $cleaned")
            assertFalse(cleaned.contains("range=", ignoreCase = true), "range= must be stripped: $cleaned")
            assertTrue(cleaned.contains("&cpn=Cpn123"), "cpn= must be appended: $cleaned")
        }
    }

    @Test
    fun normalizeBaseVideoIdStripsVideoPrefix() {
        assertEquals("abc123", StreamRepositoryImpl.normalizeBaseVideoId("abc123"))
        assertEquals(
            "abc123",
            StreamRepositoryImpl.normalizeBaseVideoId("${com.maxrave.common.MERGING_DATA_TYPE.VIDEO}abc123"),
        )
    }

    @Test
    fun shouldRotateExtractorImmediatelyWhenFreshYoutubeUrlFails() {
        // First failure on a fresh unexpired YouTube URL rotates immediately (PO-token 768 KiB cliff recovery)
        assertTrue(
            StreamRepositoryImpl.shouldRotateExtractorOnInvalidation(
                repeatedFailure = false,
                freshYoutubeCandidateUrl = "https://rr2---sn-abc.googlevideo.com/videoplayback?expire=1900000000&itag=251&c=VISIONOS",
            ),
        )
        // First failure with no fresh YouTube URL (e.g. expired cache or external CDN) does not rotate
        assertFalse(
            StreamRepositoryImpl.shouldRotateExtractorOnInvalidation(
                repeatedFailure = false,
                freshYoutubeCandidateUrl = null,
            ),
        )
        // Repeated failure always rotates even without a fresh YouTube candidate URL
        assertTrue(
            StreamRepositoryImpl.shouldRotateExtractorOnInvalidation(
                repeatedFailure = true,
                freshYoutubeCandidateUrl = null,
            ),
        )
    }
}

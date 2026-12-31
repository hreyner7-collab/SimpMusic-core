package com.maxrave.media3.exoplayer

import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import com.maxrave.media3.audio.CrossfadeFilterAudioProcessor
import com.maxrave.media3.audio.SleepFadeAudioProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@UnstableApi
class CrossfadeExoPlayerGuardsTest {
    @Test
    fun loadControlConfigMaintainsNonZeroStartupAndRebufferCushion() {
        assertTrue(
            "Startup buffer must hold >= 1.5s cushion to prevent 2-3s tail handoff stalls",
            AndroidLoadControlConfig.BUFFER_FOR_PLAYBACK_MS >= 1_500,
        )
        assertTrue(
            "Rebuffer threshold must hold >= 2.0s to prevent stutter loops",
            AndroidLoadControlConfig.BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS >= 2_000,
        )
        assertTrue(AndroidLoadControlConfig.MIN_BUFFER_MS >= 90_000)
        assertTrue(AndroidLoadControlConfig.MAX_BUFFER_MS >= 240_000)
        assertTrue(AndroidLoadControlConfig.BUFFER_FOR_PLAYBACK_MS <= AndroidLoadControlConfig.MIN_BUFFER_MS)
    }

    @Test
    fun precacheDelayGuardHoldsBackDuringFirstSecondsUntilHealthyForwardBuffer() {
        // Still buffering -> always delay precache
        assertTrue(
            shouldDelayPrecacheForCurrentTrack(
                playbackState = Player.STATE_BUFFERING,
                positionMs = 0L,
                bufferedPositionMs = 20_000L,
                durationMs = 180_000L,
            ),
        )
        // STATE_READY at 0.2s with only 2.5s buffered -> MUST delay precache so Song #2 does not starve Song #1
        assertTrue(
            shouldDelayPrecacheForCurrentTrack(
                playbackState = Player.STATE_READY,
                positionMs = 200L,
                bufferedPositionMs = 2_700L,
                durationMs = 180_000L,
            ),
        )
        // STATE_READY with >= 15s buffered ahead -> safe to start precaching next track
        assertFalse(
            shouldDelayPrecacheForCurrentTrack(
                playbackState = Player.STATE_READY,
                positionMs = 2_000L,
                bufferedPositionMs = 17_000L,
                durationMs = 180_000L,
            ),
        )
        // Short 10s track fully buffered -> safe to precache even though lead < 15s
        assertFalse(
            shouldDelayPrecacheForCurrentTrack(
                playbackState = Player.STATE_READY,
                positionMs = 1_000L,
                bufferedPositionMs = 9_500L,
                durationMs = 10_000L,
            ),
        )
    }

    @Test
    fun partialPlayerCacheEvictionGuardEvictsTinyOrMismatchedSpansAndKeepsSubstantialMatchingPrefix() {
        // Nothing cached -> no eviction needed
        assertFalse(
            shouldEvictPartialPlayerCacheSpan(
                cachedBytesAtStart = 0L,
                cachedContentLength = C.LENGTH_UNSET.toLong(),
                expectedContentLength = 3_800_000L,
            ),
        )
        // Tiny 64 KiB partial prefix (~2-3s) -> evict so HeadChunkDataSource/HTTP streams cleanly without a 2-3s cold-open stall
        assertTrue(
            shouldEvictPartialPlayerCacheSpan(
                cachedBytesAtStart = 65_536L,
                cachedContentLength = 3_800_000L,
                expectedContentLength = 3_800_000L,
            ),
        )
        // Substantial 512 KiB prefix with mismatched content length (quality/container changed) -> evict to prevent splice corruption
        assertTrue(
            shouldEvictPartialPlayerCacheSpan(
                cachedBytesAtStart = 512L * 1024L,
                cachedContentLength = 2_900_000L,
                expectedContentLength = 3_800_000L,
            ),
        )
        // Substantial 512 KiB prefix with matching content length -> keep
        assertFalse(
            shouldEvictPartialPlayerCacheSpan(
                cachedBytesAtStart = 512L * 1024L,
                cachedContentLength = 3_800_000L,
                expectedContentLength = 3_800_000L,
            ),
        )
    }

    @Test
    fun pcm16OnlyProcessorsAreInactiveOnFloatPcmAndActiveOnPcm16() {
        val crossfade = CrossfadeFilterAudioProcessor()
        val sleepFade = SleepFadeAudioProcessor { 1f }
        val floatFmt = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT)
        val pcm16Fmt = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)

        assertEquals(AudioProcessor.AudioFormat.NOT_SET, crossfade.configure(floatFmt))
        crossfade.flush()
        assertFalse("CrossfadeFilter must not claim active on unsupported float PCM", crossfade.isActive())

        assertEquals(AudioProcessor.AudioFormat.NOT_SET, sleepFade.configure(floatFmt))
        sleepFade.flush()
        assertFalse("SleepFade must not claim active on unsupported float PCM", sleepFade.isActive())

        assertEquals(pcm16Fmt, crossfade.configure(pcm16Fmt))
        crossfade.flush()
        assertTrue(crossfade.isActive())

        assertEquals(pcm16Fmt, sleepFade.configure(pcm16Fmt))
        sleepFade.flush()
        assertTrue(sleepFade.isActive())
    }

    @Test
    fun formatPlaybackExceptionDetailsIncludesCodeAndNestedCauseChain() {
        val rootCause = SocketTimeoutException("Read timed out after 30000ms")
        val wrapped = IOException("Upstream tail failed", rootCause)
        val formatted =
            formatPlaybackErrorDetails(
                errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT",
                errorCode = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                message = "Source error",
                cause = wrapped,
            )
        assertTrue(formatted.contains("ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT"))
        assertTrue(formatted.contains("IOException(Upstream tail failed)"))
        assertTrue(formatted.contains("SocketTimeoutException(Read timed out after 30000ms)"))

        val eofFormatted =
            formatPlaybackErrorDetails(
                errorCodeName = "ERROR_CODE_IO_UNSPECIFIED",
                errorCode = PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                message = "Source error",
                cause = EOFException("Upstream tail ended prematurely"),
            )
        assertTrue(eofFormatted.contains("ERROR_CODE_IO_UNSPECIFIED"))
        assertTrue(eofFormatted.contains("EOFException(Upstream tail ended prematurely)"))
    }

    @Test
    fun retryableErrorCodesCoverInvalidContentTypeManifestAndTimeout() {
        assertTrue(isRetryablePlaybackErrorCode(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS))
        assertTrue(isRetryablePlaybackErrorCode(PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE))
        assertTrue(isRetryablePlaybackErrorCode(PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED))
        assertTrue(isRetryablePlaybackErrorCode(PlaybackException.ERROR_CODE_TIMEOUT))
        assertFalse(isRetryablePlaybackErrorCode(PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED))
    }

    @Test
    fun streamUrlQueryExpireDetectsStaleUrlsAcrossDayBoundary() {
        val nowSec = 1_750_000_000L
        // Expired 10 hours ago -> must be rejected even if Room DB timestamp drifted
        assertTrue(
            isStreamUrlExpiredByQuery(
                "https://rr1---sn-test.googlevideo.com/videoplayback?expire=${nowSec - 36_000}&itag=251",
                nowEpochSec = nowSec,
            ),
        )
        // Expiring within 120s safety margin -> treated as expired
        assertTrue(
            isStreamUrlExpiredByQuery(
                "https://rr1---sn-test.googlevideo.com/videoplayback?itag=251&expire=${nowSec + 60}",
                nowEpochSec = nowSec,
            ),
        )
        // Fresh 5 hours remaining -> valid
        assertFalse(
            isStreamUrlExpiredByQuery(
                "https://rr1---sn-test.googlevideo.com/videoplayback?itag=251&expire=${nowSec + 18_000}",
                nowEpochSec = nowSec,
            ),
        )
        // External CDN URL without expire= param -> not marked expired
        assertFalse(
            isStreamUrlExpiredByQuery(
                "https://aac.saavncdn.com/123/track_320.mp4",
                nowEpochSec = nowSec,
            ),
        )
    }

    @Test
    fun precachedPlayerStaleGuardExpiresOvernightPlayers() {
        val createdAt = 10_000L
        // 1 hour old -> still fresh
        assertFalse(isPrecachedPlayerStale(createdAt, createdAt + 60L * 60L * 1000L))
        // 3 hours old -> stale (expired before YouTube's 6h URL TTL)
        assertTrue(isPrecachedPlayerStale(createdAt, createdAt + AndroidLoadControlConfig.MAX_PRECACHE_AGE_MS))
        // 24 hours old -> stale
        assertTrue(isPrecachedPlayerStale(createdAt, createdAt + 24L * 60L * 60L * 1000L))
    }

    @Test
    fun sanitizeMediaDurationNeverLeaksTimeUnsetOrNegativeDuration() {
        assertEquals(0L, sanitizeMediaDuration(C.TIME_UNSET, 0L))
        assertEquals(0L, sanitizeMediaDuration(C.TIME_UNSET, C.TIME_UNSET))
        assertEquals(0L, sanitizeMediaDuration(-100L, -5L))
        assertEquals(185_000L, sanitizeMediaDuration(C.TIME_UNSET, 185_000L))
        assertEquals(210_000L, sanitizeMediaDuration(210_000L, 185_000L))
    }

    @Test
    fun seekForwardAdvancesByFiveSecondsEvenWhenDurationIsUnsetOrZero() {
        // Previously coerced to 0L and rewound tracks to 0:00 whenever duration wasn't parsed yet
        assertEquals(30_000L, computeSeekForwardPosition(25_000L, null))
        assertEquals(30_000L, computeSeekForwardPosition(25_000L, 0L))
        assertEquals(30_000L, computeSeekForwardPosition(25_000L, C.TIME_UNSET))
        // When duration is known, clamps safely at track end
        assertEquals(180_000L, computeSeekForwardPosition(178_000L, 180_000L))
        assertEquals(5_000L, computeSeekForwardPosition(-1_000L, 180_000L))
    }

    @Test
    fun delayedRetryGuardRejectsStaleSeqOrChangedTrack() {
        assertTrue(shouldProceedWithDelayedRetry(5L, 5L, "vid_a", "vid_a"))
        assertFalse(shouldProceedWithDelayedRetry(5L, 6L, "vid_a", "vid_a"))
        assertFalse(shouldProceedWithDelayedRetry(5L, 5L, "vid_a", "vid_b"))
        assertFalse(shouldProceedWithDelayedRetry(5L, 5L, null, "vid_a"))
        assertFalse(shouldProceedWithDelayedRetry(5L, 5L, "", ""))
    }

    @Test
    fun bufferingStallWatchdogTriggersAfterEightSecondsAndCapsAtTwoRecoveriesPerTrack() {
        val watchdog = BufferingStallWatchdog()

        // Starts tracking at t=1_000ms
        assertNull(
            watchdog.check(
                videoId = "vid_1",
                isEligibleState = true,
                isBuffering = true,
                playWhenReady = true,
                isOnline = true,
                positionMs = 42_000L,
                nowElapsedMs = 1_000L,
            ),
        )
        // Still within 8s threshold at t=9_000ms (elapsed == 8_000ms, requires > 8_000ms)
        assertNull(
            watchdog.check(
                videoId = "vid_1",
                isEligibleState = true,
                isBuffering = true,
                playWhenReady = true,
                isOnline = true,
                positionMs = 42_000L,
                nowElapsedMs = 9_000L,
            ),
        )
        // Exceeds 8s at t=9_001ms -> recovery #1
        val first =
            watchdog.check(
                videoId = "vid_1",
                isEligibleState = true,
                isBuffering = true,
                playWhenReady = true,
                isOnline = true,
                positionMs = 42_000L,
                nowElapsedMs = 9_001L,
            )
        assertNotNull(first)
        assertEquals("vid_1", first!!.videoId)
        assertEquals(42_000L, first.resumePositionMs)
        assertEquals(1, first.attempt)

        // Second stall window on same track -> recovery #2
        assertNull(
            watchdog.check(
                videoId = "vid_1",
                isEligibleState = true,
                isBuffering = true,
                playWhenReady = true,
                isOnline = true,
                positionMs = 42_000L,
                nowElapsedMs = 10_000L,
            ),
        )
        val second =
            watchdog.check(
                videoId = "vid_1",
                isEligibleState = true,
                isBuffering = true,
                playWhenReady = true,
                isOnline = true,
                positionMs = 42_000L,
                nowElapsedMs = 18_001L,
            )
        assertNotNull(second)
        assertEquals(2, second!!.attempt)

        // Third stall window on same track -> capped at 2 recoveries, does not loop infinitely
        assertNull(
            watchdog.check(
                videoId = "vid_1",
                isEligibleState = true,
                isBuffering = true,
                playWhenReady = true,
                isOnline = true,
                positionMs = 42_000L,
                nowElapsedMs = 20_000L,
            ),
        )
        assertNull(
            watchdog.check(
                videoId = "vid_1",
                isEligibleState = true,
                isBuffering = true,
                playWhenReady = true,
                isOnline = true,
                positionMs = 42_000L,
                nowElapsedMs = 35_000L,
            ),
        )

        // New track resets per-track recovery budget
        assertNull(
            watchdog.check(
                videoId = "vid_2",
                isEligibleState = true,
                isBuffering = true,
                playWhenReady = true,
                isOnline = true,
                positionMs = 15_000L,
                nowElapsedMs = 40_000L,
            ),
        )
        val nextTrackRecovery =
            watchdog.check(
                videoId = "vid_2",
                isEligibleState = true,
                isBuffering = true,
                playWhenReady = true,
                isOnline = true,
                positionMs = 15_000L,
                nowElapsedMs = 48_001L,
            )
        assertNotNull(nextTrackRecovery)
        assertEquals("vid_2", nextTrackRecovery!!.videoId)
        assertEquals(1, nextTrackRecovery.attempt)
    }

    @Test
    fun bufferingStallWatchdogIgnoresOfflinePausedOrAdvancingPlayback() {
        val watchdog = BufferingStallWatchdog()

        // Start stall timer
        assertNull(watchdog.check("vid_a", true, true, true, true, 10_000L, 1_000L))
        // Position advances -> resets stall timer
        assertNull(watchdog.check("vid_a", true, true, true, true, 10_500L, 8_500L))
        assertNull(watchdog.check("vid_a", true, true, true, true, 10_500L, 16_000L))

        // Offline -> clears stall timer, never triggers
        assertNull(watchdog.check("vid_a", true, true, true, false, 10_500L, 17_000L))
        assertNull(watchdog.check("vid_a", true, true, true, false, 10_500L, 30_000L))

        // Paused (playWhenReady = false) -> clears stall timer, never triggers
        assertNull(watchdog.check("vid_a", true, true, true, true, 10_500L, 31_000L))
        assertNull(watchdog.check("vid_a", true, true, false, true, 10_500L, 45_000L))

        // Ineligible state (e.g. PREPARING at 0ms) -> never triggers
        assertNull(watchdog.check("vid_a", false, true, true, true, 0L, 50_000L))
        assertNull(watchdog.check("vid_a", false, true, true, true, 0L, 65_000L))
    }

    @Test
    fun trackRetryTrackerPreventsInfiniteLoopWhenHeadChunkReachesReadyBefore403() {
        val tracker = TrackRetryTracker(maxRetries = 3, sustainedProgressResetMs = 10_000L)

        // Attempt 1 fails at 45s -> retry resumes at 45s, plays 2s (reaches STATE_READY at 47s), then 403s again
        assertEquals(1, tracker.recordAttempt("vid_403", resumePositionMs = 45_000L))
        assertFalse(
            "2s of progress must NOT reset retry budget",
            tracker.onPlaybackProgress("vid_403", positionMs = 47_000L, isPlaying = true, playbackState = Player.STATE_READY),
        )

        // Attempt 2 fails at 47s -> plays 3s to 50s, then 403s again
        assertEquals(2, tracker.recordAttempt("vid_403", resumePositionMs = 47_000L))
        assertFalse(
            tracker.onPlaybackProgress("vid_403", positionMs = 50_000L, isPlaying = true, playbackState = Player.STATE_READY),
        )

        // Attempt 3 fails at 50s -> plays 9.9s to 59.9s, still below 10s sustained progress
        assertEquals(3, tracker.recordAttempt("vid_403", resumePositionMs = 50_000L))
        assertFalse(
            tracker.onPlaybackProgress("vid_403", positionMs = 59_999L, isPlaying = true, playbackState = Player.STATE_READY),
        )

        // Attempt 4 -> exhausted, must return null to break infinite retry loop
        assertNull(tracker.recordAttempt("vid_403", resumePositionMs = 59_999L))
        assertEquals(3, tracker.currentAttempts())
    }

    @Test
    fun trackRetryTrackerResetsOnlyAfterSustainedPlayingProgressOrTrackChange() {
        val tracker = TrackRetryTracker(maxRetries = 3, sustainedProgressResetMs = 10_000L)

        assertEquals(1, tracker.recordAttempt("vid_a", resumePositionMs = 20_000L))
        assertEquals(2, tracker.recordAttempt("vid_a", resumePositionMs = 20_000L))

        // Paused or buffering past +10s must NOT reset budget
        assertFalse(
            tracker.onPlaybackProgress("vid_a", positionMs = 35_000L, isPlaying = false, playbackState = Player.STATE_READY),
        )
        assertFalse(
            tracker.onPlaybackProgress("vid_a", positionMs = 35_000L, isPlaying = true, playbackState = Player.STATE_BUFFERING),
        )
        assertFalse(
            tracker.onPlaybackProgress("vid_other", positionMs = 35_000L, isPlaying = true, playbackState = Player.STATE_READY),
        )
        assertEquals(2, tracker.currentAttempts())

        // Actively playing in STATE_READY at anchor + 10s -> resets budget
        assertTrue(
            tracker.onPlaybackProgress("vid_a", positionMs = 30_000L, isPlaying = true, playbackState = Player.STATE_READY),
        )
        assertEquals(0, tracker.currentAttempts())

        // Later error on same track gets a fresh budget starting at 1
        assertEquals(1, tracker.recordAttempt("vid_a", resumePositionMs = 90_000L))

        // Switching to a new track resets budget automatically
        assertEquals(1, tracker.recordAttempt("vid_b", resumePositionMs = 0L))
        tracker.reset()
        assertEquals(0, tracker.currentAttempts())
    }

    @Test
    fun cachedPositionGuardRejectsIdleOrErroredPlayerToPreserveResumePos() {
        assertFalse(shouldUpdateCachedPositionFromPlayer(Player.STATE_IDLE, hasPlayerError = false))
        assertFalse(shouldUpdateCachedPositionFromPlayer(Player.STATE_IDLE, hasPlayerError = true))
        assertFalse(shouldUpdateCachedPositionFromPlayer(Player.STATE_READY, hasPlayerError = true))
        assertFalse(shouldUpdateCachedPositionFromPlayer(Player.STATE_BUFFERING, hasPlayerError = true))

        assertTrue(shouldUpdateCachedPositionFromPlayer(Player.STATE_BUFFERING, hasPlayerError = false))
        assertTrue(shouldUpdateCachedPositionFromPlayer(Player.STATE_READY, hasPlayerError = false))
        assertTrue(shouldUpdateCachedPositionFromPlayer(Player.STATE_ENDED, hasPlayerError = false))
    }

    @Test
    fun activeListenerTargetIncludesSecondaryPlayerOnlyDuringCrossfade() {
        // Current player is always active
        assertTrue(isActiveListenerTarget(isCurrentPlayer = true, isSecondaryPlayer = false, isCrossfading = false))
        assertTrue(isActiveListenerTarget(isCurrentPlayer = true, isSecondaryPlayer = false, isCrossfading = true))

        // Secondary player is active ONLY during crossfade (so incoming 403/tracks are handled)
        assertTrue(isActiveListenerTarget(isCurrentPlayer = false, isSecondaryPlayer = true, isCrossfading = true))
        assertFalse(isActiveListenerTarget(isCurrentPlayer = false, isSecondaryPlayer = true, isCrossfading = false))

        // Old/released players are never active
        assertFalse(isActiveListenerTarget(isCurrentPlayer = false, isSecondaryPlayer = false, isCrossfading = false))
        assertFalse(isActiveListenerTarget(isCurrentPlayer = false, isSecondaryPlayer = false, isCrossfading = true))
    }
}

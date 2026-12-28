package com.maxrave.media3.exoplayer

import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CrossfadeExoPlayerGuardsTest {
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
}

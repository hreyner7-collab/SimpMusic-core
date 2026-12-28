package com.maxrave.media3.exoplayer

import androidx.media3.common.C

internal fun sanitizeMediaDuration(
    rawDurationMs: Long,
    fallbackCachedDurationMs: Long,
): Long {
    if (rawDurationMs > 0L && rawDurationMs != C.TIME_UNSET) return rawDurationMs
    if (fallbackCachedDurationMs > 0L && fallbackCachedDurationMs != C.TIME_UNSET) return fallbackCachedDurationMs
    return 0L
}

internal fun computeSeekForwardPosition(
    currentPositionMs: Long,
    durationMs: Long?,
    stepMs: Long = 5_000L,
): Long {
    val safePos = currentPositionMs.coerceAtLeast(0L)
    val safeEnd = durationMs?.takeIf { it > 0L && it != C.TIME_UNSET }
    return if (safeEnd != null) {
        (safePos + stepMs).coerceAtMost(safeEnd)
    } else {
        safePos + stepMs
    }
}

internal fun shouldProceedWithDelayedRetry(
    capturedLoadSeq: Long,
    currentLoadSeq: Long,
    expectedVideoId: String?,
    currentVideoId: String?,
): Boolean =
    capturedLoadSeq == currentLoadSeq &&
        !expectedVideoId.isNullOrBlank() &&
        expectedVideoId == currentVideoId

internal data class StallRecoveryAction(
    val videoId: String,
    val resumePositionMs: Long,
    val attempt: Int,
)

/**
 * Lightweight mid-song buffering stall detector.
 *
 * Fires when an eligible active track stays in `Player.STATE_BUFFERING` with `playWhenReady == true`,
 * zero position progress, and an active internet connection for longer than [thresholdMs] (default 8 s),
 * up to [maxRecoveriesPerTrack] (default 2) times per track.
 */
internal class BufferingStallWatchdog(
    private val thresholdMs: Long = DEFAULT_STALL_THRESHOLD_MS,
    private val maxRecoveriesPerTrack: Int = DEFAULT_MAX_RECOVERIES_PER_TRACK,
) {
    private var stallVideoId: String? = null
    private var stallPositionMs: Long = -1L
    private var stallStartElapsedMs: Long = 0L

    private var recoveryVideoId: String? = null
    private var recoveryCount: Int = 0

    fun check(
        videoId: String?,
        isEligibleState: Boolean,
        isBuffering: Boolean,
        playWhenReady: Boolean,
        isOnline: Boolean,
        positionMs: Long,
        nowElapsedMs: Long,
    ): StallRecoveryAction? {
        if (videoId.isNullOrBlank()) {
            clearStallTimer()
            return null
        }
        if (recoveryVideoId != videoId) {
            recoveryVideoId = videoId
            recoveryCount = 0
            clearStallTimer()
        }
        if (!isEligibleState || !isBuffering || !playWhenReady || !isOnline) {
            clearStallTimer()
            return null
        }
        val safePos = positionMs.coerceAtLeast(0L)
        if (stallStartElapsedMs == 0L || stallVideoId != videoId || stallPositionMs != safePos) {
            stallVideoId = videoId
            stallPositionMs = safePos
            stallStartElapsedMs = nowElapsedMs
            return null
        }
        val stalledForMs = nowElapsedMs - stallStartElapsedMs
        if (stalledForMs > thresholdMs && recoveryCount < maxRecoveriesPerTrack) {
            recoveryCount++
            clearStallTimer()
            return StallRecoveryAction(
                videoId = videoId,
                resumePositionMs = safePos,
                attempt = recoveryCount,
            )
        }
        return null
    }

    fun reset() {
        clearStallTimer()
        recoveryVideoId = null
        recoveryCount = 0
    }

    private fun clearStallTimer() {
        stallVideoId = null
        stallPositionMs = -1L
        stallStartElapsedMs = 0L
    }

    companion object {
        const val DEFAULT_STALL_THRESHOLD_MS = 8_000L
        const val DEFAULT_MAX_RECOVERIES_PER_TRACK = 2
    }
}

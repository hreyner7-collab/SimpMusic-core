package com.maxrave.media3.exoplayer

import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.HttpDataSource

/**
 * Shared Media3 [androidx.media3.exoplayer.DefaultLoadControl] tuning for Android playback.
 *
 * Keeps a 1.5 s initial playback cushion so cold connections or partial head chunks do not
 * drain the sample queue and stall 2-3 seconds into a song while the tail socket connects,
 * while still starting in 0 ms whenever a >= 1.5 s RAM head chunk is present.
 * After any rebuffer, waits for 2.0 s before resuming to prevent stutter loops.
 */
internal object AndroidLoadControlConfig {
    const val MIN_BUFFER_MS: Int = 90_000
    const val MAX_BUFFER_MS: Int = 240_000
    const val BUFFER_FOR_PLAYBACK_MS: Int = 1_500
    const val BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS: Int = 2_000
    const val BACK_BUFFER_MS: Int = 30_000
    const val PRECACHE_MIN_LEAD_BUFFER_MS: Long = 15_000L
    const val MIN_USEFUL_PARTIAL_CACHE_BYTES: Long = 256L * 1024L
    /** Precached ExoPlayers older than 3 hours are discarded so expired YouTube URLs are never promoted. */
    const val MAX_PRECACHE_AGE_MS: Long = 3L * 60L * 60L * 1000L
}

private val EXPIRE_QUERY_REGEX = Regex("[?&]expire=(\\d+)")

/**
 * Checks whether a stream URL's embedded `expire=<unix_epoch_seconds>` query parameter (used by
 * YouTube `googlevideo.com` URLs) is already expired or within [safetyMarginSec] of expiring.
 * Guards against Room `LocalDateTime` / timezone drift or stale DB rows surviving 6-24 hours.
 */
internal fun isStreamUrlExpiredByQuery(
    url: String,
    nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    safetyMarginSec: Long = 120L,
): Boolean {
    val expireSec = EXPIRE_QUERY_REGEX.find(url)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: return false
    return expireSec <= nowEpochSec + safetyMarginSec
}

/**
 * Returns true if a precached [androidx.media3.exoplayer.ExoPlayer] has sat idle in memory longer
 * than [maxAgeMs] (default 3 hours), so resuming playback after an overnight pause never promotes
 * a player holding an expired stream URL.
 */
internal fun isPrecachedPlayerStale(
    createdAtElapsedMs: Long,
    nowElapsedMs: Long,
    maxAgeMs: Long = AndroidLoadControlConfig.MAX_PRECACHE_AGE_MS,
): Boolean = nowElapsedMs - createdAtElapsedMs >= maxAgeMs

/**
 * Returns true while next-track precaching should wait so it does not compete with the active
 * track's initial buffering or RAM-head-to-tail handoff during the first few seconds of playback.
 */
internal fun shouldDelayPrecacheForCurrentTrack(
    playbackState: Int,
    positionMs: Long,
    bufferedPositionMs: Long,
    durationMs: Long,
    minLeadBufferMs: Long = AndroidLoadControlConfig.PRECACHE_MIN_LEAD_BUFFER_MS,
): Boolean {
    if (playbackState == Player.STATE_BUFFERING) return true
    if (playbackState != Player.STATE_READY) return false
    val safePos = positionMs.coerceAtLeast(0L)
    val safeBuffered = bufferedPositionMs.coerceAtLeast(safePos)
    val leadMs = safeBuffered - safePos
    if (leadMs >= minLeadBufferMs) return false
    if (durationMs > 0L && durationMs != C.TIME_UNSET && safeBuffered >= durationMs - 1_000L) {
        return false
    }
    return true
}

/**
 * Returns true when an incomplete `playerCache` entry at byte 0 should be evicted before opening
 * a stream:
 * - If the cached content length disagrees with the resolved format's expected content length
 *   (e.g., quality/container changed), splicing would corrupt playback at the span boundary.
 * - If only a tiny prefix (< [minUsefulPrefixBytes], default 256 KiB) is on disk, reading it
 *   from disk bypasses [com.maxrave.media3.datasource.HeadChunkDataSource]'s parallel tail
 *   prefetch and forces a cold HTTP range open right around 2-3 seconds into the song.
 */
internal fun shouldEvictPartialPlayerCacheSpan(
    cachedBytesAtStart: Long,
    cachedContentLength: Long,
    expectedContentLength: Long?,
    minUsefulPrefixBytes: Long = AndroidLoadControlConfig.MIN_USEFUL_PARTIAL_CACHE_BYTES,
): Boolean {
    if (cachedBytesAtStart <= 0L) return false
    if (expectedContentLength != null &&
        expectedContentLength > 0L &&
        cachedContentLength > 0L &&
        cachedContentLength != expectedContentLength
    ) {
        return true
    }
    return cachedBytesAtStart < minUsefulPrefixBytes
}

internal fun isRetryablePlaybackErrorCode(errorCode: Int): Boolean =
    errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
        errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
        errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ||
        errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ||
        errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
        errorCode == PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE ||
        errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ||
        errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
        errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
        errorCode == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE ||
        errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED ||
        errorCode == PlaybackException.ERROR_CODE_TIMEOUT

/**
 * Formats a [PlaybackException] with its code name, HTTP status/host (if any, without query
 * parameters or auth tokens), and cause chain so App Log never hides failures behind a bare
 * `"Source error"`.
 */
internal fun formatPlaybackExceptionDetails(error: PlaybackException): String =
    formatPlaybackErrorDetails(
        errorCodeName = error.errorCodeName,
        errorCode = error.errorCode,
        message = error.message,
        cause = error.cause,
    )

internal fun formatPlaybackErrorDetails(
    errorCodeName: String,
    errorCode: Int,
    message: String?,
    cause: Throwable?,
): String {
    val sb = StringBuilder()
    sb.append(errorCodeName).append('(').append(errorCode).append(')')
    val msg = message?.takeIf { it.isNotBlank() }
    if (msg != null) {
        sb.append(" msg=").append(msg)
    }
    var httpStatus: Int? = null
    var httpHost: String? = null
    val causes = mutableListOf<String>()
    var cur: Throwable? = cause
    var depth = 0
    while (cur != null && depth < 5) {
        if (cur is HttpDataSource.InvalidResponseCodeException && httpStatus == null) {
            httpStatus = cur.responseCode
            httpHost = runCatching { cur.dataSpec.uri.host }.getOrNull()
        }
        val cls = cur.javaClass.simpleName.ifEmpty { cur.javaClass.name }
        val cMsg = cur.message?.take(160)
        causes += if (cMsg.isNullOrBlank()) cls else "$cls($cMsg)"
        cur = cur.cause
        depth++
    }
    if (httpStatus != null) {
        sb.append(" http=").append(httpStatus)
        if (!httpHost.isNullOrBlank()) {
            sb.append(" host=").append(httpHost)
        }
    }
    if (causes.isNotEmpty()) {
        sb.append(" causes=").append(causes.joinToString(" -> "))
    }
    return sb.toString()
}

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

/**
 * Bounded per-track retry tracker that prevents infinite retry loops when a stream briefly
 * reaches `Player.STATE_READY` (e.g. from a RAM/cache head chunk) and then fails with HTTP 403
 * or premature EOF on the tail/next chunk.
 *
 * Unlike resetting the counter immediately on `STATE_READY`, the retry budget is only cleared
 * once playback advances at least [sustainedProgressResetMs] (default 10 s) past the position
 * where the retry resumed while actively playing in `Player.STATE_READY`.
 */
internal class TrackRetryTracker(
    private val maxRetries: Int = DEFAULT_MAX_RETRIES,
    private val sustainedProgressResetMs: Long = DEFAULT_SUSTAINED_PROGRESS_RESET_MS,
) {
    private val lock = Any()
    private var videoId: String? = null
    private var attempts: Int = 0
    private var retryAnchorPositionMs: Long = 0L

    /**
     * Consumes one retry attempt for [trackVideoId] at [resumePositionMs].
     * Returns the 1-based attempt number (`1..maxRetries`), or `null` when retries are exhausted.
     */
    fun recordAttempt(
        trackVideoId: String,
        resumePositionMs: Long,
    ): Int? =
        synchronized(lock) {
            if (videoId != trackVideoId) {
                videoId = trackVideoId
                attempts = 0
            }
            if (attempts >= maxRetries) {
                return null
            }
            attempts++
            retryAnchorPositionMs = resumePositionMs.coerceAtLeast(0L)
            attempts
        }

    /**
     * Resets the retry budget once [trackVideoId] has made sustained forward playback progress
     * past [retryAnchorPositionMs] + [sustainedProgressResetMs] while actively playing.
     */
    fun onPlaybackProgress(
        trackVideoId: String?,
        positionMs: Long,
        isPlaying: Boolean,
        playbackState: Int,
    ): Boolean =
        synchronized(lock) {
            if (attempts == 0 || trackVideoId.isNullOrBlank() || videoId != trackVideoId) {
                return false
            }
            if (!isPlaying || playbackState != Player.STATE_READY) {
                return false
            }
            val safePos = positionMs.coerceAtLeast(0L)
            if (safePos >= retryAnchorPositionMs + sustainedProgressResetMs) {
                attempts = 0
                videoId = null
                retryAnchorPositionMs = 0L
                return true
            }
            false
        }

    fun currentAttempts(): Int = synchronized(lock) { attempts }

    fun reset() {
        synchronized(lock) {
            videoId = null
            attempts = 0
            retryAnchorPositionMs = 0L
        }
    }

    companion object {
        const val DEFAULT_MAX_RETRIES = 3
        const val DEFAULT_SUSTAINED_PROGRESS_RESET_MS = 10_000L
    }
}

/**
 * Returns true only when [playbackState] and [hasPlayerError] indicate the player holds a valid
 * timeline position that may safely update `cachedPosition` without clobbering a saved resume
 * position with `0L` from an idle or errored player.
 */
internal fun shouldUpdateCachedPositionFromPlayer(
    playbackState: Int,
    hasPlayerError: Boolean,
): Boolean = playbackState != Player.STATE_IDLE && !hasPlayerError

/**
 * Returns true when an incoming [Player.Listener] callback belongs to the player currently owning
 * playback: either `currentPlayer`, or `secondaryPlayer` while a crossfade is in progress.
 */
internal fun isActiveListenerTarget(
    isCurrentPlayer: Boolean,
    isSecondaryPlayer: Boolean,
    isCrossfading: Boolean,
): Boolean = isCurrentPlayer || (isCrossfading && isSecondaryPlayer)

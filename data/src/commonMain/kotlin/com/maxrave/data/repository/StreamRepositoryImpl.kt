package com.maxrave.data.repository

import com.maxrave.common.ITAG
import com.maxrave.common.MERGING_DATA_TYPE
import com.maxrave.common.QUALITY
import com.maxrave.common.VIDEO_QUALITY
import com.maxrave.common.handleInterruptedIfJvm
import com.maxrave.common.preferMp4AudioContainer
import com.maxrave.data.db.datasource.LocalDataSource
import com.maxrave.data.mapping.toSponsorSkipSegments
import com.maxrave.data.mapping.toTrack
import com.maxrave.domain.data.entities.NewFormatEntity
import com.maxrave.domain.data.model.browse.album.Track
import com.maxrave.domain.data.model.mediaService.SponsorSkipSegments
import com.maxrave.domain.data.player.LiveStreamRegistry
import com.maxrave.domain.extension.isBefore
import com.maxrave.domain.extension.now
import com.maxrave.domain.extension.plusSeconds
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.repository.StreamRepository
import com.maxrave.domain.utils.Resource
import com.maxrave.kotlinytmusicscraper.YouTube
import com.maxrave.kotlinytmusicscraper.models.SongItem
import com.maxrave.kotlinytmusicscraper.models.MediaType
import com.maxrave.kotlinytmusicscraper.models.response.PlayerResponse
import com.maxrave.logger.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDateTime

internal class StreamRepositoryImpl(
    private val localDataSource: LocalDataSource,
    private val youTube: YouTube,
) : StreamRepository {
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private data class CachedStreamUrl(
        val url: String,
        val expiresAt: LocalDateTime,
    )

    companion object {
        private const val PROACTIVE_REFRESH_THRESHOLD_SECONDS = 15L * 60L
        private const val URL_EXPIRE_SAFETY_MARGIN_SECONDS = 120L
        private const val SESSION_STATE_TTL_MS = 4L * 60L * 60L * 1000L
        internal const val REPEATED_INVALIDATION_WINDOW_MS = 5L * 60L * 1000L
        internal const val PAIRED_INVALIDATION_DEDUP_MS = 1_500L
        private val RANGE_QUERY_PARAM_REGEX = Regex("""([?&])range=[^&]*(&?)""", RegexOption.IGNORE_CASE)
        private val EXPIRE_QUERY_PARAM_REGEX = Regex("""[?&]expire=(\d+)""", RegexOption.IGNORE_CASE)

        internal fun normalizeBaseVideoId(videoId: String): String =
            videoId.removePrefix(MERGING_DATA_TYPE.VIDEO)

        internal fun isYouTubeStreamUrl(url: String): Boolean =
            url.contains("googlevideo.com", ignoreCase = true) ||
                url.contains("youtube.com", ignoreCase = true)

        /**
         * Decides whether `invalidateFormat` should immediately rotate the YouTube extractor,
         * `visitorData`, and client cooldowns. Rotating immediately when an unexpired YouTube
         * URL failed playback ensures 1st-attempt recovery from PO-token bucketed `visitorData`
         * (which passes byte 0..768 KiB and returns HTTP 403 at >= 768 KiB) without waiting for
         * a 2nd failure or a slow probe.
         */
        internal fun shouldRotateExtractorOnInvalidation(
            repeatedFailure: Boolean,
            freshYoutubeCandidateUrl: String?,
        ): Boolean = repeatedFailure || !freshYoutubeCandidateUrl.isNullOrBlank()

        /**
         * Checks the server-issued `expire=<unix_epoch_seconds>` query parameter embedded in
         * `googlevideo.com` URLs so a stale URL from Room DB (e.g., after 24h uptime, DST shift,
         * or clock drift) is NEVER treated as fresh even if `NewFormatEntity.expiredTime` disagrees.
         */
        @OptIn(kotlin.time.ExperimentalTime::class)
        internal fun isUrlExpiredByQueryParam(
            url: String?,
            nowEpochSeconds: Long = kotlin.time.Clock.System.now().epochSeconds,
            safetyMarginSeconds: Long = URL_EXPIRE_SAFETY_MARGIN_SECONDS,
        ): Boolean {
            if (url.isNullOrBlank()) return false
            val expireEpoch =
                EXPIRE_QUERY_PARAM_REGEX.find(url)?.groupValues?.getOrNull(1)?.toLongOrNull()
                    ?: return false
            return expireEpoch <= nowEpochSeconds + safetyMarginSeconds
        }

        /**
         * Strips any conflicting `range=` query parameter from progressive stream URLs (which
         * overrides HTTP `Range:` headers on `googlevideo.com` and causes 2-3s tail handoff
         * stalls/re-downloads) and appends `cpn=` when missing.
         */
        internal fun buildPlayableStreamUrl(
            rawUrl: String,
            cpnValue: String?,
            isManifest: Boolean,
        ): String {
            var clean = rawUrl.trim()
            if (!isManifest && clean.contains("range=", ignoreCase = true)) {
                while (true) {
                    val next =
                        RANGE_QUERY_PARAM_REGEX.replace(clean) { match ->
                            val leading = match.groupValues[1]
                            val trailing = match.groupValues[2]
                            when {
                                leading == "?" && trailing == "&" -> "?"
                                leading == "&" && trailing == "&" -> "&"
                                else -> ""
                            }
                        }
                    if (next == clean) break
                    clean = next
                }
                clean = clean.trimEnd('?', '&')
            }
            if (!cpnValue.isNullOrBlank() && !clean.contains("cpn=", ignoreCase = true)) {
                val sep = if (clean.contains('?')) '&' else '?'
                clean = "$clean${sep}cpn=$cpnValue"
            }
            return clean
        }

        @kotlin.concurrent.Volatile
        private var tidalPausedUntil: LocalDateTime? = null

        @kotlin.concurrent.Volatile
        private var tidal429Streak: Int = 0
    }

    internal class InvalidationRotationTracker(
        private val windowMs: Long = REPEATED_INVALIDATION_WINDOW_MS,
        private val pairedDedupMs: Long = PAIRED_INVALIDATION_DEDUP_MS,
    ) {
        private val recentInvalidations = HashMap<String, Pair<Long, Int>>(32)
        private val globalInvalidationTimestamps = ArrayDeque<Long>(16)

        fun recordAndShouldRotate(
            videoId: String,
            nowMs: Long,
        ): Boolean {
            val baseId = normalizeBaseVideoId(videoId)
            val prev = recentInvalidations[baseId]
            // Paired audio + video_<id> invalidations fired back-to-back for the same error
            // count as a single invalidation event so they do not inflate cross-track bursts.
            if (prev != null && videoId != baseId && (nowMs - prev.first) in 0L until pairedDedupMs) {
                return false
            }
            val nextCount =
                if (prev != null && nowMs - prev.first < windowMs) {
                    prev.second + 1
                } else {
                    1
                }
            if (recentInvalidations.size >= 64) recentInvalidations.clear()
            recentInvalidations[baseId] = nowMs to nextCount

            while (globalInvalidationTimestamps.isNotEmpty() &&
                nowMs - globalInvalidationTimestamps.first() >= windowMs
            ) {
                globalInvalidationTimestamps.removeFirst()
            }
            globalInvalidationTimestamps.addLast(nowMs)
            val crossTrackBurst = globalInvalidationTimestamps.size >= 3
            return if (nextCount >= 2 || crossTrackBurst) {
                if (crossTrackBurst) globalInvalidationTimestamps.clear()
                true
            } else {
                false
            }
        }
    }

    private class InFlightEntry(
        val deferred: Deferred<Result<Triple<String?, PlayerResponse, MediaType>>>,
        var waiters: Int = 0,
    )

    private val inFlightMutex = Mutex()
    private val inFlightPlayers = HashMap<String, InFlightEntry>()

    private suspend fun playerSingleFlight(
        videoId: String,
        noLogIn: Boolean,
        preferredAudioLanguage: String?,
    ): Result<Triple<String?, PlayerResponse, MediaType>> {
        val flightKey = "$videoId|$noLogIn|$preferredAudioLanguage"
        val entry =
            inFlightMutex.withLock {
                val existing = inFlightPlayers[flightKey]
                if (existing != null && existing.deferred.isActive) {
                    existing.waiters++
                    existing
                } else {
                    val created =
                        backgroundScope.async {
                            val primary =
                                youTube.player(
                                    videoId,
                                    noLogIn = noLogIn,
                                    preferredAudioLanguage = preferredAudioLanguage,
                                )
                            if (primary.isSuccess || noLogIn) {
                                primary
                            } else {
                                youTube.player(
                                    videoId,
                                    noLogIn = true,
                                    preferredAudioLanguage = preferredAudioLanguage,
                                )
                            }
                        }
                    InFlightEntry(deferred = created, waiters = 1).also {
                        inFlightPlayers[flightKey] = it
                    }
                }
            }
        return try {
            kotlinx.coroutines.withTimeout(10_000L) {
                entry.deferred.await()
            }
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            Result.failure(Exception("Stream resolution timed out for $videoId"))
        } finally {
            withContext(NonCancellable) {
                inFlightMutex.withLock {
                    entry.waiters--
                    if (entry.waiters <= 0) {
                        if (inFlightPlayers[flightKey] === entry) {
                            inFlightPlayers.remove(flightKey)
                        }
                        if (entry.deferred.isActive) {
                            entry.deferred.cancel()
                        }
                    }
                }
            }
        }
    }

    private val streamCacheMutex = Mutex()
    private val streamUrlCache = LinkedHashMap<String, CachedStreamUrl>(64)
    private val recentFormatMutex = Mutex()
    private val recentFormats = LinkedHashMap<String, NewFormatEntity>(128)
    private val nextPlayHqFormats = LinkedHashMap<String, NewFormatEntity>(64)
    private val hqCheckedMutex = Mutex()
    private val hqCheckedInSession = HashMap<String, Long>(128)
    private val hqBlockedInSession = HashMap<String, Long>(128)
    private val invalidationHistoryMutex = Mutex()
    private val invalidationTracker = InvalidationRotationTracker()
    private val invalidationEpochMutex = Mutex()
    private val invalidationEpochs = HashMap<String, Long>(64)
    private val prewarmMutex = Mutex()
    private val prewarmInFlightIds = HashSet<String>(32)

    internal suspend fun currentInvalidationEpoch(videoId: String): Long {
        val baseId = normalizeBaseVideoId(videoId)
        return invalidationEpochMutex.withLock { invalidationEpochs[baseId] ?: 0L }
    }

    private suspend fun bumpInvalidationEpoch(videoId: String): Long {
        val baseId = normalizeBaseVideoId(videoId)
        return invalidationEpochMutex.withLock {
            if (invalidationEpochs.size >= 256) invalidationEpochs.clear()
            val next = (invalidationEpochs[baseId] ?: 0L) + 1L
            invalidationEpochs[baseId] = next
            next
        }
    }

    @kotlin.concurrent.Volatile
    private var cachedSettingsOwner: DataStoreManager? = null

    @kotlin.concurrent.Volatile
    private var cachedQuality: String? = null

    @kotlin.concurrent.Volatile
    private var cachedDownloadQuality: String? = null

    @kotlin.concurrent.Volatile
    private var cachedAudioLang: String? = null

    private fun ensureSettingsSubscribed(dataStoreManager: DataStoreManager) {
        if (cachedSettingsOwner === dataStoreManager) return
        cachedSettingsOwner = dataStoreManager
        cachedQuality = null
        cachedDownloadQuality = null
        cachedAudioLang = null
        backgroundScope.launch {
            runCatching { dataStoreManager.quality.collect { cachedQuality = it } }
        }
        backgroundScope.launch {
            runCatching { dataStoreManager.downloadQuality.collect { cachedDownloadQuality = it } }
        }
        backgroundScope.launch {
            runCatching { dataStoreManager.preferredAudioLanguage.collect { cachedAudioLang = it } }
        }
    }

    @OptIn(kotlin.time.ExperimentalTime::class)
    private suspend fun isHqCheckedInSession(videoId: String): Boolean =
        hqCheckedMutex.withLock {
            val nowMs = kotlin.time.Clock.System.now().toEpochMilliseconds()
            val checkedAt = hqCheckedInSession[videoId]
            val blockedAt = hqBlockedInSession[videoId]
            val checkedValid = checkedAt != null && (nowMs - checkedAt) < SESSION_STATE_TTL_MS
            val blockedValid = blockedAt != null && (nowMs - blockedAt) < SESSION_STATE_TTL_MS
            if (checkedAt != null && !checkedValid) hqCheckedInSession.remove(videoId)
            if (blockedAt != null && !blockedValid) hqBlockedInSession.remove(videoId)
            checkedValid || blockedValid
        }

    @OptIn(kotlin.time.ExperimentalTime::class)
    private suspend fun isHqBlockedInSession(videoId: String): Boolean =
        hqCheckedMutex.withLock {
            val nowMs = kotlin.time.Clock.System.now().toEpochMilliseconds()
            val blockedAt = hqBlockedInSession[videoId] ?: return@withLock false
            if (nowMs - blockedAt >= SESSION_STATE_TTL_MS) {
                hqBlockedInSession.remove(videoId)
                false
            } else {
                true
            }
        }

    @OptIn(kotlin.time.ExperimentalTime::class)
    private suspend fun markHqCheckedInSession(videoId: String) {
        hqCheckedMutex.withLock {
            val nowMs = kotlin.time.Clock.System.now().toEpochMilliseconds()
            if (hqCheckedInSession.size >= 512) hqCheckedInSession.clear()
            hqCheckedInSession[videoId] = nowMs
        }
    }

    @OptIn(kotlin.time.ExperimentalTime::class)
    private suspend fun markHqBlockedInSession(videoId: String) {
        hqCheckedMutex.withLock {
            val nowMs = kotlin.time.Clock.System.now().toEpochMilliseconds()
            if (hqBlockedInSession.size >= 512) hqBlockedInSession.clear()
            hqBlockedInSession[videoId] = nowMs
            hqCheckedInSession[videoId] = nowMs
        }
    }

    private suspend fun putRecentFormat(format: NewFormatEntity) {
        if (isUrlExpiredByQueryParam(format.audioUrl)) return
        recentFormatMutex.withLock {
            if (recentFormats.size >= 160) {
                val oldestKey = recentFormats.keys.firstOrNull()
                if (oldestKey != null) recentFormats.remove(oldestKey)
            }
            recentFormats[format.videoId] = format
        }
    }

    private suspend fun getRecentFormat(videoId: String): NewFormatEntity? =
        recentFormatMutex.withLock {
            val fmt = recentFormats[videoId] ?: return@withLock null
            if (fmt.expiredTime.isBefore(now().plusSeconds(URL_EXPIRE_SAFETY_MARGIN_SECONDS)) || isUrlExpiredByQueryParam(fmt.audioUrl)) {
                recentFormats.remove(videoId)
                null
            } else {
                fmt
            }
        }

    private suspend fun putNextPlayHqFormat(format: NewFormatEntity) {
        if (format.audioUrl.isNullOrBlank() || isUrlExpiredByQueryParam(format.audioUrl)) return
        recentFormatMutex.withLock {
            if (nextPlayHqFormats.size >= 64) {
                val oldestKey = nextPlayHqFormats.keys.firstOrNull()
                if (oldestKey != null) nextPlayHqFormats.remove(oldestKey)
            }
            nextPlayHqFormats[format.videoId] = format
        }
    }

    private suspend fun consumeNextPlayHqFormat(
        videoId: String,
        targetItag: Int,
    ): NewFormatEntity? =
        recentFormatMutex.withLock {
            val fmt = nextPlayHqFormats[videoId] ?: return@withLock null
            if (fmt.audioUrl.isNullOrBlank() ||
                fmt.expiredTime.isBefore(now().plusSeconds(URL_EXPIRE_SAFETY_MARGIN_SECONDS)) ||
                isUrlExpiredByQueryParam(fmt.audioUrl)
            ) {
                nextPlayHqFormats.remove(videoId)
                null
            } else if (targetItag == ITAG.AUDIO_OPUS_LOW || fmt.itag != targetItag) {
                null
            } else {
                nextPlayHqFormats.remove(videoId)
                if (recentFormats.size >= 160) {
                    val oldestKey = recentFormats.keys.firstOrNull()
                    if (oldestKey != null) recentFormats.remove(oldestKey)
                }
                recentFormats[videoId] = fmt
                fmt
            }
        }

    override suspend fun warmUp() =
        withContext(Dispatchers.IO) {
            youTube.warmUpFastStart()
        }

    override suspend fun getMatchingNewFormat(
        videoId: String,
        dataStoreManager: DataStoreManager,
        isDownloading: Boolean,
    ): NewFormatEntity? {
        ensureSettingsSubscribed(dataStoreManager)
        val qualityStr =
            if (isDownloading) {
                cachedDownloadQuality ?: dataStoreManager.downloadQuality.first().also { cachedDownloadQuality = it }
            } else {
                cachedQuality ?: dataStoreManager.quality.first().also { cachedQuality = it }
            }
        val targetItag = QUALITY.itagOf(qualityStr)
        if (!isDownloading && targetItag != ITAG.AUDIO_OPUS_LOW && !isHqBlockedInSession(videoId)) {
            consumeNextPlayHqFormat(videoId, targetItag)?.let { return it }
        }
        val cached = super.getMatchingNewFormat(videoId, dataStoreManager, isDownloading) ?: return null
        if (isUrlExpiredByQueryParam(cached.audioUrl)) {
            return null
        }
        if (!isDownloading && cached.expiredTime.isBefore(now().plusSeconds(PROACTIVE_REFRESH_THRESHOLD_SECONDS))) {
            prewarmLiveStreamIfStale(dataStoreManager, videoId)
        }
        // Play cached unexpired stream immediately in 0ms; upgrade <240 kbps entries asynchronously
        // in the background for the next play without blocking current playback!
        if (!isDownloading && targetItag != ITAG.AUDIO_OPUS_LOW && (cached.bitrate ?: 0) < 240_000 && !isHqCheckedInSession(videoId)) {
            markHqCheckedInSession(videoId)
            val targetItag = cached.itag
            val startEpoch = currentInvalidationEpoch(videoId)
            backgroundScope.launch {
                val hint = com.maxrave.domain.data.player.TrackMetadataRegistry.get(videoId)
                val localSong =
                    if (hint == null || hint.durationSeconds == null) {
                        runCatching { localDataSource.getSong(videoId) }.getOrNull()
                    } else {
                        null
                    }
                val title = hint?.title?.takeIf { it.isNotBlank() } ?: localSong?.title.orEmpty()
                val author = hint?.artists?.takeIf { it.isNotBlank() } ?: localSong?.artistName?.joinToString(", ").orEmpty()
                val durationSec = hint?.durationSeconds ?: localSong?.durationSeconds?.takeIf { it in 20..900 }
                if (title.isBlank() || durationSec == null || durationSec !in 20..900) return@launch
                val hq =
                    youTube.resolveHighQualityAudioStream(
                        title = title,
                        author = author,
                        durationSeconds = durationSec,
                    ) ?: return@launch
                if (currentInvalidationEpoch(videoId) != startEpoch || isHqBlockedInSession(videoId)) return@launch
                putNextPlayHqFormat(
                    NewFormatEntity(
                        videoId = videoId,
                        itag = targetItag,
                        mimeType = hq.mimeType,
                        codecs = hq.codecs,
                        bitrate = hq.bitrateBps,
                        sampleRate = hq.sampleRateHz,
                        contentLength = hq.contentLength,
                        loudnessDb = cached.loudnessDb,
                        lengthSeconds = durationSec,
                        playbackTrackingVideostatsPlaybackUrl = cached.playbackTrackingVideostatsPlaybackUrl,
                        playbackTrackingAtrUrl = cached.playbackTrackingAtrUrl,
                        playbackTrackingVideostatsWatchtimeUrl = cached.playbackTrackingVideostatsWatchtimeUrl,
                        cpn = cached.cpn,
                        expiredTime = now().plusSeconds(21_600L),
                        audioUrl = hq.url,
                        videoUrl = cached.videoUrl,
                        bpm = cached.bpm,
                        musicKey = cached.musicKey,
                        keyScale = cached.keyScale,
                    ),
                )
            }
        }
        return cached
    }

    private suspend fun getCachedStreamUrl(key: String): String? =
        streamCacheMutex.withLock {
            val entry = streamUrlCache[key] ?: return null
            if (entry.expiresAt.isBefore(now().plusSeconds(URL_EXPIRE_SAFETY_MARGIN_SECONDS)) || isUrlExpiredByQueryParam(entry.url)) {
                streamUrlCache.remove(key)
                null
            } else {
                entry.url
            }
        }

    private suspend fun putCachedStreamUrl(
        key: String,
        url: String,
        expiresInSeconds: Long,
    ) {
        if (expiresInSeconds <= URL_EXPIRE_SAFETY_MARGIN_SECONDS || isUrlExpiredByQueryParam(url)) return
        streamCacheMutex.withLock {
            if (streamUrlCache.size >= 120) {
                val oldestKey = streamUrlCache.keys.firstOrNull()
                if (oldestKey != null) streamUrlCache.remove(oldestKey)
            }
            streamUrlCache[key] = CachedStreamUrl(url = url, expiresAt = now().plusSeconds(expiresInSeconds))
        }
    }
    override suspend fun insertNewFormat(newFormat: NewFormatEntity) =
        withContext(Dispatchers.IO) {
            putRecentFormat(newFormat)
            localDataSource.insertNewFormat(newFormat)
        }

    override fun getNewFormat(videoId: String): Flow<NewFormatEntity?> =
        flow {
            val mem = getRecentFormat(videoId)
            val resolved =
                mem ?: localDataSource.getNewFormat(videoId)?.let { dbFmt ->
                    if (isUrlExpiredByQueryParam(dbFmt.audioUrl)) {
                        dbFmt.copy(expiredTime = now().plusSeconds(-1))
                    } else {
                        dbFmt
                    }
                }
            emit(resolved)
        }.flowOn(Dispatchers.IO)

    override suspend fun getFormatFlow(videoId: String) = localDataSource.getNewFormatAsFlow(videoId)

    override fun getExtractSource(videoId: String): String? = youTube.getExtractSource(videoId)

    /**
     * Proactively refreshes a track's YouTube stream URL in the background when the cached format
     * is missing or has less than 15 minutes remaining, populating `recentFormats`, `streamUrlCache`,
     * and `HeadChunkCache` (via `playerSingleFlight`) while local/cached audio plays.
     */
    fun prewarmLiveStreamIfStale(
        dataStoreManager: DataStoreManager?,
        videoId: String,
    ) {
        if (videoId.isBlank()) return
        if (dataStoreManager != null) ensureSettingsSubscribed(dataStoreManager)
        backgroundScope.launch {
            val acquired =
                prewarmMutex.withLock {
                    if (videoId in prewarmInFlightIds) {
                        false
                    } else {
                        prewarmInFlightIds.add(videoId)
                        true
                    }
                }
            if (!acquired) return@launch
            try {
                refreshFormatIfStaleInternal(
                    videoId = videoId,
                    dataStoreManager = dataStoreManager ?: cachedSettingsOwner,
                    thresholdSeconds = PROACTIVE_REFRESH_THRESHOLD_SECONDS,
                )
            } finally {
                withContext(NonCancellable) {
                    prewarmMutex.withLock { prewarmInFlightIds.remove(videoId) }
                }
            }
        }
    }

    override suspend fun updateFormat(videoId: String) {
        refreshFormatIfStaleInternal(
            videoId = videoId,
            dataStoreManager = cachedSettingsOwner,
            thresholdSeconds = PROACTIVE_REFRESH_THRESHOLD_SECONDS,
        )
    }

    private suspend fun refreshFormatIfStaleInternal(
        videoId: String,
        dataStoreManager: DataStoreManager?,
        thresholdSeconds: Long,
    ) {
        val startEpoch = currentInvalidationEpoch(videoId)
        val oldFormat = getRecentFormat(videoId) ?: localDataSource.getNewFormat(videoId)
        val expiryThreshold = now().plusSeconds(thresholdSeconds)
        if (oldFormat != null) {
            val expiredByQueryParam =
                isUrlExpiredByQueryParam(oldFormat.audioUrl, safetyMarginSeconds = thresholdSeconds)
            Logger.d("Stream", "oldFormatExpired: ${oldFormat.expiredTime}")
            Logger.d("Stream", "now: ${now()}")
            Logger.d("Stream", "isExpired: ${oldFormat.expiredTime.isBefore(expiryThreshold) || expiredByQueryParam}")
            if (!oldFormat.audioUrl.isNullOrBlank() &&
                !oldFormat.expiredTime.isBefore(expiryThreshold) &&
                !expiredByQueryParam
            ) {
                return
            }
        }
        val preferredLang =
            cachedAudioLang
                ?: dataStoreManager?.let { runCatching { it.preferredAudioLanguage.first() }.getOrNull() }
                    ?.also { cachedAudioLang = it }
        val qualityStr =
            cachedQuality
                ?: dataStoreManager?.let { runCatching { it.quality.first() }.getOrNull() }
                    ?.also { cachedQuality = it }
        val targetItag = qualityStr?.let { QUALITY.itagOf(it) } ?: oldFormat?.itag ?: ITAG.AUDIO_OPUS_HIGH

        playerSingleFlight(
            videoId = videoId,
            noLogIn = false,
            preferredAudioLanguage = preferredLang,
        ).onSuccess { triple ->
            val response = triple.second
            if (response.videoDetails?.isLive == true) {
                LiveStreamRegistry.recordLiveStatus(videoId, true)
                return@onSuccess
            }
            val formats =
                buildList {
                    response.streamingData?.formats?.filter { !it.url.isNullOrEmpty() }?.let(::addAll)
                    response.streamingData?.adaptiveFormats?.filter { !it.url.isNullOrEmpty() }?.let(::addAll)
                }
            val preferredItag = oldFormat?.itag ?: targetItag
            val twinItag = ITAG.highQualityTwinOf(preferredItag)
            val freshAudioFormat =
                if (preferMp4AudioContainer) {
                    formats.find { it.itag == ITAG.AUDIO_AAC_HIGH && !youTube.isManifestUrl(it.url.orEmpty()) }
                        ?: formats.find { it.itag == ITAG.AUDIO_AAC_MEDIUM && !youTube.isManifestUrl(it.url.orEmpty()) }
                        ?: formats.find {
                            it.isAudio &&
                                it.mimeType.startsWith("audio/mp4", ignoreCase = true) &&
                                !youTube.isManifestUrl(it.url.orEmpty())
                        }
                        ?: formats.find { it.isAudio && !youTube.isManifestUrl(it.url.orEmpty()) }
                } else {
                    formats.find { it.itag == preferredItag && !youTube.isManifestUrl(it.url.orEmpty()) }
                        ?: twinItag?.let { twin -> formats.find { it.itag == twin && !youTube.isManifestUrl(it.url.orEmpty()) } }
                        ?: formats.find { it.itag == ITAG.AUDIO_OPUS_MEDIUM && !youTube.isManifestUrl(it.url.orEmpty()) }
                        ?: formats.find { it.itag == ITAG.AUDIO_AAC_MEDIUM && !youTube.isManifestUrl(it.url.orEmpty()) }
                        ?: formats.find { it.isAudio && !youTube.isManifestUrl(it.url.orEmpty()) }
                }
            val rawFreshAudioUrl = freshAudioFormat?.url
            val freshVideoUrl =
                if (oldFormat?.videoUrl != null) {
                    formats.find { !it.isAudio && !youTube.isManifestUrl(it.url.orEmpty()) }?.url
                } else {
                    null
                }
            if (rawFreshAudioUrl.isNullOrBlank()) {
                Logger.w("UpdateFormat", "Skipped format refresh for $videoId: no fresh stream URL")
                return@onSuccess
            }
            val freshAudioUrl =
                buildPlayableStreamUrl(
                    rawUrl = rawFreshAudioUrl,
                    cpnValue = triple.first,
                    isManifest = youTube.isManifestUrl(rawFreshAudioUrl),
                )
            val expiresSec = response.streamingData?.expiresInSeconds?.toLong() ?: 0L
            if (expiresSec <= 0L) {
                Logger.w("UpdateFormat", "Skipped format refresh for $videoId: invalid expiresInSeconds")
                return@onSuccess
            }
            val playbackTrackingPlayback =
                response.playbackTracking?.videostatsPlaybackUrl?.baseUrl?.replace(
                    "https://s.youtube.com",
                    "https://music.youtube.com",
                )
            val playbackTrackingAtr =
                response.playbackTracking?.atrUrl?.baseUrl?.replace(
                    "https://s.youtube.com",
                    "https://music.youtube.com",
                )
            val playbackTrackingWatchtime =
                response.playbackTracking?.videostatsWatchtimeUrl?.baseUrl?.replace(
                    "https://s.youtube.com",
                    "https://music.youtube.com",
                )
            val mimeMatch = Regex("""([^;]+);\s*codecs=["']([^"']+)["']""").find(freshAudioFormat.mimeType)
            val freshMimeType = mimeMatch?.groupValues?.getOrNull(1) ?: freshAudioFormat.mimeType
            val freshCodecs = mimeMatch?.groupValues?.getOrNull(2) ?: freshAudioFormat.mimeType
            val freshLoudness = response.playerConfig?.audioConfig?.loudnessDb?.toFloat()
            val freshLengthSeconds = response.videoDetails?.lengthSeconds?.toIntOrNull()
            val updated =
                if (oldFormat != null) {
                    oldFormat.copy(
                        itag = freshAudioFormat.itag,
                        mimeType = freshMimeType,
                        codecs = freshCodecs,
                        bitrate = freshAudioFormat.bitrate,
                        sampleRate = freshAudioFormat.audioSampleRate,
                        contentLength = freshAudioFormat.contentLength,
                        loudnessDb = freshLoudness ?: oldFormat.loudnessDb,
                        lengthSeconds = freshLengthSeconds ?: oldFormat.lengthSeconds,
                        audioUrl = freshAudioUrl,
                        videoUrl = freshVideoUrl,
                        expiredTime = now().plusSeconds(expiresSec),
                        playbackTrackingVideostatsPlaybackUrl = playbackTrackingPlayback,
                        playbackTrackingAtrUrl = playbackTrackingAtr,
                        playbackTrackingVideostatsWatchtimeUrl = playbackTrackingWatchtime,
                        cpn = triple.first,
                    )
                } else {
                    NewFormatEntity(
                        videoId = videoId,
                        itag = freshAudioFormat.itag,
                        mimeType = freshMimeType,
                        codecs = freshCodecs,
                        bitrate = freshAudioFormat.bitrate,
                        sampleRate = freshAudioFormat.audioSampleRate,
                        contentLength = freshAudioFormat.contentLength,
                        loudnessDb = freshLoudness,
                        lengthSeconds = freshLengthSeconds,
                        playbackTrackingVideostatsPlaybackUrl = playbackTrackingPlayback,
                        playbackTrackingAtrUrl = playbackTrackingAtr,
                        playbackTrackingVideostatsWatchtimeUrl = playbackTrackingWatchtime,
                        cpn = triple.first,
                        expiredTime = now().plusSeconds(expiresSec),
                        audioUrl = freshAudioUrl,
                        videoUrl = freshVideoUrl,
                        bpm = null,
                        musicKey = null,
                        keyScale = null,
                    )
                }
            if (currentInvalidationEpoch(videoId) != startEpoch) {
                Logger.d("UpdateFormat", "Discarding stale format refresh for $videoId after invalidation")
                return@onSuccess
            }
            if (oldFormat != null) {
                localDataSource.updateNewFormat(updated)
            } else {
                localDataSource.insertNewFormat(updated)
            }
            putRecentFormat(updated)
            val oldWasExpired =
                oldFormat == null ||
                    oldFormat.expiredTime.isBefore(now().plusSeconds(120)) ||
                    isUrlExpiredByQueryParam(oldFormat.audioUrl)
            val evictedStreamUrls = mutableListOf<String>()
            streamCacheMutex.withLock {
                val prefix = "$videoId|"
                val keysToRemove = streamUrlCache.keys.filter { it.startsWith(prefix) }
                keysToRemove.forEach { key ->
                    streamUrlCache.remove(key)?.let { evicted ->
                        if (evicted.url != freshAudioUrl) evictedStreamUrls.add(evicted.url)
                    }
                }
            }
            // Only evict the old URL from HeadChunkCache when it was actually expired; during a
            // proactive background refresh (<15 min left), playback may have just started on the
            // still-valid old URL and ripping its head chunk out mid-start causes a 2-3s stall.
            if (oldWasExpired) {
                oldFormat?.audioUrl?.takeIf { it != freshAudioUrl }?.let { evictedStreamUrls.add(it) }
                evictedStreamUrls.forEach { com.maxrave.domain.data.player.HeadChunkCache.remove(it) }
            }
            putCachedStreamUrl("$videoId|${updated.itag}|$preferredLang", freshAudioUrl, expiresSec)
            if (targetItag != updated.itag) {
                putCachedStreamUrl("$videoId|$targetItag|$preferredLang", freshAudioUrl, expiresSec)
            }
            Logger.w("UpdateFormat", "Updated format for $videoId (expires in ${expiresSec}s)")
        }.onFailure { throwable ->
            if (throwable is kotlinx.coroutines.CancellationException) throw throwable
            Logger.w("UpdateFormat", "Skipped format refresh for $videoId: ${throwable.message ?: throwable::class.simpleName}")
        }
    }

    override fun getStream(
        dataStoreManager: DataStoreManager,
        videoId: String,
        isDownloading: Boolean,
        isVideo: Boolean,
        muxed: Boolean,
    ): Flow<String?> =
        flow {
            ensureSettingsSubscribed(dataStoreManager)
            val startEpoch = currentInvalidationEpoch(videoId)
            val qualityStr =
                if (isDownloading) {
                    cachedDownloadQuality ?: dataStoreManager.downloadQuality.first().also { cachedDownloadQuality = it }
                } else {
                    cachedQuality ?: dataStoreManager.quality.first().also { cachedQuality = it }
                }
            val itag = QUALITY.itagOf(qualityStr)
            val preferredAudioLanguage =
                cachedAudioLang ?: dataStoreManager.preferredAudioLanguage.first().also { cachedAudioLang = it }
            val streamCacheKey = "$videoId|$itag|$preferredAudioLanguage"
            if (!isDownloading && !isVideo && !muxed) {
                if (itag != ITAG.AUDIO_OPUS_LOW && !isHqBlockedInSession(videoId)) {
                    consumeNextPlayHqFormat(videoId, itag)?.audioUrl?.takeIf { it.isNotBlank() }?.let { hqUrl ->
                        putCachedStreamUrl(streamCacheKey, hqUrl, 21_600L)
                        emit(hqUrl)
                        return@flow
                    }
                }
                getCachedStreamUrl(streamCacheKey)?.let { cachedUrl ->
                    Logger.d("Stream", "$videoId: cache hit")
                    emit(cachedUrl)
                    return@flow
                }
            }
            val videoItag =
                if (muxed) {
                    ITAG.MUXED_360P
                } else if (isVideo) {
                    VIDEO_QUALITY.itags.getOrNull(
                        VIDEO_QUALITY.items.indexOf(
                            if (isDownloading) {
                                dataStoreManager.videoDownloadQuality.first()
                            } else {
                                dataStoreManager.videoQuality.first()
                            },
                        ),
                    )
                        ?: ITAG.VIDEO_360P
                } else {
                    ITAG.VIDEO_360P
                }
            // Lock-free RAM lookup (<0.01ms) only — NEVER block launching YouTube on a Room SQLite query!
            val registryHint =
                if (!isVideo && !muxed) {
                    com.maxrave.domain.data.player.TrackMetadataRegistry.get(videoId)
                } else {
                    null
                }
            val initialTitle = registryHint?.title?.takeIf { it.isNotBlank() }.orEmpty()
            val initialAuthor = registryHint?.artists?.takeIf { it.isNotBlank() }.orEmpty()
            val initialDurationSec = registryHint?.durationSeconds?.takeIf { it in 20..900 }
            val hqBlocked = isHqBlockedInSession(videoId)
            val parallelHqDeferred: Deferred<com.maxrave.kotlinytmusicscraper.VerifiedHighQualityStream?>? =
                if (!hqBlocked && !isVideo && !muxed) {
                    backgroundScope.async {
                        val localSong =
                            if (initialTitle.isBlank() || initialDurationSec == null) {
                                runCatching { localDataSource.getSong(videoId) }.getOrNull()
                            } else {
                                null
                            }
                        val hqTitle = initialTitle.ifBlank { localSong?.title.orEmpty() }
                        val hqAuthor = initialAuthor.ifBlank { localSong?.artistName?.joinToString(", ").orEmpty() }
                        val hqDur = initialDurationSec ?: localSong?.durationSeconds?.takeIf { it in 20..900 }
                        if (hqTitle.isBlank()) return@async null
                        youTube.resolveHighQualityAudioStream(
                            title = hqTitle,
                            author = hqAuthor,
                            durationSeconds = hqDur,
                        )
                    }
                } else {
                    null
                }

            // Fast race: if the verified 320 kbps stream finishes BEFORE YouTube, emit it immediately!
            // Always cancel any unused parallelHqDeferred (or ytDeferred) on exit so no background
            // extraction leaks when the caller cancels or the other source wins.
            var keepParallelHqInBackground = false
            suspend fun rescueAudioStream(
                videoDetails: com.maxrave.kotlinytmusicscraper.models.response.PlayerResponse.VideoDetails?,
                allowAnonymousYtRetry: Boolean,
                failureCause: String,
            ): String? {
                if (isVideo || muxed) return null
                var title =
                    videoDetails?.title?.takeIf { it.isNotBlank() }
                        ?: initialTitle
                var author =
                    videoDetails?.author?.takeIf { it.isNotBlank() }
                        ?: initialAuthor
                var durationSec =
                    videoDetails?.lengthSeconds?.toIntOrNull()?.takeIf { it in 20..900 }
                        ?: initialDurationSec
                if (title.isBlank() || durationSec == null) {
                    val localFallback = runCatching { localDataSource.getSong(videoId) }.getOrNull()
                    if (title.isBlank()) title = localFallback?.title.orEmpty()
                    if (author.isBlank()) author = localFallback?.artistName?.joinToString(", ").orEmpty()
                    if (durationSec == null) durationSec = localFallback?.durationSeconds?.takeIf { it in 20..900 }
                }
                if (title.isBlank()) {
                    val oembed = youTube.fetchOEmbedMetadata(videoId)
                    if (oembed != null) {
                        title = oembed.first
                        if (author.isBlank()) author = oembed.second
                        com.maxrave.domain.data.player.TrackMetadataRegistry.put(videoId, title, author, durationSec)
                    }
                }

                data class RescuedCandidate(
                    val url: String,
                    val mimeType: String,
                    val codecs: String,
                    val bitrate: Int,
                    val sampleRate: Int?,
                    val contentLength: Long?,
                    val ttlSeconds: Long,
                    val sourceLabel: String,
                )

                // Step 1 (<= 4.5s): Parallel multi-service progressive audio rescue!
                // Races any in-flight 320k lookup + JioSaavn Direct/Mirror (>=120k) + Invidious &local=true proxy
                // + SoundCloud progressive MP3 + Audius progressive MP3 (+ anonymous YT retry if not already tried).
                val step1Racers =
                    buildList<suspend () -> RescuedCandidate?> {
                        val pendingHq = parallelHqDeferred
                        if (pendingHq != null && !hqBlocked) {
                            add {
                                val hq = kotlinx.coroutines.withTimeoutOrNull(2_600L) { pendingHq.await() }
                                hq?.let {
                                    RescuedCandidate(
                                        url = it.url,
                                        mimeType = it.mimeType,
                                        codecs = it.codecs,
                                        bitrate = it.bitrateBps,
                                        sampleRate = it.sampleRateHz,
                                        contentLength = it.contentLength,
                                        ttlSeconds = 21_600L,
                                        sourceLabel = it.sourceName,
                                    )
                                }
                            }
                        }
                        add {
                            // If parallelHqDeferred is still running 320k, skip duplicate JioSaavn inside
                            // multi-service only if we're not in rescue fallback; running with includeJioSaavn=true
                            // covers 160k tracks + direct official API when 320k missed.
                            val rescued =
                                youTube.resolveMultiServiceFallbackAudio(
                                    videoId = videoId,
                                    title = title,
                                    author = author,
                                    durationSeconds = durationSec,
                                    includeJioSaavn = !hqBlocked || parallelHqDeferred == null,
                                )
                            rescued?.let {
                                RescuedCandidate(
                                    url = it.url,
                                    mimeType = it.mimeType,
                                    codecs = it.codecs,
                                    bitrate = it.bitrateBps,
                                    sampleRate = it.sampleRateHz,
                                    contentLength = it.contentLength,
                                    ttlSeconds = if (it.sourceName.contains("JioSaavn")) 21_600L else 3_600L,
                                    sourceLabel = it.sourceName,
                                )
                            }
                        }
                        if (allowAnonymousYtRetry) {
                            add {
                                val anonRes =
                                    runCatching {
                                        playerSingleFlight(
                                            videoId = videoId,
                                            noLogIn = true,
                                            preferredAudioLanguage = null,
                                        ).getOrNull()
                                    }.getOrNull()
                                val formats =
                                    buildList {
                                        anonRes?.second?.streamingData?.adaptiveFormats?.let(::addAll)
                                        anonRes?.second?.streamingData?.formats?.let(::addAll)
                                    }
                                val best =
                                    formats
                                        .filter { f -> !f.url.isNullOrBlank() && f.isAudio && !youTube.isManifestUrl(f.url.orEmpty()) }
                                        .maxByOrNull { f -> f.bitrate }
                                best?.url?.let { url ->
                                    RescuedCandidate(
                                        url = buildPlayableStreamUrl(rawUrl = url, cpnValue = anonRes?.first, isManifest = false),
                                        mimeType = best.mimeType.substringBefore(';').ifBlank { "audio/webm" },
                                        codecs = if (best.mimeType.contains("mp4", ignoreCase = true)) "mp4a.40.2" else "opus",
                                        bitrate = best.bitrate,
                                        sampleRate = best.audioSampleRate,
                                        contentLength = best.contentLength,
                                        ttlSeconds = 3_600L,
                                        sourceLabel = "Anonymous YouTube Retry",
                                    )
                                }
                            }
                        }
                    }

                var winner =
                    kotlinx.coroutines.withTimeoutOrNull(6_200L) {
                        com.maxrave.kotlinytmusicscraper.raceFirstNonNull(step1Racers)
                    }

                // Step 2 (<= 4.0s): Multi-query YouTube alternate upload rescue (Song + Video, racing top 3 distinct IDs).
                if (winner == null && title.isNotBlank()) {
                    val primaryAuthor = author.substringBefore(',').trim()
                    val songQuery = "$title $primaryAuthor".trim()
                    val videoQuery = "$title $primaryAuthor official audio".trim()
                    val altIds =
                        kotlinx.coroutines.withTimeoutOrNull<List<String>>(2_000L) {
                            kotlinx.coroutines.coroutineScope {
                                val songSearch =
                                    async {
                                        runCatching {
                                            youTube.search(songQuery, YouTube.SearchFilter.FILTER_SONG).getOrNull()?.items.orEmpty()
                                        }.getOrDefault(emptyList())
                                    }
                                val videoSearch =
                                    async {
                                        runCatching {
                                            youTube.search(videoQuery, YouTube.SearchFilter.FILTER_VIDEO).getOrNull()?.items.orEmpty()
                                        }.getOrDefault(emptyList())
                                    }
                                val combined = songSearch.await() + videoSearch.await()
                                val out = LinkedHashSet<String>()
                                for (item in combined) {
                                    val (candId, candTitle, candDur) =
                                        when (item) {
                                            is SongItem -> Triple(item.id, item.title, item.duration)
                                            is com.maxrave.kotlinytmusicscraper.models.VideoItem -> Triple(item.id, item.title, item.duration)
                                            else -> continue
                                        }
                                    if (candId.isBlank() || candId == videoId) continue
                                    if (youTube.hasVariantConflict(title, candTitle)) continue
                                    if (durationSec != null && candDur != null && candDur > 0 && kotlin.math.abs(candDur - durationSec) > 25) {
                                        continue
                                    }
                                    out.add(candId)
                                    if (out.size >= 3) break
                                }
                                out.toList()
                            }
                        }.orEmpty()

                    if (altIds.isNotEmpty()) {
                        winner =
                            kotlinx.coroutines.withTimeoutOrNull(3_800L) {
                                com.maxrave.kotlinytmusicscraper.raceFirstNonNull(
                                    altIds.map { altId ->
                                        suspend {
                                            val altRes =
                                                runCatching {
                                                    playerSingleFlight(
                                                        videoId = altId,
                                                        noLogIn = true,
                                                        preferredAudioLanguage = null,
                                                    ).getOrNull()
                                                }.getOrNull()
                                            val formats =
                                                buildList {
                                                    altRes?.second?.streamingData?.adaptiveFormats?.let(::addAll)
                                                    altRes?.second?.streamingData?.formats?.let(::addAll)
                                                }
                                            val best =
                                                formats
                                                    .filter { f -> !f.url.isNullOrBlank() && f.isAudio && !youTube.isManifestUrl(f.url.orEmpty()) }
                                                    .maxByOrNull { f -> f.bitrate }
                                            best?.url?.let { url ->
                                                RescuedCandidate(
                                                    url = buildPlayableStreamUrl(rawUrl = url, cpnValue = altRes?.first, isManifest = false),
                                                    mimeType = best.mimeType.substringBefore(';').ifBlank { "audio/webm" },
                                                    codecs = if (best.mimeType.contains("mp4", ignoreCase = true)) "mp4a.40.2" else "opus",
                                                    bitrate = best.bitrate,
                                                    sampleRate = best.audioSampleRate,
                                                    contentLength = best.contentLength,
                                                    ttlSeconds = 3_600L,
                                                    sourceLabel = "Alternate YouTube Upload ($altId)",
                                                )
                                            }
                                        }
                                    },
                                )
                            }
                    }
                }

                if (winner == null) {
                    Logger.w("Stream", "$videoId: all YouTube + multi-service fallbacks exhausted ($failureCause)")
                    return null
                }

                Logger.i(
                    "Stream",
                    "$videoId: rescued audio via ${winner.sourceLabel} (${winner.bitrate / 1000} kbps, ${winner.mimeType})",
                )
                if (!isDownloading) {
                    putCachedStreamUrl(streamCacheKey, winner.url, winner.ttlSeconds)
                }
                val rescuedFormat =
                    NewFormatEntity(
                        videoId = videoId,
                        itag = itag,
                        mimeType = winner.mimeType,
                        codecs = winner.codecs,
                        bitrate = winner.bitrate,
                        sampleRate = winner.sampleRate,
                        contentLength = winner.contentLength,
                        loudnessDb = null,
                        lengthSeconds = durationSec,
                        playbackTrackingVideostatsPlaybackUrl = null,
                        playbackTrackingAtrUrl = null,
                        playbackTrackingVideostatsWatchtimeUrl = null,
                        cpn = null,
                        expiredTime = now().plusSeconds(winner.ttlSeconds),
                        audioUrl = winner.url,
                        videoUrl = null,
                        bpm = null,
                        musicKey = null,
                        keyScale = null,
                    )
                // Synchronously publish into memory BEFORE emit() so mid-song chunks never re-run getStream().
                if (currentInvalidationEpoch(videoId) == startEpoch) {
                    putRecentFormat(rescuedFormat)
                    backgroundScope.launch {
                        if (currentInvalidationEpoch(videoId) == startEpoch) {
                            runCatching { localDataSource.insertNewFormat(rescuedFormat) }
                        }
                    }
                }
                return winner.url
            }

            try {
                val ytResult =
                    if (parallelHqDeferred != null && !isDownloading) {
                        val ytDeferred =
                            backgroundScope.async {
                                playerSingleFlight(
                                    videoId = videoId,
                                    noLogIn = muxed,
                                    preferredAudioLanguage = preferredAudioLanguage,
                                )
                            }
                        try {
                            val hqWinner =
                                select<com.maxrave.kotlinytmusicscraper.VerifiedHighQualityStream?> {
                                    parallelHqDeferred.onAwait { it }
                                    ytDeferred.onAwait { null }
                                }
                            if (hqWinner != null) {
                                ytDeferred.cancel()
                                markHqCheckedInSession(videoId)
                                Logger.i(
                                    "Stream",
                                    "$videoId: instant parallel 320k win (${hqWinner.sourceName}, ${hqWinner.bitrateBps / 1000} kbps verified, ${hqWinner.contentLength} bytes)",
                                )
                                putCachedStreamUrl(streamCacheKey, hqWinner.url, 21_600L)
                                val dur = initialDurationSec
                                val hqFormat =
                                    NewFormatEntity(
                                        videoId = videoId,
                                        itag = itag,
                                        mimeType = hqWinner.mimeType,
                                        codecs = hqWinner.codecs,
                                        bitrate = hqWinner.bitrateBps,
                                        sampleRate = hqWinner.sampleRateHz,
                                        contentLength = hqWinner.contentLength,
                                        loudnessDb = null,
                                        lengthSeconds = dur,
                                        playbackTrackingVideostatsPlaybackUrl = null,
                                        playbackTrackingAtrUrl = null,
                                        playbackTrackingVideostatsWatchtimeUrl = null,
                                        cpn = null,
                                        expiredTime = now().plusSeconds(21_600L),
                                        audioUrl = hqWinner.url,
                                        videoUrl = null,
                                        bpm = null,
                                        musicKey = null,
                                        keyScale = null,
                                    )
                                // Publish into memory synchronously BEFORE emit() so mid-song chunks
                                // (position > 0) always see the exact format/container that started.
                                if (currentInvalidationEpoch(videoId) == startEpoch) {
                                    putRecentFormat(hqFormat)
                                }
                                emit(hqWinner.url)
                                backgroundScope.launch {
                                    if (currentInvalidationEpoch(videoId) == startEpoch) {
                                        runCatching { localDataSource.insertNewFormat(hqFormat) }
                                    }
                                }
                                return@flow
                            }
                            // YouTube finished first (or parallelHq returned null); await YouTube result.
                            ytDeferred.await()
                        } finally {
                            if (ytDeferred.isActive) ytDeferred.cancel()
                        }
                    } else {
                        // Deduplicated across concurrent callers per (videoId, noLogIn, preferredAudioLanguage).
                        playerSingleFlight(
                            videoId = videoId,
                            noLogIn = muxed,
                            preferredAudioLanguage = preferredAudioLanguage,
                        )
                    }
                ytResult
                    .onSuccess { data ->
                    val response = data.second
                    val isLive = response.videoDetails?.isLive == true
                    LiveStreamRegistry.recordLiveStatus(videoId, isLive)
                    // The song row follows, so the LIVE badge and the download gate know too —
                    // including when a broadcast has ended and its recording downloads normally.
                    backgroundScope.launch {
                        runCatching { localDataSource.updateSongLiveStatus(videoId, isLive) }
                    }
                    if (isLive && isDownloading) {
                        // Nothing to save: handing an endless HLS playlist to a downloader stores
                        // the playlist text as if it were the song. Emitting nothing fails the
                        // download where the caller resolves its URL.
                        Logger.i("Stream", "$videoId: live stream, refusing download")
                        return@onSuccess
                    }
                    if (isLive) {
                        // A live broadcast plays from its HLS playlist alone, so none of the itag
                        // choice below applies. Nothing about it goes into the format table either:
                        // the playlist URL is good for a few hours and the broadcast may be over by
                        // the next run, so every play resolves it afresh — and the players learn
                        // that it is live from LiveStreamRegistry, recorded just above.
                        val liveHlsUrl = response.streamingData?.hlsManifestUrl
                        Logger.i("Stream", "$videoId: live stream, HLS URL ${if (liveHlsUrl == null) "missing" else "found"}")
                        emit(liveHlsUrl)
                        return@onSuccess
                    }
                    Logger.d(
                        "Stream",
                        response.streamingData
                            ?.formats
                            ?.map { it.itag }
                            .toString() + " " +
                            response.streamingData
                                ?.adaptiveFormats
                                ?.map { it.itag }
                                .toString(),
                    )
                    val formatList = mutableListOf<PlayerResponse.StreamingData.Format>()
                    formatList.addAll(
                        response.streamingData?.formats?.filter { it.url.isNullOrEmpty().not() } ?: emptyList(),
                    )
                    formatList.addAll(
                        response.streamingData?.adaptiveFormats?.filter { it.url.isNullOrEmpty().not() }
                            ?: emptyList(),
                    )
                    val videoFormat =
                        formatList.find { it.itag == videoItag }
                            ?: formatList.find { it.itag == ITAG.VIDEO_720P }
                            ?: formatList.find { it.itag == ITAG.VIDEO_360P }
                            ?: formatList.find { !it.isAudio && it.url.isNullOrEmpty().not() }
                    val audioTwinItag = ITAG.highQualityTwinOf(itag)
                    val audioFormat =
                        if (preferMp4AudioContainer) {
                            // iOS AVPlayer plays MP4/AAC natively (and rejects audio/webm containers
                            // such as itag 251/250/249 with -11828). Verified 320 kbps AAC MP4 from
                            // JioSaavn still wins first above; this only guards YouTube-only fallback.
                            formatList.find { it.itag == ITAG.AUDIO_AAC_HIGH && !youTube.isManifestUrl(it.url.orEmpty()) }
                                ?: formatList.find { it.itag == ITAG.AUDIO_AAC_MEDIUM && !youTube.isManifestUrl(it.url.orEmpty()) }
                                ?: formatList.find {
                                    it.isAudio &&
                                        it.mimeType.startsWith("audio/mp4", ignoreCase = true) &&
                                        !it.url.isNullOrEmpty() &&
                                        !youTube.isManifestUrl(it.url.orEmpty())
                                }
                                ?: formatList.find { it.itag == ITAG.MUXED_360P && !it.url.isNullOrEmpty() && !youTube.isManifestUrl(it.url.orEmpty()) }
                                ?: formatList.find { it.isAudio && !it.url.isNullOrEmpty() && !youTube.isManifestUrl(it.url.orEmpty()) }
                        } else {
                            formatList.find { it.itag == itag && !youTube.isManifestUrl(it.url.orEmpty()) }
                                ?: audioTwinItag?.let { twin ->
                                    formatList.find { it.itag == twin && !youTube.isManifestUrl(it.url.orEmpty()) }
                                }
                                ?: formatList.find { it.itag == ITAG.AUDIO_OPUS_MEDIUM && !youTube.isManifestUrl(it.url.orEmpty()) }
                                ?: formatList.find { it.itag == ITAG.AUDIO_AAC_MEDIUM && !youTube.isManifestUrl(it.url.orEmpty()) }
                                ?: formatList.find { it.isAudio && !it.url.isNullOrEmpty() && !youTube.isManifestUrl(it.url.orEmpty()) }
                                ?: formatList.find { it.itag == ITAG.MUXED_360P && !it.url.isNullOrEmpty() && !youTube.isManifestUrl(it.url.orEmpty()) }
                        }
                    var format =
                        if (isVideo) {
                            videoFormat
                        } else {
                            audioFormat
                        }
                    if (format == null) {
                        format =
                            if (!isVideo && !muxed) {
                                formatList.lastOrNull { !it.url.isNullOrEmpty() && !youTube.isManifestUrl(it.url.orEmpty()) && it.isAudio }
                                    ?: formatList.lastOrNull { !it.url.isNullOrEmpty() && !youTube.isManifestUrl(it.url.orEmpty()) }
                            } else {
                                formatList.lastOrNull { it.url.isNullOrEmpty().not() }
                            }
                    }
                    if (muxed) {
                        format = formatList
                            .filter {
                                val url = it.url
                                url != null && youTube.isManifestUrl(url)
                            }.maxByOrNull { it.width ?: 0 } ?: formatList.find { it.itag == videoItag }
                    }
                    val rawYtUrl =
                        if (muxed) {
                            response.streamingData?.hlsManifestUrl
                        } else {
                            format?.url?.takeIf { it.isNotBlank() }
                        }
                    if (rawYtUrl == null) {
                        // YouTube returned a PlayerResponse with no playable stream URL (e.g. UNPLAYABLE,
                        // region/age-gated, Premium-only, or SABR-only). Never emit null or cache a
                        // null-URL NewFormatEntity — route straight into multi-service audio rescue!
                        val rescuedUrl =
                            rescueAudioStream(
                                videoDetails = response.videoDetails,
                                allowAnonymousYtRetry = true,
                                failureCause = "YouTube returned no usable format (${response.playabilityStatus.status})",
                            )
                        emit(rescuedUrl)
                        return@onSuccess
                    }
                    val durationSecond =
                        response.videoDetails?.lengthSeconds?.toIntOrNull()?.takeIf { it > 0 }
                            ?: initialDurationSec
                    val ytBitrate = format?.bitrate ?: 0
                    // Zero-wait rule: if YouTube finished first, NEVER block playback for 650-900ms!
                    // Only adopt parallelHqDeferred when it ALREADY finished; otherwise emit YouTube
                    // in 0ms and let HQ finish silently in backgroundScope for future plays (unless downloading).
                    val verifiedExternal =
                        if (!hqBlocked && !isVideo && !muxed && ytBitrate < 240_000) {
                            markHqCheckedInSession(videoId)
                            if (parallelHqDeferred != null && parallelHqDeferred.isCompleted) {
                                @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                                runCatching { parallelHqDeferred.getCompleted() }.getOrNull()
                            } else if (isDownloading) {
                                if (parallelHqDeferred != null) {
                                    kotlinx.coroutines.withTimeoutOrNull(1_500L) { parallelHqDeferred.await() }
                                } else {
                                    val trackTitle = response.videoDetails?.title?.takeIf { it.isNotBlank() } ?: initialTitle
                                    val trackAuthor =
                                        response.videoDetails?.author?.takeIf { it.isNotBlank() }
                                            ?: initialAuthor
                                    if (trackTitle.isNotBlank()) {
                                        kotlinx.coroutines.withTimeoutOrNull(1_500L) {
                                            youTube.resolveHighQualityAudioStream(
                                                title = trackTitle,
                                                author = trackAuthor,
                                                durationSeconds = durationSecond,
                                            )
                                        }
                                    } else {
                                        null
                                    }
                                }
                            } else {
                                val trackTitle = response.videoDetails?.title?.takeIf { it.isNotBlank() } ?: initialTitle
                                val trackAuthor =
                                    response.videoDetails?.author?.takeIf { it.isNotBlank() }
                                        ?: initialAuthor
                                if (parallelHqDeferred != null || (trackTitle.isNotBlank() && (durationSecond == null || durationSecond in 20..900))) {
                                    val pendingHq = parallelHqDeferred
                                    if (pendingHq != null) {
                                        keepParallelHqInBackground = true
                                    }
                                    backgroundScope.launch {
                                        val bgHq =
                                            try {
                                                if (pendingHq != null) {
                                                    runCatching { kotlinx.coroutines.withTimeoutOrNull(2_500L) { pendingHq.await() } }.getOrNull()
                                                } else {
                                                    youTube.resolveHighQualityAudioStream(
                                                        title = trackTitle,
                                                        author = trackAuthor,
                                                        durationSeconds = durationSecond,
                                                    )
                                                }
                                            } finally {
                                                if (pendingHq?.isActive == true) pendingHq.cancel()
                                            }
                                        if (itag != ITAG.AUDIO_OPUS_LOW &&
                                            bgHq != null &&
                                            !isHqBlockedInSession(videoId) &&
                                            currentInvalidationEpoch(videoId) == startEpoch
                                        ) {
                                            putNextPlayHqFormat(
                                                NewFormatEntity(
                                                    videoId = videoId,
                                                    itag = itag,
                                                    mimeType = bgHq.mimeType,
                                                    codecs = bgHq.codecs,
                                                    bitrate = bgHq.bitrateBps,
                                                    sampleRate = bgHq.sampleRateHz,
                                                    contentLength = bgHq.contentLength,
                                                    loudnessDb = response.playerConfig?.audioConfig?.loudnessDb?.toFloat(),
                                                    lengthSeconds = durationSecond,
                                                    playbackTrackingVideostatsPlaybackUrl = null,
                                                    playbackTrackingAtrUrl = null,
                                                    playbackTrackingVideostatsWatchtimeUrl = null,
                                                    cpn = data.first,
                                                    expiredTime = now().plusSeconds(21_600L),
                                                    audioUrl = bgHq.url,
                                                    videoUrl = videoFormat?.url,
                                                    bpm = null,
                                                    musicKey = null,
                                                    keyScale = null,
                                                ),
                                            )
                                        }
                                    }
                                }
                                null
                            }
                        } else {
                            parallelHqDeferred?.cancel()
                            null
                        }

                    // One line per resolved stream and never the URL: a googlevideo URL carries the
                    // listener's IP address.
                    if (verifiedExternal != null) {
                        Logger.i(
                            "Stream",
                            "$videoId: upgraded to ${verifiedExternal.sourceName} " +
                                "(${verifiedExternal.bitrateBps / 1000} kbps verified, ${verifiedExternal.contentLength} bytes)",
                        )
                    } else {
                        Logger.i(
                            "Stream",
                            "$videoId: ${data.third}, itag ${format?.itag} ${format?.mimeType?.substringBefore(';')}" +
                                (if (muxed) ", HLS" else "") +
                                ", expires in ${response.streamingData?.expiresInSeconds}s",
                        )
                    }
                    val resolvedUrl =
                        verifiedExternal?.url
                            ?: if (muxed) {
                                response.streamingData?.hlsManifestUrl
                            } else {
                                format?.url?.let { url ->
                                    buildPlayableStreamUrl(
                                        rawUrl = url,
                                        cpnValue = data.first,
                                        isManifest = youTube.isManifestUrl(url),
                                    )
                                }
                            }
                    if (!isDownloading && !isVideo && !muxed && resolvedUrl != null && currentInvalidationEpoch(videoId) == startEpoch) {
                        putCachedStreamUrl(
                            streamCacheKey,
                            resolvedUrl,
                            if (verifiedExternal != null) 21_600L else (response.streamingData?.expiresInSeconds?.toLong() ?: 0L),
                        )
                    }
                    val formatEntity =
                        if (verifiedExternal != null) {
                            NewFormatEntity(
                                videoId = videoId,
                                itag = itag,
                                mimeType = verifiedExternal.mimeType,
                                codecs = verifiedExternal.codecs,
                                bitrate = verifiedExternal.bitrateBps,
                                sampleRate = verifiedExternal.sampleRateHz,
                                contentLength = verifiedExternal.contentLength,
                                loudnessDb =
                                    response.playerConfig
                                        ?.audioConfig
                                        ?.loudnessDb
                                        ?.toFloat(),
                                lengthSeconds = durationSecond,
                                playbackTrackingVideostatsPlaybackUrl =
                                    response.playbackTracking?.videostatsPlaybackUrl?.baseUrl?.replace(
                                        "https://s.youtube.com",
                                        "https://music.youtube.com",
                                    ),
                                playbackTrackingAtrUrl =
                                    response.playbackTracking?.atrUrl?.baseUrl?.replace(
                                        "https://s.youtube.com",
                                        "https://music.youtube.com",
                                    ),
                                playbackTrackingVideostatsWatchtimeUrl =
                                    response.playbackTracking?.videostatsWatchtimeUrl?.baseUrl?.replace(
                                        "https://s.youtube.com",
                                        "https://music.youtube.com",
                                    ),
                                cpn = data.first,
                                expiredTime = now().plusSeconds(21_600L),
                                audioUrl = verifiedExternal.url,
                                videoUrl = videoFormat?.url,
                                bpm = null,
                                musicKey = null,
                                keyScale = null,
                            )
                        } else {
                            NewFormatEntity(
                                videoId = if (VIDEO_QUALITY.itags.contains(format?.itag)) "${MERGING_DATA_TYPE.VIDEO}$videoId" else videoId,
                                itag = format?.itag ?: itag,
                                mimeType =
                                    Regex("""([^;]+);\s*codecs=["']([^"']+)["']""")
                                        .find(
                                            format?.mimeType ?: "",
                                        )?.groupValues
                                        ?.getOrNull(1) ?: format?.mimeType ?: "",
                                codecs =
                                    Regex("""([^;]+);\s*codecs=["']([^"']+)["']""")
                                        .find(
                                            format?.mimeType ?: "",
                                        )?.groupValues
                                        ?.getOrNull(2) ?: format?.mimeType ?: "",
                                bitrate = format?.bitrate,
                                sampleRate = format?.audioSampleRate,
                                contentLength = format?.contentLength,
                                loudnessDb =
                                    response.playerConfig
                                        ?.audioConfig
                                        ?.loudnessDb
                                        ?.toFloat(),
                                lengthSeconds = response.videoDetails?.lengthSeconds?.toIntOrNull() ?: durationSecond,
                                playbackTrackingVideostatsPlaybackUrl =
                                    response.playbackTracking?.videostatsPlaybackUrl?.baseUrl?.replace(
                                        "https://s.youtube.com",
                                        "https://music.youtube.com",
                                    ),
                                playbackTrackingAtrUrl =
                                    response.playbackTracking?.atrUrl?.baseUrl?.replace(
                                        "https://s.youtube.com",
                                        "https://music.youtube.com",
                                    ),
                                playbackTrackingVideostatsWatchtimeUrl =
                                    response.playbackTracking?.videostatsWatchtimeUrl?.baseUrl?.replace(
                                        "https://s.youtube.com",
                                        "https://music.youtube.com",
                                    ),
                                cpn = data.first,
                                expiredTime = now().plusSeconds(response.streamingData?.expiresInSeconds?.toLong() ?: 0L),
                                audioUrl = if (muxed) response.streamingData?.hlsManifestUrl else resolvedUrl,
                                videoUrl = if (muxed) response.streamingData?.hlsManifestUrl else videoFormat?.url,
                                bpm = null,
                                musicKey = null,
                                keyScale = null,
                            )
                        }
                    // Synchronously record formatEntity in memory BEFORE emit() so chunk #1+ never races SQLite.
                    if (currentInvalidationEpoch(videoId) == startEpoch) {
                        putRecentFormat(formatEntity)
                    }
                    emit(resolvedUrl)
                    backgroundScope.launch {
                        if (currentInvalidationEpoch(videoId) == startEpoch) {
                            runCatching { localDataSource.insertNewFormat(formatEntity) }
                        }
                        // After TIDAL answers "too many requests", further lookups only fail again and
                        // compete with playback for the connection, so they pause for a while.
                        val tidalPaused = tidalPausedUntil?.let { now().isBefore(it) } == true
                        if (!isVideo && durationSecond != null && data.third == MediaType.Song && !tidalPaused) {
                            val title = response.videoDetails?.title ?: ""
                            val author = response.videoDetails?.author ?: ""
                            val q =
                                "$title $author"
                                    .replace(
                                        Regex("\\((feat\\.|ft.|cùng với|con|mukana|com|avec|合作音乐人: ) "),
                                        " ",
                                    ).replace(
                                        Regex("( và | & | и | e | und |, |和| dan)"),
                                        " ",
                                    ).replace("  ", " ")
                                    .replace(Regex("([()])"), "")
                                    .replace(".", " ")
                                    .replace("  ", " ")
                            Logger.d("Stream", "Search Tidal metadata for: $q")
                            youTube
                                .searchTidalMetadata(q, durationSecond)
                                .onSuccess { metadata ->
                                    tidal429Streak = 0
                                    Logger.d("Stream", "Tidal metadata: $metadata")
                                    runCatching {
                                        if (currentInvalidationEpoch(videoId) != startEpoch) return@runCatching
                                        val current = localDataSource.getNewFormat(formatEntity.videoId)
                                        if (current != null &&
                                            !current.expiredTime.isBefore(now()) &&
                                            !current.audioUrl.isNullOrBlank() &&
                                            currentInvalidationEpoch(videoId) == startEpoch
                                        ) {
                                            insertNewFormat(
                                                current.copy(
                                                    bpm = metadata.bpm,
                                                    musicKey = metadata.musicKey,
                                                    keyScale = metadata.keyScale,
                                                ),
                                            )
                                        }
                                    }
                                }.onFailure {
                                    if (it is kotlinx.coroutines.CancellationException) throw it
                                    if (handleInterruptedIfJvm(it)) {
                                        Logger.d("Stream", "Tidal metadata interrupted")
                                    } else if (it.message?.contains("429") == true) {
                                        val backoffSeconds = minOf(300L * (1L shl tidal429Streak.coerceAtMost(3)), 3600L)
                                        tidal429Streak++
                                        tidalPausedUntil = now().plusSeconds(backoffSeconds)
                                        Logger.w("Stream", "Tidal rate limited (429), pausing metadata lookups for ${backoffSeconds}s")
                                    } else if (it.message == "No matching track found") {
                                        Logger.d("Stream", "Tidal metadata: no match for $q")
                                    } else {
                                        Logger.w("Stream", "Tidal metadata unavailable: ${it.message ?: it::class.simpleName}")
                                    }
                                }
                        }
                    }
                }.onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    val rescuedUrl =
                        rescueAudioStream(
                            videoDetails = null,
                            allowAnonymousYtRetry = preferredAudioLanguage != null,
                            failureCause = it.message ?: it::class.simpleName ?: "Unknown error",
                        )
                    emit(rescuedUrl)
                }
            } finally {
                if (!keepParallelHqInBackground && parallelHqDeferred?.isActive == true) {
                    parallelHqDeferred.cancel()
                }
            }
        }.flowOn(Dispatchers.IO)

    override fun initPlayback(
        playback: String,
        atr: String,
        watchTime: String,
        cpn: String,
        playlistId: String?,
    ): Flow<Pair<Int, Float>> =
        flow {
            youTube
                .initPlayback(playback, atr, watchTime, cpn, playlistId)
                .onSuccess { response ->
                    emit(response)
                }.onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    Logger.w("InitPlayback", "Skipped: ${it.message ?: it::class.simpleName}")
                    emit(Pair(0, 0f))
                }
        }.flowOn(Dispatchers.IO)

    override fun updateWatchTimeFull(
        watchTime: String,
        cpn: String,
        playlistId: String?,
    ): Flow<Int> =
        flow {
            runCatching {
                youTube
                    .updateWatchTimeFull(watchTime, cpn, playlistId)
                    .onSuccess { response ->
                        emit(response)
                    }.onFailure {
                        it.printStackTrace()
                        emit(0)
                    }
            }
        }.flowOn(Dispatchers.IO)

    override fun updateWatchTime(
        playbackTrackingVideostatsWatchtimeUrl: String,
        watchTimeList: ArrayList<Float>,
        cpn: String,
        playlistId: String?,
    ): Flow<Int> =
        flow {
            runCatching {
                youTube
                    .updateWatchTime(
                        playbackTrackingVideostatsWatchtimeUrl,
                        watchTimeList,
                        cpn,
                        playlistId,
                    ).onSuccess { response ->
                        emit(response)
                    }.onFailure {
                        it.printStackTrace()
                        emit(0)
                    }
            }
        }.flowOn(Dispatchers.IO)

    override fun getSkipSegments(videoId: String): Flow<Resource<List<SponsorSkipSegments>>> =
        flow {
            youTube
                .getSkipSegments(videoId)
                .onSuccess { data ->
                    emit(Resource.Success(data.map { it.toSponsorSkipSegments() }))
                }.onFailure {
                    emit(Resource.Error(it.message ?: "Unknown error"))
                }
        }.flowOn(Dispatchers.IO)

    override fun getFullMetadata(videoId: String): Flow<Resource<Track>> =
        flow {
            Logger.w("getFullMetadata", "videoId: $videoId")
            youTube
                .getFullMetadata(videoId)
                .onSuccess {
                    emit(Resource.Success(it.toTrack()))
                }.onFailure {
                    Logger.e("getFullMetadata", "Error: ${it.message}")
                    emit(Resource.Error(it.message ?: "Unknown error"))
                }
        }.flowOn(Dispatchers.IO)

    internal suspend fun evictConfirmed403Url(url: String) {
        val normalizedTarget = com.maxrave.domain.data.player.HeadChunkCache.normalizeUrlKey(url)
        if (normalizedTarget.isEmpty()) return
        com.maxrave.domain.data.player.HeadChunkCache.remove(url)
        streamCacheMutex.withLock {
            val matchingKeys =
                streamUrlCache.entries
                    .filter { (_, cached) ->
                        com.maxrave.domain.data.player.HeadChunkCache.normalizeUrlKey(cached.url) == normalizedTarget
                    }.map { it.key }
            matchingKeys.forEach { streamUrlCache.remove(it) }
        }
        recentFormatMutex.withLock {
            val matchingRecent =
                recentFormats.entries
                    .filter { (_, fmt) ->
                        fmt.audioUrl?.let { com.maxrave.domain.data.player.HeadChunkCache.normalizeUrlKey(it) == normalizedTarget } == true ||
                            fmt.videoUrl?.let { com.maxrave.domain.data.player.HeadChunkCache.normalizeUrlKey(it) == normalizedTarget } == true
                    }.map { it.key }
            matchingRecent.forEach { recentFormats.remove(it) }

            val matchingNextPlay =
                nextPlayHqFormats.entries
                    .filter { (_, fmt) ->
                        fmt.audioUrl?.let { com.maxrave.domain.data.player.HeadChunkCache.normalizeUrlKey(it) == normalizedTarget } == true
                    }.map { it.key }
            matchingNextPlay.forEach { nextPlayHqFormats.remove(it) }
        }
    }

    override fun is403Url(url: String) =
        flow {
            val is403 = youTube.is403Url(url)
            if (is403) {
                evictConfirmed403Url(url)
                if (isYouTubeStreamUrl(url) && !isUrlExpiredByQueryParam(url)) {
                    Logger.w("Stream", "Confirmed 403 on unexpired YouTube URL; rotating extractor + visitorData")
                    youTube.invalidateExtractor()
                }
            }
            emit(is403)
        }.flowOn(Dispatchers.IO)

    override suspend fun invalidateFormat(videoId: String) {
        withContext(Dispatchers.IO) {
            val baseId = normalizeBaseVideoId(videoId)
            val isVideoPrefixed = videoId != baseId
            bumpInvalidationEpoch(baseId)
            // Detach any pre-invalidation in-flight playerSingleFlight for this video so the
            // retry immediately starts a fresh extraction with updated extractor/visitor state.
            inFlightMutex.withLock {
                val basePrefix = "$baseId|"
                val rawPrefix = "$videoId|"
                val staleFlightKeys =
                    inFlightPlayers.keys.filter { key ->
                        key.startsWith(basePrefix) || key.startsWith(rawPrefix)
                    }
                staleFlightKeys.forEach { inFlightPlayers.remove(it) }
            }
            var cachedFreshYoutubeUrl: String? = null
            var hadExternalUrl = false
            val removedStreamUrls = mutableListOf<String>()
            streamCacheMutex.withLock {
                val prefix = "$videoId|"
                val keysToRemove = streamUrlCache.keys.filter { it.startsWith(prefix) }
                keysToRemove.forEach { key ->
                    val removed = streamUrlCache.remove(key)
                    if (removed != null) {
                        removedStreamUrls.add(removed.url)
                        if (isYouTubeStreamUrl(removed.url)) {
                            if (cachedFreshYoutubeUrl == null &&
                                !removed.expiresAt.isBefore(now()) &&
                                !isUrlExpiredByQueryParam(removed.url)
                            ) {
                                cachedFreshYoutubeUrl = removed.url
                            }
                        } else {
                            hadExternalUrl = true
                        }
                    }
                }
            }
            removedStreamUrls.forEach { com.maxrave.domain.data.player.HeadChunkCache.remove(it) }
            val (removedNextPlay, removedRecent) =
                recentFormatMutex.withLock {
                    nextPlayHqFormats.remove(videoId) to recentFormats.remove(videoId)
                }
            removedNextPlay?.audioUrl?.let { com.maxrave.domain.data.player.HeadChunkCache.remove(it) }
            removedRecent?.audioUrl?.let { com.maxrave.domain.data.player.HeadChunkCache.remove(it) }
            removedRecent?.videoUrl?.let { com.maxrave.domain.data.player.HeadChunkCache.remove(it) }
            if (removedRecent?.audioUrl?.let { !isYouTubeStreamUrl(it) } == true) {
                hadExternalUrl = true
            }
            val existingFormat = localDataSource.getNewFormat(videoId)
            existingFormat?.audioUrl?.let { com.maxrave.domain.data.player.HeadChunkCache.remove(it) }
            existingFormat?.videoUrl?.let { com.maxrave.domain.data.player.HeadChunkCache.remove(it) }
            if (existingFormat?.audioUrl?.let { !isYouTubeStreamUrl(it) } == true) {
                hadExternalUrl = true
            }
            if (hadExternalUrl) {
                Logger.w("Stream", "Blocking external HQ resolver in session for $videoId after playback failure")
                markHqBlockedInSession(videoId)
            }
            val freshYoutubeCandidateUrl =
                cachedFreshYoutubeUrl
                    ?: removedRecent
                        ?.takeIf { !it.expiredTime.isBefore(now()) && !isUrlExpiredByQueryParam(it.audioUrl) }
                        ?.let { fmt ->
                            listOfNotNull(fmt.audioUrl, fmt.videoUrl).firstOrNull(::isYouTubeStreamUrl)
                        }
                    ?: existingFormat
                        ?.takeIf { !it.expiredTime.isBefore(now()) && !isUrlExpiredByQueryParam(it.audioUrl) }
                        ?.let { fmt ->
                            listOfNotNull(fmt.audioUrl, fmt.videoUrl).firstOrNull(::isYouTubeStreamUrl)
                        }
            val isEmptyVideoSibling =
                isVideoPrefixed &&
                    removedStreamUrls.isEmpty() &&
                    removedRecent == null &&
                    existingFormat?.videoUrl.isNullOrBlank() &&
                    existingFormat?.audioUrl.isNullOrBlank()
            if (!isEmptyVideoSibling) {
                // Invalidate the shared JS cipher decoder + visitorData + client cooldowns immediately when:
                // (a) a fresh, unexpired YouTube URL failed playback (e.g. PO-token bucketed visitorData
                //     that passed byte 0..768 KiB and returned HTTP 403 at >= 768 KiB), OR
                // (b) the same track fails playback repeatedly (>=2 invalidations within 5 min), OR
                // (c) >=3 tracks fail playback across the session within 5 min (cross-track 24h session rot).
                @OptIn(kotlin.time.ExperimentalTime::class)
                val repeatedFailure =
                    recordInvalidationAndShouldRotateExtractor(
                        videoId = videoId,
                        nowMs = kotlin.time.Clock.System.now().toEpochMilliseconds(),
                    )
                if (shouldRotateExtractorOnInvalidation(repeatedFailure, freshYoutubeCandidateUrl)) {
                    Logger.w(
                        "Stream",
                        "Rotating extractor + visitorData for $videoId (repeatedFailure=$repeatedFailure, freshYtUrl=${freshYoutubeCandidateUrl != null})",
                    )
                    youTube.invalidateExtractor()
                }
            }
            existingFormat?.let { format ->
                Logger.d("Stream", "Invalidating cached format for $videoId")
                localDataSource.updateNewFormat(
                    format.copy(
                        audioUrl = null,
                        videoUrl = null,
                        expiredTime = now().plusSeconds(-1),
                    ),
                )
            }
        }
    }

    internal suspend fun recordInvalidationAndShouldRotateExtractor(
        videoId: String,
        nowMs: Long,
    ): Boolean =
        invalidationHistoryMutex.withLock {
            invalidationTracker.recordAndShouldRotate(videoId, nowMs)
        }
}
package com.maxrave.media3.di

import android.app.Activity
import android.content.Context
import android.content.Context.BIND_AUTO_CREATE
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.DatabaseProvider
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultLoadControl.DEFAULT_MAX_BUFFER_MS
import androidx.media3.exoplayer.DefaultLoadControl.DEFAULT_MIN_BUFFER_MS
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.flac.FlacExtractor
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import com.maxrave.common.Config.CANVAS_CACHE
import com.maxrave.common.Config.DOWNLOAD_CACHE
import com.maxrave.common.Config.MAIN_PLAYER
import com.maxrave.common.Config.PLAYER_CACHE
import com.maxrave.common.Config.SERVICE_SCOPE
import com.maxrave.common.MERGING_DATA_TYPE
import com.maxrave.domain.data.player.HeadChunkCache
import com.maxrave.domain.data.player.LiveStreamRegistry
import com.maxrave.domain.extension.now
import com.maxrave.domain.extension.plusSeconds
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.mediaservice.handler.DownloadHandler
import com.maxrave.domain.mediaservice.handler.MediaPlayerHandler
import com.maxrave.domain.mediaservice.player.MediaPlayerInterface
import com.maxrave.domain.repository.CacheRepository
import com.maxrave.domain.repository.HomeRepository
import com.maxrave.domain.repository.LocalPlaylistRepository
import com.maxrave.domain.repository.PlaylistRepository
import com.maxrave.domain.repository.SearchRepository
import com.maxrave.domain.repository.SongRepository
import com.maxrave.domain.repository.StreamRepository
import com.maxrave.logger.Logger
import com.maxrave.media3.cast.CastHandoffManager
import com.maxrave.media3.waveform.WaveformReader
import com.maxrave.media3.cast.CastStreamResolver
import com.maxrave.media3.datasource.ForbiddenStreamUrlTracker
import com.maxrave.media3.exoplayer.AndroidLoadControlConfig
import com.maxrave.media3.exoplayer.CrossfadeExoPlayerAdapter
import com.maxrave.media3.exoplayer.isStreamUrlExpiredByQuery
import com.maxrave.media3.exoplayer.shouldEvictPartialPlayerCacheSpan
import com.maxrave.media3.extension.isFullyCached
import com.maxrave.media3.repository.CacheRepositoryImpl
import com.maxrave.media3.service.SimpleMediaService
import com.maxrave.media3.service.callback.SimpleMediaSessionCallback
import com.maxrave.media3.service.download.DownloadUtils
import com.maxrave.media3.service.mediasourcefactory.LiveStreamAwareLoadErrorHandlingPolicy
import com.maxrave.media3.service.mediasourcefactory.LiveStreamDetectedException
import com.maxrave.media3.service.mediasourcefactory.StreamResolutionFailedException
import com.maxrave.media3.service.mediasourcefactory.MergingMediaSourceFactory
import com.maxrave.media3.service.mediasourcefactory.liveStreamDataSourceFactory
import com.maxrave.media3.utils.CoilBitmapLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import org.koin.android.ext.koin.androidApplication
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.loadKoinModules
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.simpmusic.cast.initCast
import org.simpmusic.cast.wrapWithCastPlayer
import java.net.Proxy
import kotlin.time.Duration.Companion.seconds

/**
 * Required repository first initialization
 */
@UnstableApi
private val mediaServiceModule =
    module {
        // Service
        // CoroutineScope for service
        single<CoroutineScope>(
            createdAtStart = true,
            qualifier = named(SERVICE_SCOPE),
        ) {
            CoroutineScope(Dispatchers.Main + SupervisorJob())
        }
        // Cache
        single<DatabaseProvider>(
            createdAtStart = true,
        ) {
            provideDatabaseProvider(androidContext())
        }
        // Player Cache
        single<SimpleCache>(qualifier = named(PLAYER_CACHE), createdAtStart = true) {
            provideSimpleCache(
                context = androidContext(),
                cacheName = "exoplayer",
                cacheSize = runBlocking { get<DataStoreManager>().maxSongCacheSize.first() },
                databaseProvider = get<DatabaseProvider>(),
            )
        }
        // Download Cache
        single<SimpleCache>(qualifier = named(DOWNLOAD_CACHE), createdAtStart = true) {
            provideSimpleCache(
                context = androidContext(),
                cacheName = "download",
                cacheSize = -1,
                databaseProvider = get<DatabaseProvider>(),
            )
        }
        // Spotify Canvas Cache
        single<SimpleCache>(qualifier = named(CANVAS_CACHE), createdAtStart = true) {
            provideSimpleCache(
                context = androidContext(),
                cacheName = "spotifyCanvas",
                cacheSize = -1,
                databaseProvider = get<DatabaseProvider>(),
            )
        }
        // DownloadUtils
        single<DownloadHandler>(createdAtStart = true) {
            DownloadUtils(
                context = androidContext(),
                playerCache = get(named(PLAYER_CACHE)),
                downloadCache = get(named(DOWNLOAD_CACHE)),
                dataStoreManager = get(),
                databaseProvider = get(),
                streamRepository = get(),
                songRepository = get(),
            )
        }

        // AudioAttributes
        single<AudioAttributes>(createdAtStart = true) {
            provideAudioAttributes()
        }

        single<MergingMediaSourceFactory>(createdAtStart = true) {
            provideMergingMediaSource(
                androidContext(),
                get(named(DOWNLOAD_CACHE)),
                get(named(PLAYER_CACHE)),
                get(),
                get(named(SERVICE_SCOPE)),
                get(),
            )
        }

        single<DefaultRenderersFactory>(createdAtStart = true) {
            provideRendererFactory(androidContext())
        }

        // Player exposed for MediaSession + UI (video rendering via PlayerView/PlayerSurface).
        // The adapter's ForwardingPlayer (delegating to the active ExoPlayer) is wrapped with
        // Cast support in the full build; org.simpmusic.cast no-ops back to the same instance
        // in the FOSS build, so this stays the stable session-level player either way.
        single<Player>(qualifier = named(MAIN_PLAYER)) {
            val adapter = get<MediaPlayerInterface>() as CrossfadeExoPlayerAdapter
            initCast(androidContext())
            wrapWithCastPlayer(androidContext(), adapter.forwardingPlayer)
        }

        // CoilBitmapLoader
        single<CoilBitmapLoader>(createdAtStart = true) {
            provideCoilBitmapLoader(androidContext(), get(named(SERVICE_SCOPE)))
        }

        // Reads a track's audio through the player's own resolving, cache-backed chain, so the
        // waveform costs no second download of what the player streams anyway.
        single<WaveformReader> {
            WaveformReader(
                context = androidContext(),
                dataSourceFactory =
                    provideResolvingDataSourceFactory(
                        provideCacheDataSource(get(named(DOWNLOAD_CACHE)), get(named(PLAYER_CACHE)), androidContext(), provideProxy(get())),
                        get(named(DOWNLOAD_CACHE)),
                        get(named(PLAYER_CACHE)),
                        get(),
                        get(),
                        get(named(SERVICE_SCOPE)),
                    ),
                streamRepository = get(),
            )
        }

        single<MediaPlayerInterface>(createdAtStart = true) {
            CrossfadeExoPlayerAdapter(
                context = androidContext(),
                coroutineScope = get(named(SERVICE_SCOPE)),
                dataStoreManager = get(),
                mediaSourceFactory = get(),
                audioAttributes = get(),
                streamRepository = get(),
                waveformReader = get(),
                playerCache = get(named(PLAYER_CACHE)),
            )
        }

        // Local ↔ Cast receiver handoff. No-op when wrapWithCastPlayer returned the plain
        // ForwardingPlayer (FOSS build or no GMS on the device).
        single<CastHandoffManager>(createdAtStart = true) {
            CastHandoffManager(
                adapter = get<MediaPlayerInterface>() as CrossfadeExoPlayerAdapter,
                sessionPlayer = get(qualifier = named(MAIN_PLAYER)),
                resolver = CastStreamResolver(get(), get()),
                coroutineScope = get(qualifier = named(SERVICE_SCOPE)),
            ).also { it.start() }
        }

        // MediaSession Callback for main player
        single<MediaLibrarySession.Callback>(createdAtStart = true) {
            SimpleMediaSessionCallback(
                androidApplication(),
                get<CoroutineScope>(named(SERVICE_SCOPE)),
                get<MediaPlayerHandler>(),
                get<SearchRepository>(),
                get<SongRepository>(),
                get<LocalPlaylistRepository>(),
                get<PlaylistRepository>(),
                get<HomeRepository>(),
                get<StreamRepository>(),
            )
        }

        single<CacheRepository>(createdAtStart = true) {
            CacheRepositoryImpl(
                playerCache = get(named(PLAYER_CACHE)),
                downloadCache = get(named(DOWNLOAD_CACHE)),
                canvasCache = get(named(CANVAS_CACHE)),
            )
        }
    }

@UnstableApi
private fun provideResolvingDataSourceFactory(
    cacheDataSourceFactory: CacheDataSource.Factory,
    downloadCache: SimpleCache,
    playerCache: SimpleCache,
    dataStoreManager: DataStoreManager,
    streamRepository: StreamRepository,
    coroutineScope: CoroutineScope,
): DataSource.Factory {
    val chunkLength = 10 * 512 * 1024L
    return ResolvingDataSource.Factory(cacheDataSourceFactory) { dataSpec ->
        val mediaId = dataSpec.key ?: error("No media id")
        val videoId = mediaId.removePrefix(MERGING_DATA_TYPE.VIDEO)
        // A live broadcast reached a progressive source that was built before it was known to be
        // live; failing it is what gets the track rebuilt as HLS — see LiveStreamDetectedException.
        if (LiveStreamRegistry.isLive(videoId)) throw LiveStreamDetectedException(videoId)
        Logger.d("Stream", mediaId)
        Logger.d("Stream", mediaId.startsWith(MERGING_DATA_TYPE.VIDEO).toString())
        if (downloadCache.isFullyCached(mediaId, dataSpec.position)) {
            // Only on the first chunk: the subrange below makes the resolver run once per
            // chunk, and updateFormat is a fire-and-forget youTube.player() call with no
            // in-flight dedup, so leaving it ungated would fan out one request per 5 MiB.
            if (dataSpec.position == 0L) {
                coroutineScope.launch(Dispatchers.IO) {
                    streamRepository.updateFormat(
                        if (mediaId.contains(MERGING_DATA_TYPE.VIDEO)) {
                            mediaId.removePrefix(MERGING_DATA_TYPE.VIDEO)
                        } else {
                            mediaId
                        },
                    )
                }
            }
            Logger.d("Stream", "Downloaded $mediaId")
            return@Factory dataSpec.subrange(dataSpec.uriPositionOffset, chunkLength)
        }
        if (playerCache.isFullyCached(mediaId, dataSpec.position)) {
            // See the note above: once per track, not once per chunk.
            if (dataSpec.position == 0L) {
                coroutineScope.launch(Dispatchers.IO) {
                    val isVideo = mediaId.contains(MERGING_DATA_TYPE.VIDEO)
                    val id = if (isVideo) mediaId.removePrefix(MERGING_DATA_TYPE.VIDEO) else mediaId
                    runCatching { streamRepository.updateFormat(id) }
                    preResolveCachedStreamIfNeeded(
                        id = id,
                        isVideo = isVideo,
                        streamRepository = streamRepository,
                        dataStoreManager = dataStoreManager,
                    )
                }
            }
            Logger.d("Stream", "Cached $mediaId")
            // Every byte is on disk right now, so CacheDataSource can serve this chunk
            // without ever reaching upstream, and the bare media id is safe as the URI.
            //
            // It is only safe for ONE chunk though. A bare id has no scheme, so
            // DefaultDataSource routes it to FileDataSource, not to OkHttp — the failure
            // is FileNotFoundException (ERROR_CODE_IO_FILE_NOT_FOUND), which Media3 lists
            // as non-retriable and which CrossfadeExoPlayerAdapter does not recover from
            // either. Meanwhile CacheDataSource.read() walks span to span inside a single
            // open() without consulting this resolver again, so an unbounded DataSpec
            // would stake the whole remaining track on a snapshot taken here: one LRU
            // eviction (precache and downloads write to playerCache concurrently) or one
            // "clear cache" tap mid-song and playback dies with no way back.
            // Capping to chunkLength forces a re-check at every chunk boundary, so a
            // cache that shrinks under us falls back to resolving a real URL.
            return@Factory dataSpec.subrange(dataSpec.uriPositionOffset, chunkLength)
        }
        var dataSpecReturn: DataSpec = dataSpec
        var resolved = false
        var previousHostForMidStream: String? = null
        var previousItagForMidStream: Int? = null
        val completedWithinTimeout =
            runBlocking(Dispatchers.IO) {
                kotlinx.coroutines.withTimeoutOrNull(25_000L) {
            if (mediaId.contains(MERGING_DATA_TYPE.VIDEO)) {
                val id = mediaId.removePrefix(MERGING_DATA_TYPE.VIDEO)
                streamRepository.getNewFormat(id).lastOrNull()?.let {
                    val videoUrl = it.videoUrl
                    if (videoUrl != null && it.expiredTime > now() && !isStreamUrlExpiredByQuery(videoUrl)) {
                        Logger.d("Stream", videoUrl)
                        Logger.d("Stream", "Video from format")
                        val knownForbidden = ForbiddenStreamUrlTracker.isForbidden(videoUrl)
                        val formatFresh = it.expiredTime > now().plusSeconds(120)
                        val is403Url =
                            knownForbidden ||
                                (!formatFresh && (streamRepository.is403Url(videoUrl).firstOrNull() != false))
                        Logger.d("Stream", "is 403 $is403Url (fresh=$formatFresh, known403=$knownForbidden)")
                        if (is403Url) {
                            HeadChunkCache.remove(videoUrl)
                            runCatching { streamRepository.invalidateFormat(id) }
                        } else {
                            if (dataSpec.position == 0L) {
                                runCatching {
                                    val cachedAtStart =
                                        playerCache.getCachedLength(
                                            mediaId,
                                            0L,
                                            AndroidLoadControlConfig.MIN_USEFUL_PARTIAL_CACHE_BYTES,
                                        )
                                    val cachedTotal =
                                        ContentMetadata.getContentLength(playerCache.getContentMetadata(mediaId))
                                    if (shouldEvictPartialPlayerCacheSpan(
                                            cachedBytesAtStart = cachedAtStart,
                                            cachedContentLength = cachedTotal,
                                            expectedContentLength = null,
                                        )
                                    ) {
                                        playerCache.removeResource(mediaId)
                                    }
                                }
                            }
                            dataSpecReturn = dataSpec.withUri(stripConflictingRangeQuery(videoUrl).toUri()).subrange(dataSpec.uriPositionOffset, chunkLength)
                            resolved = true
                            return@withTimeoutOrNull Unit
                        }
                    }
                }
                streamRepository
                    .getStream(
                        dataStoreManager,
                        id,
                        isDownloading = false,
                        isVideo = true,
                    ).lastOrNull()
                    ?.let {
                        Logger.d("Stream", it)
                        Logger.d("Stream", "Video")
                        if (dataSpec.position == 0L) {
                            runCatching {
                                if (playerCache.getCachedSpans(mediaId).isNotEmpty()) {
                                    playerCache.removeResource(mediaId)
                                }
                            }
                        }
                        dataSpecReturn = dataSpec.withUri(stripConflictingRangeQuery(it).toUri()).subrange(dataSpec.uriPositionOffset, chunkLength)
                        resolved = true
                    }
            } else {
                // Mid-song chunk (position > 0): ALWAYS stay on the exact same format/container
                // that started the song — never switch container (WebM <-> MP4 <-> MP3) mid-stream!
                val cachedFormat =
                    if (dataSpec.position > 0L) {
                        streamRepository.getNewFormat(mediaId).lastOrNull()
                    } else {
                        streamRepository.getMatchingNewFormat(mediaId, dataStoreManager)
                    }
                var rejectedCachedFormatFor403 = false
                cachedFormat?.let {
                    val audioUrl = it.audioUrl
                    if (audioUrl != null) {
                        previousHostForMidStream = runCatching { audioUrl.toUri().host?.lowercase() }.getOrNull()
                        previousItagForMidStream = extractItagQueryParam(audioUrl)
                    }
                    if (audioUrl != null && it.expiredTime > now() && !isStreamUrlExpiredByQuery(audioUrl)) {
                        Logger.d("Stream", audioUrl)
                        Logger.d("Stream", "Audio from format")
                        val knownForbidden = ForbiddenStreamUrlTracker.isForbidden(audioUrl)
                        val formatFresh = it.expiredTime > now().plusSeconds(120)
                        val is403Url =
                            knownForbidden ||
                                (!formatFresh && (streamRepository.is403Url(audioUrl).firstOrNull() != false))
                        Logger.d("Stream", "is 403 $is403Url (fresh=$formatFresh, known403=$knownForbidden)")
                        if (is403Url) {
                            rejectedCachedFormatFor403 = true
                            HeadChunkCache.remove(audioUrl)
                            runCatching { streamRepository.invalidateFormat(mediaId) }
                        } else {
                            if (dataSpec.position == 0L) {
                                runCatching {
                                    val cachedAtStart =
                                        playerCache.getCachedLength(
                                            mediaId,
                                            0L,
                                            AndroidLoadControlConfig.MIN_USEFUL_PARTIAL_CACHE_BYTES,
                                        )
                                    val cachedTotal =
                                        ContentMetadata.getContentLength(playerCache.getContentMetadata(mediaId))
                                    if (shouldEvictPartialPlayerCacheSpan(
                                            cachedBytesAtStart = cachedAtStart,
                                            cachedContentLength = cachedTotal,
                                            expectedContentLength = it.contentLength,
                                        )
                                    ) {
                                        playerCache.removeResource(mediaId)
                                    }
                                }
                            }
                            val cleanUrl = stripConflictingRangeQuery(audioUrl)
                            val isExternalCdn = !cleanUrl.contains("googlevideo.com", ignoreCase = true)
                            dataSpecReturn =
                                if (isExternalCdn) {
                                    // Direct external CDN (JioSaavn / Invidious proxy / Audius / SoundCloud):
                                    // stream cleanly without YouTube 5 MiB chunk chopping.
                                    dataSpec.withUri(cleanUrl.toUri())
                                } else {
                                    dataSpec.withUri(cleanUrl.toUri()).subrange(dataSpec.uriPositionOffset, chunkLength)
                                }
                            resolved = true
                            return@withTimeoutOrNull Unit
                        }
                    }
                }
                streamRepository
                    .getStream(
                        dataStoreManager,
                        mediaId,
                        isDownloading = false,
                        isVideo = false,
                    ).lastOrNull()
                    ?.let {
                        Logger.d("Stream", it)
                        Logger.d("Stream", "Audio")
                        val cleanUrl = stripConflictingRangeQuery(it)
                        val isExternalCdn = !cleanUrl.contains("googlevideo.com", ignoreCase = true)
                        if (dataSpec.position > 0L && previousHostForMidStream != null) {
                            val freshHost = runCatching { cleanUrl.toUri().host?.lowercase() }.getOrNull()
                            val prevWasYt = previousHostForMidStream?.contains("googlevideo.com") == true
                            val freshIsYt = freshHost?.contains("googlevideo.com") == true
                            val freshItag = extractItagQueryParam(cleanUrl)
                            val itagChanged =
                                prevWasYt &&
                                    freshIsYt &&
                                    previousItagForMidStream != null &&
                                    freshItag != null &&
                                    previousItagForMidStream != freshItag
                            if (prevWasYt != freshIsYt || (!freshIsYt && freshHost != previousHostForMidStream) || itagChanged) {
                                // Mid-song fallback switched service/container/itag (e.g. WebM 251 -> MP4 140
                                // or YouTube -> JioSaavn): evict incompatible cached spans and throw a retryable
                                // IOException so CrossfadeExoPlayerAdapter cleanly rebuilds the extractor from
                                // scratch at resumePositionMs instead of splicing mismatched byte offsets.
                                runCatching {
                                    if (playerCache.getCachedSpans(mediaId).isNotEmpty()) {
                                        playerCache.removeResource(mediaId)
                                    }
                                }
                                throw java.io.IOException(
                                    "Stream container/itag changed mid-song for $mediaId " +
                                        "(itag $previousItagForMidStream -> $freshItag)",
                                )
                            }
                        }
                        if (dataSpec.position == 0L || cachedFormat == null || rejectedCachedFormatFor403) {
                            // Evict stale partial spans on fresh starts or post-invalidation/403 retries
                            // so a recovery never splices a new stream onto a poisoned 128 KiB span.
                            runCatching {
                                if (playerCache.getCachedSpans(mediaId).isNotEmpty()) {
                                    playerCache.removeResource(mediaId)
                                }
                            }
                        }
                        dataSpecReturn =
                            if (isExternalCdn) {
                                dataSpec.withUri(cleanUrl.toUri())
                            } else {
                                dataSpec.withUri(cleanUrl.toUri()).subrange(dataSpec.uriPositionOffset, chunkLength)
                            }
                        resolved = true
                    }
            }
            Unit
            }
        }
        // getStream above is where a live broadcast is first recognised. Its HLS playlist URL must
        // not be read as a file, so this source fails and the track is rebuilt as HLS.
        if (LiveStreamRegistry.isLive(videoId)) throw LiveStreamDetectedException(videoId)
        if (!resolved) {
            if (completedWithinTimeout == null) {
                Logger.w("Stream", "Stream resolution timed out for $mediaId")
                throw java.net.SocketTimeoutException("Stream resolution timed out for $mediaId")
            }
            Logger.w("Stream", "Failed to resolve stream URL for $mediaId")
            throw StreamResolutionFailedException(mediaId)
        }
        return@Factory dataSpecReturn
    }
}

/**
 * Proactively ensures a fresh non-expiring (> 5 min remaining) stream format is resolved in the
 * background while cached audio plays from `playerCache`, so if later spans are evicted or only
 * partially cached, the YouTube URL is already warm before the cache boundary is reached.
 */
internal suspend fun preResolveCachedStreamIfNeeded(
    id: String,
    isVideo: Boolean,
    streamRepository: StreamRepository,
    dataStoreManager: DataStoreManager,
    minRemainingSeconds: Long = 300L,
) {
    runCatching {
        val existing = streamRepository.getNewFormat(id).lastOrNull()
        val existingUrl = if (isVideo) existing?.videoUrl else existing?.audioUrl
        val hasFreshFormat =
            existingUrl != null &&
                existing != null &&
                existing.expiredTime > now().plusSeconds(minRemainingSeconds) &&
                !isStreamUrlExpiredByQuery(existingUrl, safetyMarginSec = minRemainingSeconds)
        if (!hasFreshFormat) {
            Logger.d("Stream", "Pre-resolving fresh stream in background for cached $id (isVideo=$isVideo)")
            streamRepository
                .getStream(
                    dataStoreManager,
                    id,
                    isDownloading = false,
                    isVideo = isVideo,
                ).lastOrNull()
        }
    }.onFailure { e ->
        Logger.d("Stream", "Background pre-resolve skipped for $id: ${e.message}")
    }
}

// Restored from v2.6.65 golden playback: explicit fast extractors avoid DefaultExtractorsFactory
// probing 15+ unrelated container formats on byte 0 (adds Mp3Extractor for external fallbacks).
@UnstableApi
private fun provideExtractorFactory(): ExtractorsFactory =
    ExtractorsFactory {
        arrayOf(
            MatroskaExtractor(DefaultSubtitleParserFactory()),
            FragmentedMp4Extractor(DefaultSubtitleParserFactory()),
            Mp4Extractor(DefaultSubtitleParserFactory()),
            FlacExtractor(FlacExtractor.FLAG_DISABLE_ID3_METADATA),
            Mp3Extractor(Mp3Extractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING),
        )
    }

@UnstableApi
private fun provideMediaSourceFactory(
    context: Context,
    downloadCache: SimpleCache,
    playerCache: SimpleCache,
    streamRepository: StreamRepository,
    dataStoreManager: DataStoreManager,
    coroutineScope: CoroutineScope,
): DefaultMediaSourceFactory =
    DefaultMediaSourceFactory(
        provideResolvingDataSourceFactory(
            provideCacheDataSource(
                downloadCache,
                playerCache,
                context,
                provideProxy(dataStoreManager),
            ),
            downloadCache,
            playerCache,
            dataStoreManager,
            streamRepository,
            coroutineScope,
        ),
        provideExtractorFactory(),
    ).setLoadErrorHandlingPolicy(LiveStreamAwareLoadErrorHandlingPolicy())

/** The proxy the user configured, for every HTTP source the player opens. */
internal fun provideProxy(dataStoreManager: DataStoreManager): Proxy? =
    dataStoreManager.getJVMProxy()?.let {
        Proxy(
            when (it.type) {
                DataStoreManager.ProxyType.PROXY_TYPE_HTTP -> Proxy.Type.HTTP
                DataStoreManager.ProxyType.PROXY_TYPE_SOCKS -> Proxy.Type.SOCKS
            },
            java.net.InetSocketAddress(it.host, it.port),
        )
    }

/**
 * HLS for live broadcasts. The playlist placeholder is resolved through the same getStream every
 * other track uses, which answers with the broadcast's HLS playlist once it knows the video is live.
 */
@UnstableApi
private fun provideLiveStreamMediaSourceFactory(
    context: Context,
    streamRepository: StreamRepository,
    dataStoreManager: DataStoreManager,
): HlsMediaSource.Factory =
    HlsMediaSource.Factory(
        liveStreamDataSourceFactory(provideHttpDataSourceFactory(context, provideProxy(dataStoreManager))) { videoId ->
            runBlocking(Dispatchers.IO) {
                kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                    streamRepository
                        .getStream(
                            dataStoreManager,
                            videoId,
                            isDownloading = false,
                            isVideo = false,
                        ).lastOrNull()
                }
            }
        },
    )

@OptIn(UnstableApi::class)
private fun provideMergingMediaSource(
    context: Context,
    downloadCache: SimpleCache,
    playerCache: SimpleCache,
    streamRepository: StreamRepository,
    coroutineScope: CoroutineScope,
    dataStoreManager: DataStoreManager,
): MergingMediaSourceFactory =
    MergingMediaSourceFactory(
        provideMediaSourceFactory(
            context,
            downloadCache,
            playerCache,
            streamRepository,
            dataStoreManager,
            coroutineScope,
        ),
        provideLiveStreamMediaSourceFactory(context, streamRepository, dataStoreManager),
        dataStoreManager,
        context,
        downloadCache,
    )

@UnstableApi
private fun provideRendererFactory(context: Context): DefaultRenderersFactory =
    object : DefaultRenderersFactory(context) {
        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean,
        ): AudioSink =
            DefaultAudioSink
                .Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessorChain(
                    DefaultAudioSink.DefaultAudioProcessorChain(
                        emptyArray(),
                        SilenceSkippingAudioProcessor(
                            2_000_000,
                            20_000f / 2_000_000f,
                            2_000_000,
                            0,
                            256,
                        ),
                        SonicAudioProcessor(),
                    ),
                ).build()
    }

@UnstableApi
private fun provideCacheDataSource(
    downloadCache: SimpleCache,
    playerCache: SimpleCache,
    context: Context,
    proxy: Proxy? = null,
): CacheDataSource.Factory =
    CacheDataSource
        .Factory()
        .setCache(downloadCache)
        .setUpstreamDataSourceFactory(
            CacheDataSource
                .Factory()
                .setCache(playerCache)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                .setUpstreamDataSourceFactory(
                    com.maxrave.media3.datasource.HeadChunkDataSource.Factory(
                        provideHttpDataSourceFactory(context, proxy),
                    ),
                ),
        ).setCacheWriteDataSinkFactory(null)
        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

private val RANGE_QUERY_REGEX = Regex("([?&])range=[^&]*(&?)", RegexOption.IGNORE_CASE)
private val CLIENT_QUERY_REGEX = Regex("[?&]c=([^&]+)", RegexOption.IGNORE_CASE)
private val ITAG_QUERY_REGEX = Regex("[?&]itag=(\\d+)", RegexOption.IGNORE_CASE)

internal fun extractItagQueryParam(url: String): Int? =
    ITAG_QUERY_REGEX.find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()

/**
 * Removes all `&range=...` query parameters from progressive `googlevideo.com` URLs before Media3
 * attaches its own `DataSpec.subrange(...)` (`Range: bytes=...` HTTP header), so chunk boundaries
 * and seeks never carry a conflicting URL `range=` parameter alongside the HTTP `Range` header.
 */
internal fun stripConflictingRangeQuery(url: String): String {
    if (!url.contains("range=", ignoreCase = true) || url.contains(".m3u8", ignoreCase = true) || url.contains(".mpd", ignoreCase = true)) {
        return url
    }
    var current = url
    while (true) {
        val next =
            RANGE_QUERY_REGEX.replace(current) { match ->
                val leading = match.groupValues[1]
                val trailing = match.groupValues[2]
                when {
                    leading == "?" && trailing == "&" -> "?"
                    leading == "&" && trailing == "&" -> "&"
                    else -> ""
                }
            }
        if (next == current) break
        current = next
    }
    return current.trimEnd('?', '&')
}

internal fun userAgentForStreamUrl(url: String): String {
    if (!url.contains("googlevideo.com", ignoreCase = true)) {
        return "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"
    }
    val client = CLIENT_QUERY_REGEX.find(url)?.groupValues?.getOrNull(1)?.uppercase()
    return when (client) {
        "VISIONOS" -> "com.google.visionos.youtube/1.04(RealityDevice17,1; U; CPU visionOS 26_6_0 like Mac OS X; US)"
        "ANDROID" -> "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip"
        "ANDROID_VR" -> "com.google.android.apps.youtube.vr.oculus/1.62.27 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
        "ANDROID_MUSIC" -> "com.google.android.apps.youtube.music/7.27.52 (Linux; U; Android 11) gzip"
        "IOS" -> "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
        "TVHTML5_SIMPLY_EMBEDDED_PLAYER" -> "Mozilla/5.0 (PlayStation; PlayStation 4/12.00) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/15.4 Safari/605.1.15"
        "TVHTML5" -> "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version"
        "MWEB" -> "Mozilla/5.0 (iPad; CPU OS 16_7_10 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.6 Mobile/15E148 Safari/604.1,gzip(gfe)"
        else -> "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"
    }
}

/**
 * Returns `(Origin, Referer)` for browser-based YouTube clients on `googlevideo.com`, or `null`
 * for native clients (`VISIONOS`, `IOS`, `ANDROID`, `ANDROID_VR`, `ANDROID_MUSIC`, `TVHTML5*`)
 * and non-YouTube URLs so native clients never send mismatched web `Origin`/`Referer` headers.
 */
internal fun streamOriginRefererForUrl(url: String): Pair<String, String>? {
    if (!url.contains("googlevideo.com", ignoreCase = true)) return null
    val client = CLIENT_QUERY_REGEX.find(url)?.groupValues?.getOrNull(1)?.uppercase() ?: return null
    return when (client) {
        "WEB_REMIX" -> "https://music.youtube.com" to "https://music.youtube.com/"
        "WEB", "WEB_EMBEDDED_PLAYER" -> "https://www.youtube.com" to "https://www.youtube.com/"
        "MWEB" -> "https://m.youtube.com" to "https://m.youtube.com/"
        else -> null
    }
}

internal fun applyStreamRequestHeaders(request: okhttp3.Request): okhttp3.Request {
    val urlStr = request.url.toString()
    val ua = userAgentForStreamUrl(urlStr)
    val builder = request.newBuilder().header("User-Agent", ua)
    if (urlStr.contains("googlevideo.com", ignoreCase = true)) {
        // Never leak cookies onto googlevideo.com media requests (can trigger 403/IP-cookie mismatch).
        builder.removeHeader("Cookie")
        val originReferer = streamOriginRefererForUrl(urlStr)
        if (originReferer != null) {
            builder.header("Origin", originReferer.first)
            builder.header("Referer", originReferer.second)
        } else {
            builder.removeHeader("Origin")
            builder.removeHeader("Referer")
        }
    }
    return builder.build()
}

/**
 * Shared OkHttpClient builder for both playback (`Media3ServiceModule`) and offline downloads
 * (`DownloadUtils`): enforces client-matched `User-Agent`, web-only `Origin`/`Referer`, no
 * `Cookie` on `googlevideo.com` (including across 302 redirects), and immediately blacklists any
 * URL that returns HTTP 403/410 in [ForbiddenStreamUrlTracker].
 */
internal fun buildStreamOkHttpClient(proxy: Proxy?): OkHttpClient =
    com.maxrave.ktorext.FastOkHttpPool
        .applyFastConfig(
            OkHttpClient
                .Builder()
                .connectTimeout(30.seconds)
                .readTimeout(30.seconds)
                .addInterceptor { chain ->
                    val req = applyStreamRequestHeaders(chain.request())
                    val response = chain.proceed(req)
                    if (response.code == 403 || response.code == 410) {
                        val origUrl = req.url.toString()
                        val finalUrl = response.request.url.toString()
                        ForbiddenStreamUrlTracker.markForbidden(origUrl)
                        HeadChunkCache.remove(origUrl)
                        if (finalUrl != origUrl) {
                            ForbiddenStreamUrlTracker.markForbidden(finalUrl)
                            HeadChunkCache.remove(finalUrl)
                        }
                    }
                    response
                }.addNetworkInterceptor { chain ->
                    chain.proceed(applyStreamRequestHeaders(chain.request()))
                }.proxy(
                    proxy,
                ),
        ).build()

/** The network underneath every player source: OkHttp behind the user's proxy, with client-matched User-Agent. */
@UnstableApi
private fun provideHttpDataSourceFactory(
    context: Context,
    proxy: Proxy?,
): DataSource.Factory =
    DefaultDataSource.Factory(
        context,
        OkHttpDataSource.Factory(buildStreamOkHttpClient(proxy)),
    )

@UnstableApi
private fun provideLoadControl(): LoadControl =
    DefaultLoadControl
        .Builder()
        .setBufferDurationsMs(
            // Buffer up to 4 minutes ahead (typically the entire song) so Wi-Fi/data dropouts play straight through.
            AndroidLoadControlConfig.MIN_BUFFER_MS,
            AndroidLoadControlConfig.MAX_BUFFER_MS,
            // bufferForPlaybackMs=
            AndroidLoadControlConfig.BUFFER_FOR_PLAYBACK_MS,
            // bufferForPlaybackAfterRebufferMs=
            AndroidLoadControlConfig.BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
        ).setBackBuffer(AndroidLoadControlConfig.BACK_BUFFER_MS, true)
        .setPrioritizeTimeOverSizeThresholds(true)
        .build()

@UnstableApi
private fun provideAudioAttributes(): AudioAttributes =
    AudioAttributes
        .Builder()
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .setUsage(C.USAGE_MEDIA)
        .setSpatializationBehavior(C.SPATIALIZATION_BEHAVIOR_NEVER)
        .build()

@UnstableApi
private fun provideDatabaseProvider(context: Context) = StandaloneDatabaseProvider(context)

@UnstableApi
private fun provideSimpleCache(
    context: Context,
    cacheName: String,
    cacheSize: Int = -1,
    databaseProvider: DatabaseProvider,
) = SimpleCache(
    context.filesDir.resolve(cacheName),
    when (cacheSize) {
        -1 -> NoOpCacheEvictor()
        else -> LeastRecentlyUsedCacheEvictor(cacheSize * 1024 * 1024L)
    },
    databaseProvider,
)

@UnstableApi
private fun provideCoilBitmapLoader(
    context: Context,
    coroutineScope: CoroutineScope,
): CoilBitmapLoader = CoilBitmapLoader(context, coroutineScope)

@OptIn(UnstableApi::class)
fun loadMediaService() {
    loadKoinModules(mediaServiceModule)
}

@OptIn(UnstableApi::class)
fun startService(
    context: Context,
    serviceConnection: ServiceConnection,
) {
    val intent = Intent(context, SimpleMediaService::class.java)
    try {
        context.startService(intent)
    } catch (e: IllegalStateException) {
        // BackgroundServiceStartNotAllowedException (Android 12+)
        ContextCompat.startForegroundService(context, intent)
    }
    context.bindService(intent, serviceConnection, BIND_AUTO_CREATE)
    Logger.d("Service", "Service started")
}

@OptIn(UnstableApi::class)
fun stopService(context: Context) {
    context.stopService(Intent(context, SimpleMediaService::class.java))
}

@OptIn(UnstableApi::class)
fun setServiceActivitySession(
    context: Context,
    cls: Class<out Activity>,
    musicService: IBinder?,
) {
    (musicService as? SimpleMediaService.MusicBinder)?.setActivitySession(context, cls)
}
package com.maxrave.data.repository

import com.maxrave.data.db.datasource.LocalDataSource
import com.maxrave.domain.data.model.home.CombinedMix
import com.maxrave.domain.data.model.home.CombinedMixBuilder
import com.maxrave.domain.data.model.home.CombinedMixSeed
import com.maxrave.domain.data.model.home.MixSource
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.repository.CombinedMixRepository
import com.maxrave.domain.repository.SearchRepository
import com.maxrave.domain.repository.SpotifyLibraryRepository
import com.maxrave.domain.utils.Resource
import com.maxrave.domain.utils.SpotifyTrackMatcher
import com.maxrave.kotlinytmusicscraper.YouTube
import com.maxrave.kotlinytmusicscraper.models.SongItem
import com.maxrave.kotlinytmusicscraper.models.WatchEndpoint
import com.maxrave.logger.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock

private const val TAG = "CombinedMixRepo"
private const val CACHE_KEY = "combined_mixes_cache_v1"
private const val CACHE_TTL_MS = 2 * 60 * 60 * 1000L
private const val MAX_SPOTIFY_RESOLVES = 18
private const val MAX_RADIO_SEEDS = 6

internal class CombinedMixRepositoryImpl(
    private val localDataSource: LocalDataSource,
    private val spotifyLibraryRepository: SpotifyLibraryRepository,
    private val searchRepository: SearchRepository,
    private val dataStoreManager: DataStoreManager,
    private val youTube: YouTube,
) : CombinedMixRepository {
    @Serializable
    private data class CachedMixBundle(
        val generatedAtMs: Long,
        val mixes: List<CombinedMix>,
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val mutex = Mutex()
    private var memoryCache: CachedMixBundle? = null

    override fun getCombinedMixes(forceRefresh: Boolean): Flow<List<CombinedMix>> =
        flow {
            val now = Clock.System.now().toEpochMilliseconds()
            val cached = readCache()
            if (cached != null && cached.mixes.isNotEmpty()) {
                registerMixTracks(cached.mixes)
                emit(cached.mixes)
                if (!forceRefresh && now - cached.generatedAtMs < CACHE_TTL_MS) {
                    return@flow
                }
            }

            val fresh =
                runCatching { buildFreshMixes(now) }
                    .onFailure { Logger.w(TAG, "Combined mix build failed: ${it.message}") }
                    .getOrNull()
                    .orEmpty()

            if (fresh.isNotEmpty()) {
                registerMixTracks(fresh)
                writeCache(CachedMixBundle(generatedAtMs = now, mixes = fresh))
                emit(fresh)
            } else if (cached == null) {
                emit(emptyList())
            }
        }.flowOn(Dispatchers.IO)

    override suspend fun getMixById(id: String): CombinedMix? =
        readCache()?.mixes?.firstOrNull { it.id == id }?.also { mix ->
            registerMixTracks(listOf(mix))
        }

    private fun registerMixTracks(mixes: List<CombinedMix>) {
        val tracks = mixes.flatMap { mix -> mix.tracks.map { it.toTrack() } }
        com.maxrave.domain.data.player.TrackMetadataRegistry.putAll(tracks)
    }

    private suspend fun buildFreshMixes(nowMs: Long): List<CombinedMix> =
        coroutineScope {
            // 1. Gather YouTube local listening history (most played, recent, liked).
            val mostPlayed = runCatching { localDataSource.getMostPlayedSongs().firstOrNull().orEmpty() }.getOrDefault(emptyList())
            val likedSongs = runCatching { localDataSource.getLikedSongs(limit = 80, offset = 0) }.getOrDefault(emptyList())
            val recentSongs = runCatching { localDataSource.getAllSongs(limit = 60) }.getOrDefault(emptyList())

            val seeds = mutableListOf<CombinedMixSeed>()
            val localByKey = mutableMapOf<String, String>()

            mostPlayed.take(40).forEachIndexed { idx, song ->
                val seed =
                    CombinedMixSeed(
                        videoId = song.videoId,
                        title = song.title,
                        artists = song.artistName.orEmpty().filter { it.isNotBlank() },
                        albumName = song.albumName,
                        thumbnailUrl = song.thumbnails,
                        durationSeconds = song.durationSeconds,
                        source = MixSource.YOUTUBE,
                        weight = (2.8 - idx * 0.04).coerceAtLeast(1.0) + (song.totalPlayTime / 600_000.0).coerceAtMost(1.5),
                        isLiked = song.liked,
                    )
                seeds.add(seed)
                localByKey[CombinedMixBuilder.normalizeTrackKey(song.title, seed.artists)] = song.videoId
            }

            likedSongs.take(40).forEach { song ->
                val seed =
                    CombinedMixSeed(
                        videoId = song.videoId,
                        title = song.title,
                        artists = song.artistName.orEmpty().filter { it.isNotBlank() },
                        albumName = song.albumName,
                        thumbnailUrl = song.thumbnails,
                        durationSeconds = song.durationSeconds,
                        source = MixSource.YOUTUBE,
                        weight = 1.9,
                        isLiked = true,
                    )
                seeds.add(seed)
                localByKey.putIfAbsent(CombinedMixBuilder.normalizeTrackKey(song.title, seed.artists), song.videoId)
            }

            recentSongs.take(40).forEach { song ->
                val seed =
                    CombinedMixSeed(
                        videoId = song.videoId,
                        title = song.title,
                        artists = song.artistName.orEmpty().filter { it.isNotBlank() },
                        albumName = song.albumName,
                        thumbnailUrl = song.thumbnails,
                        durationSeconds = song.durationSeconds,
                        source = MixSource.YOUTUBE,
                        weight = 1.2,
                        isLiked = song.liked,
                    )
                seeds.add(seed)
                localByKey.putIfAbsent(CombinedMixBuilder.normalizeTrackKey(song.title, seed.artists), song.videoId)
            }

            // 2. Gather Spotify signals (live API recently played / top tracks + synced playlists).
            val spotifySeeds = runCatching { spotifyLibraryRepository.getSpotifyListeningSeeds() }.getOrDefault(emptyList())
            val unresolvedSpotify = mutableListOf<com.maxrave.domain.repository.SpotifyListeningSeed>()

            for (sp in spotifySeeds) {
                val spId = sp.spotifyId
                val localVideoId =
                    if (spId?.startsWith("local:") == true) {
                        spId.removePrefix("local:")
                    } else {
                        localByKey[CombinedMixBuilder.normalizeTrackKey(sp.title, sp.artists)]
                    }
                if (CombinedMixBuilder.isPlayableVideoId(localVideoId)) {
                    seeds.add(
                        CombinedMixSeed(
                            videoId = localVideoId,
                            spotifyId = sp.spotifyId,
                            title = sp.title,
                            artists = sp.artists,
                            albumName = sp.albumName,
                            thumbnailUrl = sp.thumbnailUrl,
                            durationSeconds = (sp.durationMs / 1000L).toInt(),
                            source = MixSource.SPOTIFY,
                            weight = sp.weight,
                            isLiked = sp.isLiked,
                        ),
                    )
                } else {
                    unresolvedSpotify.add(sp)
                }
            }

            // 3. Resolve top unmatched Spotify tracks to playable YouTube videoIds (fast & bounded).
            if (unresolvedSpotify.isNotEmpty()) {
                val sem = Semaphore(4)
                val resolved =
                    unresolvedSpotify
                        .sortedByDescending { it.weight }
                        .distinctBy { CombinedMixBuilder.normalizeTrackKey(it.title, it.artists) }
                        .take(MAX_SPOTIFY_RESOLVES)
                        .map { sp ->
                            async {
                                sem.withPermit {
                                    withTimeoutOrNull(4_000L) {
                                        val query = "${sp.title} ${sp.artists.firstOrNull().orEmpty()}".trim()
                                        val candidates =
                                            when (val res = searchRepository.getSearchDataSong(query).firstOrNull()) {
                                                is Resource.Success -> res.data.orEmpty()
                                                else -> emptyList()
                                            }
                                        val best =
                                            SpotifyTrackMatcher.selectBestCandidate(
                                                targetTitle = sp.title,
                                                targetArtists = sp.artists,
                                                targetDurationMs = sp.durationMs,
                                                candidates = candidates,
                                            ) ?: return@withTimeoutOrNull null
                                        CombinedMixSeed(
                                            videoId = best.videoId,
                                            spotifyId = sp.spotifyId,
                                            title = best.title?.ifBlank { sp.title } ?: sp.title,
                                            artists = best.artists?.map { it.name }.orEmpty().ifEmpty { sp.artists },
                                            albumName = best.album?.name ?: sp.albumName,
                                            thumbnailUrl = best.thumbnails?.lastOrNull()?.url ?: sp.thumbnailUrl,
                                            durationSeconds = best.durationSeconds ?: 0,
                                            source = MixSource.SPOTIFY,
                                            weight = sp.weight,
                                            isLiked = sp.isLiked,
                                        )
                                    }
                                }
                            }
                        }.awaitAll()
                        .filterNotNull()
                seeds.addAll(resolved)
            }

            if (seeds.isEmpty()) return@coroutineScope emptyList()

            // 4. Pick balanced top seeds from both YouTube and Spotify for related radio expansion.
            val ytTop =
                seeds
                    .filter { it.source == MixSource.YOUTUBE && !it.videoId.isNullOrBlank() }
                    .sortedByDescending { it.weight }
                    .distinctBy { it.videoId }
                    .take(MAX_RADIO_SEEDS / 2)
            val spTop =
                seeds
                    .filter { it.source == MixSource.SPOTIFY && !it.videoId.isNullOrBlank() }
                    .sortedByDescending { it.weight }
                    .distinctBy { it.videoId }
                    .take(MAX_RADIO_SEEDS / 2)
            val radioSeeds = (ytTop + spTop).distinctBy { it.videoId }

            val radioSem = Semaphore(3)
            val relatedBySeedVideoId =
                radioSeeds
                    .map { seed ->
                        async {
                            val vid = seed.videoId ?: return@async null
                            radioSem.withPermit {
                                withTimeoutOrNull(4_500L) {
                                    youTube
                                        .next(WatchEndpoint(videoId = vid))
                                        .getOrNull()
                                        ?.items
                                        ?.filterIsInstance<SongItem>()
                                        ?.filter { it.id != vid && it.id.isNotBlank() }
                                        ?.take(12)
                                        ?.map { item ->
                                            CombinedMixSeed(
                                                videoId = item.id,
                                                title = item.title,
                                                artists = item.artists.map { it.name }.filter { it.isNotBlank() },
                                                albumName = item.album?.name,
                                                thumbnailUrl = item.thumbnail,
                                                durationSeconds = item.duration ?: 0,
                                                source = seed.source,
                                                weight = 0.9,
                                                isDiscovery = true,
                                            )
                                        }?.let { vid to it }
                                }
                            }
                        }
                    }.awaitAll()
                    .filterNotNull()
                    .toMap()

            CombinedMixBuilder.buildMixes(
                seeds = seeds,
                relatedBySeedVideoId = relatedBySeedVideoId,
                nowMs = nowMs,
            )
        }

    private suspend fun readCache(): CachedMixBundle? =
        mutex.withLock {
            memoryCache?.let { return@withLock it }
            val raw = dataStoreManager.getString(CACHE_KEY).firstOrNull().orEmpty()
            if (raw.isBlank()) return@withLock null
            runCatching { json.decodeFromString<CachedMixBundle>(raw) }
                .getOrNull()
                ?.also { memoryCache = it }
        }

    private suspend fun writeCache(bundle: CachedMixBundle) =
        mutex.withLock {
            memoryCache = bundle
            runCatching { dataStoreManager.putString(CACHE_KEY, json.encodeToString(bundle)) }
        }
}

package com.maxrave.data.repository

import com.maxrave.data.db.datasource.LocalDataSource
import com.maxrave.data.extension.getFullDataFromDB
import com.maxrave.data.mapping.toListTrack
import com.maxrave.data.mapping.toTrack
import com.maxrave.data.mapping.toYouTubeWatchEndpoint
import com.maxrave.data.parser.parseLibraryPlaylist
import com.maxrave.data.parser.parseNextLibraryPlaylist
import com.maxrave.data.parser.parsePlaylistData
import com.maxrave.domain.data.entities.ArtistEntity
import com.maxrave.domain.data.entities.PlaylistEntity
import com.maxrave.domain.data.entities.SetVideoIdEntity
import com.maxrave.domain.data.entities.SongEntity
import com.maxrave.domain.data.entities.YourYouTubePlaylistList
import com.maxrave.domain.data.model.browse.album.Track
import com.maxrave.domain.data.model.browse.playlist.Author
import com.maxrave.domain.data.model.browse.playlist.PlaylistBrowse
import com.maxrave.domain.data.model.searchResult.playlists.PlaylistsResult
import com.maxrave.domain.data.model.searchResult.songs.Thumbnail
import com.maxrave.domain.data.type.ChartItem
import com.maxrave.domain.data.type.PlaylistType
import com.maxrave.domain.extension.now
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.repository.PlaylistRepository
import com.maxrave.domain.utils.Resource
import com.maxrave.domain.utils.isRadioMix
import com.maxrave.domain.utils.isRadioQueueId
import com.maxrave.domain.utils.toTrack
import com.maxrave.kotlinytmusicscraper.YouTube
import com.maxrave.kotlinytmusicscraper.models.MusicShelfRenderer
import com.maxrave.kotlinytmusicscraper.models.SongItem
import com.maxrave.kotlinytmusicscraper.models.WatchEndpoint
import com.maxrave.kotlinytmusicscraper.pages.NextPage
import com.maxrave.kotlinytmusicscraper.parser.getPlaylistContinuation
import com.maxrave.kotlinytmusicscraper.parser.getPlaylistRadioEndpoint
import com.maxrave.kotlinytmusicscraper.parser.getPlaylistShuffleEndpoint
import com.maxrave.logger.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDateTime

internal class PlaylistRepositoryImpl(
    private val dataStoreManager: DataStoreManager,
    private val localDataSource: LocalDataSource,
    private val youTube: YouTube,
) : PlaylistRepository {
    override fun getAllPlaylists(limit: Int): Flow<List<PlaylistEntity>> =
        flow {
            emit(localDataSource.getAllPlaylists(limit))
        }.flowOn(Dispatchers.IO)

    override fun getPlaylist(id: String): Flow<PlaylistEntity?> =
        flow {
            emit(localDataSource.getPlaylist(id))
        }.flowOn(Dispatchers.IO)

    override fun getLikedPlaylists(): Flow<List<PlaylistEntity>> =
        flow {
            emit(
                getFullDataFromDB { limit, offset ->
                    localDataSource.getLikedPlaylists(limit, offset)
                },
            )
        }.flowOn(Dispatchers.IO)

    override suspend fun insertPlaylist(playlistEntity: PlaylistEntity) =
        withContext(Dispatchers.IO) { localDataSource.insertPlaylist(playlistEntity) }

    override suspend fun insertAndReplacePlaylist(playlistEntity: PlaylistEntity) =
        withContext(Dispatchers.IO) {
            val oldPlaylist = getPlaylist(playlistEntity.id).firstOrNull()
            if (oldPlaylist != null) {
                localDataSource.insertAndReplacePlaylist(
                    playlistEntity.copy(
                        downloadState = oldPlaylist.downloadState,
                        liked = oldPlaylist.liked,
                    ),
                )
            } else {
                localDataSource.insertAndReplacePlaylist(playlistEntity)
            }
        }

    override suspend fun insertRadioPlaylist(playlistEntity: PlaylistEntity) =
        withContext(Dispatchers.IO) { localDataSource.insertRadioPlaylist(playlistEntity) }

    override suspend fun updatePlaylistLiked(
        playlistId: String,
        likeStatus: Int,
    ) = withContext(Dispatchers.IO) {
        localDataSource.updatePlaylistLiked(
            likeStatus,
            playlistId,
        )
    }

    override suspend fun updatePlaylistInLibrary(
        inLibrary: LocalDateTime,
        playlistId: String,
    ) = withContext(Dispatchers.IO) {
        localDataSource.updatePlaylistInLibrary(
            inLibrary,
            playlistId,
        )
    }

    override suspend fun updatePlaylistDownloadState(
        playlistId: String,
        downloadState: Int,
    ) = withContext(Dispatchers.IO) {
        localDataSource.updatePlaylistDownloadState(
            downloadState,
            playlistId,
        )
    }

    override fun getAllDownloadedPlaylist(): Flow<List<PlaylistType>> =
        flow { emit(localDataSource.getAllDownloadedPlaylist()) }.flowOn(Dispatchers.IO)

    override fun getAllDownloadingPlaylist(): Flow<List<PlaylistType>> =
        flow { emit(localDataSource.getAllDownloadingPlaylist()) }.flowOn(Dispatchers.IO)

    private suspend fun insertSetVideoId(setVideoId: SetVideoIdEntity) = withContext(Dispatchers.IO) { localDataSource.insertSetVideoId(setVideoId) }

    override fun getRadio(
        radioId: String,
        defaultDescription: String,
        radioString: String,
        viewString: String,
        originalTrack: SongEntity?,
        artist: ArtistEntity?,
    ): Flow<Resource<Pair<PlaylistBrowse, String?>>> =
        if (radioId.isRadioMix()) {
            getRDATRadioData(radioId, viewString)
        } else {
            flow {
                val bareRadioId = radioId.removePrefix("VL")
                try {
                    val initialResult =
                        youTube.next(endpoint = WatchEndpoint(playlistId = bareRadioId)).let { res ->
                            val items = res.getOrNull()?.items.orEmpty()
                            if (items.isNotEmpty()) {
                                res
                            } else {
                                youTube.next(endpoint = WatchEndpoint(playlistId = bareRadioId, params = "wAEB"))
                            }
                        }
                    initialResult
                        .onSuccess { next ->
                            Logger.w("Radio", "Title: ${next.title}")
                            val data: ArrayList<SongItem> = arrayListOf()
                            data.addAll(next.items)
                            var continuation = next.continuation
                            Logger.w("Radio", "data: ${data.size}")
                            var count = 0
                            while (continuation != null && count < 3) {
                                youTube
                                    .next(
                                        endpoint = WatchEndpoint(playlistId = bareRadioId),
                                        continuation = continuation,
                                    ).onSuccess { nextContinue ->
                                        data.addAll(nextContinue.items)
                                        continuation = nextContinue.continuation
                                        if (data.size >= 50) {
                                            count = 3
                                        }
                                        Logger.w("Radio", "data: ${data.size}")
                                        count++
                                    }.onFailure {
                                        count = 3
                                    }
                            }
                            val listTrackResult = data.toListTrack()
                            if (originalTrack != null) {
                                listTrackResult.add(0, originalTrack.toTrack())
                            }
                            if (listTrackResult.isEmpty()) {
                                emit(Resource.Error<Pair<PlaylistBrowse, String?>>("No playable tracks found"))
                                return@onSuccess
                            }
                            Logger.w("Repository", "data: ${data.size}")
                            val resolvedTitle =
                                when {
                                    !originalTrack?.title.isNullOrBlank() -> "${originalTrack?.title} $radioString"
                                    !artist?.name.isNullOrBlank() -> "${artist?.name} $radioString"
                                    !next.title.isNullOrBlank() -> next.title!!
                                    else -> "Mix"
                                }
                            val fallbackThumb =
                                originalTrack?.thumbnails
                                    ?: artist?.thumbnails
                                    ?: listTrackResult.firstOrNull()?.thumbnails?.lastOrNull()?.url
                                    ?: ""
                            val playlistBrowse =
                                PlaylistBrowse(
                                    author = Author(id = "", name = "YouTube Music"),
                                    description = defaultDescription,
                                    duration = "",
                                    durationSeconds = 0,
                                    id = bareRadioId,
                                    privacy = "PRIVATE",
                                    thumbnails = listOf(Thumbnail(544, fallbackThumb, 544)),
                                    title = resolvedTitle,
                                    trackCount = listTrackResult.size,
                                    tracks = listTrackResult,
                                    year = now().year.toString(),
                                )
                            Logger.w("Repository", "playlistBrowse: $playlistBrowse")
                            emit(Resource.Success<Pair<PlaylistBrowse, String?>>(Pair(playlistBrowse, continuation)))
                        }.onFailure { exception ->
                            if (exception is kotlinx.coroutines.CancellationException) throw exception
                            exception.printStackTrace()
                            emit(Resource.Error<Pair<PlaylistBrowse, String?>>(exception.message ?: "Failed to load mix"))
                        }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Logger.e("Radio", "getRadio failed for $radioId: ${e.message}")
                    emit(Resource.Error<Pair<PlaylistBrowse, String?>>(e.message ?: "Failed to load mix"))
                }
            }.flowOn(Dispatchers.IO)
        }

    private fun extractPlaylistHeader(result: com.maxrave.kotlinytmusicscraper.models.response.BrowseResponse): Any? =
        result.header?.musicDetailHeaderRenderer
            ?: result.header?.musicEditablePlaylistDetailHeaderRenderer
            ?: result.contents
                ?.twoColumnBrowseResultsRenderer
                ?.tabs
                ?.firstOrNull()
                ?.tabRenderer
                ?.content
                ?.sectionListRenderer
                ?.contents
                ?.firstOrNull()
                ?.musicResponsiveHeaderRenderer
            ?: result.contents
                ?.twoColumnBrowseResultsRenderer
                ?.tabs
                ?.firstOrNull()
                ?.tabRenderer
                ?.content
                ?.sectionListRenderer
                ?.contents
                ?.firstOrNull()
                ?.musicEditablePlaylistDetailHeaderRenderer
                ?.header
                ?.musicResponsiveHeaderRenderer
            ?: result.contents
                ?.singleColumnBrowseResultsRenderer
                ?.tabs
                ?.firstOrNull()
                ?.tabRenderer
                ?.content
                ?.sectionListRenderer
                ?.contents
                ?.firstOrNull()
                ?.musicResponsiveHeaderRenderer
            ?: result.contents
                ?.singleColumnBrowseResultsRenderer
                ?.tabs
                ?.firstOrNull()
                ?.tabRenderer
                ?.content
                ?.sectionListRenderer
                ?.contents
                ?.firstOrNull()
                ?.musicEditablePlaylistDetailHeaderRenderer
                ?.header
                ?.musicResponsiveHeaderRenderer

    private fun extractPlaylistShelfContents(
        result: com.maxrave.kotlinytmusicscraper.models.response.BrowseResponse,
    ): List<MusicShelfRenderer.Content>? {
        val singleColumnSections =
            result.contents
                ?.singleColumnBrowseResultsRenderer
                ?.tabs
                ?.firstOrNull()
                ?.tabRenderer
                ?.content
                ?.sectionListRenderer
                ?.contents
        val twoColumnSections =
            result.contents
                ?.twoColumnBrowseResultsRenderer
                ?.secondaryContents
                ?.sectionListRenderer
                ?.contents
        return singleColumnSections?.firstNotNullOfOrNull {
            it.musicPlaylistShelfRenderer?.contents ?: it.musicShelfRenderer?.contents
        } ?: twoColumnSections?.firstNotNullOfOrNull {
            it.musicPlaylistShelfRenderer?.contents ?: it.musicShelfRenderer?.contents
        }
    }

    private suspend fun fallbackTracksFromNextEndpoint(
        playlistId: String,
        viewString: String = "",
    ): Pair<String?, Pair<List<Track>, String?>>? =
        kotlinx.coroutines.withTimeoutOrNull(15_000L) {
            val bareId = playlistId.removePrefix("VL")
            val nextPrimary = youTube.next(endpoint = WatchEndpoint(playlistId = bareId)).getOrNull()
            if (nextPrimary != null && nextPrimary.items.isNotEmpty()) {
                return@withTimeoutOrNull nextPrimary.title to (nextPrimary.items.toListTrack() to nextPrimary.continuation)
            }
            val nextRadioParam = youTube.next(endpoint = WatchEndpoint(playlistId = bareId, params = "wAEB")).getOrNull()
            if (nextRadioParam != null && nextRadioParam.items.isNotEmpty()) {
                return@withTimeoutOrNull nextRadioParam.title to (nextRadioParam.items.toListTrack() to nextRadioParam.continuation)
            }
            val bareBrowse = youTube.customQuery(browseId = bareId, setLogin = true).getOrNull()
            if (bareBrowse != null) {
                val shelf = extractPlaylistShelfContents(bareBrowse).orEmpty()
                val header = extractPlaylistHeader(bareBrowse)
                val parsed = parsePlaylistData(header, shelf, bareId, viewString)
                if (parsed != null && parsed.tracks.isNotEmpty()) {
                    return@withTimeoutOrNull parsed.title to (parsed.tracks to bareBrowse.getPlaylistContinuation())
                }
            }
            null
        }

    override fun getRDATRadioData(
        radioId: String,
        viewString: String,
    ): Flow<Resource<Pair<PlaylistBrowse, String?>>> =
        flow<Resource<Pair<PlaylistBrowse, String?>>> {
            try {
                val id =
                    if (radioId.startsWith("VL")) {
                        radioId
                    } else {
                        "VL$radioId"
                    }
                youTube
                    .customQuery(browseId = id, setLogin = true)
                    .onSuccess { result ->
                        val listContent: ArrayList<MusicShelfRenderer.Content> = arrayListOf()
                        val data = extractPlaylistShelfContents(result)
                        if (data != null) {
                            listContent.addAll(data)
                        }
                        val header = extractPlaylistHeader(result)
                        val finalContinueParam = result.getPlaylistContinuation()
                        val parsed = parsePlaylistData(header, listContent, radioId, viewString)
                        if (parsed != null && parsed.tracks.isNotEmpty()) {
                            emit(
                                Resource.Success(
                                    Pair(
                                        parsed.copy(
                                            author = Author("", "YouTube Music"),
                                        ),
                                        finalContinueParam,
                                    ),
                                ),
                            )
                        } else {
                            val fallback = fallbackTracksFromNextEndpoint(radioId, viewString)
                            if (fallback != null) {
                                val (nextTitle, tracksAndCont) = fallback
                                val thumb = tracksAndCont.first.firstOrNull()?.thumbnails.orEmpty()
                                emit(
                                    Resource.Success(
                                        Pair(
                                            PlaylistBrowse(
                                                author = Author("", "YouTube Music"),
                                                description = parsed?.description.orEmpty(),
                                                duration = "",
                                                durationSeconds = 0,
                                                id = radioId.removePrefix("VL"),
                                                privacy = "PUBLIC",
                                                thumbnails = parsed?.thumbnails?.takeIf { it.isNotEmpty() } ?: thumb,
                                                title = parsed?.title?.takeIf { it.isNotBlank() } ?: nextTitle ?: "Mix",
                                                trackCount = tracksAndCont.first.size,
                                                tracks = tracksAndCont.first,
                                                year = now().year.toString(),
                                            ),
                                            tracksAndCont.second,
                                        ),
                                    ),
                                )
                            } else {
                                emit(Resource.Error("Can't load mix tracks"))
                            }
                        }
                    }.onFailure { e ->
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        val fallback = fallbackTracksFromNextEndpoint(radioId, viewString)
                        if (fallback != null) {
                            val (nextTitle, tracksAndCont) = fallback
                            emit(
                                Resource.Success(
                                    Pair(
                                        PlaylistBrowse(
                                            author = Author("", "YouTube Music"),
                                            description = "",
                                            duration = "",
                                            durationSeconds = 0,
                                            id = radioId.removePrefix("VL"),
                                            privacy = "PUBLIC",
                                            thumbnails = tracksAndCont.first.firstOrNull()?.thumbnails.orEmpty(),
                                            title = nextTitle ?: "Mix",
                                            trackCount = tracksAndCont.first.size,
                                            tracks = tracksAndCont.first,
                                            year = now().year.toString(),
                                        ),
                                        tracksAndCont.second,
                                    ),
                                ),
                            )
                        } else {
                            Logger.e("Playlist Data", e.message ?: e::class.simpleName ?: "Error")
                            emit(Resource.Error(e.message ?: "Failed to load mix"))
                        }
                    }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                Logger.e("Playlist Data", "getRDATRadioData uncaught error for $radioId: ${e.message}")
                emit(Resource.Error(e.message ?: "Failed to load mix"))
            }
        }.flowOn(Dispatchers.IO)

    override fun getFullPlaylistData(
        playlistId: String,
        viewString: String,
    ): Flow<Resource<PlaylistBrowse>> =
        flow {
            try {
                var id = ""
                id +=
                    if (!playlistId.startsWith("VL")) {
                        "VL$playlistId"
                    } else {
                        playlistId
                    }
                Logger.d("getPlaylistData", "playlist id: $id")
                youTube
                    .customQuery(browseId = id, setLogin = true)
                    .onSuccess { result ->
                        val listContent: ArrayList<Track> = arrayListOf()
                        val data = extractPlaylistShelfContents(result)
                        if (data != null) {
                            Logger.d("getPlaylistData", "data: $data")
                            Logger.d("getPlaylistData", "data size: ${data.size}")
                        }
                        val header = extractPlaylistHeader(result)
                        Logger.d("getPlaylistData", "header: $header")
                        var continueParam =
                            result.getPlaylistContinuation()
                        val maxPages = if (playlistId.isRadioQueueId()) 3 else 20
                        var count = 0
                        Logger.d("getPlaylistData", "playlist data: ${listContent.size}")
                        Logger.d("getPlaylistData", "continueParam: $continueParam")
                        while (continueParam != null && count < maxPages) {
                            youTube
                                .customQuery(
                                    browseId = null,
                                    continuation = continueParam,
                                    setLogin = true,
                                ).onSuccess { values ->
                                    Logger.d("getPlaylistData", "continue: $continueParam")
                                    Logger.d(
                                        "getPlaylistData",
                                        "values: ${values.onResponseReceivedActions}",
                                    )
                                    val dataMore: List<SongItem> =
                                        values.onResponseReceivedActions
                                            ?.firstOrNull()
                                            ?.appendContinuationItemsAction
                                            ?.continuationItems
                                            ?.apply {
                                                Logger.w("getPlaylistData", "dataMore: ${this.size}")
                                            }?.mapNotNull {
                                                NextPage.fromMusicResponsiveListItemRenderer(
                                                    it.musicResponsiveListItemRenderer ?: return@mapNotNull null,
                                                )
                                            } ?: emptyList()
                                    listContent.addAll(dataMore.map { it.toTrack() })
                                    continueParam =
                                        values.getPlaylistContinuation()
                                    count++
                                }.onFailure {
                                    Logger.e("getPlaylistData", "Error: ${it.message}")
                                    continueParam = null
                                    count++
                                }
                        }
                        Logger.d("getPlaylistData", "playlist final data: ${listContent.size}")
                        parsePlaylistData(header, data ?: emptyList(), playlistId, viewString)?.let { playlist ->
                            emit(
                                Resource.Success<PlaylistBrowse>(
                                    playlist.copy(
                                        tracks =
                                            playlist.tracks.toMutableList().apply {
                                                addAll(listContent)
                                            },
                                        trackCount = (playlist.trackCount + listContent.size),
                                    ),
                                ),
                            )
                        } ?: emit(Resource.Error<PlaylistBrowse>("Error"))
                    }.onFailure { e ->
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        Logger.e("getPlaylistData", e.message ?: "Error")
                        emit(Resource.Error<PlaylistBrowse>(e.message ?: "Failed to load playlist"))
                    }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                Logger.e("getPlaylistData", "getFullPlaylistData uncaught error for $playlistId: ${e.message}")
                emit(Resource.Error<PlaylistBrowse>(e.message ?: "Failed to load playlist"))
            }
        }.flowOn(Dispatchers.IO)

    override fun getPlaylistData(
        playlistId: String,
        viewString: String,
    ): Flow<Resource<Pair<PlaylistBrowse, String?>>> =
        flow {
            try {
                var id = ""
                id +=
                    if (!playlistId.startsWith("VL")) {
                        "VL$playlistId"
                    } else {
                        playlistId
                    }
                Logger.d("getPlaylistData", "playlist id: $id")
                youTube
                    .customQuery(browseId = id, setLogin = true)
                    .onSuccess { result ->
                        val listContent: ArrayList<Track> = arrayListOf()
                        val data = extractPlaylistShelfContents(result)
                        if (data != null) {
                            Logger.d("getPlaylistData", "data: $data")
                            Logger.d("getPlaylistData", "data size: ${data.size}")
                        }
                        val header = extractPlaylistHeader(result)
                        Logger.d("getPlaylistData", "header: $header")
                        val continueParam =
                            result.getPlaylistContinuation()
                        val radioEndpoint =
                            result.getPlaylistRadioEndpoint()
                        val shuffleEndpoint =
                            result.getPlaylistShuffleEndpoint()
                        Logger.d("getPlaylistData", "Endpoint: $radioEndpoint $shuffleEndpoint")
                        try {
                            val parsed = parsePlaylistData(header, data ?: emptyList(), playlistId, viewString)
                            if (parsed != null && parsed.tracks.isNotEmpty()) {
                                emit(
                                    Resource.Success<Pair<PlaylistBrowse, String?>>(
                                        Pair(
                                            parsed.copy(
                                                tracks =
                                                    parsed.tracks.toMutableList().apply {
                                                        addAll(listContent)
                                                    },
                                                trackCount = (parsed.trackCount + listContent.size),
                                                shuffleEndpoint = shuffleEndpoint?.toYouTubeWatchEndpoint(),
                                                radioEndpoint = radioEndpoint?.toYouTubeWatchEndpoint(),
                                            ),
                                            continueParam,
                                        ),
                                    ),
                                )
                            } else {
                                // Fallback for YouTube playlists / mixes whose browse page carries no shelf items
                                // (e.g. WatchEndpoint-backed playlists, private mixes, or RD* playlists).
                                val fallback = fallbackTracksFromNextEndpoint(playlistId, viewString)
                                if (fallback != null) {
                                    val (nextTitle, tracksAndCont) = fallback
                                    emit(
                                        Resource.Success<Pair<PlaylistBrowse, String?>>(
                                            Pair(
                                                PlaylistBrowse(
                                                    author = parsed?.author ?: Author("", "YouTube Music"),
                                                    description = parsed?.description.orEmpty(),
                                                    duration = parsed?.duration.orEmpty(),
                                                    durationSeconds = 0,
                                                    id = playlistId.removePrefix("VL"),
                                                    privacy = parsed?.privacy ?: "PUBLIC",
                                                    thumbnails =
                                                        parsed?.thumbnails?.takeIf { it.isNotEmpty() }
                                                            ?: tracksAndCont.first.firstOrNull()?.thumbnails.orEmpty(),
                                                    title = parsed?.title?.takeIf { it.isNotBlank() } ?: nextTitle ?: "Playlist",
                                                    trackCount = tracksAndCont.first.size,
                                                    tracks = tracksAndCont.first,
                                                    year = parsed?.year ?: now().year.toString(),
                                                    shuffleEndpoint = shuffleEndpoint?.toYouTubeWatchEndpoint(),
                                                    radioEndpoint = radioEndpoint?.toYouTubeWatchEndpoint(),
                                                ),
                                                tracksAndCont.second,
                                            ),
                                        ),
                                    )
                                } else if (parsed != null && !playlistId.isRadioQueueId()) {
                                    emit(
                                        Resource.Success<Pair<PlaylistBrowse, String?>>(
                                            Pair(
                                                parsed.copy(
                                                    shuffleEndpoint = shuffleEndpoint?.toYouTubeWatchEndpoint(),
                                                    radioEndpoint = radioEndpoint?.toYouTubeWatchEndpoint(),
                                                ),
                                                continueParam,
                                            ),
                                        ),
                                    )
                                } else {
                                    emit(
                                        Resource.Error<
                                            Pair<PlaylistBrowse, String?>,
                                        >("No playable tracks found"),
                                    )
                                }
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            e.printStackTrace()
                            emit(
                                Resource.Error<
                                    Pair<PlaylistBrowse, String?>,
                                >(e.message ?: "Failed to parse playlist"),
                            )
                        }
                    }.onFailure { e ->
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        val fallback = fallbackTracksFromNextEndpoint(playlistId, viewString)
                        if (fallback != null) {
                            val (nextTitle, tracksAndCont) = fallback
                            emit(
                                Resource.Success<Pair<PlaylistBrowse, String?>>(
                                    Pair(
                                        PlaylistBrowse(
                                            author = Author("", "YouTube Music"),
                                            description = "",
                                            duration = "",
                                            durationSeconds = 0,
                                            id = playlistId.removePrefix("VL"),
                                            privacy = "PUBLIC",
                                            thumbnails = tracksAndCont.first.firstOrNull()?.thumbnails.orEmpty(),
                                            title = nextTitle ?: "Playlist",
                                            trackCount = tracksAndCont.first.size,
                                            tracks = tracksAndCont.first,
                                            year = now().year.toString(),
                                        ),
                                        tracksAndCont.second,
                                    ),
                                ),
                            )
                        } else {
                            Logger.e("getPlaylistData", e.message ?: "Error")
                            emit(
                                Resource.Error<
                                    Pair<PlaylistBrowse, String?>,
                                >(e.message ?: "Failed to load playlist"),
                            )
                        }
                    }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                Logger.e("getPlaylistData", "Uncaught error for $playlistId: ${e.message}")
                emit(Resource.Error<Pair<PlaylistBrowse, String?>>(e.message ?: "Failed to load playlist"))
            }
        }.flowOn(Dispatchers.IO)

    override fun getLibraryPlaylist(): Flow<List<PlaylistsResult>?> =
        flow {
            youTube
                .getLibraryPlaylists()
                .onSuccess { data ->
                    val input =
                        data.contents
                            ?.singleColumnBrowseResultsRenderer
                            ?.tabs
                            ?.get(
                                0,
                            )?.tabRenderer
                            ?.content
                            ?.sectionListRenderer
                            ?.contents
                            ?.get(
                                0,
                            )?.gridRenderer
                            ?.items
                    val listItem = mutableListOf<PlaylistsResult>()
                    if (input.isNullOrEmpty()) {
                        Logger.w("Library", "No playlists found")
                        emit(null)
                        return@onSuccess
                    }
                    listItem.addAll(
                        parseLibraryPlaylist(input),
                    )
                    var continuation =
                        data.contents
                            ?.singleColumnBrowseResultsRenderer
                            ?.tabs
                            ?.firstOrNull()
                            ?.tabRenderer
                            ?.content
                            ?.sectionListRenderer
                            ?.contents
                            ?.firstOrNull()
                            ?.gridRenderer
                            ?.continuations
                            ?.firstOrNull()
                            ?.nextContinuationData
                            ?.continuation
                    while (continuation != null) {
                        youTube
                            .nextYouTubePlaylists(continuation)
                            .onSuccess { nextData ->
                                continuation = nextData.second
                                Logger.w("Library", "continuation: $continuation")
                                val nextInput = nextData.first
                                listItem.addAll(
                                    parseNextLibraryPlaylist(nextInput),
                                )
                            }.onFailure { exception ->
                                exception.printStackTrace()
                                Logger.e("Library", "Error: ${exception.message}")
                                continuation = null
                            }
                    }
                    if (listItem.isNotEmpty()) {
                        emit(listItem)
                        val account = localDataSource.getUsedGoogleAccount()
                        val isNeeded =
                            dataStoreManager.keepYouTubePlaylistOffline.first() == DataStoreManager.TRUE &&
                                dataStoreManager.loggedIn.first() == DataStoreManager.TRUE && account != null
                        if (isNeeded) {
                            insertYourYouTubePlaylist(
                                YourYouTubePlaylistList(
                                    emailPageId = "${account.email}_${account.pageId ?: ""}",
                                    listBrowseIds = listItem.map { it.browseId },
                                ),
                            )
                        }
                    } else {
                        emit(null)
                    }
                }.onFailure { e ->
                    Logger.e("Library", "Error: ${e.message}")
                    e.printStackTrace()
                    val account = localDataSource.getUsedGoogleAccount()
                    val isNeeded =
                        dataStoreManager.keepYouTubePlaylistOffline.first() == DataStoreManager.TRUE &&
                            dataStoreManager.loggedIn.first() == DataStoreManager.TRUE && account != null
                    if (isNeeded) {
                        val list =
                            getYourYouTubePlaylistList("${account.email}_${account.pageId ?: ""}")
                                .lastOrNull()
                        if (list != null) {
                            emit(
                                list.listBrowseIds.mapNotNull { id ->
                                    getPlaylist(id).lastOrNull()?.let {
                                        PlaylistsResult(
                                            author = it.author ?: "",
                                            browseId = it.id,
                                            category = "",
                                            itemCount = "${ it.trackCount }",
                                            resultType = "",
                                            thumbnails =
                                                listOf(
                                                    Thumbnail(
                                                        width = 544,
                                                        url = it.thumbnails,
                                                        height = 544,
                                                    ),
                                                ),
                                            title = it.title,
                                        )
                                    }
                                },
                            )
                        } else {
                            emit(null)
                        }
                    } else {
                        emit(null)
                    }
                }
        }.flowOn(Dispatchers.IO)

    override fun getMixedForYou(): Flow<List<PlaylistsResult>?> =
        flow {
            youTube
                .getMixedForYou()
                .onSuccess { data ->
                    val input =
                        data.contents
                            ?.singleColumnBrowseResultsRenderer
                            ?.tabs
                            ?.get(
                                0,
                            )?.tabRenderer
                            ?.content
                            ?.sectionListRenderer
                            ?.contents
                            ?.get(
                                0,
                            )?.gridRenderer
                            ?.items
                    val listItem = mutableListOf<PlaylistsResult>()
                    if (input.isNullOrEmpty()) {
                        Logger.w("Mixed For You", "No playlists found")
                        emit(null)
                        return@onSuccess
                    }
                    listItem.addAll(
                        parseLibraryPlaylist(input),
                    )
                    var continuation =
                        data.contents
                            ?.singleColumnBrowseResultsRenderer
                            ?.tabs
                            ?.firstOrNull()
                            ?.tabRenderer
                            ?.content
                            ?.sectionListRenderer
                            ?.contents
                            ?.firstOrNull()
                            ?.gridRenderer
                            ?.continuations
                            ?.firstOrNull()
                            ?.nextContinuationData
                            ?.continuation
                    while (continuation != null) {
                        youTube
                            .nextYouTubePlaylists(continuation)
                            .onSuccess { nextData ->
                                continuation = nextData.second
                                Logger.w("Mixed For You", "continuation: $continuation")
                                val nextInput = nextData.first
                                listItem.addAll(
                                    parseNextLibraryPlaylist(nextInput),
                                )
                            }.onFailure { exception ->
                                exception.printStackTrace()
                                Logger.e("Mixed For You", "Error: ${exception.message}")
                                continuation = null
                            }
                    }
                    if (listItem.isNotEmpty()) {
                        emit(listItem)
                    } else {
                        emit(null)
                    }
                }.onFailure { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Logger.e("Mixed For You", "Error: ${e.message}")
                    emit(null)
                }
        }.flowOn(Dispatchers.IO)

    override fun updateYourYouTubePlaylistTitle(
        playlistId: String,
        newTitle: String,
    ): Flow<Resource<String>> =
        flow {
            youTube
                .editPlaylist(playlistId, newTitle)
                .onSuccess {
                    emit(Resource.Success(it.toString()))
                }.onFailure {
                    emit(Resource.Error<String>(it.message ?: "Unknown error"))
                }
        }.flowOn(Dispatchers.IO)

    override suspend fun insertYourYouTubePlaylist(yourYouTubePlaylist: YourYouTubePlaylistList) =
        withContext(Dispatchers.IO) {
            localDataSource.insertYourYouTubePlaylist(yourYouTubePlaylist)
        }

    override suspend fun deleteAllYourYouTubePlaylist() =
        withContext(Dispatchers.IO) {
            localDataSource.deleteAllYourYouTubePlaylist()
        }

    override fun getYourYouTubePlaylistList(emailPageId: String): Flow<YourYouTubePlaylistList?> =
        flow {
            emit(localDataSource.getYourYouTubePlaylistList(emailPageId))
        }.flowOn(Dispatchers.IO)

    override fun getChartPlaylist(): Flow<Resource<List<ChartItem>>> =
        flow {
            youTube
                .getSimpMusicChart()
                .onSuccess { response ->
                    val data = response.data?.filterNotNull() ?: emptyList()
                    val result =
                        data.mapNotNull {
                            ChartItem(
                                name = it.name ?: return@mapNotNull null,
                                ytPlaylistId = it.youtubePlaylistId ?: return@mapNotNull null,
                            )
                        }
                    emit(Resource.Success(result))
                }.onFailure { exception ->
                    exception.printStackTrace()
                    emit(Resource.Error<List<ChartItem>>(exception.message ?: "Unknown error"))
                }
        }.flowOn(Dispatchers.IO)
}
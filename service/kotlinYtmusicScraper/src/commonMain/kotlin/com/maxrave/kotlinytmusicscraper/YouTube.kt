package com.maxrave.kotlinytmusicscraper

import com.eygraber.uri.toKmpUri
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import com.maxrave.common.ITAG
import com.maxrave.kotlinytmusicscraper.YouTube.Companion.DEFAULT_VISITOR_DATA
import com.maxrave.kotlinytmusicscraper.extension.toListFormat
import com.maxrave.kotlinytmusicscraper.extractor.ExtractSource
import com.maxrave.kotlinytmusicscraper.extractor.contentLengthOf
import com.maxrave.kotlinytmusicscraper.extractor.orderByAudioTrack
import com.maxrave.kotlinytmusicscraper.models.AccountInfo
import com.maxrave.kotlinytmusicscraper.models.AlbumItem
import com.maxrave.kotlinytmusicscraper.models.Artist
import com.maxrave.kotlinytmusicscraper.models.ArtistItem
import com.maxrave.kotlinytmusicscraper.models.BrowseEndpoint
import com.maxrave.kotlinytmusicscraper.models.GridRenderer
import com.maxrave.kotlinytmusicscraper.models.MediaType
import com.maxrave.kotlinytmusicscraper.models.MusicCarouselShelfRenderer
import com.maxrave.kotlinytmusicscraper.models.MusicResponsiveListItemRenderer
import com.maxrave.kotlinytmusicscraper.models.MusicShelfRenderer
import com.maxrave.kotlinytmusicscraper.models.MusicTwoRowItemRenderer
import com.maxrave.kotlinytmusicscraper.models.PlaylistItem
import com.maxrave.kotlinytmusicscraper.models.ReturnYouTubeDislikeResponse
import com.maxrave.kotlinytmusicscraper.models.Run
import com.maxrave.kotlinytmusicscraper.models.SearchSuggestions
import com.maxrave.kotlinytmusicscraper.models.SectionListRenderer
import com.maxrave.kotlinytmusicscraper.models.SongInfo
import com.maxrave.kotlinytmusicscraper.models.SongItem
import com.maxrave.kotlinytmusicscraper.models.TidalMetadataResult
import com.maxrave.kotlinytmusicscraper.models.VideoItem
import com.maxrave.kotlinytmusicscraper.models.WatchEndpoint
import com.maxrave.kotlinytmusicscraper.models.YTItem
import com.maxrave.kotlinytmusicscraper.models.YTItemType
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient.Companion.TVHTML5
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient.Companion.WEB
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient.Companion.WEB_REMIX
import com.maxrave.kotlinytmusicscraper.models.YouTubeLocale
import com.maxrave.kotlinytmusicscraper.models.getContinuation
import com.maxrave.kotlinytmusicscraper.models.oddElements
import com.maxrave.kotlinytmusicscraper.models.response.AccountMenuResponse
import com.maxrave.kotlinytmusicscraper.models.response.AccountSwitcherEndpointResponse
import com.maxrave.kotlinytmusicscraper.models.response.AddItemYouTubePlaylistResponse
import com.maxrave.kotlinytmusicscraper.models.response.BrowseResponse
import com.maxrave.kotlinytmusicscraper.models.response.CommentsResponse
import com.maxrave.kotlinytmusicscraper.models.response.CreatePlaylistResponse
import com.maxrave.kotlinytmusicscraper.models.response.ImageUploadResponse
import com.maxrave.kotlinytmusicscraper.models.response.DownloadProgress
import com.maxrave.kotlinytmusicscraper.models.response.GetQueueResponse
import com.maxrave.kotlinytmusicscraper.models.response.GetSearchSuggestionsResponse
import com.maxrave.kotlinytmusicscraper.models.response.LikeStatus
import com.maxrave.kotlinytmusicscraper.models.response.NextAndroidMusicResponse
import com.maxrave.kotlinytmusicscraper.models.response.NextResponse
import com.maxrave.kotlinytmusicscraper.models.response.PipedResponse
import com.maxrave.kotlinytmusicscraper.models.response.PlayerResponse
import com.maxrave.kotlinytmusicscraper.models.response.SearchResponse
import com.maxrave.kotlinytmusicscraper.models.response.SimpMusicChartResponse
import com.maxrave.kotlinytmusicscraper.models.response.TidalSearchResponse
import com.maxrave.kotlinytmusicscraper.models.response.TidalOAuthResponse
import com.maxrave.kotlinytmusicscraper.models.response.RemoteConfig
import com.maxrave.kotlinytmusicscraper.models.response.toLikeStatus
import com.maxrave.kotlinytmusicscraper.models.response.toListAccountInfo
import com.maxrave.kotlinytmusicscraper.models.simpmusic.FdroidResponse
import com.maxrave.kotlinytmusicscraper.models.simpmusic.GithubResponse
import com.maxrave.kotlinytmusicscraper.models.sponsorblock.SkipSegments
import com.maxrave.kotlinytmusicscraper.models.youtube.GhostResponse
import com.maxrave.kotlinytmusicscraper.models.youtube.Transcript
import com.maxrave.kotlinytmusicscraper.models.youtube.YouTubeInitialPage
import com.maxrave.kotlinytmusicscraper.models.youtube.tryDecodeText
import com.maxrave.kotlinytmusicscraper.pages.AlbumPage
import com.maxrave.kotlinytmusicscraper.pages.ArtistPage
import com.maxrave.kotlinytmusicscraper.pages.ArtistSection
import com.maxrave.kotlinytmusicscraper.pages.BrowseResult
import com.maxrave.kotlinytmusicscraper.pages.CommentItem
import com.maxrave.kotlinytmusicscraper.pages.CommentsPage
import com.maxrave.kotlinytmusicscraper.pages.CommentsPageParser
import com.maxrave.kotlinytmusicscraper.pages.ExplorePage
import com.maxrave.kotlinytmusicscraper.pages.MoodAndGenres
import com.maxrave.kotlinytmusicscraper.pages.NextPage
import com.maxrave.kotlinytmusicscraper.pages.NextResult
import com.maxrave.kotlinytmusicscraper.pages.PlaylistContinuationPage
import com.maxrave.kotlinytmusicscraper.pages.PlaylistPage
import com.maxrave.kotlinytmusicscraper.pages.RelatedPage
import com.maxrave.kotlinytmusicscraper.pages.SearchPage
import com.maxrave.kotlinytmusicscraper.pages.SearchResult
import com.maxrave.kotlinytmusicscraper.pages.SearchSuggestionPage
import com.maxrave.kotlinytmusicscraper.parser.fromPlaylistContinuationToTrackWithSetVideoId
import com.maxrave.kotlinytmusicscraper.parser.fromPlaylistContinuationToTracks
import com.maxrave.kotlinytmusicscraper.parser.fromPlaylistToTrack
import com.maxrave.kotlinytmusicscraper.parser.fromPlaylistToTrackWithSetVideoId
import com.maxrave.kotlinytmusicscraper.parser.getContinuePlaylistContinuation
import com.maxrave.kotlinytmusicscraper.parser.getPlaylistContinuation
import com.maxrave.kotlinytmusicscraper.parser.getReloadParams
import com.maxrave.kotlinytmusicscraper.parser.getSuggestionSongItems
import com.maxrave.kotlinytmusicscraper.parser.hasReloadParams
import com.maxrave.logger.Logger
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import com.mohamedrejeb.ksoup.html.parser.KsoupHtmlHandler
import com.mohamedrejeb.ksoup.html.parser.KsoupHtmlParser
import io.ktor.client.call.body
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.http
import io.ktor.client.statement.bodyAsText
import io.ktor.http.URLBuilder
import io.ktor.http.parseQueryString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.daysUntil
import kotlinx.datetime.toLocalDateTime
import kotlinx.datetime.todayIn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.Path
import kotlin.jvm.JvmInline
import kotlin.math.abs
import kotlin.math.round
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

private const val TAG = "YouTubeScraper"

/**
 * Special thanks to [z-huang/InnerTune](https://github.com/z-huang/InnerTune)
 * This library is from [z-huang/InnerTune] and I just modified it to comply with SimpMusic
 *
 * Here is the object that can create all request to YouTube Music and Spotify in SimpMusic
 * Using YouTube Internal API
 * @author maxrave-dev
 */

class YouTube {
    private val ytMusic = Ytmusic()

    private val tidalTokenMutex = Mutex()
    private var tidalAccessToken: String? = null
    private var tidalTokenExpiresAt: Long = 0L

    var cookiePath: Path?
        get() = ytMusic.cookiePath
        set(value) {
            ytMusic.cookiePath = value
        }

    /**
     * Set the locale and language for YouTube Music
     */
    var locale: YouTubeLocale
        get() = ytMusic.locale
        set(value) {
            ytMusic.locale = value
        }

    /**
     * Set custom visitorData for client (default is @see [DEFAULT_VISITOR_DATA])
     */
    @OptIn(ExperimentalTime::class)
    var visitorData: String?
        get() = ytMusic.visitorData
        set(value) {
            ytMusic.visitorData = value
            sessionVisitorDataAtMs = if (value.isNullOrBlank()) 0L else Clock.System.now().toEpochMilliseconds()
        }

    var dataSyncId: String?
        get() = ytMusic.dataSyncId
        set(value) {
            ytMusic.dataSyncId = value
        }

    /**
     * Set cookie and authentication header for client (for log in option)
     */
    var cookie: String?
        get() = ytMusic.cookie
        set(value) {
            ytMusic.cookie = value
        }

    var pageId: String?
        get() = ytMusic.pageId
        set(value) {
            ytMusic.pageId = value
        }

    var authUser: Int
        get() = ytMusic.authUser
        set(value) {
            ytMusic.authUser = value
        }

    /**
     * TIDAL credentials, backed by [Ytmusic]. Set by the data layer from cached remote config.
     */
    var tidalClientId: String
        get() = ytMusic.tidalClientId
        set(value) {
            ytMusic.tidalClientId = value
        }

    var tidalClientSecret: String
        get() = ytMusic.tidalClientSecret
        set(value) {
            ytMusic.tidalClientSecret = value
        }

    /**
     * Json deserializer for PO token request
     */
    private val poTokenJsonDeserializer =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            coerceInputValues = true
            useArrayPolymorphism = true
        }

    private fun String.getPoToken(): String? =
        this
            .replace("[", "")
            .replace("]", "")
            .split(",")
            .findLast { it.contains("\"") }
            ?.replace("\"", "")

    /**
     * Remove proxy for client
     */
    fun removeProxy() {
        ytMusic.proxy = null
    }

    /**
     * Set the proxy for client
     */
    fun setProxy(
        isHttp: Boolean,
        host: String,
        port: Int,
    ) {
        runCatching {
            if (isHttp) ProxyBuilder.http("$host:$port") else ProxyBuilder.socks(host, port)
        }.onSuccess {
            ytMusic.proxy = it
        }.onFailure {
            it.printStackTrace()
        }
    }

    /**
     * Search for a song, album, artist, playlist, etc.
     * @param query the search query
     * @param filter the search filter (see in [SearchFilter])
     * @return a [Result]<[SearchResult]> object
     */
    suspend fun search(
        query: String,
        filter: SearchFilter,
    ): Result<SearchResult> =
        runCatching {
            val response = ytMusic.search(WEB_REMIX, query, filter.value).body<SearchResponse>()
            SearchResult(
                items =
                    response.contents
                        ?.tabbedSearchResultsRenderer
                        ?.tabs
                        ?.firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.contents
                        ?.lastOrNull()
                        ?.musicShelfRenderer
                        ?.contents
                        ?.mapNotNull {
                            SearchPage.toYTItem(it.musicResponsiveListItemRenderer)
                        }.orEmpty(),
                listPodcast =
                    response.contents
                        ?.tabbedSearchResultsRenderer
                        ?.tabs
                        ?.firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.contents
                        ?.lastOrNull()
                        ?.musicShelfRenderer
                        ?.contents
                        ?.mapNotNull {
                            SearchPage.toPodcast(it.musicResponsiveListItemRenderer)
                        }.orEmpty(),
                continuation =
                    response.contents
                        ?.tabbedSearchResultsRenderer
                        ?.tabs
                        ?.firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.contents
                        ?.lastOrNull()
                        ?.musicShelfRenderer
                        ?.continuations
                        ?.getContinuation(),
            )
        }

    /**
     * Every search request response a limited data. Use this function to get the next data
     * @param continuation continuation token from [SearchResult.continuation]
     * @return a [Result]<[SearchResult]> object
     */
    suspend fun searchContinuation(continuation: String): Result<SearchResult> =
        runCatching {
            val response = ytMusic.search(WEB_REMIX, continuation = continuation).body<SearchResponse>()
            SearchResult(
                items =
                    response.continuationContents
                        ?.musicShelfContinuation
                        ?.contents
                        ?.mapNotNull {
                            SearchPage.toYTItem(it.musicResponsiveListItemRenderer)
                        }!!,
                listPodcast =
                    response.continuationContents.musicShelfContinuation.contents
                        .mapNotNull {
                            SearchPage.toPodcast(it.musicResponsiveListItemRenderer)
                        }.orEmpty(),
                continuation =
                    response.continuationContents.musicShelfContinuation.continuations
                        ?.getContinuation(),
            )
        }

    /**
     * Get the album page data from YouTube Music
     * @param browseId the album browseId
     * @param withSongs if true, the function will get the songs data too
     * @return a [Result]<[AlbumPage]> object
     */
    suspend fun album(
        browseId: String,
        withSongs: Boolean = true,
    ): Result<AlbumPage> =
        runCatching {
            val response = ytMusic.browse(WEB_REMIX, browseId).body<BrowseResponse>()
            val playlistId =
                response.microformat
                    ?.microformatDataRenderer
                    ?.urlCanonical
                    ?.substringAfterLast('=')!!
            val albumItem =
                AlbumItem(
                    browseId = browseId,
                    playlistId = playlistId,
                    title =
                        response.contents
                            ?.twoColumnBrowseResultsRenderer
                            ?.tabs
                            ?.firstOrNull()
                            ?.tabRenderer
                            ?.content
                            ?.sectionListRenderer
                            ?.contents
                            ?.firstOrNull()
                            ?.musicResponsiveHeaderRenderer
                            ?.title
                            ?.runs
                            ?.firstOrNull()
                            ?.text ?: "",
                    artists =
                        response.contents
                            ?.twoColumnBrowseResultsRenderer
                            ?.tabs
                            ?.firstOrNull()
                            ?.tabRenderer
                            ?.content
                            ?.sectionListRenderer
                            ?.contents
                            ?.firstOrNull()
                            ?.musicResponsiveHeaderRenderer
                            ?.straplineTextOne
                            ?.runs
                            ?.oddElements()
                            ?.map {
                                Artist(
                                    name = it.text,
                                    id = it.navigationEndpoint?.browseEndpoint?.browseId,
                                )
                            }!!,
                    year =
                        response.contents.twoColumnBrowseResultsRenderer.tabs
                            .firstOrNull()
                            ?.tabRenderer
                            ?.content
                            ?.sectionListRenderer
                            ?.contents
                            ?.firstOrNull()
                            ?.musicResponsiveHeaderRenderer
                            ?.subtitle
                            ?.runs
                            ?.lastOrNull()
                            ?.text
                            ?.toIntOrNull(),
                    thumbnail =
                        response.contents.twoColumnBrowseResultsRenderer.tabs
                            .firstOrNull()
                            ?.tabRenderer
                            ?.content
                            ?.sectionListRenderer
                            ?.contents
                            ?.firstOrNull()
                            ?.musicResponsiveHeaderRenderer
                            ?.thumbnail
                            ?.musicThumbnailRenderer
                            ?.getThumbnailUrl()!!,
                )
            AlbumPage(
                album = albumItem,
                songs =
                    if (withSongs) {
                        albumSongs(
                            response.contents
                                .twoColumnBrowseResultsRenderer
                                .secondaryContents
                                ?.sectionListRenderer
                                ?.contents
                                ?.firstOrNull()
                                ?.musicShelfRenderer
                                ?.contents,
                            albumItem,
                        ).getOrThrow()
                    } else {
                        emptyList()
                    },
                description =
                    getDescription(
                        response.contents.twoColumnBrowseResultsRenderer.tabs
                            .firstOrNull()
                            ?.tabRenderer
                            ?.content
                            ?.sectionListRenderer
                            ?.contents
                            ?.firstOrNull()
                            ?.musicResponsiveHeaderRenderer
                            ?.description
                            ?.musicDescriptionShelfRenderer
                            ?.description
                            ?.runs,
                    ),
                duration =
                    response.contents.twoColumnBrowseResultsRenderer.tabs
                        .firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.contents
                        ?.firstOrNull()
                        ?.musicResponsiveHeaderRenderer
                        ?.secondSubtitle
                        ?.runs
                        ?.get(2)
                        ?.text ?: "",
                thumbnails =
                    response.contents.twoColumnBrowseResultsRenderer.tabs
                        .firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.contents
                        ?.firstOrNull()
                        ?.musicResponsiveHeaderRenderer
                        ?.thumbnail
                        ?.musicThumbnailRenderer
                        ?.thumbnail,
                otherVersion =
                    response.contents
                        .twoColumnBrowseResultsRenderer
                        .secondaryContents
                        ?.sectionListRenderer
                        ?.contents
                        ?.lastOrNull()
                        ?.musicCarouselShelfRenderer
                        ?.contents
                        ?.mapNotNull {
                            AlbumPage.fromMusicTwoRowItemRenderer(
                                it.musicTwoRowItemRenderer,
                            )
                        } ?: emptyList(),
            )
        }

    /**
     * Joins every run of a description. A link run contributes its `urlEndpoint` URL rather than
     * its text, which YouTube shortens for display (`…/wiki/Ariana_...`) — the description view
     * makes URLs clickable, and the shortened form would open the wrong page.
     */
    private fun getDescription(runs: List<Run>?): String {
        var description = ""
        if (!runs.isNullOrEmpty()) {
            for (run in runs) {
                description += run.navigationEndpoint?.urlEndpoint?.url ?: run.text
            }
        }
        Logger.d("description", description)
        return description
    }

    private fun albumSongs(
        content: List<MusicShelfRenderer.Content>?,
        album: AlbumItem,
    ): Result<List<SongItem>> =
        runCatching {
            if (content == null) {
                return@runCatching emptyList()
            } else {
                return@runCatching content.mapNotNull {
                    AlbumPage.fromMusicResponsiveListItemRenderer(it.musicResponsiveListItemRenderer, album)
                }
            }
        }

    suspend fun testArtist(browseId: String): Result<ArrayList<ArtistSection>> =
        runCatching {
            val response = ytMusic.browse(WEB_REMIX, browseId).body<BrowseResponse>()
            val artistSections = arrayListOf<ArtistSection>()
            val content =
                response.contents
                    ?.singleColumnBrowseResultsRenderer
                    ?.tabs
                    ?.firstOrNull()
                    ?.tabRenderer
                    ?.content
                    ?.sectionListRenderer
                    ?.contents
            if (content != null) {
                for (i in 0 until content.size) {
                    ArtistPage
                        .fromSectionListRendererContent(content.get(i))
                        ?.let { artistSections.add(it) }
                    Logger.d(TAG, "Section $i checking \n artistSection ${artistSections.lastOrNull()}")
                }
            }
            return@runCatching artistSections
        }

    /**
     * Get the artist page data from YouTube Music
     * @param browseId the artist browseId
     * @return a [Result]<[ArtistPage]> object
     */
    suspend fun artist(browseId: String): Result<ArtistPage> =
        runCatching {
            val response = ytMusic.browse(WEB_REMIX, browseId).body<BrowseResponse>()
            ArtistPage(
                artist =
                    ArtistItem(
                        id = browseId,
                        title =
                            response.header
                                ?.musicImmersiveHeaderRenderer
                                ?.title
                                ?.runs
                                ?.firstOrNull()
                                ?.text
                                ?: response.header
                                    ?.musicVisualHeaderRenderer
                                    ?.title
                                    ?.runs
                                    ?.firstOrNull()
                                    ?.text!!,
                        thumbnail =
                            response.header
                                ?.musicImmersiveHeaderRenderer
                                ?.thumbnail
                                ?.musicThumbnailRenderer
                                ?.getThumbnailUrl()
                                ?: response.header
                                    ?.musicVisualHeaderRenderer
                                    ?.foregroundThumbnail
                                    ?.musicThumbnailRenderer
                                    ?.getThumbnailUrl()!!,
                        shuffleEndpoint =
                            response.header
                                ?.musicImmersiveHeaderRenderer
                                ?.playButton
                                ?.buttonRenderer
                                ?.navigationEndpoint
                                ?.watchEndpoint,
                        radioEndpoint =
                            response.header
                                ?.musicImmersiveHeaderRenderer
                                ?.startRadioButton
                                ?.buttonRenderer
                                ?.navigationEndpoint
                                ?.watchEndpoint,
                    ),
                sections =
                    response.contents
                        ?.singleColumnBrowseResultsRenderer
                        ?.tabs
                        ?.firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.contents
                        ?.mapNotNull(ArtistPage::fromSectionListRendererContent)!!,
                // Every run, not just the first: YouTube splits the text at each link, so the first
                // run alone stops at "From Wikipedia (".
                description =
                    response.header
                        ?.musicImmersiveHeaderRenderer
                        ?.description
                        ?.runs
                        ?.let(::getDescription),
                subscribers =
                    response.header
                        ?.musicImmersiveHeaderRenderer
                        ?.subscriptionButton
                        ?.subscribeButtonRenderer
                        ?.longSubscriberCountText
                        ?.runs
                        ?.get(
                            0,
                        )?.text,
                view =
                    response.contents.singleColumnBrowseResultsRenderer.tabs[0]
                        .tabRenderer.content
                        ?.sectionListRenderer
                        ?.contents
                        ?.lastOrNull()
                        ?.musicDescriptionShelfRenderer
                        ?.subheader
                        ?.runs
                        ?.firstOrNull()
                        ?.text,
            )
        }

    suspend fun getYouTubePlaylistFullTracksWithSetVideoId(playlistId: String): Result<List<Pair<SongItem, String>>> =
        runCatching {
            val plId = if (playlistId.startsWith("VL")) playlistId else "VL$playlistId"
            // SongItem / SetVideoId
            val listPair = mutableListOf<Pair<SongItem, String>>()
            val response = ytMusic.playlist(plId).body<BrowseResponse>()
            listPair.addAll(
                response.fromPlaylistToTrackWithSetVideoId(),
            )
            var continuation = response.getPlaylistContinuation()
            // A token seen twice would loop forever.
            val seenContinuations = mutableSetOf<String>()
            while (continuation != null && seenContinuations.add(continuation)) {
                // A page that fails ends the walk but keeps the pages already read, rather than
                // failing the whole result.
                val continuationResponse =
                    runCatching {
                        ytMusic
                            .browse(
                                client = WEB_REMIX,
                                setLogin = true,
                                params = null,
                                continuation = continuation,
                            ).body<BrowseResponse>()
                    }.getOrNull() ?: break
                // Continuation pages carry their rows in a different shape from the first page:
                // read with the first-page parser they yielded nothing, so every track past the
                // first page (100) was missing.
                listPair.addAll(
                    continuationResponse.fromPlaylistContinuationToTrackWithSetVideoId(),
                )
                continuation = continuationResponse.getPlaylistContinuation()
            }

            return@runCatching listPair
        }

    suspend fun getSuggestionsTrackForPlaylist(playlistId: String): Result<Pair<String?, List<SongItem>?>?> =
        runCatching {
            val initialResponse =
                ytMusic
                    .playlist(
                        if (playlistId.startsWith("VL")) playlistId else "VL$playlistId",
                    ).body<BrowseResponse>()
            var continuation = initialResponse.getPlaylistContinuation()
            Logger.d(TAG, "YouTube: getSuggestionsTrackForPlaylist: $continuation")
            while (continuation != null) {
                val continuationResponse =
                    ytMusic
                        .browse(
                            client = WEB_REMIX,
                            setLogin = true,
                            params = "wAEB",
                            continuation = continuation,
                        ).body<BrowseResponse>()
                Logger.d(TAG, "YouTube: getSuggestionsTrackForPlaylist: ${continuationResponse.getReloadParams()}")
                if (continuationResponse.hasReloadParams()) {
                    return@runCatching Pair(continuationResponse.getReloadParams(), continuationResponse.getSuggestionSongItems())
                } else {
                    continuation = continuationResponse.getContinuePlaylistContinuation()
                }
            }
            return@runCatching null
        }

    suspend fun getPlaylistFullTracks(playlistId: String): Result<List<SongItem>> =
        runCatching {
            val songs = mutableListOf<SongItem>()
            val response = ytMusic.playlist(playlistId).body<BrowseResponse>()
            songs.addAll(
                response.fromPlaylistToTrack(),
            )
            var continuation = response.getPlaylistContinuation()
            while (continuation != null) {
                val continuationResponse =
                    ytMusic
                        .browse(
                            client = WEB_REMIX,
                            setLogin = true,
                            params = null,
                            continuation = continuation,
                        ).body<BrowseResponse>()
                songs.addAll(
                    continuationResponse.fromPlaylistContinuationToTracks(),
                )
                continuation = continuationResponse.getContinuePlaylistContinuation()
            }
            return@runCatching songs
        }

    /**
     * Get the playlist page data from YouTube Music
     * @param playlistId the playlistId
     * @return a [Result]<[PlaylistPage]> object
     */
    suspend fun playlist(playlistId: String): Result<PlaylistPage> =
        runCatching {
            val response =
                ytMusic
                    .browse(
                        client = WEB_REMIX,
                        browseId = "VL$playlistId",
                        setLogin = true,
                    ).body<BrowseResponse>()
            val header =
                response.header?.musicDetailHeaderRenderer
                    ?: response.header
                        ?.musicEditablePlaylistDetailHeaderRenderer
                        ?.header
                        ?.musicDetailHeaderRenderer!!
            PlaylistPage(
                playlist =
                    PlaylistItem(
                        id = playlistId,
                        title =
                            header.title.runs
                                ?.firstOrNull()
                                ?.text!!,
                        author =
                            header.subtitle.runs?.getOrNull(2)?.let {
                                Artist(
                                    name = it.text,
                                    id = it.navigationEndpoint?.browseEndpoint?.browseId,
                                )
                            },
                        songCountText =
                            header.secondSubtitle.runs
                                ?.firstOrNull()
                                ?.text,
                        thumbnail = header.thumbnail.croppedSquareThumbnailRenderer?.getThumbnailUrl()!!,
                        playEndpoint = null,
                        shuffleEndpoint =
                            header.menu.menuRenderer.topLevelButtons
                                ?.firstOrNull()
                                ?.buttonRenderer
                                ?.navigationEndpoint
                                ?.watchPlaylistEndpoint!!,
                        radioEndpoint =
                            header.menu.menuRenderer.items
                                .find {
                                    it.menuNavigationItemRenderer?.icon?.iconType == "MIX"
                                }?.menuNavigationItemRenderer
                                ?.navigationEndpoint
                                ?.watchPlaylistEndpoint!!,
                    ),
                songs =
                    response.contents
                        ?.singleColumnBrowseResultsRenderer
                        ?.tabs
                        ?.firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.contents
                        ?.firstOrNull()
                        ?.musicPlaylistShelfRenderer
                        ?.contents
                        ?.mapNotNull {
                            PlaylistPage.fromMusicResponsiveListItemRenderer(it.musicResponsiveListItemRenderer)
                        }!!,
                songsContinuation =
                    response.contents.singleColumnBrowseResultsRenderer.tabs
                        .firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.contents
                        ?.firstOrNull()
                        ?.musicPlaylistShelfRenderer
                        ?.continuations
                        ?.getContinuation(),
                continuation =
                    response.contents.singleColumnBrowseResultsRenderer.tabs
                        .firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.continuations
                        ?.getContinuation(),
            )
        }

    suspend fun playlistContinuation(continuation: String) =
        runCatching {
            val response =
                ytMusic
                    .browse(
                        client = WEB_REMIX,
                        continuation = continuation,
                        setLogin = true,
                    ).body<BrowseResponse>()
            PlaylistContinuationPage(
                songs =
                    response.continuationContents?.musicPlaylistShelfContinuation?.contents?.mapNotNull {
                        PlaylistPage.fromMusicResponsiveListItemRenderer(it.musicResponsiveListItemRenderer)
                    }!!,
                continuation =
                    response.continuationContents.musicPlaylistShelfContinuation.continuations
                        ?.getContinuation(),
            )
        }

    /**
     * Execute a custom POST request to YouTube Music
     * In SimpMusic, I use this function to parsing Home, Playlist, Album data instead using [album], [playlist], [artist] function
     * @param browseId the browseId (such as "FEmusic_home", "VL$playlistId", etc.)
     * @param params the params
     * @param continuation the continuation token
     * @param country the country code
     * @param setLogin if true, the function will set the cookie and authentication header
     * @return a [Result]<[BrowseResponse]> object
     */
    suspend fun customQuery(
        browseId: String?,
        params: String? = null,
        continuation: String? = null,
        country: String? = null,
        setLogin: Boolean = true,
    ) = runCatching {
        ytMusic.browse(WEB_REMIX, browseId, params, continuation, country, setLogin).body<BrowseResponse>()
    }

    /**
     * Get the related data of a song from YouTube Music
     * @param videoId the videoId of song
     * @return a [Result]<[NextResponse]> object
     */
    suspend fun nextCustom(videoId: String) =
        runCatching {
            ytMusic.nextCustom(WEB_REMIX, videoId).body<NextResponse>()
        }

    /**
     * Get Skip Segments from SponsorBlock
     * @param videoId the videoId of song
     * @return a [Result]<[List]<[SkipSegments]>> object
     */
    suspend fun getSkipSegments(videoId: String): Result<List<SkipSegments>> =
        runCatching {
            ytMusic.getSkipSegments(videoId).body<List<SkipSegments>>()
        }

    suspend fun checkForGithubReleaseUpdate(): Result<GithubResponse> =
        runCatching {
            ytMusic.checkForGithubReleaseUpdate().body<GithubResponse>()
        }

    suspend fun checkForFdroidUpdate(): Result<FdroidResponse> =
        runCatching {
            ytMusic.checkForFdroidUpdate().body<FdroidResponse>()
        }

    /**
     * SHA-256 of our release signing certificates: F-Droid ships the APK we sign, so it pins our keys.
     * The field is either one inline value or a YAML list (`- <hex>` per line), e.g. after a key rotation.
     */
    suspend fun getFdroidSigningKeys(): Result<List<String>> =
        runCatching {
            val metadata = ytMusic.fdroidMetadata().bodyAsText()
            val field = checkNotNull(Regex("""AllowedAPKSigningKeys:((?:\s*-?\s*[0-9a-f]{64})+)""").find(metadata)).groupValues[1]
            Regex("[0-9a-f]{64}").findAll(field).map { it.value }.toList()
        }

    suspend fun newRelease(): Result<ExplorePage> =
        runCatching {
            val response =
                ytMusic.browse(WEB_REMIX, browseId = "FEmusic_new_releases").body<BrowseResponse>()
            ExplorePage(
                released =
                    response.contents
                        ?.singleColumnBrowseResultsRenderer
                        ?.tabs
                        ?.firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.contents
                        ?.firstOrNull()
                        ?.musicCarouselShelfRenderer
                        ?.contents
                        ?.mapNotNull { it.musicTwoRowItemRenderer }
                        ?.mapNotNull(RelatedPage::fromMusicTwoRowItemRenderer)
                        .orEmpty()
                        .mapNotNull {
                            if (it.type == YTItemType.ALBUM) it as? AlbumItem else null
                        },
                musicVideo =
                    response.contents
                        ?.singleColumnBrowseResultsRenderer
                        ?.tabs
                        ?.firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.contents
                        ?.lastOrNull()
                        ?.musicCarouselShelfRenderer
                        ?.contents
                        ?.mapNotNull {
                            it.musicTwoRowItemRenderer
                        }?.mapNotNull(
                            ArtistPage::fromMusicTwoRowItemRenderer,
                        ).orEmpty()
                        .mapNotNull {
                            if (it.type == YTItemType.VIDEO) it as? VideoItem else null
                        },
                // The same shelf released is read from above.
                releasedMoreEndpoint =
                    response.contents
                        ?.singleColumnBrowseResultsRenderer
                        ?.tabs
                        ?.firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.contents
                        ?.firstOrNull()
                        ?.musicCarouselShelfRenderer
                        ?.header
                        ?.musicCarouselShelfBasicHeaderRenderer
                        ?.moreContentButton
                        ?.buttonRenderer
                        ?.navigationEndpoint
                        ?.browseEndpoint,
                // The same shelf musicVideo is read from above.
                musicVideoMoreEndpoint =
                    response.contents
                        ?.singleColumnBrowseResultsRenderer
                        ?.tabs
                        ?.firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.contents
                        ?.lastOrNull()
                        ?.musicCarouselShelfRenderer
                        ?.header
                        ?.musicCarouselShelfBasicHeaderRenderer
                        ?.moreContentButton
                        ?.buttonRenderer
                        ?.navigationEndpoint
                        ?.browseEndpoint,
            )
        }

    suspend fun moodAndGenres(): Result<List<MoodAndGenres>> =
        runCatching {
            val response = ytMusic.browse(WEB_REMIX, browseId = "FEmusic_moods_and_genres").body<BrowseResponse>()
            response.contents
                ?.singleColumnBrowseResultsRenderer
                ?.tabs
                ?.firstOrNull()
                ?.tabRenderer
                ?.content
                ?.sectionListRenderer
                ?.contents!!
                .mapNotNull(MoodAndGenres.Companion::fromSectionListRendererContent)
        }

    suspend fun browse(
        browseId: String,
        params: String?,
        // The localized label YouTube puts ahead of a song's artists on mixed shelves ("Bài hát"
        // in Vietnamese). Left at its English default, every other language reads it as the artist.
        songString: String = "Song",
    ): Result<BrowseResult> =
        runCatching {
            val response = ytMusic.browse(WEB_REMIX, browseId = browseId, params = params).body<BrowseResponse>()
            BrowseResult(
                title =
                    response.header
                        ?.musicHeaderRenderer
                        ?.title
                        ?.runs
                        ?.firstOrNull()
                        ?.text,
                items =
                    response.contents
                        ?.singleColumnBrowseResultsRenderer
                        ?.tabs
                        ?.firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.sectionListRenderer
                        ?.contents
                        ?.mapNotNull { browseSection(it, songString) }
                        .orEmpty(),
            )
        }

    // The shelf kinds Metrolist's YouTube.browse() reads — grid, carousel (immersive carousels land
    // here too, via @JsonNames), music shelf and playlist shelf — plus the mood buttons of the
    // FEmusic_moods_and_genres page. Anything else carries nothing a "More" page shows.
    private fun browseSection(
        content: SectionListRenderer.Content,
        songString: String,
    ): BrowseResult.Item? =
        when {
            content.gridRenderer != null -> {
                BrowseResult.Item(
                    title =
                        content.gridRenderer.header
                            ?.gridHeaderRenderer
                            ?.title
                            ?.runs
                            ?.firstOrNull()
                            ?.text,
                    items =
                        content.gridRenderer.items
                            .mapNotNull(GridRenderer.Item::musicTwoRowItemRenderer)
                            .mapNotNull { RelatedPage.fromMusicTwoRowItemRenderer(it, songString) },
                    moods =
                        content.gridRenderer.items
                            .mapNotNull(GridRenderer.Item::musicNavigationButtonRenderer)
                            .mapNotNull(MoodAndGenres.Companion::fromMusicNavigationButtonRenderer),
                )
            }

            content.musicCarouselShelfRenderer != null -> {
                BrowseResult.Item(
                    title =
                        content.musicCarouselShelfRenderer.header
                            ?.musicCarouselShelfBasicHeaderRenderer
                            ?.title
                            ?.runs
                            ?.firstOrNull()
                            ?.text,
                    items =
                        content.musicCarouselShelfRenderer.contents.mapNotNull { item ->
                            item.musicTwoRowItemRenderer?.let { RelatedPage.fromMusicTwoRowItemRenderer(it, songString) }
                                ?: item.musicResponsiveListItemRenderer?.let(::browseListItem)
                                ?: item.musicMultiRowListItemRenderer?.let(::browseEpisode)
                        },
                    moods =
                        content.musicCarouselShelfRenderer.contents
                            .mapNotNull(MusicCarouselShelfRenderer.Content::musicNavigationButtonRenderer)
                            .mapNotNull(MoodAndGenres.Companion::fromMusicNavigationButtonRenderer),
                )
            }

            content.musicShelfRenderer != null -> {
                BrowseResult.Item(
                    title =
                        content.musicShelfRenderer.title
                            ?.runs
                            ?.firstOrNull()
                            ?.text,
                    items =
                        content.musicShelfRenderer.contents.orEmpty().mapNotNull { item ->
                            item.musicResponsiveListItemRenderer?.let(::browseListItem)
                                ?: item.musicMultiRowListItemRenderer?.let(::browseEpisode)
                        },
                )
            }

            content.musicPlaylistShelfRenderer != null -> {
                BrowseResult.Item(
                    title = null,
                    items =
                        content.musicPlaylistShelfRenderer.contents.orEmpty().mapNotNull { item ->
                            item.musicResponsiveListItemRenderer?.let(::browseListItem)
                        },
                )
            }

            else -> {
                null
            }
        }

    // Metrolist tries a lenient library parser and then RelatedPage's. The search parser reads every
    // item kind but gives up on a row missing its menu or play button; RelatedPage's catches those
    // rows when they are plain tracks.
    private fun browseListItem(renderer: MusicResponsiveListItemRenderer): YTItem? =
        SearchPage.toYTItem(renderer) ?: RelatedPage.fromMusicResponsiveListItemRenderer(renderer)

    // A podcast episode, played like a track — the same fields HomeParser reads for one.
    private fun browseEpisode(row: MusicShelfRenderer.Content.MusicMultiRowListItemRenderer): YTItem? =
        SongItem(
            id = row.onTap?.watchEndpoint?.videoId ?: return null,
            title =
                row.title
                    ?.runs
                    ?.firstOrNull()
                    ?.text ?: return null,
            artists = emptyList(),
            thumbnail = row.thumbnail?.musicThumbnailRenderer?.getThumbnailUrl() ?: return null,
        )

    suspend fun getFullMetadata(videoId: String): Result<YouTubeInitialPage> =
        runCatching {
            val ytScrape = ytMusic.scrapeYouTube(videoId).body<String>()
            var response = ""
            val ksoupHtmlParser =
                KsoupHtmlParser(
                    object : KsoupHtmlHandler {
                        override fun onText(text: String) {
                            super.onText(text)
                            if (text.contains("var ytInitialPlayerResponse")) {
                                val temp = text.replace("var ytInitialPlayerResponse = ", "").dropLast(1)
                                Logger.d("Scrape", "Temp $temp")
                                response = temp.trimIndent()
                            }
                        }
                    },
                )
            ksoupHtmlParser.write(ytScrape)
            ksoupHtmlParser.end()
            val json = Json { ignoreUnknownKeys = true }
            return@runCatching json.decodeFromString<YouTubeInitialPage>(response)
        }

    suspend fun getLikedInfo(videoId: String): Result<LikeStatus> =
        runCatching {
            val response =
                ytMusic
                    .next(
                        WEB_REMIX,
                        videoId,
                        null,
                        null,
                        null,
                        null,
                        null,
                    ).body<NextAndroidMusicResponse>()
            val likeStatus =
                response.playerOverlays
                    ?.playerOverlayRenderer
                    ?.actions
                    ?.find { it.likeButtonRenderer != null }
                    ?.likeButtonRenderer
                    ?.likeStatus
                    ?.toLikeStatus()
            Logger.d("YouTube", "Like status: $likeStatus")
            return@runCatching likeStatus ?: LikeStatus.INDIFFERENT
        }

    suspend fun getSongInfo(videoId: String): Result<SongInfo> {
        if (videoId.isBlank()) return Result.failure(IllegalArgumentException("Blank videoId"))
        return runCatching {
            val ytNext = ytMusic.next(WEB, videoId, null, null, null, null, null).body<NextResponse>()
            val videoSecondary =
                ytNext.contents.twoColumnWatchNextResults
                    ?.results
                    ?.results
                    ?.content
                    ?.find {
                        it?.videoSecondaryInfoRenderer != null
                    }?.videoSecondaryInfoRenderer
            val videoPrimary =
                ytNext.contents.twoColumnWatchNextResults
                    ?.results
                    ?.results
                    ?.content
                    ?.find {
                        it?.videoPrimaryInfoRenderer != null
                    }?.videoPrimaryInfoRenderer
            val returnYouTubeDislikeResponse =
                ytMusic.returnYouTubeDislike(videoId).body<ReturnYouTubeDislikeResponse>()
            return@runCatching SongInfo(
                videoId = videoId,
                author =
                    videoSecondary?.owner?.videoOwnerRenderer?.title?.runs?.firstOrNull()?.text?.replace(
                        Regex(" - Topic| - Chủ đề|"),
                        "",
                    ),
                authorId =
                    videoSecondary
                        ?.owner
                        ?.videoOwnerRenderer
                        ?.navigationEndpoint
                        ?.browseEndpoint
                        ?.browseId,
                authorThumbnail =
                    videoSecondary
                        ?.owner
                        ?.videoOwnerRenderer
                        ?.thumbnail
                        ?.thumbnails
                        ?.find {
                            it.height == 48
                        }?.url
                        ?.replace("s48", "s960"),
                description = videoSecondary?.attributedDescription?.content,
                subscribers =
                    videoSecondary
                        ?.owner
                        ?.videoOwnerRenderer
                        ?.subscriberCountText
                        ?.simpleText,
                uploadDate = videoPrimary?.dateText?.simpleText,
                viewCount = returnYouTubeDislikeResponse.viewCount,
                like = returnYouTubeDislikeResponse.likes,
                dislike = returnYouTubeDislikeResponse.dislikes,
            )
            // Get author thumbnails, subscribers, description, like count
        }
    }

    /**
     * A track's comments, from the Comments tab of YouTube Music's own watch page: the first page
     * and its header. Null when the track has none: comments turned off, or a live stream that only
     * has its chat. Signed in, the comments carry the like, dislike and reply commands.
     */
    suspend fun comments(videoId: String): Result<CommentsPage?> =
        runCatching {
            val next = ytMusic.next(WEB_REMIX, videoId, null, null, null, null).body<NextResponse>()
            val token = CommentsPageParser.commentsTabToken(next) ?: return@runCatching null
            CommentsPageParser
                .parse(ytMusic.next(WEB_REMIX, null, null, null, null, null, token).body<CommentsResponse>())
                .takeIf { it.header != null || it.comments.isNotEmpty() }
        }

    /** Whatever a comments token loads: the next page, a thread's replies, or more of them. */
    suspend fun commentsPage(token: String): Result<CommentsPage> =
        runCatching {
            CommentsPageParser.parse(ytMusic.next(WEB_REMIX, null, null, null, null, null, token).body<CommentsResponse>())
        }

    /** Posts a comment. The result is the comment as YouTube made it, or null when its answer did not carry it. */
    suspend fun createComment(
        createCommentParams: String,
        text: String,
    ): Result<CommentItem?> =
        runCatching {
            CommentsPageParser.parseCreated(ytMusic.createComment(createCommentParams, text).body<CommentsResponse>())
        }

    suspend fun createCommentReply(
        createReplyParams: String,
        text: String,
    ): Result<CommentItem?> =
        runCatching {
            CommentsPageParser.parseCreated(ytMusic.createCommentReply(createReplyParams, text).body<CommentsResponse>())
        }

    /** Like, dislike, or undo either: [action] is the token the comment's toolbar carries for it. */
    suspend fun performCommentAction(action: String): Result<Unit> =
        runCatching {
            ytMusic.performCommentAction(action)
            Unit
        }

    private suspend fun getVisitorData(
        videoId: String,
        playlistId: String?,
    ): Triple<String, String, PlayerResponse.PlaybackTracking?> {
        try {
            val pId = if (playlistId?.startsWith("VL") == true) playlistId.removeRange(0..1) else playlistId
            val ghostRequest = ytMusic.ghostRequest(videoId, pId)
            val cookie =
                "PREF=hl=en&tz=UTC; SOCS=CAI; ${
                    ghostRequest.headers
                        .getAll("set-cookie")
                        ?.map {
                            it.split(";").first()
                        }?.filter {
                            it.lastOrNull() != '='
                        }?.joinToString("; ")
                }"
            var response = ""
            var data = ""
            val ksoupHtmlParser =
                KsoupHtmlParser(
                    object : KsoupHtmlHandler {
                        override fun onText(text: String) {
                            super.onText(text)
                            if (text.contains("var ytInitialPlayerResponse")) {
                                val temp = text.replace("var ytInitialPlayerResponse = ", "").split(";var").firstOrNull()
                                temp?.let {
                                    response = it.trimIndent()
                                }
                            } else if (text.contains("var ytInitialData = ")) {
                                val temp = text.replace("var ytInitialData = ", "").dropLast(1)
                                temp.let {
                                    data = it.trimIndent()
                                }
                            }
                        }
                    },
                )
            ksoupHtmlParser.write(ghostRequest.bodyAsText())
            ksoupHtmlParser.end()
            val ytInitialData = poTokenJsonDeserializer.decodeFromString<GhostResponse>(data)
            val ytInitialPlayerResponse = poTokenJsonDeserializer.decodeFromString<GhostResponse>(response)
            val playbackTracking = ytInitialPlayerResponse.playbackTracking
            val loggedIn =
                ytInitialData.responseContext.serviceTrackingParams
                    ?.find { it.service == "GFEEDBACK" }
                    ?.params
                    ?.find { it.key == "logged_in" }
                    ?.value == "1"
            Logger.d(TAG, "Logged In $loggedIn")
            val visitorData =
                ytInitialPlayerResponse.responseContext.serviceTrackingParams
                    ?.find { it.service == "GFEEDBACK" }
                    ?.params
                    ?.find { it.key == "visitor_data" }
                    ?.value
                    ?: ytInitialData.responseContext.webResponseContextExtensionData
                        ?.ytConfigData
                        ?.visitorData
            Logger.d(TAG, "Visitor Data $visitorData")
            Logger.d(TAG, "New Cookie $cookie")
            Logger.d(TAG, "Playback Tracking $playbackTracking")
            return Triple(cookie, visitorData ?: this@YouTube.visitorData ?: "", playbackTracking)
        } catch (e: Exception) {
            e.printStackTrace()
            return Triple("", "", null)
        }
    }

    suspend fun newPipePlayer(
        videoId: String,
        tempRes: PlayerResponse,
        preferredAudioLanguage: String? = null,
        preFetchedStreams: List<Pair<Int, String>>? = null,
    ): PlayerResponse? {
        val listUrlSig = mutableListOf<String>()
        var decodedSigResponse: PlayerResponse?
        var sigResponse: PlayerResponse = tempRes
        Logger.d(TAG, "YouTube TempRes ${tempRes.playabilityStatus}")
        val rawStreams =
            if (preFetchedStreams != null) {
                preFetchedStreams
            } else {
                val raced = raceFastestYouTubeStreams(videoId)
                if (sigResponse.videoDetails == null && raced?.videoDetails != null) {
                    sigResponse = sigResponse.copy(videoDetails = raced.videoDetails)
                }
                raced?.streams ?: emptyList()
            }
        val streamsList = rawStreams.orderByAudioTrack(preferredAudioLanguage)
        if (streamsList.isEmpty()) {
            // Preserve direct playable URLs already present on WEB_REMIX (e.g. YouTube Music
            // Premium or unciphered formats) when every external racer failed.
            val directAudio =
                sigResponse.streamingData
                    ?.adaptiveFormats
                    ?.firstOrNull { it.isAudio && !it.url.isNullOrBlank() && !isManifestUrl(it.url) }
                    ?.url
                    ?: sigResponse.streamingData
                        ?.formats
                        ?.firstOrNull { !it.url.isNullOrBlank() && !isManifestUrl(it.url) }
                        ?.url
            if (directAudio != null && ytMusic.test403Error(directAudio, WEB_REMIX.userAgent)) {
                com.maxrave.kotlinytmusicscraper.extractor.ExtractSource.record(videoId, "WEB_REMIX · direct")
                return sigResponse
            }
            return null
        }

        decodedSigResponse = mergeNewPipeStreams(sigResponse, streamsList)
        listUrlSig.addAll(
            (
                decodedSigResponse
                    .streamingData
                    ?.adaptiveFormats
                    ?.mapNotNull { it.url }
                    ?.toMutableList() ?: mutableListOf()
            ).apply {
                decodedSigResponse
                    .streamingData
                    ?.formats
                    ?.mapNotNull { it.url }
                    ?.let { addAll(it) }
            },
        )
        listUrlSig.forEach {
            Logger.d(TAG, "YouTube NewPipe URL $it")
        }
        val randomUrl = listUrlSig.randomOrNull() ?: return null
        // Speed: Extractor.newPipePlayer already HEAD-checked a stream; a second blocking
        // is403Url round-trip here only delayed every fresh track start.
        Logger.d(TAG, "YouTube NewPipe Found URL $randomUrl")
        return decodedSigResponse
    }

    fun isManifestUrl(url: String): Boolean = isManifestStreamUrl(url)

    @kotlin.concurrent.Volatile
    private var cachedAnonVisitorData: String? = null

    @kotlin.concurrent.Volatile
    private var cachedAnonVisitorAtMs: Long = 0L

    @kotlin.concurrent.Volatile
    private var lastRustVisitorWarmAtMs: Long = 0L

    @kotlin.concurrent.Volatile
    private var sessionVisitorDataAtMs: Long = 0L

    @kotlin.concurrent.Volatile
    private var clientCooldownResetEpoch: Long = 0L

    private var observedClientCooldownEpoch: Long = 0L

    private var observedPipedCooldownEpoch: Long = 0L

    private val anonVisitorMutex = Mutex()
    private val sessionVisitorMutex = Mutex()
    private val pipedMirrorFailures = mutableMapOf<String, Int>()
    private val pipedMirrorCooldownUntilMs = mutableMapOf<String, Long>()
    private val pipedMirrorLock = Mutex()
    private val innerTubeClientFailures = mutableMapOf<String, Int>()
    private val innerTubeClientCooldownUntilMs = mutableMapOf<String, Long>()
    private val innerTubeClientLock = Mutex()

    fun invalidateExtractor() {
        cachedAnonVisitorData = null
        cachedAnonVisitorAtMs = 0L
        lastRustVisitorWarmAtMs = 0L
        ytMusic.visitorData = null
        sessionVisitorDataAtMs = 0L
        clientCooldownResetEpoch += 1L
        ytMusic.invalidateExtractor()
    }

    @OptIn(ExperimentalTime::class)
    internal fun isSessionVisitorStale(nowMs: Long = Clock.System.now().toEpochMilliseconds()): Boolean {
        val current = ytMusic.visitorData
        if (current.isNullOrBlank()) return true
        val setAt = sessionVisitorDataAtMs
        return setAt == 0L || (nowMs - setAt) >= SESSION_VISITOR_MAX_AGE_MS
    }

    @OptIn(ExperimentalTime::class)
    internal suspend fun ensureFreshSessionVisitorDataIfStale(
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
    ): Boolean {
        if (!isSessionVisitorStale(nowMs)) return false
        return sessionVisitorMutex.withLock {
            val nowInside = Clock.System.now().toEpochMilliseconds()
            if (!isSessionVisitorStale(nowInside)) return@withLock false
            val fresh =
                kotlinx.coroutines.withTimeoutOrNull(2_500L) {
                    visitorData()?.takeIf { it.isNotBlank() }
                } ?: return@withLock false
            ytMusic.visitorData = fresh
            sessionVisitorDataAtMs = nowInside
            true
        }
    }

    /**
     * Warms native Rust visitorData + HTTP pool, anonymous `visitorData`, Faraday JS cipher runtime,
     * and HTTP/2 + TLS keep-alive sockets in parallel on app launch so Song #1 never blocks on cold initialization.
     */
    @OptIn(ExperimentalTime::class)
    suspend fun warmUpFastStart() {
        coroutineScope {
            launch(Dispatchers.IO) {
                if (RustYouTubeRacer.isAvailable) {
                    runCatching {
                        if (RustYouTubeRacer.warmUpVisitor()) {
                            lastRustVisitorWarmAtMs = Clock.System.now().toEpochMilliseconds()
                        }
                    }
                }
            }
            launch(Dispatchers.Default) {
                runCatching { getCachedAnonymousVisitorData() }
                runCatching { ensureFreshSessionVisitorDataIfStale() }
            }
            launch(Dispatchers.Default) {
                runCatching { ytMusic.warmUpConnections() }
            }
        }
    }

    private val perVideoPlayabilityStatuses =
        setOf(
            "UNPLAYABLE",
            "LOGIN_REQUIRED",
            "AGE_RESTRICTED",
            "CONTENT_CHECK_REQUIRED",
            "ERROR",
            "LIVE_STREAM_OFFLINE",
        )

    internal fun isPerVideoPlayabilityError(status: String?): Boolean =
        status != null && status.uppercase() in perVideoPlayabilityStatuses

    @OptIn(ExperimentalTime::class)
    private suspend fun isInnerTubeClientCoolingDown(label: String): Boolean =
        innerTubeClientLock.withLock {
            if (observedClientCooldownEpoch != clientCooldownResetEpoch) {
                observedClientCooldownEpoch = clientCooldownResetEpoch
                innerTubeClientFailures.clear()
                innerTubeClientCooldownUntilMs.clear()
                return@withLock false
            }
            val nowMs = Clock.System.now().toEpochMilliseconds()
            val until = innerTubeClientCooldownUntilMs[label] ?: 0L
            if (until <= nowMs) return@withLock false
            // Never starve all clients simultaneously: keep at least 2 of the 5 fallback clients open.
            val activeCooldowns = innerTubeClientCooldownUntilMs.values.count { it > nowMs }
            activeCooldowns < 3
        }

    @OptIn(ExperimentalTime::class)
    internal suspend fun recordInnerTubeClientOutcome(
        label: String,
        succeeded: Boolean,
        playabilityStatus: String? = null,
    ) =
        innerTubeClientLock.withLock {
            if (observedClientCooldownEpoch != clientCooldownResetEpoch) {
                observedClientCooldownEpoch = clientCooldownResetEpoch
                innerTubeClientFailures.clear()
                innerTubeClientCooldownUntilMs.clear()
            }
            if (succeeded) {
                innerTubeClientFailures.remove(label)
                innerTubeClientCooldownUntilMs.remove(label)
            } else if (!isPerVideoPlayabilityError(playabilityStatus)) {
                val count = (innerTubeClientFailures[label] ?: 0) + 1
                innerTubeClientFailures[label] = count
                if (count >= 3) {
                    innerTubeClientCooldownUntilMs[label] = Clock.System.now().toEpochMilliseconds() + 90_000L
                    innerTubeClientFailures[label] = 0
                }
            }
        }

    internal suspend fun isInnerTubeClientCoolingDownForTest(label: String): Boolean =
        isInnerTubeClientCoolingDown(label)

    @OptIn(ExperimentalTime::class)
    private suspend fun getCachedAnonymousVisitorData(forceRefresh: Boolean = false): String? {
        val nowMs = Clock.System.now().toEpochMilliseconds()
        if (!forceRefresh) {
            val existing = cachedAnonVisitorData
            if (!existing.isNullOrBlank() && nowMs - cachedAnonVisitorAtMs < 30 * 60 * 1000L) {
                return existing
            }
        }
        return anonVisitorMutex.withLock {
            val nowInside = Clock.System.now().toEpochMilliseconds()
            if (!forceRefresh) {
                val existing = cachedAnonVisitorData
                if (!existing.isNullOrBlank() && nowInside - cachedAnonVisitorAtMs < 30 * 60 * 1000L) {
                    return@withLock existing
                }
            }
            visitorData()?.takeIf { it.isNotBlank() }?.also { fresh ->
                cachedAnonVisitorData = fresh
                cachedAnonVisitorAtMs = nowInside
            }
        }
    }

    private fun invalidateAnonymousVisitorData(failedVisitor: String?) {
        if (failedVisitor != null && cachedAnonVisitorData == failedVisitor) {
            cachedAnonVisitorData = null
            cachedAnonVisitorAtMs = 0L
        }
    }

    @OptIn(ExperimentalTime::class)
    private suspend fun isPipedMirrorCoolingDown(baseUrl: String): Boolean =
        pipedMirrorLock.withLock {
            if (observedPipedCooldownEpoch != clientCooldownResetEpoch) {
                observedPipedCooldownEpoch = clientCooldownResetEpoch
                pipedMirrorFailures.clear()
                pipedMirrorCooldownUntilMs.clear()
                return@withLock false
            }
            val nowMs = Clock.System.now().toEpochMilliseconds()
            (pipedMirrorCooldownUntilMs[baseUrl] ?: 0L) > nowMs
        }

    @OptIn(ExperimentalTime::class)
    private suspend fun recordPipedMirrorOutcome(baseUrl: String, succeeded: Boolean) =
        pipedMirrorLock.withLock {
            if (observedPipedCooldownEpoch != clientCooldownResetEpoch) {
                observedPipedCooldownEpoch = clientCooldownResetEpoch
                pipedMirrorFailures.clear()
                pipedMirrorCooldownUntilMs.clear()
            }
            if (succeeded) {
                pipedMirrorFailures.remove(baseUrl)
                pipedMirrorCooldownUntilMs.remove(baseUrl)
            } else {
                val count = (pipedMirrorFailures[baseUrl] ?: 0) + 1
                pipedMirrorFailures[baseUrl] = count
                if (count >= 3) {
                    pipedMirrorCooldownUntilMs[baseUrl] = Clock.System.now().toEpochMilliseconds() + 5 * 60 * 1000L
                    pipedMirrorFailures[baseUrl] = 0
                }
            }
        }

    internal suspend fun isPipedMirrorCoolingDownForTest(baseUrl: String): Boolean =
        isPipedMirrorCoolingDown(baseUrl)

    internal suspend fun recordPipedMirrorOutcomeForTest(
        baseUrl: String,
        succeeded: Boolean,
    ) = recordPipedMirrorOutcome(baseUrl, succeeded)

    private data class RacedStreamResult(
        val sourceLabel: String,
        val streams: List<Pair<Int, String>>,
        val videoDetails: PlayerResponse.VideoDetails? = null,
    )

    private fun selectPreferredProbeUrl(pairs: List<Pair<Int, String>>): String? =
        orderedAudioProbeCandidates(pairs).firstOrNull()?.second

    internal fun orderedAudioProbeCandidates(pairs: List<Pair<Int, String>>): List<Pair<Int, String>> {
        if (pairs.isEmpty()) return emptyList()
        val seenUrls = LinkedHashSet<String>()
        val ordered = mutableListOf<Pair<Int, String>>()
        fun addMatching(predicate: (Pair<Int, String>) -> Boolean) {
            for (pair in pairs) {
                if (predicate(pair) && seenUrls.add(pair.second)) {
                    ordered.add(pair)
                }
            }
        }
        addMatching { it.first == ITAG.AUDIO_OPUS_HIGH }
        addMatching { it.first == ITAG.AUDIO_AAC_HIGH }
        addMatching { it.first == ITAG.AUDIO_OPUS_MEDIUM }
        addMatching { it.first == ITAG.AUDIO_AAC_MEDIUM }
        addMatching { it.first in ITAG.AUDIO }
        addMatching { it.first == ITAG.MUXED_360P }
        addMatching { it.first in ITAG.VIDEO }
        return ordered
    }

    private suspend fun innerTubeClientStreams(
        client: YouTubeClient,
        label: String,
        videoId: String,
        anonVisitorData: String?,
        failureReasons: MutableList<String>? = null,
    ): RacedStreamResult? {
        if (isInnerTubeClientCoolingDown(label)) {
            failureReasons?.add("$label=COOLDOWN")
            return null
        }
        return try {
            val response = ytMusic.anonymousClientPlayer(client, videoId, anonVisitorData).body<JsonObject>()
            val statusObj = response["playabilityStatus"]?.jsonObject
            val status = statusObj?.get("status")?.jsonPrimitive?.contentOrNull
            if (status != "OK") {
                val reason = statusObj?.get("reason")?.jsonPrimitive?.contentOrNull
                // Per-video playability errors (UNPLAYABLE, LOGIN_REQUIRED, AGE_RESTRICTED,
                // CONTENT_CHECK_REQUIRED) must NEVER poison global client cooldown for other tracks,
                // nor wipe cachedAnonVisitorData while sibling clients (VISIONOS/IOS) can still win.
                recordInnerTubeClientOutcome(label, succeeded = false, playabilityStatus = status)
                failureReasons?.add("$label=$status${reason?.let { "($it)" }.orEmpty()}")
                Logger.d(TAG, "$label for $videoId answered $status")
                return null
            }
            val streamingDataObj = response["streamingData"]?.jsonObject ?: run {
                recordInnerTubeClientOutcome(label, succeeded = false)
                failureReasons?.add("$label=NO_STREAMING_DATA")
                return null
            }
            val pairs = mutableListOf<Pair<Int, String>>()
            for (arrKey in listOf("adaptiveFormats", "formats")) {
                val arr = streamingDataObj[arrKey] as? kotlinx.serialization.json.JsonArray ?: continue
                for (elem in arr) {
                    val obj = elem as? JsonObject ?: continue
                    val itag = obj["itag"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: continue
                    val url = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
                    pairs.add(itag to url)
                }
            }
            val hls = streamingDataObj["hlsManifestUrl"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            if (hls != null) pairs.add(96 to hls)
            val probeCandidates = orderedAudioProbeCandidates(pairs).take(4)
            if (probeCandidates.isEmpty()) {
                recordInnerTubeClientOutcome(label, succeeded = false)
                failureReasons?.add("$label=NO_DIRECT_URLS")
                return null
            }
            val failedProbeUrls = HashSet<String>()
            var verifiedCandidate: Pair<Int, String>? = null
            var hitPoToken403 = false
            for (candidate in probeCandidates) {
                when (ytMusic.verifyStreamAndCaptureHeadChunk(candidate.second, client.userAgent)) {
                    Ytmusic.StreamProbeOutcome.OK -> {
                        verifiedCandidate = candidate
                        break
                    }
                    Ytmusic.StreamProbeOutcome.PO_TOKEN_403 -> {
                        hitPoToken403 = true
                        failedProbeUrls.add(candidate.second)
                    }
                    Ytmusic.StreamProbeOutcome.HEAD_FAILED -> {
                        failedProbeUrls.add(candidate.second)
                    }
                }
            }
            if (verifiedCandidate == null) {
                if (hitPoToken403) {
                    // Bucketed visitorData (not a broken client): signal PO_TOKEN_403 so the racer
                    // rotates anonymous visitorData instead of poisoning client cooldown.
                    failureReasons?.add("$label=PO_TOKEN_403(${probeCandidates.joinToString(",") { it.first.toString() }})")
                } else {
                    recordInnerTubeClientOutcome(label, succeeded = false)
                    failureReasons?.add("$label=PROBE_FAIL(${probeCandidates.joinToString(",") { it.first.toString() }})")
                }
                Logger.d(TAG, "$label stream probes failed (poToken403=$hitPoToken403) for $videoId")
                return null
            }
            val validPairs =
                if (failedProbeUrls.isEmpty()) {
                    pairs.toList()
                } else {
                    pairs.filterNot { it.second in failedProbeUrls }
                }
            recordInnerTubeClientOutcome(label, succeeded = true)
            val vdObj = response["videoDetails"]?.jsonObject
            val details =
                vdObj?.let { vd ->
                    val lenSec = vd["lengthSeconds"]?.jsonPrimitive?.contentOrNull ?: "0"
                    val isLiveFlag = vd["isLive"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true
                    val isLiveContentFlag = vd["isLiveContent"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true
                    val resolvedIsLive = isLiveFlag || (hls != null && (isLiveContentFlag || lenSec == "0"))
                    PlayerResponse.VideoDetails(
                        videoId = vd["videoId"]?.jsonPrimitive?.contentOrNull ?: videoId,
                        title = vd["title"]?.jsonPrimitive?.contentOrNull,
                        author = vd["author"]?.jsonPrimitive?.contentOrNull,
                        channelId = vd["channelId"]?.jsonPrimitive?.contentOrNull ?: "",
                        authorAvatar = null,
                        authorSubCount = null,
                        lengthSeconds = lenSec,
                        isLive = resolvedIsLive,
                        musicVideoType = vd["musicVideoType"]?.jsonPrimitive?.contentOrNull,
                        viewCount = vd["viewCount"]?.jsonPrimitive?.contentOrNull,
                        thumbnail = com.maxrave.kotlinytmusicscraper.models.Thumbnails(emptyList()),
                        description = vd["shortDescription"]?.jsonPrimitive?.contentOrNull,
                    )
                }
            RacedStreamResult(sourceLabel = "FastRace · $label", streams = validPairs, videoDetails = details)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Throwable) {
            recordInnerTubeClientOutcome(label, succeeded = false)
            failureReasons?.add("$label=ERR(${e.message ?: e::class.simpleName})")
            null
        }
    }

    private suspend fun pipedMirrorStreams(
        baseUrl: String,
        label: String,
        videoId: String,
        failureReasons: MutableList<String>? = null,
    ): RacedStreamResult? {
        if (isPipedMirrorCoolingDown(baseUrl)) {
            failureReasons?.add("$label=COOLDOWN")
            return null
        }
        return try {
            val response = ytMusic.pipedStreams(videoId, baseUrl).body<JsonObject>()
            val pairs = mutableListOf<Pair<Int, String>>()
            for (arrKey in listOf("audioStreams", "videoStreams")) {
                val arr = response[arrKey] as? kotlinx.serialization.json.JsonArray ?: continue
                val isAudioArr = arrKey == "audioStreams"
                for (elem in arr) {
                    val obj = elem as? JsonObject ?: continue
                    val url = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
                    val rawItag = obj["itag"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: -1
                    val mime = obj["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val codec = obj["codec"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val itag =
                        inferStreamItag(
                            rawItag = rawItag,
                            isAudio = isAudioArr,
                            mimeType = mime,
                            codec = codec,
                        )
                    if (itag > 0) pairs.add(itag to url)
                }
            }
            val hls = response["hls"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            if (hls != null) pairs.add(96 to hls)
            val audioCandidate =
                selectPreferredProbeUrl(pairs)
                    ?: run {
                        recordPipedMirrorOutcome(baseUrl, succeeded = false)
                        failureReasons?.add("$label=NO_STREAMS")
                        return null
                    }
            if (!ytMusic.test403Error(audioCandidate)) {
                recordPipedMirrorOutcome(baseUrl, succeeded = false)
                failureReasons?.add("$label=PROBE_FAIL")
                return null
            }
            recordPipedMirrorOutcome(baseUrl, succeeded = true)
            val durationSec = response["duration"]?.jsonPrimitive?.contentOrNull ?: "0"
            val details =
                PlayerResponse.VideoDetails(
                    videoId = videoId,
                    title = response["title"]?.jsonPrimitive?.contentOrNull,
                    author = response["uploader"]?.jsonPrimitive?.contentOrNull,
                    channelId = "",
                    authorAvatar = null,
                    authorSubCount = null,
                    lengthSeconds = durationSec,
                    isLive = response["livestream"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull(),
                    musicVideoType = null,
                    viewCount = null,
                    thumbnail = com.maxrave.kotlinytmusicscraper.models.Thumbnails(emptyList()),
                    description = null,
                )
            RacedStreamResult(sourceLabel = "FastRace · $label", streams = pairs.toList(), videoDetails = details)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Throwable) {
            recordPipedMirrorOutcome(baseUrl, succeeded = false)
            failureReasons?.add("$label=ERR(${e.message ?: e::class.simpleName})")
            null
        }
    }

    private suspend fun invidiousMirrorStreams(
        videoId: String,
        recordFailure: ((String) -> Unit)? = null,
    ): RacedStreamResult? {
        if (isPipedMirrorCoolingDown("invidious")) {
            recordFailure?.invoke("Invidious=COOLDOWN")
            return null
        }
        return try {
            val result = ytMusic.fetchInvidiousStreams(videoId)
            if (result != null && result.first.isNotEmpty()) {
                recordPipedMirrorOutcome("invidious", succeeded = true)
                RacedStreamResult(
                    sourceLabel = "FastRace · Invidious",
                    streams = result.first,
                    videoDetails = result.second,
                )
            } else {
                recordPipedMirrorOutcome("invidious", succeeded = false)
                recordFailure?.invoke("Invidious=NO_STREAMS")
                null
            }
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Throwable) {
            recordPipedMirrorOutcome("invidious", succeeded = false)
            recordFailure?.invoke("Invidious=ERR(${e.message ?: e::class.simpleName})")
            null
        }
    }

    private suspend fun raceFastestYouTubeStreams(
        videoId: String,
        noLogIn: Boolean = false,
    ): RacedStreamResult? {
        val failureFlow = kotlinx.coroutines.flow.MutableStateFlow<List<String>>(emptyList())
        val recordFailure: (String) -> Unit = { msg ->
            failureFlow.value = failureFlow.value + msg
        }

        // Fast path: native Rust 6-client parallel InnerTube racer + byte-0 128 KiB head prewarm.
        // Runs first on both Android (libsimpmusic_audio.so) and Desktop JVM (simpmusic_audio.dll).
        if (RustYouTubeRacer.isAvailable) {
            @OptIn(ExperimentalTime::class)
            val nowMs = Clock.System.now().toEpochMilliseconds()
            val rustVisitorStale =
                lastRustVisitorWarmAtMs == 0L || nowMs - lastRustVisitorWarmAtMs >= RUST_VISITOR_MAX_AGE_MS
            val rustResult =
                kotlinx.coroutines.withTimeoutOrNull(6_500L) {
                    kotlinx.coroutines.withContext(Dispatchers.IO) {
                        if (rustVisitorStale) {
                            runCatching {
                                if (RustYouTubeRacer.warmUpVisitor()) {
                                    lastRustVisitorWarmAtMs = nowMs
                                }
                            }
                        }
                        RustYouTubeRacer.racePlayer(
                            videoId = videoId,
                            gl = locale.gl,
                            hl = locale.hl,
                            timeoutMs = 5_500L,
                        )
                    }
                }
            if (rustResult != null && rustResult.ok) {
                val pairs = buildVerifiedRustStreamPairs(rustResult)
                if (pairs.isNotEmpty()) {
                    val bestUrl = rustResult.bestAudioUrl
                    if (bestUrl.isNotBlank() && !rustResult.isLive) {
                        val nativeHead = RustYouTubeRacer.getHeadChunk(bestUrl)
                        val nativeBytesValid =
                            nativeHead != null &&
                                nativeHead.first.size >= 64 &&
                                (nativeHead.first[0].toInt() and 0xFF).let { b0 ->
                                    b0 != '<'.code && b0 != '{'.code && b0 != '['.code
                                }
                        if (nativeBytesValid && nativeHead != null) {
                            val streamDeclaredLen =
                                rustResult.streams
                                    .firstOrNull { it.url == bestUrl }
                                    ?.contentLength
                                    ?.takeIf { it > 0L }
                            val rawTotalLen = nativeHead.second ?: streamDeclaredLen
                            val safeTotalLen =
                                if (rawTotalLen != null &&
                                    nativeHead.first.size >= com.maxrave.domain.data.player.HeadChunkCache.MAX_CHUNK_BYTES &&
                                    rawTotalLen <= nativeHead.first.size.toLong()
                                ) {
                                    streamDeclaredLen?.takeIf { it > nativeHead.first.size.toLong() }
                                } else {
                                    rawTotalLen
                                }
                            com.maxrave.domain.data.player.HeadChunkCache.put(
                                url = bestUrl,
                                bytes = nativeHead.first,
                                totalLength = safeTotalLen,
                            )
                        } else if (com.maxrave.domain.data.player.HeadChunkCache.get(bestUrl) == null) {
                            // Safety net when running against an older native binary without nativeGetHead.
                            ytMusic.probeAndCaptureHeadChunk(bestUrl, rustResult.userAgent.ifBlank { null })
                        }
                    }
                    val details =
                        PlayerResponse.VideoDetails(
                            videoId = rustResult.videoId.ifBlank { videoId },
                            title = rustResult.title,
                            author = rustResult.author,
                            channelId = "",
                            authorAvatar = null,
                            authorSubCount = null,
                            lengthSeconds = rustResult.lengthSeconds?.takeIf { it.isNotBlank() } ?: "0",
                            isLive = rustResult.isLive,
                            musicVideoType = null,
                            viewCount = null,
                            thumbnail = com.maxrave.kotlinytmusicscraper.models.Thumbnails(emptyList()),
                            description = null,
                        )
                    val label = "RustRace · ${rustResult.winnerClient.ifBlank { "NATIVE" }}"
                    com.maxrave.kotlinytmusicscraper.extractor.ExtractSource.record(videoId, label)
                    Logger.i(
                        TAG,
                        "Stream race winner for $videoId: $label (${pairs.size} streams, ${rustResult.elapsedMs}ms, head=${rustResult.headCachedBytes}B)",
                    )
                    return RacedStreamResult(sourceLabel = label, streams = pairs, videoDetails = details)
                }
            }
            val rustDiag = rustResult?.diagnostics?.takeIf { it.isNotEmpty() }?.joinToString(",") ?: "UNAVAILABLE_OR_TIMEOUT"
            recordFailure("RustRace=$rustDiag")
            Logger.d(TAG, "Rust racer did not win for $videoId ($rustDiag); falling back to Kotlin racers")
        }

        // Instant 0ms RAM read when warmUpFastStart() already populated cachedAnonVisitorData;
        // fetches once (~250ms) when completely cold so ANDROID_VR/VISIONOS/IOS never hit LOGIN_REQUIRED.
        val anonVisitor =
            try {
                kotlinx.coroutines.withTimeoutOrNull(2_500L) { getCachedAnonymousVisitorData() }
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (_: Throwable) {
                null
            }
        // Two-phase race matching native Rust's `fallback_only` policy:
        // Phase 1: healthy primary clients (VISIONOS, ANDROID_VR, WEB_EMBEDDED, TVHTML5_SIMPLY)
        //          + staggered PipePipe/Invidious fallbacks.
        //          If Phase 1 hits PO_TOKEN_403 (YouTube's ~12-20% bucketed visitorData cliff at
        //          byte >= 786,432), immediately rotate `cachedAnonVisitorData` and retry Phase 1
        //          once before falling back to Phase 2.
        // Phase 2 (only if Phase 1 fails): IOS + ANDROID_MUSIC. IOS URLs pass byte-0 probes but
        //          frequently hit YouTube's PO-token HTTP 403 cutoff past ~768 KiB, so they must
        //          NEVER race at t=0ms and steal wins from VISIONOS/ANDROID_VR.
        suspend fun runPrimaryPhase(
            visitor: String?,
            includeSlowMirrors: Boolean,
        ): RacedStreamResult? =
            raceFirstNonNull(
                buildList {
                    add {
                        val reasons = mutableListOf<String>()
                        innerTubeClientStreams(YouTubeClient.VISIONOS, "VISIONOS", videoId, visitor, reasons)
                            .also { if (it == null) reasons.forEach(recordFailure) }
                    }
                    add {
                        val reasons = mutableListOf<String>()
                        innerTubeClientStreams(YouTubeClient.ANDROID_VR, "ANDROID_VR", videoId, visitor, reasons)
                            .also { if (it == null) reasons.forEach(recordFailure) }
                    }
                    add {
                        val reasons = mutableListOf<String>()
                        innerTubeClientStreams(YouTubeClient.WEB_EMBEDDED, "WEB_EMBEDDED", videoId, visitor, reasons)
                            .also { if (it == null) reasons.forEach(recordFailure) }
                    }
                    add {
                        val reasons = mutableListOf<String>()
                        innerTubeClientStreams(YouTubeClient.TVHTML5_SIMPLY, "TVHTML5_SIMPLY", videoId, visitor, reasons)
                            .also { if (it == null) reasons.forEach(recordFailure) }
                    }
                    if (includeSlowMirrors) {
                        add {
                            // Stagger heavy 4-request PipePipe/BravePipe extractor by 450ms so 99% of songs
                            // resolve via native Rust or InnerTube clients with zero JS/HTML CPU spike.
                            delay(450L)
                            val pipeStreams =
                                runBlockingIoInterruptible {
                                    runCatching { ytMusic.getNewPipePlayer(videoId, noLogIn = noLogIn) }.getOrNull()
                                }
                            if (!pipeStreams.isNullOrEmpty()) {
                                val src = getExtractSource(videoId) ?: "PipePipe"
                                RacedStreamResult(sourceLabel = src, streams = pipeStreams, videoDetails = null)
                            } else {
                                recordFailure("PipePipe=EMPTY")
                                null
                            }
                        }
                        add {
                            // Live dynamic healthy Invidious instance (direct + &local=true IP-proxy fallback),
                            // replacing dead public Piped mirrors.
                            delay(500L)
                            invidiousMirrorStreams(videoId, recordFailure)
                        }
                    }
                },
            )

        val winner =
            kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                var primaryWinner = runPrimaryPhase(anonVisitor, includeSlowMirrors = true)
                if (primaryWinner == null && failureFlow.value.any { it.contains("PO_TOKEN_403") }) {
                    invalidateAnonymousVisitorData(anonVisitor)
                    val freshVisitor =
                        runCatching {
                            kotlinx.coroutines.withTimeoutOrNull(2_000L) {
                                getCachedAnonymousVisitorData(forceRefresh = true)
                            }
                        }.getOrNull()
                    if (!freshVisitor.isNullOrBlank() && freshVisitor != anonVisitor) {
                        primaryWinner = runPrimaryPhase(freshVisitor, includeSlowMirrors = false)
                    }
                }
                primaryWinner ?: raceFirstNonNull(
                    listOf(
                        {
                            val reasons = mutableListOf<String>()
                            innerTubeClientStreams(YouTubeClient.IOS, "IOS", videoId, cachedAnonVisitorData ?: anonVisitor, reasons)
                                .also { if (it == null) reasons.forEach(recordFailure) }
                        },
                        {
                            val reasons = mutableListOf<String>()
                            innerTubeClientStreams(YouTubeClient.ANDROID_MUSIC, "ANDROID_MUSIC", videoId, cachedAnonVisitorData ?: anonVisitor, reasons)
                                .also { if (it == null) reasons.forEach(recordFailure) }
                        },
                    ),
                )
            }
        if (winner != null) {
            com.maxrave.kotlinytmusicscraper.extractor.ExtractSource.record(videoId, winner.sourceLabel)
            Logger.i(TAG, "Stream race winner for $videoId: ${winner.sourceLabel} (${winner.streams.size} streams)")
        } else {
            val failures = failureFlow.value
            if (failures.any { it.contains("LOGIN_REQUIRED", ignoreCase = true) && it.contains("bot", ignoreCase = true) }) {
                invalidateAnonymousVisitorData(anonVisitor)
            }
            Logger.w(TAG, "All stream racers failed for $videoId: ${failures.joinToString("; ")}")
        }
        return winner
    }

    /**
     * The HLS playlist a live broadcast plays from — see [Ytmusic.liveStreamPlayer] for which
     * client asks for it and why. Read as plain JSON: only one field is needed, and that client's
     * response is not guaranteed to fit [PlayerResponse]'s non-null fields.
     */
    private suspend fun liveStreamHlsUrl(videoId: String): String? =
        runCatching {
            // A fresh visitor id every time, fetched without the session (sw.js_data sends no
            // cookie), so this cookie-less request stays anonymous end to end — see
            // Ytmusic.liveStreamPlayer.
            val anonymousVisitorData =
                visitorData() ?: run {
                    Logger.w(TAG, "No anonymous visitorData for the live stream request of $videoId")
                    return@runCatching null
                }
            val response = ytMusic.liveStreamPlayer(videoId, anonymousVisitorData).body<JsonObject>()
            val status =
                response["playabilityStatus"]
                    ?.jsonObject
                    ?.get("status")
                    ?.jsonPrimitive
                    ?.contentOrNull
            if (status != "OK") {
                Logger.w(TAG, "Live stream request for $videoId: $status")
                return@runCatching null
            }
            response["streamingData"]
                ?.jsonObject
                ?.get("hlsManifestUrl")
                ?.jsonPrimitive
                ?.contentOrNull
        }.onFailure {
            Logger.w(TAG, "Live stream request failed for $videoId: ${it.message}")
        }.getOrNull()
            ?.also { Logger.d(TAG, "live HLS from the Android client for $videoId") }

    /**
     * This response reduced to what a live broadcast plays from: its HLS playlist and nothing else.
     * The fixed-length formats are dropped so nothing downstream picks one by mistake, and the status
     * reads OK because the playlist came from an extractor even when this client was refused.
     */
    private fun PlayerResponse.asLiveStream(liveHlsUrl: String): PlayerResponse =
        copy(
            playabilityStatus = playabilityStatus.copy(status = "OK", reason = null),
            streamingData =
                (
                    streamingData ?: PlayerResponse.StreamingData(
                        hlsManifestUrl = null,
                        formats = null,
                        adaptiveFormats = emptyList(),
                        expiresInSeconds = 0,
                    )
                ).copy(
                    hlsManifestUrl = liveHlsUrl,
                    formats = emptyList(),
                    adaptiveFormats = emptyList(),
                ),
        )

    @OptIn(ExperimentalTime::class)
    suspend fun player(
        videoId: String,
        playlistId: String? = null,
        noLogIn: Boolean = false,
        preferredAudioLanguage: String? = null,
    ): Result<Triple<String?, PlayerResponse, MediaType>> =
        runCatching {
            val cpn =
                (1..16)
                    .map {
                        "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_"[
                            Random.nextInt(
                                0,
                                64,
                            ),
                        ]
                    }.joinToString("")

            var decodedSigResponse: PlayerResponse? = null
            val (tempRes, preFetchedStreams) =
                coroutineScope {
                    val racedDeferred =
                        async(Dispatchers.Default) {
                            runCatching { raceFastestYouTubeStreams(videoId, noLogIn = noLogIn) }.getOrNull()
                        }
                    val webRemixDeferred =
                        async(Dispatchers.Default) {
                            // Stagger WEB_REMIX by 380ms so the 99% fast path (VISIONOS/IOS/ANDROID_VR
                            // resolving in ~200-280ms) never wastes an HTTP/2 POST or CPU on a request
                            // that would immediately be cancelled.
                            delay(380L)
                            runCatching {
                                kotlinx.coroutines.withTimeout(4500L) {
                                    ensureFreshSessionVisitorDataIfStale()
                                    ytMusic
                                        .player(
                                            WEB_REMIX,
                                            videoId,
                                            playlistId,
                                            cpn,
                                            signatureTimestamp =
                                                run {
                                                    val today = Clock.System.todayIn(TimeZone.UTC)
                                                    val epoch =
                                                        Instant
                                                            .fromEpochSeconds(0)
                                                            .toLocalDateTime(TimeZone.UTC)
                                                            .date
                                                    epoch.daysUntil(today)
                                                },
                                            setLogin = !noLogIn,
                                        ).body<PlayerResponse>()
                                        .let {
                                            val fexp =
                                                it.streamingData
                                                    ?.serverAbrStreamingUrl
                                                    ?.toKmpUri()
                                                    ?.getQueryParameter("fexp")
                                            val playbackTracking = it.playbackTracking
                                            it.copy(
                                                playbackTracking =
                                                    playbackTracking?.copy(
                                                        atrUrl =
                                                            playbackTracking.atrUrl?.copy(
                                                                baseUrl =
                                                                    playbackTracking.atrUrl.baseUrl
                                                                        ?.toKmpUri()
                                                                        ?.buildUpon()
                                                                        ?.apply {
                                                                            if (fexp != null) {
                                                                                appendQueryParameter("fexp", fexp)
                                                                            }
                                                                        }?.build()
                                                                        ?.toString(),
                                                            ),
                                                        videostatsPlaybackUrl =
                                                            playbackTracking.videostatsPlaybackUrl?.copy(
                                                                baseUrl =
                                                                    playbackTracking.videostatsPlaybackUrl.baseUrl
                                                                        ?.toKmpUri()
                                                                        ?.buildUpon()
                                                                        ?.apply {
                                                                            if (fexp != null) {
                                                                                appendQueryParameter("fexp", fexp)
                                                                            }
                                                                        }?.build()
                                                                        ?.toString(),
                                                            ),
                                                        videostatsWatchtimeUrl =
                                                            playbackTracking.videostatsWatchtimeUrl?.copy(
                                                                baseUrl =
                                                                    playbackTracking.videostatsWatchtimeUrl.baseUrl
                                                                        ?.toKmpUri()
                                                                        ?.buildUpon()
                                                                        ?.apply {
                                                                            if (fexp != null) {
                                                                                appendQueryParameter("fexp", fexp)
                                                                            }
                                                                        }?.build()
                                                                        ?.toString(),
                                                            ),
                                                    ),
                                            )
                                        }
                                }
                            }.getOrNull()
                        }
                    val raced = racedDeferred.await()
                    // True 0ms fast path: as soon as a verified stream racer wins, NEVER wait on
                    // WEB_REMIX. Take WEB_REMIX only if it already completed; only wait on WEB_REMIX
                    // when every external racer returned empty.
                    val webRemixRes =
                        if (raced != null && raced.streams.isNotEmpty()) {
                            if (webRemixDeferred.isCompleted) {
                                @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                                runCatching { webRemixDeferred.getCompleted() }.getOrNull()
                            } else {
                                webRemixDeferred.cancel()
                                null
                            }
                        } else {
                            kotlinx.coroutines.withTimeoutOrNull(2_500L) { webRemixDeferred.await() }
                                .also { webRemixDeferred.cancel() }
                        }
                    val fallbackDetails =
                        raced?.videoDetails
                            ?: PlayerResponse.VideoDetails(
                                videoId = videoId,
                                title = null,
                                author = null,
                                channelId = "",
                                authorAvatar = null,
                                authorSubCount = null,
                                lengthSeconds = "0",
                                isLive = false,
                                musicVideoType = null,
                                viewCount = null,
                                thumbnail = com.maxrave.kotlinytmusicscraper.models.Thumbnails(emptyList()),
                                description = null,
                            )
                    if (webRemixRes?.videoDetails?.isLive == true || raced?.videoDetails?.isLive == true) {
                        val liveBase =
                            webRemixRes
                                ?: PlayerResponse(
                                    responseContext = com.maxrave.kotlinytmusicscraper.models.ResponseContext(null, null, null),
                                    playabilityStatus = PlayerResponse.PlayabilityStatus(status = "OK", reason = null),
                                    playerConfig = null,
                                    streamingData = null,
                                    videoDetails = fallbackDetails,
                                    playbackTracking = null,
                                    captions = null,
                                )
                        Pair<PlayerResponse, List<Pair<Int, String>>?>(liveBase, null)
                    } else {
                        val baseRes =
                            webRemixRes
                                ?: PlayerResponse(
                                    responseContext = com.maxrave.kotlinytmusicscraper.models.ResponseContext(null, null, null),
                                    playabilityStatus = PlayerResponse.PlayabilityStatus(status = "UNPLAYABLE", reason = null),
                                    playerConfig = null,
                                    streamingData = null,
                                    videoDetails = fallbackDetails,
                                    playbackTracking = null,
                                    captions = null,
                                )
                        val hydratedRes =
                            if (baseRes.videoDetails == null) {
                                baseRes.copy(videoDetails = fallbackDetails)
                            } else {
                                baseRes
                            }
                        // Pass emptyList() (not null) when the race already ran and failed so
                        // newPipePlayer() does not re-run the entire race a second time.
                        hydratedRes to (raced?.streams ?: emptyList())
                    }
                }

            // A live broadcast has no fixed-length formats to decode: it plays from one HLS
            // playlist. videoDetails is present even on a response this client was refused, so the
            // check comes before anything that requires an OK status.
            if (tempRes.videoDetails?.isLive == true) {
                // tempRes carries an hlsManifestUrl of its own, and it is deliberately not used: the
                // web clients' live playlists load, but every segment is refused with 403.
                val liveHlsUrl =
                    liveStreamHlsUrl(videoId)
                        ?: ytMusic.getLiveHlsUrl(videoId)
                        ?: throw RuntimeException("No live HLS URL found for $videoId")
                return@runCatching Triple(cpn, tempRes.asLiveStream(liveHlsUrl), MediaType.Video)
            }

            val response = newPipePlayer(videoId, tempRes, preferredAudioLanguage, preFetchedStreams)
            if (response != null) {
                decodedSigResponse = response
                Logger.d(TAG, "YouTube Player found URL")
            } else {
                Logger.d(TAG, "YouTube Player no URL found")
            }
            if (decodedSigResponse == null) throw RuntimeException("No URL found")
            val firstThumb =
                decodedSigResponse.videoDetails
                    ?.thumbnail
                    ?.thumbnails
                    ?.firstOrNull()
            val thumbnails =
                if (firstThumb?.height == firstThumb?.width && firstThumb != null) MediaType.Song else MediaType.Video
            return@runCatching Triple(
                cpn,
                decodedSigResponse.copy(
                    videoDetails = decodedSigResponse.videoDetails?.copy(),
                    playbackTracking = decodedSigResponse.playbackTracking,
                ),
                thumbnails,
            )
        }

    suspend fun updateWatchTime(
        watchtimeUrl: String,
        watchtimeList: ArrayList<Float>,
        cpn: String,
        playlistId: String?,
    ): Result<Int> =
        runCatching {
            val et = watchtimeList.takeLast(2).joinToString(",")
            val watchtime = watchtimeList.dropLast(1).takeLast(2).joinToString(",")
            ytMusic.initPlayback(watchtimeUrl, cpn, mapOf("st" to watchtime, "et" to et), playlistId).status.value.let { status ->
                if (status == 204) {
                    Logger.d(TAG, "watchtime done")
                }
                return@runCatching status
            }
        }

    suspend fun updateWatchTimeFull(
        watchtimeUrl: String,
        cpn: String,
        playlistId: String?,
    ): Result<Int> =
        runCatching {
            val regex = Regex("len=([^&]+)")
            val length =
                regex
                    .find(watchtimeUrl)
                    ?.groupValues
                    ?.firstOrNull()
                    ?.drop(4) ?: "0"
            Logger.d(TAG, length)
            ytMusic.initPlayback(watchtimeUrl, cpn, mapOf("st" to length, "et" to length), playlistId).status.value.let { status ->
                if (status == 204) {
                    Logger.d(TAG, "watchtime full done")
                }
                return@runCatching status
            }
        }

    /**
     * @return [Pair<Int, Float>]
     * Int: status code
     * Float: second watchtime
     * First watchtime is 5.54
     */
    suspend fun initPlayback(
        playbackUrl: String,
        atrUrl: String,
        watchtimeUrl: String,
        cpn: String,
        playlistId: String?,
    ): Result<Pair<Int, Float>> {
        Logger.d(TAG, "playbackUrl $playbackUrl")
        Logger.d(TAG, "atrUrl $atrUrl")
        Logger.d(TAG, "watchtimeUrl $watchtimeUrl")
        return runCatching {
            ytMusic.initPlayback(playbackUrl, cpn, null, playlistId).status.value.let { status ->
                if (status == 204) {
                    Logger.d(TAG, "playback done")
                    ytMusic.initPlayback(watchtimeUrl, cpn, mapOf("st" to "0", "et" to "5.54"), playlistId).status.value.let { firstWatchTime ->
                        if (firstWatchTime == 204) {
                            Logger.d(TAG, "first watchtime done")
                            delay(5000)
                            ytMusic.atr(atrUrl, cpn, null, playlistId).status.value.let { atr ->
                                if (atr == 204) {
                                    Logger.d(TAG, "atr done")
                                    delay(500)
                                    val secondWatchTime = (round(Random.nextFloat() * 100.0) / 100.0).toFloat() + 12f
                                    ytMusic
                                        .initPlayback(
                                            watchtimeUrl,
                                            cpn,
                                            mapOf<String, String>("st" to "0,5.54", "et" to "5.54,$secondWatchTime"),
                                            playlistId,
                                        ).status.value
                                        .let { watchtime ->
                                            if (watchtime == 204) {
                                                Logger.d(TAG, "watchtime done")
                                                return@runCatching Pair(watchtime, secondWatchTime)
                                            } else {
                                                return@runCatching Pair(watchtime, secondWatchTime)
                                            }
                                        }
                                } else {
                                    return@runCatching Pair(atr, 0f)
                                }
                            }
                        } else {
                            return@runCatching Pair(firstWatchTime, 0f)
                        }
                    }
                } else {
                    return@runCatching Pair(status, 0f)
                }
            }
        }
    }

    suspend fun nextYouTubePlaylists(continuation: String): Result<Pair<List<MusicTwoRowItemRenderer>, String?>> =
        runCatching {
            val res =
                ytMusic
                    .nextCtoken(
                        WEB_REMIX,
                        continuation,
                    )
            Logger.d(TAG, "Next Playlists ${res.bodyAsText()}")
            val response = res.body<BrowseResponse>()
            Pair(
                response
                    .continuationContents
                    ?.gridContinuation
                    ?.items
                    ?.mapNotNull { it.musicTwoRowItemRenderer } ?: emptyList(),
                response.continuationContents
                    ?.gridContinuation
                    ?.continuations
                    ?.getContinuation(),
            )
        }

    suspend fun next(
        endpoint: WatchEndpoint,
        continuation: String? = null,
    ): Result<NextResult> =
        runCatching {
            val response =
                ytMusic
                    .next(
                        WEB_REMIX,
                        endpoint.videoId,
                        endpoint.playlistId,
                        endpoint.playlistSetVideoId,
                        endpoint.index,
                        endpoint.params,
                        continuation,
                    ).body<NextResponse>()
            val playlistPanelRenderer =
                response.continuationContents?.playlistPanelContinuation
                    ?: response.contents.singleColumnMusicWatchNextResultsRenderer
                        ?.tabbedRenderer
                        ?.watchNextTabbedResultsRenderer
                        ?.tabs
                        ?.firstOrNull()
                        ?.tabRenderer
                        ?.content
                        ?.musicQueueRenderer
                        ?.content
                        ?.playlistPanelRenderer
            if (playlistPanelRenderer != null) {
                // load automix items
                if (playlistPanelRenderer.contents
                        .lastOrNull()
                        ?.automixPreviewVideoRenderer
                        ?.content
                        ?.automixPlaylistVideoRenderer
                        ?.navigationEndpoint
                        ?.watchPlaylistEndpoint !=
                    null
                ) {
                    return@runCatching next(
                        playlistPanelRenderer.contents
                            .lastOrNull()
                            ?.automixPreviewVideoRenderer
                            ?.content
                            ?.automixPlaylistVideoRenderer
                            ?.navigationEndpoint
                            ?.watchPlaylistEndpoint!!,
                    ).getOrThrow()
                        .let { result ->
                            result.copy(
                                title = playlistPanelRenderer.title,
                                items =
                                    playlistPanelRenderer.contents.mapNotNull(NextPage::fromPlaylistPanelContent) +
                                        result.items,
                                lyricsEndpoint =
                                    response.contents.singleColumnMusicWatchNextResultsRenderer
                                        ?.tabbedRenderer
                                        ?.watchNextTabbedResultsRenderer
                                        ?.tabs
                                        ?.getOrNull(
                                            1,
                                        )?.tabRenderer
                                        ?.endpoint
                                        ?.browseEndpoint,
                                relatedEndpoint =
                                    response.contents.singleColumnMusicWatchNextResultsRenderer
                                        ?.tabbedRenderer
                                        ?.watchNextTabbedResultsRenderer
                                        ?.tabs
                                        ?.getOrNull(
                                            2,
                                        )?.tabRenderer
                                        ?.endpoint
                                        ?.browseEndpoint,
                                currentIndex = playlistPanelRenderer.currentIndex,
                                endpoint =
                                    playlistPanelRenderer.contents
                                        .lastOrNull()
                                        ?.automixPreviewVideoRenderer
                                        ?.content
                                        ?.automixPlaylistVideoRenderer
                                        ?.navigationEndpoint
                                        ?.watchPlaylistEndpoint!!,
                            )
                        }
                }
//        else if (playlistPanelRenderer.contents.firstOrNull()?.playlistPanelVideoRenderer?.navigationEndpoint?.watchPlaylistEndpoint != null) {
//
//        }
                return@runCatching NextResult(
                    title = playlistPanelRenderer.title,
                    items = playlistPanelRenderer.contents.mapNotNull(NextPage::fromPlaylistPanelContent),
                    currentIndex = playlistPanelRenderer.currentIndex,
                    lyricsEndpoint =
                        response.contents.singleColumnMusicWatchNextResultsRenderer
                            ?.tabbedRenderer
                            ?.watchNextTabbedResultsRenderer
                            ?.tabs
                            ?.getOrNull(
                                1,
                            )?.tabRenderer
                            ?.endpoint
                            ?.browseEndpoint,
                    relatedEndpoint =
                        response.contents.singleColumnMusicWatchNextResultsRenderer
                            ?.tabbedRenderer
                            ?.watchNextTabbedResultsRenderer
                            ?.tabs
                            ?.getOrNull(
                                2,
                            )?.tabRenderer
                            ?.endpoint
                            ?.browseEndpoint,
                    continuation = playlistPanelRenderer.continuations?.getContinuation(),
                    endpoint = endpoint,
                )
            } else {
                val musicPlaylistShelfContinuation = response.continuationContents?.musicPlaylistShelfContinuation!!
                return@runCatching NextResult(
                    items =
                        musicPlaylistShelfContinuation.contents.mapNotNull {
                            it.musicResponsiveListItemRenderer?.let { renderer ->
                                NextPage.fromMusicResponsiveListItemRenderer(renderer)
                            }
                        },
                    continuation =
                        musicPlaylistShelfContinuation.continuations
                            ?.firstOrNull()
                            ?.nextContinuationData
                            ?.continuation,
                    endpoint =
                        WatchEndpoint(
                            videoId = null,
                            playlistId = null,
                            playlistSetVideoId = null,
                            params = null,
                            index = null,
                            watchEndpointMusicSupportedConfigs = null,
                        ),
                )
            }
        }

    suspend fun lyrics(endpoint: BrowseEndpoint): Result<String?> =
        runCatching {
            val response = ytMusic.browse(WEB_REMIX, endpoint.browseId, endpoint.params).body<BrowseResponse>()
            response.contents
                ?.sectionListRenderer
                ?.contents
                ?.firstOrNull()
                ?.musicDescriptionShelfRenderer
                ?.description
                ?.runs
                ?.firstOrNull()
                ?.text
        }

    suspend fun queue(
        videoIds: List<String>? = null,
        playlistId: String? = null,
    ): Result<List<SongItem>> =
        runCatching {
            ytMusic
                .getQueue(WEB_REMIX, videoIds, playlistId)
                .body<GetQueueResponse>()
                .queueDatas
                .mapNotNull {
                    it.content.playlistPanelVideoRenderer?.let { renderer ->
                        NextPage.fromPlaylistPanelVideoRenderer(renderer)
                    }
                }
        }

    suspend fun visitorData(): String? =
        try {
            Json
                .parseToJsonElement(ytMusic.getSwJsData().bodyAsText().substring(5))
                .jsonArray[0]
                .jsonArray[2]
                .jsonArray
                .first { (it as? JsonPrimitive)?.content?.let(VISITOR_DATA_REGEX::containsMatchIn) == true }
                .jsonPrimitive.content
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }

    suspend fun accountInfo(customCookie: String? = null): Result<AccountInfo?> =
        runCatching {
            ytMusic
                .accountMenu(customCookie, WEB_REMIX)
                .apply {
                    Logger.d(TAG, this.bodyAsText())
                }.body<AccountMenuResponse>()
                .actions[0]
                .openPopupAction.popup.multiPageMenuRenderer.header
                ?.activeAccountHeaderRenderer
                ?.toAccountInfo()
        }

    suspend fun getAccountListWithPageId(customCookie: String): Result<List<AccountInfo>> =
        runCatching {
            val res =
                ytMusic
                    .getAccountSwitcherEndpoint(customCookie)
                    .bodyAsText()
                    .removePrefix(")]}'\n")
            val accountSwitcherEndpointResponse = ytMusic.normalJson.decodeFromString<AccountSwitcherEndpointResponse>(res)
            Logger.d(TAG, "Account List Response: $accountSwitcherEndpointResponse")
            accountSwitcherEndpointResponse.toListAccountInfo()
        }

    suspend fun pipeStream(
        videoId: String,
        pipedInstance: String,
    ) = runCatching {
        ytMusic.pipedStreams(videoId, pipedInstance).body<PipedResponse>()
    }

    suspend fun getLibraryPlaylists() =
        runCatching {
            ytMusic.browse(WEB_REMIX, "FEmusic_liked_playlists", setLogin = true).body<BrowseResponse>()
        }

    suspend fun getMixedForYou() =
        runCatching {
            ytMusic.browse(WEB_REMIX, "FEmusic_mixed_for_you", setLogin = true).body<BrowseResponse>()
        }

    @JvmInline
    value class SearchFilter(
        val value: String,
    ) {
        companion object {
            val FILTER_SONG: SearchFilter = SearchFilter("EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D")
            val FILTER_VIDEO: SearchFilter = SearchFilter("EgWKAQIQAWoKEAkQChAFEAMQBA%3D%3D")
            val FILTER_ALBUM: SearchFilter = SearchFilter("EgWKAQIYAWoKEAkQChAFEAMQBA%3D%3D")
            val FILTER_ARTIST: SearchFilter = SearchFilter("EgWKAQIgAWoKEAkQChAFEAMQBA%3D%3D")
            val FILTER_FEATURED_PLAYLIST: SearchFilter = SearchFilter("EgeKAQQoADgBagwQDhAKEAMQBRAJEAQ%3D")
            val FILTER_COMMUNITY_PLAYLIST: SearchFilter = SearchFilter("EgeKAQQoAEABagoQAxAEEAoQCRAF")
            val FILTER_PODCAST: SearchFilter = SearchFilter("EgWKAQJQAWoIEBAQERADEBU%3D")
        }
    }

    suspend fun getYTMusicSearchSuggestions(query: String) =
        runCatching {
            val response = ytMusic.getSearchSuggestions(WEB_REMIX, query).body<GetSearchSuggestionsResponse>()
            SearchSuggestions(
                queries =
                    response.contents
                        ?.getOrNull(0)
                        ?.searchSuggestionsSectionRenderer
                        ?.contents
                        ?.mapNotNull { content ->
                            content.searchSuggestionRenderer
                                ?.suggestion
                                ?.runs
                                ?.joinToString(separator = "") { it.text }
                        }.orEmpty(),
                recommendedItems =
                    response.contents
                        ?.getOrNull(1)
                        ?.searchSuggestionsSectionRenderer
                        ?.contents
                        ?.mapNotNull {
                            it.musicResponsiveListItemRenderer?.let { renderer ->
                                SearchSuggestionPage.fromMusicResponsiveListItemRenderer(renderer)
                            }
                        }.orEmpty(),
            )
        }

    suspend fun getYouTubeCaption(
        videoId: String,
        preferLang: String,
    ) = runCatching {
        val ytWeb = ytMusic.player(WEB, videoId, null, null).body<YouTubeInitialPage>()
        val baseCaption =
            ytMusic
                .getYouTubeCaption(
                    ytWeb.captions?.playerCaptionsTracklistRenderer?.captionTracks?.firstOrNull()?.baseUrl?.replace(
                        "&fmt=srv3",
                        "",
                    ) ?: "",
                ).body<Transcript>()
                .tryDecodeText()
        val translateCaption =
            try {
                ytMusic
                    .getYouTubeCaption(
                        "${
                            ytWeb.captions?.playerCaptionsTracklistRenderer?.captionTracks?.firstOrNull()?.baseUrl?.replace(
                                "&fmt=srv3",
                                "",
                            )
                        }&tlang=$preferLang",
                    ).body<Transcript>()
                    .tryDecodeText()
            } catch (e: Exception) {
                e.printStackTrace()
                null
            }
        return@runCatching baseCaption to translateCaption
    }

    suspend fun scrapeYouTube(videoId: String) =
        runCatching {
            ytMusic.scrapeYouTube(videoId).body<String>()
        }

    suspend fun removeItemYouTubePlaylist(
        playlistId: String,
        videoId: String,
        setVideoId: String,
    ) = runCatching {
        ytMusic.removeItemYouTubePlaylist(playlistId, videoId, setVideoId).status.value
    }

    suspend fun addPlaylistItem(
        playlistId: String,
        videoId: String,
    ) = runCatching {
        ytMusic.addItemYouTubePlaylist(playlistId, videoId).body<AddItemYouTubePlaylistResponse>()
    }

    /**
     * Move a playlist item before another item in a YouTube playlist.
     * @param playlistId The YouTube playlist ID
     * @param setVideoId The setVideoId of the item to move
     * @param movedSetVideoIdSuccessor The setVideoId of the item that should come AFTER the moved item.
     *        If null, the item is moved to the end of the playlist.
     * @return Result<Int> HTTP status code
     */
    suspend fun movePlaylistItem(
        playlistId: String,
        setVideoId: String,
        movedSetVideoIdSuccessor: String? = null,
    ) = runCatching {
        ytMusic.moveItemYouTubePlaylist(playlistId, setVideoId, movedSetVideoIdSuccessor).status.value
    }

    suspend fun editPlaylist(
        playlistId: String,
        title: String,
    ) = runCatching {
        ytMusic.editYouTubePlaylist(playlistId, title).status.value
    }

    /**
     * Puts a custom cover on a YouTube Music playlist.
     *
     * Three legs, because that is what the web client does: reserve a resumable upload slot, send
     * the bytes, then attach the returned blob to the playlist. The upload id comes back as a
     * response HEADER (`x-guploader-uploadid`) with an empty body, which is easy to miss.
     *
     * Returns the HTTP status of the final attach, the same way [editPlaylist] does — the response
     * body is a fresh playlist header, and nothing here needs to read it back.
     */
    suspend fun setPlaylistCustomThumbnail(
        playlistId: String,
        image: ByteArray,
    ) = runCatching {
        val uploadId =
            ytMusic
                .getPlaylistThumbnailUploadSlot(image.size)
                .headers["x-guploader-uploadid"]
                ?: throw IllegalStateException("No upload id returned for playlist thumbnail")
        // bodyAsText + manual decode, NOT body<T>(): this endpoint answers with JSON but does not
        // label it as such — the response carries an html content type — so ContentNegotiation
        // never engages and body<T>() fails with "expected ImageUploadResponse but was
        // SourceByteReadChannel" on an otherwise perfectly good 200.
        val blobId =
            Json { ignoreUnknownKeys = true }
                .decodeFromString<ImageUploadResponse>(
                    ytMusic.uploadPlaylistThumbnail(uploadId, image).bodyAsText(),
                ).encryptedBlobId
        ytMusic.setYouTubePlaylistCustomThumbnail(playlistId, blobId).status.value
    }

    suspend fun createPlaylist(
        title: String,
        listVideoId: List<String>?,
    ) = runCatching {
        ytMusic.createYouTubePlaylist(title, listVideoId).body<CreatePlaylistResponse>()
    }

    /**
     * Subscribes the signed-in account to a channel.
     *
     * Returns the HTTP status rather than a parsed body, the same way the like endpoints do —
     * these calls answer with an empty payload, so the status is the whole result.
     */
    suspend fun subscribeChannel(channelId: String) =
        runCatching {
            ytMusic.subscribeChannel(channelId).status.value
        }

    suspend fun unsubscribeChannel(channelId: String) =
        runCatching {
            ytMusic.unsubscribeChannel(channelId).status.value
        }

    suspend fun addToLiked(mediaId: String) =
        runCatching {
            ytMusic.addToLiked(mediaId).status.value
        }

    suspend fun addToDisliked(mediaId: String) =
        runCatching {
            ytMusic.addToDisliked(mediaId).status.value
        }

    suspend fun removeFromLiked(mediaId: String) =
        runCatching {
            ytMusic.removeFromLiked(mediaId).status.value
        }

    suspend fun getSimpMusicChart() =
        runCatching {
            ytMusic.getSimpMusicChart().body<SimpMusicChartResponse>()
        }

    /**
     * Fetch the remote app config (TIDAL credentials) from GitHub raw.
     * Returns a [Result] so callers can fall back silently when the fetch/parse fails.
     */
    suspend fun getTidalRemoteConfig(dev: Boolean = false): Result<RemoteConfig> =
        runCatching {
            ytMusic.getTidalRemoteConfig(dev)
        }

    /**
     * Ensure a valid Tidal OAuth token is available, refreshing if expired.
     * In-memory only — token is re-fetched on each app launch (follows Spotify auth pattern).
     */
    private suspend fun ensureTidalToken(): String =
        tidalTokenMutex.withLock {
            val now = Clock.System.now().toEpochMilliseconds()
            val cached = tidalAccessToken
            if (cached != null && now < tidalTokenExpiresAt) return@withLock cached

            val response = ytMusic.getTidalOAuthToken().body<TidalOAuthResponse>()
            tidalAccessToken = response.accessToken
            tidalTokenExpiresAt = now + (response.expiresIn * 1000L) - 60_000L
            Logger.d("Stream", "Tidal OAuth token refreshed, expires in ${response.expiresIn}s")
            response.accessToken
        }

    /**
     * Search Tidal official API for metadata (bpm, key, keyScale).
     * Token is managed in-memory and auto-refreshed when expired.
     */
    suspend fun resolveHighQualityAudioStream(
        title: String,
        author: String,
        durationSeconds: Int?,
        minBitrateBps: Int = 240_000,
    ): VerifiedHighQualityStream? =
        ytMusic.resolveHighQualityAudioStream(
            title = title,
            author = author,
            durationSeconds = durationSeconds,
            minBitrateBps = minBitrateBps,
        )

    suspend fun fetchOEmbedMetadata(videoId: String): Pair<String, String>? =
        ytMusic.fetchOEmbedMetadata(videoId)

    suspend fun resolveMultiServiceFallbackAudio(
        videoId: String,
        title: String,
        author: String,
        durationSeconds: Int?,
        includeJioSaavn: Boolean = true,
    ): VerifiedHighQualityStream? =
        ytMusic.resolveMultiServiceFallbackAudio(
            videoId = videoId,
            title = title,
            author = author,
            durationSeconds = durationSeconds,
            includeJioSaavn = includeJioSaavn,
        )

    fun hasVariantConflict(
        originalTitle: String,
        candidateTitle: String,
    ): Boolean = HighQualityAudioResolver.hasVariantConflict(originalTitle, candidateTitle)

    suspend fun searchTidalMetadata(
        query: String,
        durationSeconds: Int,
    ) = runCatching {
        val token = ensureTidalToken()
        val searchRes = ytMusic.searchTidalId(token, query).body<TidalSearchResponse>()
        val matchedItem =
            searchRes.tracks
                ?.items
                ?.filterNotNull()
                ?.filter { it.duration?.let { dur -> abs(dur - durationSeconds) <= 1 } ?: false }
                ?.minByOrNull { abs((it.duration ?: 0) - durationSeconds) }
                ?: throw Exception("No matching track found")
        val attrs = matchedItem.audioAnalysisAttributes
        TidalMetadataResult(
            bpm = attrs?.bpm?.toDoubleOrNull()?.toInt(),
            musicKey = attrs?.key,
            keyScale = attrs?.keyScale,
        )
    }

    // Any format carrying a signatureCipher would do; medium Opus is the one YouTube returns for
    // every video, logged in or not, which is why the lookup pins that itag rather than scanning.
    /**
     * Which extractor and cipher decoder produced this video's URLs in THIS run of the app, or null
     * if it has not been extracted yet. Diagnostic only — see [com.maxrave.kotlinytmusicscraper.extractor.ExtractSource].
     */
    fun getExtractSource(videoId: String): String? = ExtractSource.of(videoId)

    private fun getNParam(listFormat: List<PlayerResponse.StreamingData.Format>): String? =
        listFormat
            .firstOrNull { it.itag == ITAG.AUDIO_OPUS_MEDIUM }
            ?.let { format ->
                val sc = format.signatureCipher ?: format.url ?: return null
                val params = parseQueryString(sc)
                val url =
                    params["url"]?.let { URLBuilder(it) }
                        ?: run {
                            Logger.e(TAG, "Could not parse cipher url")
                            return null
                        }
                url.parameters["n"]
            }

    fun download(
        track: SongItem,
        filePath: String,
        videoId: String,
        isVideo: Boolean = false,
    ): Flow<DownloadProgress> =
        channelFlow {
            // Video if videoId is not null
            trySend(DownloadProgress(0.01f))
            player(videoId = videoId)
                .onSuccess { playerResponse ->
                    // A live broadcast has no file to save: player() hands it back as an HLS
                    // playlist with every format emptied, which would otherwise surface as the
                    // misleading "Audio format url is null" below.
                    if (playerResponse.second.videoDetails?.isLive == true) {
                        trySend(DownloadProgress.failed("Live streams cannot be downloaded"))
                        return@channelFlow
                    }
                    val audioFormat =
                        listOf(
                            playerResponse.second.streamingData
                                ?.formats
                                ?.filter { it.isAudio && it.url != null }
                                ?.maxByOrNull { it.bitrate },
                            playerResponse.second.streamingData
                                ?.adaptiveFormats
                                ?.filter { it.isAudio && it.url != null }
                                ?.maxByOrNull { it.bitrate },
                        ).maxByOrNull { it?.bitrate ?: 0 }
                    val videoFormat =
                        listOf(
                            playerResponse.second.streamingData
                                ?.formats
                                ?.filter { !it.isAudio && it.url != null }
                                ?.maxByOrNull { it.bitrate },
                            playerResponse.second.streamingData
                                ?.adaptiveFormats
                                ?.filter { !it.isAudio && it.url != null }
                                ?.maxByOrNull { it.bitrate },
                        ).maxByOrNull { it?.bitrate ?: 0 }
                    Logger.d(TAG, "Audio Format $audioFormat")
                    Logger.d(TAG, "Video Format $videoFormat")
                    val audioUrl =
                        audioFormat?.url ?: run {
                            trySend(DownloadProgress.failed("Audio format url is null"))
                            return@channelFlow
                        }
                    if (isVideo) {
                        runCatching {
                            val videoUrl = videoFormat?.url ?: throw Exception("Video format url is null")
                            val downloadAudioJob = ytMusic.download(audioUrl, ("$filePath.webm"))
                            val downloadVideoJob = ytMusic.download(videoUrl, ("$filePath.mp4"))
                            combine(downloadVideoJob, downloadAudioJob) { videoProgress, audioProgress ->
                                Pair(videoProgress, audioProgress)
                            }.collectLatest { (videoProgress, audioProgress) ->
                                if (videoProgress.isFailedDownload() || audioProgress.isFailedDownload()) {
                                    throw Exception("Download failed")
                                }
                                if (!videoProgress.first || !audioProgress.first) {
                                    trySend(
                                        DownloadProgress(
                                            videoDownloadProgress = videoProgress.second,
                                            audioDownloadProgress = audioProgress.second,
                                            downloadSpeed = if (videoProgress.third != 0) videoProgress.third else audioProgress.third,
                                        ),
                                    )
                                } else {
                                    trySend(DownloadProgress.MERGING)
                                    trySend(
                                        ytMusic.mergeAudioVideoDownload(
                                            filePath,
                                        ),
                                    )
                                }
                            }
                        }.onSuccess {
                            Logger.d(TAG, "Download Video Success")
                        }.onFailure {
                            it.printStackTrace()
                            trySend(DownloadProgress.failed(it.message ?: "Download failed"))
                        }
                    } else {
                        // Song if url is not null
                        runCatching {
                            ytMusic
                                .download(audioUrl, ("$filePath.webm"))
                                .collect { downloadProgress ->
                                    if (!downloadProgress.first) {
                                        trySend(DownloadProgress(audioDownloadProgress = downloadProgress.second))
                                    } else if (downloadProgress.isFailedDownload()) {
                                        throw Exception("Download failed")
                                    } else {
                                        trySend(DownloadProgress(audioDownloadProgress = 1f, isDone = true))
                                    }
                                }
                        }.onSuccess {
                            Logger.d(TAG, "Download only Audio Success")
                            // Convert to mp3
                            trySend(
                                ytMusic.saveAudioWithThumbnail(
                                    filePath,
                                    track,
                                ),
                            )
                        }.onFailure { e ->
                            e.printStackTrace()
                            trySend(DownloadProgress.failed(e.message ?: "Download failed"))
                        }
                    }
                }.onFailure {
                    it.printStackTrace()
                    Logger.d(TAG, "Player Response is null")
                    trySend(DownloadProgress.failed(it.message ?: "Player response is null"))
                }
        }.flowOn(Dispatchers.IO)

    private fun Triple<Boolean, Float, Int>.isFailedDownload(): Boolean = first && second < 1f

    suspend fun is403Url(url: String) = ytMusic.is403Url(url)

    companion object {
        const val MAX_GET_QUEUE_SIZE = 1000

        // Visitor data is a base64 protobuf: bytes 0x0a 0x0b (field 1, length 11) then an 11-char
        // id. "Cg" is fixed; the third char encodes the top 2 bits of the id's first byte, so it is
        // "s" for a digit or "-" and "t" for a letter or "_" ("u"/"v" only for a non-ASCII byte).
        // Matching "Cgt" alone missed every id starting with a digit.
        private val VISITOR_DATA_REGEX = Regex("^Cg[stuv][A-Za-z0-9_-]{15,}")

        const val DEFAULT_VISITOR_DATA = "CgtsZG1ySnZiQWtSbyiMjuGSBg%3D%3D"

        // Rotate native Rust visitorData and session visitorData every 4 hours so long-lived app
        // processes (>24h) never get stuck on yesterday's visitor token and hit googlevideo 403 Source errors.
        private const val RUST_VISITOR_MAX_AGE_MS = 4L * 60L * 60L * 1000L
        internal const val SESSION_VISITOR_MAX_AGE_MS = 4L * 60L * 60L * 1000L
    }
}

private fun isManifestStreamUrl(url: String): Boolean =
    url.contains(".m3u8") || url.contains(".mpd") || url.contains("manifest")

private fun rustAudioItagRank(itag: Int): Int =
    when (itag) {
        251 -> 100
        774 -> 99
        141 -> 98
        140 -> 95
        250 -> 80
        139 -> 70
        249 -> 65
        18 -> 40
        else -> 10
    }

/**
 * Converts a winning [RustRaceResult] into `(itag, url)` pairs while excluding any strictly
 * higher-ranked audio itags that Rust's probe loop already tried and rejected (e.g. HTTP 403 on
 * itag 251 before falling back to verified itag 140), preventing downstream format selection from
 * picking a known-403 URL.
 */
internal fun buildVerifiedRustStreamPairs(rustResult: RustRaceResult): List<Pair<Int, String>> {
    val pairs = mutableListOf<Pair<Int, String>>()
    val hasBestAudio = rustResult.bestAudioItag > 0 && rustResult.bestAudioUrl.isNotBlank()
    val verifiedAudioRank = if (hasBestAudio && rustResult.bestAudioItag != 96) rustAudioItagRank(rustResult.bestAudioItag) else Int.MAX_VALUE
    if (hasBestAudio) {
        pairs.add(rustResult.bestAudioItag to rustResult.bestAudioUrl)
    }
    for (stream in rustResult.streams) {
        if (stream.itag <= 0 || stream.url.isBlank() || stream.url == rustResult.bestAudioUrl) continue
        val isAudioCandidate =
            stream.mimeType.startsWith("audio/", ignoreCase = true) || stream.itag in ITAG.AUDIO
        if (isAudioCandidate && rustAudioItagRank(stream.itag) > verifiedAudioRank) {
            continue
        }
        pairs.add(stream.itag to stream.url)
    }
    val hls = rustResult.hlsManifestUrl?.takeIf { it.isNotBlank() }
    if (hls != null && pairs.none { it.second == hls }) {
        pairs.add(96 to hls)
    }
    return pairs
}

fun inferStreamItag(
    rawItag: Int,
    isAudio: Boolean,
    mimeType: String,
    codec: String,
): Int {
    if (rawItag > 0) return rawItag
    return if (isAudio) {
        if (mimeType.contains("webm", ignoreCase = true) || codec.contains("opus", ignoreCase = true)) {
            251
        } else {
            140
        }
    } else {
        ITAG.VIDEO_720P
    }
}

/**
 * Races [racers] concurrently and returns the VERY FIRST non-null result, immediately cancelling
 * all remaining slower racers. If fast racers return null or throw, keeps waiting for the rest.
 */
suspend fun <T : Any> raceFirstNonNull(
    racers: List<suspend () -> T?>,
): T? {
    if (racers.isEmpty()) return null
    val raceScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
    val callerJob = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
    val cancelHandle = callerJob?.invokeOnCompletion { raceScope.cancel() }
    val channel = kotlinx.coroutines.channels.Channel<T?>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    val jobs =
        racers.map { racer ->
            raceScope.launch {
                val value =
                    try {
                        racer()
                    } catch (c: kotlinx.coroutines.CancellationException) {
                        throw c
                    } catch (_: Throwable) {
                        null
                    }
                channel.trySend(value)
            }
        }
    var winner: T? = null
    try {
        for (i in racers.indices) {
            val next = channel.receive()
            if (next != null) {
                winner = next
                break
            }
        }
    } finally {
        cancelHandle?.dispose()
        jobs.forEach { it.cancel() }
        raceScope.cancel()
        channel.close()
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            kotlinx.coroutines.withTimeoutOrNull(20L) {
                jobs.forEach { it.join() }
            }
        }
    }
    return winner
}

fun mergeNewPipeStreams(
    sigResponse: PlayerResponse,
    streamsList: List<Pair<Int, String>>,
): PlayerResponse {
    val streamingData =
        sigResponse.streamingData
            ?: PlayerResponse.StreamingData(
                formats = emptyList(),
                adaptiveFormats = emptyList(),
                expiresInSeconds = 21540,
                hlsManifestUrl = null,
            )
    val mappedFormats =
        streamingData.formats?.map { format ->
            val url = streamsList.find { it.first == format.itag }?.second
            format.copy(
                url = url,
                contentLength = url?.let(::contentLengthOf) ?: format.contentLength,
            )
        }
    val mappedAdaptive =
        streamingData.adaptiveFormats.map { adaptiveFormat ->
            val url = streamsList.find { it.first == adaptiveFormat.itag }?.second
            adaptiveFormat.copy(
                url = url,
                contentLength = url?.let(::contentLengthOf) ?: adaptiveFormat.contentLength,
            )
        }
    val existingAdaptiveItags =
        mappedAdaptive
            .filter { !it.url.isNullOrEmpty() }
            .mapTo(mutableSetOf()) { it.itag }
    val appendedAdaptive = mutableListOf<PlayerResponse.StreamingData.Format>()
    for ((itag, url) in streamsList) {
        if (url.isBlank() || isManifestStreamUrl(url)) continue
        if (itag !in ITAG.AUDIO && itag !in ITAG.VIDEO) continue
        if (!existingAdaptiveItags.add(itag)) continue
        appendedAdaptive.add(synthesizeNewPipeFormat(itag, url))
    }
    val finalFormats =
        mappedFormats?.let { formats ->
            val copy = formats.toMutableList()
            streamsList
                .filter { isManifestStreamUrl(it.second) }
                .forEach { manifest ->
                    copy.add(
                        PlayerResponse.StreamingData.Format(
                            itag = manifest.first,
                            url = manifest.second,
                            mimeType = "",
                            bitrate = 0,
                            width = if (manifest.first == 96) 1920 else 1080,
                            height = if (manifest.first == 96) 1080 else 720,
                            contentLength = 0,
                            quality = "",
                            fps = 0,
                            qualityLabel = "",
                            averageBitrate = 0,
                            audioQuality = "",
                            approxDurationMs = "",
                            audioSampleRate = 0,
                            audioChannels = 0,
                            loudnessDb = 0.0,
                            lastModified = 0,
                            signatureCipher = "",
                        ),
                    )
                }
            copy.filter { it.itag != 0 }
        }
    val mergedAdaptive = mappedAdaptive + appendedAdaptive
    val hasAnyPlayableUrl =
        mergedAdaptive.any { !it.url.isNullOrEmpty() } ||
            finalFormats?.any { !it.url.isNullOrEmpty() } == true ||
            streamsList.any { it.first == 96 && it.second.isNotBlank() }
    val urlDerivedExpiry =
        deriveExpiresInSecondsFromUrls(
            streamsList.map { it.second },
        )
    val resolvedExpiry =
        listOfNotNull(
            streamingData.expiresInSeconds.takeIf { it > 0 },
            urlDerivedExpiry,
        ).minOrNull() ?: 21540
    return sigResponse.copy(
        playabilityStatus =
            if (hasAnyPlayableUrl && sigResponse.playabilityStatus.status != "OK") {
                sigResponse.playabilityStatus.copy(status = "OK", reason = null)
            } else {
                sigResponse.playabilityStatus
            },
        streamingData =
            streamingData.copy(
                formats = finalFormats,
                adaptiveFormats = mergedAdaptive,
                expiresInSeconds = resolvedExpiry,
                hlsManifestUrl = streamsList.firstOrNull { it.first == 96 }?.second,
            ),
    )
}

private val URL_EXPIRE_PARAM_REGEX = Regex("""[?&]expire=(\d+)""", RegexOption.IGNORE_CASE)

@OptIn(ExperimentalTime::class)
internal fun deriveExpiresInSecondsFromUrls(
    urls: List<String>,
    nowEpochSeconds: Long = Clock.System.now().epochSeconds,
): Int? {
    val earliest =
        urls
            .asSequence()
            .mapNotNull { url -> URL_EXPIRE_PARAM_REGEX.find(url)?.groupValues?.getOrNull(1)?.toLongOrNull() }
            .filter { it > 0L }
            .minOrNull()
            ?: return null
    val remaining = earliest - nowEpochSeconds
    return remaining.coerceIn(0L, 21540L).toInt()
}

private fun synthesizeNewPipeFormat(
    itag: Int,
    url: String,
): PlayerResponse.StreamingData.Format {
    val isAudio = itag in ITAG.AUDIO
    val mimeFromUrl =
        runCatching { url.toKmpUri().getQueryParameter("mime") }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    val isAac = itag == ITAG.AUDIO_AAC_HIGH || itag == ITAG.AUDIO_AAC_MEDIUM
    val codecs =
        when (itag) {
            ITAG.AUDIO_AAC_HIGH, ITAG.AUDIO_AAC_MEDIUM -> "mp4a.40.2"
            in ITAG.AUDIO -> "opus"
            in ITAG.VIDEO -> "avc1.640028"
            else -> null
        }
    val mimeType =
        when {
            mimeFromUrl != null && codecs != null && !mimeFromUrl.contains("codecs") ->
                "$mimeFromUrl; codecs=\"$codecs\""
            mimeFromUrl != null -> mimeFromUrl
            isAac -> "audio/mp4; codecs=\"mp4a.40.2\""
            isAudio -> "audio/webm; codecs=\"opus\""
            else -> "video/mp4; codecs=\"avc1.640028\""
        }
    val bitrate =
        when (itag) {
            ITAG.AUDIO_OPUS_LOW -> 66000
            ITAG.AUDIO_AAC_MEDIUM -> 128000
            ITAG.AUDIO_OPUS_MEDIUM -> 129000
            ITAG.AUDIO_OPUS_HIGH, ITAG.AUDIO_AAC_HIGH -> 256000
            ITAG.VIDEO_360P -> 500000
            ITAG.VIDEO_720P -> 1500000
            ITAG.VIDEO_1080P -> 3000000
            else -> 0
        }
    val (width, height) =
        when (itag) {
            ITAG.VIDEO_360P -> 640 to 360
            ITAG.VIDEO_720P -> 1280 to 720
            ITAG.VIDEO_1080P -> 1920 to 1080
            else -> null to null
        }
    return PlayerResponse.StreamingData.Format(
        itag = itag,
        url = url,
        mimeType = mimeType,
        bitrate = bitrate,
        width = width,
        height = height,
        contentLength = contentLengthOf(url),
        quality = "",
        fps = if (isAudio) null else 30,
        qualityLabel = if (isAudio) null else "${height}p",
        averageBitrate = bitrate,
        audioQuality = if (isAudio) "AUDIO_QUALITY_MEDIUM" else null,
        approxDurationMs = null,
        audioSampleRate = if (isAudio) (if (isAac) 44100 else 48000) else null,
        audioChannels = if (isAudio) 2 else null,
        loudnessDb = null,
        lastModified = null,
        signatureCipher = null,
    )
}
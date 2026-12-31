package com.maxrave.kotlinytmusicscraper

import com.maxrave.domain.extension.now
import kotlinx.coroutines.launch
import com.maxrave.kotlinytmusicscraper.extractor.Extractor
import com.maxrave.kotlinytmusicscraper.models.Context
import com.maxrave.kotlinytmusicscraper.models.SongItem
import com.maxrave.kotlinytmusicscraper.models.WatchEndpoint
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient.Companion.ANDROID
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient.Companion.IOS
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient.Companion.TVHTML5
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient.Companion.TVHTML5_SIMPLY
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient.Companion.WEB
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient.Companion.WEB_EMBEDDED
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient.Companion.WEB_REMIX
import com.maxrave.kotlinytmusicscraper.models.YouTubeLocale
import com.maxrave.kotlinytmusicscraper.models.body.AccountMenuBody
import com.maxrave.kotlinytmusicscraper.models.body.BrowseBody
import com.maxrave.kotlinytmusicscraper.models.body.CreateCommentBody
import com.maxrave.kotlinytmusicscraper.models.body.CreateCommentReplyBody
import com.maxrave.kotlinytmusicscraper.models.body.CreatePlaylistBody
import com.maxrave.kotlinytmusicscraper.models.body.EditPlaylistBody
import com.maxrave.kotlinytmusicscraper.models.body.FormData
import com.maxrave.kotlinytmusicscraper.models.body.GetQueueBody
import com.maxrave.kotlinytmusicscraper.models.body.GetSearchSuggestionsBody
import com.maxrave.kotlinytmusicscraper.models.body.LikeBody
import com.maxrave.kotlinytmusicscraper.models.body.SubscribeBody
import com.maxrave.kotlinytmusicscraper.models.body.NextBody
import com.maxrave.kotlinytmusicscraper.models.body.PerformCommentActionBody
import com.maxrave.kotlinytmusicscraper.models.body.PlayerBody
import com.maxrave.kotlinytmusicscraper.models.body.SearchBody
import com.maxrave.kotlinytmusicscraper.models.response.DownloadProgress
import com.maxrave.kotlinytmusicscraper.models.response.RemoteConfig
import com.maxrave.kotlinytmusicscraper.utils.normalizeCookieString
import com.maxrave.kotlinytmusicscraper.utils.parseCookieString
import com.maxrave.kotlinytmusicscraper.utils.sha1
import com.maxrave.ktorext.configureFastEngine
import com.maxrave.ktorext.curl.CurlLogger
import com.maxrave.ktorext.encoding.brotli
import com.maxrave.ktorext.getEngine
import com.maxrave.logger.Logger
import io.ktor.client.HttpClient
import io.ktor.client.engine.ProxyConfig
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.HttpResponseValidator
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.compression.ContentEncoding
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.logging.DEFAULT
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logging
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.accept
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.request.headers
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.contentType
import io.ktor.http.userAgent
import io.ktor.serialization.kotlinx.json.json
import io.ktor.serialization.kotlinx.protobuf.protobuf
import io.ktor.serialization.kotlinx.xml.xml
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.io.readByteArray
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import nl.adaptivity.xmlutil.XmlDeclMode
import nl.adaptivity.xmlutil.serialization.XML
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.SYSTEM
import okio.buffer
import okio.use
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

private const val TAG = "YouTubeScraperClient"
private const val DOWNLOAD_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
        "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
private const val DEFAULT_PARALLEL_DOWNLOADS = 4
private const val CHUNK_SIZE = 1024L * 1024L // 1MB per chunk
private const val FAST_HEAD_PROBE_BYTES =
    com.maxrave.domain.data.player.HeadChunkCache.MAX_CHUNK_BYTES.toLong() // 128 KiB (~6.5-8.2s Opus/AAC runway)
private const val FAST_PLAYER_FIELD_MASK =
    "playabilityStatus(status,reason)," +
        "streamingData.adaptiveFormats(itag,url,mimeType,bitrate,audioSampleRate,contentLength)," +
        "streamingData.formats(itag,url,mimeType,bitrate,audioSampleRate,contentLength)," +
        "streamingData.expiresInSeconds," +
        "streamingData.hlsManifestUrl," +
        "videoDetails(videoId,title,author,lengthSeconds,isLive,isLiveContent)"

class Ytmusic {
    val normalJson =
        Json {
            ignoreUnknownKeys = true
            explicitNulls = false
            encodeDefaults = true
        }
    private var httpClient = createClient()
    private val clientMutex = Mutex()
    private var downloadClient: HttpClient? = null
    private var externalAudioClient: HttpClient? = null
    private var probeClient: HttpClient? = null

    @kotlin.concurrent.Volatile
    private var lastWarmCdnOrigin: String? = null

    private suspend fun getExternalAudioClient(): HttpClient =
        clientMutex.withLock {
            externalAudioClient ?: HttpClient(getEngine()) {
                configureFastEngine()
                expectSuccess = false
                install(HttpTimeout) {
                    connectTimeoutMillis = 3_000L
                    socketTimeoutMillis = 5_000L
                    requestTimeoutMillis = 6_000L
                }
                install(HttpRedirect) {
                    checkHttpMethod = false
                    allowHttpsDowngrade = true
                }
                if (proxy != null) {
                    engine {
                        proxy = this@Ytmusic.proxy
                    }
                }
            }.also { externalAudioClient = it }
        }

    private suspend fun getProbeClient(): HttpClient =
        clientMutex.withLock {
            probeClient ?: HttpClient(getEngine()) {
                configureFastEngine()
                expectSuccess = false
                install(HttpTimeout) {
                    connectTimeoutMillis = 3_000L
                    socketTimeoutMillis = 3_500L
                    requestTimeoutMillis = 4_000L
                }
                install(HttpRedirect) {
                    checkHttpMethod = false
                    allowHttpsDowngrade = true
                }
                if (proxy != null) {
                    engine {
                        proxy = this@Ytmusic.proxy
                    }
                }
            }.also { probeClient = it }
        }

    private fun getDownloadClient(): HttpClient =
        downloadClient ?: HttpClient(getEngine()) {
            configureFastEngine()
            expectSuccess = true
            install(HttpRedirect) {
                checkHttpMethod = false
                allowHttpsDowngrade = true
            }
            if (proxy != null) {
                engine {
                    proxy = this@Ytmusic.proxy
                }
            }
            // Disable logging for download - significantly improves performance
            // Note: Don't install Logging plugin for download client
        }.also { downloadClient = it }

    var cookiePath: Path? = null

    var locale =
        YouTubeLocale(
            gl = getCountry(),
            hl = getLanguage(),
        )
    var visitorData: String? = null
    var dataSyncId: String? = null
    private var poTokenChallengeRequestKey = "O43z0dpjhgX20SCx4KAo"
    var cookie: String? = null
        set(value) {
            field = value
            cookieMap = if (value.isNullOrBlank()) emptyMap() else parseCookieString(value)
            extractor.logIn(value?.takeIf { it.isNotBlank() }?.let(::normalizeCookieString))
        }

    var pageId: String? = null

    // Index of the Google account inside the browser session the cookie came from
    // (the `authuser` query param on youtube.com). A brand channel's pageId is only
    // valid together with the authuser that owns it; sending 0 for a channel of the
    // second signed-in account makes YouTube answer as if not logged in.
    var authUser: Int = 0

    // TIDAL credentials. Empty until CommonRepositoryImpl pushes the values fetched from the
    // remote config (cached in DataStore). Deliberately NOT hard-coded in source — while
    // empty, TIDAL metadata lookups fail silently until the first successful fetch.
    var tidalClientId: String = ""
    var tidalClientSecret: String = ""

    private var cookieMap = emptyMap<String, String>()

    var proxy: ProxyConfig? = null
        set(value) {
            if (field == value) return
            field = value
            httpClient.close()
            httpClient = createClient()
            externalAudioClient?.let { runCatching { it.close() } }
            externalAudioClient = null
            probeClient?.let { runCatching { it.close() } }
            probeClient = null
            downloadClient?.let { runCatching { it.close() } }
            downloadClient = null
        }

    private val extractor = Extractor()

    init {
        extractor.init()
        extractor.warmUp()
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun createClient() =
        HttpClient(getEngine()) {
            configureFastEngine()
            expectSuccess = true
            // Speed: CurlLogger and Logging(LogLevel.ALL) cloned and printed every request/response
            // body (and leaked cookies) on the hot path. Removed. sign-in on this client lands in the app log in one place. Host and path
            // only: the query and headers carry the cookie and the account.
            HttpResponseValidator {
                handleResponseExceptionWithRequest { cause, request ->
                    val status =
                        (cause as? ClientRequestException)?.response?.status
                            ?: return@handleResponseExceptionWithRequest
                    if (status == HttpStatusCode.Unauthorized || status == HttpStatusCode.Forbidden) {
                        Logger.w("Auth", "YouTube: ${request.url.host}${request.url.encodedPath} answered ${status.value}")
                    }
                }
            }
            install(HttpRedirect) {
                checkHttpMethod = false
                allowHttpsDowngrade = true
            }
            install(ContentNegotiation) {
                protobuf()
                json(
                    normalJson,
                )
                xml(
                    format =
                        XML {
                            xmlDeclMode = XmlDeclMode.Charset
                            autoPolymorphic = true
                        },
                    contentType = ContentType.Text.Xml,
                )
            }

            install(ContentEncoding) {
                brotli(1.0F)
                gzip(0.9F)
                deflate(0.8F)
            }

            if (proxy != null) {
                engine {
                    proxy = this@Ytmusic.proxy
                }
            }

            defaultRequest {
                url("https://music.youtube.com/youtubei/v1/")
            }
        }

    internal fun HttpRequestBuilder.mask(value: String = "*") = header("X-Goog-FieldMask", value)

    private fun isMainYouTubeClient(client: YouTubeClient): Boolean =
        client == WEB || client == TVHTML5 || client == TVHTML5_SIMPLY || client == WEB_EMBEDDED

    private fun innertubeEndpoint(
        client: YouTubeClient,
        endpoint: String,
    ): String =
        if (isMainYouTubeClient(client)) {
            "https://www.youtube.com/youtubei/v1/$endpoint"
        } else {
            endpoint
        }

    @OptIn(ExperimentalTime::class)
    private fun HttpRequestBuilder.ytClient(
        client: YouTubeClient,
        setLogin: Boolean = false,
        isUsingReferer: Boolean = true,
        customCookie: String? = null,
    ) {
        val origin = if (isMainYouTubeClient(client)) "https://www.youtube.com" else "https://music.youtube.com"
        contentType(ContentType.Application.Json)
        headers {
            append("X-Goog-Api-Format-Version", "1")
            append("X-YouTube-Client-Name", "${client.xClientName ?: 1}")
            append("X-YouTube-Client-Version", client.clientVersion)
            append("Origin", origin)
            append("x-origin", origin)
            if (isUsingReferer) {
                append("Referer", client.referer ?: "$origin/")
            }
            if (setLogin) {
                val effectiveCookie = customCookie ?: this@Ytmusic.cookie
                if (!effectiveCookie.isNullOrBlank()) {
                    append("X-Goog-Authuser", authUser.toString())
                    pageId?.let {
                        append("X-Goog-Pageid", it)
                    }
                    append("Cookie", effectiveCookie)
                    val map = if (customCookie != null) parseCookieString(customCookie) else cookieMap
                    val sapisidCookie = map["SAPISID"] ?: map["__Secure-3PAPISID"]
                    if (sapisidCookie != null) {
                        val currentTime = Clock.System.now().epochSeconds
                        val sapisidHash = sha1("$currentTime $sapisidCookie $origin")
                        Logger.d(TAG, "SAPI SID Hash: SAPISIDHASH ${currentTime}_$sapisidHash")
                        append("Authorization", "SAPISIDHASH ${currentTime}_$sapisidHash")
                    }
                }
            }
        }
        userAgent(client.userAgent)
        parameter("prettyPrint", false)
    }

    @OptIn(ExperimentalTime::class)
    internal fun getAuthorizationHeader(): String? =
        cookie?.takeIf { it.isNotBlank() }?.let {
            val sapisidCookie = cookieMap["SAPISID"] ?: cookieMap["__Secure-3PAPISID"] ?: return@let null
            val currentTime = Clock.System.now().epochSeconds
            val sapisidHash = sha1("$currentTime $sapisidCookie https://music.youtube.com")
            Logger.d(TAG, "SAPI SID Hash: SAPISIDHASH ${currentTime}_$sapisidHash")
            "SAPISIDHASH ${currentTime}_$sapisidHash"
        }

    fun getNewPipePlayer(
        videoId: String,
        noLogIn: Boolean = false,
    ): List<Pair<Int, String>> = extractor.newPipePlayer(videoId, noLogIn)

    fun invalidateExtractor() = extractor.invalidateDecoder()

    fun getLiveHlsUrl(videoId: String): String? = extractor.liveHlsUrl(videoId)

    fun mergeAudioVideoDownload(filePath: String): DownloadProgress = extractor.mergeAudioVideoDownload(filePath)

    fun saveAudioWithThumbnail(
        filePath: String,
        track: SongItem,
    ) = extractor.saveAudioWithThumbnail(filePath, track)

    suspend fun search(
        client: YouTubeClient,
        query: String? = null,
        params: String? = null,
        continuation: String? = null,
    ) = httpClient.post("search") {
        ytClient(client, true)
        setBody(
            SearchBody(
                context = client.toContext(locale, visitorData),
                query = query,
                params = params,
            ),
        )
        parameter("continuation", continuation)
        parameter("ctoken", continuation)
    }

    suspend fun returnYouTubeDislike(videoId: String) =
        httpClient.get("https://returnyoutubedislikeapi.com/Votes?videoId=$videoId") {
            contentType(ContentType.Application.Json)
        }

    suspend fun ghostRequest(
        videoId: String,
        playlistId: String?,
    ) = httpClient
        .get(
            "https://www.youtube.com/watch?v=$videoId&bpctr=9999999999&has_verified=1"
                .let {
                    if (playlistId != null) "$it&list=$playlistId" else it
                },
        ) {
            headers {
                header("Connection", "close")
                header("Host", "www.youtube.com")
                header("Cookie", if (cookie.isNullOrEmpty()) "PREF=hl=en&tz=UTC; SOCS=CAI" else cookie)
                header("Sec-Fetch-Mode", "navigate")
                header(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/94.0.4606.71 Safari/537.36",
                )
            }
        }

    private fun HttpRequestBuilder.poHeader() {
        headers {
            header("accept", "*/*")
            header("origin", "https://www.youtube.com")
            header("content-type", "application/json+protobuf")
            header("priority", "u=1, i")
            header("referer", "https://www.youtube.com/")
            header("sec-ch-ua", "\"Microsoft Edge\";v=\"131\", \"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"")
            header("sec-ch-ua-mobile", "?0")
            header("sec-ch-ua-platform", "\"macOS\"")
            header("sec-fetch-dest", "empty")
            header("sec-fetch-mode", "cors")
            header("sec-fetch-site", "cross-site")
            header(
                "user-agent",
                "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0",
            )
            header("x-goog-api-key", "AIzaSyDyT5W0Jh49F30Pqqtyfdf7pDLFKLJoAnw")
            header("x-user-agent", "grpc-web-javascript/0.1")
        }
    }

    suspend fun createPoTokenChallenge() =
        httpClient.post(
            "https://jnn-pa.googleapis.com/\$rpc/google.internal.waa.v1.Waa/Create",
        ) {
            poHeader()
            setBody("[\"$poTokenChallengeRequestKey\"]")
        }

    suspend fun generatePoToken(challenge: String) =
        httpClient.post(
            "https://jnn-pa.googleapis.com/\$rpc/google.internal.waa.v1.Waa/GenerateIT",
        ) {
            poHeader()
            setBody("[\"$poTokenChallengeRequestKey\", \"$challenge\"]")
        }

//    curl 'https://jnn-pa.googleapis.com/$rpc/google.internal.waa.v1.Waa/Create' \
//    -H 'accept: */*' \
//    -H 'accept-language: vi,en;q=0.9,en-GB;q=0.8,en-US;q=0.7' \
//    -H 'content-type: application/json+protobuf' \
//    -H 'origin: https://www.youtube.com' \
//    -H 'priority: u=1, i' \
//    -H 'referer: https://www.youtube.com/' \
//    -H 'sec-ch-ua: "Microsoft Edge";v="131", "Chromium";v="131", "Not_A Brand";v="24"' \
//    -H 'sec-ch-ua-mobile: ?0' \
//    -H 'sec-ch-ua-platform: "macOS"' \
//    -H 'sec-fetch-dest: empty' \
//    -H 'sec-fetch-mode: cors' \
//    -H 'sec-fetch-site: cross-site' \
//    -H 'user-agent: Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0' \
//    -H 'x-goog-api-key: AIzaSyDyT5W0Jh49F30Pqqtyfdf7pDLFKLJoAnw' \
//    -H 'x-user-agent: grpc-web-javascript/0.1' \
//    --data-raw '["O43z0dpjhgX20SCx4KAo"]'

    /**
     * The player request a live broadcast is resolved with, made as the YouTube Android app: its HLS
     * playlist plays on without a PoToken. Measured 2026-10-01 on two live stations — every other
     * client stops somewhere:
     *  - WEB_REMIX, WEB, web_safari, MWEB: the playlists load, every segment is refused (403).
     *  - IOS 21.26.4, TVHTML5: no HLS at all.
     *  - ANDROID_VR 1.65.10: plays, then every segment past ~30 s is refused while the playlist
     *    keeps refreshing — mpv sits on "loading" for good.
     *  - ANDROID 21.26.364: 130 s straight, segments 200 throughout.
     * The client takes no cookies, so the session is left out, and so is its visitorData: see
     * [anonymousVisitorData].
     *
     * @param anonymousVisitorData a visitor id fetched without the session, so a request that carries
     * no cookie is not tied to the signed-in account either. The ANDROID_VR client this replaced was
     * refused outright (LOGIN_REQUIRED) with the session's own visitor id; ANDROID takes either.
     */
    suspend fun liveStreamPlayer(
        videoId: String,
        anonymousVisitorData: String,
    ) = anonymousClientPlayer(ANDROID, videoId, anonymousVisitorData)

    suspend fun anonymousClientPlayer(
        client: YouTubeClient,
        videoId: String,
        anonymousVisitorData: String?,
    ) = httpClient.post("https://www.youtube.com/youtubei/v1/player") {
        contentType(ContentType.Application.Json)
        header(HttpHeaders.UserAgent, client.userAgent)
        header("X-YouTube-Client-Name", "${client.xClientName ?: client.clientName}")
        header("X-YouTube-Client-Version", client.clientVersion)
        header("X-Goog-FieldMask", FAST_PLAYER_FIELD_MASK)
        if (client == WEB_EMBEDDED) {
            header("Origin", "https://www.youtube.com")
            header("Referer", "https://www.youtube.com/")
        }
        if (!anonymousVisitorData.isNullOrBlank()) {
            header("X-Goog-Visitor-Id", anonymousVisitorData)
        }
        val baseContext = client.toContext(locale, anonymousVisitorData)
        val requestContext =
            if (client == TVHTML5_SIMPLY || client == WEB_EMBEDDED) {
                baseContext.copy(thirdParty = Context.ThirdParty(embedUrl = "https://www.youtube.com/"))
            } else {
                baseContext
            }
        setBody(
            PlayerBody(
                context = requestContext,
                videoId = videoId,
                playlistId = null,
                cpn = null,
            ),
        )
        if (client != WEB_EMBEDDED && client.api_key.isNotBlank()) {
            parameter("key", client.api_key)
        }
        parameter("prettyPrint", false)
    }

    suspend fun noLogInPlayer(
        videoId: String,
        cookie: String,
        visitorData: String?,
        poToken: String,
    ) = httpClient.post("https://www.youtube.com/youtubei/v1/player") {
        accept(ContentType.Application.Json)
        contentType(ContentType.Application.Json)
        header("Host", "www.youtube.com")
        header("Origin", "https://www.youtube.com")
        header("Sec-Fetch-Mode", "navigate")
        header(HttpHeaders.UserAgent, IOS.userAgent)
        header(
            "Set-Cookie",
            cookie,
        )
        header("X-Goog-Visitor-Id", visitorData ?: this@Ytmusic.visitorData)
        header("X-YouTube-Client-Name", IOS.clientName)
        header("X-YouTube-Client-Version", IOS.clientVersion)
        setBody(
            PlayerBody(
                context = IOS.toContext(locale, null),
                playlistId = null,
                cpn = null,
                videoId = videoId,
                playbackContext = PlayerBody.PlaybackContext(),
                serviceIntegrityDimensions =
                    PlayerBody.ServiceIntegrityDimensions(
                        poToken = poToken,
                    ),
            ),
        )
        parameter("prettyPrint", false)
    }

    suspend fun getSimpMusicChart() =
        httpClient.get("https://chart.simpmusic.org/api/playlists") {
            accept(ContentType.Application.Json)
            contentType(ContentType.Application.Json)
        }

    private val contentRangeTotalRegex = Regex("""bytes\s+0-\d+/(\d+)""", RegexOption.IGNORE_CASE)

    /**
     * Probes an extracted media URL with a 128 KiB byte-range GET (`bytes=0-131071`, ~6.5-8.2 s
     * of Opus/AAC), verifies both a 2xx status and genuine non-HTML/JSON media payload bytes
     * (`>= 64` bytes), and stores the captured head chunk in
     * [com.maxrave.domain.data.player.HeadChunkCache] when upstream honors HTTP 206 Partial
     * Content from byte 0 so playback starts from RAM in 0 ms without a 2-3 s tail handoff stall.
     */
    suspend fun probeAndCaptureHeadChunk(
        url: String,
        userAgent: String? = null,
        cacheHead: Boolean = true,
    ): Pair<ByteArray, Long?>? =
        try {
            val probeBytes = if (cacheHead) FAST_HEAD_PROBE_BYTES else 64L
            val effectiveUserAgent = userAgent?.takeIf { it.isNotBlank() } ?: YouTubeClient.userAgentForStreamUrl(url)
            withTimeoutOrNull(3_500L) {
                var captured: Pair<ByteArray, Long?>? = null
                getProbeClient()
                    .prepareRequest {
                        url(url)
                        header(HttpHeaders.Range, "bytes=0-${probeBytes - 1L}")
                        header(HttpHeaders.UserAgent, effectiveUserAgent)
                    }.execute { res ->
                        if (res.status.value in 200..299) {
                            val contentRange = res.headers[HttpHeaders.ContentRange].orEmpty()
                            val rangeTotal =
                                contentRangeTotalRegex.find(contentRange)?.groupValues?.getOrNull(1)?.toLongOrNull()
                            val totalBytes =
                                rangeTotal
                                    ?: if (res.status.value == 200) {
                                        res.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                                    } else {
                                        null
                                    }
                            val packet = res.bodyAsChannel().readRemaining(probeBytes)
                            val bytes = packet.readByteArray()
                            if (bytes.size >= 64) {
                                val b0 = bytes[0].toInt() and 0xFF
                                if (b0 != '<'.code && b0 != '{'.code && b0 != '['.code) {
                                    // Only populate HeadChunkCache when upstream honored HTTP 206
                                    // Partial Content from byte 0 with a valid Content-Range total;
                                    // caching a 200 OK response from a server that ignores Range
                                    // causes tail Range requests to re-send byte 0 mid-stream.
                                    if (cacheHead && res.status.value == 206 && rangeTotal != null && rangeTotal > 0L) {
                                        com.maxrave.domain.data.player.HeadChunkCache.put(url, bytes, rangeTotal)
                                    }
                                    val hostEnd = url.indexOf('/', startIndex = 8)
                                    if (hostEnd > 8 && url.contains("googlevideo.com", ignoreCase = true)) {
                                        lastWarmCdnOrigin = url.substring(0, hostEnd)
                                    }
                                    captured = bytes to totalBytes
                                }
                            }
                        }
                    }
                captured
            }
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (_: Throwable) {
            null
        }

    internal enum class StreamProbeOutcome {
        OK,
        HEAD_FAILED,
        PO_TOKEN_403,
    }

    /**
     * Verifies a candidate stream URL end-to-end before returning it from the Kotlin racer:
     * 1. Captures the 128 KiB head chunk (`bytes=0-131071`) into [HeadChunkCache].
     * 2. For `googlevideo.com` non-manifest URLs larger than 768 KiB (`786_432` bytes), also
     *    probes a 16-byte range past YouTube's PO-token cliff (`bytes=1048576-1048591` or
     *    `bytes=786432-786447`). If the cliff returns non-2xx (e.g. HTTP 403 on a bucketed
     *    `visitorData` token), immediately evicts the poisoned head chunk from [HeadChunkCache]
     *    and returns [StreamProbeOutcome.PO_TOKEN_403] so the racer can rotate `visitorData`.
     */
    internal suspend fun verifyStreamAndCaptureHeadChunk(
        url: String,
        userAgent: String? = null,
        forceMidStreamCheck: Boolean = false,
    ): StreamProbeOutcome {
        val effectiveUa = userAgent?.takeIf { it.isNotBlank() } ?: YouTubeClient.userAgentForStreamUrl(url)
        val head = probeAndCaptureHeadChunk(url, userAgent = effectiveUa, cacheHead = true) ?: return StreamProbeOutcome.HEAD_FAILED
        val isManifest = url.contains(".m3u8", ignoreCase = true) || url.contains(".mpd", ignoreCase = true)
        val shouldCheckCliff =
            !isManifest &&
                (forceMidStreamCheck || url.contains("googlevideo.com", ignoreCase = true))
        if (!shouldCheckCliff) return StreamProbeOutcome.OK
        val totalBytes = head.second ?: com.maxrave.kotlinytmusicscraper.extractor.contentLengthOf(url)
        val cliffOffset =
            when {
                totalBytes == null -> return StreamProbeOutcome.OK
                totalBytes > 1_048_640L -> 1_048_576L
                totalBytes > 786_496L -> 786_432L
                else -> return StreamProbeOutcome.OK
            }
        val cliffOk =
            probeByteRangeReachable(
                url = url,
                startByte = cliffOffset,
                lengthBytes = 16L,
                userAgent = effectiveUa,
            )
        if (!cliffOk) {
            com.maxrave.domain.data.player.HeadChunkCache.remove(url)
            return StreamProbeOutcome.PO_TOKEN_403
        }
        return StreamProbeOutcome.OK
    }

    suspend fun test403Error(
        url: String,
        userAgent: String? = null,
    ): Boolean = verifyStreamAndCaptureHeadChunk(url, userAgent) == StreamProbeOutcome.OK

    /**
     * Pre-warms the JS cipher runtime and HTTP/2 + TLS keep-alive pools to YouTube & YouTube Music
     * on app launch so the very first song tap pays zero cold-socket handshake latency.
     */
    suspend fun warmUpConnections() {
        extractor.warmUp()
        kotlinx.coroutines.coroutineScope {
            launch {
                runCatching {
                    withTimeoutOrNull(2_500L) {
                        httpClient.get("https://music.youtube.com/generate_204")
                    }
                }
            }
            launch {
                runCatching {
                    withTimeoutOrNull(2_500L) {
                        httpClient.get("https://www.youtube.com/generate_204")
                    }
                }
            }
            launch {
                runCatching {
                    withTimeoutOrNull(2_500L) {
                        val cdnOrigin = lastWarmCdnOrigin ?: "https://redirector.googlevideo.com"
                        getProbeClient().get("$cdnOrigin/generate_204")
                    }
                }
            }
        }
    }

    suspend fun player(
        client: YouTubeClient,
        videoId: String,
        playlistId: String?,
        cpn: String?,
        signatureTimestamp: Int? = null,
        setLogin: Boolean = true,
    ) = httpClient.post(innertubeEndpoint(client, "player")) {
        ytClient(client, setLogin = setLogin)
        setBody(
            PlayerBody(
                context =
                    client.toContext(locale, visitorData).let {
                        if (client == TVHTML5) {
                            it.copy(
                                thirdParty =
                                    Context.ThirdParty(
                                        embedUrl = "https://www.youtube.com/watch?v=$videoId",
                                    ),
                            )
                        } else {
                            it
                        }
                    },
                videoId = videoId,
                playlistId = playlistId,
                cpn = cpn,
                playbackContext =
                    PlayerBody.PlaybackContext(
                        contentPlaybackContext =
                            PlayerBody.PlaybackContext.ContentPlaybackContext(
                                signatureTimestamp = signatureTimestamp ?: 20073,
                            ),
                    ),
//                serviceIntegrityDimensions =
//                    if (poToken != null) {
//                        PlayerBody.ServiceIntegrityDimensions(
//                            poToken = poToken,
//                        )
//                    } else {
//                        null
//                    },
            ),
        )
    }

    suspend fun pipedStreams(
        videoId: String,
        pipedInstance: String,
    ) = httpClient.get("$pipedInstance/streams/$videoId") {
        contentType(ContentType.Application.Json)
    }

    suspend fun getSuggestQuery(query: String) =
        httpClient.get("http://suggestqueries.google.com/complete/search") {
            contentType(ContentType.Application.Json)
            parameter("client", "firefox")
            parameter("ds", "yt")
            parameter("q", query)
        }

    suspend fun getYouTubeCaption(url: String) =
        httpClient.get(url) {
            contentType(ContentType.Text.Xml)
            headers {
                append(HttpHeaders.Accept, "text/xml; charset=UTF-8")
            }
        }

    suspend fun createYouTubePlaylist(
        title: String,
        listVideoId: List<String>?,
    ) = httpClient.post("playlist/create") {
        ytClient(WEB_REMIX, setLogin = true)
        setBody(
            CreatePlaylistBody(
                context = WEB_REMIX.toContext(locale, visitorData),
                title = title,
                videoIds = listVideoId,
            ),
        )
    }

    suspend fun editYouTubePlaylist(
        playlistId: String,
        title: String? = null,
    ) = httpClient.post("browse/edit_playlist") {
        ytClient(WEB_REMIX, setLogin = true)
        setBody(
            EditPlaylistBody(
                context = WEB_REMIX.toContext(locale, visitorData),
                playlistId = playlistId.removePrefix("VL"),
                actions =
                    listOf(
                        EditPlaylistBody.Action(
                            action = "ACTION_SET_PLAYLIST_NAME",
                            playlistName = title ?: "",
                        ),
                    ),
            ),
        )
    }

    /**
     * Step 1 of setting a playlist cover: reserve a resumable upload slot.
     *
     * The upload id is returned in the `x-guploader-uploadid` RESPONSE HEADER, not in the body —
     * the body is empty. This is Google's generic resumable-upload handshake, which is why the
     * host is music.youtube.com but the path is outside the usual /youtubei/v1 tree.
     */
    suspend fun getPlaylistThumbnailUploadSlot(contentLength: Int) =
        httpClient.post("https://music.youtube.com/playlist_image_upload/playlist_custom_thumbnail") {
            ytClient(WEB_REMIX, setLogin = true)
            headers {
                append("X-Goog-Upload-Command", "start")
                append("X-Goog-Upload-Protocol", "resumable")
                append("X-Goog-Upload-Header-Content-Length", contentLength.toString())
            }
        }

    /** Step 2: send the bytes and finalise, which answers with the blob id. */
    suspend fun uploadPlaylistThumbnail(
        uploadId: String,
        image: ByteArray,
    ) = httpClient.post("https://music.youtube.com/playlist_image_upload/playlist_custom_thumbnail") {
        ytClient(WEB_REMIX, setLogin = true)
        parameter("upload_id", uploadId)
        parameter("upload_protocol", "resumable")
        headers {
            append("X-Goog-Upload-Command", "upload, finalize")
            append("X-Goog-Upload-Offset", "0")
        }
        setBody(image)
    }

    /** Step 3: attach the uploaded blob to the playlist. */
    suspend fun setYouTubePlaylistCustomThumbnail(
        playlistId: String,
        blobId: String,
    ) = httpClient.post("browse/edit_playlist") {
        ytClient(WEB_REMIX, setLogin = true)
        setBody(
            EditPlaylistBody(
                context = WEB_REMIX.toContext(locale, visitorData),
                playlistId = playlistId.removePrefix("VL"),
                actions =
                    listOf(
                        EditPlaylistBody.Action(
                            action = "ACTION_SET_CUSTOM_THUMBNAIL",
                            addedCustomThumbnail =
                                EditPlaylistBody.AddedCustomThumbnail(
                                    playlistScottyEncryptedBlobId = blobId,
                                ),
                        ),
                    ),
            ),
        )
    }

    suspend fun addItemYouTubePlaylist(
        playlistId: String,
        videoId: String,
    ) = httpClient.post("browse/edit_playlist") {
        ytClient(WEB_REMIX, setLogin = true)
        setBody(
            EditPlaylistBody(
                context = WEB_REMIX.toContext(locale, visitorData),
                playlistId = playlistId.removePrefix("VL"),
                actions =
                    listOf(
                        EditPlaylistBody.Action(
                            playlistName = null,
                            action = "ACTION_ADD_VIDEO",
                            addedVideoId = videoId,
                        ),
                    ),
            ),
        )
    }

    suspend fun removeItemYouTubePlaylist(
        playlistId: String,
        videoId: String,
        setVideoId: String,
    ) = httpClient.post("browse/edit_playlist") {
        ytClient(WEB_REMIX, setLogin = true)
        setBody(
            EditPlaylistBody(
                context = WEB_REMIX.toContext(locale, visitorData),
                playlistId = playlistId.removePrefix("VL"),
                actions =
                    listOf(
                        EditPlaylistBody.Action(
                            action = "ACTION_REMOVE_VIDEO",
                            removedVideoId = videoId,
                            setVideoId = setVideoId,
                        ),
                    ),
            ),
        )
    }

    /**
     * Move a playlist item before another item.
     * @param playlistId The YouTube playlist ID
     * @param setVideoId The setVideoId of the item to move
     * @param movedSetVideoIdSuccessor The setVideoId of the item that should come AFTER the moved item.
     *        If null, the item is moved to the end of the playlist.
     */
    suspend fun moveItemYouTubePlaylist(
        playlistId: String,
        setVideoId: String,
        movedSetVideoIdSuccessor: String? = null,
    ) = httpClient.post("browse/edit_playlist") {
        ytClient(WEB_REMIX, setLogin = true)
        setBody(
            EditPlaylistBody(
                context = WEB_REMIX.toContext(locale, visitorData),
                playlistId = playlistId.removePrefix("VL"),
                actions =
                    listOf(
                        EditPlaylistBody.Action(
                            action = "ACTION_MOVE_VIDEO_BEFORE",
                            setVideoId = setVideoId,
                            movedSetVideoIdSuccessor = movedSetVideoIdSuccessor,
                        ),
                    ),
            ),
        )
    }

    /***
     * SponsorBlock testing
     * @author maxrave-dev
     */

    suspend fun getSkipSegments(videoId: String) =
        httpClient.get("https://sponsor.ajay.app/api/skipSegments/") {
            contentType(ContentType.Application.Json)
            parameter("videoID", videoId)
            parameter("category", "sponsor")
            parameter("category", "selfpromo")
            parameter("category", "interaction")
            parameter("category", "intro")
            parameter("category", "outro")
            parameter("category", "preview")
            parameter("category", "music_offtopic")
            parameter("category", "poi_highlight")
            parameter("category", "filler")
            parameter("service", "YouTube")
        }

    suspend fun checkForGithubReleaseUpdate() =
        httpClient.get("https://api.github.com/repos/hreyner7-collab/SimpMusic-HeyJarvis/releases/latest") {
            contentType(ContentType.Application.Json)
        }

    suspend fun checkForFdroidUpdate() =
        httpClient.get("https://f-droid.org/api/v1/packages/com.maxrave.simpmusic") {
            contentType(ContentType.Application.Json)
        }

    suspend fun fdroidMetadata() =
        httpClient.get(
            "https://raw.githubusercontent.com/f-droid/fdroiddata/master/metadata/com.maxrave.simpmusic.yml",
        )

    suspend fun playlist(playlistId: String) =
        httpClient.post("browse") {
            ytClient(WEB_REMIX, !cookie.isNullOrEmpty())
            setBody(
                BrowseBody(
                    context =
                        WEB_REMIX.toContext(
                            locale,
                            visitorData,
                        ),
                    browseId = playlistId,
                    params = "wAEB",
                ),
            )
            parameter("alt", "json")
        }

    suspend fun browse(
        client: YouTubeClient,
        browseId: String? = null,
        params: String? = null,
        continuation: String? = null,
        countryCode: String? = null,
        setLogin: Boolean = false,
    ) = httpClient.post("browse") {
        ytClient(client, if (setLogin) true else cookie != "" && cookie != null, isUsingReferer = false)

        if (continuation != null && browseId != null) {
            setBody(
                BrowseBody(
                    context = client.toContext(locale, visitorData),
                    browseId = browseId.ifEmpty { null },
                    params = params,
                    continuation = continuation,
                ),
            )
        } else if (continuation != null) {
            setBody(
                BrowseBody(
                    context = client.toContext(locale, visitorData),
                    params = params,
                    continuation = continuation,
                ),
            )
        } else if (countryCode != null) {
            setBody(
                BrowseBody(
                    context = client.toContext(locale, visitorData),
                    browseId = if (browseId.isNullOrEmpty()) null else browseId,
                    params = params,
                    formData = FormData(listOf(countryCode)),
                ),
            )
        } else {
            setBody(
                BrowseBody(
                    context = client.toContext(locale, visitorData),
                    browseId = if (browseId.isNullOrEmpty()) null else browseId,
                    params = params,
                ),
            )
        }
    }

    suspend fun nextCustom(
        client: YouTubeClient,
        videoId: String,
    ) = httpClient.post("next") {
        ytClient(client, setLogin = false)
        setBody(
            BrowseBody(
                context = client.toContext(locale, visitorData),
                browseId = null,
                params = "wAEB",
                enablePersistentPlaylistPanel = true,
                isAudioOnly = true,
                tunerSettingValue = "AUTOMIX_SETTING_NORMAL",
                playlistId = "RDAMVM$videoId",
                watchEndpointMusicSupportedConfigs =
                    WatchEndpoint.WatchEndpointMusicSupportedConfigs(
                        WatchEndpoint.WatchEndpointMusicSupportedConfigs.WatchEndpointMusicConfig(
                            musicVideoType = "MUSIC_VIDEO_TYPE_ATV",
                        ),
                    ),
            ),
        )
        parameter("alt", "json")
    }

    suspend fun nextCtoken(
        client: YouTubeClient,
        continuation: String,
    ) = httpClient.post("browse") {
        ytClient(client, setLogin = true)
        parameter("ctoken", continuation)
        parameter("continuation", continuation)
        parameter("type", "next")
        parameter("prettyPrint", false)
        setBody(
            BrowseBody(
                context = client.toContext(locale, visitorData),
            ),
        )
    }

    suspend fun next(
        client: YouTubeClient,
        videoId: String?,
        playlistId: String?,
        playlistSetVideoId: String?,
        index: Int?,
        params: String?,
        continuation: String? = null,
    ) = httpClient.post(innertubeEndpoint(client, "next")) {
        ytClient(client, setLogin = true)
        setBody(
            NextBody(
                context = client.toContext(locale, visitorData),
                videoId = videoId,
                playlistId = playlistId,
                playlistSetVideoId = playlistSetVideoId,
                index = index,
                params = params,
                continuation = continuation,
            ),
        )
    }

    // Comment writes go out as YouTube Music's own web client does, signed in.
    suspend fun createComment(
        createCommentParams: String,
        text: String,
    ) = httpClient.post("comment/create_comment") {
        ytClient(WEB_REMIX, setLogin = true)
        setBody(
            CreateCommentBody(
                context = WEB_REMIX.toContext(locale, visitorData),
                createCommentParams = createCommentParams,
                commentText = text,
            ),
        )
    }

    suspend fun createCommentReply(
        createReplyParams: String,
        text: String,
    ) = httpClient.post("comment/create_comment_reply") {
        ytClient(WEB_REMIX, setLogin = true)
        setBody(
            CreateCommentReplyBody(
                context = WEB_REMIX.toContext(locale, visitorData),
                createReplyParams = createReplyParams,
                commentText = text,
            ),
        )
    }

    suspend fun performCommentAction(action: String) =
        httpClient.post("comment/perform_comment_action") {
            ytClient(WEB_REMIX, setLogin = true)
            setBody(
                PerformCommentActionBody(
                    context = WEB_REMIX.toContext(locale, visitorData),
                    actions = listOf(action),
                ),
            )
        }

    suspend fun getSearchSuggestions(
        client: YouTubeClient,
        input: String,
    ) = httpClient.post("music/get_search_suggestions") {
        ytClient(client)
        setBody(
            GetSearchSuggestionsBody(
                context = client.toContext(locale, visitorData),
                input = input,
            ),
        )
    }

    suspend fun getQueue(
        client: YouTubeClient,
        videoIds: List<String>?,
        playlistId: String?,
    ) = httpClient.post("music/get_queue") {
        ytClient(client)
        setBody(
            GetQueueBody(
                context = client.toContext(locale, visitorData),
                videoIds = videoIds,
                playlistId = playlistId,
            ),
        )
    }

    suspend fun getSwJsData() = httpClient.get("https://music.youtube.com/sw.js_data")

    suspend fun getYouTubeSwJsData() = httpClient.get("https://www.youtube.com/sw.js_data")

    suspend fun accountMenu(
        customCookie: String? = null,
        client: YouTubeClient,
    ) = httpClient.post("account/account_menu") {
        ytClient(client, setLogin = true, customCookie = customCookie)
        setBody(AccountMenuBody(client.toContext(locale, visitorData)))
    }

    suspend fun getAccountSwitcherEndpoint(customCookie: String? = null) =
        httpClient.get("https://music.youtube.com/getAccountSwitcherEndpoint") {
            ytClient(WEB_REMIX, setLogin = true, customCookie = customCookie)
        }

    suspend fun scrapeYouTube(videoId: String) =
        httpClient.get("https://www.youtube.com/watch?v=$videoId") {
            headers {
                append(HttpHeaders.AcceptLanguage, locale.hl)
                append(HttpHeaders.ContentLanguage, locale.gl)
            }
        }

    @OptIn(ExperimentalTime::class)
    suspend fun initPlayback(
        url: String,
        cpn: String,
        customParams: Map<String, String>? = null,
        playlistId: String?,
    ) = httpClient.get(url) {
        ytClient(WEB_REMIX, true)
        headers {
            append("X-Goog-Event-Time", now().toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds().toString())
            append("X-Goog-Request-Time", now().toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds().toString())
        }
        parameter("ver", "2")
        parameter("c", "WEB_REMIX")
        parameter("cpn", cpn)
        customParams?.forEach { (key, value) ->
            parameter(key, value)
        }
        if (playlistId != null) {
            parameter("list", playlistId)
            parameter("referrer", "https://music.youtube.com/playlist?list=$playlistId")
        }
    }

    @OptIn(ExperimentalTime::class)
    suspend fun atr(
        url: String,
        cpn: String,
        customParams: Map<String, String>? = null,
        playlistId: String?,
    ) = httpClient.post(url) {
        ytClient(WEB_REMIX, true)
        headers {
            append("X-Goog-Event-Time", now().toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds().toString())
            append("X-Goog-Request-Time", now().toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds().toString())
        }
        parameter("cpn", cpn)
        customParams?.forEach { (key, value) ->
            parameter(key, value)
        }
        if (playlistId != null) {
            parameter("list", playlistId)
            parameter("referrer", "https://music.youtube.com/playlist?list=$playlistId")
        }
    }

    suspend fun subscribeChannel(channelId: String) =
        httpClient.post("subscription/subscribe") {
            ytClient(WEB_REMIX, true)
            setBody(
                SubscribeBody(
                    context = WEB_REMIX.toContext(locale, visitorData),
                    channelIds = listOf(channelId),
                ),
            )
        }

    suspend fun unsubscribeChannel(channelId: String) =
        httpClient.post("subscription/unsubscribe") {
            ytClient(WEB_REMIX, true)
            setBody(
                SubscribeBody(
                    context = WEB_REMIX.toContext(locale, visitorData),
                    channelIds = listOf(channelId),
                ),
            )
        }

    suspend fun addToLiked(videoId: String) =
        httpClient.post("like/like") {
            ytClient(WEB_REMIX, true)
            setBody(
                LikeBody(
                    context = WEB_REMIX.toContext(locale, visitorData),
                    target = LikeBody.Target(videoId),
                ),
            )
        }

    suspend fun addToDisliked(videoId: String) =
        httpClient.post("like/dislike") {
            ytClient(WEB_REMIX, true)
            setBody(
                LikeBody(
                    context = WEB_REMIX.toContext(locale, visitorData),
                    target = LikeBody.Target(videoId),
                ),
            )
        }

    suspend fun removeFromLiked(videoId: String) =
        httpClient.post("like/removelike") {
            ytClient(WEB_REMIX, true)
            setBody(
                LikeBody(
                    context = WEB_REMIX.toContext(locale, visitorData),
                    target = LikeBody.Target(videoId),
                ),
            )
        }

    fun download(
        url: String,
        pathString: String,
        maxRetries: Int = 3,
        parallelDownloads: Int = DEFAULT_PARALLEL_DOWNLOADS,
    ): Flow<Triple<Boolean, Float, Int>> =
        channelFlow {
            val fileSystem = FileSystem.SYSTEM
            val path = pathString.toPath()
            val downloadBufferSize = 256 * 1024

            val downloadUa = YouTubeClient.userAgentForStreamUrl(url)

            with(getDownloadClient()) {
                var lastException: Throwable? = null

                // First, check if server supports Range requests
                val supportsRange =
                    try {
                        val rangeResponse =
                            head(url) {
                                header("User-Agent", downloadUa)
                                header("Range", "bytes=0-0")
                            }
                        rangeResponse.headers["Content-Range"] != null ||
                            rangeResponse.status.value in 200..299
                    } catch (e: Exception) {
                        false
                    }

                // Get file size
                val fileSize =
                    try {
                        head(url) {
                            header("User-Agent", downloadUa)
                        }.headers[HttpHeaders.ContentLength]?.toLong() ?: 0L
                    } catch (e: Exception) {
                        0L
                    }

                // If server supports Range and file is large enough, use parallel download
                if (supportsRange && fileSize > CHUNK_SIZE * 2) {
                    parallelDownload(
                        url = url,
                        path = path,
                        fileSize = fileSize,
                        parallelDownloads = parallelDownloads,
                        downloadBufferSize = downloadBufferSize,
                        maxRetries = maxRetries,
                        onProgress = { downloaded, speed ->
                            trySend(Triple(false, downloaded, speed))
                        },
                        onComplete = { success, exception ->
                            lastException = exception
                            trySend(Triple(true, if (success) 1f else 0f, 0))
                        },
                    )
                } else {
                    // Fallback to single-threaded download
                    singleThreadedDownload(
                        url = url,
                        path = path,
                        maxRetries = maxRetries,
                        downloadBufferSize = downloadBufferSize,
                        onProgress = { downloaded, speed ->
                            trySend(Triple(false, downloaded, speed))
                        },
                        onComplete = { success, exception ->
                            lastException = exception
                            trySend(Triple(true, if (success) 1f else 0f, 0))
                        },
                    )
                }
            }
        }

    private suspend fun HttpClient.parallelDownload(
        url: String,
        path: Path,
        fileSize: Long,
        parallelDownloads: Int,
        downloadBufferSize: Int,
        maxRetries: Int,
        onProgress: suspend (Float, Int) -> Unit,
        onComplete: (Boolean, Throwable?) -> Unit,
    ) {
        val fileSystem = FileSystem.SYSTEM
        val chunkSize = fileSize / parallelDownloads
        val tempDir = path.parent?.let { it / "temp_chunks_${path.name}" } ?: throw IllegalArgumentException("Path has no parent")

        try {
            // Create temp directory
            fileSystem.createDirectories(tempDir)
            val tempFiles =
                (0 until parallelDownloads).map { index ->
                    tempDir / "chunk_$index.tmp"
                }

            // Download each chunk in parallel
            coroutineScope {
                val jobs =
                    (0 until parallelDownloads).map { index ->
                        val startByte = index * chunkSize
                        val endByte = if (index == parallelDownloads - 1) fileSize - 1L else (index + 1L) * chunkSize - 1L

                        launch {
                            var attempt = 0
                            var success = false

                            while (attempt <= maxRetries && !success) {
                                try {
                                    if (attempt > 0) {
                                        delay(500L * (1L shl (attempt - 1)).coerceAtMost(10000L))
                                    }

                                    prepareRequest {
                                        url(url)
                                        header("User-Agent", YouTubeClient.userAgentForStreamUrl(url))
                                        header("Accept", "*/*")
                                        header("Range", "bytes=$startByte-$endByte")
                                    }.execute { res ->
                                        if (res.status.value != 206) {
                                            throw IllegalStateException("Server returned ${res.status.value} instead of 206 for Range request")
                                        }
                                        val channel = res.bodyAsChannel()
                                        fileSystem.sink(tempFiles[index]).buffer().use { sink ->
                                            while (!channel.isClosedForRead) {
                                                val packet = channel.readRemaining(downloadBufferSize.toLong())
                                                while (!packet.exhausted()) {
                                                    val bytes = packet.readByteArray()
                                                    sink.write(bytes)
                                                }
                                            }
                                        }
                                    }
                                    success = true
                                    Logger.d(TAG, "Chunk $index downloaded: $startByte-$endByte")
                                } catch (e: Exception) {
                                    Logger.e(TAG, "Chunk $index download failed: ${e.message}")
                                    attempt++
                                    if (attempt > maxRetries) {
                                        throw e
                                    }
                                }
                            }
                        }
                    }

                // Wait for all chunks and track progress
                var completedChunks = 0

                // Simplified progress tracking - emit after each chunk completes
                jobs.forEach { job ->
                    launch {
                        job.join()
                        completedChunks++
                        val downloaded = completedChunks * chunkSize
                        val progress = downloaded.toFloat() / fileSize.toFloat()
                        onProgress(progress, 0)
                    }
                }

                // Wait for all to complete
                jobs.forEach { it.join() }
            }

            // Merge all chunks into final file
            Logger.d(TAG, "Merging chunks into $path")
            fileSystem.sink(path).buffer().use { finalSink ->
                tempFiles.forEach { tempFile ->
                    if (fileSystem.exists(tempFile)) {
                        fileSystem.source(tempFile).use { source ->
                            finalSink.writeAll(source)
                        }
                        fileSystem.delete(tempFile)
                    }
                }
            }

            // Cleanup temp directory
            fileSystem.delete(tempDir)

            Logger.d(TAG, "Parallel download completed: $fileSize bytes")
            onComplete(true, null)
        } catch (e: Exception) {
            Logger.e(TAG, "Parallel download failed: ${e.message}")
            // Cleanup temp directory
            try {
                if (fileSystem.exists(tempDir)) {
                    fileSystem.deleteRecursively(tempDir)
                }
            } catch (ignored: Exception) {
                // Ignore cleanup errors
            }
            onComplete(false, e)
        }
    }

    private suspend fun HttpClient.singleThreadedDownload(
        url: String,
        path: Path,
        maxRetries: Int,
        downloadBufferSize: Int,
        onProgress: suspend (Float, Int) -> Unit,
        onComplete: (Boolean, Throwable?) -> Unit,
    ) {
        val fileSystem = FileSystem.SYSTEM
        var lastException: Throwable? = null
        var downloadedBytes = 0L
        var jobDone = 0

        repeat(maxRetries + 1) { attempt ->
            if (jobDone == 1) return@repeat

            if (attempt > 0) {
                try {
                    if (fileSystem.exists(path)) {
                        fileSystem.delete(path)
                    }
                } catch (e: IOException) {
                    e.printStackTrace()
                }
                downloadedBytes = 0L
                val delayMs = (500L * (1 shl (attempt - 1))).coerceAtMost(10000L)
                Logger.d(TAG, "Retry attempt $attempt after ${delayMs}ms delay")
                delay(delayMs)
            }

            try {
                val downloadUa = YouTubeClient.userAgentForStreamUrl(url)
                val length =
                    head(url) {
                        header("User-Agent", downloadUa)
                    }.headers[HttpHeaders.ContentLength]?.toLong() ?: 0

                coroutineScope {
                    val downloadJob =
                        launch {
                            runCatching {
                                prepareRequest {
                                    url(url)
                                    header("User-Agent", downloadUa)
                                    header("Accept", "*/*")
                                }.execute { res ->
                                    val channel = res.bodyAsChannel()
                                    fileSystem.sink(path).buffer().use { sink ->
                                        while (!channel.isClosedForRead) {
                                            val packet = channel.readRemaining(downloadBufferSize.toLong())
                                            while (!packet.exhausted()) {
                                                val bytes = packet.readByteArray()
                                                sink.write(bytes)
                                                downloadedBytes += bytes.size
                                            }
                                        }
                                    }
                                }
                            }.onSuccess {
                                Logger.d(TAG, "Download completed: $downloadedBytes bytes")
                                jobDone = 1
                            }.onFailure { e ->
                                Logger.e(TAG, "Download failed: ${e.message}")
                                lastException = e
                                jobDone = 1
                            }
                        }

                    val emitJob =
                        launch {
                            var lastEmittedProgress = -1f
                            while (jobDone < 1) {
                                delay(200)
                                if (length > 0) {
                                    val progress = downloadedBytes.toFloat() / length
                                    val progressDiff =
                                        if (progress > lastEmittedProgress) {
                                            progress - lastEmittedProgress
                                        } else {
                                            lastEmittedProgress - progress
                                        }
                                    if (progressDiff >= 0.01f || progress >= 1f) {
                                        val elapsedSeconds = (downloadedBytes / 1024.0) / 200.0
                                        val speed = if (elapsedSeconds > 0) (downloadedBytes / elapsedSeconds / 1024).toInt() else 0
                                        lastEmittedProgress = progress
                                        onProgress(progress, speed)
                                    }
                                }
                            }
                        }

                    downloadJob.join()
                    emitJob.cancel()
                }
            } catch (e: Exception) {
                Logger.e(TAG, "Download attempt $attempt failed: ${e.message}")
                lastException = e
                if (attempt == maxRetries) {
                    jobDone = 1
                }
            }
        }

        Logger.d(TAG, "Download finished: $downloadedBytes bytes")
        val isSuccess = lastException == null && downloadedBytes > 0
        onComplete(isSuccess, lastException)
    }

    private suspend fun probeByteRangeReachable(
        url: String,
        startByte: Long,
        lengthBytes: Long,
        userAgent: String,
    ): Boolean =
        try {
            withTimeoutOrNull(2_500L) {
                var ok = false
                getProbeClient()
                    .prepareRequest {
                        url(url)
                        header(HttpHeaders.Range, "bytes=$startByte-${startByte + lengthBytes - 1L}")
                        header(HttpHeaders.UserAgent, userAgent)
                    }.execute { res ->
                        if (res.status.value in 200..299) {
                            val bytes = res.bodyAsChannel().readRemaining(lengthBytes).readByteArray()
                            if (bytes.size >= 16) {
                                val b0 = bytes[0].toInt() and 0xFF
                                ok = b0 != '<'.code && b0 != '{'.code && b0 != '['.code
                            }
                        }
                    }
                ok
            } ?: false
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (_: Throwable) {
            false
        }

    suspend fun is403Url(url: String): Boolean = is403Url(url, forceMidStreamCheck = false)

    internal suspend fun is403Url(
        url: String,
        forceMidStreamCheck: Boolean,
    ): Boolean {
        val effectiveUa = YouTubeClient.userAgentForStreamUrl(url)
        val headProbe = probeAndCaptureHeadChunk(url, userAgent = effectiveUa, cacheHead = false) ?: return true
        val isManifest = url.contains(".m3u8", ignoreCase = true) || url.contains(".mpd", ignoreCase = true)
        val shouldCheckMidStream =
            !isManifest &&
                (forceMidStreamCheck || url.contains("googlevideo.com", ignoreCase = true))
        if (!shouldCheckMidStream) return false
        val totalBytes = headProbe.second ?: com.maxrave.kotlinytmusicscraper.extractor.contentLengthOf(url)
        if (totalBytes == null || totalBytes <= 131_136L) return false
        // Catch YouTube PO-token mid-stream HTTP 403 cutoffs (which pass byte 0..786431 and 403 at
        // byte >= 786432 / 1 MiB) using a tiny 64-byte Range probe on the warm keep-alive socket.
        val probeOffset =
            when {
                totalBytes > 1_048_640L -> 1_048_576L
                totalBytes > 786_496L -> 786_432L
                else -> 131_072L
            }
        return !probeByteRangeReachable(
            url = url,
            startByte = probeOffset,
            lengthBytes = 64L,
            userAgent = effectiveUa,
        )
    }

    suspend fun getTidalOAuthToken() =
        httpClient.submitForm(
            url = TIDAL_AUTH_URL,
            formParameters =
                Parameters.build {
                    append("client_id", tidalClientId)
                    append("client_secret", tidalClientSecret)
                    append("grant_type", "client_credentials")
                },
        )

    suspend fun searchTidalId(
        token: String,
        query: String,
    ) = httpClient.get(TIDAL_SEARCH_URL) {
        header("Authorization", "Bearer $token")
        header("Accept", "application/json")
        header("Referer", "https://tidal.com/")
        userAgent("Mozilla/5.0 (X11; Linux x86_64; rv:144.0) Gecko/20100101 Firefox/144.0")
        parameter("query", query)
        parameter("types", "TRACKS")
        parameter("limit", 5)
        parameter("countryCode", "US")
        parameter("locale", "en_US")
        parameter("deviceType", "BROWSER")
        parameter("includeContributors", true)
        parameter("supportsUserData", true)
    }

    /**
     * Fetch the remote app config (TIDAL credentials) from GitHub raw.
     *
     * raw.githubusercontent.com serves .json files as `text/plain`, so Ktor's
     * ContentNegotiation will not auto-deserialize the body. We read it as text and parse
     * it explicitly with [normalJson] (which ignores unknown keys for forward-compat).
     */
    suspend fun getTidalRemoteConfig(dev: Boolean = false): RemoteConfig {
        val text =
            httpClient
                .get(if (dev) REMOTE_CONFIG_DEV_URL else TIDAL_REMOTE_CONFIG_URL) {
                    accept(ContentType.Application.Json)
                }.bodyAsText()
        return normalJson.decodeFromString(RemoteConfig.serializer(), text)
    }

    internal suspend fun resolveHighQualityAudioStream(
        title: String,
        author: String,
        durationSeconds: Int?,
        minBitrateBps: Int = 240_000,
    ): VerifiedHighQualityStream? =
        HighQualityAudioResolver.resolve(
            httpClient = getExternalAudioClient(),
            title = title,
            author = author,
            durationSeconds = durationSeconds,
            minBitrateBps = minBitrateBps,
        )

    internal suspend fun fetchOEmbedMetadata(videoId: String): Pair<String, String>? =
        MultiServiceAudioResolver.fetchOEmbedMetadata(
            httpClient = getExternalAudioClient(),
            videoId = videoId,
        )

    internal suspend fun fetchInvidiousStreams(
        videoId: String,
    ): Pair<List<Pair<Int, String>>, com.maxrave.kotlinytmusicscraper.models.response.PlayerResponse.VideoDetails?>? =
        MultiServiceAudioResolver.fetchInvidiousStreams(
            httpClient = getExternalAudioClient(),
            videoId = videoId,
            probeUrl = { url -> test403Error(url) },
        )

    internal suspend fun resolveMultiServiceFallbackAudio(
        videoId: String,
        title: String,
        author: String,
        durationSeconds: Int?,
        includeJioSaavn: Boolean = true,
    ): VerifiedHighQualityStream? =
        MultiServiceAudioResolver.rescueAudio(
            httpClient = getExternalAudioClient(),
            videoId = videoId,
            title = title,
            author = author,
            durationSeconds = durationSeconds,
            includeJioSaavn = includeJioSaavn,
        )

    companion object {
        private const val TIDAL_AUTH_URL = "https://auth.tidal.com/v1/oauth2/token"
        private const val TIDAL_SEARCH_URL = "https://tidal.com/v2/client-search/"

        // Remote config (TIDAL credentials) hosted on GitHub raw, fetched on each app launch.
        // Credentials are NOT hard-coded in source — they live only in this remote file,
        // kept in a separate repo (simpmusic-files) so the main repo stays credential-free.
        const val TIDAL_REMOTE_CONFIG_URL =
            "https://raw.githubusercontent.com/maxrave-dev/simpmusic-files/refs/heads/main/remote-config.json"

        // Read by dev builds only, so a banner can be tried out without any real user seeing it.
        const val REMOTE_CONFIG_DEV_URL =
            "https://raw.githubusercontent.com/maxrave-dev/simpmusic-files/refs/heads/main/remote-config-dev.json"
    }
}

expect fun getCountry(): String

expect fun getLanguage(): String
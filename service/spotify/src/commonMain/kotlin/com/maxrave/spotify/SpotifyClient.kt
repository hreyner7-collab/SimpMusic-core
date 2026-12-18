package com.maxrave.spotify

import com.maxrave.ktorext.curl.CurlLogger
import com.maxrave.ktorext.encoding.brotli
import com.maxrave.ktorext.getEngine
import com.maxrave.spotify.model.body.CanvasBody
import com.maxrave.spotify.model.body.SpotifyClientBody
import io.ktor.client.HttpClient
import io.ktor.client.engine.ProxyConfig
import io.ktor.client.plugins.HttpResponseValidator
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.compression.ContentEncoding
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.logging.DEFAULT
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logger
import io.ktor.client.plugins.logging.Logging
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.headers
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.request
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.userAgent
import io.ktor.serialization.kotlinx.KotlinxSerializationConverter
import io.ktor.serialization.kotlinx.json.json
import io.ktor.serialization.kotlinx.protobuf.protobuf
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import kotlin.random.Random

class SpotifyClient {
    private var spotifyClient = createSpotifyClient()
    private var jsonClient =
        createSpotifyClient(
            onlyJson = true,
        )

    var proxy: ProxyConfig? = null
        set(value) {
            if (field == value) return
            field = value
            spotifyClient.close()
            spotifyClient = createSpotifyClient()
        }

    @OptIn(ExperimentalSerializationApi::class)
    private fun createSpotifyClient(onlyJson: Boolean = false) =
        HttpClient(getEngine()) {
            followRedirects = true
            expectSuccess = false
            // Every rejected Spotify token lands in the app log in one place. Host and path only: the
            // headers carry the tokens. Ktor's own Logger is imported here, hence the full name.
            HttpResponseValidator {
                validateResponse { response ->
                    if (response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) {
                        val url = response.request.url
                        com.maxrave.logger.Logger.w("Auth", "Spotify: ${url.host}${url.encodedPath} answered ${response.status.value}")
                    }
                }
            }
            // Do NOT install HttpCache or AcceptAllCookiesStorage here: Spotify token/library
            // endpoints must never serve cached anonymous responses or collide with explicit
            // `Cookie: sp_dc=...` headers on Ktor Darwin (iOS).
            install(HttpSend) {
                maxSendCount = 100
            }
            install(ContentNegotiation) {
                if (!onlyJson) {
                    register(
                        ContentType.Text.Plain,
                        KotlinxSerializationConverter(
                            Json {
                                prettyPrint = true
                                isLenient = true
                                ignoreUnknownKeys = true
                                explicitNulls = false
                                encodeDefaults = true
                            },
                        ),
                    )
                    protobuf(
                        ProtoBuf {
                            encodeDefaults = true
                        },
                    )
                }
                json(
                    Json {
                        prettyPrint = true
                        isLenient = true
                        ignoreUnknownKeys = true
                        explicitNulls = false
                        encodeDefaults = true
                    },
                )
            }
            install(ContentEncoding) {
                brotli(1.0F)
                gzip(0.9F)
                deflate(0.8F)
            }
            defaultRequest {
                url("https://api.spotify.com")
            }
            if (proxy != null) {
                engine {
                    proxy = this@SpotifyClient.proxy
                }
            }
        }

    /**
     * Thanks to @Thereallo1026 and @misiektoja for providing the latest TOTP secret
     */
    suspend fun getSpotifyLastestTotpSecret() =
        spotifyClient.get("https://raw.githubusercontent.com/xyloflake/spot-secrets-go/refs/heads/main/secrets/secretDict.json") {
            userAgent(USER_AGENT)
            contentType(ContentType.Application.Json)
        }

    suspend fun getSpotifyServerTime(spdc: String) =
        spotifyClient.get("https://open.spotify.com/api/server-time") {
            userAgent(USER_AGENT)
            if (spdc.isNotBlank()) {
                header(
                    "Cookie",
                    "sp_dc=$spdc",
                )
            }
            header("App-platform", "WebPlayer")
            header("Spotify-App-Version", "1.2.61.20.g3b4cd5b2")
            header("Accept", "application/json")
            header("Origin", "https://open.spotify.com")
            header("Referer", "https://open.spotify.com/")
        }

    suspend fun getSpotifyAccessToken(
        spdc: String,
        otpValue: String,
        reason: String = "init",
        sTime: String,
        cTime: String,
        totpVersion: Int,
        productType: String = "web-player",
    ) = spotifyClient.get("https://open.spotify.com/api/token") {
        userAgent(USER_AGENT)
        if (spdc.isNotBlank()) {
            header("Cookie", "sp_dc=$spdc")
        }
        parameter("reason", reason)
        parameter("productType", productType)
        parameter("totp", otpValue)
        parameter("totpServer", otpValue)
        parameter("totpVer", totpVersion)
        header("App-platform", "WebPlayer")
        header("Spotify-App-Version", "1.2.61.20.g3b4cd5b2")
        header("Accept", "application/json")
        header("Origin", "https://open.spotify.com")
        header("Referer", "https://open.spotify.com/")
    }

    suspend fun getSpotifyLyricsToken(spdc: String) =
        spotifyClient.get("https://open.spotify.com/get_access_token?reason=transport&productType=web_player") {
            userAgent(USER_AGENT)
            contentType(ContentType.Application.Json)
            if (spdc.isNotBlank()) {
                header("Cookie", "sp_dc=$spdc")
            }
        }

    suspend fun getSpotifyLyrics(
        token: String,
        clientToken: String,
        trackId: String,
    ) = spotifyClient.get("https://spclient.wg.spotify.com/color-lyrics/v2/track/$trackId?format=json&vocalRemoval=false&market=from_token") {
        userAgent(USER_AGENT)
        contentType(ContentType.Application.Json)
        header("Authorization", "Bearer $token")
        header("Client-Token", clientToken)
        header("App-platform", "WebPlayer")
    }

    suspend fun searchSpotifyTrack(
        q: String,
        authToken: String,
        clientToken: String,
    ) = spotifyClient.get("https://api-partner.spotify.com/pathfinder/v1/query?operationName=searchTracks") {
        userAgent(USER_AGENT)
        contentType(ContentType.Application.Json)
        header("Authorization", "Bearer $authToken")
        header("Client-Token", clientToken)
        val variable =
            "{\"searchTerm\":\"${q}\",\"offset\":0,\"limit\":3,\"numberOfTopResults\":3,\"includeAudiobooks\":true,\"includePreReleases\":false}"
        val sha = "bc1ca2fcd0ba1013a0fc88e6cc4f190af501851e3dafd3e1ef85840297694428"
        parameter(
            "variables",
            variable,
        )
        parameter(
            "extensions",
            "{\"persistedQuery\":{\"version\":1,\"sha256Hash\":\"${sha}\"}}",
        )
    }
    // {"searchTerm":"trình+hieuthuhai","offset":0,"limit":20,"numberOfTopResults":20,"includeAudiobooks":true,"includePreReleases":false}
    // {"persistedQuery":{"version":1,"sha256Hash":"e4ed1f91a2cc5415befedb85acf8671dc1a4bf3ca1a5b945a6386101a22e28a6"}}

    suspend fun getSpotifyCanvas(
        trackId: String,
        token: String,
        clientToken: String,
    ) = spotifyClient.post("https://spclient.wg.spotify.com/canvaz-cache/v0/canvases") {
        headers {
            append(HttpHeaders.Accept, "application/protobuf")
            append(HttpHeaders.ContentType, "application/protobuf")
            append(HttpHeaders.Authorization, "Bearer $token")
            append("Client-Token", clientToken)
            append(HttpHeaders.UserAgent, "Spotify/9.0.34.593 iOS/18.4 (iPhone15,3)")
        }
        setBody(
            CanvasBody(
                tracks =
                    listOf(
                        CanvasBody.Track(
                            track_uri = "spotify:track:$trackId",
                        ),
                    ),
            ),
        )
    }

    suspend fun getSpotifyClientToken() =
        jsonClient.post("https://clienttoken.spotify.com/v1/clienttoken") {
            headers {
                append(HttpHeaders.Accept, "application/json")
                append(HttpHeaders.ContentType, "application/json")
                append(
                    HttpHeaders.UserAgent,
                    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Safari/537.36 Edg/135.0.0.0",
                )
            }
            setBody(
                SpotifyClientBody(
                    client_data = SpotifyClientBody.ClientData(),
                ),
            )
        }

    private suspend fun authorizedApiGet(
        url: String,
        authToken: String,
        clientToken: String,
    ) = spotifyClient.get(url) {
        userAgent(USER_AGENT)
        header("Authorization", "Bearer $authToken")
        // Internal WebPlayer headers are only valid for browser sp_dc sessions that carry a
        // Client-Token. Sending them alongside official OAuth PKCE Bearer tokens triggers 403s.
        if (clientToken.isNotBlank()) {
            header("Client-Token", clientToken)
            header("App-platform", "WebPlayer")
            header("Spotify-App-Version", "1.2.61.20.g3b4cd5b2")
            header("Origin", "https://open.spotify.com")
            header("Referer", "https://open.spotify.com/")
        }
        header(HttpHeaders.Accept, "application/json")
        header(HttpHeaders.AcceptLanguage, "en-US,en;q=0.9")
    }

    suspend fun getUserPlaylists(
        authToken: String,
        clientToken: String,
        limit: Int = 50,
        offset: Int = 0,
    ) = authorizedApiGet(
        url = "https://api.spotify.com/v1/me/playlists?limit=$limit&offset=$offset",
        authToken = authToken,
        clientToken = clientToken,
    )

    suspend fun getSavedTracks(
        authToken: String,
        clientToken: String,
        limit: Int = 50,
        offset: Int = 0,
    ) = authorizedApiGet(
        url = "https://api.spotify.com/v1/me/tracks?limit=$limit&offset=$offset",
        authToken = authToken,
        clientToken = clientToken,
    )

    suspend fun getSavedAlbums(
        authToken: String,
        clientToken: String,
        limit: Int = 50,
        offset: Int = 0,
    ) = authorizedApiGet(
        url = "https://api.spotify.com/v1/me/albums?limit=$limit&offset=$offset",
        authToken = authToken,
        clientToken = clientToken,
    )

    suspend fun getRecentlyPlayed(
        authToken: String,
        clientToken: String,
        limit: Int = 50,
    ) = authorizedApiGet(
        url = "https://api.spotify.com/v1/me/player/recently-played?limit=$limit",
        authToken = authToken,
        clientToken = clientToken,
    )

    suspend fun getTopTracks(
        authToken: String,
        clientToken: String,
        timeRange: String = "medium_term",
        limit: Int = 50,
    ) = authorizedApiGet(
        url = "https://api.spotify.com/v1/me/top/tracks?time_range=$timeRange&limit=$limit",
        authToken = authToken,
        clientToken = clientToken,
    )

    suspend fun getTopArtists(
        authToken: String,
        clientToken: String,
        timeRange: String = "medium_term",
        limit: Int = 30,
    ) = authorizedApiGet(
        url = "https://api.spotify.com/v1/me/top/artists?time_range=$timeRange&limit=$limit",
        authToken = authToken,
        clientToken = clientToken,
    )

    suspend fun getPlaylistMeta(
        playlistId: String,
        authToken: String,
        clientToken: String,
    ) = authorizedApiGet(
        // Omit `fields=tracks(total)` because Spotify's 2026 schema uses `items(total)`.
        url = "https://api.spotify.com/v1/playlists/$playlistId",
        authToken = authToken,
        clientToken = clientToken,
    )

    suspend fun getPlaylistTracks(
        playlistId: String,
        authToken: String,
        clientToken: String,
        limit: Int = 100,
        offset: Int = 0,
    ): io.ktor.client.statement.HttpResponse {
        val itemsResponse =
            authorizedApiGet(
                url = "https://api.spotify.com/v1/playlists/$playlistId/items?limit=$limit&offset=$offset",
                authToken = authToken,
                clientToken = clientToken,
            )
        if (itemsResponse.status.value == 400 || itemsResponse.status.value == 404) {
            return authorizedApiGet(
                url = "https://api.spotify.com/v1/playlists/$playlistId/tracks?limit=$limit&offset=$offset",
                authToken = authToken,
                clientToken = clientToken,
            )
        }
        return itemsResponse
    }

    suspend fun getAlbumDetail(
        albumId: String,
        authToken: String,
        clientToken: String,
    ) = authorizedApiGet(
        url = "https://api.spotify.com/v1/albums/$albumId",
        authToken = authToken,
        clientToken = clientToken,
    )

    suspend fun getApiUrl(
        url: String,
        authToken: String,
        clientToken: String,
    ) = authorizedApiGet(
        url = url,
        authToken = authToken,
        clientToken = clientToken,
    )

    suspend fun postPathfinderQuery(
        authToken: String,
        clientToken: String,
        bodyJson: String,
    ) = jsonClient.post("https://api-partner.spotify.com/pathfinder/v2/query") {
        userAgent(USER_AGENT)
        header("Authorization", "Bearer $authToken")
        if (clientToken.isNotBlank()) {
            header("Client-Token", clientToken)
        }
        header("App-platform", "WebPlayer")
        header("Spotify-App-Version", "1.2.61.20.g3b4cd5b2")
        header("Origin", "https://open.spotify.com")
        header("Referer", "https://open.spotify.com/")
        header(HttpHeaders.Accept, "application/json")
        header(HttpHeaders.AcceptLanguage, "en-US,en;q=0.9")
        contentType(ContentType.Application.Json)
        setBody(bodyJson)
    }

    suspend fun getOpenSpotifyHomeHtml() =
        spotifyClient.get("https://open.spotify.com/") {
            userAgent(USER_AGENT)
            header(HttpHeaders.Accept, "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        }

    suspend fun getRawTextUrl(url: String) =
        spotifyClient.get(url) {
            userAgent(USER_AGENT)
        }

    suspend fun getPublicEmbedHtml(
        kind: String,
        id: String,
    ) = spotifyClient.get("https://open.spotify.com/embed/$kind/$id") {
        userAgent(USER_AGENT)
        header(HttpHeaders.Accept, "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
    }

    fun getRandomUserAgent(): String {
        val macOSVersion = "${Random.nextInt(11, 15)}_${Random.nextInt(4, 9)}"
        val webKitVersion = "${Random.nextInt(530, 537)}.${Random.nextInt(30, 37)}"
        val chromeVersion = "${Random.nextInt(80, 105)}.0.${Random.nextInt(3000, 4500)}.${Random.nextInt(60, 125)}"
        val safariVersion = "${Random.nextInt(530, 537)}.${Random.nextInt(30, 36)}"

        return "Mozilla/5.0 (Macintosh; Intel Mac OS X $macOSVersion) AppleWebKit/$webKitVersion (KHTML, like Gecko) Chrome/$chromeVersion Safari/$safariVersion"
    }

    companion object {
        const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Safari/537.36"
    }
}
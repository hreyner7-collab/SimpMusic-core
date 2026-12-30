package com.maxrave.kotlinytmusicscraper

import com.maxrave.common.ITAG
import com.maxrave.logger.Logger
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * Multi-service progressive audio fallback engine for tracks YouTube cannot play:
 * 1. Official Direct JioSaavn API + mirror (`HighQualityAudioResolver`, 320k / 160k AAC MP4)
 * 2. Dynamic Healthy Invidious instances + `&local=true` server-proxied progressive audio (WebM/MP4)
 * 3. SoundCloud API v2 (`protocol == "progressive"` MP3 ONLY — zero `.m3u8` cache hazards)
 * 4. Audius Decentralized API (direct progressive MP3, resolved post-redirect URL)
 * 5. Fast YouTube oEmbed metadata recovery (`youtube.com/oembed`) when a track has no Room/registry metadata
 */
internal object MultiServiceAudioResolver {
    private const val TAG = "MultiServiceAudio"
    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val contentRangeTotalRegex = Regex("""bytes\s+0-\d+/(\d+)""", RegexOption.IGNORE_CASE)
    private val scScriptRegex = Regex("""https://a-v2\.sndcdn\.com/assets/[^"]+\.js""")
    private val scClientIdRegex = Regex("""client_id:"([a-zA-Z0-9]{20,40})"""")

    private val invidiousMutex = Mutex()
    private var cachedInvidiousHosts: List<String> = listOf("https://yt.chocolatemoo53.com")
    private var invidiousFetchedAtMs: Long = 0L
    private const val INVIDIOUS_TTL_MS = 30L * 60L * 1000L

    private val scMutex = Mutex()
    private var cachedScClientId: String? = null
    private var scFetchedAtMs: Long = 0L
    private const val SC_CLIENT_ID_TTL_MS = 12L * 60L * 60L * 1000L

    @OptIn(ExperimentalTime::class)
    private fun nowMs(): Long = Clock.System.now().toEpochMilliseconds()

    internal fun isSafePublicHttpsOrigin(raw: String): Boolean {
        val trimmed = raw.trim().trimEnd('/')
        if (!trimmed.startsWith("https://")) return false
        val host = trimmed.removePrefix("https://").substringBefore('/').substringBefore(':').lowercase()
        if (host.isBlank() || !host.contains('.')) return false
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".internal") || host.endsWith(".onion")) return false
        if (host.startsWith("127.") || host.startsWith("10.") || host.startsWith("192.168.") || host.startsWith("169.254.")) return false
        return true
    }

    suspend fun fetchOEmbedMetadata(
        httpClient: HttpClient,
        videoId: String,
    ): Pair<String, String>? {
        if (videoId.isBlank()) return null
        return try {
            withTimeoutOrNull(1_500L) {
                val res =
                    httpClient.get("https://www.youtube.com/oembed") {
                        parameter("url", "https://www.youtube.com/watch?v=$videoId")
                        parameter("format", "json")
                        header(HttpHeaders.UserAgent, BROWSER_UA)
                    }
                if (res.status.value !in 200..299) return@withTimeoutOrNull null
                val obj = runCatching { json.parseToJsonElement(res.bodyAsText()).jsonObject }.getOrNull() ?: return@withTimeoutOrNull null
                val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val author = obj["author_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (title.isBlank()) null else title to author
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun getHealthyInvidiousHosts(
        httpClient: HttpClient,
        refreshFromRegistry: Boolean = false,
    ): List<String> {
        val now = nowMs()
        invidiousMutex.withLock {
            if (!refreshFromRegistry && cachedInvidiousHosts.isNotEmpty()) {
                return cachedInvidiousHosts
            }
            if (invidiousFetchedAtMs > 0L && now - invidiousFetchedAtMs < INVIDIOUS_TTL_MS && cachedInvidiousHosts.isNotEmpty()) {
                return cachedInvidiousHosts
            }
        }
        val discovered =
            try {
                withTimeoutOrNull(2_000L) {
                    val res =
                        httpClient.get("https://api.invidious.io/instances.json") {
                            parameter("sort_by", "health")
                            header(HttpHeaders.UserAgent, BROWSER_UA)
                        }
                    if (res.status.value !in 200..299) return@withTimeoutOrNull emptyList<String>()
                    val arr = runCatching { json.parseToJsonElement(res.bodyAsText()).jsonArray }.getOrNull() ?: return@withTimeoutOrNull emptyList()
                    val hosts = ArrayList<String>(4)
                    for (entry in arr) {
                        val tuple = entry as? JsonArray ?: continue
                        val meta = tuple.getOrNull(1) as? JsonObject ?: continue
                        val apiEnabled = meta["api"]?.jsonPrimitive?.booleanOrNull == true
                        val type = meta["type"]?.jsonPrimitive?.contentOrNull
                        val uri = meta["uri"]?.jsonPrimitive?.contentOrNull?.trimEnd('/') ?: continue
                        if (apiEnabled && type == "https" && isSafePublicHttpsOrigin(uri)) {
                            hosts.add(uri)
                            if (hosts.size >= 3) break
                        }
                    }
                    hosts
                }.orEmpty()
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                emptyList()
            }

        return invidiousMutex.withLock {
            val merged = (discovered + "https://yt.chocolatemoo53.com").distinct()
            cachedInvidiousHosts = merged
            invidiousFetchedAtMs = nowMs()
            merged
        }
    }

    /**
     * Queries healthy Invidious instances for [videoId]. Returns `(streamsList, videoDetails)` where
     * `streamsList` prefers direct adaptive formats when reachable, or falls back to `&local=true`
     * server-proxied progressive audio when direct `googlevideo.com` is IP-blocked.
     */
    suspend fun fetchInvidiousStreams(
        httpClient: HttpClient,
        videoId: String,
        probeUrl: suspend (String) -> Boolean,
    ): Pair<List<Pair<Int, String>>, com.maxrave.kotlinytmusicscraper.models.response.PlayerResponse.VideoDetails?>? {
        val hosts = getHealthyInvidiousHosts(httpClient).take(2)
        for (host in hosts) {
            val res =
                try {
                    withTimeoutOrNull(2_500L) {
                        val httpRes =
                            httpClient.get("$host/api/v1/videos/$videoId") {
                                parameter("fields", "title,author,lengthSeconds,liveNow,adaptiveFormats")
                                header(HttpHeaders.UserAgent, BROWSER_UA)
                            }
                        if (httpRes.status.value !in 200..299) return@withTimeoutOrNull null
                        val obj = runCatching { json.parseToJsonElement(httpRes.bodyAsText()).jsonObject }.getOrNull() ?: return@withTimeoutOrNull null
                        val fmts = obj["adaptiveFormats"] as? JsonArray ?: return@withTimeoutOrNull null
                        val pairs = mutableListOf<Pair<Int, String>>()
                        var bestAudioItag: Int? = null
                        var bestAudioBitrate = -1
                        for (el in fmts) {
                            val f = el as? JsonObject ?: continue
                            val type = f["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            val rawUrl = f["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
                            val url = if (rawUrl.startsWith("/")) "$host$rawUrl" else rawUrl
                            val rawItag = f["itag"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: -1
                            val isAudio = type.startsWith("audio/", ignoreCase = true)
                            val itag = inferStreamItag(rawItag, isAudio, type, type)
                            if (itag > 0) {
                                pairs.add(itag to url)
                                if (isAudio) {
                                    val br = f["bitrate"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
                                    if (br > bestAudioBitrate) {
                                        bestAudioBitrate = br
                                        bestAudioItag = itag
                                    }
                                }
                            }
                        }
                        val details =
                            com.maxrave.kotlinytmusicscraper.models.response.PlayerResponse.VideoDetails(
                                videoId = videoId,
                                title = obj["title"]?.jsonPrimitive?.contentOrNull,
                                author = obj["author"]?.jsonPrimitive?.contentOrNull,
                                channelId = "",
                                authorAvatar = null,
                                authorSubCount = null,
                                lengthSeconds = obj["lengthSeconds"]?.jsonPrimitive?.contentOrNull ?: "0",
                                isLive = obj["liveNow"]?.jsonPrimitive?.booleanOrNull,
                                musicVideoType = null,
                                viewCount = null,
                                thumbnail = com.maxrave.kotlinytmusicscraper.models.Thumbnails(emptyList()),
                                description = null,
                            )
                        val directAudio =
                            pairs.firstOrNull { it.first == 251 }?.second
                                ?: pairs.firstOrNull { it.first == 140 }?.second
                                ?: pairs.firstOrNull { it.first in ITAG.AUDIO }?.second
                        if (directAudio != null && probeUrl(directAudio)) {
                            return@withTimeoutOrNull pairs.toList() to details
                        }
                        // Direct googlevideo URL failed probe (IP/session block): try Invidious server-proxied local=true!
                        val proxyItag = bestAudioItag ?: 251
                        val proxyUrl = "$host/latest_version?id=$videoId&itag=$proxyItag&local=true"
                        val verifiedProxy = verifyProgressiveAudioUrl(httpClient, proxyUrl, sourceName = "Invidious Proxy")
                        if (verifiedProxy != null) {
                            return@withTimeoutOrNull listOf(proxyItag to verifiedProxy.url) to details
                        }
                        null
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    null
                }
            if (res != null) return res
        }
        return null
    }

    suspend fun resolveInvidiousLocalProxy(
        httpClient: HttpClient,
        videoId: String,
    ): VerifiedHighQualityStream? {
        if (videoId.isBlank()) return null
        val hosts = getHealthyInvidiousHosts(httpClient).take(2)
        for (host in hosts) {
            for (itag in listOf(251, 140)) {
                val proxyUrl = "$host/latest_version?id=$videoId&itag=$itag&local=true"
                val verified =
                    verifyProgressiveAudioUrl(
                        httpClient = httpClient,
                        url = proxyUrl,
                        sourceName = "Invidious Proxy",
                        defaultMime = if (itag == 140) "audio/mp4" else "audio/webm",
                        defaultCodecs = if (itag == 140) "mp4a.40.2" else "opus",
                        defaultBitrateBps = 128_000,
                    )
                if (verified != null) return verified
            }
        }
        return null
    }

    private suspend fun getSoundCloudClientId(
        httpClient: HttpClient,
        forceRefresh: Boolean = false,
    ): String? {
        val now = nowMs()
        scMutex.withLock {
            if (!forceRefresh && !cachedScClientId.isNullOrBlank() && now - scFetchedAtMs < SC_CLIENT_ID_TTL_MS) {
                return cachedScClientId
            }
        }
        val fetched =
            try {
                withTimeoutOrNull(3_500L) {
                    val html =
                        httpClient.get("https://soundcloud.com") {
                            header(HttpHeaders.UserAgent, BROWSER_UA)
                        }.bodyAsText()
                    val scriptUrls = scScriptRegex.findAll(html).map { it.value }.toList().takeLast(3).reversed()
                    for (scriptUrl in scriptUrls) {
                        val js =
                            withTimeoutOrNull(1_500L) {
                                httpClient.get(scriptUrl) { header(HttpHeaders.UserAgent, BROWSER_UA) }.bodyAsText()
                            } ?: continue
                        val cid = scClientIdRegex.find(js)?.groupValues?.getOrNull(1)
                        if (!cid.isNullOrBlank()) return@withTimeoutOrNull cid
                    }
                    null
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                null
            }
        if (!fetched.isNullOrBlank()) {
            scMutex.withLock {
                cachedScClientId = fetched
                scFetchedAtMs = nowMs()
            }
        }
        return fetched
    }

    /**
     * SoundCloud API v2 progressive MP3 resolver (`protocol == "progressive"` ONLY — never returns
     * `.m3u8` HLS manifests, avoiding cache/download/extractor issues across Android and PC).
     */
    suspend fun resolveSoundCloudProgressive(
        httpClient: HttpClient,
        title: String,
        author: String,
        durationSeconds: Int?,
    ): VerifiedHighQualityStream? {
        if (title.isBlank()) return null
        val (effectiveTitle, effectiveAuthor) = HighQualityAudioResolver.extractTitleAndAuthor(title, author)
        val cleanTitle = HighQualityAudioResolver.cleanQueryPiece(effectiveTitle)
        val cleanAuthor = HighQualityAudioResolver.cleanQueryPiece(effectiveAuthor)
        if (cleanTitle.isBlank()) return null
        val query = if (cleanAuthor.isNotBlank()) "$cleanTitle $cleanAuthor" else cleanTitle

        val clientId = getSoundCloudClientId(httpClient) ?: return null
        return try {
            withTimeoutOrNull(3_500L) {
                val res =
                    httpClient.get("https://api-v2.soundcloud.com/search/tracks") {
                        parameter("q", query)
                        parameter("client_id", clientId)
                        parameter("limit", "10")
                        header(HttpHeaders.UserAgent, BROWSER_UA)
                    }
                if (res.status.value == 401 || res.status.value == 403) {
                    getSoundCloudClientId(httpClient, forceRefresh = true)
                    return@withTimeoutOrNull null
                }
                if (res.status.value !in 200..299) return@withTimeoutOrNull null
                val root = runCatching { json.parseToJsonElement(res.bodyAsText()).jsonObject }.getOrNull() ?: return@withTimeoutOrNull null
                val collection = root["collection"] as? JsonArray ?: return@withTimeoutOrNull null

                data class ScCandidate(
                    val cand: ExternalTrackCandidate,
                    val transcodingUrl: String,
                    val trackAuth: String?,
                )

                val scCandidates = ArrayList<ScCandidate>()
                for (el in collection) {
                    val tr = el as? JsonObject ?: continue
                    val policy = tr["policy"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val snipped = tr["snipped"]?.jsonPrimitive?.booleanOrNull == true
                    if (policy.equals("SNIP", ignoreCase = true) || snipped) continue
                    val trTitle = tr["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
                    val durMs = tr["duration"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: continue
                    val durSec = (durMs / 1000L).toInt()
                    if (durSec <= 0) continue
                    val user = (tr["user"] as? JsonObject)?.get("username")?.jsonPrimitive?.contentOrNull.orEmpty()
                    val trackAuth = tr["track_authorization"]?.jsonPrimitive?.contentOrNull
                    val transcodings = (tr["media"] as? JsonObject)?.get("transcodings") as? JsonArray ?: continue
                    val prog =
                        transcodings
                            .mapNotNull { it as? JsonObject }
                            .firstOrNull { tc ->
                                val isSnipped = tc["snipped"]?.jsonPrimitive?.booleanOrNull == true
                                val proto = (tc["format"] as? JsonObject)?.get("protocol")?.jsonPrimitive?.contentOrNull
                                !isSnipped && proto.equals("progressive", ignoreCase = true)
                            } ?: continue
                    val tcUrl = prog["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("https://") } ?: continue
                    scCandidates.add(
                        ScCandidate(
                            cand = ExternalTrackCandidate(trTitle, listOf(user), durSec, tcUrl),
                            transcodingUrl = tcUrl,
                            trackAuth = trackAuth,
                        ),
                    )
                }
                if (scCandidates.isEmpty()) return@withTimeoutOrNull null

                val bestCand =
                    HighQualityAudioResolver.selectBestCandidate(
                        ytTitle = effectiveTitle,
                        ytAuthor = effectiveAuthor,
                        ytDurationSec = durationSeconds,
                        candidates = scCandidates.map { it.cand },
                        rawYtTitle = title,
                        rawYtAuthor = author,
                    ) ?: return@withTimeoutOrNull null
                val matched = scCandidates.firstOrNull { it.cand === bestCand } ?: return@withTimeoutOrNull null

                val streamJsonRes =
                    httpClient.get(matched.transcodingUrl) {
                        parameter("client_id", clientId)
                        if (!matched.trackAuth.isNullOrBlank()) {
                            parameter("track_authorization", matched.trackAuth)
                        }
                        header(HttpHeaders.UserAgent, BROWSER_UA)
                    }
                if (streamJsonRes.status.value !in 200..299) return@withTimeoutOrNull null
                val finalUrl =
                    runCatching { json.parseToJsonElement(streamJsonRes.bodyAsText()).jsonObject["url"]?.jsonPrimitive?.contentOrNull }
                        .getOrNull()
                        ?.takeIf { it.startsWith("https://") && !it.contains(".m3u8", ignoreCase = true) }
                        ?: return@withTimeoutOrNull null

                verifyProgressiveAudioUrl(
                    httpClient = httpClient,
                    url = finalUrl,
                    sourceName = "SoundCloud MP3",
                    defaultMime = "audio/mpeg",
                    defaultCodecs = "mp3",
                    defaultBitrateBps = 128_000,
                )
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Audius decentralized music API resolver (zero API key, direct progressive MP3).
     * Resolves redirect target URL so `HeadChunkCache` keys match and playback skips a 302 RTT.
     */
    suspend fun resolveAudiusProgressive(
        httpClient: HttpClient,
        title: String,
        author: String,
        durationSeconds: Int?,
    ): VerifiedHighQualityStream? {
        if (title.isBlank()) return null
        val (effectiveTitle, effectiveAuthor) = HighQualityAudioResolver.extractTitleAndAuthor(title, author)
        val cleanTitle = HighQualityAudioResolver.cleanQueryPiece(effectiveTitle)
        val cleanAuthor = HighQualityAudioResolver.cleanQueryPiece(effectiveAuthor)
        if (cleanTitle.isBlank()) return null
        val query = if (cleanAuthor.isNotBlank()) "$cleanTitle $cleanAuthor" else cleanTitle

        return try {
            withTimeoutOrNull(3_000L) {
                val res =
                    httpClient.get("https://api.audius.co/v1/tracks/search") {
                        parameter("query", query)
                        parameter("app_name", "SimpMusic")
                        parameter("limit", "10")
                        header(HttpHeaders.UserAgent, BROWSER_UA)
                    }
                if (res.status.value !in 200..299) return@withTimeoutOrNull null
                val root = runCatching { json.parseToJsonElement(res.bodyAsText()).jsonObject }.getOrNull() ?: return@withTimeoutOrNull null
                val data = root["data"] as? JsonArray ?: return@withTimeoutOrNull null
                val candidates = ArrayList<ExternalTrackCandidate>(data.size)
                for (el in data) {
                    val tr = el as? JsonObject ?: continue
                    if (tr["is_streamable"]?.jsonPrimitive?.booleanOrNull == false) continue
                    val id = tr["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
                    val trTitle = tr["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
                    val dur = tr["duration"]?.jsonPrimitive?.intOrNull ?: continue
                    if (dur <= 0) continue
                    val artist = (tr["user"] as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty()
                    val streamUrl = "https://api.audius.co/v1/tracks/$id/stream?app_name=SimpMusic"
                    candidates.add(ExternalTrackCandidate(trTitle, listOf(artist), dur, streamUrl))
                }
                if (candidates.isEmpty()) return@withTimeoutOrNull null

                val best =
                    HighQualityAudioResolver.selectBestCandidate(
                        ytTitle = effectiveTitle,
                        ytAuthor = effectiveAuthor,
                        ytDurationSec = durationSeconds,
                        candidates = candidates,
                        rawYtTitle = title,
                        rawYtAuthor = author,
                    ) ?: return@withTimeoutOrNull null

                verifyProgressiveAudioUrl(
                    httpClient = httpClient,
                    url = best.url320,
                    sourceName = "Audius MP3",
                    defaultMime = "audio/mpeg",
                    defaultCodecs = "mp3",
                    defaultBitrateBps = 192_000,
                )
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            null
        }
    }

    internal suspend fun verifyProgressiveAudioUrl(
        httpClient: HttpClient,
        url: String,
        sourceName: String,
        defaultMime: String = "audio/webm",
        defaultCodecs: String = "opus",
        defaultBitrateBps: Int = 128_000,
    ): VerifiedHighQualityStream? =
        try {
            withTimeoutOrNull(3_500L) {
                var verified: VerifiedHighQualityStream? = null
                val headProbeBytes = 65_536L
                httpClient
                    .prepareGet(url) {
                        header(HttpHeaders.Range, "bytes=0-${headProbeBytes - 1L}")
                        header(HttpHeaders.UserAgent, BROWSER_UA)
                    }.execute { res ->
                        val status = res.status.value
                        if (status !in 200..206) return@execute
                        val contentType = res.headers[HttpHeaders.ContentType]?.lowercase().orEmpty()
                        if (!contentType.startsWith("audio/") &&
                            !contentType.startsWith("video/mp4") &&
                            !contentType.startsWith("video/webm") &&
                            !contentType.startsWith("application/octet-stream")
                        ) {
                            return@execute
                        }
                        val finalUrl = res.request.url.toString()
                        if (finalUrl.contains(".m3u8", ignoreCase = true) || finalUrl.contains(".mpd", ignoreCase = true)) {
                            return@execute
                        }
                        val contentRange = res.headers[HttpHeaders.ContentRange].orEmpty()
                        val rangeTotal = contentRangeTotalRegex.find(contentRange)?.groupValues?.getOrNull(1)?.toLongOrNull()
                        val totalBytes = rangeTotal ?: res.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0L
                        val packet = res.bodyAsChannel().readRemaining(headProbeBytes)
                        val sample = packet.readByteArray()
                        if (sample.size < 128 || !HighQualityAudioResolver.isPlayableAudioHeader(sample)) {
                            return@execute
                        }
                        if (status == 206 && rangeTotal != null && rangeTotal > 0L) {
                            com.maxrave.domain.data.player.HeadChunkCache.put(finalUrl, sample, rangeTotal)
                        }
                        val resolvedMime =
                            when {
                                contentType.contains("mpeg") -> "audio/mpeg"
                                contentType.contains("mp4") -> "audio/mp4"
                                contentType.contains("webm") -> "audio/webm"
                                contentType.contains("ogg") -> "audio/ogg"
                                else -> defaultMime
                            }
                        val resolvedCodecs =
                            when (resolvedMime) {
                                "audio/mpeg" -> "mp3"
                                "audio/mp4" -> "mp4a.40.2"
                                "audio/webm", "audio/ogg" -> "opus"
                                else -> defaultCodecs
                            }
                        verified =
                            VerifiedHighQualityStream(
                                url = finalUrl,
                                bitrateBps = defaultBitrateBps,
                                sampleRateHz = 44_100,
                                contentLength = totalBytes,
                                mimeType = resolvedMime,
                                codecs = resolvedCodecs,
                                sourceName = sourceName,
                            )
                    }
                verified
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            null
        }

    /**
     * Searches healthy Invidious instances for [title] + [author] when the original YouTube `videoId`
     * itself is dead, deleted, region-locked, age-gated, or blocked on the user's IP, then verifies
     * and returns a server-proxied `&local=true` progressive audio stream (`audio/webm` / `audio/mp4`).
     */
    suspend fun resolveInvidiousSearchAndProxy(
        httpClient: HttpClient,
        originalVideoId: String,
        title: String,
        author: String,
        durationSeconds: Int?,
    ): VerifiedHighQualityStream? {
        if (title.isBlank()) return null
        val (effectiveTitle, effectiveAuthor) = HighQualityAudioResolver.extractTitleAndAuthor(title, author)
        val cleanTitle = HighQualityAudioResolver.cleanQueryPiece(effectiveTitle)
        val cleanAuthor = HighQualityAudioResolver.cleanQueryPiece(effectiveAuthor)
        if (cleanTitle.isBlank()) return null
        val query = if (cleanAuthor.isNotBlank()) "$cleanTitle $cleanAuthor audio" else "$cleanTitle audio"

        val hosts = getHealthyInvidiousHosts(httpClient).take(2)
        for (host in hosts) {
            val matchedVid =
                try {
                    withTimeoutOrNull(2_500L) {
                        val res =
                            httpClient.get("$host/api/v1/search") {
                                parameter("q", query)
                                parameter("type", "video")
                                header(HttpHeaders.UserAgent, BROWSER_UA)
                            }
                        if (res.status.value !in 200..299) return@withTimeoutOrNull null
                        val arr = runCatching { json.parseToJsonElement(res.bodyAsText()).jsonArray }.getOrNull() ?: return@withTimeoutOrNull null
                        val candidates = ArrayList<ExternalTrackCandidate>(10)
                        for (el in arr) {
                            val obj = el as? JsonObject ?: continue
                            val vid = obj["videoId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it != originalVideoId } ?: continue
                            val candTitle = obj["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
                            val candAuthor = obj["author"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            val dur = obj["lengthSeconds"]?.jsonPrimitive?.intOrNull ?: continue
                            if (dur !in 20..900) continue
                            val (cTitle, cAuthor) = HighQualityAudioResolver.extractTitleAndAuthor(candTitle, candAuthor)
                            candidates.add(
                                ExternalTrackCandidate(
                                    title = cTitle,
                                    artists = listOf(cAuthor, candAuthor).filter { it.isNotBlank() },
                                    durationSec = dur,
                                    url320 = vid,
                                ),
                            )
                            if (candidates.size >= 12) break
                        }
                        HighQualityAudioResolver
                            .selectBestCandidate(
                                ytTitle = effectiveTitle,
                                ytAuthor = effectiveAuthor,
                                ytDurationSec = durationSeconds,
                                candidates = candidates,
                                rawYtTitle = title,
                                rawYtAuthor = author,
                            )?.url320
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    null
                }
            if (!matchedVid.isNullOrBlank()) {
                for (itag in listOf(251, 140)) {
                    val proxyUrl = "$host/latest_version?id=$matchedVid&itag=$itag&local=true"
                    val verified =
                        verifyProgressiveAudioUrl(
                            httpClient = httpClient,
                            url = proxyUrl,
                            sourceName = "Invidious Search+Proxy",
                            defaultMime = if (itag == 140) "audio/mp4" else "audio/webm",
                            defaultCodecs = if (itag == 140) "mp4a.40.2" else "opus",
                            defaultBitrateBps = 128_000,
                        )
                    if (verified != null) return verified
                }
            }
        }
        return null
    }

    /**
     * Parallel multi-service progressive audio rescue race when YouTube fails:
     * JioSaavn (Direct Official + Mirror, >= 120k) + Invidious `&local=true` Proxy +
     * Invidious Search+Proxy (global catalog!) + SoundCloud Progressive MP3 + Audius Progressive MP3.
     */
    suspend fun rescueAudio(
        httpClient: HttpClient,
        videoId: String,
        title: String,
        author: String,
        durationSeconds: Int?,
        includeJioSaavn: Boolean = true,
    ): VerifiedHighQualityStream? =
        withTimeoutOrNull(6_000L) {
            val racers =
                buildList<suspend () -> VerifiedHighQualityStream?> {
                    if (includeJioSaavn && title.isNotBlank()) {
                        add {
                            HighQualityAudioResolver.resolve(
                                httpClient = httpClient,
                                title = title,
                                author = author,
                                durationSeconds = durationSeconds,
                                minBitrateBps = 120_000,
                            )
                        }
                    }
                    if (videoId.isNotBlank()) {
                        add {
                            resolveInvidiousLocalProxy(httpClient = httpClient, videoId = videoId)
                        }
                    }
                    if (title.isNotBlank()) {
                        add {
                            resolveInvidiousSearchAndProxy(
                                httpClient = httpClient,
                                originalVideoId = videoId,
                                title = title,
                                author = author,
                                durationSeconds = durationSeconds,
                            )
                        }
                        add {
                            resolveSoundCloudProgressive(
                                httpClient = httpClient,
                                title = title,
                                author = author,
                                durationSeconds = durationSeconds,
                            )
                        }
                        add {
                            resolveAudiusProgressive(
                                httpClient = httpClient,
                                title = title,
                                author = author,
                                durationSeconds = durationSeconds,
                            )
                        }
                    }
                }
            raceFirstNonNull(racers)?.also { win ->
                Logger.i(TAG, "$videoId: multi-service rescue won via ${win.sourceName} (${win.mimeType})")
            }
        }
}

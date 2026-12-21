package com.maxrave.kotlinytmusicscraper

import com.maxrave.logger.Logger
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

data class VerifiedHighQualityStream(
    val url: String,
    val bitrateBps: Int,
    val sampleRateHz: Int,
    val contentLength: Long,
    val mimeType: String,
    val codecs: String,
    val sourceName: String,
)

internal data class ExternalTrackCandidate(
    val title: String,
    val artists: List<String>,
    val durationSec: Int,
    val url320: String,
    val url160: String? = null,
)

internal object HighQualityAudioResolver {
    private const val TAG = "HighQualityAudio"
    private const val JIOSAAVN_DIRECT_API = "https://www.jiosaavn.com/api.php"
    private const val JIOSAAVN_DES_KEY = "38346591"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    // Official JioSaavn direct endpoint needs zero third-party proxy; saavn.sumit.co serves as mirror #2
    // (and primary on iOS where JCA DES is unavailable).
    private val mirrors =
        listOf(
            JIOSAAVN_DIRECT_API,
            "https://saavn.sumit.co/api/search/songs",
        )

    private const val NEGATIVE_CACHE_TTL_MS = 15L * 60L * 1000L
    private const val MIRROR_BACKOFF_MS = 5L * 60L * 1000L
    private val cacheMutex = Mutex()
    private val negativeCache = linkedMapOf<String, Long>()
    private val mirrorCooldownUntilMs = linkedMapOf<String, Long>()

    @OptIn(ExperimentalTime::class)
    private fun nowMs(): Long = Clock.System.now().toEpochMilliseconds()

    private suspend fun isNegativeCached(
        key: String,
        now: Long,
    ): Boolean =
        cacheMutex.withLock {
            val exp = negativeCache[key] ?: return@withLock false
            if (exp <= now) {
                negativeCache.remove(key)
                false
            } else {
                true
            }
        }

    private suspend fun recordNegativeCache(
        key: String,
        now: Long,
    ) {
        cacheMutex.withLock {
            negativeCache[key] = now + NEGATIVE_CACHE_TTL_MS
            while (negativeCache.size > 300) {
                val firstKey = negativeCache.entries.firstOrNull()?.key ?: break
                negativeCache.remove(firstKey)
            }
        }
    }

    private suspend fun isMirrorCoolingDown(
        endpoint: String,
        now: Long,
    ): Boolean =
        cacheMutex.withLock {
            (mirrorCooldownUntilMs[endpoint] ?: 0L) > now
        }

    private suspend fun cooldownMirror(
        endpoint: String,
        now: Long,
    ) {
        cacheMutex.withLock {
            mirrorCooldownUntilMs[endpoint] = now + MIRROR_BACKOFF_MS
        }
    }

    private val variantKeywords =
        listOf(
            "slowed",
            "sped up",
            "speed up",
            "nightcore",
            "reverb",
            "remix",
            "instrumental",
            "karaoke",
            "8d",
            "acoustic",
            "cover",
            "lofi",
            "lo-fi",
            "mashup",
            "ringtone",
            "tribute",
            "orchestral",
            "live",
        )

    private val artistStopwords =
        setOf(
            "the",
            "and",
            "for",
            "new",
            "mix",
            "lil",
            "boy",
            "dj",
            "feat",
            "official",
            "music",
            "records",
            "audio",
            "video",
            "topic",
            "vevo",
            "band",
            "club",
            "live",
            "prod",
            "beats",
            "sound",
            "sounds",
            "song",
            "songs",
            "channel",
            "media",
            "entertainment",
        )

    private val noiseParenRegex =
        Regex(
            """[\(\[]\s*(official\s*(audio|video|music\s*video|lyric\s*video|visualizer)|lyrics?|audio|visualizer|hd|hq|4k|explicit|clean|topic|feat\.?[^)\]]*|ft\.?[^)\]]*)\s*[\)\]]""",
            RegexOption.IGNORE_CASE,
        )
    private val featTailRegex = Regex("""\s+(feat\.?|ft\.?)\s+.*$""", RegexOption.IGNORE_CASE)
    private val channelNoiseRegex = Regex("""(\s*-\s*Topic$|vevo$|official$)""", RegexOption.IGNORE_CASE)
    // Unicode-aware: preserves non-Latin letters/digits (Vietnamese, CJK, Cyrillic, Hindi, Arabic).
    private val nonAlnumRegex = Regex("""[^\p{L}\p{N}\s]""")
    private val multiSpaceRegex = Regex("""\s+""")

    suspend fun resolve(
        httpClient: HttpClient,
        title: String,
        author: String,
        durationSeconds: Int?,
        minBitrateBps: Int = 240_000,
    ): VerifiedHighQualityStream? {
        if (title.isBlank()) return null
        if (durationSeconds != null && durationSeconds !in 20..900) return null

        // Split "Artist - Track Title" YouTube uploads into real artist + title.
        val (effectiveTitle, effectiveAuthor) = extractTitleAndAuthor(title, author)
        if (normalizeTitle(effectiveTitle).isBlank()) return null
        val cleanTitle = cleanQueryPiece(effectiveTitle)
        val cleanAuthor = cleanQueryPiece(effectiveAuthor.replace(channelNoiseRegex, ""))
        if (cleanTitle.isBlank()) return null

        val now = nowMs()
        val modeTag = if (minBitrateBps >= 240_000) "hq" else "rescue"
        val cacheKey = "$modeTag|${normalizeTitle(effectiveTitle)}|${normalizeText(effectiveAuthor)}|${durationSeconds ?: -1}"
        if (isNegativeCached(cacheKey, now)) return null
        val activeMirrors = mirrors.filterNot { isMirrorCoolingDown(it, now) }
        if (activeMirrors.isEmpty()) return null

        val primaryQuery =
            if (cleanAuthor.isNotBlank() && !cleanTitle.contains(cleanAuthor, ignoreCase = true)) {
                "$cleanTitle $cleanAuthor"
            } else {
                cleanTitle
            }
        val queries =
            buildList {
                add(primaryQuery)
                if (cleanTitle != primaryQuery && cleanTitle.length >= 4) {
                    add(cleanTitle)
                }
            }

        val resolved =
            withTimeoutOrNull(2_800L) {
                coroutineScope {
                    val jobs =
                        activeMirrors.flatMap { mirror ->
                            queries.map { q ->
                                async {
                                    val candidates = fetchCandidates(httpClient, mirror, q)
                                    val best =
                                        selectBestCandidate(
                                            ytTitle = effectiveTitle,
                                            ytAuthor = effectiveAuthor,
                                            rawYtTitle = title,
                                            rawYtAuthor = author,
                                            ytDurationSec = durationSeconds,
                                            candidates = candidates,
                                        ) ?: return@async null
                                    verifyCandidate(httpClient, best, minBitrateBps)
                                }
                            }
                        }
                    val pending = jobs.toMutableList()
                    while (pending.isNotEmpty()) {
                        val (done, result) =
                            select<Pair<Deferred<VerifiedHighQualityStream?>, VerifiedHighQualityStream?>> {
                                pending.forEach { d -> d.onAwait { d to it } }
                            }
                        pending.remove(done)
                        if (result != null) {
                            jobs.forEach { it.cancel() }
                            Logger.i(
                                TAG,
                                "Verified ${result.sourceName} match for '$title' ($author): ${result.bitrateBps / 1000} kbps, ${result.contentLength} bytes",
                            )
                            return@coroutineScope result
                        }
                    }
                    null
                }
            }
        if (resolved == null) {
            recordNegativeCache(cacheKey, nowMs())
        }
        return resolved
    }

    internal fun extractTitleAndAuthor(
        title: String,
        author: String,
    ): Pair<String, String> {
        val decodedTitle = decodeHtmlEntities(title).trim()
        val decodedAuthor = decodeHtmlEntities(author).trim()
        val dashIdx = decodedTitle.indexOf(" - ")
        if (dashIdx > 1 && dashIdx < decodedTitle.length - 4) {
            val left = decodedTitle.substring(0, dashIdx).trim()
            val right = decodedTitle.substring(dashIdx + 3).trim()
            if (left.isNotEmpty() && right.isNotEmpty()) {
                val combinedAuthor = if (decodedAuthor.isBlank()) left else "$left, $decodedAuthor"
                return right to combinedAuthor
            }
        }
        return decodedTitle to decodedAuthor
    }

    private suspend fun fetchCandidates(
        httpClient: HttpClient,
        endpoint: String,
        query: String,
    ): List<ExternalTrackCandidate> =
        try {
            withTimeoutOrNull(1_800L) {
                val response =
                    if (endpoint == JIOSAAVN_DIRECT_API) {
                        httpClient.get(endpoint) {
                            parameter("__call", "search.getResults")
                            parameter("_format", "json")
                            parameter("_marker", "0")
                            parameter("api_version", "4")
                            parameter("ctx", "web6dot0")
                            parameter("n", "12")
                            parameter("p", "1")
                            parameter("q", query)
                            header(
                                HttpHeaders.UserAgent,
                                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
                            )
                        }
                    } else {
                        httpClient.get(endpoint) {
                            parameter("query", query)
                            parameter("limit", "12")
                        }
                    }
                val code = response.status.value
                if (code == 402 || code == 429 || code in 500..599) {
                    cooldownMirror(endpoint, nowMs())
                    return@withTimeoutOrNull emptyList()
                }
                if (code !in 200..299) return@withTimeoutOrNull emptyList()
                val text = response.bodyAsText()
                if (endpoint == JIOSAAVN_DIRECT_API) {
                    parseDirectJioSaavnCandidates(text)
                } else {
                    parseCandidates(text)
                }
            } ?: emptyList()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            emptyList()
        }

    internal fun decryptDirectJioSaavnUrls(
        encryptedMediaUrl: String,
        has320: Boolean,
    ): Pair<String?, String?> {
        val raw = desEcbDecryptBase64(encryptedMediaUrl, JIOSAAVN_DES_KEY) ?: return null to null
        val httpsUrl =
            raw
                .trim()
                .replace("http://", "https://")
                .replace("https://preview.saavncdn.com", "https://aac.saavncdn.com")
        if (!httpsUrl.startsWith("https://")) return null to null
        val url320 =
            if (has320) {
                httpsUrl.replace(Regex("_(?:96|160)\\.mp4$"), "_320.mp4")
            } else {
                null
            }
        val url160 = httpsUrl.replace(Regex("_(?:96|320)\\.mp4$"), "_160.mp4")
        return url320 to url160
    }

    internal fun parseDirectJioSaavnCandidates(body: String): List<ExternalTrackCandidate> {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
        val results = root["results"] as? JsonArray ?: return emptyList()
        val out = ArrayList<ExternalTrackCandidate>(results.size)
        for (el in results) {
            val obj = el as? JsonObject ?: continue
            val name = decodeHtmlEntities(obj["title"]?.jsonPrimitive?.contentOrNull ?: continue)
            val moreInfo = obj["more_info"] as? JsonObject ?: continue
            val dur = moreInfo["duration"]?.jsonPrimitive?.let { it.intOrNull ?: it.contentOrNull?.toIntOrNull() } ?: continue
            if (dur <= 0) continue
            val encrypted = moreInfo["encrypted_media_url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
            val has320 = moreInfo["320kbps"]?.jsonPrimitive?.contentOrNull.equals("true", ignoreCase = true)
            val (url320, url160) = decryptDirectJioSaavnUrls(encrypted, has320)
            val primaryUrl = url320 ?: url160 ?: continue

            val artists = LinkedHashSet<String>()
            val artistMap = moreInfo["artistMap"] as? JsonObject
            if (artistMap != null) {
                for (group in listOf("primary_artists", "featured_artists", "artists")) {
                    val arr = artistMap[group] as? JsonArray ?: continue
                    for (item in arr) {
                        val n = (item as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull
                        if (!n.isNullOrBlank()) artists.add(decodeHtmlEntities(n).trim())
                    }
                }
            }
            if (artists.isEmpty()) {
                obj["subtitle"]?.jsonPrimitive?.contentOrNull?.substringBefore(" - ")?.split(",")?.forEach {
                    val s = decodeHtmlEntities(it).trim()
                    if (s.isNotEmpty()) artists.add(s)
                }
            }
            out.add(
                ExternalTrackCandidate(
                    title = name,
                    artists = artists.toList(),
                    durationSec = dur,
                    url320 = primaryUrl,
                    url160 = url160,
                ),
            )
        }
        return out
    }

    internal fun parseCandidates(body: String): List<ExternalTrackCandidate> {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
        val dataObj = root["data"]?.jsonObject ?: return emptyList()
        val results = dataObj["results"]?.jsonArray ?: return emptyList()
        val out = ArrayList<ExternalTrackCandidate>(results.size)
        for (el in results) {
            val obj = el as? JsonObject ?: continue
            val name = decodeHtmlEntities(obj["name"]?.jsonPrimitive?.contentOrNull ?: continue)
            val dur = obj["duration"]?.jsonPrimitive?.let { it.intOrNull ?: it.contentOrNull?.toIntOrNull() } ?: continue
            if (dur <= 0) continue

            val downloadUrls = obj["downloadUrl"] as? JsonArray ?: continue
            val urlObjs = downloadUrls.mapNotNull { it as? JsonObject }
            val url320 =
                urlObjs
                    .firstOrNull { it["quality"]?.jsonPrimitive?.contentOrNull?.equals("320kbps", ignoreCase = true) == true }
                    ?.let { it["link"]?.jsonPrimitive?.contentOrNull ?: it["url"]?.jsonPrimitive?.contentOrNull }
                    ?.takeIf { it.startsWith("https://") }
            val url160 =
                urlObjs
                    .firstOrNull { it["quality"]?.jsonPrimitive?.contentOrNull?.equals("160kbps", ignoreCase = true) == true }
                    ?.let { it["link"]?.jsonPrimitive?.contentOrNull ?: it["url"]?.jsonPrimitive?.contentOrNull }
                    ?.takeIf { it.startsWith("https://") }
            val primaryUrl = url320 ?: url160 ?: continue

            val artists = extractArtists(obj)
            out.add(ExternalTrackCandidate(title = name, artists = artists, durationSec = dur, url320 = primaryUrl, url160 = url160))
        }
        return out
    }

    private fun extractArtists(obj: JsonObject): List<String> {
        val names = LinkedHashSet<String>()
        obj["primaryArtists"]?.jsonPrimitive?.contentOrNull?.split(",")?.forEach {
            val s = decodeHtmlEntities(it).trim()
            if (s.isNotEmpty()) names.add(s)
        }
        obj["featuredArtists"]?.jsonPrimitive?.contentOrNull?.split(",")?.forEach {
            val s = decodeHtmlEntities(it).trim()
            if (s.isNotEmpty()) names.add(s)
        }
        val artistsObj = obj["artists"] as? JsonObject
        if (artistsObj != null) {
            for (group in listOf("primary", "featured", "all")) {
                val arr = artistsObj[group] as? JsonArray ?: continue
                for (item in arr) {
                    val n = (item as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull
                    if (!n.isNullOrBlank()) names.add(decodeHtmlEntities(n).trim())
                }
            }
        }
        return names.toList()
    }

    internal fun selectBestCandidate(
        ytTitle: String,
        ytAuthor: String,
        ytDurationSec: Int?,
        candidates: List<ExternalTrackCandidate>,
        rawYtTitle: String = ytTitle,
        rawYtAuthor: String = ytAuthor,
    ): ExternalTrackCandidate? {
        val normYtTitle = normalizeTitle(ytTitle)
        val normYtAuthor = normalizeText(ytAuthor.replace(channelNoiseRegex, ""))
        val combinedYtContext = normalizeText("$rawYtTitle $rawYtAuthor $ytTitle $ytAuthor")
        if (normYtTitle.isBlank()) return null

        var best: ExternalTrackCandidate? = null
        var bestScore = Int.MIN_VALUE

        for (c in candidates) {
            if (ytDurationSec == null) {
                if (c.durationSec !in 60..900) continue
            } else {
                val durDiff = abs(c.durationSec - ytDurationSec)
                if (durDiff > 12) continue
            }
            if (hasVariantConflict(rawYtTitle, c.title)) continue

            val normCandTitle = normalizeTitle(c.title)
            if (normCandTitle.isBlank()) continue

            val exactTitle = normCandTitle == normYtTitle
            val titleScore =
                when {
                    exactTitle -> 100
                    ytDurationSec == null -> 0 // Unknown duration requires exact normalized title match.
                    normYtTitle.contains(normCandTitle) && normCandTitle.length * 100 >= normYtTitle.length * 65 -> 80
                    normCandTitle.contains(normYtTitle) && normYtTitle.length * 100 >= normCandTitle.length * 65 -> 75
                    else -> 0
                }
            if (titleScore == 0) continue

            val durDiff = ytDurationSec?.let { abs(c.durationSec - it) } ?: 0
            // Partial title matches still require tight ±5s duration match; exact title + artist
            // matches allow up to ±12s (common when YouTube plays a music video with intro/outro).
            if (!exactTitle && durDiff > 5) continue

            val artistMatches = matchesAnyArtist(c.artists, normYtAuthor, combinedYtContext)
            if (!artistMatches) continue

            val score = titleScore - (durDiff * 4)
            if (score > bestScore) {
                bestScore = score
                best = c
            }
        }
        return best
    }

    internal fun matchesAnyArtist(
        candidateArtists: List<String>,
        normYtAuthor: String,
        combinedYtContext: String,
    ): Boolean =
        candidateArtists.any { artist ->
            val normArtist = normalizeText(artist)
            if (normArtist.length < 2 || normArtist in artistStopwords) return@any false
            val fullMatch =
                normYtAuthor == normArtist ||
                    (normArtist.length >= 4 && normYtAuthor.contains(normArtist)) ||
                    (normYtAuthor.length >= 4 && normArtist.contains(normYtAuthor)) ||
                    (normArtist.length >= 4 && combinedYtContext.contains(normArtist))
            fullMatch || sharesArtistToken(normYtAuthor, normArtist)
        }

    private val contentRangeTotalRegex = Regex("""bytes\s+\d+-\d+/(\d+)""", RegexOption.IGNORE_CASE)

    internal fun isPlayableAudioHeader(bytes: ByteArray): Boolean {
        if (bytes.size < 16) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        // Reject HTML/XML/JSON/M3U8 error or manifest bodies disguised as HTTP 200.
        if (b0 == '<'.code || b0 == '{'.code || b0 == '['.code || b0 == '#'.code) return false
        // ISO BMFF (MP4 / M4A): box type "ftyp", "moov", or "styp" at bytes 4..7.
        if (bytes.size >= 8) {
            val box =
                charArrayOf(
                    (bytes[4].toInt() and 0xFF).toChar(),
                    (bytes[5].toInt() and 0xFF).toChar(),
                    (bytes[6].toInt() and 0xFF).toChar(),
                    (bytes[7].toInt() and 0xFF).toChar(),
                ).concatToString()
            if (box == "ftyp" || box == "moov" || box == "styp") return true
        }
        // WebM / Matroska EBML header: 1A 45 DF A3.
        if (b0 == 0x1A && b1 == 0x45 && b2 == 0xDF && b3 == 0xA3) return true
        // Ogg ("OggS") or FLAC ("fLaC").
        if (b0 == 'O'.code && b1 == 'g'.code && b2 == 'g'.code && b3 == 'S'.code) return true
        if (b0 == 'f'.code && b1 == 'L'.code && b2 == 'a'.code && b3 == 'C'.code) return true
        // ID3v2 ("ID3") or ADTS/MP3 sync word (0xFF 0xE0..0xFF).
        if (b0 == 'I'.code && b1 == 'D'.code && b2 == '3'.code) return true
        if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) return true
        return false
    }

    private suspend fun verifyCandidate(
        httpClient: HttpClient,
        candidate: ExternalTrackCandidate,
        minBitrateBps: Int,
    ): VerifiedHighQualityStream? {
        verifyStreamUrl(httpClient, candidate.url320, candidate.title, candidate.durationSec, minBitrateBps)?.let { return it }
        if (minBitrateBps < 240_000 && !candidate.url160.isNullOrBlank() && candidate.url160 != candidate.url320) {
            return verifyStreamUrl(httpClient, candidate.url160, candidate.title, candidate.durationSec, minBitrateBps)
        }
        return null
    }

    private suspend fun verifyStreamUrl(
        httpClient: HttpClient,
        url: String,
        title: String,
        durationSec: Int,
        minBitrateBps: Int,
    ): VerifiedHighQualityStream? =
        try {
            withTimeoutOrNull(1_800L) {
                var verified: VerifiedHighQualityStream? = null
                httpClient
                    .prepareGet(url) {
                        header(HttpHeaders.Range, "bytes=0-131071")
                    }.execute { res ->
                        val status = res.status.value
                        if (status !in 200..206) return@execute
                        val contentType = res.headers[HttpHeaders.ContentType]?.lowercase().orEmpty()
                        if (!contentType.startsWith("audio/") && !contentType.startsWith("video/mp4") && !contentType.startsWith("application/octet-stream")) {
                            return@execute
                        }
                        val contentRange = res.headers[HttpHeaders.ContentRange].orEmpty()
                        val rangeTotal = contentRangeTotalRegex.find(contentRange)?.groupValues?.getOrNull(1)?.toLongOrNull()
                        val totalBytes =
                            rangeTotal
                                ?: res.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                                ?: return@execute
                        if (totalBytes <= 0L) return@execute

                        val realBitrateBps = ((totalBytes * 8L) / durationSec.coerceAtLeast(1)).toInt()
                        if (realBitrateBps !in minBitrateBps..450_000) {
                            Logger.w(TAG, "Rejecting unverified bitrate ${realBitrateBps / 1000} kbps for $title (min=${minBitrateBps / 1000})")
                            return@execute
                        }

                        val packet = res.bodyAsChannel().readRemaining(131_072L)
                        val sample = packet.readByteArray()
                        if (sample.size < 128 || !isPlayableAudioHeader(sample)) {
                            Logger.w(TAG, "Rejecting non-audio payload for $title (${sample.size} bytes)")
                            return@execute
                        }
                        // Only populate HeadChunkCache when upstream honored HTTP 206 Partial Content
                        // with Content-Range so tail Range fetches never splice byte 0 mid-stream.
                        if (status == 206 && rangeTotal != null) {
                            com.maxrave.domain.data.player.HeadChunkCache.put(url, sample, totalBytes)
                        }

                        val label = if (realBitrateBps >= 240_000) "JioSaavn 320k AAC" else "JioSaavn 160k AAC"
                        verified =
                            VerifiedHighQualityStream(
                                url = url,
                                bitrateBps = realBitrateBps,
                                sampleRateHz = 44_100,
                                contentLength = totalBytes,
                                mimeType = "audio/mp4",
                                codecs = "mp4a.40.2",
                                sourceName = label,
                            )
                    }
                verified
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            null
        }

    internal fun hasVariantConflict(
        ytTitle: String,
        candidateTitle: String,
    ): Boolean {
        val ytLower = decodeHtmlEntities(ytTitle).lowercase()
        val candLower = decodeHtmlEntities(candidateTitle).lowercase()
        for (kw in variantKeywords) {
            val regex = Regex("""\b${Regex.escape(kw)}\b""")
            val ytHas = regex.containsMatchIn(ytLower)
            val candHas = regex.containsMatchIn(candLower)
            if (ytHas != candHas) return true
        }
        return false
    }

    internal fun normalizeTitle(raw: String): String {
        val decoded = decodeHtmlEntities(raw)
        val stripped = decoded.replace(noiseParenRegex, " ").replace(featTailRegex, "")
        return normalizeText(stripped)
    }

    internal fun normalizeText(raw: String): String =
        decodeHtmlEntities(raw)
            .lowercase()
            .replace(nonAlnumRegex, " ")
            .replace(multiSpaceRegex, " ")
            .trim()

    internal fun cleanQueryPiece(raw: String): String =
        decodeHtmlEntities(raw)
            .replace(noiseParenRegex, " ")
            .replace(multiSpaceRegex, " ")
            .trim()

    internal fun sharesArtistToken(
        a: String,
        b: String,
    ): Boolean {
        if (a.isBlank() || b.isBlank()) return false
        val tokensA = a.split(" ").filter { it.length >= 4 && it !in artistStopwords }.toSet()
        if (tokensA.isEmpty()) return false
        return b.split(" ").any { it.length >= 4 && it !in artistStopwords && it in tokensA }
    }

    internal fun decodeHtmlEntities(raw: String): String =
        raw
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#039;", "'")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
}

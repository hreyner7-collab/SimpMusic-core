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
import kotlinx.io.readByteArray
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.concurrent.Volatile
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
)

internal object HighQualityAudioResolver {
    private const val TAG = "HighQualityAudio"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val mirrors = listOf(
        "https://jiosaavn-api-privatecvc2.vercel.app/search/songs",
        "https://saavn.sumit.co/api/search/songs",
    )

    private const val NEGATIVE_CACHE_TTL_MS = 15L * 60L * 1000L
    private const val MIRROR_BACKOFF_MS = 5L * 60L * 1000L
    private val negativeCache = linkedMapOf<String, Long>()
    private val mirrorCooldownUntilMs = linkedMapOf<String, Long>()

    @OptIn(ExperimentalTime::class)
    private fun nowMs(): Long = Clock.System.now().toEpochMilliseconds()

    private fun isNegativeCached(key: String, now: Long): Boolean =
        synchronized(negativeCache) {
            val exp = negativeCache[key] ?: return@synchronized false
            if (exp <= now) {
                negativeCache.remove(key)
                false
            } else {
                true
            }
        }

    private fun recordNegativeCache(key: String, now: Long) {
        synchronized(negativeCache) {
            negativeCache[key] = now + NEGATIVE_CACHE_TTL_MS
            while (negativeCache.size > 300) {
                val firstKey = negativeCache.entries.firstOrNull()?.key ?: break
                negativeCache.remove(firstKey)
            }
        }
    }

    private fun isMirrorCoolingDown(endpoint: String, now: Long): Boolean =
        synchronized(mirrorCooldownUntilMs) {
            (mirrorCooldownUntilMs[endpoint] ?: 0L) > now
        }

    private fun cooldownMirror(endpoint: String, now: Long) {
        synchronized(mirrorCooldownUntilMs) {
            mirrorCooldownUntilMs[endpoint] = now + MIRROR_BACKOFF_MS
        }
    }

    private val variantKeywords = listOf(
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

    private val noiseParenRegex =
        Regex(
            """[\(\[]\s*(official\s*(audio|video|music\s*video|lyric\s*video|visualizer)|lyrics?|audio|visualizer|hd|hq|4k|explicit|clean|topic|feat\.?[^)\]]*|ft\.?[^)\]]*)\s*[\)\]]""",
            RegexOption.IGNORE_CASE,
        )
    private val featTailRegex = Regex("""\s+(feat\.?|ft\.?)\s+.*$""", RegexOption.IGNORE_CASE)
    private val channelNoiseRegex = Regex("""(\s*-\s*Topic$|vevo$|official$)""", RegexOption.IGNORE_CASE)
    private val nonAlnumRegex = Regex("""[^a-z0-9\s]""")
    private val multiSpaceRegex = Regex("""\s+""")

    suspend fun resolve(
        httpClient: HttpClient,
        title: String,
        author: String,
        durationSeconds: Int,
    ): VerifiedHighQualityStream? {
        if (title.isBlank() || durationSeconds !in 20..900) return null

        // Split "Artist - Track Title" YouTube uploads into real artist + title.
        val (effectiveTitle, effectiveAuthor) = extractTitleAndAuthor(title, author)
        // Short-circuit titles that normalize to empty (e.g. non-Latin-only titles) before firing HTTP requests.
        if (normalizeTitle(effectiveTitle).isBlank()) return null
        val cleanTitle = cleanQueryPiece(effectiveTitle)
        val cleanAuthor = cleanQueryPiece(effectiveAuthor.replace(channelNoiseRegex, ""))
        if (cleanTitle.isBlank()) return null

        val now = nowMs()
        val cacheKey = "${normalizeTitle(effectiveTitle)}|${normalizeText(effectiveAuthor)}|$durationSeconds"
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

        // Race mirrors x queries in parallel so the fastest verified 320 kbps match wins immediately.
        val resolved =
            withTimeoutOrNull(2600L) {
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
                                    verifyStream(httpClient, best)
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
                                "Verified 320k match for '$title' ($author): ${result.bitrateBps / 1000} kbps, ${result.contentLength} bytes",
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
            withTimeoutOrNull(1700L) {
                val response =
                    httpClient.get(endpoint) {
                        parameter("query", query)
                        parameter("limit", "12")
                    }
                val code = response.status.value
                if (code == 429 || code in 500..599) {
                    cooldownMirror(endpoint, nowMs())
                    return@withTimeoutOrNull emptyList()
                }
                if (code !in 200..299) return@withTimeoutOrNull emptyList()
                parseCandidates(response.bodyAsText())
            } ?: emptyList()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            emptyList()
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
            val url320 =
                downloadUrls
                    .mapNotNull { it as? JsonObject }
                    .firstOrNull { it["quality"]?.jsonPrimitive?.contentOrNull?.equals("320kbps", ignoreCase = true) == true }
                    ?.let { it["link"]?.jsonPrimitive?.contentOrNull ?: it["url"]?.jsonPrimitive?.contentOrNull }
                    ?.takeIf { it.startsWith("https://") }
                    ?: continue

            val artists = extractArtists(obj)
            out.add(ExternalTrackCandidate(title = name, artists = artists, durationSec = dur, url320 = url320))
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
        ytDurationSec: Int,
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
            val durDiff = abs(c.durationSec - ytDurationSec)
            if (durDiff > 12) continue
            if (hasVariantConflict(rawYtTitle, c.title)) continue

            val normCandTitle = normalizeTitle(c.title)
            if (normCandTitle.isBlank()) continue

            val exactTitle = normCandTitle == normYtTitle
            val titleScore =
                when {
                    exactTitle -> 100
                    normYtTitle.contains(normCandTitle) && normCandTitle.length * 100 >= normYtTitle.length * 65 -> 80
                    normCandTitle.contains(normYtTitle) && normYtTitle.length * 100 >= normCandTitle.length * 65 -> 75
                    else -> 0
                }
            if (titleScore == 0) continue

            // Partial title matches still require tight ±5s duration match; exact title + artist
            // matches allow up to ±12s (common when YouTube plays a music video with intro/outro).
            if (!exactTitle && durDiff > 5) continue

            val artistMatches =
                c.artists.any { artist ->
                    val normArtist = normalizeText(artist)
                    if (normArtist.length < 2) return@any false
                    normYtAuthor.contains(normArtist) ||
                        (normYtAuthor.length >= 2 && normArtist.contains(normYtAuthor)) ||
                        combinedYtContext.contains(normArtist) ||
                        sharesArtistToken(normYtAuthor, normArtist)
                }
            if (!artistMatches) continue

            val score = titleScore - (durDiff * 4)
            if (score > bestScore) {
                bestScore = score
                best = c
            }
        }
        return best
    }

    private val contentRangeTotalRegex = Regex("""bytes\s+\d+-\d+/(\d+)""", RegexOption.IGNORE_CASE)

    internal fun isPlayableAudioHeader(bytes: ByteArray): Boolean {
        if (bytes.size < 128) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        // Reject HTML/XML/JSON error bodies disguised as HTTP 200.
        if (b0 == '<'.code || b0 == '{'.code || b0 == '['.code) return false
        // ISO BMFF (MP4 / M4A): box type "ftyp" or "moov" or "styp" at bytes 4..7.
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
        // ID3v2 ("ID3") or ADTS/MP3 sync word (0xFF 0xE0..0xFF).
        if (b0 == 'I'.code && b1 == 'D'.code && (bytes[2].toInt() and 0xFF) == '3'.code) return true
        if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) return true
        return false
    }

    private suspend fun verifyStream(
        httpClient: HttpClient,
        candidate: ExternalTrackCandidate,
    ): VerifiedHighQualityStream? =
        try {
            withTimeoutOrNull(1800L) {
                var verified: VerifiedHighQualityStream? = null
                httpClient
                    .prepareGet(candidate.url320) {
                        header(HttpHeaders.Range, "bytes=0-131071")
                    }.execute { res ->
                        if (res.status.value !in 200..206) return@execute
                        val contentType = res.headers[HttpHeaders.ContentType]?.lowercase().orEmpty()
                        if (!contentType.startsWith("audio/") && !contentType.startsWith("video/mp4") && !contentType.startsWith("application/octet-stream")) {
                            return@execute
                        }
                        val contentRange = res.headers[HttpHeaders.ContentRange].orEmpty()
                        val totalBytes =
                            contentRangeTotalRegex.find(contentRange)?.groupValues?.getOrNull(1)?.toLongOrNull()
                                ?: res.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                                ?: return@execute
                        if (totalBytes <= 0L) return@execute

                        val realBitrateBps = ((totalBytes * 8L) / candidate.durationSec.coerceAtLeast(1)).toInt()
                        if (realBitrateBps !in 240_000..450_000) {
                            Logger.w(TAG, "Rejecting unverified bitrate ${realBitrateBps / 1000} kbps for ${candidate.title}")
                            return@execute
                        }

                        val packet = res.bodyAsChannel().readRemaining(131_072L)
                        val sample = packet.readByteArray()
                        if (!isPlayableAudioHeader(sample)) {
                            Logger.w(TAG, "Rejecting non-audio payload for ${candidate.title} (${sample.size} bytes)")
                            return@execute
                        }
                        com.maxrave.domain.data.player.HeadChunkCache.put(candidate.url320, sample, totalBytes)

                        verified =
                            VerifiedHighQualityStream(
                                url = candidate.url320,
                                bitrateBps = realBitrateBps,
                                sampleRateHz = 44_100,
                                contentLength = totalBytes,
                                mimeType = "audio/mp4",
                                codecs = "mp4a.40.2",
                                sourceName = "JioSaavn 320k AAC",
                            )
                    }
                verified
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            null
        }

    internal fun hasVariantConflict(ytTitle: String, candidateTitle: String): Boolean {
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

    private fun cleanQueryPiece(raw: String): String =
        decodeHtmlEntities(raw)
            .replace(noiseParenRegex, " ")
            .replace(multiSpaceRegex, " ")
            .trim()

    private fun sharesArtistToken(a: String, b: String): Boolean {
        if (a.isBlank() || b.isBlank()) return false
        val tokensA = a.split(" ").filter { it.length >= 3 }.toSet()
        if (tokensA.isEmpty()) return false
        return b.split(" ").any { it.length >= 3 && it in tokensA }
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

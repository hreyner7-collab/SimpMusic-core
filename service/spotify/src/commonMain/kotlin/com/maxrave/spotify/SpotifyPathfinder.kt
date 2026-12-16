package com.maxrave.spotify

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

enum class PathfinderLibraryEntryKind {
    LIKED_SONGS,
    PLAYLIST,
    ALBUM,
}

data class PathfinderLibraryEntry(
    val kind: PathfinderLibraryEntryKind,
    val id: String,
    val uri: String,
    val title: String,
    val subtitle: String,
    val thumbnailUrl: String? = null,
    val trackCount: Int = 0,
)

data class PathfinderLibraryPage(
    val totalCount: Int,
    val rawItemCount: Int,
    val entries: List<PathfinderLibraryEntry>,
)

data class PathfinderTrackItem(
    val title: String,
    val artists: List<String>,
    val durationMs: Long,
    val thumbnailUrl: String? = null,
)

data class PathfinderTrackPage(
    val title: String,
    val thumbnailUrl: String?,
    val totalCount: Int,
    val rawItemCount: Int,
    val tracks: List<PathfinderTrackItem>,
)

/**
 * Spotify Web Player Pathfinder v2 (`https://api-partner.spotify.com/pathfinder/v2/query`)
 * query builder, dynamic persisted-query hash extractor, and defensive JSON parser.
 *
 * Unlike `api.spotify.com/v1/me/...` (which Spotify aggressively 429 rate-limits for Web Player
 * `sp_dc` tokens), Pathfinder v2 is the official API used by `open.spotify.com` itself and
 * supports flattened folders, Liked Songs, Playlists, and Saved Albums without REST 429 blocks.
 */
object SpotifyPathfinder {
    const val OP_LIBRARY_V3 = "libraryV3"
    const val OP_FETCH_LIBRARY_TRACKS = "fetchLibraryTracks"
    const val OP_FETCH_PLAYLIST = "fetchPlaylist"
    const val OP_GET_ALBUM = "getAlbum"

    val DEFAULT_HASHES: Map<String, String> =
        mapOf(
            OP_LIBRARY_V3 to "83c39c86ce0bd2f045ba068154ef1bf7a75483951fa1c7f1bf28a77b9540f38c",
            OP_FETCH_LIBRARY_TRACKS to "087278b20b743578a6262c2b0b4bcd20d879c503cc359a2285baf083ef944240",
            OP_FETCH_PLAYLIST to "9d10e82a075b6d371a5a8161fc8b1b802ca55971d52bb79d127a0251a432c57e",
            OP_GET_ALBUM to "0b6ce3511e1b02e4a40fa95440f992acbe85080eb308af9194322d708fc1914f",
        )

    private val json = Json { ignoreUnknownKeys = true }
    private val scriptUrlRegex = Regex("""https://open\.spotifycdn\.com/cdn/build/web-player/[^"'\s]+\.js""")
    private val hashEntryRegex = Regex(""""([A-Za-z0-9_]+)","query","([0-9a-f]{64})"""")

    fun extractWebPlayerScriptUrls(html: String): List<String> =
        scriptUrlRegex.findAll(html).map { it.value }.distinct().toList()

    fun extractPersistedQueryHashes(jsSource: String): Map<String, String> {
        val wanted = DEFAULT_HASHES.keys
        val found = mutableMapOf<String, String>()
        hashEntryRegex.findAll(jsSource).forEach { m ->
            val op = m.groupValues[1]
            val hash = m.groupValues[2]
            if (op in wanted) {
                found[op] = hash
            }
        }
        return found
    }

    fun buildQueryPayload(
        operationName: String,
        sha256Hash: String,
        variables: JsonObject,
    ): String =
        buildJsonObject {
            put("operationName", operationName)
            put("variables", variables)
            put(
                "extensions",
                buildJsonObject {
                    put(
                        "persistedQuery",
                        buildJsonObject {
                            put("version", 1)
                            put("sha256Hash", sha256Hash)
                        },
                    )
                },
            )
        }.toString()

    fun libraryV3Variables(
        limit: Int = 100,
        offset: Int = 0,
    ): JsonObject =
        buildJsonObject {
            put("filters", buildJsonArray {})
            put("order", kotlinx.serialization.json.JsonNull)
            put("textFilter", "")
            put(
                "features",
                buildJsonArray {
                    add(JsonPrimitive("LIKED_SONGS"))
                    add(JsonPrimitive("YOUR_EPISODES_V2"))
                    add(JsonPrimitive("PRERELEASES"))
                    add(JsonPrimitive("EVENTS"))
                },
            )
            put("limit", limit)
            put("offset", offset)
            put("flatten", true)
            put("expandedFolders", buildJsonArray {})
            put("folderUri", kotlinx.serialization.json.JsonNull)
            put("includeFoldersWhenFlattening", false)
        }

    fun libraryTracksVariables(
        limit: Int = 100,
        offset: Int = 0,
    ): JsonObject =
        buildJsonObject {
            put("offset", offset)
            put("limit", limit)
        }

    fun fetchPlaylistVariables(
        playlistId: String,
        limit: Int = 100,
        offset: Int = 0,
    ): JsonObject =
        buildJsonObject {
            put("uri", "spotify:playlist:$playlistId")
            put("offset", offset)
            put("limit", limit)
            put("enableWatchFeedEntrypoint", false)
        }

    fun getAlbumVariables(
        albumId: String,
        limit: Int = 100,
        offset: Int = 0,
    ): JsonObject =
        buildJsonObject {
            put("uri", "spotify:album:$albumId")
            put("locale", "")
            put("offset", offset)
            put("limit", limit)
        }

    fun isPersistedQueryNotFound(rawJson: String): Boolean {
        if (!rawJson.contains("PersistedQueryNotFound", ignoreCase = true)) return false
        return runCatching {
            val root = json.parseToJsonElement(rawJson).jsonObject
            root["errors"]?.jsonArray?.any { err ->
                err.jsonObject["message"]?.jsonPrimitive?.contentOrNull
                    ?.contains("PersistedQueryNotFound", ignoreCase = true) == true
            } == true
        }.getOrDefault(false)
    }

    fun parseLibraryV3Page(rawJson: String): PathfinderLibraryPage {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val lib = root.obj("data")?.obj("me")?.obj("libraryV3")
            ?: throw IllegalStateException("Missing data.me.libraryV3 in Pathfinder response")
        val totalCount = lib.int("totalCount") ?: 0
        val rawItems = lib.arr("items")
        val entries = mutableListOf<PathfinderLibraryEntry>()

        for (elem in rawItems) {
            val inner = elem.asObj()?.obj("item") ?: continue
            val data = inner.obj("data") ?: continue
            val typename = data.str("__typename").orEmpty()
            val uri = data.str("uri") ?: inner.str("_uri").orEmpty()

            when {
                typename == "PseudoPlaylist" || uri.contains(":collection") -> {
                    val count =
                        data.int("count")
                            ?: data.obj("count")?.int("totalCount")
                            ?: 0
                    val thumb =
                        data.obj("image")?.arr("sources")?.firstOrNull()?.asObj()?.str("url")
                            ?: extractFirstImageUrl(data.obj("images"))
                    entries.add(
                        PathfinderLibraryEntry(
                            kind = PathfinderLibraryEntryKind.LIKED_SONGS,
                            id = "liked_songs",
                            uri = uri.ifBlank { "spotify:collection:tracks" },
                            title = data.str("name").orEmpty().ifBlank { "Liked Songs" },
                            subtitle = "Spotify Liked Songs",
                            thumbnailUrl = thumb,
                            trackCount = count,
                        ),
                    )
                }

                typename == "Playlist" -> {
                    val id = uri.substringAfterLast(':').trim()
                    if (id.isNotBlank()) {
                        val owner =
                            data.obj("ownerV2")?.obj("data")?.str("name").orEmpty()
                                .ifBlank { "Spotify Playlist" }
                        val thumb = extractFirstImageUrl(data.obj("images"))
                        val count = data.obj("content")?.int("totalCount") ?: 0
                        entries.add(
                            PathfinderLibraryEntry(
                                kind = PathfinderLibraryEntryKind.PLAYLIST,
                                id = id,
                                uri = uri,
                                title = data.str("name").orEmpty().ifBlank { "Spotify Playlist" },
                                subtitle = owner,
                                thumbnailUrl = thumb,
                                trackCount = count,
                            ),
                        )
                    }
                }

                typename == "Album" -> {
                    val id = uri.substringAfterLast(':').trim()
                    if (id.isNotBlank()) {
                        val artists = extractArtists(data.obj("artists"))
                        val thumb =
                            data.obj("coverArt")?.arr("sources")?.firstOrNull()?.asObj()?.str("url")
                        val count =
                            data.obj("tracksV2")?.int("totalCount")
                                ?: data.obj("tracks")?.int("totalCount")
                                ?: 0
                        entries.add(
                            PathfinderLibraryEntry(
                                kind = PathfinderLibraryEntryKind.ALBUM,
                                id = id,
                                uri = uri,
                                title = data.str("name").orEmpty().ifBlank { "Spotify Album" },
                                subtitle = artists.joinToString(", ").ifBlank { "Spotify Album" },
                                thumbnailUrl = thumb,
                                trackCount = count,
                            ),
                        )
                    }
                }
            }
        }
        return PathfinderLibraryPage(
            totalCount = totalCount,
            rawItemCount = rawItems.size,
            entries = entries,
        )
    }

    fun parseLibraryTracksPage(rawJson: String): PathfinderTrackPage {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val tracksBlock = root.obj("data")?.obj("me")?.obj("library")?.obj("tracks")
            ?: throw IllegalStateException("Missing data.me.library.tracks in Pathfinder response")
        val totalCount = tracksBlock.int("totalCount") ?: 0
        val rawItems = tracksBlock.arr("items")
        val tracks = mutableListOf<PathfinderTrackItem>()
        var firstThumb: String? = null

        for (elem in rawItems) {
            val trackWrapper = elem.asObj()?.obj("track") ?: continue
            val data = trackWrapper.obj("data") ?: continue
            val parsed = parseTrackData(data) ?: continue
            if (firstThumb == null && !parsed.thumbnailUrl.isNullOrBlank()) {
                firstThumb = parsed.thumbnailUrl
            }
            tracks.add(parsed)
        }
        return PathfinderTrackPage(
            title = "Liked Songs",
            thumbnailUrl = firstThumb,
            totalCount = totalCount,
            rawItemCount = rawItems.size,
            tracks = tracks,
        )
    }

    fun parsePlaylistPage(
        rawJson: String,
        fallbackTitle: String = "Spotify Playlist",
    ): PathfinderTrackPage {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val pv2 = root.obj("data")?.obj("playlistV2")
            ?: throw IllegalStateException("Missing data.playlistV2 in Pathfinder response")
        val title = pv2.str("name").orEmpty().ifBlank { fallbackTitle }
        var thumb = extractFirstImageUrl(pv2.obj("images"))
        val content = pv2.obj("content")
        val totalCount = content?.int("totalCount") ?: 0
        val rawItems = content?.arr("items") ?: emptyList()
        val tracks = mutableListOf<PathfinderTrackItem>()

        for (elem in rawItems) {
            val itemObj = elem.asObj() ?: continue
            val data = itemObj.obj("itemV2")?.obj("data") ?: continue
            val parsed = parseTrackData(data) ?: continue
            if (thumb.isNullOrBlank() && !parsed.thumbnailUrl.isNullOrBlank()) {
                thumb = parsed.thumbnailUrl
            }
            tracks.add(parsed)
        }
        return PathfinderTrackPage(
            title = title,
            thumbnailUrl = thumb,
            totalCount = totalCount,
            rawItemCount = rawItems.size,
            tracks = tracks,
        )
    }

    fun parseAlbumPage(
        rawJson: String,
        fallbackTitle: String = "Spotify Album",
    ): PathfinderTrackPage {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val album = root.obj("data")?.obj("albumUnion")
            ?: throw IllegalStateException("Missing data.albumUnion in Pathfinder response")
        val title = album.str("name").orEmpty().ifBlank { fallbackTitle }
        val thumb = album.obj("coverArt")?.arr("sources")?.firstOrNull()?.asObj()?.str("url")
        val albumArtists = extractArtists(album.obj("artists"))
        val tracksV2 = album.obj("tracksV2")
        val totalCount = tracksV2?.int("totalCount") ?: 0
        val rawItems = tracksV2?.arr("items") ?: emptyList()
        val tracks = mutableListOf<PathfinderTrackItem>()

        for (elem in rawItems) {
            val td = elem.asObj()?.obj("track") ?: continue
            val parsed = parseTrackData(td, fallbackArtists = albumArtists, fallbackThumb = thumb) ?: continue
            tracks.add(parsed)
        }
        return PathfinderTrackPage(
            title = title,
            thumbnailUrl = thumb,
            totalCount = totalCount,
            rawItemCount = rawItems.size,
            tracks = tracks,
        )
    }

    private fun parseTrackData(
        data: JsonObject,
        fallbackArtists: List<String> = emptyList(),
        fallbackThumb: String? = null,
    ): PathfinderTrackItem? {
        val typename = data.str("__typename").orEmpty()
        if (typename == "LocalTrack" || typename == "NotFound" || typename == "RestrictedContent") {
            return null
        }
        val uri = data.str("uri").orEmpty()
        if (uri.startsWith("spotify:local:")) return null
        val name = data.str("name").orEmpty().trim()
        if (name.isBlank()) return null

        val artists =
            extractArtists(data.obj("artists"))
                .ifEmpty { extractArtists(data.obj("albumOfTrack")?.obj("artists")) }
                .ifEmpty { fallbackArtists }
        val durationMs =
            data.obj("trackDuration")?.long("totalMilliseconds")
                ?: data.obj("duration")?.long("totalMilliseconds")
                ?: 0L
        val thumb =
            data.obj("albumOfTrack")?.obj("coverArt")?.arr("sources")?.firstOrNull()?.asObj()?.str("url")
                ?: fallbackThumb

        return PathfinderTrackItem(
            title = name,
            artists = artists,
            durationMs = durationMs,
            thumbnailUrl = thumb,
        )
    }

    private fun extractArtists(artistsObj: JsonObject?): List<String> {
        if (artistsObj == null) return emptyList()
        return artistsObj.arr("items").mapNotNull { item ->
            val obj = item.asObj() ?: return@mapNotNull null
            obj.obj("profile")?.str("name")?.takeIf { it.isNotBlank() }
                ?: obj.str("name")?.takeIf { it.isNotBlank() }
        }
    }

    private fun extractFirstImageUrl(imagesObj: JsonObject?): String? {
        if (imagesObj == null) return null
        imagesObj.arr("items").forEach { item ->
            val url = item.asObj()?.arr("sources")?.firstOrNull()?.asObj()?.str("url")
            if (!url.isNullOrBlank()) return url
        }
        return imagesObj.arr("sources").firstOrNull()?.asObj()?.str("url")
    }

    private fun JsonElement?.asObj(): JsonObject? = this as? JsonObject

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonObject.arr(key: String): List<JsonElement> = (this[key] as? JsonArray)?.toList().orEmpty()

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
}

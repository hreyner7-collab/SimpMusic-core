package com.maxrave.domain.data.model.home

import com.maxrave.domain.data.model.browse.album.Track
import com.maxrave.domain.data.model.browse.playlist.Author
import com.maxrave.domain.data.model.browse.playlist.PlaylistBrowse
import com.maxrave.domain.data.model.searchResult.songs.Album
import com.maxrave.domain.data.model.searchResult.songs.Artist
import com.maxrave.domain.data.model.searchResult.songs.Thumbnail
import com.maxrave.domain.data.model.streams.YouTubeWatchEndpoint
import com.maxrave.domain.data.type.PlaylistType
import kotlinx.serialization.Serializable

@Serializable
enum class MixSource {
    YOUTUBE,
    SPOTIFY,
    BOTH,
}

/**
 * A single track signal collected from YouTube history, Spotify listening/library, or related-radio expansion.
 */
@Serializable
data class CombinedMixSeed(
    val videoId: String? = null,
    val spotifyId: String? = null,
    val title: String,
    val artists: List<String>,
    val albumName: String? = null,
    val thumbnailUrl: String? = null,
    val durationSeconds: Int = 0,
    val source: MixSource,
    val weight: Double = 1.0,
    val isLiked: Boolean = false,
    val isDiscovery: Boolean = false,
)

@Serializable
data class CombinedMixTrack(
    val videoId: String,
    val title: String,
    val artists: List<String>,
    val albumName: String? = null,
    val thumbnailUrl: String? = null,
    val durationSeconds: Int = 0,
    val source: MixSource = MixSource.YOUTUBE,
    val isDiscovery: Boolean = false,
) {
    fun toTrack(): Track =
        Track(
            album = albumName?.takeIf { it.isNotBlank() }?.let { Album(id = "", name = it) },
            artists = artists.map { Artist(id = "", name = it) },
            duration = formatDuration(durationSeconds),
            durationSeconds = durationSeconds,
            isAvailable = true,
            isExplicit = false,
            likeStatus = "INDIFFERENT",
            thumbnails =
                thumbnailUrl
                    ?.takeIf { it.isNotBlank() }
                    ?.let { listOf(Thumbnail(height = 544, width = 544, url = it)) }
                    ?: emptyList(),
            title = title,
            videoId = videoId,
            videoType = "MUSIC_VIDEO_TYPE_ATV",
            category = null,
            feedbackTokens = null,
            resultType = null,
            year = null,
        )

    private fun formatDuration(seconds: Int): String {
        if (seconds <= 0) return ""
        val mins = seconds / 60
        val secs = seconds % 60
        return "$mins:${secs.toString().padStart(2, '0')}"
    }
}

@Serializable
data class CombinedMix(
    val id: String,
    val title: String,
    val subtitle: String,
    val description: String,
    val thumbnails: List<String>,
    val source: MixSource,
    val youtubeCount: Int,
    val spotifyCount: Int,
    val tracks: List<CombinedMixTrack>,
    val seedArtists: List<String>,
    val updatedAtMs: Long,
) : PlaylistType {
    override fun playlistType(): PlaylistType.Type = PlaylistType.Type.YOUTUBE_PLAYLIST

    fun toHomeContent(): Content =
        Content(
            album = null,
            artists = null,
            description = subtitle,
            isExplicit = false,
            playlistId = id,
            browseId = null,
            thumbnails =
                thumbnails
                    .filter { it.isNotBlank() }
                    .map { Thumbnail(height = 544, width = 544, url = it) },
            title = title,
            videoId = null,
            views = null,
            playEndpoint = YouTubeWatchEndpoint(playlistId = id),
        )

    fun toPlaylistBrowse(year: String): PlaylistBrowse {
        val mappedTracks =
            tracks
                .filter { CombinedMixBuilder.isPlayableVideoId(it.videoId) }
                .map { it.toTrack() }
        val totalSeconds = mappedTracks.sumOf { (it.durationSeconds ?: 0).coerceAtLeast(0) }
        val mins = totalSeconds / 60
        val durationText =
            if (mins >= 60) {
                "${mins / 60} hr ${mins % 60} min"
            } else if (mins > 0) {
                "$mins min"
            } else {
                ""
            }
        val mappedThumbs =
            thumbnails
                .filter { it.isNotBlank() }
                .map { Thumbnail(height = 544, width = 544, url = it) }
        return PlaylistBrowse(
            author = Author(id = "", name = subtitle.ifBlank { "Spotify & YouTube" }),
            description = description,
            duration = durationText,
            durationSeconds = totalSeconds,
            id = id,
            privacy = "PUBLIC",
            thumbnails =
                if (mappedThumbs.isNotEmpty()) {
                    mappedThumbs
                } else {
                    mappedTracks.firstOrNull()?.thumbnails.orEmpty()
                },
            title = title,
            trackCount = mappedTracks.size,
            tracks = mappedTracks,
            year = year,
        )
    }
}

/**
 * Pure, deterministic clustering & ranking engine that builds YouTube-style personalized mixes
 * combining YouTube listening history, Spotify listening/library data, and related radio tracks.
 */
object CombinedMixBuilder {
    private val NOISE_ARTIST_SUFFIXES =
        listOf(
            " - topic",
            " topic",
            " vevo",
            " official",
            " music",
            " channel",
        )
    private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")

    fun normalizeArtistKey(raw: String): String {
        var s = raw.trim().lowercase()
        for (suffix in NOISE_ARTIST_SUFFIXES) {
            if (s.endsWith(suffix)) {
                s = s.removeSuffix(suffix).trim()
            }
        }
        return s.replace(NON_ALNUM_REGEX, " ").trim()
    }

    fun normalizeTrackKey(
        title: String,
        artists: List<String>,
    ): String {
        val t = title.lowercase().replace(NON_ALNUM_REGEX, " ").trim()
        val a = artists.firstOrNull()?.let(::normalizeArtistKey).orEmpty()
        return "$t|$a"
    }

    private data class ArtistStats(
        val key: String,
        var displayName: String,
        var youtubeWeight: Double = 0.0,
        var spotifyWeight: Double = 0.0,
        val relatedKeys: MutableMap<String, Double> = mutableMapOf(),
        val tracks: MutableList<CombinedMixSeed> = mutableListOf(),
    ) {
        val totalWeight: Double
            get() {
                val base = youtubeWeight + spotifyWeight
                // Artists present on both platforms get a 1.35x affinity boost.
                return if (youtubeWeight > 0.0 && spotifyWeight > 0.0) base * 1.35 else base
            }

        val source: MixSource
            get() =
                when {
                    youtubeWeight > 0.0 && spotifyWeight > 0.0 -> MixSource.BOTH
                    spotifyWeight > 0.0 -> MixSource.SPOTIFY
                    else -> MixSource.YOUTUBE
                }
    }

    fun isPlayableVideoId(id: String?): Boolean {
        val trimmed = id?.trim() ?: return false
        if (trimmed.length < 5) return false
        if (trimmed.startsWith("local:", ignoreCase = true) || trimmed.startsWith("spotify:", ignoreCase = true)) return false
        return trimmed.none { it.isWhitespace() }
    }

    fun buildMixes(
        seeds: List<CombinedMixSeed>,
        relatedBySeedVideoId: Map<String, List<CombinedMixSeed>> = emptyMap(),
        nowMs: Long,
        maxTracksPerMix: Int = 25,
    ): List<CombinedMix> {
        val playableSeeds = mergeSeeds(seeds.filter { isPlayableVideoId(it.videoId) && it.title.isNotBlank() })
        if (playableSeeds.isEmpty()) return emptyList()

        // 1. Build artist affinity graph across YouTube & Spotify.
        val artistStats = mutableMapOf<String, ArtistStats>()
        for (seed in playableSeeds) {
            val cleanArtists =
                seed.artists
                    .mapNotNull { name ->
                        val key = normalizeArtistKey(name)
                        if (key.isBlank() || key == "unknown" || key == "various artists") null else key to name.trim()
                    }.distinctBy { it.first }
            val effectiveWeight = seed.weight.coerceAtLeast(0.1) * if (seed.isLiked) 1.25 else 1.0
            for ((key, display) in cleanArtists) {
                val stat = artistStats.getOrPut(key) { ArtistStats(key = key, displayName = display) }
                when (seed.source) {
                    MixSource.YOUTUBE -> stat.youtubeWeight += effectiveWeight
                    MixSource.SPOTIFY -> stat.spotifyWeight += effectiveWeight
                    MixSource.BOTH -> {
                        stat.youtubeWeight += effectiveWeight * 0.6
                        stat.spotifyWeight += effectiveWeight * 0.6
                    }
                }
                stat.tracks.add(seed)
            }
            // Co-occurrence edges between artists sharing a track.
            for (i in cleanArtists.indices) {
                for (j in cleanArtists.indices) {
                    if (i == j) continue
                    val from = artistStats[cleanArtists[i].first] ?: continue
                    val toKey = cleanArtists[j].first
                    from.relatedKeys[toKey] = (from.relatedKeys[toKey] ?: 0.0) + effectiveWeight
                }
            }
        }

        // Cross-link artists that share related radio neighbors so YT & Spotify artists cluster together.
        for ((seedVideoId, relatedList) in relatedBySeedVideoId) {
            val seedTrack = playableSeeds.firstOrNull { it.videoId == seedVideoId } ?: continue
            val seedArtistKeys = seedTrack.artists.map(::normalizeArtistKey).filter { it.isNotBlank() }.distinct()
            val relArtistKeys =
                relatedList
                    .flatMap { it.artists }
                    .map(::normalizeArtistKey)
                    .filter { it.isNotBlank() }
                    .distinct()
            for (sa in seedArtistKeys) {
                val stat = artistStats[sa] ?: continue
                for (ra in relArtistKeys) {
                    if (ra == sa) continue
                    stat.relatedKeys[ra] = (stat.relatedKeys[ra] ?: 0.0) + 0.8
                    artistStats[ra]?.let { other ->
                        other.relatedKeys[sa] = (other.relatedKeys[sa] ?: 0.0) + 0.8
                    }
                }
            }
        }

        val mixes = mutableListOf<CombinedMix>()

        // 2. Supermix — top blended YouTube + Spotify tracks + related expansion.
        val supermixCandidates =
            interleaveBySource(
                playableSeeds.sortedByDescending { trackScore(it, artistStats) },
            )
        val supermixRelated =
            relatedBySeedVideoId.values
                .flatten()
                .filter { !it.videoId.isNullOrBlank() }
        val supermixTracks =
            assembleMixTracks(
                core = supermixCandidates,
                related = supermixRelated,
                maxCount = maxTracksPerMix,
            )
        if (supermixTracks.isNotEmpty()) {
            mixes.add(
                makeMix(
                    id = "combined_supermix",
                    title = "Your Supermix",
                    description = "Blended from your YouTube & Spotify listening plus related picks",
                    tracks = supermixTracks,
                    updatedAtMs = nowMs,
                ),
            )
        }

        // 3. My Mix 1..4 — distinct artist clusters anchored on highest-affinity artists.
        val usedAnchorKeys = mutableSetOf<String>()
        val rankedArtists =
            artistStats.values
                .filter { it.tracks.isNotEmpty() }
                .sortedByDescending { it.totalWeight }

        var mixNumber = 1
        for (anchor in rankedArtists) {
            if (mixNumber > 4) break
            if (anchor.key in usedAnchorKeys) continue

            // Expand cluster with top co-occurring/related artists (bridges YT and Spotify!).
            val clusterKeys = mutableSetOf(anchor.key)
            val neighbors =
                anchor.relatedKeys.entries
                    .sortedByDescending { (k, w) -> w * (if (artistStats[k]?.source == MixSource.BOTH) 1.3 else 1.0) }
                    .map { it.key }
                    .filter { it !in usedAnchorKeys && artistStats.containsKey(it) }
                    .take(4)
            clusterKeys.addAll(neighbors)

            val clusterSeeds =
                playableSeeds
                    .filter { seed -> seed.artists.any { normalizeArtistKey(it) in clusterKeys } }
                    .sortedByDescending { trackScore(it, artistStats) }

            val clusterRelated =
                clusterSeeds
                    .mapNotNull { it.videoId?.let { id -> relatedBySeedVideoId[id] } }
                    .flatten()
                    .filter { !it.videoId.isNullOrBlank() }

            val tracks =
                assembleMixTracks(
                    core = interleaveBySource(clusterSeeds),
                    related = clusterRelated,
                    maxCount = maxTracksPerMix,
                )
            if (tracks.size < 2) continue

            usedAnchorKeys.add(anchor.key)
            usedAnchorKeys.addAll(neighbors.take(2))
            mixes.add(
                makeMix(
                    id = "combined_mix_$mixNumber",
                    title = "My Mix $mixNumber",
                    description = "Featuring ${anchor.displayName} and related artists from YouTube & Spotify",
                    tracks = tracks,
                    updatedAtMs = nowMs,
                ),
            )
            mixNumber++
        }

        // 4. Discovery Mix — prioritize related tracks not yet in heavy rotation.
        val knownVideoIds = playableSeeds.mapNotNull { it.videoId }.toSet()
        val discoveryRelated =
            relatedBySeedVideoId.values
                .flatten()
                .filter { !it.videoId.isNullOrBlank() && it.videoId !in knownVideoIds }
                .distinctBy { it.videoId }
                .map { it.copy(isDiscovery = true) }
        if (discoveryRelated.isNotEmpty()) {
            val discoveryTracks =
                assembleMixTracks(
                    core = discoveryRelated,
                    related = playableSeeds.shuffled(),
                    maxCount = maxTracksPerMix,
                )
            if (discoveryTracks.isNotEmpty()) {
                mixes.add(
                    makeMix(
                        id = "combined_discovery",
                        title = "Discover Mix",
                        description = "Fresh related tracks inspired by your YouTube & Spotify taste",
                        tracks = discoveryTracks,
                        updatedAtMs = nowMs,
                    ),
                )
            }
        }

        return mixes
    }

    private fun mergeSeeds(seeds: List<CombinedMixSeed>): List<CombinedMixSeed> {
        val byVideoId = linkedMapOf<String, CombinedMixSeed>()
        val byTrackKey = mutableMapOf<String, String>()
        for (seed in seeds) {
            val vid = seed.videoId ?: continue
            val tKey = normalizeTrackKey(seed.title, seed.artists)
            val existingKey = if (byVideoId.containsKey(vid)) vid else byTrackKey[tKey]
            val existing = existingKey?.let { byVideoId[it] }
            if (existing == null) {
                byVideoId[vid] = seed
                if (tKey.isNotBlank()) byTrackKey[tKey] = vid
            } else {
                val mergedSource =
                    when {
                        existing.source == seed.source -> existing.source
                        else -> MixSource.BOTH
                    }
                byVideoId[existingKey] =
                    existing.copy(
                        spotifyId = existing.spotifyId ?: seed.spotifyId,
                        albumName = existing.albumName ?: seed.albumName,
                        thumbnailUrl = existing.thumbnailUrl ?: seed.thumbnailUrl,
                        durationSeconds = maxOf(existing.durationSeconds, seed.durationSeconds),
                        source = mergedSource,
                        weight = existing.weight + seed.weight,
                        isLiked = existing.isLiked || seed.isLiked,
                        isDiscovery = existing.isDiscovery && seed.isDiscovery,
                    )
            }
        }
        return byVideoId.values.toList()
    }

    private fun trackScore(
        seed: CombinedMixSeed,
        artistStats: Map<String, ArtistStats>,
    ): Double {
        val artistBoost =
            seed.artists
                .mapNotNull { artistStats[normalizeArtistKey(it)]?.totalWeight }
                .maxOrNull() ?: 1.0
        val crossPlatformBonus = if (seed.source == MixSource.BOTH) 2.2 else 1.0
        val likedBonus = if (seed.isLiked) 1.35 else 1.0
        return (seed.weight + artistBoost * 0.25) * crossPlatformBonus * likedBonus
    }

    private fun interleaveBySource(sorted: List<CombinedMixSeed>): List<CombinedMixSeed> {
        val both = sorted.filter { it.source == MixSource.BOTH }.toMutableList()
        val yt = sorted.filter { it.source == MixSource.YOUTUBE }.toMutableList()
        val sp = sorted.filter { it.source == MixSource.SPOTIFY }.toMutableList()
        val out = mutableListOf<CombinedMixSeed>()
        while (both.isNotEmpty() || yt.isNotEmpty() || sp.isNotEmpty()) {
            both.removeFirstOrNull()?.let(out::add)
            yt.removeFirstOrNull()?.let(out::add)
            sp.removeFirstOrNull()?.let(out::add)
        }
        return out
    }

    private fun assembleMixTracks(
        core: List<CombinedMixSeed>,
        related: List<CombinedMixSeed>,
        maxCount: Int,
    ): List<CombinedMixTrack> {
        val seenIds = mutableSetOf<String>()
        val result = mutableListOf<CombinedMixTrack>()
        val coreLimit = if (related.isNotEmpty()) (maxCount * 0.65).toInt().coerceAtLeast(1) else maxCount

        fun addSeed(seed: CombinedMixSeed) {
            val vid = seed.videoId?.takeIf(::isPlayableVideoId) ?: return
            if (result.size >= maxCount || !seenIds.add(vid)) return
            result.add(
                CombinedMixTrack(
                    videoId = vid,
                    title = seed.title,
                    artists = seed.artists,
                    albumName = seed.albumName,
                    thumbnailUrl = seed.thumbnailUrl,
                    durationSeconds = seed.durationSeconds,
                    source = seed.source,
                    isDiscovery = seed.isDiscovery,
                ),
            )
        }

        core.take(coreLimit).forEach(::addSeed)
        related.forEach(::addSeed)
        core.drop(coreLimit).forEach(::addSeed)
        return result
    }

    private fun makeMix(
        id: String,
        title: String,
        description: String,
        tracks: List<CombinedMixTrack>,
        updatedAtMs: Long,
    ): CombinedMix {
        val ytCount = tracks.count { it.source == MixSource.YOUTUBE || it.source == MixSource.BOTH }
        val spCount = tracks.count { it.source == MixSource.SPOTIFY || it.source == MixSource.BOTH }
        val source =
            when {
                ytCount > 0 && spCount > 0 -> MixSource.BOTH
                spCount > 0 -> MixSource.SPOTIFY
                else -> MixSource.YOUTUBE
            }
        val featuredArtists =
            tracks
                .flatMap { it.artists }
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinctBy(::normalizeArtistKey)
                .take(4)
        val subtitle =
            when {
                featuredArtists.isEmpty() -> description
                featuredArtists.size <= 3 -> featuredArtists.joinToString(", ")
                else -> "${featuredArtists.take(3).joinToString(", ")} and more"
            }
        val thumbnails =
            tracks
                .mapNotNull { it.thumbnailUrl?.takeIf { url -> url.isNotBlank() } }
                .distinct()
                .take(4)
        return CombinedMix(
            id = id,
            title = title,
            subtitle = subtitle,
            description = description,
            thumbnails = thumbnails,
            source = source,
            youtubeCount = ytCount,
            spotifyCount = spCount,
            tracks = tracks,
            seedArtists = featuredArtists,
            updatedAtMs = updatedAtMs,
        )
    }
}

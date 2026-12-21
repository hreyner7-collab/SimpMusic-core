package com.maxrave.domain.data.player

import com.maxrave.domain.data.model.browse.album.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Lock-free, KMP-safe in-memory registry mapping `videoId -> TrackHint(title, artists, durationSeconds)`.
 *
 * Populated synchronously whenever tracks enter a playlist, queue, or prewarm path so
 * `StreamRepositoryImpl` always knows a track's title/artist/duration immediately — even on
 * brand-new Discover Mix / Radio / Search tracks that are not yet stored in Room.
 */
object TrackMetadataRegistry {
    const val MAX_ENTRIES: Int = 512

    data class TrackHint(
        val title: String,
        val artists: String,
        val durationSeconds: Int?,
    )

    private val entries = MutableStateFlow<Map<String, TrackHint>>(emptyMap())

    fun get(videoId: String): TrackHint? = entries.value[videoId]

    fun put(
        videoId: String,
        title: String?,
        artists: String?,
        durationSeconds: Int? = null,
    ) {
        val cleanId = videoId.trim()
        val cleanTitle = title?.trim().orEmpty()
        if (cleanId.isEmpty() || cleanTitle.isEmpty()) return
        val cleanArtists = artists?.trim().orEmpty()
        val cleanDur = durationSeconds?.takeIf { it > 0 }
        entries.update { current ->
            val next = LinkedHashMap<String, TrackHint>(current.size + 1)
            next.putAll(current)
            val prev = next.remove(cleanId)
            next[cleanId] = merge(prev, TrackHint(cleanTitle, cleanArtists, cleanDur))
            trimToMax(next)
            next
        }
    }

    fun put(track: Track) {
        if (track.videoId.isBlank() || track.title.isBlank()) return
        put(
            videoId = track.videoId,
            title = track.title,
            artists = track.artists?.mapNotNull { it.name.takeIf(String::isNotBlank) }?.joinToString(", "),
            durationSeconds = effectiveDurationSeconds(track),
        )
    }

    fun putAll(tracks: List<Track>) {
        if (tracks.isEmpty()) return
        val valid = tracks.filter { it.videoId.isNotBlank() && it.title.isNotBlank() }
        if (valid.isEmpty()) return
        entries.update { current ->
            val next = LinkedHashMap<String, TrackHint>(current.size + valid.size)
            next.putAll(current)
            for (t in valid) {
                val id = t.videoId.trim()
                val prev = next.remove(id)
                val hint =
                    TrackHint(
                        title = t.title.trim(),
                        artists = t.artists?.mapNotNull { it.name.takeIf(String::isNotBlank) }?.joinToString(", ").orEmpty(),
                        durationSeconds = effectiveDurationSeconds(t),
                    )
                next[id] = merge(prev, hint)
            }
            trimToMax(next)
            next
        }
    }

    fun putFromMediaItem(mediaItem: GenericMediaItem) {
        val id = mediaItem.mediaId.trim()
        val title = mediaItem.metadata.title?.trim().orEmpty()
        if (id.isEmpty() || title.isEmpty()) return
        put(
            videoId = id,
            title = title,
            artists = mediaItem.metadata.artist,
            durationSeconds = null,
        )
    }

    fun clear() {
        entries.value = emptyMap()
    }

    internal fun parseDurationText(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val parts = raw.trim().split(':').mapNotNull { it.toIntOrNull() }
        return when (parts.size) {
            2 -> (parts[0] * 60 + parts[1]).takeIf { it > 0 }
            3 -> (parts[0] * 3600 + parts[1] * 60 + parts[2]).takeIf { it > 0 }
            else -> null
        }
    }

    private fun effectiveDurationSeconds(track: Track): Int? =
        track.durationSeconds?.takeIf { it > 0 } ?: parseDurationText(track.duration)

    private fun merge(
        prev: TrackHint?,
        incoming: TrackHint,
    ): TrackHint {
        if (prev == null) return incoming
        return TrackHint(
            title = incoming.title.ifBlank { prev.title },
            artists = incoming.artists.ifBlank { prev.artists },
            durationSeconds = incoming.durationSeconds ?: prev.durationSeconds,
        )
    }

    private fun trimToMax(map: LinkedHashMap<String, TrackHint>) {
        while (map.size > MAX_ENTRIES) {
            val oldestKey = map.entries.firstOrNull()?.key ?: break
            map.remove(oldestKey)
        }
    }
}

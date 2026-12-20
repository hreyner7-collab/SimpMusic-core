package com.maxrave.domain.data.model.home

import com.maxrave.domain.utils.isRadioPlaylistId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CombinedMixBuilderTest {
    @Test
    fun buildsSupermixClusterMixesAndDiscoveryMixCombiningBothPlatforms() {
        val seeds =
            listOf(
                CombinedMixSeed(
                    videoId = "yt_track_01",
                    title = "Midnight Drive",
                    artists = listOf("The Weeknd - Topic"),
                    source = MixSource.YOUTUBE,
                    weight = 3.0,
                    isLiked = true,
                ),
                CombinedMixSeed(
                    videoId = "sp_track_01",
                    spotifyId = "spotify:track:1",
                    title = "Blinding Lights",
                    artists = listOf("The Weeknd"),
                    source = MixSource.SPOTIFY,
                    weight = 3.2,
                    isLiked = true,
                ),
                CombinedMixSeed(
                    videoId = "yt_track_02",
                    title = "Starboy",
                    artists = listOf("The Weeknd", "Daft Punk"),
                    source = MixSource.YOUTUBE,
                    weight = 2.4,
                ),
                CombinedMixSeed(
                    videoId = "sp_track_02",
                    spotifyId = "spotify:track:2",
                    title = "Instant Crush",
                    artists = listOf("Daft Punk"),
                    source = MixSource.SPOTIFY,
                    weight = 2.5,
                ),
                CombinedMixSeed(
                    videoId = "yt_track_03",
                    title = "Electric Feel",
                    artists = listOf("MGMT"),
                    source = MixSource.YOUTUBE,
                    weight = 2.1,
                ),
                CombinedMixSeed(
                    videoId = "sp_track_03",
                    spotifyId = "spotify:track:3",
                    title = "Little Dark Age",
                    artists = listOf("MGMT"),
                    source = MixSource.SPOTIFY,
                    weight = 2.0,
                ),
            )

        val related =
            mapOf(
                "yt_track_01" to
                    listOf(
                        CombinedMixSeed(
                            videoId = "rel_track_1",
                            title = "After Hours",
                            artists = listOf("The Weeknd"),
                            source = MixSource.YOUTUBE,
                            weight = 0.9,
                            isDiscovery = true,
                        ),
                        CombinedMixSeed(
                            videoId = "rel_track_2",
                            title = "Nightcall",
                            artists = listOf("Kavinsky"),
                            source = MixSource.SPOTIFY,
                            weight = 0.9,
                            isDiscovery = true,
                        ),
                    ),
            )

        val mixes = CombinedMixBuilder.buildMixes(seeds, related, nowMs = 1_700_000_000_000L)
        assertTrue(mixes.isNotEmpty(), "Expected generated mixes")

        val supermix = mixes.first()
        assertEquals("combined_supermix", supermix.id)
        assertEquals(MixSource.BOTH, supermix.source)
        assertTrue(supermix.youtubeCount > 0)
        assertTrue(supermix.spotifyCount > 0)
        assertTrue(supermix.subtitle.contains("The Weeknd"))

        val discovery = mixes.firstOrNull { it.id == "combined_discovery" }
        assertTrue(discovery != null, "Expected discovery mix when related tracks exist")
        assertTrue(discovery.tracks.any { it.videoId == "rel_track_2" && it.isDiscovery })
    }

    @Test
    fun deduplicatesMatchingTrackAcrossYoutubeAndSpotifyAsBothSource() {
        val seeds =
            listOf(
                CombinedMixSeed(
                    videoId = "vid_same",
                    title = "Blinding Lights",
                    artists = listOf("The Weeknd - Topic"),
                    source = MixSource.YOUTUBE,
                    weight = 2.0,
                ),
                CombinedMixSeed(
                    videoId = "vid_same",
                    spotifyId = "sp_same",
                    title = "Blinding Lights",
                    artists = listOf("The Weeknd"),
                    source = MixSource.SPOTIFY,
                    weight = 2.5,
                    isLiked = true,
                ),
            )

        val mixes = CombinedMixBuilder.buildMixes(seeds, nowMs = 1_000L)
        val supermix = mixes.first()
        assertEquals(1, supermix.tracks.size)
        assertEquals(MixSource.BOTH, supermix.tracks.first().source)
        assertEquals(MixSource.BOTH, supermix.source)
    }

    @Test
    fun normalizesTopicAndVevoArtistNames() {
        assertEquals("daft punk", CombinedMixBuilder.normalizeArtistKey("Daft Punk - Topic"))
        assertEquals("taylor swift", CombinedMixBuilder.normalizeArtistKey("Taylor Swift VEVO"))
        assertEquals("the weeknd", CombinedMixBuilder.normalizeArtistKey("The Weeknd Official"))
    }

    @Test
    fun rejectsUnplayableVideoIdsSoEveryMixTrackIsPlayable() {
        val seeds =
            listOf(
                CombinedMixSeed(
                    videoId = "local:abc123",
                    title = "Bad Local",
                    artists = listOf("Artist A"),
                    source = MixSource.SPOTIFY,
                ),
                CombinedMixSeed(
                    videoId = "spotify:track:123456",
                    title = "Bad Spotify",
                    artists = listOf("Artist A"),
                    source = MixSource.SPOTIFY,
                ),
                CombinedMixSeed(
                    videoId = "bad id with space",
                    title = "Bad Space",
                    artists = listOf("Artist A"),
                    source = MixSource.YOUTUBE,
                ),
                CombinedMixSeed(
                    videoId = "abc",
                    title = "Too Short",
                    artists = listOf("Artist A"),
                    source = MixSource.YOUTUBE,
                ),
                CombinedMixSeed(
                    videoId = "dQw4w9WgXcQ",
                    title = "Playable Song",
                    artists = listOf("Rick Astley"),
                    source = MixSource.YOUTUBE,
                    weight = 2.0,
                ),
            )

        val mixes = CombinedMixBuilder.buildMixes(seeds, nowMs = 5_000L)
        assertEquals(1, mixes.size)
        assertTrue(mixes.all { mix -> mix.tracks.isNotEmpty() && mix.tracks.all { CombinedMixBuilder.isPlayableVideoId(it.videoId) } })
        assertEquals(listOf("dQw4w9WgXcQ"), mixes.first().tracks.map { it.videoId })
    }

    @Test
    fun mapsCombinedMixToNativeHomeContentAndPlaylistBrowse() {
        val mix =
            CombinedMix(
                id = "combined_supermix",
                title = "My Supermix",
                subtitle = "The Weeknd, Daft Punk & more",
                description = "Blended from YouTube & Spotify",
                thumbnails = listOf("https://img/1.jpg", "https://img/2.jpg", "https://img/3.jpg", "https://img/4.jpg"),
                source = MixSource.BOTH,
                youtubeCount = 2,
                spotifyCount = 2,
                tracks =
                    listOf(
                        CombinedMixTrack(
                            videoId = "dQw4w9WgXcQ",
                            title = "Never Gonna Give You Up",
                            artists = listOf("Rick Astley"),
                            durationSeconds = 213,
                            thumbnailUrl = "https://img/1.jpg",
                        ),
                        CombinedMixTrack(
                            videoId = "4NRXx6U8ABQ",
                            title = "Blinding Lights",
                            artists = listOf("The Weeknd"),
                            durationSeconds = 200,
                            thumbnailUrl = "https://img/2.jpg",
                        ),
                    ),
                seedArtists = listOf("The Weeknd", "Daft Punk"),
                updatedAtMs = 1_700_000_000_000L,
            )

        val homeContent = mix.toHomeContent()
        assertEquals("combined_supermix", homeContent.playlistId)
        assertEquals("combined_supermix", homeContent.playEndpoint?.playlistId)
        assertEquals(4, homeContent.thumbnails.size)

        val browse = mix.toPlaylistBrowse("2026")
        assertEquals("combined_supermix", browse.id)
        assertEquals("My Supermix", browse.title)
        assertEquals("The Weeknd, Daft Punk & more", browse.author.name)
        assertEquals(2, browse.trackCount)
        assertEquals(2, browse.tracks.size)
        assertEquals("6 min", browse.duration)
        assertTrue("RDMM".isRadioPlaylistId())
        assertTrue("RDAMPLPL123".isRadioPlaylistId())
    }
}

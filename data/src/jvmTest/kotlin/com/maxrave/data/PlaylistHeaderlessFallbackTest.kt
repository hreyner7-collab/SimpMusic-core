package com.maxrave.data

import com.maxrave.data.parser.parsePlaylistData
import com.maxrave.kotlinytmusicscraper.models.MusicResponsiveListItemRenderer
import com.maxrave.kotlinytmusicscraper.models.MusicShelfRenderer
import com.maxrave.kotlinytmusicscraper.models.NavigationEndpoint
import com.maxrave.kotlinytmusicscraper.models.Run
import com.maxrave.kotlinytmusicscraper.models.Runs
import com.maxrave.kotlinytmusicscraper.models.WatchEndpoint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class PlaylistHeaderlessFallbackTest {
    @Test
    fun parsesPlaylistTracksEvenWhenBrowseHeaderIsAbsent() {
        val row =
            MusicShelfRenderer.Content(
                musicResponsiveListItemRenderer =
                    MusicResponsiveListItemRenderer(
                        badges = null,
                        fixedColumns = emptyList(),
                        flexColumns =
                            listOf(
                                MusicResponsiveListItemRenderer.FlexColumn(
                                    musicResponsiveListItemFlexColumnRenderer =
                                        MusicResponsiveListItemRenderer.FlexColumn.MusicResponsiveListItemFlexColumnRenderer(
                                            text =
                                                Runs(
                                                    runs =
                                                        listOf(
                                                            Run(
                                                                text = "Test Playlist Song",
                                                                navigationEndpoint =
                                                                    NavigationEndpoint(
                                                                        watchEndpoint = WatchEndpoint(videoId = "dQw4w9WgXcQ"),
                                                                    ),
                                                            ),
                                                        ),
                                                ),
                                        ),
                                ),
                            ),
                        thumbnail = null,
                        menu = null,
                        playlistItemData = MusicResponsiveListItemRenderer.PlaylistItemData(playlistSetVideoId = null, videoId = "dQw4w9WgXcQ"),
                        overlay = null,
                        navigationEndpoint = null,
                    ),
                musicMultiRowListItemRenderer = null,
                continuationItemRenderer = null,
            )

        val parsed = parsePlaylistData(header = null, listContent = listOf(row), playlistId = "PL_test_123", viewString = "views")
        assertNotNull(parsed)
        assertEquals(1, parsed.tracks.size)
        assertEquals("dQw4w9WgXcQ", parsed.tracks.first().videoId)
        assertEquals("Test Playlist Song", parsed.tracks.first().title)
    }
}

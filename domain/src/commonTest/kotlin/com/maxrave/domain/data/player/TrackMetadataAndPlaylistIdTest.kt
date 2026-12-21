package com.maxrave.domain.data.player

import com.maxrave.domain.data.model.browse.album.Track
import com.maxrave.domain.data.model.searchResult.songs.Artist
import com.maxrave.domain.utils.isEndlessQueueId
import com.maxrave.domain.utils.isRadioMix
import com.maxrave.domain.utils.isRadioPlaylistId
import com.maxrave.domain.utils.isRadioQueueId
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrackMetadataAndPlaylistIdTest {
    @AfterTest
    fun tearDown() {
        TrackMetadataRegistry.clear()
    }

    @Test
    fun trackMetadataRegistryPreservesDurationOnNonDestructiveMerge() {
        TrackMetadataRegistry.put(
            videoId = "vid_discover_1",
            title = "Blinding Lights",
            artists = "The Weeknd",
            durationSeconds = 200,
        )
        // GenericMediaMetadata has no duration — must not wipe 200s!
        TrackMetadataRegistry.putFromMediaItem(
            GenericMediaItem(
                mediaId = "vid_discover_1",
                uri = "vid_discover_1",
                metadata = GenericMediaMetadata(title = "Blinding Lights", artist = "The Weeknd"),
            ),
        )
        val hint = TrackMetadataRegistry.get("vid_discover_1")
        assertNotNull(hint)
        assertEquals("Blinding Lights", hint.title)
        assertEquals("The Weeknd", hint.artists)
        assertEquals(200, hint.durationSeconds)
    }

    @Test
    fun trackMetadataRegistryParsesDurationTextAndEnforcesLruBound() {
        val t =
            Track(
                album = null,
                artists = listOf(Artist(id = null, name = "Daft Punk")),
                duration = "4:08",
                durationSeconds = null,
                isAvailable = true,
                isExplicit = false,
                likeStatus = null,
                thumbnails = null,
                title = "Instant Crush",
                videoId = "vid_text_dur",
                videoType = null,
                category = null,
                feedbackTokens = null,
                resultType = null,
                year = null,
            )
        TrackMetadataRegistry.put(t)
        assertEquals(248, TrackMetadataRegistry.get("vid_text_dur")?.durationSeconds)
        assertEquals(3723, TrackMetadataRegistry.parseDurationText("1:02:03"))
        assertNull(TrackMetadataRegistry.parseDurationText("LIVE"))

        for (i in 0 until (TrackMetadataRegistry.MAX_ENTRIES + 50)) {
            TrackMetadataRegistry.put("evict_$i", "Title $i", "Artist $i", 180)
        }
        assertNull(TrackMetadataRegistry.get("evict_0"))
        assertNotNull(TrackMetadataRegistry.get("evict_${TrackMetadataRegistry.MAX_ENTRIES + 49}"))
    }

    @Test
    fun playlistIdHelpersStripVlPrefixConsistently() {
        assertTrue("RDTMAK5uy_discover123".isRadioPlaylistId())
        assertTrue("VLRDTMAK5uy_discover123".isRadioPlaylistId())
        assertTrue("RDTMAK5uy_discover123".isRadioMix())
        assertTrue("VLRDTMAK5uy_discover123".isRadioMix())
        assertTrue("VLRDAT12345".isRadioPlaylistId())
        assertTrue("VLRDAT12345".isRadioMix())
        assertTrue("VLRDAMVM4NRXx6U8ABQ".isRadioPlaylistId())
        assertFalse("VLRDAMVM4NRXx6U8ABQ".isRadioMix())

        // Curated RDCLAK5uy_ mixes remain finite playlists (keep Download button) but count as radio queues.
        assertFalse("RDCLAK5uy_kmPRjHDECIcuVwnKsx2Ng7fyNgFKWNJFs".isRadioPlaylistId())
        assertFalse("VLRDCLAK5uy_kmPRjHDECIcuVwnKsx2Ng7fyNgFKWNJFs".isRadioPlaylistId())
        assertTrue("RDCLAK5uy_kmPRjHDECIcuVwnKsx2Ng7fyNgFKWNJFs".isRadioQueueId())
        assertTrue("VLRDCLAK5uy_kmPRjHDECIcuVwnKsx2Ng7fyNgFKWNJFs".isRadioQueueId())
        assertFalse("VLRDCLAK5uy_kmPRjHDECIcuVwnKsx2Ng7fyNgFKWNJFs".isEndlessQueueId())
    }
}

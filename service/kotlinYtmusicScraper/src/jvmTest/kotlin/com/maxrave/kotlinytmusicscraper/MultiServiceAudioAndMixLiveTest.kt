package com.maxrave.kotlinytmusicscraper

import com.maxrave.kotlinytmusicscraper.models.WatchEndpoint
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MultiServiceAudioAndMixLiveTest {
    @Test
    fun unicodeTitlesAndStopwordArtistGuardsWork() {
        assertTrue(HighQualityAudioResolver.normalizeTitle("Chạy Ngay Đi").isNotBlank())
        assertTrue(HighQualityAudioResolver.normalizeTitle("夜に駆ける").isNotBlank())
        assertTrue(HighQualityAudioResolver.normalizeTitle("Группа крови").isNotBlank())

        // Stopword "the" must never match two unrelated artists!
        assertFalse(HighQualityAudioResolver.sharesArtistToken("the weeknd", "the beatmaker"))
        assertFalse(
            HighQualityAudioResolver.matchesAnyArtist(
                candidateArtists = listOf("The Beatmaker"),
                normYtAuthor = "the weeknd",
                combinedYtContext = "blinding lights the weeknd",
            ),
        )
        assertTrue(
            HighQualityAudioResolver.matchesAnyArtist(
                candidateArtists = listOf("The Weeknd"),
                normYtAuthor = "the weeknd",
                combinedYtContext = "blinding lights the weeknd",
            ),
        )
    }

    @Test
    fun nullableDurationRequiresExactTitleAndRejectsWrongVariants() {
        val candidates =
            listOf(
                ExternalTrackCandidate("Blinding Lights (Slowed + Reverb)", listOf("The Weeknd"), 240, "https://example.com/slowed.mp4"),
                ExternalTrackCandidate("Blinding Lights Remix", listOf("The Weeknd"), 200, "https://example.com/remix.mp4"),
                ExternalTrackCandidate("Blinding Lights", listOf("The Weeknd"), 200, "https://example.com/real.mp4"),
            )
        val pick =
            HighQualityAudioResolver.selectBestCandidate(
                ytTitle = "Blinding Lights",
                ytAuthor = "The Weeknd",
                ytDurationSec = null,
                candidates = candidates,
            )
        assertNotNull(pick)
        assertTrue(pick.url320.endsWith("/real.mp4"))

        // Short snippet (<60s) must be rejected when duration is unknown.
        val onlyShort = listOf(ExternalTrackCandidate("Blinding Lights", listOf("The Weeknd"), 30, "https://example.com/snip.mp4"))
        assertNull(
            HighQualityAudioResolver.selectBestCandidate(
                ytTitle = "Blinding Lights",
                ytAuthor = "The Weeknd",
                ytDurationSec = null,
                candidates = onlyShort,
            ),
        )
    }

    @Test
    fun audioHeaderValidationAcceptsAllProgressiveContainersAndRejectsManifestsAndHtml() {
        val mp4 = ByteArray(16).apply { this[4] = 'f'.code.toByte(); this[5] = 't'.code.toByte(); this[6] = 'y'.code.toByte(); this[7] = 'p'.code.toByte() }
        val webm = ByteArray(16).apply { this[0] = 0x1A; this[1] = 0x45; this[2] = 0xDF.toByte(); this[3] = 0xA3.toByte() }
        val ogg = ByteArray(16).apply { this[0] = 'O'.code.toByte(); this[1] = 'g'.code.toByte(); this[2] = 'g'.code.toByte(); this[3] = 'S'.code.toByte() }
        val mp3 = ByteArray(16).apply { this[0] = 'I'.code.toByte(); this[1] = 'D'.code.toByte(); this[2] = '3'.code.toByte() }
        val html = "<!doctype html><html></html>".encodeToByteArray()
        val m3u8 = "#EXTM3U\n#EXT-X-VERSION:3\n".encodeToByteArray()
        val json = """{"error":"forbidden"}""".encodeToByteArray()

        assertTrue(HighQualityAudioResolver.isPlayableAudioHeader(mp4))
        assertTrue(HighQualityAudioResolver.isPlayableAudioHeader(webm))
        assertTrue(HighQualityAudioResolver.isPlayableAudioHeader(ogg))
        assertTrue(HighQualityAudioResolver.isPlayableAudioHeader(mp3))
        assertFalse(HighQualityAudioResolver.isPlayableAudioHeader(html))
        assertFalse(HighQualityAudioResolver.isPlayableAudioHeader(m3u8))
        assertFalse(HighQualityAudioResolver.isPlayableAudioHeader(json))
    }

    @Test
    fun ssrfOriginGuardRejectsNonPublicAndHttpOrigins() {
        assertTrue(MultiServiceAudioResolver.isSafePublicHttpsOrigin("https://yt.chocolatemoo53.com"))
        assertFalse(MultiServiceAudioResolver.isSafePublicHttpsOrigin("http://yt.chocolatemoo53.com"))
        assertFalse(MultiServiceAudioResolver.isSafePublicHttpsOrigin("https://localhost:8080"))
        assertFalse(MultiServiceAudioResolver.isSafePublicHttpsOrigin("https://127.0.0.1"))
        assertFalse(MultiServiceAudioResolver.isSafePublicHttpsOrigin("https://10.0.0.5"))
        assertFalse(MultiServiceAudioResolver.isSafePublicHttpsOrigin("https://example.onion"))
    }

    @Test
    fun liveMultiServiceRescuePlaysSongEvenWithDeadYouTubeVideoId() =
        runBlocking {
            val yt = YouTube()
            val oembed = yt.fetchOEmbedMetadata("4NRXx6U8ABQ")
            assertNotNull(oembed, "YouTube oEmbed should resolve metadata for 4NRXx6U8ABQ")
            assertTrue(oembed.first.contains("Blinding Lights", ignoreCase = true), "oEmbed title=${oembed.first}")

            // Simulate a completely dead / region-blocked YouTube videoId: multi-service rescue MUST still
            // deliver a real, header-verified progressive audio stream (JioSaavn Direct / Mirror / etc.)!
            val rescued =
                yt.resolveMultiServiceFallbackAudio(
                    videoId = "DEAD_YT_999",
                    title = "Blinding Lights",
                    author = "The Weeknd",
                    durationSeconds = 200,
                    includeJioSaavn = true,
                )
            assertNotNull(rescued, "Multi-service fallback should rescue Blinding Lights even with dead YouTube ID")
            assertTrue(rescued.url.startsWith("https://"), "Rescued URL must be HTTPS")
            assertFalse(rescued.url.contains(".m3u8", ignoreCase = true), "Must be progressive audio, not m3u8")
            println("[LIVE RESCUE] source=${rescued.sourceName} mime=${rescued.mimeType} bitrate=${rescued.bitrateBps / 1000}kbps bytes=${rescued.contentLength}")
        }

    @Test
    fun liveYouTubeMixNextEndpointReturnsPlayableTracks() =
        runBlocking {
            val yt = YouTube()
            val mixRes = yt.next(WatchEndpoint(playlistId = "RDCLAK5uy_kmPRjHDECIcuVwnKsx2Ng7fyNgFKWNJFs")).getOrNull()
            assertNotNull(mixRes, "YouTube /next should return curated Mix tracks")
            assertTrue(mixRes.items.size >= 10, "Expected >=10 Mix tracks, got ${mixRes.items.size}")

            val radioRes = yt.next(WatchEndpoint(playlistId = "RDAMVM4NRXx6U8ABQ")).getOrNull()
            assertNotNull(radioRes, "YouTube /next should return RDAMVM radio mix tracks")
            assertTrue(radioRes.items.size >= 10, "Expected >=10 radio tracks, got ${radioRes.items.size}")
            println("[LIVE MIX] RDCLAK=${mixRes.items.size} tracks, RDAMVM=${radioRes.items.size} tracks")
        }
}

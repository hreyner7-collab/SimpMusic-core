package com.maxrave.kotlinytmusicscraper

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class HighQualityAudioResolverTest {
    @Test
    fun parsesLegacyAndModernSaavnSchemasAndSelectsOriginalOverSlowed() {
        val legacyJson =
            """
            {
              "status": "SUCCESS",
              "data": {
                "results": [
                  {
                    "name": "Love Me Right (Slowed)",
                    "duration": "153",
                    "primaryArtists": "Getout",
                    "downloadUrl": [
                      {"quality": "320kbps", "link": "https://aac.saavncdn.com/321/slowed_320.mp4"}
                    ]
                  },
                  {
                    "name": "Love Me Right",
                    "duration": "152",
                    "primaryArtists": "Getout",
                    "downloadUrl": [
                      {"quality": "160kbps", "link": "https://aac.saavncdn.com/321/orig_160.mp4"},
                      {"quality": "320kbps", "link": "https://aac.saavncdn.com/321/orig_320.mp4"}
                    ]
                  }
                ]
              }
            }
            """.trimIndent()

        val candidates = HighQualityAudioResolver.parseCandidates(legacyJson)
        assertEquals(2, candidates.size)

        val chosen = HighQualityAudioResolver.selectBestCandidate("Love Me Right", "GetOut - Topic", 151, candidates)
        assertNotNull(chosen)
        assertEquals("https://aac.saavncdn.com/321/orig_320.mp4", chosen.url320)
    }

    @Test
    fun parsesModernSumitSchemaAndRejectsCoverOrWrongDuration() {
        val modernJson =
            """
            {
              "success": true,
              "data": {
                "results": [
                  {
                    "name": "Blinding Lights",
                    "duration": 200,
                    "artists": {
                      "primary": [{"name": "TommyMuzzic"}]
                    },
                    "downloadUrl": [
                      {"quality": "320kbps", "url": "https://aac.saavncdn.com/111/cover_320.mp4"}
                    ]
                  },
                  {
                    "name": "Blinding Lights",
                    "duration": 200,
                    "artists": {
                      "primary": [{"name": "The Weeknd"}]
                    },
                    "downloadUrl": [
                      {"quality": "320kbps", "url": "https://aac.saavncdn.com/222/real_320.mp4"}
                    ]
                  }
                ]
              }
            }
            """.trimIndent()

        val candidates = HighQualityAudioResolver.parseCandidates(modernJson)
        val chosen = HighQualityAudioResolver.selectBestCandidate("Blinding Lights (Official Audio)", "The Weeknd", 201, candidates)
        assertNotNull(chosen)
        assertEquals("https://aac.saavncdn.com/222/real_320.mp4", chosen.url320)

        // Duration off by >4s must be rejected
        assertNull(HighQualityAudioResolver.selectBestCandidate("Blinding Lights", "The Weeknd", 215, candidates))
        // Wrong artist must be rejected
        assertNull(HighQualityAudioResolver.selectBestCandidate("Blinding Lights", "Some Other Artist", 200, candidates))
    }

    @Test
    fun liveEndToEndProductionResolverFetchesVerified320kFast() {
        val yt = Ytmusic()
        // Use globally licensed JioSaavn catalog track so Direct Official JioSaavn DES + mirror
        // verify real 320 kbps AAC MP4 from any region (UK/US/EU/IN) without geo-restriction.
        val result =
            kotlinx.coroutines.runBlocking {
                yt.resolveHighQualityAudioStream(
                    title = "Kesariya",
                    author = "Arijit Singh",
                    durationSeconds = 268,
                )
            }
        assertNotNull(result, "Expected live verified 320 kbps AAC match via Direct Official JioSaavn API")
        kotlin.test.assertTrue(
            result.url.startsWith("https://aac.saavncdn.com/"),
            "Expected aac.saavncdn.com URL, got ${result.url}",
        )
        kotlin.test.assertTrue(
            result.bitrateBps >= 300_000,
            "Expected verified bitrate >= 300 kbps, got ${result.bitrateBps}",
        )
        kotlin.test.assertTrue(
            result.contentLength > 5_000_000L,
            "Expected real content length > 5MB, got ${result.contentLength}",
        )
        println(
            "LIVE_VERIFIED_OK: ${result.sourceName} | ${result.bitrateBps / 1000} kbps | ${result.sampleRateHz} Hz | ${result.contentLength} bytes | ${result.url}",
        )
    }

    @Test
    fun audioHeaderCheckRejectsHtmlJsonAndAcceptsMp4FtypAndMp3Id3() {
        val htmlError = ("<html><body>403 Forbidden</body></html>" + " ".repeat(200)).encodeToByteArray()
        val jsonError = ("{\"error\":\"blocked\"}" + " ".repeat(200)).encodeToByteArray()
        kotlin.test.assertFalse(HighQualityAudioResolver.isPlayableAudioHeader(htmlError))
        kotlin.test.assertFalse(HighQualityAudioResolver.isPlayableAudioHeader(jsonError))

        val mp4Header = ByteArray(256)
        mp4Header[3] = 24
        mp4Header[4] = 'f'.code.toByte()
        mp4Header[5] = 't'.code.toByte()
        mp4Header[6] = 'y'.code.toByte()
        mp4Header[7] = 'p'.code.toByte()
        kotlin.test.assertTrue(HighQualityAudioResolver.isPlayableAudioHeader(mp4Header))

        val id3Header = ByteArray(256)
        id3Header[0] = 'I'.code.toByte()
        id3Header[1] = 'D'.code.toByte()
        id3Header[2] = '3'.code.toByte()
        kotlin.test.assertTrue(HighQualityAudioResolver.isPlayableAudioHeader(id3Header))
    }

    @Test
    fun liveYouTubePlayerResolvesPlayableStreamsForPreviouslyFailingIds() {
        val youTube = YouTube()
        kotlinx.coroutines.runBlocking {
            for (vid in listOf("0wRYvsfhsR8", "1NcpB0QWwnI")) {
                val res = youTube.player(vid, noLogIn = true)
                kotlin.test.assertTrue(res.isSuccess, "Expected YouTube.player($vid) to succeed, got ${res.exceptionOrNull()}")
                val playerResponse = res.getOrThrow().second
                val allUrls =
                    playerResponse.streamingData
                        ?.adaptiveFormats
                        .orEmpty()
                        .mapNotNull { it.url } +
                        playerResponse.streamingData
                            ?.formats
                            .orEmpty()
                            .mapNotNull { it.url }
                kotlin.test.assertTrue(allUrls.isNotEmpty(), "Expected non-empty playable URLs for $vid")
            }
        }
    }
}

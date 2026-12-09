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
}

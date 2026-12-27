package com.maxrave.kotlinytmusicscraper

import com.maxrave.common.ITAG
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StreamRaceWiringTest {
    @Test
    fun perVideoPlayabilityErrorsNeverPoisonGlobalClientCooldown() =
        runBlocking {
            val yt = YouTube()
            val perVideoStatuses =
                listOf(
                    "UNPLAYABLE",
                    "LOGIN_REQUIRED",
                    "AGE_RESTRICTED",
                    "CONTENT_CHECK_REQUIRED",
                    "ERROR",
                    "LIVE_STREAM_OFFLINE",
                )
            for (status in perVideoStatuses) {
                assertTrue(yt.isPerVideoPlayabilityError(status), "Expected $status to be per-video error")
                repeat(5) {
                    yt.recordInnerTubeClientOutcome("ANDROID_VR", succeeded = false, playabilityStatus = status)
                }
                assertFalse(
                    yt.isInnerTubeClientCoolingDownForTest("ANDROID_VR"),
                    "Per-video $status must never put ANDROID_VR on cooldown",
                )
            }
        }

    @Test
    fun transportOrProbeFailuresTriggerCooldownAndSuccessResetsIt() =
        runBlocking {
            val yt = YouTube()
            repeat(2) {
                yt.recordInnerTubeClientOutcome("VISIONOS", succeeded = false, playabilityStatus = null)
            }
            assertFalse(yt.isInnerTubeClientCoolingDownForTest("VISIONOS"))

            yt.recordInnerTubeClientOutcome("VISIONOS", succeeded = false, playabilityStatus = null)
            assertTrue(yt.isInnerTubeClientCoolingDownForTest("VISIONOS"))

            yt.recordInnerTubeClientOutcome("VISIONOS", succeeded = true)
            assertFalse(yt.isInnerTubeClientCoolingDownForTest("VISIONOS"))
        }

    @Test
    fun orderedAudioProbeCandidatesPrioritizesBestAudioItagsAndDeduplicatesUrls() {
        val yt = YouTube()
        val pairs =
            listOf(
                ITAG.MUXED_360P to "https://cdn/18",
                ITAG.AUDIO_AAC_MEDIUM to "https://cdn/139",
                ITAG.AUDIO_OPUS_MEDIUM to "https://cdn/250",
                ITAG.AUDIO_AAC_HIGH to "https://cdn/140",
                ITAG.AUDIO_OPUS_HIGH to "https://cdn/251",
                ITAG.AUDIO_OPUS_HIGH to "https://cdn/251",
            )
        val ordered = yt.orderedAudioProbeCandidates(pairs)
        assertEquals(
            listOf(
                ITAG.AUDIO_OPUS_HIGH,
                ITAG.AUDIO_AAC_HIGH,
                ITAG.AUDIO_OPUS_MEDIUM,
                ITAG.AUDIO_AAC_MEDIUM,
                ITAG.MUXED_360P,
            ),
            ordered.map { it.first },
        )
    }

    @Test
    fun rustRaceResultDeserializesFullJniSchema() {
        val sampleJson =
            """
            {
              "ok": true,
              "video_id": "dQw4w9WgXcQ",
              "winner_client": "ANDROID_VR",
              "elapsed_ms": 142,
              "best_audio_itag": 251,
              "best_audio_url": "https://rr1---sn.googlevideo.com/videoplayback?itag=251",
              "user_agent": "com.google.android.apps.youtube.vr.oculus/1.62.27",
              "title": "Rick Astley - Never Gonna Give You Up",
              "author": "Rick Astley",
              "length_seconds": "213",
              "is_live": false,
              "hls_manifest_url": null,
              "head_cached_bytes": 131072,
              "streams": [
                {
                  "itag": 251,
                  "url": "https://rr1---sn.googlevideo.com/videoplayback?itag=251",
                  "mime_type": "audio/webm; codecs=\"opus\"",
                  "bitrate": 132000,
                  "content_length": 3456789
                },
                {
                  "itag": 140,
                  "url": "https://rr1---sn.googlevideo.com/videoplayback?itag=140",
                  "mime_type": "audio/mp4; codecs=\"mp4a.40.2\"",
                  "bitrate": 129000,
                  "content_length": 3400000
                }
              ],
              "diagnostics": ["IOS=CANCELLED"]
            }
            """.trimIndent()

        val parsed = rustRacerJson.decodeFromString<RustRaceResult>(sampleJson)
        assertTrue(parsed.ok)
        assertEquals("dQw4w9WgXcQ", parsed.videoId)
        assertEquals("ANDROID_VR", parsed.winnerClient)
        assertEquals(142L, parsed.elapsedMs)
        assertEquals(251, parsed.bestAudioItag)
        assertEquals(131072, parsed.headCachedBytes)
        assertEquals(2, parsed.streams.size)
        assertEquals(3456789L, parsed.streams.first().contentLength)
        assertEquals(listOf("IOS=CANCELLED"), parsed.diagnostics)
    }
}

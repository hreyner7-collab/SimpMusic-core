package com.maxrave.kotlinytmusicscraper

import com.maxrave.common.ITAG
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient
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
    fun invalidateExtractorResetsStaleClientCooldowns() =
        runBlocking {
            val yt = YouTube()
            repeat(3) {
                yt.recordInnerTubeClientOutcome("ANDROID_VR", succeeded = false, playabilityStatus = null)
            }
            assertTrue(yt.isInnerTubeClientCoolingDownForTest("ANDROID_VR"))

            yt.invalidateExtractor()
            assertFalse(
                yt.isInnerTubeClientCoolingDownForTest("ANDROID_VR"),
                "invalidateExtractor() must clear stale client cooldowns after 24h session rot",
            )
        }

    @Test
    fun invalidateExtractorClearsSessionVisitorDataAndPipedMirrorCooldowns() =
        runBlocking {
            val yt = YouTube()
            yt.visitorData = "CgtOldSessionVisitor123456"
            assertFalse(yt.isSessionVisitorStale(), "Freshly set visitorData must not be stale")

            repeat(3) {
                yt.recordPipedMirrorOutcomeForTest("invidious", succeeded = false)
            }
            assertTrue(yt.isPipedMirrorCoolingDownForTest("invidious"))

            yt.invalidateExtractor()
            assertEquals(null, yt.visitorData, "invalidateExtractor() must clear stale session visitorData")
            assertTrue(yt.isSessionVisitorStale(), "Cleared visitorData must be treated as stale")
            assertFalse(
                yt.isPipedMirrorCoolingDownForTest("invidious"),
                "invalidateExtractor() must clear Piped/Invidious mirror cooldowns",
            )
        }

    @OptIn(kotlin.time.ExperimentalTime::class)
    @Test
    fun sessionVisitorDataBecomesStaleAfter4HourTtl() {
        val yt = YouTube()
        yt.visitorData = "CgtFreshSessionVisitor9876"
        val nowMs = kotlin.time.Clock.System.now().toEpochMilliseconds()
        assertFalse(yt.isSessionVisitorStale(nowMs + 60_000L))
        assertTrue(
            yt.isSessionVisitorStale(nowMs + YouTube.SESSION_VISITOR_MAX_AGE_MS + 1_000L),
            "Session visitorData must rotate after 4h TTL to prevent 24h 403 Source errors",
        )
    }

    @Test
    fun deriveExpiresInSecondsFromUrlsUsesEarliestGoogleVideoExpireEpoch() {
        val nowEpoch = 1_800_000_000L
        val urls =
            listOf(
                "https://rr1---sn.googlevideo.com/videoplayback?expire=${nowEpoch + 7200}&itag=251",
                "https://rr2---sn.googlevideo.com/videoplayback?expire=${nowEpoch + 900}&itag=140",
            )
        assertEquals(900, deriveExpiresInSecondsFromUrls(urls, nowEpochSeconds = nowEpoch))

        val expired = listOf("https://rr1---sn.googlevideo.com/videoplayback?expire=${nowEpoch - 50}&itag=251")
        assertEquals(0, deriveExpiresInSecondsFromUrls(expired, nowEpochSeconds = nowEpoch))

        val noExpire = listOf("https://aac.saavncdn.com/123/track_320.mp4")
        assertEquals(null, deriveExpiresInSecondsFromUrls(noExpire, nowEpochSeconds = nowEpoch))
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

    @Test
    fun userAgentForStreamUrlMatchesEveryInnerTubeClientAndDefaultsToWeb() {
        assertEquals(
            YouTubeClient.VISIONOS.userAgent,
            YouTubeClient.userAgentForStreamUrl("https://rr1---sn.googlevideo.com/videoplayback?itag=251&c=VISIONOS&clen=123"),
        )
        assertEquals(
            YouTubeClient.ANDROID_VR.userAgent,
            YouTubeClient.userAgentForStreamUrl("https://rr1---sn.googlevideo.com/videoplayback?c=ANDROID_VR&itag=251"),
        )
        assertEquals(
            YouTubeClient.ANDROID.userAgent,
            YouTubeClient.userAgentForStreamUrl("https://rr1---sn.googlevideo.com/videoplayback?c=ANDROID&itag=140"),
        )
        assertEquals(
            YouTubeClient.ANDROID_MUSIC.userAgent,
            YouTubeClient.userAgentForStreamUrl("https://rr1---sn.googlevideo.com/videoplayback?c=ANDROID_MUSIC&itag=251"),
        )
        assertEquals(
            YouTubeClient.IOS.userAgent,
            YouTubeClient.userAgentForStreamUrl("https://rr1---sn.googlevideo.com/videoplayback?c=IOS&itag=140"),
        )
        assertEquals(
            YouTubeClient.TVHTML5_SIMPLY.userAgent,
            YouTubeClient.userAgentForStreamUrl("https://rr1---sn.googlevideo.com/videoplayback?c=TVHTML5_SIMPLY_EMBEDDED_PLAYER&itag=251"),
        )
        assertEquals(
            YouTubeClient.TVHTML5.userAgent,
            YouTubeClient.userAgentForStreamUrl("https://rr1---sn.googlevideo.com/videoplayback?c=TVHTML5&itag=251"),
        )
        assertEquals(
            YouTubeClient.MWEB.userAgent,
            YouTubeClient.userAgentForStreamUrl("https://rr1---sn.googlevideo.com/videoplayback?c=MWEB&itag=251"),
        )
        assertEquals(
            YouTubeClient.USER_AGENT_WEB,
            YouTubeClient.userAgentForStreamUrl("https://rr1---sn.googlevideo.com/videoplayback?c=WEB_REMIX&itag=251"),
        )
        assertEquals(
            YouTubeClient.USER_AGENT_WEB,
            YouTubeClient.userAgentForStreamUrl("https://aac.saavncdn.com/123/track_320.mp4?c=IOS"),
        )
    }

    @Test
    fun buildVerifiedRustStreamPairsDropsHigherRankedAudioItagsThatFailedProbe() {
        val rustFallbackTo140 =
            RustRaceResult(
                ok = true,
                videoId = "abc123",
                winnerClient = "VISIONOS",
                bestAudioItag = 140,
                bestAudioUrl = "https://rr1---sn.googlevideo.com/videoplayback?itag=140&c=VISIONOS",
                streams =
                    listOf(
                        RustRacedStream(
                            itag = 251,
                            url = "https://rr1---sn.googlevideo.com/videoplayback?itag=251&c=VISIONOS",
                            mimeType = "audio/webm; codecs=\"opus\"",
                            bitrate = 160000,
                        ),
                        RustRacedStream(
                            itag = 140,
                            url = "https://rr1---sn.googlevideo.com/videoplayback?itag=140&c=VISIONOS",
                            mimeType = "audio/mp4; codecs=\"mp4a.40.2\"",
                            bitrate = 128000,
                        ),
                        RustRacedStream(
                            itag = 250,
                            url = "https://rr1---sn.googlevideo.com/videoplayback?itag=250&c=VISIONOS",
                            mimeType = "audio/webm; codecs=\"opus\"",
                            bitrate = 70000,
                        ),
                        RustRacedStream(
                            itag = 137,
                            url = "https://rr1---sn.googlevideo.com/videoplayback?itag=137&c=VISIONOS",
                            mimeType = "video/mp4; codecs=\"avc1.640028\"",
                            bitrate = 2500000,
                        ),
                    ),
            )

        val pairs = buildVerifiedRustStreamPairs(rustFallbackTo140)
        assertEquals(
            listOf(140, 250, 137),
            pairs.map { it.first },
            "Failed higher-ranked audio itag 251 must be excluded when Rust verified 140 instead",
        )
    }
}

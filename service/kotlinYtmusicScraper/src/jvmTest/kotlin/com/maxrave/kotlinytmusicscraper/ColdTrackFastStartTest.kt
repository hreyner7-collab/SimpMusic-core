package com.maxrave.kotlinytmusicscraper

import com.maxrave.common.ITAG
import com.maxrave.domain.data.player.HeadChunkCache
import kotlinx.coroutines.runBlocking
import kotlin.system.measureTimeMillis
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ColdTrackFastStartTest {
    @AfterTest
    fun tearDown() {
        HeadChunkCache.clear()
    }

    @Test
    fun warmUpAndColdNeverPlayedSongsResolveFastWithHeadChunkInRam() =
        runBlocking {
            HeadChunkCache.clear()
            val yt = YouTube()
            val warmMs = measureTimeMillis { yt.warmUpFastStart() }
            println("WarmUp completed in ${warmMs}ms")

            // 3 distinct songs resolved cold (empty cache) one after another
            val coldVideoIds = listOf("dQw4w9WgXcQ", "fJ9rUzIMcZQ", "kJQP7kiw5Fk")
            for (videoId in coldVideoIds) {
                HeadChunkCache.clear()
                var audioUrl: String? = null
                val elapsedMs =
                    measureTimeMillis {
                        val res = yt.player(videoId, noLogIn = true).getOrThrow()
                        val formats =
                            res.second.streamingData
                                ?.adaptiveFormats
                                .orEmpty() +
                                res.second.streamingData
                                    ?.formats
                                    .orEmpty()
                        audioUrl =
                            formats.firstOrNull { it.itag == ITAG.AUDIO_OPUS_HIGH && !it.url.isNullOrBlank() }?.url
                                ?: formats.firstOrNull { it.itag == ITAG.AUDIO_AAC_HIGH && !it.url.isNullOrBlank() }?.url
                                ?: formats.firstOrNull { it.itag == ITAG.AUDIO_OPUS_MEDIUM && !it.url.isNullOrBlank() }?.url
                                ?: formats.firstOrNull { it.isAudio && !it.url.isNullOrBlank() && !yt.isManifestUrl(it.url.orEmpty()) }?.url
                                ?: formats.firstOrNull { !it.url.isNullOrBlank() }?.url
                    }
                println("Cold song $videoId resolved + 128KB RAM head-buffered in ${elapsedMs}ms")
                assertNotNull(audioUrl, "Expected playable audio URL for $videoId")
                val headEntry = HeadChunkCache.get("$audioUrl&cpn=testCpn123456")
                assertNotNull(headEntry, "Expected HeadChunkCache to hold verified initial bytes for $videoId")
                assertTrue(headEntry.bytes.size >= 1024, "Expected >=1KB head bytes, got ${headEntry.bytes.size}")
            }
        }
}

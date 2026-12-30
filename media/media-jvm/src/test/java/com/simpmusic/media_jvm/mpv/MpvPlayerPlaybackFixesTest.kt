package com.simpmusic.media_jvm.mpv

import com.maxrave.domain.data.player.AudioEffects
import com.maxrave.domain.data.player.EightDOrbit
import com.maxrave.domain.data.player.GenericMediaItem
import com.maxrave.domain.data.player.GenericMediaMetadata
import com.maxrave.domain.data.player.KaraokeEffect
import com.maxrave.domain.data.player.PlayerError
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.mediaservice.player.MediaPlayerListener
import com.maxrave.domain.repository.StreamRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class MpvPlayerPlaybackFixesTest {
    private class FakeHandle : MpvPlayerHandle {
        var listener: MpvPlayerHandleEventListener? = null
        val loadedCalls = CopyOnWriteArrayList<Triple<String, Boolean, Long>>()
        val seekCalls = CopyOnWriteArrayList<Long>()
        val playCallCount = AtomicInteger(0)
        val filterOrder = CopyOnWriteArrayList<String>()
        val audioDevicesSet = CopyOnWriteArrayList<String>()
        var availableDevicesJson = "[]"
        override val videoFrames: MpvVideoFrameSource? = null
        override var isReleased: Boolean = false
        override var time: Long = 0L
        override var length: Long = 180_000L

        override fun setHandleEventListener(listener: MpvPlayerHandleEventListener?) {
            this.listener = listener
        }

        override fun loadFile(
            url: String,
            startPaused: Boolean,
            startMs: Long,
        ) {
            filterOrder += "loadFile"
            loadedCalls += Triple(url, startPaused, startMs)
            time = startMs
        }

        override fun play() {
            playCallCount.incrementAndGet()
        }

        override fun pause() {}

        override fun stop() {}

        override fun seekTo(timeMs: Long) {
            seekCalls += timeMs
            time = timeMs
        }

        override fun setMasterVolume(volume: Int) {}

        override fun setFadeVolume(volume: Int) {}

        override fun setSleepFadeVolume(volume: Int) {}

        override fun setVolumeLevels(
            master: Int,
            sleep: Int,
        ) {}

        override fun setMute(mute: Boolean) {}

        override fun setRate(rate: Float) {}

        override fun setVideoSuspended(suspended: Boolean) {}

        override fun setAudioDevice(name: String) {
            audioDevicesSet += name
        }

        override fun audioDeviceListJson(): String? = availableDevicesJson

        override fun audioDevice(): String? = audioDevicesSet.lastOrNull() ?: "auto"

        override fun currentAudioOutputDriver(): String? = "wasapi"

        override fun installCrossfadeChain(
            sweep: MpvCrossfadeFilter?,
            sweepStartHz: Float,
            pitchShift: Boolean,
        ): MpvPlayer.CrossfadeChain = MpvPlayer.CrossfadeChain.NONE

        override fun setCrossfadeCutoffHz(
            sweep: MpvCrossfadeFilter,
            hz: Float,
        ) {}

        override fun setPitchScale(scale: Float) {}

        override fun setEqualizer(
            bandsDb: List<Float>,
            preampDb: Float,
        ): Boolean = true

        override fun setAudioEffects(
            effects: AudioEffects,
            reverbIrPath: String?,
        ): Boolean = true

        override fun setReverbMix(mix: Float): Boolean = true

        override fun setKaraokeEffect(effect: KaraokeEffect): Boolean = true

        override fun setEightD(
            orbit: EightDOrbit?,
            fadeOutEffect: com.maxrave.domain.data.player.EightDEffect?,
            fadeIn: Boolean,
        ): Boolean = true

        override fun syncEightD(): Boolean = true

        override fun setStudioMasteringEnabled(enabled: Boolean) {
            if (enabled) filterOrder += "studioMastering"
        }

        override fun setDynamicLoudnessEnabled(enabled: Boolean) {
            if (enabled) filterOrder += "dynamicLoudness"
        }

        override fun setMaxBassLevel(level: Int) {
            if (level > 0) filterOrder += "maxBass:$level"
        }

        override fun setLooping(loop: Boolean) {}

        override fun clearAudioFilters() {}

        override fun release() {
            isReleased = true
        }
    }

    private fun fakeDataStore(): DataStoreManager =
        Proxy.newProxyInstance(
            DataStoreManager::class.java.classLoader,
            arrayOf(DataStoreManager::class.java),
        ) { _, method, _ ->
            if (method.returnType == Flow::class.java) {
                val arg = (method.genericReturnType as? ParameterizedType)?.actualTypeArguments?.firstOrNull()
                val value: Any? =
                    when {
                        method.name == "getWatchVideoInsteadOfPlayingAudio" -> DataStoreManager.FALSE
                        method.name == "getQuality" -> "HIGH"
                        arg == Boolean::class.javaObjectType || arg == Boolean::class.java -> false
                        arg == Int::class.javaObjectType || arg == Int::class.java -> 0
                        arg == Long::class.javaObjectType || arg == Long::class.java -> 0L
                        arg == Float::class.javaObjectType || arg == Float::class.java -> 1f
                        arg == String::class.java -> ""
                        else -> null
                    }
                flowOf(value)
            } else {
                when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 0f
                    Unit::class.java -> Unit
                    else -> null
                }
            }
        } as DataStoreManager

    private fun fakeStreamRepo(resolve: (String) -> String?): StreamRepository =
        Proxy.newProxyInstance(
            StreamRepository::class.java.classLoader,
            arrayOf(StreamRepository::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getNewFormat" -> flowOf(null)
                "getStream" -> {
                    val videoId = args?.getOrNull(1) as? String ?: ""
                    flowOf(resolve(videoId))
                }
                "invalidateFormat" -> Unit
                "is403Url" -> flowOf(false)
                else -> if (method.returnType == Flow::class.java) flowOf(null) else Unit
            }
        } as StreamRepository

    private fun track(id: String) =
        GenericMediaItem(
            mediaId = id,
            uri = "https://music.youtube.com/watch?v=$id",
            metadata = GenericMediaMetadata(title = "Track $id", artist = "Artist"),
        )

    @Test
    fun buildMpvCreateOptionsPreservesGoldenBaselineAndReconnectFlags() {
        val vod = buildMpvCreateOptions(mirrorMode = false, liveStream = false, networkCacheSeconds = 4)
        assertEquals("0.85", vod["audio-buffer"])
        assertEquals("240", vod["cache-secs"])
        assertEquals((48 * 1024 * 1024).toString(), vod["demuxer-max-bytes"])
        assertEquals((12 * 1024 * 1024).toString(), vod["demuxer-max-back-bytes"])
        assertTrue(vod["stream-lavf-o"]!!.contains("reconnect_streamed=1"))

        val live = buildMpvCreateOptions(mirrorMode = false, liveStream = true, networkCacheSeconds = 4)
        assertFalse(live["stream-lavf-o"]!!.contains("reconnect_streamed=1"))

        val mirror = buildMpvCreateOptions(mirrorMode = true, liveStream = false, networkCacheSeconds = 30)
        assertEquals("1.0", mirror["audio-buffer"])
        assertEquals("30", mirror["cache-secs"])
        assertEquals((8 * 1024 * 1024).toString(), mirror["demuxer-max-bytes"])
        assertEquals((2 * 1024 * 1024).toString(), mirror["demuxer-max-back-bytes"])
    }

    @Test
    fun isAudioDeviceAvailableInJsonDetectsDeadGuid() {
        val json = """[{"name":"auto","description":"Autoselect"},{"name":"wasapi/{1111}","description":"Speakers"}]"""
        assertTrue(isAudioDeviceAvailableInJson(json, "wasapi/{1111}"))
        assertFalse(isAudioDeviceAvailableInJson(json, "wasapi/{2890a3b1-dead}"))
    }

    @Test
    fun seekToNextAfterErrorLoadsUnpausedAndClearsLoading() =
        runBlocking {
            val exec = Executors.newSingleThreadExecutor()
            val scope = CoroutineScope(SupervisorJob() + exec.asCoroutineDispatcher())
            val createdHandles = CopyOnWriteArrayList<FakeHandle>()
            val adapter =
                MpvPlayerAdapter(
                    coroutineScope = scope,
                    dataStoreManager = fakeDataStore(),
                    streamRepository =
                        fakeStreamRepo { id ->
                            if (id == "failA") null else "https://example.com/$id.m4a"
                        },
                    playerFactory = { _, _, _ -> FakeHandle().also { createdHandles += it } },
                )
            val loadingEvents = CopyOnWriteArrayList<Boolean>()
            val errorEvents = CopyOnWriteArrayList<PlayerError>()
            adapter.addListener(
                object : MediaPlayerListener {
                    override fun onIsLoadingChanged(isLoading: Boolean) {
                        loadingEvents += isLoading
                    }

                    override fun onPlayerError(error: PlayerError) {
                        errorEvents += error
                    }
                },
            )
            try {
                adapter.setMediaItem(track("failA"), playWhenReady = true)
                adapter.addMediaItem(track("okB"))
                delay(500L)
                assertTrue("Expected error for failA", errorEvents.isNotEmpty())
                assertEquals("ERROR must emit isLoading=false", false, loadingEvents.lastOrNull())

                adapter.seekToNext()
                delay(500L)
                val secondHandle = createdHandles.lastOrNull()
                assertTrue("Expected okB handle to be created", secondHandle != null)
                assertTrue("Expected okB to load unpaused", secondHandle!!.loadedCalls.any { it.first.contains("okB") && !it.second })
                assertTrue("playWhenReady should remain true after Next", adapter.playWhenReady)
            } finally {
                adapter.release()
                scope.cancel()
                exec.shutdownNow()
            }
        }

    @Test
    fun precacheCircuitBreakerTripsAfterConsecutiveFailures() =
        runBlocking {
            val exec = Executors.newSingleThreadExecutor()
            val scope = CoroutineScope(SupervisorJob() + exec.asCoroutineDispatcher())
            val streamCalls = AtomicInteger(0)
            val adapter =
                MpvPlayerAdapter(
                    coroutineScope = scope,
                    dataStoreManager = fakeDataStore(),
                    streamRepository =
                        fakeStreamRepo { id ->
                            streamCalls.incrementAndGet()
                            if (id == "ok0") "https://example.com/ok0.m4a" else null
                        },
                    playerFactory = { _, _, _ -> FakeHandle() },
                )
            try {
                adapter.setMediaItem(track("ok0"), playWhenReady = true)
                for (i in 1..10) {
                    adapter.addMediaItem(track("fail$i"))
                }
                delay(1_200L)
                // ok0 (1 call) + at most 2 failed precache/warm-ahead attempts before circuit-breaker trips.
                assertTrue("Expected <= 4 stream calls, got ${streamCalls.get()}", streamCalls.get() <= 4)
            } finally {
                adapter.release()
                scope.cancel()
                exec.shutdownNow()
            }
        }

    @Test
    fun stripsConflictingRangeQueryAndMatchesInnerTubeClientUserAgents() {
        val raw = "https://rr3---sn-abc.googlevideo.com/videoplayback?expire=1700000000&c=VISIONOS&itag=140&range=0-7699504&cpn=xyz"
        val stripped = stripConflictingMpvRangeQuery(raw)
        assertFalse(stripped.contains("range=0-"))
        assertTrue(stripped.contains("c=VISIONOS"))
        assertTrue(stripped.contains("cpn=xyz"))
        assertTrue(userAgentForMpvStreamUrl(stripped).startsWith("com.google.visionos.youtube/"))

        val iosUrl = "https://rr1---sn-abc.googlevideo.com/videoplayback?c=IOS&itag=140"
        assertTrue(userAgentForMpvStreamUrl(iosUrl).startsWith("com.google.ios.youtube/"))

        val vrUrl = "https://rr2---sn-abc.googlevideo.com/videoplayback?c=ANDROID_VR&itag=251"
        assertTrue(userAgentForMpvStreamUrl(vrUrl).startsWith("com.google.android.apps.youtube.vr.oculus/"))

        val hlsManifest = "https://manifest.googlevideo.com/api/manifest/hls_playlist/range=0-100/index.m3u8"
        assertEquals(hlsManifest, stripConflictingMpvRangeQuery(hlsManifest))
    }

    @Test
    fun prematureEofAt8SecondsInvalidatesCachesAndRetriesFromResumePosition() =
        runBlocking {
            val exec = Executors.newSingleThreadExecutor()
            val scope = CoroutineScope(SupervisorJob() + exec.asCoroutineDispatcher())
            val createdHandles = CopyOnWriteArrayList<FakeHandle>()
            val invalidatedIds = CopyOnWriteArrayList<String>()
            val resolveCount = AtomicInteger(0)
            val repo =
                Proxy.newProxyInstance(
                    StreamRepository::class.java.classLoader,
                    arrayOf(StreamRepository::class.java),
                ) { _, method, args ->
                    when (method.name) {
                        "getNewFormat" -> flowOf(null)
                        "getStream" -> {
                            val n = resolveCount.incrementAndGet()
                            flowOf("https://rr1---sn-test.googlevideo.com/videoplayback?c=VISIONOS&itag=140&attempt=$n")
                        }
                        "invalidateFormat" -> {
                            (args?.getOrNull(0) as? String)?.let { invalidatedIds += it }
                            Unit
                        }
                        "is403Url" -> flowOf(false)
                        else -> if (method.returnType == Flow::class.java) flowOf(null) else Unit
                    }
                } as StreamRepository

            val adapter =
                MpvPlayerAdapter(
                    coroutineScope = scope,
                    dataStoreManager = fakeDataStore(),
                    streamRepository = repo,
                    playerFactory = { _, _, _ -> FakeHandle().also { createdHandles += it } },
                )
            try {
                com.maxrave.domain.data.player.HeadChunkCache.put(
                    "https://rr1---sn-test.googlevideo.com/videoplayback?c=VISIONOS&itag=140&attempt=1",
                    ByteArray(1024) { 1 },
                    totalLength = 3_000_000L,
                )
                adapter.setMediaItem(track("track8s"), playWhenReady = true)
                delay(300L)
                val firstHandle = createdHandles.first()
                firstHandle.length = 180_000L
                firstHandle.time = 8_500L
                firstHandle.listener?.lengthChanged(firstHandle, 180_000L)
                firstHandle.listener?.timeChanged(firstHandle, 8_500L)
                delay(100L)
                // Simulate premature EOF right at the 128 KiB (~8.5s) boundary
                firstHandle.listener?.finished(firstHandle)
                delay(800L)

                assertTrue("Expected format invalidation on premature EOF", invalidatedIds.contains("track8s"))
                assertEquals(
                    "Expected HeadChunkCache to be cleared on premature EOF",
                    0,
                    com.maxrave.domain.data.player.HeadChunkCache.totalBufferedBytes(),
                )
                assertTrue("Expected retry handle to be created", createdHandles.size >= 2)
                assertEquals("Expected retry to resume at 8500ms", 8_500L, createdHandles.last().time)
            } finally {
                com.maxrave.domain.data.player.HeadChunkCache.clear()
                adapter.release()
                scope.cancel()
                exec.shutdownNow()
            }
        }

    @Test
    fun playFromErrorStateInvalidatesStaleFormatAndRecoversWithoutRestart() =
        runBlocking {
            val exec = Executors.newSingleThreadExecutor()
            val scope = CoroutineScope(SupervisorJob() + exec.asCoroutineDispatcher())
            val createdHandles = CopyOnWriteArrayList<FakeHandle>()
            val invalidatedIds = CopyOnWriteArrayList<String>()
            val attempt = AtomicInteger(0)
            val repo =
                Proxy.newProxyInstance(
                    StreamRepository::class.java.classLoader,
                    arrayOf(StreamRepository::class.java),
                ) { _, method, args ->
                    when (method.name) {
                        "getNewFormat" -> flowOf(null)
                        "getStream" -> {
                            val n = attempt.incrementAndGet()
                            flowOf(if (n == 1) null else "https://example.com/recovered-$n.m4a")
                        }
                        "invalidateFormat" -> {
                            (args?.getOrNull(0) as? String)?.let { invalidatedIds += it }
                            Unit
                        }
                        "is403Url" -> flowOf(false)
                        else -> if (method.returnType == Flow::class.java) flowOf(null) else Unit
                    }
                } as StreamRepository

            val adapter =
                MpvPlayerAdapter(
                    coroutineScope = scope,
                    dataStoreManager = fakeDataStore(),
                    streamRepository = repo,
                    playerFactory = { _, _, _ -> FakeHandle().also { createdHandles += it } },
                )
            try {
                adapter.setMediaItem(track("recoverMe"), playWhenReady = true)
                delay(400L)
                // Track entered ERROR state on attempt 1
                assertTrue("Expected no handle on initial extract failure", createdHandles.isEmpty())

                // User taps Play to recover without restarting the app
                adapter.play()
                delay(500L)

                assertTrue("Expected invalidateFormat on play() from ERROR", invalidatedIds.contains("recoverMe"))
                assertTrue("Expected recovered handle to be created", createdHandles.isNotEmpty())
                assertTrue(
                    "Expected recovered handle to load unpaused",
                    createdHandles.last().loadedCalls.any { it.first.contains("recovered") && !it.second },
                )
            } finally {
                com.maxrave.domain.data.player.HeadChunkCache.clear()
                adapter.release()
                scope.cancel()
                exec.shutdownNow()
            }
        }

    @Test
    fun midSongBufferingStallWatchdogInvalidatesAndRecoversAtExactPositionUpToTwice() =
        runBlocking {
            val exec = Executors.newSingleThreadExecutor()
            val scope = CoroutineScope(SupervisorJob() + exec.asCoroutineDispatcher())
            val createdHandles = CopyOnWriteArrayList<FakeHandle>()
            val invalidatedIds = CopyOnWriteArrayList<String>()
            val resolveCount = AtomicInteger(0)
            val repo =
                Proxy.newProxyInstance(
                    StreamRepository::class.java.classLoader,
                    arrayOf(StreamRepository::class.java),
                ) { _, method, args ->
                    when (method.name) {
                        "getNewFormat" -> flowOf(null)
                        "getStream" -> {
                            val n = resolveCount.incrementAndGet()
                            flowOf("https://rr2---sn-test.googlevideo.com/videoplayback?c=VISIONOS&itag=140&stall=$n")
                        }
                        "invalidateFormat" -> {
                            (args?.getOrNull(0) as? String)?.let { invalidatedIds += it }
                            Unit
                        }
                        "is403Url" -> flowOf(false)
                        else -> if (method.returnType == Flow::class.java) flowOf(null) else Unit
                    }
                } as StreamRepository

            val adapter =
                MpvPlayerAdapter(
                    coroutineScope = scope,
                    dataStoreManager = fakeDataStore(),
                    streamRepository = repo,
                    playerFactory = { _, _, _ -> FakeHandle().also { createdHandles += it } },
                    bufferingStallTimeoutMs = 250L,
                )
            try {
                com.maxrave.domain.data.player.HeadChunkCache.put(
                    "https://rr2---sn-test.googlevideo.com/videoplayback?c=VISIONOS&itag=140&stall=1",
                    ByteArray(1024) { 7 },
                    totalLength = 4_000_000L,
                )
                adapter.setMediaItem(track("stalledTrack"), playWhenReady = true)
                delay(300L)
                assertEquals(1, createdHandles.size)

                // Advance playback to 42.5s and then freeze in buffering state
                val h1 = createdHandles[0]
                h1.length = 180_000L
                h1.time = 42_500L
                h1.listener?.playing(h1)
                h1.listener?.timeChanged(h1, 42_500L)
                delay(80L)
                h1.listener?.buffering(h1, 12f)
                delay(600L)

                assertTrue("Watchdog should invalidate stalled format", invalidatedIds.contains("stalledTrack"))
                assertEquals(
                    "Watchdog should clear HeadChunkCache",
                    0,
                    com.maxrave.domain.data.player.HeadChunkCache.totalBufferedBytes(),
                )
                assertEquals("Watchdog recovery #1 should create handle #2", 2, createdHandles.size)
                assertEquals("Recovery #1 must resume at exact cachedPosition", 42_500L, createdHandles[1].time)

                // Trigger a second buffering stall on handle #2 -> recovery #2/2
                val h2 = createdHandles[1]
                h2.listener?.playing(h2)
                delay(80L)
                h2.listener?.buffering(h2, 5f)
                delay(600L)
                assertEquals("Watchdog recovery #2 should create handle #3", 3, createdHandles.size)
                assertEquals("Recovery #2 must resume at exact cachedPosition", 42_500L, createdHandles[2].time)

                // Trigger a third buffering stall on handle #3 -> capped at 2 recoveries per track
                val h3 = createdHandles[2]
                h3.listener?.playing(h3)
                delay(80L)
                h3.listener?.buffering(h3, 5f)
                delay(600L)
                assertEquals("Watchdog must cap recoveries at 2 per track", 3, createdHandles.size)
            } finally {
                com.maxrave.domain.data.player.HeadChunkCache.clear()
                adapter.release()
                scope.cancel()
                exec.shutdownNow()
            }
        }

    @Test
    fun `buildMpvCreateOptions enables anti-glitch WASAPI ring buffer and mid-track cache-pause`() {
        val opts = buildMpvCreateOptions(mirrorMode = false, liveStream = false, networkCacheSeconds = 10)
        assertEquals("yes", opts["cache-pause"])
        assertEquals("0.35", opts["cache-pause-wait"])
        assertEquals("no", opts["cache-pause-initial"])
        assertEquals("0.85", opts["audio-buffer"])
        assertEquals("yes", opts["audio-stream-silence"])
        assertEquals("0", opts["audio-wait-open"])
        assertTrue(opts["stream-lavf-o"]!!.contains("reconnect_on_http_error=5xx"))
        assertFalse(opts["stream-lavf-o"]!!.contains("reconnect_on_http_error=4xx,5xx"))
        assertTrue(opts["demuxer-lavf-o"]!!.contains("reconnect_on_http_error=5xx"))
    }

    @Test
    fun loadTrackAppliesStudioMaxBassBeforeLoadFileAndAvoidsDoublePlayOnStartup() =
        runBlocking {
            val exec = Executors.newSingleThreadExecutor()
            val scope = CoroutineScope(SupervisorJob() + exec.asCoroutineDispatcher())
            val createdHandles = CopyOnWriteArrayList<FakeHandle>()
            val adapter =
                MpvPlayerAdapter(
                    coroutineScope = scope,
                    dataStoreManager = fakeDataStore(),
                    streamRepository = fakeStreamRepo { id -> "https://example.com/$id.m4a" },
                    playerFactory = { _, _, _ -> FakeHandle().also { createdHandles += it } },
                )
            try {
                adapter.setStudioMasteringEnabled(true)
                adapter.setDynamicLoudnessEnabled(true)
                adapter.setMaxBassLevel(2)
                delay(100L)

                adapter.setMediaItem(track("cleanStart"), playWhenReady = true)
                delay(350L)

                assertEquals(1, createdHandles.size)
                val h = createdHandles.first()
                assertEquals("Fresh loadFile(startPaused=false) must not double-call play()", 0, h.playCallCount.get())
                val loadIdx = h.filterOrder.indexOf("loadFile")
                assertTrue("Expected loadFile to be called", loadIdx >= 0)
                assertTrue(
                    "Studio mastering must be configured before loadFile",
                    h.filterOrder.indexOf("studioMastering") in 0 until loadIdx,
                )
                assertTrue(
                    "Dynamic loudness must be configured before loadFile",
                    h.filterOrder.indexOf("dynamicLoudness") in 0 until loadIdx,
                )
                assertTrue(
                    "MaxBass must be configured before loadFile",
                    h.filterOrder.indexOf("maxBass:2") in 0 until loadIdx,
                )
            } finally {
                adapter.release()
                scope.cancel()
                exec.shutdownNow()
            }
        }

    @Test
    fun retryPassesStartMsDirectlyToLoadFileWithoutRedundantSeek() =
        runBlocking {
            val exec = Executors.newSingleThreadExecutor()
            val scope = CoroutineScope(SupervisorJob() + exec.asCoroutineDispatcher())
            val createdHandles = CopyOnWriteArrayList<FakeHandle>()
            val adapter =
                MpvPlayerAdapter(
                    coroutineScope = scope,
                    dataStoreManager = fakeDataStore(),
                    streamRepository = fakeStreamRepo { id -> "https://example.com/$id.m4a" },
                    playerFactory = { _, _, _ -> FakeHandle().also { createdHandles += it } },
                )
            try {
                adapter.setMediaItem(track("resumeTrack"), playWhenReady = true)
                delay(250L)
                val first = createdHandles.first()
                first.length = 200_000L
                first.time = 15_000L
                first.listener?.lengthChanged(first, 200_000L)
                first.listener?.timeChanged(first, 15_000L)
                delay(50L)
                first.listener?.finished(first)
                delay(700L)

                assertTrue("Expected retry handle", createdHandles.size >= 2)
                val retryHandle = createdHandles.last()
                assertEquals(15_000L, retryHandle.loadedCalls.last().third)
                assertTrue(
                    "Fresh loadFile with startMs must not issue a post-load redundant seekTo",
                    retryHandle.seekCalls.isEmpty(),
                )
            } finally {
                adapter.release()
                scope.cancel()
                exec.shutdownNow()
            }
        }

    @Test
    fun remotePrecacheWaitsPastStartupWindowBeforeExtractingNextTrack() =
        runBlocking {
            val exec = Executors.newSingleThreadExecutor()
            val scope = CoroutineScope(SupervisorJob() + exec.asCoroutineDispatcher())
            val extractedIds = CopyOnWriteArrayList<String>()
            val adapter =
                MpvPlayerAdapter(
                    coroutineScope = scope,
                    dataStoreManager = fakeDataStore(),
                    streamRepository =
                        fakeStreamRepo { id ->
                            extractedIds += id
                            "https://example.com/$id.m4a"
                        },
                    playerFactory = { _, _, _ -> FakeHandle() },
                    precacheStartupDelayMs = 600L,
                )
            try {
                adapter.setMediaItem(track("cur0"), playWhenReady = true)
                adapter.addMediaItem(track("next1"))
                delay(250L)
                assertFalse(
                    "Next track must not be precached during the current track's startup window",
                    extractedIds.contains("next1"),
                )
                delay(650L)
                assertTrue(
                    "Next track should precache once startup window has elapsed",
                    extractedIds.contains("next1"),
                )
            } finally {
                adapter.release()
                scope.cancel()
                exec.shutdownNow()
            }
        }

    @Test
    fun seekToPreviousToZeroResetsStallWatchdogWatermark() =
        runBlocking {
            val exec = Executors.newSingleThreadExecutor()
            val scope = CoroutineScope(SupervisorJob() + exec.asCoroutineDispatcher())
            val createdHandles = CopyOnWriteArrayList<FakeHandle>()
            val adapter =
                MpvPlayerAdapter(
                    coroutineScope = scope,
                    dataStoreManager = fakeDataStore(),
                    streamRepository = fakeStreamRepo { id -> "https://example.com/$id.m4a" },
                    playerFactory = { _, _, _ -> FakeHandle().also { createdHandles += it } },
                    bufferingStallTimeoutMs = 200L,
                )
            try {
                adapter.setMediaItem(track("rewindTrack"), playWhenReady = true)
                delay(250L)
                val h = createdHandles.first()
                h.length = 180_000L
                h.time = 45_000L
                h.listener?.playing(h)
                h.listener?.timeChanged(h, 45_000L)
                delay(60L)

                // Rewind to 0 via seekToPrevious (> 3s rule)
                adapter.seekToPrevious()
                delay(80L)
                assertEquals(0L, adapter.currentPosition)

                // Buffering arrives at 4s, then playback advances to 5s -> must NOT trigger stall reload
                h.time = 4_000L
                h.listener?.buffering(h, 20f)
                delay(80L)
                h.time = 5_000L
                h.listener?.timeChanged(h, 5_000L)
                delay(80L)
                h.time = 6_000L
                h.listener?.timeChanged(h, 6_000L)
                delay(150L)

                assertEquals("Advancing playback after rewind must not trigger stall reload", 1, createdHandles.size)
            } finally {
                adapter.release()
                scope.cancel()
                exec.shutdownNow()
            }
        }
}

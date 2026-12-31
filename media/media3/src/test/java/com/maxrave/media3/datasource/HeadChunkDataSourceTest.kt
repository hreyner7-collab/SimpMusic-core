package com.maxrave.media3.datasource

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import com.maxrave.domain.data.player.HeadChunkCache
import com.maxrave.media3.di.applyStreamRequestHeaders
import com.maxrave.media3.di.extractItagQueryParam
import com.maxrave.media3.di.streamOriginRefererForUrl
import com.maxrave.media3.di.stripConflictingRangeQuery
import com.maxrave.media3.di.userAgentForStreamUrl
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@UnstableApi
class HeadChunkDataSourceTest {
    @After
    fun tearDown() {
        HeadChunkCache.clear()
        ForbiddenStreamUrlTracker.clear()
        ForbiddenStreamUrlTracker.clockMs = { System.currentTimeMillis() }
    }

    @Test
    fun boundedSubrangeClampsToActualTotalLengthAndServesRamHeadPrefix() {
        val window =
            computeHeadChunkWindow(
                position = 0L,
                requestedLength = 5L * 1024L * 1024L,
                headSize = 131_072,
                totalLength = 3_800_000L,
            )
        assertEquals(3_800_000L, window.resolvedLength)
        assertEquals(131_072L, window.headEndPos)
    }

    @Test
    fun unboundedExternalCdnStreamReturnsKnownTotalLengthAndFullHeadSlice() {
        val window =
            computeHeadChunkWindow(
                position = 0L,
                requestedLength = C.LENGTH_UNSET.toLong(),
                headSize = 131_072,
                totalLength = 8_420_000L,
            )
        assertEquals(8_420_000L, window.resolvedLength)
        assertEquals(131_072L, window.headEndPos)
    }

    @Test
    fun shortFileSmallerThanHeadChunkCompletesEntirelyInRam() {
        val window =
            computeHeadChunkWindow(
                position = 0L,
                requestedLength = C.LENGTH_UNSET.toLong(),
                headSize = 64_000,
                totalLength = 64_000L,
            )
        assertEquals(64_000L, window.resolvedLength)
        assertEquals(64_000L, window.headEndPos)
    }

    @Test
    fun midHeadOffsetServesRemainingHeadPrefixThenHandsOffAtHeadEnd() {
        val window =
            computeHeadChunkWindow(
                position = 32_768L,
                requestedLength = 200_000L,
                headSize = 131_072,
                totalLength = 4_000_000L,
            )
        assertEquals(200_000L, window.resolvedLength)
        assertEquals(131_072L, window.headEndPos)
    }

    @Test
    fun bogus128KiBTotalLengthDoesNotTruncateTrackAtHeadBoundary() {
        assertNull(sanitizeHeadTotalLength(HeadChunkCache.MAX_CHUNK_BYTES, HeadChunkCache.MAX_CHUNK_BYTES.toLong()))
        val window =
            computeHeadChunkWindow(
                position = 0L,
                requestedLength = 5L * 1024L * 1024L,
                headSize = HeadChunkCache.MAX_CHUNK_BYTES,
                totalLength = HeadChunkCache.MAX_CHUNK_BYTES.toLong(),
            )
        assertEquals(5L * 1024L * 1024L, window.resolvedLength)
        assertEquals(HeadChunkCache.MAX_CHUNK_BYTES.toLong(), window.headEndPos)
    }

    private fun readAll(session: HeadChunkStreamSession): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16_384)
        while (true) {
            val n = session.read(buf, 0, buf.size)
            if (n == C.RESULT_END_OF_INPUT) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private class FakeHttp403Exception : IOException("HTTP 403 Forbidden")

    private class FakeTailSliceStream(
        private val payload: ByteArray,
        private val failOpenOnce: AtomicInteger = AtomicInteger(0),
        private val truncateAfterBytes: AtomicInteger = AtomicInteger(-1),
        private val failWith403: Boolean = false,
        private val openDelayMs: Long = 0L,
        private val onOpenLatch: CountDownLatch? = null,
        private val onCloseLatch: CountDownLatch? = null,
        private val closeCounter: AtomicInteger? = null,
        private val bytesReadThreshold: Int = Int.MAX_VALUE,
        private val onBytesReadThresholdLatch: CountDownLatch? = null,
        private val throwReadIoAfterBytes: AtomicInteger = AtomicInteger(-1),
    ) : TailSliceStream {
        private var pos = 0
        private var remaining = 0
        private var limitThisOpen = Int.MAX_VALUE
        private var totalReadThisOpen = 0
        private var throwAfterThisOpen = Int.MAX_VALUE
        private var closed = false
        override val uri: Uri? = null
        override val responseHeaders: Map<String, List<String>> = emptyMap()

        override fun open(
            position: Long,
            length: Long,
        ): Long {
            if (openDelayMs > 0L) {
                try {
                    Thread.sleep(openDelayMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Interrupted during open")
                }
            }
            if (failWith403) {
                throw FakeHttp403Exception()
            }
            if (failOpenOnce.getAndDecrement() > 0) {
                throw IOException("Transient keep-alive reset on tail open")
            }
            pos = position.toInt()
            val available = (payload.size - pos).coerceAtLeast(0)
            remaining =
                if (length != C.LENGTH_UNSET.toLong()) {
                    minOf(available, length.toInt())
                } else {
                    available
                }
            val trunc = truncateAfterBytes.getAndSet(-1)
            limitThisOpen = if (trunc >= 0) trunc else Int.MAX_VALUE
            val throwAfter = throwReadIoAfterBytes.getAndSet(-1)
            throwAfterThisOpen = if (throwAfter >= 0) throwAfter else Int.MAX_VALUE
            totalReadThisOpen = 0
            onOpenLatch?.countDown()
            return remaining.toLong()
        }

        override fun read(
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int {
            if (closed) return C.RESULT_END_OF_INPUT
            if (totalReadThisOpen >= throwAfterThisOpen) {
                throw IOException("Simulated mid-tail socket reset")
            }
            if (remaining <= 0 || limitThisOpen <= 0) return C.RESULT_END_OF_INPUT
            val maxBeforeThrow = (throwAfterThisOpen - totalReadThisOpen).coerceAtLeast(1)
            val toRead = minOf(length, remaining, limitThisOpen, maxBeforeThrow)
            System.arraycopy(payload, pos, buffer, offset, toRead)
            pos += toRead
            remaining -= toRead
            limitThisOpen -= toRead
            totalReadThisOpen += toRead
            if (totalReadThisOpen >= bytesReadThreshold) {
                onBytesReadThresholdLatch?.countDown()
            }
            return toRead
        }

        override fun close() {
            if (!closed) {
                closed = true
                closeCounter?.incrementAndGet()
                onCloseLatch?.countDown()
            }
        }
    }

    @Test
    fun tailHandoffRecoversFromTransientOpenErrorAndPrematureMidTailEof() {
        val payload = ByteArray(300_000) { i -> ((i * 17 + 3) and 0xFF).toByte() }
        val url = "https://rr1---sn-test.googlevideo.com/videoplayback?c=VISIONOS&itag=140"
        HeadChunkCache.put(
            url = url,
            bytes = payload.copyOfRange(0, HeadChunkCache.MAX_CHUNK_BYTES),
            totalLength = payload.size.toLong(),
        )

        val failOpenOnce = AtomicInteger(1)
        val truncateOnce = AtomicInteger(40_000)
        val upstreamOpens = AtomicInteger(0)
        val session =
            HeadChunkStreamSession(
                openTailSlice = {
                    upstreamOpens.incrementAndGet()
                    FakeTailSliceStream(
                        payload = payload,
                        failOpenOnce = failOpenOnce,
                        truncateAfterBytes = truncateOnce,
                    )
                },
            )

        val openedLen = session.open(url, position = 0L, requestedLength = 5L * 1024L * 1024L)
        assertEquals(payload.size.toLong(), openedLen)
        val received = readAll(session)
        session.close()

        assertArrayEquals(payload, received)
        // 1 failed open + 1 truncated open + 1 reconnect open = 3 upstream opens, zero failure to caller
        assertEquals(3, upstreamOpens.get())
    }

    @Test
    fun tail403EvictsPoisonedHeadChunkAndFailsFast() {
        val payload = ByteArray(262_144) { i -> (i and 0xFF).toByte() }
        val url = "https://rr2---sn-test.googlevideo.com/videoplayback?c=IOS&itag=140"
        HeadChunkCache.put(
            url = url,
            bytes = payload.copyOfRange(0, HeadChunkCache.MAX_CHUNK_BYTES),
            totalLength = payload.size.toLong(),
        )

        val upstreamOpens = AtomicInteger(0)
        val session =
            HeadChunkStreamSession(
                openTailSlice = {
                    upstreamOpens.incrementAndGet()
                    FakeTailSliceStream(payload = payload, failWith403 = true)
                },
                isNonRetryableClientError = { it is FakeHttp403Exception },
            )
        session.open(url, position = 0L, requestedLength = payload.size.toLong())
        var caught403 = false
        try {
            readAll(session)
        } catch (_: FakeHttp403Exception) {
            caught403 = true
        } finally {
            session.close()
        }
        assertTrue("Expected HTTP 403 from tail", caught403)
        assertEquals("403 must not retry tail open", 1, upstreamOpens.get())
        assertNull("Poisoned head chunk must be evicted on 403", HeadChunkCache.get(url))
    }

    @Test
    fun eagerParallelTailPrefetchOpensBeforeRamHeadFinishesAndDeliversZeroMsHandoff() {
        val payload = ByteArray(500_000) { i -> ((i * 31 + 7) and 0xFF).toByte() }
        val url = "https://rr3---sn-test.googlevideo.com/videoplayback?c=ANDROID&itag=140"
        HeadChunkCache.put(
            url = url,
            bytes = payload.copyOfRange(0, HeadChunkCache.MAX_CHUNK_BYTES),
            totalLength = payload.size.toLong(),
        )

        val openLatch = CountDownLatch(1)
        val prefetched256kLatch = CountDownLatch(1)
        val upstreamOpens = AtomicInteger(0)
        val closeCounter = AtomicInteger(0)

        val session =
            HeadChunkStreamSession(
                openTailSlice = {
                    upstreamOpens.incrementAndGet()
                    FakeTailSliceStream(
                        payload = payload,
                        openDelayMs = 80L,
                        onOpenLatch = openLatch,
                        closeCounter = closeCounter,
                        bytesReadThreshold = HeadChunkStreamSession.DEFAULT_PREFETCH_BUFFER_BYTES,
                        onBytesReadThresholdLatch = prefetched256kLatch,
                    )
                },
            )

        val openedLen = session.open(url, position = 0L, requestedLength = payload.size.toLong())
        assertEquals(payload.size.toLong(), openedLen)

        // Upstream must open and prefetch 256 KiB BEFORE the caller even finishes the RAM head!
        assertTrue("Tail upstream should open in background before RAM head is read", openLatch.await(2, TimeUnit.SECONDS))
        assertTrue(
            "Tail prefetch should buffer 256 KiB in background while RAM head is active",
            prefetched256kLatch.await(2, TimeUnit.SECONDS),
        )
        assertEquals(1, upstreamOpens.get())

        // Drain the 128 KiB RAM head first
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16_384)
        var headRead = 0
        while (headRead < HeadChunkCache.MAX_CHUNK_BYTES) {
            val toRead = minOf(buf.size, HeadChunkCache.MAX_CHUNK_BYTES - headRead)
            val n = session.read(buf, 0, toRead)
            assertTrue(n > 0)
            out.write(buf, 0, n)
            headRead += n
        }

        // First 256 KiB of tail must drain straight from RAM prefetch buffer with ~0 ms stall (< 40 ms vs 80 ms openDelay)
        val handoffStartNs = System.nanoTime()
        var tailPrefetchedRead = 0
        while (tailPrefetchedRead < HeadChunkStreamSession.DEFAULT_PREFETCH_BUFFER_BYTES) {
            val toRead = minOf(buf.size, HeadChunkStreamSession.DEFAULT_PREFETCH_BUFFER_BYTES - tailPrefetchedRead)
            val n = session.read(buf, 0, toRead)
            assertTrue(n > 0)
            out.write(buf, 0, n)
            tailPrefetchedRead += n
        }
        val handoffMs = (System.nanoTime() - handoffStartNs) / 1_000_000L
        assertTrue("Expected 0 ms pre-buffered tail handoff, took ${handoffMs}ms", handoffMs < 40L)

        // Drain the remaining tail past 256 KiB seamlessly from the same open upstream
        while (true) {
            val n = session.read(buf, 0, buf.size)
            if (n == C.RESULT_END_OF_INPUT) break
            out.write(buf, 0, n)
        }
        session.close()

        assertArrayEquals(payload, out.toByteArray())
        assertEquals("Should reuse the single prefetched upstream", 1, upstreamOpens.get())
        assertEquals("Upstream must be closed exactly once", 1, closeCounter.get())
    }

    @Test
    fun earlyCloseCancelsPrefetchAndClosesUpstreamWithZeroLeakedSockets() {
        val payload = ByteArray(500_000) { i -> (i and 0xFF).toByte() }
        val url = "https://rr4---sn-test.googlevideo.com/videoplayback?c=ANDROID&itag=140"
        HeadChunkCache.put(
            url = url,
            bytes = payload.copyOfRange(0, HeadChunkCache.MAX_CHUNK_BYTES),
            totalLength = payload.size.toLong(),
        )

        val openLatch = CountDownLatch(1)
        val closeLatch = CountDownLatch(1)
        val upstreamOpens = AtomicInteger(0)
        val closeCounter = AtomicInteger(0)

        val session =
            HeadChunkStreamSession(
                openTailSlice = {
                    upstreamOpens.incrementAndGet()
                    FakeTailSliceStream(
                        payload = payload,
                        onOpenLatch = openLatch,
                        onCloseLatch = closeLatch,
                        closeCounter = closeCounter,
                    )
                },
            )

        session.open(url, position = 0L, requestedLength = payload.size.toLong())
        assertTrue("Prefetch should have opened upstream", openLatch.await(2, TimeUnit.SECONDS))

        // Simulate fast skip: read only 4 KiB of RAM head and close immediately
        val buf = ByteArray(4_096)
        assertEquals(4_096, session.read(buf, 0, buf.size))
        session.close()

        assertTrue("Background prefetched upstream must close on early session.close()", closeLatch.await(2, TimeUnit.SECONDS))
        assertEquals("Zero leaked sockets: every opened upstream must be closed", upstreamOpens.get(), closeCounter.get())
    }

    @Test
    fun midTailReadIoErrorReconnectsSeamlesslyAfterPrefetchedBytes() {
        val payload = ByteArray(500_000) { i -> ((i * 13 + 5) and 0xFF).toByte() }
        val url = "https://rr5---sn-test.googlevideo.com/videoplayback?c=VISIONOS&itag=140"
        HeadChunkCache.put(
            url = url,
            bytes = payload.copyOfRange(0, HeadChunkCache.MAX_CHUNK_BYTES),
            totalLength = payload.size.toLong(),
        )

        val throwIoAfter = AtomicInteger(HeadChunkStreamSession.DEFAULT_PREFETCH_BUFFER_BYTES + 16_384)
        val upstreamOpens = AtomicInteger(0)
        val closeCounter = AtomicInteger(0)

        val session =
            HeadChunkStreamSession(
                openTailSlice = {
                    upstreamOpens.incrementAndGet()
                    FakeTailSliceStream(
                        payload = payload,
                        closeCounter = closeCounter,
                        throwReadIoAfterBytes = throwIoAfter,
                    )
                },
            )

        session.open(url, position = 0L, requestedLength = payload.size.toLong())
        val received = readAll(session)
        session.close()

        assertArrayEquals(payload, received)
        assertEquals("1 initial prefetched open + 1 mid-tail reconnect open = 2", 2, upstreamOpens.get())
        assertEquals("All opened upstreams must be closed", 2, closeCounter.get())
    }

    @Test
    fun interruptedTakeOverCancelsPrefetchAndThrowsInterruptedIoWithoutSharingLiveStream() {
        val payload = ByteArray(300_000) { i -> (i and 0xFF).toByte() }
        val url = "https://rr6---sn-test.googlevideo.com/videoplayback?c=ANDROID&itag=140"
        HeadChunkCache.put(
            url = url,
            bytes = payload.copyOfRange(0, HeadChunkCache.MAX_CHUNK_BYTES),
            totalLength = payload.size.toLong(),
        )

        val closeLatch = CountDownLatch(1)
        val closeCounter = AtomicInteger(0)
        val openEnteredLatch = CountDownLatch(1)

        val session =
            HeadChunkStreamSession(
                openTailSlice = {
                    object : TailSliceStream {
                        override val uri: Uri? = null
                        override val responseHeaders: Map<String, List<String>> = emptyMap()

                        override fun open(
                            position: Long,
                            length: Long,
                        ): Long {
                            openEnteredLatch.countDown()
                            try {
                                Thread.sleep(2_000L)
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                throw IOException("Interrupted during open")
                            }
                            return (payload.size - position).coerceAtLeast(0L)
                        }

                        override fun read(
                            buffer: ByteArray,
                            offset: Int,
                            length: Int,
                        ): Int = C.RESULT_END_OF_INPUT

                        override fun close() {
                            if (closeCounter.incrementAndGet() == 1) {
                                closeLatch.countDown()
                            }
                        }
                    }
                },
            )

        session.open(url, position = 0L, requestedLength = payload.size.toLong())
        assertTrue(openEnteredLatch.await(2, TimeUnit.SECONDS))

        // Drain RAM head first
        val buf = ByteArray(16_384)
        var headRead = 0
        while (headRead < HeadChunkCache.MAX_CHUNK_BYTES) {
            val n = session.read(buf, 0, minOf(buf.size, HeadChunkCache.MAX_CHUNK_BYTES - headRead))
            assertTrue(n > 0)
            headRead += n
        }

        val caughtInterruptedIo = AtomicBoolean(false)
        val readerThread =
            Thread {
                try {
                    session.read(buf, 0, buf.size)
                } catch (_: InterruptedIOException) {
                    caughtInterruptedIo.set(true)
                }
            }
        readerThread.start()
        Thread.sleep(50L)
        readerThread.interrupt()
        readerThread.join(2_000L)
        session.close()

        assertTrue("Expected InterruptedIOException when takeOver() is interrupted", caughtInterruptedIo.get())
        assertTrue("Interrupted prefetch upstream must be closed", closeLatch.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun repeatedMidTailTruncationsWithForwardProgressRecoverWithoutEof() {
        // 700 KiB payload: 128 KiB head + 572 KiB tail truncated every 96 KiB (5 truncations > old cap of 2)
        val payload = ByteArray(700_000) { i -> ((i * 29 + 11) and 0xFF).toByte() }
        val url = "https://rr7---sn-test.googlevideo.com/videoplayback?c=ANDROID&itag=140"
        HeadChunkCache.put(
            url = url,
            bytes = payload.copyOfRange(0, HeadChunkCache.MAX_CHUNK_BYTES),
            totalLength = payload.size.toLong(),
        )

        val upstreamOpens = AtomicInteger(0)
        val closeCounter = AtomicInteger(0)
        val session =
            HeadChunkStreamSession(
                openTailSlice = {
                    upstreamOpens.incrementAndGet()
                    // Truncate every upstream open after 96 KiB (forces 5+ reconnects across the 572 KiB tail)
                    FakeTailSliceStream(
                        payload = payload,
                        truncateAfterBytes = AtomicInteger(96 * 1024),
                        closeCounter = closeCounter,
                    )
                },
                prefetchBufferBytes = 0,
            )

        session.open(url, position = 0L, requestedLength = payload.size.toLong())
        val received = readAll(session)
        session.close()

        assertArrayEquals(payload, received)
        assertTrue("Expected >= 6 upstream opens across 96 KiB truncated slices, got ${upstreamOpens.get()}", upstreamOpens.get() >= 6)
        assertEquals("Every opened upstream must be closed", upstreamOpens.get(), closeCounter.get())
    }

    @Test
    fun tail403DuringRamHeadFailsFastMarksForbiddenAndStopsDrainingHead() {
        val payload = ByteArray(262_144) { i -> (i and 0xFF).toByte() }
        val url = "https://rr8---sn-test.googlevideo.com/videoplayback?c=VISIONOS&itag=140&cpn=abc123"
        HeadChunkCache.put(
            url = url,
            bytes = payload.copyOfRange(0, HeadChunkCache.MAX_CHUNK_BYTES),
            totalLength = payload.size.toLong(),
        )

        val forbiddenLatch = CountDownLatch(1)
        val session =
            HeadChunkStreamSession(
                openTailSlice = { FakeTailSliceStream(payload = payload, failWith403 = true) },
                isNonRetryableClientError = { it is FakeHttp403Exception },
                onNonRetryableHttpError = { failedUrl ->
                    ForbiddenStreamUrlTracker.markForbidden(failedUrl)
                    forbiddenLatch.countDown()
                },
            )

        session.open(url, position = 0L, requestedLength = payload.size.toLong())
        assertTrue("Background tail 403 must immediately notify tracker", forbiddenLatch.await(2, TimeUnit.SECONDS))
        assertTrue("URL must be marked forbidden immediately", ForbiddenStreamUrlTracker.isForbidden(url))
        assertNull("Head chunk must be evicted immediately on background tail 403", HeadChunkCache.get(url))

        val buf = ByteArray(4_096)
        var caught403 = false
        try {
            // Very first read must fail fast instead of draining 128 KiB of doomed RAM head
            session.read(buf, 0, buf.size)
        } catch (_: FakeHttp403Exception) {
            caught403 = true
        } finally {
            session.close()
        }
        assertTrue("Expected immediate FakeHttp403Exception on first read after tail 403", caught403)
    }

    @Test
    fun forbiddenStreamUrlTrackerNormalizesDynamicParamsAndRespectsTtl() {
        var fakeNow = 1_000_000L
        ForbiddenStreamUrlTracker.clockMs = { fakeNow }

        val rawUrl = "https://rr1---sn-test.googlevideo.com/videoplayback?expire=9999999999&c=VISIONOS&itag=140&cpn=xyz&range=0-131071"
        val cleanUrl = "https://rr1---sn-test.googlevideo.com/videoplayback?expire=9999999999&c=VISIONOS&itag=140"

        ForbiddenStreamUrlTracker.markForbidden(rawUrl, ttlMs = 60_000L)
        assertTrue(ForbiddenStreamUrlTracker.isForbidden(rawUrl))
        assertTrue("Normalized URL without cpn/range must match", ForbiddenStreamUrlTracker.isForbidden(cleanUrl))

        fakeNow += 60_001L
        assertFalse("Entry must expire after TTL", ForbiddenStreamUrlTracker.isForbidden(cleanUrl))
    }

    @Test
    fun streamHeadersMatchYouTubeClientAndStripCookiesOnGooglevideo() {
        val visionosUrl = "https://rr1---sn-test.googlevideo.com/videoplayback?C=visionos&itag=140"
        assertTrue(userAgentForStreamUrl(visionosUrl).startsWith("com.google.visionos.youtube/"))
        assertNull(streamOriginRefererForUrl(visionosUrl))

        val visionosReq =
            applyStreamRequestHeaders(
                Request
                    .Builder()
                    .url(visionosUrl)
                    .header("Cookie", "SID=secret")
                    .header("Origin", "https://music.youtube.com")
                    .header("Referer", "https://music.youtube.com/")
                    .build(),
            )
        assertEquals(userAgentForStreamUrl(visionosUrl), visionosReq.header("User-Agent"))
        assertNull("Native googlevideo request must strip Cookie", visionosReq.header("Cookie"))
        assertNull("Native googlevideo request must strip Origin", visionosReq.header("Origin"))
        assertNull("Native googlevideo request must strip Referer", visionosReq.header("Referer"))

        val webRemixUrl = "https://rr1---sn-test.googlevideo.com/videoplayback?c=WEB_REMIX&itag=251"
        val webRemixReq =
            applyStreamRequestHeaders(
                Request
                    .Builder()
                    .url(webRemixUrl)
                    .header("Cookie", "SID=secret")
                    .build(),
            )
        assertEquals("https://music.youtube.com", webRemixReq.header("Origin"))
        assertEquals("https://music.youtube.com/", webRemixReq.header("Referer"))
        assertNull("Web googlevideo request must still strip Cookie", webRemixReq.header("Cookie"))

        val externalUrl = "https://cdn.example.com/audio.mp4"
        val externalReq =
            applyStreamRequestHeaders(
                Request
                    .Builder()
                    .url(externalUrl)
                    .header("Cookie", "session=keep")
                    .build(),
            )
        assertEquals("session=keep", externalReq.header("Cookie"))
    }

    @Test
    fun stripConflictingRangeQueryRemovesMultipleAndCaseInsensitiveParams() {
        val multi = "https://rr1---sn-test.googlevideo.com/videoplayback?range=0-100&c=VISIONOS&RANGE=101-200&itag=140"
        assertEquals(
            "https://rr1---sn-test.googlevideo.com/videoplayback?c=VISIONOS&itag=140",
            stripConflictingRangeQuery(multi),
        )
        val hls = "https://manifest.googlevideo.com/api/manifest/hls_playlist/index.m3u8?range=0-100"
        assertEquals(hls, stripConflictingRangeQuery(hls))
        assertEquals(140, extractItagQueryParam(multi))
        assertEquals(251, extractItagQueryParam("https://rr1---sn-test.googlevideo.com/videoplayback?ITAG=251"))
        assertNull(extractItagQueryParam("https://cdn.example.com/track.mp3"))
    }
}

package com.simpmusic.media_jvm.cache

import com.maxrave.domain.data.player.HeadChunkCache
import com.simpmusic.nativeaudio.RustAudioBridge
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class HeadChunkLoopbackProxyTest {
    @After
    fun tearDown() {
        HeadChunkCache.clear()
    }

    @Test
    fun servesRamHeadThenStreamsTailByteForByteAndSupportsRangeSeekAndAuthGuard() {
        val fullPayload = ByteArray(100_000) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        val upstreamRequests = AtomicInteger(0)
        val rangeHeadersSeen = mutableListOf<String?>()

        val upstream = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        upstream.createContext("/audio.webm") { ex ->
            upstreamRequests.incrementAndGet()
            val range = ex.requestHeaders.getFirst("Range")
            synchronized(rangeHeadersSeen) { rangeHeadersSeen += range }
            val parsed = HeadChunkLoopbackProxy.parseByteRange(range)
            if (parsed != null) {
                val start = parsed.first.toInt()
                val end = (parsed.second?.toInt() ?: (fullPayload.size - 1)).coerceAtMost(fullPayload.size - 1)
                val slice = fullPayload.copyOfRange(start, end + 1)
                ex.responseHeaders.add("Content-Range", "bytes $start-$end/${fullPayload.size}")
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                ex.sendResponseHeaders(206, slice.size.toLong())
                if (ex.requestMethod != "HEAD") {
                    ex.responseBody.use { it.write(slice) }
                } else {
                    ex.responseBody.close()
                }
            } else {
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                ex.sendResponseHeaders(200, fullPayload.size.toLong())
                if (ex.requestMethod != "HEAD") {
                    ex.responseBody.use { it.write(fullPayload) }
                } else {
                    ex.responseBody.close()
                }
            }
        }
        upstream.start()

        val proxy = HeadChunkLoopbackProxy()
        try {
            val upstreamUrl = "http://127.0.0.1:${upstream.address.port}/audio.webm?itag=251"
            val headBytes = fullPayload.copyOfRange(0, 32_768)
            HeadChunkCache.put(upstreamUrl, headBytes, totalLength = fullPayload.size.toLong())

            val proxiedUrl = proxy.wrapUrl(upstreamUrl, "SimpTest/1.0")
            assertTrue(proxiedUrl.startsWith("http://127.0.0.1:"))

            // 1. HEAD answers straight from HeadChunkCache with ZERO upstream hits
            val headConn = (URL(proxiedUrl).openConnection() as HttpURLConnection).apply { requestMethod = "HEAD" }
            assertEquals(200, headConn.responseCode)
            assertEquals(fullPayload.size.toLong(), headConn.contentLengthLong)
            headConn.disconnect()
            assertEquals("HEAD should not hit upstream when head chunk is cached", 0, upstreamRequests.get())

            // 2. Full GET delivers bytes 0..32767 from RAM + streams 32768..99999 from upstream
            val getConn = URL(proxiedUrl).openConnection() as HttpURLConnection
            assertEquals(200, getConn.responseCode)
            val received = getConn.inputStream.use { it.readBytes() }
            getConn.disconnect()
            assertArrayEquals(fullPayload, received)
            assertEquals(1, upstreamRequests.get())
            assertEquals("bytes=32768-99999", rangeHeadersSeen.first())

            // 3. Range seek past head streams exact requested slice
            val seekConn =
                (URL(proxiedUrl).openConnection() as HttpURLConnection).apply {
                    setRequestProperty("Range", "bytes=60000-69999")
                }
            assertEquals(206, seekConn.responseCode)
            val seekSlice = seekConn.inputStream.use { it.readBytes() }
            seekConn.disconnect()
            assertArrayEquals(fullPayload.copyOfRange(60_000, 70_000), seekSlice)

            // 4. Unauthorized request with wrong token is rejected with 403
            val badUrl = proxiedUrl.replace(Regex("/[0-9a-f]{32}/"), "/00000000000000000000000000000000/")
            val badConn = URL(badUrl).openConnection() as HttpURLConnection
            assertEquals(403, badConn.responseCode)
            badConn.disconnect()
        } finally {
            proxy.close()
            upstream.stop(0)
        }
    }

    @Test
    fun tailHandoffAt128KiBRetriesTransient503AndCompletesFullPayload() {
        val fullPayload = ByteArray(262_144) { idx -> ((idx * 19 + 5) and 0xFF).toByte() }
        val upstreamRequests = AtomicInteger(0)

        val upstream = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        upstream.createContext("/track.m4a") { ex ->
            val attempt = upstreamRequests.incrementAndGet()
            if (attempt == 1) {
                // Simulate transient 503 on first tail request at byte 131,072
                ex.sendResponseHeaders(503, 0)
                ex.responseBody.close()
                return@createContext
            }
            val parsed = HeadChunkLoopbackProxy.parseByteRange(ex.requestHeaders.getFirst("Range"))
            val start = parsed?.first?.toInt() ?: 0
            val end = (parsed?.second?.toInt() ?: (fullPayload.size - 1)).coerceAtMost(fullPayload.size - 1)
            val slice = fullPayload.copyOfRange(start, end + 1)
            ex.responseHeaders.add("Content-Range", "bytes $start-$end/${fullPayload.size}")
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            ex.sendResponseHeaders(206, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
        }
        upstream.start()

        val proxy = HeadChunkLoopbackProxy(preferNativeRust = false)
        try {
            val upstreamUrl = "http://127.0.0.1:${upstream.address.port}/track.m4a?c=VISIONOS&itag=140"
            HeadChunkCache.put(
                upstreamUrl,
                fullPayload.copyOfRange(0, HeadChunkCache.MAX_CHUNK_BYTES),
                totalLength = fullPayload.size.toLong(),
            )

            val proxiedUrl = proxy.wrapUrl(upstreamUrl, "com.google.visionos.youtube/1.04")
            val conn = URL(proxiedUrl).openConnection() as HttpURLConnection
            assertEquals(200, conn.responseCode)
            val received = conn.inputStream.use { it.readBytes() }
            conn.disconnect()

            assertArrayEquals(fullPayload, received)
            assertEquals(2, upstreamRequests.get())
        } finally {
            proxy.close()
            upstream.stop(0)
        }
    }

    @Test
    fun bogus128KiBTotalLengthStillStreamsTailPast128KiB() {
        val fullPayload = ByteArray(220_000) { idx -> ((idx * 13 + 1) and 0xFF).toByte() }
        val upstream = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        upstream.createContext("/bogus.m4a") { ex ->
            val parsed = HeadChunkLoopbackProxy.parseByteRange(ex.requestHeaders.getFirst("Range"))
            val start = parsed?.first?.toInt() ?: 0
            val end = (parsed?.second?.toInt() ?: (fullPayload.size - 1)).coerceAtMost(fullPayload.size - 1)
            val slice = fullPayload.copyOfRange(start, end + 1)
            ex.responseHeaders.add("Content-Range", "bytes $start-$end/${fullPayload.size}")
            ex.sendResponseHeaders(206, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
        }
        upstream.start()

        val proxy = HeadChunkLoopbackProxy(preferNativeRust = false)
        try {
            val upstreamUrl = "http://127.0.0.1:${upstream.address.port}/bogus.m4a?c=IOS&itag=140"
            // Simulate broken probe that stored 131_072 as totalLength
            HeadChunkCache.put(
                upstreamUrl,
                fullPayload.copyOfRange(0, HeadChunkCache.MAX_CHUNK_BYTES),
                totalLength = HeadChunkCache.MAX_CHUNK_BYTES.toLong(),
            )
            val proxiedUrl = proxy.wrapUrl(upstreamUrl, "com.google.ios.youtube/20.10.4")
            val conn = URL(proxiedUrl).openConnection() as HttpURLConnection
            assertEquals(200, conn.responseCode)
            val received = conn.inputStream.use { it.readBytes() }
            conn.disconnect()
            assertArrayEquals(fullPayload, received)
        } finally {
            proxy.close()
            upstream.stop(0)
        }
    }

    @Test
    fun eagerParallelTailPrefetchOpensUpstreamBeforeRamHeadFinishesAndDeliversExactBytes() {
        val fullPayload = ByteArray(262_144) { idx -> ((idx * 29 + 11) and 0xFF).toByte() }
        val upstreamStartedLatch = CountDownLatch(1)
        val seenRange = AtomicReference<String?>(null)

        val upstream = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        upstream.createContext("/eager.m4a") { ex ->
            val range = ex.requestHeaders.getFirst("Range")
            seenRange.set(range)
            upstreamStartedLatch.countDown()
            val parsed = HeadChunkLoopbackProxy.parseByteRange(range)
            val start = parsed?.first?.toInt() ?: 0
            val end = (parsed?.second?.toInt() ?: (fullPayload.size - 1)).coerceAtMost(fullPayload.size - 1)
            val slice = fullPayload.copyOfRange(start, end + 1)
            ex.responseHeaders.add("Content-Range", "bytes $start-$end/${fullPayload.size}")
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            ex.sendResponseHeaders(206, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
        }
        upstream.start()

        val proxy = HeadChunkLoopbackProxy(preferNativeRust = false)
        try {
            val upstreamUrl = "http://127.0.0.1:${upstream.address.port}/eager.m4a?itag=140"
            HeadChunkCache.put(
                upstreamUrl,
                fullPayload.copyOfRange(0, HeadChunkCache.MAX_CHUNK_BYTES),
                totalLength = fullPayload.size.toLong(),
            )
            val proxiedUrl = proxy.wrapUrl(upstreamUrl, "SimpTest/1.0", videoId = "vidEager123")
            val conn = URL(proxiedUrl).openConnection() as HttpURLConnection
            assertEquals(200, conn.responseCode)

            val received = ByteArrayOutputStream(fullPayload.size)
            conn.inputStream.use { input ->
                // Read only the first 1 KiB (well inside the 128 KiB RAM head)
                val firstChunk = ByteArray(1024)
                var readHead = 0
                while (readHead < firstChunk.size) {
                    val n = input.read(firstChunk, readHead, firstChunk.size - readHead)
                    assertTrue(n > 0)
                    readHead += n
                }
                received.write(firstChunk, 0, readHead)

                // Upstream tail connection must ALREADY be open in parallel before byte 131,072!
                assertTrue(
                    "Expected eager parallel tail prefetch to hit upstream before RAM head finished",
                    upstreamStartedLatch.await(2, TimeUnit.SECONDS),
                )
                assertEquals("bytes=${HeadChunkCache.MAX_CHUNK_BYTES}-${fullPayload.size - 1}", seenRange.get())

                // Drain the rest of the stream and verify byte-for-byte integrity
                val rest = input.readBytes()
                received.write(rest)
            }
            conn.disconnect()
            assertArrayEquals(fullPayload, received.toByteArray())
        } finally {
            proxy.close()
            upstream.stop(0)
        }
    }

    @Test
    fun wrapUrlPlumbsVideoIdIntoKotlinTargetAndRustBridgeSafely() {
        val proxy = HeadChunkLoopbackProxy(preferNativeRust = false)
        try {
            val url = "https://rr1---sn-test.googlevideo.com/videoplayback?itag=251"
            val proxied = proxy.wrapUrl(url, "SimpTest/1.0", videoId = "dQw4w9WgXcQ")
            assertTrue(proxied.startsWith("http://127.0.0.1:"))
            assertEquals("dQw4w9WgXcQ", proxy.registeredVideoIdForTest(proxied))

            // Must safely fall back to nativeWrapUrl (or null if DLL absent) without throwing UnsatisfiedLinkError
            val nativeWrapped = RustAudioBridge.wrapUrl(url, "SimpTest/1.0", videoId = "dQw4w9WgXcQ")
            if (RustAudioBridge.isAvailable) {
                assertTrue(
                    "Expected native wrapped localhost URL when Rust DLL is available",
                    nativeWrapped != null && nativeWrapped.startsWith("http://127.0.0.1:"),
                )
            }
        } finally {
            proxy.close()
        }
    }

    @Test
    fun largeTailStreamsIn2MiBWindowsAndDeliversExactBytes() {
        val totalSize = 4_500_000 // 4.5 MB (> 2 MiB window)
        val fullPayload = ByteArray(totalSize) { idx -> ((idx * 37 + 13) and 0xFF).toByte() }
        val rangeHeadersSeen = mutableListOf<String?>()

        val upstream = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        upstream.createContext("/large.m4a") { ex ->
            val range = ex.requestHeaders.getFirst("Range")
            synchronized(rangeHeadersSeen) { rangeHeadersSeen += range }
            val parsed = HeadChunkLoopbackProxy.parseByteRange(range)
            val start = parsed?.first?.toInt() ?: 0
            val end = (parsed?.second?.toInt() ?: (fullPayload.size - 1)).coerceAtMost(fullPayload.size - 1)
            val slice = fullPayload.copyOfRange(start, end + 1)
            ex.responseHeaders.add("Content-Range", "bytes $start-$end/${fullPayload.size}")
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            ex.sendResponseHeaders(206, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
        }
        upstream.start()

        val proxy = HeadChunkLoopbackProxy(preferNativeRust = false)
        try {
            val upstreamUrl = "http://127.0.0.1:${upstream.address.port}/large.m4a?itag=140"
            HeadChunkCache.put(
                upstreamUrl,
                fullPayload.copyOfRange(0, HeadChunkCache.MAX_CHUNK_BYTES),
                totalLength = fullPayload.size.toLong(),
            )
            val proxiedUrl = proxy.wrapUrl(upstreamUrl, "SimpTest/1.0")
            val conn = URL(proxiedUrl).openConnection() as HttpURLConnection
            assertEquals(200, conn.responseCode)
            val received = conn.inputStream.use { it.readBytes() }
            conn.disconnect()

            assertArrayEquals(fullPayload, received)
            // Tail is 4,500,000 - 131,072 = 4,368,928 bytes -> requires 3 windows of <= 2 MiB each
            assertEquals("Expected 3 windowed upstream Range requests", 3, rangeHeadersSeen.size)
            for (hdr in rangeHeadersSeen) {
                val parsed = HeadChunkLoopbackProxy.parseByteRange(hdr)!!
                val span = parsed.second!! - parsed.first + 1L
                assertTrue("Window span $span exceeded 2 MiB cap", span <= 2L * 1024L * 1024L)
            }
        } finally {
            proxy.close()
            upstream.stop(0)
        }
    }
}

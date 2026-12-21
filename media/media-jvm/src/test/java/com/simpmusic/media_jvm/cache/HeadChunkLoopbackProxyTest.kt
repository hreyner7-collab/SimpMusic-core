package com.simpmusic.media_jvm.cache

import com.maxrave.domain.data.player.HeadChunkCache
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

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
}

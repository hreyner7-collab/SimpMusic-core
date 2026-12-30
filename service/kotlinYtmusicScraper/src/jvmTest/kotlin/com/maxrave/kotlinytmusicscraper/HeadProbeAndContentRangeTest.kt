package com.maxrave.kotlinytmusicscraper

import com.maxrave.domain.data.player.HeadChunkCache
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HeadProbeAndContentRangeTest {
    @AfterTest
    fun tearDown() {
        HeadChunkCache.clear()
    }

    @Test
    fun probeCapturesFull128KiBHeadChunkOn206AndSkipsCacheOn200OrBadRange() =
        runBlocking {
            val payload = ByteArray(200_000) { i -> ((i * 31) and 0x7F).toByte() }
            // Set WebM EBML header magic bytes at offset 0
            payload[0] = 0x1A
            payload[1] = 0x45
            payload[2] = 0xDF.toByte()
            payload[3] = 0xA3.toByte()

            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            var seenRangeHeader: String? = null
            server.createContext("/ok206") { ex ->
                seenRangeHeader = ex.requestHeaders.getFirst("Range")
                val sliceLen = HeadChunkCache.MAX_CHUNK_BYTES
                ex.responseHeaders.add("Content-Type", "audio/webm")
                ex.responseHeaders.add("Content-Range", "bytes 0-${sliceLen - 1}/4000000")
                ex.sendResponseHeaders(206, sliceLen.toLong())
                ex.responseBody.use { it.write(payload, 0, sliceLen) }
            }
            server.createContext("/ok200") { ex ->
                ex.responseHeaders.add("Content-Type", "audio/webm")
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
            server.createContext("/badOffset206") { ex ->
                val sliceLen = 1024
                ex.responseHeaders.add("Content-Type", "audio/webm")
                ex.responseHeaders.add("Content-Range", "bytes 100-${100 + sliceLen - 1}/4000000")
                ex.sendResponseHeaders(206, sliceLen.toLong())
                ex.responseBody.use { it.write(payload, 100, sliceLen) }
            }
            server.createContext("/htmlError") { ex ->
                val html = ("<html><body>403 Forbidden</body></html>" + " ".repeat(128)).toByteArray()
                ex.responseHeaders.add("Content-Type", "text/html")
                ex.sendResponseHeaders(200, html.size.toLong())
                ex.responseBody.use { it.write(html) }
            }
            server.start()
            try {
                val base = "http://127.0.0.1:${server.address.port}"
                val yt = Ytmusic()

                // 1. HTTP 206 from byte 0: must request full 128 KiB and populate HeadChunkCache
                val res206 = yt.probeAndCaptureHeadChunk("$base/ok206")
                assertNotNull(res206)
                assertEquals("bytes=0-${HeadChunkCache.MAX_CHUNK_BYTES - 1}", seenRangeHeader)
                assertEquals(HeadChunkCache.MAX_CHUNK_BYTES, res206.first.size)
                assertEquals(4_000_000L, res206.second)
                val cached206 = HeadChunkCache.get("$base/ok206")
                assertNotNull(cached206, "HTTP 206 from byte 0 must populate HeadChunkCache")
                assertEquals(HeadChunkCache.MAX_CHUNK_BYTES, cached206.bytes.size)
                assertEquals(4_000_000L, cached206.totalLength)

                // 2. HTTP 200 (server ignored Range): probe succeeds for test403Error, but MUST NOT pollute HeadChunkCache
                val res200 = yt.probeAndCaptureHeadChunk("$base/ok200")
                assertNotNull(res200, "Valid audio 200 OK should still succeed for reachability probe")
                assertNull(HeadChunkCache.get("$base/ok200"), "HTTP 200 must NOT pollute HeadChunkCache")

                // 3. HTTP 206 with non-zero start byte: MUST NOT pollute HeadChunkCache
                val resBadOffset = yt.probeAndCaptureHeadChunk("$base/badOffset206")
                assertNotNull(resBadOffset)
                assertNull(HeadChunkCache.get("$base/badOffset206"), "Non-byte-0 Content-Range must NOT pollute HeadChunkCache")

                // 4. HTML error body: probe returns null and HeadChunkCache stays empty
                val resHtml = yt.probeAndCaptureHeadChunk("$base/htmlError")
                assertNull(resHtml)
                assertNull(HeadChunkCache.get("$base/htmlError"))
                assertTrue(HeadChunkCache.totalBufferedBytes() == HeadChunkCache.MAX_CHUNK_BYTES)

                // 5. is403Url check must NEVER re-populate HeadChunkCache after eviction
                HeadChunkCache.remove("$base/ok206")
                assertNull(HeadChunkCache.get("$base/ok206"))
                assertEquals(false, yt.is403Url("$base/ok206"))
                assertNull(HeadChunkCache.get("$base/ok206"), "is403Url must never re-cache evicted URLs")
            } finally {
                server.stop(0)
            }
        }
}

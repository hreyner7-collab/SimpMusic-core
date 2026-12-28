package com.maxrave.media3.datasource

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import com.maxrave.domain.data.player.HeadChunkCache
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@UnstableApi
class HeadChunkDataSourceTest {
    @After
    fun tearDown() {
        HeadChunkCache.clear()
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
    ) : TailSliceStream {
        private var pos = 0
        private var remaining = 0
        private var limitThisOpen = Int.MAX_VALUE
        override val uri: Uri? = null
        override val responseHeaders: Map<String, List<String>> = emptyMap()

        override fun open(
            position: Long,
            length: Long,
        ): Long {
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
            return remaining.toLong()
        }

        override fun read(
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int {
            if (remaining <= 0 || limitThisOpen <= 0) return C.RESULT_END_OF_INPUT
            val toRead = minOf(length, remaining, limitThisOpen)
            System.arraycopy(payload, pos, buffer, offset, toRead)
            pos += toRead
            remaining -= toRead
            limitThisOpen -= toRead
            return toRead
        }

        override fun close() {}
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
}

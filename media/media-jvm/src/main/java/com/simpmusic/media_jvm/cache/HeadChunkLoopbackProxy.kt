package com.simpmusic.media_jvm.cache

import com.maxrave.domain.data.player.HeadChunkCache
import com.maxrave.ktorext.FastOkHttpPool
import com.maxrave.logger.Logger
import com.simpmusic.nativeaudio.RustAudioBridge
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

private const val TAG = "HeadChunkLoopbackProxy"

/**
 * Localhost-only (`127.0.0.1`) zero-wait streaming proxy for Desktop `libmpv` playback.
 *
 * Eliminates two PC startup bottlenecks simultaneously:
 * 1. Serves bytes `0..N` (the verified audio head captured during stream resolution) directly
 *    from [HeadChunkCache] in RAM at <1 ms latency so FFmpeg/libmpv demuxes and begins audio
 *    output immediately without re-downloading byte `0`.
 * 2. Streams bytes `N..EOF` (and seeks via HTTP `Range`) over [FastOkHttpPool.sharedStreamClient],
 *    reusing the already-warm HTTP/2 + TLS 1.3 socket and RAM DNS cache instead of forcing
 *    libmpv/FFmpeg to open a brand-new cold TLS connection to `googlevideo.com` on every track.
 *
 * Security: binds strictly to loopback (`127.0.0.1`), requires a 128-bit per-instance random
 * path token, and only serves URLs explicitly registered by the player.
 */
class HeadChunkLoopbackProxy(
    private val httpClient: OkHttpClient = FastOkHttpPool.sharedStreamClient,
    private val preferNativeRust: Boolean = true,
) : Closeable {
    private data class Target(
        val upstreamUrl: String,
        val userAgent: String,
        val videoId: String? = null,
    )

    private sealed class TailChunk {
        class Data(
            val bytes: ByteArray,
            val length: Int,
        ) : TailChunk()

        object Eof : TailChunk()

        class Failure(
            val error: IOException,
        ) : TailChunk()
    }

    private class EagerTailPrefetch(
        val queue: ArrayBlockingQueue<TailChunk>,
        val cancelled: AtomicBoolean,
        val activeCall: AtomicReference<Call?>,
        val future: Future<*>,
    ) {
        fun cancel() {
            cancelled.set(true)
            activeCall.getAndSet(null)?.cancel()
            future.cancel(true)
            queue.clear()
        }
    }

    private val token: String =
        ByteArray(16)
            .also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private val seq = AtomicLong(0L)
    private val targetsLock = Any()
    private val targets =
        object : LinkedHashMap<String, Target>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Target>?): Boolean = size > 64
        }

    private val serverLock = Any()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var closed: Boolean = false

    private val workers =
        ThreadPoolExecutor(
            0,
            16,
            30L,
            TimeUnit.SECONDS,
            SynchronousQueue(),
            { r ->
                Thread(r, "simp-loopback-worker").apply { isDaemon = true }
            },
            ThreadPoolExecutor.CallerRunsPolicy(),
        )

    private val acceptExecutor =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "simp-loopback-accept").apply { isDaemon = true }
        }

    private val tailPrefetchExecutor =
        Executors.newCachedThreadPool { r ->
            Thread(r, "simp-tail-prefetch").apply { isDaemon = true }
        }

    private fun ensureStarted(): Int? {
        if (closed) return null
        serverSocket?.takeIf { !it.isClosed }?.let { return it.localPort }
        return synchronized(serverLock) {
            if (closed) return@synchronized null
            serverSocket?.takeIf { !it.isClosed }?.let { return@synchronized it.localPort }
            runCatching {
                val ss = ServerSocket(0, 32, InetAddress.getLoopbackAddress())
                serverSocket = ss
                acceptExecutor.execute { acceptLoop(ss) }
                Logger.d(TAG, "Started loopback fast-start proxy on 127.0.0.1:${ss.localPort}")
                ss.localPort
            }.onFailure {
                Logger.w(TAG, "Failed to bind loopback proxy; falling back to direct URLs: ${it.message}")
            }.getOrNull()
        }
    }

    /**
     * Registers [upstreamUrl] and returns a localhost proxy URL `http://127.0.0.1:<port>/<token>/<id>`.
     * Returns [upstreamUrl] unchanged if the URL is not a progressive HTTP(S) stream or if binding fails.
     */
    fun wrapUrl(
        upstreamUrl: String,
        userAgent: String,
        videoId: String? = null,
    ): String {
        if (!upstreamUrl.startsWith("http://", ignoreCase = true) &&
            !upstreamUrl.startsWith("https://", ignoreCase = true)
        ) {
            return upstreamUrl
        }
        if (upstreamUrl.contains(".m3u8", ignoreCase = true) ||
            upstreamUrl.contains(".mpd", ignoreCase = true)
        ) {
            return upstreamUrl
        }
        if (preferNativeRust && RustAudioBridge.isAvailable) {
            HeadChunkCache.get(upstreamUrl)?.let { entry ->
                RustAudioBridge.putHead(upstreamUrl, entry.bytes, entry.totalLength)
            }
            RustAudioBridge.wrapUrl(upstreamUrl, userAgent, videoId)?.let { nativeUrl ->
                return nativeUrl
            }
        }
        val port = ensureStarted() ?: return upstreamUrl
        val id = seq.incrementAndGet().toString()
        synchronized(targetsLock) {
            targets[id] = Target(upstreamUrl = upstreamUrl, userAgent = userAgent, videoId = videoId)
        }
        return "http://127.0.0.1:$port/$token/$id"
    }

    internal fun registeredVideoIdForTest(proxiedUrl: String): String? {
        val rawPath = proxiedUrl.substringAfter("://", "").substringAfter('/', "").substringBefore('?')
        val segments = rawPath.split('/')
        if (segments.size < 2 || segments[0] != token) return null
        val targetId = segments.last()
        return synchronized(targetsLock) { targets[targetId]?.videoId }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!closed && !ss.isClosed) {
            val socket =
                try {
                    ss.accept()
                } catch (_: SocketException) {
                    break
                } catch (_: IOException) {
                    if (closed || ss.isClosed) break
                    continue
                }
            workers.execute { handleClient(socket) }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.tcpNoDelay = true
            sock.soTimeout = 15_000
            val input = BufferedInputStream(sock.getInputStream(), 4096)
            val output = BufferedOutputStream(sock.getOutputStream(), 16 * 1024)
            try {
                val requestLine = readHttpLine(input) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    writeSimpleError(output, 400, "Bad Request")
                    return
                }
                val method = parts[0].uppercase()
                val rawPath = parts[1].substringBefore('?')
                if (method != "GET" && method != "HEAD") {
                    writeSimpleError(output, 405, "Method Not Allowed")
                    return
                }

                var rangeHeader: String? = null
                while (true) {
                    val line = readHttpLine(input) ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val name = line.substring(0, colon).trim()
                        if (name.equals("Range", ignoreCase = true)) {
                            rangeHeader = line.substring(colon + 1).trim()
                        }
                    }
                }

                val segments = rawPath.trimStart('/').split('/')
                if (segments.size < 2 || segments[0] != token) {
                    writeSimpleError(output, 403, "Forbidden")
                    return
                }
                val targetId = segments.last()
                val target = synchronized(targetsLock) { targets[targetId] }
                if (target == null) {
                    writeSimpleError(output, 404, "Not Found")
                    return
                }

                val parsedRange = parseByteRange(rangeHeader)
                val headEntry = HeadChunkCache.get(target.upstreamUrl)
                val reqStart = parsedRange?.first ?: 0L
                val reqEnd = parsedRange?.second

                if (headEntry != null && reqStart < headEntry.bytes.size) {
                    serveFromHeadAndUpstream(
                        method = method,
                        target = target,
                        headBytes = headEntry.bytes,
                        totalLength = headEntry.totalLength,
                        hasRangeHeader = parsedRange != null,
                        reqStart = reqStart,
                        reqEnd = reqEnd,
                        output = output,
                    )
                } else {
                    serveUpstreamDirectly(
                        method = method,
                        target = target,
                        rangeHeader = rangeHeader,
                        output = output,
                    )
                }
            } catch (_: SocketException) {
                // Client (mpv) closed the socket early (track skip/seek/stop) — normal.
            } catch (_: IOException) {
                // Broken pipe / aborted stream — normal during skips.
            } catch (e: Throwable) {
                Logger.d(TAG, "Loopback proxy request error: ${e.message}")
            }
        }
    }

    private fun serveFromHeadAndUpstream(
        method: String,
        target: Target,
        headBytes: ByteArray,
        totalLength: Long?,
        hasRangeHeader: Boolean,
        reqStart: Long,
        reqEnd: Long?,
        output: OutputStream,
    ) {
        // Guard against a broken probe that recorded the 128 KiB head cap as the file's totalLength.
        val safeTotalLength =
            if (totalLength != null &&
                headBytes.size >= HeadChunkCache.MAX_CHUNK_BYTES &&
                totalLength <= headBytes.size.toLong()
            ) {
                null
            } else {
                totalLength
            }
        if (safeTotalLength != null) {
            if (reqStart >= safeTotalLength) {
                writeStatusAndHeaders(
                    output,
                    416,
                    "Range Not Satisfiable",
                    listOf("Content-Range" to "bytes */$safeTotalLength", "Connection" to "close"),
                )
                return
            }
            val effectiveEnd = (reqEnd ?: (safeTotalLength - 1L)).coerceAtMost(safeTotalLength - 1L)
            if (reqStart > effectiveEnd) {
                writeStatusAndHeaders(
                    output,
                    416,
                    "Range Not Satisfiable",
                    listOf("Content-Range" to "bytes */$safeTotalLength", "Connection" to "close"),
                )
                return
            }
            val respLen = effectiveEnd - reqStart + 1L
            if (hasRangeHeader) {
                writeStatusAndHeaders(
                    output,
                    206,
                    "Partial Content",
                    listOf(
                        "Content-Type" to "application/octet-stream",
                        "Content-Range" to "bytes $reqStart-$effectiveEnd/$safeTotalLength",
                        "Content-Length" to respLen.toString(),
                        "Accept-Ranges" to "bytes",
                        "Connection" to "close",
                    ),
                )
            } else {
                writeStatusAndHeaders(
                    output,
                    200,
                    "OK",
                    listOf(
                        "Content-Type" to "application/octet-stream",
                        "Content-Length" to respLen.toString(),
                        "Accept-Ranges" to "bytes",
                        "Connection" to "close",
                    ),
                )
            }
            if (method == "HEAD") return

            // 0-ms RAM burst: deliver verified head bytes immediately and flush so mpv starts decoding!
            // If the GET request extends past headBytes, immediately kick off the upstream tail
            // connection in parallel on a worker thread BEFORE flushing headBytes so byte 131,072
            // has 0 ms handoff gap.
            val headSliceEnd = minOf(headBytes.size.toLong() - 1L, effectiveEnd)
            val headCount = (headSliceEnd - reqStart + 1L).toInt()
            val nextPos = headSliceEnd + 1L
            val prefetch =
                if (nextPos <= effectiveEnd) {
                    startEagerTailPrefetch(
                        target = target,
                        startByte = nextPos,
                        endByte = effectiveEnd,
                        expectedMaxBytes = effectiveEnd - nextPos + 1L,
                    )
                } else {
                    null
                }
            try {
                if (headCount > 0) {
                    output.write(headBytes, reqStart.toInt(), headCount)
                    output.flush()
                }
                if (prefetch != null) {
                    drainPrefetchedTail(prefetch, output)
                }
            } finally {
                prefetch?.cancel()
            }
            return
        }

        // Unknown total length: serve 200 OK from byte 0 immediately; if client asked for a mid-head
        // range with unknown length, defer straight to upstream so Content-Range stays accurate.
        if (hasRangeHeader && reqStart > 0L) {
            val rangeStr = if (reqEnd != null) "bytes=$reqStart-$reqEnd" else "bytes=$reqStart-"
            serveUpstreamDirectly(method, target, rangeStr, output)
            return
        }

        writeStatusAndHeaders(
            output,
            200,
            "OK",
            listOf(
                "Content-Type" to "application/octet-stream",
                "Accept-Ranges" to "bytes",
                "Connection" to "close",
            ),
        )
        if (method == "HEAD") return

        val prefetch =
            startEagerTailPrefetch(
                target = target,
                startByte = headBytes.size.toLong(),
                endByte = null,
                expectedMaxBytes = null,
            )
        try {
            output.write(headBytes, 0, headBytes.size)
            output.flush()
            drainPrefetchedTail(prefetch, output)
        } finally {
            prefetch.cancel()
        }
    }

    private fun startEagerTailPrefetch(
        target: Target,
        startByte: Long,
        endByte: Long?,
        expectedMaxBytes: Long?,
    ): EagerTailPrefetch {
        val queue = ArrayBlockingQueue<TailChunk>(TAIL_PREFETCH_QUEUE_CHUNKS)
        val cancelled = AtomicBoolean(false)
        val activeCall = AtomicReference<Call?>(null)
        val future =
            tailPrefetchExecutor.submit {
                produceUpstreamTail(
                    target = target,
                    startByte = startByte,
                    endByte = endByte,
                    expectedMaxBytes = expectedMaxBytes,
                    queue = queue,
                    cancelled = cancelled,
                    activeCall = activeCall,
                )
            }
        return EagerTailPrefetch(queue = queue, cancelled = cancelled, activeCall = activeCall, future = future)
    }

    private fun produceUpstreamTail(
        target: Target,
        startByte: Long,
        endByte: Long?,
        expectedMaxBytes: Long?,
        queue: ArrayBlockingQueue<TailChunk>,
        cancelled: AtomicBoolean,
        activeCall: AtomicReference<Call?>,
    ) {
        fun enqueue(chunk: TailChunk): Boolean {
            while (!cancelled.get()) {
                try {
                    if (queue.offer(chunk, 100L, TimeUnit.MILLISECONDS)) return true
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            return false
        }

        var cursor = startByte
        var remaining = expectedMaxBytes
        var attempt = 0
        var lastError: IOException? = null

        try {
            while (attempt < MAX_TAIL_RETRIES && !cancelled.get()) {
                if (remaining != null && remaining <= 0L) {
                    enqueue(TailChunk.Eof)
                    return
                }
                if (endByte != null && cursor > endByte) {
                    enqueue(TailChunk.Eof)
                    return
                }
                val windowEnd =
                    if (endByte != null) {
                        minOf(endByte, cursor + TAIL_WINDOW_BYTES - 1L)
                    } else {
                        cursor + TAIL_WINDOW_BYTES - 1L
                    }
                val windowTargetBytes = windowEnd - cursor + 1L
                val rangeVal = "bytes=$cursor-$windowEnd"
                val reqBuilder =
                    Request
                        .Builder()
                        .url(target.upstreamUrl)
                        .header("User-Agent", target.userAgent)
                        .header("Range", rangeVal)
                        .get()
                if (attempt > 0) {
                    // Force a fresh connection on retry in case the pooled keep-alive socket went stale.
                    reqBuilder.header("Connection", "close")
                }
                val call = httpClient.newCall(reqBuilder.build())
                activeCall.set(call)
                if (cancelled.get()) {
                    call.cancel()
                    return
                }
                var windowAdvanced = false
                try {
                    call.execute().use { resp ->
                        val code = resp.code
                        if (code == 416) {
                            enqueue(TailChunk.Eof)
                            return
                        }
                        if (code in 400..499) {
                            evictHead(target.upstreamUrl)
                            enqueue(TailChunk.Failure(IOException("Upstream tail HTTP $code")))
                            return
                        }
                        if (code !in 200..299) {
                            throw IOException("Upstream tail HTTP $code")
                        }
                        val bodyStream = resp.body?.byteStream() ?: throw IOException("Empty upstream tail body")
                        if (code == 200 && cursor > 0L) {
                            skipExactBytes(bodyStream, cursor)
                        }
                        var windowRead = 0L
                        while (!cancelled.get()) {
                            val leftInWindow = windowTargetBytes - windowRead
                            if (code == 206 && leftInWindow <= 0L) break
                            val toRead =
                                if (remaining != null) {
                                    if (remaining <= 0L) break
                                    val cap = if (code == 206) minOf(remaining, leftInWindow) else remaining
                                    minOf(TAIL_PREFETCH_CHUNK_BYTES.toLong(), cap).toInt()
                                } else if (code == 206) {
                                    minOf(TAIL_PREFETCH_CHUNK_BYTES.toLong(), leftInWindow).toInt()
                                } else {
                                    TAIL_PREFETCH_CHUNK_BYTES
                                }
                            if (toRead <= 0) break
                            val buf = ByteArray(toRead)
                            val n = bodyStream.read(buf, 0, toRead)
                            if (n <= 0) break
                            cursor += n
                            windowRead += n
                            if (remaining != null) remaining -= n
                            if (!enqueue(TailChunk.Data(buf, n))) return
                        }
                        if (cancelled.get()) return
                        if (remaining != null) {
                            if (remaining <= 0L) {
                                enqueue(TailChunk.Eof)
                                return
                            }
                            if (code == 206 && windowRead >= windowTargetBytes) {
                                // Completed this 2 MiB window cleanly; advance to next window with fresh retry budget.
                                attempt = 0
                                windowAdvanced = true
                            } else {
                                attempt++
                                lastError = EOFException("Upstream tail ended prematurely at byte $cursor ($remaining bytes remaining)")
                            }
                        } else if (code == 206 && windowRead >= windowTargetBytes) {
                            attempt = 0
                            windowAdvanced = true
                        } else {
                            enqueue(TailChunk.Eof)
                            return
                        }
                    }
                } catch (e: IOException) {
                    if (cancelled.get()) return
                    attempt++
                    lastError = e
                } finally {
                    activeCall.compareAndSet(call, null)
                }
                if (!windowAdvanced && attempt < MAX_TAIL_RETRIES && !cancelled.get()) {
                    try {
                        Thread.sleep(150L * attempt)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                }
            }
            if (!cancelled.get()) {
                evictHead(target.upstreamUrl)
                enqueue(TailChunk.Failure(lastError ?: IOException("Upstream tail failed after $MAX_TAIL_RETRIES attempts")))
            }
        } catch (t: Throwable) {
            if (!cancelled.get()) {
                val err = (t as? IOException) ?: IOException(t.message ?: "Upstream tail prefetch failed", t)
                enqueue(TailChunk.Failure(err))
            }
        } finally {
            activeCall.getAndSet(null)?.cancel()
        }
    }

    private fun drainPrefetchedTail(
        prefetch: EagerTailPrefetch,
        output: OutputStream,
    ) {
        while (true) {
            val chunk =
                try {
                    prefetch.queue.take()
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Interrupted while draining prefetched tail", e)
                }
            when (chunk) {
                is TailChunk.Data -> {
                    try {
                        output.write(chunk.bytes, 0, chunk.length)
                        output.flush()
                    } catch (e: IOException) {
                        throw ClientSocketWriteException(e)
                    }
                }
                TailChunk.Eof -> {
                    try {
                        output.flush()
                    } catch (e: IOException) {
                        throw ClientSocketWriteException(e)
                    }
                    return
                }
                is TailChunk.Failure -> throw chunk.error
            }
        }
    }

    private class ClientSocketWriteException(
        cause: IOException,
    ) : IOException(cause.message, cause)

    private fun evictHead(url: String) {
        HeadChunkCache.remove(url)
        RustAudioBridge.removeHead(url)
    }

    private fun streamUpstreamRange(
        target: Target,
        startByte: Long,
        endByte: Long?,
        expectedMaxBytes: Long?,
        output: OutputStream,
    ) {
        var cursor = startByte
        var remaining = expectedMaxBytes
        var attempt = 0
        var lastError: IOException? = null

        while (attempt < MAX_TAIL_RETRIES) {
            if (remaining != null && remaining <= 0L) return
            if (endByte != null && cursor > endByte) return
            attempt++
            val rangeVal = if (endByte != null) "bytes=$cursor-$endByte" else "bytes=$cursor-"
            val reqBuilder =
                Request
                    .Builder()
                    .url(target.upstreamUrl)
                    .header("User-Agent", target.userAgent)
                    .header("Range", rangeVal)
                    .get()
            if (attempt > 1) {
                // Force a fresh connection on retry in case the pooled keep-alive socket went stale.
                reqBuilder.header("Connection", "close")
            }
            try {
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    val code = resp.code
                    if (code == 416) return
                    if (code in 400..499) {
                        evictHead(target.upstreamUrl)
                        throw IOException("Upstream tail HTTP $code")
                    }
                    if (code !in 200..299) {
                        throw IOException("Upstream tail HTTP $code")
                    }
                    val bodyStream = resp.body?.byteStream() ?: throw IOException("Empty upstream tail body")
                    if (code == 200 && cursor > 0L) {
                        skipExactBytes(bodyStream, cursor)
                    }
                    val written = pipeStream(bodyStream, output, remaining)
                    cursor += written
                    if (remaining != null) {
                        remaining -= written
                        if (remaining <= 0L) return
                        // Upstream closed early before delivering all expected tail bytes: retry from cursor.
                        lastError = EOFException("Upstream tail ended prematurely at byte $cursor ($remaining bytes remaining)")
                    } else {
                        return
                    }
                }
            } catch (e: ClientSocketWriteException) {
                // Downstream client (libmpv) closed the loopback socket (skip/seek/stop) — stop immediately.
                throw e
            } catch (e: IOException) {
                if (e.message?.startsWith("Upstream tail HTTP 4") == true) {
                    throw e
                }
                lastError = e
            }
            if (attempt < MAX_TAIL_RETRIES) {
                try {
                    Thread.sleep(150L * attempt)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }

        evictHead(target.upstreamUrl)
        throw lastError ?: IOException("Upstream tail failed after $MAX_TAIL_RETRIES attempts")
    }

    private fun serveUpstreamDirectly(
        method: String,
        target: Target,
        rangeHeader: String?,
        output: OutputStream,
    ) {
        val reqBuilder =
            Request
                .Builder()
                .url(target.upstreamUrl)
                .header("User-Agent", target.userAgent)
        if (!rangeHeader.isNullOrBlank()) {
            reqBuilder.header("Range", rangeHeader)
        }
        val req = if (method == "HEAD") reqBuilder.head().build() else reqBuilder.get().build()
        httpClient.newCall(req).execute().use { resp ->
            val headers = ArrayList<Pair<String, String>>(6)
            resp.header("Content-Type")?.let { headers.add("Content-Type" to it) }
            resp.header("Content-Length")?.let { headers.add("Content-Length" to it) }
            resp.header("Content-Range")?.let { headers.add("Content-Range" to it) }
            headers.add("Accept-Ranges" to (resp.header("Accept-Ranges") ?: "bytes"))
            headers.add("Connection" to "close")
            writeStatusAndHeaders(output, resp.code, resp.message.ifBlank { "OK" }, headers)
            if (method == "HEAD") return
            val bodyStream = resp.body?.byteStream() ?: return
            pipeStream(bodyStream, output, maxBytes = null)
        }
    }

    private fun pipeStream(
        input: InputStream,
        output: OutputStream,
        maxBytes: Long?,
    ): Long {
        val buf = ByteArray(16 * 1024)
        var remaining = maxBytes
        var totalWritten = 0L
        while (true) {
            val toRead =
                if (remaining != null) {
                    if (remaining <= 0L) break
                    minOf(buf.size.toLong(), remaining).toInt()
                } else {
                    buf.size
                }
            val n = input.read(buf, 0, toRead)
            if (n <= 0) break
            try {
                output.write(buf, 0, n)
                output.flush()
            } catch (e: IOException) {
                throw ClientSocketWriteException(e)
            }
            totalWritten += n
            if (remaining != null) remaining -= n
        }
        try {
            output.flush()
        } catch (e: IOException) {
            throw ClientSocketWriteException(e)
        }
        return totalWritten
    }

    private fun skipExactBytes(
        input: InputStream,
        count: Long,
    ) {
        var left = count
        val buf = ByteArray(8192)
        while (left > 0L) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n <= 0) throw EOFException("Upstream ended before offset $count")
            left -= n
        }
    }

    private fun writeStatusAndHeaders(
        output: OutputStream,
        code: Int,
        reason: String,
        headers: List<Pair<String, String>>,
    ) {
        val sb = StringBuilder(256)
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
        for ((k, v) in headers) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    private fun writeSimpleError(
        output: OutputStream,
        code: Int,
        reason: String,
    ) {
        writeStatusAndHeaders(output, code, reason, listOf("Content-Length" to "0", "Connection" to "close"))
    }

    private fun readHttpLine(input: InputStream): String? {
        val out = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (out.size() == 0) null else out.toString(Charsets.ISO_8859_1.name())
            }
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                val len = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.ISO_8859_1)
            }
            if (out.size() < 8192) out.write(b)
        }
    }

    override fun close() {
        closed = true
        synchronized(serverLock) {
            runCatching { serverSocket?.close() }
            serverSocket = null
        }
        acceptExecutor.shutdownNow()
        workers.shutdownNow()
        tailPrefetchExecutor.shutdownNow()
    }

    companion object {
        private const val MAX_TAIL_RETRIES = 3
        private const val TAIL_WINDOW_BYTES = 2L * 1024L * 1024L
        private const val TAIL_PREFETCH_CHUNK_BYTES = 32 * 1024
        private const val TAIL_PREFETCH_QUEUE_CHUNKS = 16
        private val RANGE_REGEX = Regex("""bytes=(\d+)-(\d*)""", RegexOption.IGNORE_CASE)

        init {
            HeadChunkCache.onEvict = { url -> RustAudioBridge.removeHead(url) }
        }

        val shared: HeadChunkLoopbackProxy by lazy { HeadChunkLoopbackProxy() }

        internal fun parseByteRange(header: String?): Pair<Long, Long?>? {
            if (header.isNullOrBlank()) return null
            val m = RANGE_REGEX.find(header) ?: return null
            val start = m.groupValues[1].toLongOrNull() ?: return null
            val end = m.groupValues[2].takeIf { it.isNotEmpty() }?.toLongOrNull()
            return start to end
        }
    }
}

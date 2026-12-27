package com.simpmusic.media_jvm.cache

import com.maxrave.domain.data.player.HeadChunkCache
import com.maxrave.ktorext.FastOkHttpPool
import com.maxrave.logger.Logger
import com.simpmusic.nativeaudio.RustAudioBridge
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
import java.util.concurrent.Executors
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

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
    )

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
            RustAudioBridge.wrapUrl(upstreamUrl, userAgent)?.let { nativeUrl ->
                return nativeUrl
            }
        }
        val port = ensureStarted() ?: return upstreamUrl
        val id = seq.incrementAndGet().toString()
        synchronized(targetsLock) {
            targets[id] = Target(upstreamUrl = upstreamUrl, userAgent = userAgent)
        }
        return "http://127.0.0.1:$port/$token/$id"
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
        if (totalLength != null) {
            if (reqStart >= totalLength) {
                writeStatusAndHeaders(
                    output,
                    416,
                    "Range Not Satisfiable",
                    listOf("Content-Range" to "bytes */$totalLength", "Connection" to "close"),
                )
                return
            }
            val effectiveEnd = (reqEnd ?: (totalLength - 1L)).coerceAtMost(totalLength - 1L)
            if (reqStart > effectiveEnd) {
                writeStatusAndHeaders(
                    output,
                    416,
                    "Range Not Satisfiable",
                    listOf("Content-Range" to "bytes */$totalLength", "Connection" to "close"),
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
                        "Content-Range" to "bytes $reqStart-$effectiveEnd/$totalLength",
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
            val headSliceEnd = minOf(headBytes.size.toLong() - 1L, effectiveEnd)
            val headCount = (headSliceEnd - reqStart + 1L).toInt()
            if (headCount > 0) {
                output.write(headBytes, reqStart.toInt(), headCount)
                output.flush()
            }

            val nextPos = headSliceEnd + 1L
            if (nextPos > effectiveEnd) return

            streamUpstreamRange(
                target = target,
                startByte = nextPos,
                endByte = effectiveEnd,
                expectedMaxBytes = effectiveEnd - nextPos + 1L,
                output = output,
            )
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

        output.write(headBytes, 0, headBytes.size)
        output.flush()

        streamUpstreamRange(
            target = target,
            startByte = headBytes.size.toLong(),
            endByte = null,
            expectedMaxBytes = null,
            output = output,
        )
    }

    private fun streamUpstreamRange(
        target: Target,
        startByte: Long,
        endByte: Long?,
        expectedMaxBytes: Long?,
        output: OutputStream,
    ) {
        val rangeVal = if (endByte != null) "bytes=$startByte-$endByte" else "bytes=$startByte-"
        val req =
            Request
                .Builder()
                .url(target.upstreamUrl)
                .header("User-Agent", target.userAgent)
                .header("Range", rangeVal)
                .get()
                .build()
        httpClient.newCall(req).execute().use { resp ->
            val code = resp.code
            if (code == 416) return
            if (code !in 200..299) {
                HeadChunkCache.remove(target.upstreamUrl)
                throw IOException("Upstream tail HTTP $code")
            }
            val bodyStream = resp.body?.byteStream() ?: return
            if (code == 200 && startByte > 0L) {
                skipExactBytes(bodyStream, startByte)
            }
            pipeStream(bodyStream, output, expectedMaxBytes)
        }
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
    ) {
        val buf = ByteArray(16 * 1024)
        var remaining = maxBytes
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
            output.write(buf, 0, n)
            if (remaining != null) remaining -= n
        }
        output.flush()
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
    }

    companion object {
        private val RANGE_REGEX = Regex("""bytes=(\d+)-(\d*)""", RegexOption.IGNORE_CASE)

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

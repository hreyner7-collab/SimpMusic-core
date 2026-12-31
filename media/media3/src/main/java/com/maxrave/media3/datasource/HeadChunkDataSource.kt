package com.maxrave.media3.datasource

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.maxrave.domain.data.player.HeadChunkCache
import com.simpmusic.nativeaudio.RustAudioBridge
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

/**
 * Lightweight, bounded in-memory blocklist for stream URLs that recently returned HTTP 403/410
 * from `googlevideo.com` (or another upstream). Prevents `ResolvingDataSource` and `DownloadUtils`
 * from handing back the exact same poisoned URL when `NewFormatEntity.expiredTime` still looks
 * fresh (`> now + 120s`), and guarantees immediate invalidation on retries / seeks / chunk opens.
 */
internal object ForbiddenStreamUrlTracker {
    private const val MAX_ENTRIES: Int = 64
    private const val DEFAULT_TTL_MS: Long = 10L * 60L * 1000L

    private val entries = ConcurrentHashMap<String, Long>()

    @Volatile
    internal var clockMs: () -> Long = { System.currentTimeMillis() }

    fun markForbidden(
        url: String?,
        ttlMs: Long = DEFAULT_TTL_MS,
    ) {
        if (url.isNullOrBlank()) return
        val key = HeadChunkCache.normalizeUrlKey(url)
        if (key.isEmpty()) return
        val now = clockMs()
        if (entries.size >= MAX_ENTRIES) {
            pruneExpired(now)
            if (entries.size >= MAX_ENTRIES) {
                entries.entries
                    .minByOrNull { it.value }
                    ?.key
                    ?.let { entries.remove(it) }
            }
        }
        entries[key] = now + ttlMs
    }

    fun isForbidden(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val key = HeadChunkCache.normalizeUrlKey(url)
        if (key.isEmpty()) return false
        val expiresAt = entries[key] ?: return false
        if (clockMs() >= expiresAt) {
            entries.remove(key, expiresAt)
            return false
        }
        return true
    }

    fun clear() {
        entries.clear()
    }

    private fun pruneExpired(now: Long) {
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (now >= e.value) it.remove()
        }
    }
}

/**
 * Zero-wait [DataSource] that serves the verified initial byte chunk (`0..N`, up to 128 KB)
 * directly from [HeadChunkCache] in RAM at 0 ms latency — allowing Media3's demuxer and audio
 * decoder to begin audio output immediately without opening a second network socket to re-download
 * byte `0` — while eagerly prefetching the tail (`headEnd..`) in parallel on a background thread
 * (buffering up to 256 KiB in memory) so the RAM-head-to-network handoff completes with 0 ms stall.
 */
@UnstableApi
internal interface TailSliceStream {
    val uri: Uri?
    val responseHeaders: Map<String, List<String>>

    @Throws(IOException::class)
    fun open(
        position: Long,
        length: Long,
    ): Long

    @Throws(IOException::class)
    fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int

    fun close()
}

@UnstableApi
internal class HeadChunkStreamSession(
    private val openTailSlice: () -> TailSliceStream,
    private val isNonRetryableClientError: (Throwable) -> Boolean = ::isDefaultNonRetryableClientHttpError,
    private val onBytesTransferred: (Int) -> Unit = {},
    private val prefetchExecutor: ExecutorService = DEFAULT_PREFETCH_EXECUTOR,
    private val prefetchBufferBytes: Int = DEFAULT_PREFETCH_BUFFER_BYTES,
    private val onNonRetryableHttpError: (String) -> Unit = { ForbiddenStreamUrlTracker.markForbidden(it) },
) {
    private var urlStr: String = ""
    private var headBytes: ByteArray? = null
    private var currentPos: Long = 0L
    private var headEndPos: Long = 0L
    private var bytesRemaining: Long = 0L
    private var upstreamBytesRemaining: Long = C.LENGTH_UNSET.toLong()
    private var tailReconnects: Int = 0
    private var totalTailReconnects: Int = 0
    private var bytesReadSinceReconnect: Long = 0L
    private var activeUpstream: TailSliceStream? = null

    private var tailPrefetch: TailPrefetchTask? = null
    private var prefetchedBytes: ByteArray? = null
    private var prefetchedOffset: Int = 0
    private var prefetchedLength: Int = 0
    private var prefetchedEof: Boolean = false
    private var prefetchedReadError: IOException? = null

    val currentUpstreamUri: Uri?
        get() = activeUpstream?.uri

    val currentResponseHeaders: Map<String, List<String>>
        get() = activeUpstream?.responseHeaders ?: emptyMap()

    @Throws(IOException::class)
    fun open(
        url: String,
        position: Long,
        requestedLength: Long,
    ): Long {
        cancelPrefetchAndClearBuffer()
        closeActiveUpstreamQuietly()
        headBytes = null
        urlStr = url
        currentPos = position
        headEndPos = 0L
        bytesRemaining = 0L
        upstreamBytesRemaining = C.LENGTH_UNSET.toLong()
        tailReconnects = 0
        totalTailReconnects = 0
        bytesReadSinceReconnect = 0L

        val nativeHead =
            if (position >= 0L && RustAudioBridge.isAvailable) {
                RustAudioBridge.getHead(url)
            } else {
                null
            }
        val entry =
            if (nativeHead == null && position >= 0L) {
                HeadChunkCache.get(url)?.also { cached ->
                    if (RustAudioBridge.isAvailable) {
                        RustAudioBridge.putHead(url, cached.bytes, cached.totalLength)
                    }
                }
            } else {
                null
            }

        val resolvedHeadBytes = nativeHead?.first ?: entry?.bytes
        val rawTotalLength = nativeHead?.second ?: entry?.totalLength
        val resolvedTotalLength =
            if (resolvedHeadBytes != null) {
                sanitizeHeadTotalLength(resolvedHeadBytes.size, rawTotalLength)
            } else {
                null
            }

        if (resolvedHeadBytes != null && position < resolvedHeadBytes.size) {
            headBytes = resolvedHeadBytes
            val window =
                computeHeadChunkWindow(
                    position = position,
                    requestedLength = requestedLength,
                    headSize = resolvedHeadBytes.size,
                    totalLength = resolvedTotalLength,
                )
            bytesRemaining = window.resolvedLength
            headEndPos = window.headEndPos

            val extendsPastHead =
                bytesRemaining == C.LENGTH_UNSET.toLong() || position + bytesRemaining > headEndPos
            if (extendsPastHead && prefetchBufferBytes > 0) {
                val tailRequestedLength =
                    if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
                        C.LENGTH_UNSET.toLong()
                    } else {
                        (position + bytesRemaining - headEndPos).coerceAtLeast(0L)
                    }
                if (tailRequestedLength == C.LENGTH_UNSET.toLong() || tailRequestedLength > 0L) {
                    val task =
                        TailPrefetchTask(
                            tailStartPos = headEndPos,
                            tailRequestedLength = tailRequestedLength,
                            maxBufferBytes = prefetchBufferBytes,
                            openTailSlice = openTailSlice,
                            isNonRetryableClientError = isNonRetryableClientError,
                            onNonRetryableOpenError = {
                                evictHead(url)
                                onNonRetryableHttpError(url)
                            },
                        )
                    tailPrefetch = task
                    task.start(prefetchExecutor)
                }
            }
            return window.resolvedLength
        }

        val upstream = openTailSlice()
        val length =
            try {
                upstream.open(position, requestedLength)
            } catch (e: IOException) {
                runCatching { upstream.close() }
                evictHead(url)
                if (isNonRetryableClientError(e)) {
                    onNonRetryableHttpError(url)
                }
                throw e
            }
        activeUpstream = upstream
        bytesRemaining = length
        upstreamBytesRemaining = length
        return length
    }

    @Throws(IOException::class)
    fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (length == 0) return 0

        val ramBytes = headBytes
        if (ramBytes != null && currentPos < headEndPos) {
            // If background tail prefetch already hit a non-retryable client HTTP error (e.g. 403),
            // fail fast immediately instead of feeding doomed RAM head bytes into CacheDataSink and
            // ExoPlayer's decoder for 2-4 seconds before failing mid-song.
            val earlyClientError = tailPrefetch?.peekNonRetryableOpenError()
            if (earlyClientError != null) {
                cancelPrefetchAndClearBuffer()
                evictHead(urlStr)
                onNonRetryableHttpError(urlStr)
                throw earlyClientError
            }
            val toCopy = min(length.toLong(), headEndPos - currentPos).toInt()
            System.arraycopy(ramBytes, currentPos.toInt(), buffer, offset, toCopy)
            currentPos += toCopy
            if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                bytesRemaining = (bytesRemaining - toCopy).coerceAtLeast(0L)
            }
            onBytesTransferred(toCopy)
            return toCopy
        }

        if (bytesRemaining == 0L) {
            return C.RESULT_END_OF_INPUT
        }

        while (true) {
            if (tailPrefetch != null) {
                adoptPrefetch()
                if (bytesRemaining == 0L) {
                    return C.RESULT_END_OF_INPUT
                }
            }

            val pBytes = prefetchedBytes
            if (pBytes != null && prefetchedOffset < prefetchedLength) {
                val available = prefetchedLength - prefetchedOffset
                val maxRead =
                    if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                        min(length.toLong(), min(available.toLong(), bytesRemaining)).toInt()
                    } else {
                        min(length, available)
                    }
                if (maxRead <= 0) {
                    return C.RESULT_END_OF_INPUT
                }
                System.arraycopy(pBytes, prefetchedOffset, buffer, offset, maxRead)
                prefetchedOffset += maxRead
                if (prefetchedOffset >= prefetchedLength) {
                    prefetchedBytes = null
                    prefetchedOffset = 0
                    prefetchedLength = 0
                }
                currentPos += maxRead
                if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                    bytesRemaining = (bytesRemaining - maxRead).coerceAtLeast(0L)
                }
                if (upstreamBytesRemaining != C.LENGTH_UNSET.toLong()) {
                    upstreamBytesRemaining = (upstreamBytesRemaining - maxRead).coerceAtLeast(0L)
                }
                onBytesTransferred(maxRead)
                return maxRead
            }

            val deferredReadError = prefetchedReadError
            if (deferredReadError != null) {
                prefetchedReadError = null
                if (canReconnectTail(deferredReadError)) {
                    closeActiveUpstreamQuietly()
                    recordTailReconnect()
                    continue
                }
                evictHead(urlStr)
                if (isNonRetryableClientError(deferredReadError)) {
                    onNonRetryableHttpError(urlStr)
                }
                throw deferredReadError
            }

            if (prefetchedEof) {
                prefetchedEof = false
                val truncated =
                    upstreamBytesRemaining != C.LENGTH_UNSET.toLong() && upstreamBytesRemaining > 0L
                if (truncated) {
                    if (canReconnectOnTruncatedEof()) {
                        closeActiveUpstreamQuietly()
                        recordTailReconnect()
                        continue
                    }
                    evictHead(urlStr)
                    throw EOFException(
                        "Upstream tail ended prematurely at $currentPos ($upstreamBytesRemaining bytes remaining)",
                    )
                }
                return C.RESULT_END_OF_INPUT
            }

            val upstream = activeUpstream ?: openTailUpstream()
            val maxRead =
                if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                    min(length.toLong(), bytesRemaining).toInt()
                } else {
                    length
                }
            val bytesRead =
                try {
                    upstream.read(buffer, offset, maxRead)
                } catch (e: IOException) {
                    if (canReconnectTail(e)) {
                        closeActiveUpstreamQuietly()
                        recordTailReconnect()
                        continue
                    }
                    evictHead(urlStr)
                    if (isNonRetryableClientError(e)) {
                        onNonRetryableHttpError(urlStr)
                    }
                    throw e
                }
            if (bytesRead == C.RESULT_END_OF_INPUT) {
                val truncated =
                    upstreamBytesRemaining != C.LENGTH_UNSET.toLong() && upstreamBytesRemaining > 0L
                if (truncated) {
                    if (canReconnectOnTruncatedEof()) {
                        closeActiveUpstreamQuietly()
                        recordTailReconnect()
                        continue
                    }
                    evictHead(urlStr)
                    throw EOFException(
                        "Upstream tail ended prematurely at $currentPos ($upstreamBytesRemaining bytes remaining)",
                    )
                }
                return C.RESULT_END_OF_INPUT
            }
            currentPos += bytesRead
            if (tailReconnects > 0) {
                bytesReadSinceReconnect += bytesRead
                if (bytesReadSinceReconnect >= RECONNECT_PROGRESS_RESET_BYTES) {
                    tailReconnects = 0
                    bytesReadSinceReconnect = 0L
                }
            }
            if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                bytesRemaining = (bytesRemaining - bytesRead).coerceAtLeast(0L)
            }
            if (upstreamBytesRemaining != C.LENGTH_UNSET.toLong()) {
                upstreamBytesRemaining = (upstreamBytesRemaining - bytesRead).coerceAtLeast(0L)
            }
            onBytesTransferred(bytesRead)
            return bytesRead
        }
    }

    @Throws(IOException::class)
    private fun adoptPrefetch() {
        val task = tailPrefetch ?: return
        tailPrefetch = null
        val result = task.takeOver()
        result.openError?.let { err ->
            evictHead(urlStr)
            if (isNonRetryableClientError(err)) {
                onNonRetryableHttpError(urlStr)
            }
            throw err
        }
        val upstreamLen = result.upstreamOpenedLength
        upstreamBytesRemaining = upstreamLen
        if (upstreamLen >= 0L) {
            bytesRemaining =
                if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
                    upstreamLen
                } else {
                    min(bytesRemaining, upstreamLen)
                }
        }
        activeUpstream = result.upstream
        if (result.bufferedLength > 0 && result.buffer != null) {
            prefetchedBytes = result.buffer
            prefetchedOffset = 0
            prefetchedLength = result.bufferedLength
        }
        prefetchedEof = result.eof
        prefetchedReadError = result.readError
    }

    private fun openTailUpstream(): TailSliceStream {
        var lastError: IOException? = null
        for (attempt in 1..MAX_TAIL_OPEN_ATTEMPTS) {
            val created = openTailSlice()
            try {
                val upstreamLen = created.open(currentPos, bytesRemaining)
                activeUpstream = created
                upstreamBytesRemaining = upstreamLen
                if (upstreamLen >= 0L) {
                    bytesRemaining =
                        if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
                            upstreamLen
                        } else {
                            min(bytesRemaining, upstreamLen)
                        }
                }
                return created
            } catch (e: IOException) {
                runCatching { created.close() }
                lastError = e
                val nonRetryable = isNonRetryableClientError(e)
                if (nonRetryable || attempt >= MAX_TAIL_OPEN_ATTEMPTS) {
                    evictHead(urlStr)
                    if (nonRetryable) {
                        onNonRetryableHttpError(urlStr)
                    }
                    throw e
                }
            }
        }
        evictHead(urlStr)
        throw checkNotNull(lastError)
    }

    private fun canReconnectTail(error: IOException): Boolean =
        tailReconnects < MAX_TAIL_RECONNECTS &&
            totalTailReconnects < MAX_TOTAL_TAIL_RECONNECTS &&
            urlStr.isNotEmpty() &&
            !isNonRetryableClientError(error)

    private fun canReconnectOnTruncatedEof(): Boolean =
        tailReconnects < MAX_TAIL_RECONNECTS &&
            totalTailReconnects < MAX_TOTAL_TAIL_RECONNECTS &&
            urlStr.isNotEmpty()

    private fun recordTailReconnect() {
        tailReconnects++
        totalTailReconnects++
        bytesReadSinceReconnect = 0L
    }

    private fun cancelPrefetchAndClearBuffer() {
        tailPrefetch?.cancel()
        tailPrefetch = null
        prefetchedBytes = null
        prefetchedOffset = 0
        prefetchedLength = 0
        prefetchedEof = false
        prefetchedReadError = null
    }

    private fun closeActiveUpstreamQuietly() {
        runCatching { activeUpstream?.close() }
        activeUpstream = null
    }

    private fun evictHead(url: String?) {
        if (url.isNullOrBlank()) return
        HeadChunkCache.remove(url)
        RustAudioBridge.removeHead(url)
    }

    fun close() {
        try {
            cancelPrefetchAndClearBuffer()
            activeUpstream?.close()
        } finally {
            activeUpstream = null
            headBytes = null
            urlStr = ""
            upstreamBytesRemaining = C.LENGTH_UNSET.toLong()
            tailReconnects = 0
            totalTailReconnects = 0
            bytesReadSinceReconnect = 0L
        }
    }

    private class TailPrefetchResult(
        val upstream: TailSliceStream?,
        val upstreamOpenedLength: Long,
        val buffer: ByteArray?,
        val bufferedLength: Int,
        val eof: Boolean,
        val openError: IOException?,
        val readError: IOException?,
    )

    private class TailPrefetchTask(
        private val tailStartPos: Long,
        private val tailRequestedLength: Long,
        private val maxBufferBytes: Int,
        private val openTailSlice: () -> TailSliceStream,
        private val isNonRetryableClientError: (Throwable) -> Boolean,
        private val onNonRetryableOpenError: () -> Unit = {},
    ) {
        private val lock = Object()
        private var workerThread: Thread? = null
        private var cancelled: Boolean = false
        private var stopReading: Boolean = false
        private var done: Boolean = false
        private var handedOff: Boolean = false

        private var upstream: TailSliceStream? = null
        private var upstreamOpenedLength: Long = C.LENGTH_UNSET.toLong()
        private var buffer: ByteArray? = null
        private var bufferedLength: Int = 0
        private var eof: Boolean = false
        private var openError: IOException? = null
        private var readError: IOException? = null

        @Volatile
        private var nonRetryableOpenError: IOException? = null

        fun peekNonRetryableOpenError(): IOException? = nonRetryableOpenError

        fun start(executor: ExecutorService) {
            try {
                executor.execute { runPrefetch() }
            } catch (_: Throwable) {
                synchronized(lock) {
                    done = true
                    lock.notifyAll()
                }
            }
        }

        private fun runPrefetch() {
            synchronized(lock) {
                if (cancelled) {
                    done = true
                    lock.notifyAll()
                    return
                }
                workerThread = Thread.currentThread()
            }
            try {
                var openedStream: TailSliceStream? = null
                var openedLen = C.LENGTH_UNSET.toLong()
                var lastOpenErr: IOException? = null

                for (attempt in 1..MAX_TAIL_OPEN_ATTEMPTS) {
                    if (isCancelled()) return
                    val candidate = openTailSlice()
                    val cancelledBeforeOpen =
                        synchronized(lock) {
                            if (cancelled) {
                                true
                            } else {
                                upstream = candidate
                                false
                            }
                        }
                    if (cancelledBeforeOpen) {
                        runCatching { candidate.close() }
                        return
                    }
                    try {
                        openedLen = candidate.open(tailStartPos, tailRequestedLength)
                        openedStream = candidate
                        lastOpenErr = null
                        break
                    } catch (e: IOException) {
                        closeStreamIfStillOwned(candidate)
                        if (isCancelled()) return
                        lastOpenErr = e
                        val nonRetryable = isNonRetryableClientError(e)
                        if (nonRetryable || attempt >= MAX_TAIL_OPEN_ATTEMPTS) {
                            if (nonRetryable) {
                                nonRetryableOpenError = e
                                runCatching { onNonRetryableOpenError() }
                            }
                            synchronized(lock) {
                                openError = e
                            }
                            return
                        }
                    }
                }

                if (openedStream == null) {
                    synchronized(lock) {
                        openError = lastOpenErr ?: IOException("Failed to open tail prefetch stream")
                    }
                    return
                }

                val targetBufSize =
                    if (openedLen >= 0L) {
                        min(maxBufferBytes.toLong(), openedLen).toInt()
                    } else if (tailRequestedLength != C.LENGTH_UNSET.toLong()) {
                        min(maxBufferBytes.toLong(), tailRequestedLength).toInt()
                    } else {
                        maxBufferBytes
                    }

                val localBuf = if (targetBufSize > 0) ByteArray(targetBufSize) else null
                var filled = 0
                var hitEof = false
                var localReadErr: IOException? = null

                synchronized(lock) {
                    upstreamOpenedLength = openedLen
                    buffer = localBuf
                }

                if (localBuf != null) {
                    while (filled < localBuf.size && !shouldStopReading()) {
                        val toRead = min(PREFETCH_READ_CHUNK_BYTES, localBuf.size - filled)
                        val n =
                            try {
                                openedStream.read(localBuf, filled, toRead)
                            } catch (e: IOException) {
                                if (isCancelled()) return
                                localReadErr = e
                                closeStreamIfStillOwned(openedStream)
                                break
                            }
                        if (n == C.RESULT_END_OF_INPUT) {
                            hitEof = true
                            closeStreamIfStillOwned(openedStream)
                            break
                        }
                        if (n > 0) {
                            filled += n
                        }
                    }
                }

                synchronized(lock) {
                    bufferedLength = filled
                    eof = hitEof
                    readError = localReadErr
                }
            } finally {
                val streamToClose: TailSliceStream?
                synchronized(lock) {
                    workerThread = null
                    done = true
                    streamToClose =
                        if (cancelled && !handedOff) {
                            val s = upstream
                            upstream = null
                            s
                        } else {
                            null
                        }
                    lock.notifyAll()
                }
                if (streamToClose != null) {
                    runCatching { streamToClose.close() }
                }
            }
        }

        private fun isCancelled(): Boolean = synchronized(lock) { cancelled }

        private fun shouldStopReading(): Boolean = synchronized(lock) { cancelled || stopReading }

        private fun closeStreamIfStillOwned(candidate: TailSliceStream) {
            val owned =
                synchronized(lock) {
                    if (upstream === candidate) {
                        upstream = null
                        true
                    } else {
                        false
                    }
                }
            if (owned) {
                runCatching { candidate.close() }
            }
        }

        @Throws(IOException::class)
        fun takeOver(): TailPrefetchResult {
            var interruptedBeforeDone = false
            val result =
                synchronized(lock) {
                    stopReading = true
                    while (!done) {
                        try {
                            lock.wait()
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            interruptedBeforeDone = true
                            break
                        }
                    }
                    if (interruptedBeforeDone && !done) {
                        null
                    } else {
                        handedOff = true
                        val s = upstream
                        upstream = null
                        TailPrefetchResult(
                            upstream = s,
                            upstreamOpenedLength = upstreamOpenedLength,
                            buffer = buffer,
                            bufferedLength = bufferedLength,
                            eof = eof,
                            openError = openError,
                            readError = readError,
                        )
                    }
                }
            if (result == null) {
                cancel()
                throw InterruptedIOException("Interrupted while waiting for tail prefetch handoff")
            }
            return result
        }

        fun cancel() {
            val streamToClose: TailSliceStream?
            val threadToInterrupt: Thread?
            synchronized(lock) {
                cancelled = true
                stopReading = true
                threadToInterrupt = workerThread
                streamToClose =
                    if (!handedOff) {
                        val s = upstream
                        upstream = null
                        s
                    } else {
                        null
                    }
                lock.notifyAll()
            }
            threadToInterrupt?.interrupt()
            if (streamToClose != null) {
                runCatching { streamToClose.close() }
            }
        }
    }

    companion object {
        private const val MAX_TAIL_OPEN_ATTEMPTS = 2
        private const val MAX_TAIL_RECONNECTS = 4
        private const val MAX_TOTAL_TAIL_RECONNECTS = 12
        private const val RECONNECT_PROGRESS_RESET_BYTES = 64L * 1024L
        internal const val DEFAULT_PREFETCH_BUFFER_BYTES = 256 * 1024
        private const val PREFETCH_READ_CHUNK_BYTES = 16 * 1024

        private val prefetchThreadCounter = AtomicInteger(0)
        internal val DEFAULT_PREFETCH_EXECUTOR: ExecutorService =
            Executors.newCachedThreadPool { runnable ->
                Thread(runnable, "HeadChunkTailPrefetch-${prefetchThreadCounter.incrementAndGet()}").apply {
                    isDaemon = true
                }
            }

        init {
            HeadChunkCache.onEvict = { url -> RustAudioBridge.removeHead(url) }
        }
    }
}

@UnstableApi
private fun isDefaultNonRetryableClientHttpError(error: Throwable): Boolean {
    val httpError =
        generateSequence(error) { it.cause }
            .take(8)
            .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
            .firstOrNull()
    return httpError != null && httpError.responseCode in 400..499
}

@UnstableApi
class HeadChunkDataSource(
    private val upstreamFactory: DataSource.Factory,
) : BaseDataSource(/* isNetwork = */ true) {
    class Factory(
        private val upstreamFactory: DataSource.Factory,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = HeadChunkDataSource(upstreamFactory)
    }

    private var originalSpec: DataSpec? = null
    private var currentUri: Uri? = null
    private var opened: Boolean = false

    private val session =
        HeadChunkStreamSession(
            openTailSlice = {
                val spec = checkNotNull(originalSpec)
                val upstream = upstreamFactory.createDataSource()
                object : TailSliceStream {
                    override val uri: Uri?
                        get() = upstream.uri

                    override val responseHeaders: Map<String, List<String>>
                        get() = upstream.responseHeaders

                    override fun open(
                        position: Long,
                        length: Long,
                    ): Long {
                        val sub =
                            if (position == spec.position && length == spec.length) {
                                spec
                            } else {
                                spec.subrange(position - spec.position, length)
                            }
                        return upstream.open(sub)
                    }

                    override fun read(
                        buffer: ByteArray,
                        offset: Int,
                        length: Int,
                    ): Int = upstream.read(buffer, offset, length)

                    override fun close() {
                        upstream.close()
                    }
                }
            },
            onBytesTransferred = { bytesTransferred(it) },
        )

    override fun open(dataSpec: DataSpec): Long {
        originalSpec = dataSpec
        currentUri = dataSpec.uri
        transferInitializing(dataSpec)
        val length =
            session.open(
                url = dataSpec.uri.toString(),
                position = dataSpec.position,
                requestedLength = dataSpec.length,
            )
        currentUri = session.currentUpstreamUri ?: dataSpec.uri
        opened = true
        transferStarted(dataSpec)
        return length
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int = session.read(buffer, offset, length)

    override fun getUri(): Uri? = session.currentUpstreamUri ?: currentUri

    override fun getResponseHeaders(): Map<String, List<String>> = session.currentResponseHeaders

    override fun close() {
        try {
            session.close()
        } finally {
            originalSpec = null
            currentUri = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}

internal data class HeadChunkWindow(
    val resolvedLength: Long,
    val headEndPos: Long,
)

/**
 * Guards against a broken/missing `Content-Range` response that accidentally recorded the
 * 128 KiB head probe size (`HeadChunkCache.MAX_CHUNK_BYTES`) as the track's `totalLength`,
 * which would otherwise cause playback to terminate cleanly at 7-10 seconds.
 */
internal fun sanitizeHeadTotalLength(
    headSize: Int,
    totalLength: Long?,
): Long? {
    if (totalLength == null || totalLength <= 0L) return null
    if (headSize >= HeadChunkCache.MAX_CHUNK_BYTES && totalLength <= headSize.toLong()) {
        return null
    }
    return totalLength
}

internal fun computeHeadChunkWindow(
    position: Long,
    requestedLength: Long,
    headSize: Int,
    totalLength: Long?,
): HeadChunkWindow {
    val safeTotalLength = sanitizeHeadTotalLength(headSize, totalLength)
    val resolvedLength =
        if (requestedLength != C.LENGTH_UNSET.toLong()) {
            val availableFromTotal = safeTotalLength?.let { (it - position).coerceAtLeast(0L) }
            if (availableFromTotal != null) min(requestedLength, availableFromTotal) else requestedLength
        } else {
            safeTotalLength?.let { (it - position).coerceAtLeast(0L) } ?: C.LENGTH_UNSET.toLong()
        }
    val headEndPos =
        if (resolvedLength != C.LENGTH_UNSET.toLong()) {
            min(headSize.toLong(), position + resolvedLength)
        } else {
            headSize.toLong()
        }
    return HeadChunkWindow(resolvedLength = resolvedLength, headEndPos = headEndPos)
}

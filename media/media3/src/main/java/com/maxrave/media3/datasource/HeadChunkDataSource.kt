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
import kotlin.math.min

/**
 * Zero-wait [DataSource] that serves the verified initial byte chunk (`0..N`, up to 128 KB)
 * directly from [HeadChunkCache] in RAM at 0 ms latency — allowing Media3's demuxer and audio
 * decoder to begin audio output immediately without opening a second network socket to re-download
 * byte `0` — and lazily opens [upstreamFactory] from `headEnd` onward only after the RAM prefix is
 * consumed.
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
) {
    private var urlStr: String = ""
    private var headBytes: ByteArray? = null
    private var currentPos: Long = 0L
    private var headEndPos: Long = 0L
    private var bytesRemaining: Long = 0L
    private var upstreamBytesRemaining: Long = C.LENGTH_UNSET.toLong()
    private var tailReconnects: Int = 0
    private var activeUpstream: TailSliceStream? = null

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
        closeActiveUpstreamQuietly()
        headBytes = null
        urlStr = url
        currentPos = position
        headEndPos = 0L
        bytesRemaining = 0L
        upstreamBytesRemaining = C.LENGTH_UNSET.toLong()
        tailReconnects = 0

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
            return window.resolvedLength
        }

        val upstream = openTailSlice()
        val length =
            try {
                upstream.open(position, requestedLength)
            } catch (e: IOException) {
                runCatching { upstream.close() }
                evictHead(url)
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
                        tailReconnects++
                        continue
                    }
                    evictHead(urlStr)
                    throw e
                }
            if (bytesRead == C.RESULT_END_OF_INPUT) {
                val truncated =
                    upstreamBytesRemaining != C.LENGTH_UNSET.toLong() && upstreamBytesRemaining > 0L
                if (truncated) {
                    if (tailReconnects < MAX_TAIL_RECONNECTS && urlStr.isNotEmpty()) {
                        closeActiveUpstreamQuietly()
                        tailReconnects++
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
                if (isNonRetryableClientError(e) || attempt >= MAX_TAIL_OPEN_ATTEMPTS) {
                    evictHead(urlStr)
                    throw e
                }
            }
        }
        evictHead(urlStr)
        throw checkNotNull(lastError)
    }

    private fun canReconnectTail(error: IOException): Boolean =
        tailReconnects < MAX_TAIL_RECONNECTS &&
            urlStr.isNotEmpty() &&
            !isNonRetryableClientError(error)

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
            activeUpstream?.close()
        } finally {
            activeUpstream = null
            headBytes = null
            urlStr = ""
            upstreamBytesRemaining = C.LENGTH_UNSET.toLong()
            tailReconnects = 0
        }
    }

    companion object {
        private const val MAX_TAIL_OPEN_ATTEMPTS = 2
        private const val MAX_TAIL_RECONNECTS = 2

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

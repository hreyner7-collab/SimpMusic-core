package com.maxrave.media3.datasource

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.maxrave.domain.data.player.HeadChunkCache
import com.simpmusic.nativeaudio.RustAudioBridge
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
class HeadChunkDataSource(
    private val upstreamFactory: DataSource.Factory,
) : BaseDataSource(/* isNetwork = */ true) {
    class Factory(
        private val upstreamFactory: DataSource.Factory,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = HeadChunkDataSource(upstreamFactory)
    }

    private var originalSpec: DataSpec? = null
    private var headBytes: ByteArray? = null
    private var currentPos: Long = 0L
    private var headEndPos: Long = 0L
    private var bytesRemaining: Long = 0L
    private var activeUpstream: DataSource? = null
    private var currentUri: Uri? = null
    private var opened: Boolean = false

    override fun open(dataSpec: DataSpec): Long {
        activeUpstream = null
        headBytes = null
        originalSpec = dataSpec
        currentPos = dataSpec.position
        headEndPos = 0L
        bytesRemaining = 0L
        currentUri = dataSpec.uri

        val urlStr = dataSpec.uri.toString()
        val nativeHead =
            if (dataSpec.position >= 0L && RustAudioBridge.isAvailable) {
                RustAudioBridge.getHead(urlStr)
            } else {
                null
            }
        val entry =
            if (nativeHead == null && dataSpec.position >= 0L) {
                HeadChunkCache.get(urlStr)?.also { cached ->
                    if (RustAudioBridge.isAvailable) {
                        RustAudioBridge.putHead(urlStr, cached.bytes, cached.totalLength)
                    }
                }
            } else {
                null
            }

        val resolvedHeadBytes = nativeHead?.first ?: entry?.bytes
        val resolvedTotalLength = nativeHead?.second ?: entry?.totalLength

        if (resolvedHeadBytes != null && dataSpec.position < resolvedHeadBytes.size) {
            transferInitializing(dataSpec)
            headBytes = resolvedHeadBytes
            val window =
                computeHeadChunkWindow(
                    position = dataSpec.position,
                    requestedLength = dataSpec.length,
                    headSize = resolvedHeadBytes.size,
                    totalLength = resolvedTotalLength,
                )
            bytesRemaining = window.resolvedLength
            headEndPos = window.headEndPos
            opened = true
            transferStarted(dataSpec)
            return window.resolvedLength
        }

        transferInitializing(dataSpec)
        val upstream = upstreamFactory.createDataSource()
        val length = upstream.open(dataSpec)
        activeUpstream = upstream
        currentUri = upstream.uri ?: dataSpec.uri
        bytesRemaining = length
        opened = true
        transferStarted(dataSpec)
        return length
    }

    override fun read(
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
            bytesTransferred(toCopy)
            return toCopy
        }

        if (bytesRemaining == 0L) {
            return C.RESULT_END_OF_INPUT
        }

        var upstream = activeUpstream
        if (upstream == null) {
            val spec = checkNotNull(originalSpec)
            val tailSpec = spec.subrange(currentPos - spec.position, bytesRemaining)
            val created = upstreamFactory.createDataSource()
            try {
                created.open(tailSpec)
            } catch (e: IOException) {
                HeadChunkCache.remove(spec.uri.toString())
                RustAudioBridge.removeHead(spec.uri.toString())
                throw e
            }
            activeUpstream = created
            currentUri = created.uri ?: currentUri
            upstream = created
        }

        val maxRead =
            if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                min(length.toLong(), bytesRemaining).toInt()
            } else {
                length
            }
        val bytesRead = upstream.read(buffer, offset, maxRead)
        if (bytesRead == C.RESULT_END_OF_INPUT) {
            return C.RESULT_END_OF_INPUT
        }
        currentPos += bytesRead
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            bytesRemaining = (bytesRemaining - bytesRead).coerceAtLeast(0L)
        }
        bytesTransferred(bytesRead)
        return bytesRead
    }

    override fun getUri(): Uri? = activeUpstream?.uri ?: currentUri

    override fun getResponseHeaders(): Map<String, List<String>> =
        activeUpstream?.responseHeaders ?: emptyMap()

    override fun close() {
        try {
            activeUpstream?.close()
        } finally {
            activeUpstream = null
            headBytes = null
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

internal fun computeHeadChunkWindow(
    position: Long,
    requestedLength: Long,
    headSize: Int,
    totalLength: Long?,
): HeadChunkWindow {
    val resolvedLength =
        if (requestedLength != C.LENGTH_UNSET.toLong()) {
            val availableFromTotal = totalLength?.let { (it - position).coerceAtLeast(0L) }
            if (availableFromTotal != null) min(requestedLength, availableFromTotal) else requestedLength
        } else {
            totalLength?.let { (it - position).coerceAtLeast(0L) } ?: C.LENGTH_UNSET.toLong()
        }
    val headEndPos =
        if (resolvedLength != C.LENGTH_UNSET.toLong()) {
            min(headSize.toLong(), position + resolvedLength)
        } else {
            headSize.toLong()
        }
    return HeadChunkWindow(resolvedLength = resolvedLength, headEndPos = headEndPos)
}

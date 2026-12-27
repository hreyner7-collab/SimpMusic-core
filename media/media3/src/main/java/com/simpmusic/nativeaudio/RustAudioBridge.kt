package com.simpmusic.nativeaudio

import com.maxrave.logger.Logger
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "RustAudioBridge"

/**
 * Android JNI bridge to the native Rust audio stream-proxy & zero-GC RAM head-chunk cache
 * (`libsimpmusic_audio.so` packaged in `jniLibs/arm64-v8a`).
 *
 * Gracefully degrades to no-op / null when running in JVM unit tests without the Android `.so`.
 */
object RustAudioBridge {
    private val loadAttempted = AtomicBoolean(false)

    @Volatile
    private var loaded: Boolean = false

    val isAvailable: Boolean
        get() {
            ensureLoaded()
            return loaded
        }

    private fun ensureLoaded() {
        if (loadAttempted.get()) return
        if (!loadAttempted.compareAndSet(false, true)) return
        loaded =
            runCatching {
                System.loadLibrary("simpmusic_audio")
                Logger.i(TAG, "Loaded Android native Rust audio engine (libsimpmusic_audio.so)")
                true
            }.onFailure { err ->
                Logger.d(TAG, "Android native Rust audio engine unavailable (${err.message}); using Kotlin fallback")
            }.getOrDefault(false)
    }

    @JvmStatic
    private external fun nativeStartProxy(): Int

    @JvmStatic
    private external fun nativeWrapUrl(
        upstreamUrl: String,
        userAgent: String,
    ): String

    @JvmStatic
    private external fun nativePutHead(
        url: String,
        bytes: ByteArray,
        totalLength: Long,
        contentType: String,
    )

    @JvmStatic
    private external fun nativeGetHead(url: String): ByteArray?

    @JvmStatic
    private external fun nativeGetHeadTotalLength(url: String): Long

    @JvmStatic
    private external fun nativeRemoveHead(url: String)

    @JvmStatic
    private external fun nativePrewarmUrl(
        url: String,
        userAgent: String,
        maxBytes: Int,
    ): Boolean

    @JvmStatic
    private external fun nativeStatsJson(): String

    fun startProxy(): Int = if (isAvailable) runCatching { nativeStartProxy() }.getOrDefault(-1) else -1

    fun wrapUrl(
        upstreamUrl: String,
        userAgent: String,
    ): String? =
        if (isAvailable) {
            runCatching { nativeWrapUrl(upstreamUrl, userAgent) }.getOrNull()
        } else {
            null
        }

    fun putHead(
        url: String,
        bytes: ByteArray,
        totalLength: Long?,
        contentType: String = "application/octet-stream",
    ) {
        if (!isAvailable || bytes.isEmpty()) return
        runCatching {
            nativePutHead(url, bytes, totalLength ?: -1L, contentType)
        }
    }

    fun getHead(url: String): Pair<ByteArray, Long?>? {
        if (!isAvailable) return null
        return runCatching {
            val bytes = nativeGetHead(url) ?: return null
            val total = nativeGetHeadTotalLength(url).takeIf { it > 0L }
            bytes to total
        }.getOrNull()
    }

    fun removeHead(url: String) {
        if (!isAvailable) return
        runCatching { nativeRemoveHead(url) }
    }

    fun prewarmUrl(
        url: String,
        userAgent: String,
        maxBytes: Int = 256 * 1024,
    ): Boolean =
        if (isAvailable) {
            runCatching { nativePrewarmUrl(url, userAgent, maxBytes) }.getOrDefault(false)
        } else {
            false
        }

    fun statsJson(): String =
        if (isAvailable) {
            runCatching { nativeStatsJson() }.getOrDefault("{}")
        } else {
            "{\"available\":false}"
        }
}

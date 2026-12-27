package com.maxrave.kotlinytmusicscraper

import com.maxrave.logger.Logger
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "RustYouTubeRacer"

actual object RustYouTubeRacer {
    private val loadAttempted = AtomicBoolean(false)

    @Volatile
    private var loaded: Boolean = false

    actual val isAvailable: Boolean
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
                Logger.i(TAG, "Loaded Android native Rust YouTube racer (libsimpmusic_audio.so)")
                true
            }.onFailure { err ->
                Logger.d(TAG, "Android native Rust YouTube racer unavailable (${err.message}); using Kotlin fallback")
            }.getOrDefault(false)
    }

    @JvmStatic
    private external fun nativeRacePlayer(
        videoId: String,
        gl: String,
        hl: String,
        timeoutMs: Long,
    ): String

    @JvmStatic
    private external fun nativeWarmUpVisitor(): Boolean

    @JvmStatic
    private external fun nativeGetHead(url: String): ByteArray?

    @JvmStatic
    private external fun nativeGetHeadTotalLength(url: String): Long

    actual fun warmUpVisitor(): Boolean {
        if (!isAvailable) return false
        return runCatching { nativeWarmUpVisitor() }
            .onFailure { Logger.d(TAG, "nativeWarmUpVisitor failed: ${it.message}") }
            .getOrDefault(false)
    }

    actual fun racePlayer(
        videoId: String,
        gl: String,
        hl: String,
        timeoutMs: Long,
    ): RustRaceResult? {
        if (!isAvailable) return null
        return runCatching {
            val rawJson = nativeRacePlayer(videoId, gl.ifBlank { "GB" }, hl.ifBlank { "en" }, timeoutMs)
            if (rawJson.isBlank()) return null
            rustRacerJson.decodeFromString<RustRaceResult>(rawJson)
        }.onFailure { err ->
            Logger.w(TAG, "nativeRacePlayer failed for $videoId: ${err.message}")
        }.getOrNull()
    }

    actual fun getHeadChunk(url: String): Pair<ByteArray, Long?>? {
        if (!isAvailable || url.isBlank()) return null
        return runCatching {
            val bytes = nativeGetHead(url) ?: return null
            if (bytes.isEmpty()) return null
            val total = nativeGetHeadTotalLength(url).takeIf { it > 0L }
            bytes to total
        }.getOrNull()
    }
}

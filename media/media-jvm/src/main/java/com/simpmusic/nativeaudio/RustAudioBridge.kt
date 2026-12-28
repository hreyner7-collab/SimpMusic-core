package com.simpmusic.nativeaudio

import com.maxrave.logger.Logger
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "RustAudioBridge"

/**
 * JNI bridge to the native Rust audio stream-proxy & zero-GC RAM head-chunk cache
 * (`simpmusic_audio.dll` on Windows x64).
 *
 * All native calls are guarded by [isAvailable] so unit tests or platforms without the native
 * binary fall back transparently to the pure-Kotlin implementation.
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
                val os = System.getProperty("os.name").orEmpty().lowercase()
                val arch = System.getProperty("os.arch").orEmpty().lowercase()
                val resourcePath =
                    when {
                        os.contains("win") && (arch.contains("64") || arch.contains("amd64")) ->
                            "/native/windows-x64/simpmusic_audio.dll"
                        os.contains("mac") && arch.contains("aarch64") ->
                            "/native/macos-arm64/libsimpmusic_audio.dylib"
                        os.contains("linux") && (arch.contains("64") || arch.contains("amd64")) ->
                            "/native/linux-x64/libsimpmusic_audio.so"
                        else -> null
                    }
                val stream = resourcePath?.let { RustAudioBridge::class.java.getResourceAsStream(it) }
                if (stream != null) {
                    val ext = resourcePath.substringAfterLast('.', "dll")
                    val tempDir = File(System.getProperty("java.io.tmpdir"), "simpmusic-native")
                    tempDir.mkdirs()
                    val tempLib = File(tempDir, "simpmusic_audio_${System.nanoTime()}.$ext")
                    tempLib.deleteOnExit()
                    stream.use { input ->
                        Files.copy(input, tempLib.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                    System.load(tempLib.absolutePath)
                    Logger.i(TAG, "Loaded native Rust audio engine from resource $resourcePath")
                    true
                } else {
                    System.loadLibrary("simpmusic_audio")
                    Logger.i(TAG, "Loaded native Rust audio engine from java.library.path")
                    true
                }
            }.onFailure { err ->
                Logger.d(TAG, "Native Rust audio engine unavailable (${err.message}); using Kotlin fallback")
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
    private external fun nativeWrapUrlWithVideoId(
        upstreamUrl: String,
        userAgent: String,
        videoId: String,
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
        videoId: String? = null,
    ): String? =
        if (isAvailable) {
            if (!videoId.isNullOrBlank()) {
                runCatching { nativeWrapUrlWithVideoId(upstreamUrl, userAgent, videoId) }
                    .getOrElse {
                        runCatching { nativeWrapUrl(upstreamUrl, userAgent) }.getOrNull()
                    }
            } else {
                runCatching { nativeWrapUrl(upstreamUrl, userAgent) }.getOrNull()
            }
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

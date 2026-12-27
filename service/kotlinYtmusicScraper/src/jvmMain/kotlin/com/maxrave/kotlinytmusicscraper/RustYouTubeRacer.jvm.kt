package com.maxrave.kotlinytmusicscraper

import com.maxrave.logger.Logger
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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
                // If RustAudioBridge (in media-jvm) is on the classpath, trigger its loader first
                // so the JVM process loads simpmusic_audio.dll ONCE and shares the same Rust
                // EngineState RAM cache between the racer and the localhost streaming proxy.
                val bridgeLoaded =
                    runCatching {
                        val bridgeClass = Class.forName("com.simpmusic.nativeaudio.RustAudioBridge")
                        val instance = bridgeClass.getField("INSTANCE").get(null)
                        val isAvail = bridgeClass.getMethod("isAvailable").invoke(instance) as? Boolean
                        isAvail == true
                    }.getOrDefault(false)
                if (bridgeLoaded) {
                    Logger.i(TAG, "Reusing native Rust library loaded by RustAudioBridge")
                    return@runCatching true
                }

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
                val stream = resourcePath?.let { RustYouTubeRacer::class.java.getResourceAsStream(it) }
                if (stream != null) {
                    val ext = resourcePath.substringAfterLast('.', "dll")
                    val tempDir = File(System.getProperty("java.io.tmpdir"), "simpmusic-native")
                    tempDir.mkdirs()
                    val tempLib = File(tempDir, "simpmusic_audio_racer_${System.nanoTime()}.$ext")
                    tempLib.deleteOnExit()
                    stream.use { input ->
                        Files.copy(input, tempLib.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                    System.load(tempLib.absolutePath)
                    Logger.i(TAG, "Loaded native Rust YouTube racer from resource $resourcePath")
                    true
                } else {
                    System.loadLibrary("simpmusic_audio")
                    Logger.i(TAG, "Loaded native Rust YouTube racer from java.library.path")
                    true
                }
            }.onFailure { err ->
                Logger.d(TAG, "Native Rust YouTube racer unavailable (${err.message}); using Kotlin fallback")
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

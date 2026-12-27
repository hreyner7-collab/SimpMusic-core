package com.maxrave.kotlinytmusicscraper

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class RustRacedStream(
    val itag: Int,
    val url: String,
    @SerialName("mime_type")
    val mimeType: String = "",
    val bitrate: Long = 0L,
    @SerialName("content_length")
    val contentLength: Long? = null,
)

@Serializable
data class RustRaceResult(
    val ok: Boolean = false,
    @SerialName("video_id")
    val videoId: String = "",
    @SerialName("winner_client")
    val winnerClient: String = "",
    @SerialName("elapsed_ms")
    val elapsedMs: Long = 0L,
    @SerialName("best_audio_itag")
    val bestAudioItag: Int = 0,
    @SerialName("best_audio_url")
    val bestAudioUrl: String = "",
    @SerialName("user_agent")
    val userAgent: String = "",
    val title: String? = null,
    val author: String? = null,
    @SerialName("length_seconds")
    val lengthSeconds: String? = null,
    @SerialName("is_live")
    val isLive: Boolean = false,
    @SerialName("hls_manifest_url")
    val hlsManifestUrl: String? = null,
    @SerialName("head_cached_bytes")
    val headCachedBytes: Int = 0,
    val streams: List<RustRacedStream> = emptyList(),
    val diagnostics: List<String> = emptyList(),
)

internal val rustRacerJson =
    Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

/**
 * Multiplatform bridge to the native Rust 6-client parallel YouTube InnerTube player racer
 * (`simpmusic_audio`).
 *
 * - JVM (Windows/macOS/Linux): loads `simpmusic_audio` from `/native/<os-arch>/` resource or `java.library.path`.
 * - Android: loads `libsimpmusic_audio.so` from `jniLibs/arm64-v8a`.
 * - iOS: clean no-op returning `isAvailable = false`.
 */
expect object RustYouTubeRacer {
    val isAvailable: Boolean

    fun warmUpVisitor(): Boolean

    fun racePlayer(
        videoId: String,
        gl: String = "GB",
        hl: String = "en",
        timeoutMs: Long = 6_000L,
    ): RustRaceResult?

    fun getHeadChunk(url: String): Pair<ByteArray, Long?>?
}

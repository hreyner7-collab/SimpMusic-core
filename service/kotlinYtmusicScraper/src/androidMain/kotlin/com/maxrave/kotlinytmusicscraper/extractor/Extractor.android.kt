package com.maxrave.kotlinytmusicscraper.extractor

import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import com.maxrave.kotlinytmusicscraper.models.SongItem
import com.maxrave.kotlinytmusicscraper.models.response.DownloadProgress
import com.maxrave.kotlinytmusicscraper.utils.normalizeCookieString
import com.maxrave.logger.Logger
import dev.maxrave.pipepipe.extractor.NewPipe
import dev.maxrave.pipepipe.extractor.ServiceList
import dev.maxrave.pipepipe.extractor.services.youtube.YoutubeApiDecoder
import dev.maxrave.pipepipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager as PipePipeJsPlayerManager
import dev.maxrave.pipepipe.extractor.stream.StreamInfo
import okio.FileSystem
import okio.IOException
import okio.Path.Companion.toPath
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import org.schabi.newpipe.extractor.NewPipe as BraveNewPipe
import org.schabi.newpipe.extractor.ServiceList as BraveServiceList
import org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager as BraveJsPlayerManager
import org.schabi.newpipe.extractor.stream.StreamInfo as BraveStreamInfo

private const val TAG = "Extractor"
private const val LOCAL_TIER = "local"
private const val REMOTE_TIER = "pipepipe.dev"
private const val CLIENT_VISIONOS = "visionos"
private const val CLIENT_WEB = "web"
private const val CLIENT_TV_DOWNGRADED = "tv_downgraded"
private const val JS_CACHE_MAX_AGE_MS = 4L * 60L * 60L * 1000L

actual class Extractor {
    private var newPipeDownloader = NewPipeDownloaderImpl(proxy = null)
    private var braveNewPipeDownloader = BraveNewPipeDownloaderImpl(proxy = null)
    private val faradayDecoder = FaradayJsDecoder()
    private val extractorLock = ReentrantLock()

    @Volatile
    private var savedCookie: String = ""

    @Volatile
    private var remoteTierFailures: Int = 0

    @Volatile
    private var remoteTierCooldownUntilMs: Long = 0L

    @Volatile
    private var lastJsCacheResetAtMs: Long = System.currentTimeMillis()

    private data class PipePipeAttempt(
        val streams: List<Pair<Int, String>>?,
        val botBlocked: Boolean = false,
    )

    actual fun init() {
        NewPipe.init(newPipeDownloader)
        BraveNewPipe.init(braveNewPipeDownloader)
        YoutubeApiDecoder.setLocalDecoder(faradayDecoder)
    }

    actual fun warmUp() {
        faradayDecoder.warmUp()
    }

    actual fun invalidateDecoder() {
        faradayDecoder.invalidate()
        runCatching { PipePipeJsPlayerManager.clearAllCaches() }
        runCatching { BraveJsPlayerManager.clearAllCaches() }
        remoteTierFailures = 0
        remoteTierCooldownUntilMs = 0L
        lastJsCacheResetAtMs = System.currentTimeMillis()
    }

    actual fun logIn(cookie: String?) {
        val normalized = cookie?.takeIf { it.isNotBlank() }?.let(::normalizeCookieString).orEmpty()
        savedCookie = normalized
        ServiceList.YouTube.tokens = normalized
    }

    private fun isBotCheckError(e: Throwable): Boolean {
        if (e::class.simpleName == "AntiBotException") return true
        val msg = e.message.orEmpty()
        return msg.contains("Sign in to confirm", ignoreCase = true) ||
            msg.contains("LOGIN_REQUIRED", ignoreCase = true) ||
            msg.contains("not a bot", ignoreCase = true)
    }

    actual fun newPipePlayer(
        videoId: String,
        noLogIn: Boolean,
    ): List<Pair<Int, String>> {
        val acquired =
            try {
                extractorLock.tryLock(1_500L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return emptyList()
            }
        if (!acquired) return emptyList()
        try {
            if (Thread.currentThread().isInterrupted) return emptyList()
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastJsCacheResetAtMs >= JS_CACHE_MAX_AGE_MS) {
                Logger.i(TAG, "Rotating PipePipe/BravePipe JS player caches after 4h TTL")
                runCatching { PipePipeJsPlayerManager.clearAllCaches() }
                runCatching { BraveJsPlayerManager.clearAllCaches() }
                remoteTierFailures = 0
                remoteTierCooldownUntilMs = 0L
                lastJsCacheResetAtMs = nowMs
            }
            val effectiveCookie = if (noLogIn) "" else savedCookie
            ServiceList.YouTube.tokens = effectiveCookie
            val isSignedIn = effectiveCookie.isNotBlank()
            val primaryClient = if (isSignedIn) CLIENT_WEB else CLIENT_VISIONOS

            YoutubeApiDecoder.setLocalDecoder(faradayDecoder)
            val localAttempt = pipePipeStreams(videoId, LOCAL_TIER, primaryClient)
            localAttempt.streams?.let { return it }

            if (isSignedIn && !Thread.currentThread().isInterrupted) {
                val tvAttempt = pipePipeStreams(videoId, LOCAL_TIER, CLIENT_TV_DOWNGRADED)
                tvAttempt.streams?.let { return it }

                // Signed-in WEB frequently serves SABR-only or anti-bot challenges; fall back to
                // cookie-less VISIONOS so signed-in sessions keep 100% of anonymous playback reach.
                ServiceList.YouTube.tokens = ""
                val anonVisionAttempt = pipePipeStreams(videoId, LOCAL_TIER, CLIENT_VISIONOS)
                anonVisionAttempt.streams?.let { return it }
            }

            if (Thread.currentThread().isInterrupted) return emptyList()

            val now = System.currentTimeMillis()
            if (now >= remoteTierCooldownUntilMs) {
                YoutubeApiDecoder.setLocalDecoder(null)
                val remoteClient = if (ServiceList.YouTube.tokens.isNullOrBlank()) CLIENT_VISIONOS else primaryClient
                val remoteAttempt = pipePipeStreams(videoId, REMOTE_TIER, remoteClient)
                if (remoteAttempt.streams != null) {
                    remoteTierFailures = 0
                    remoteTierCooldownUntilMs = 0L
                    return remoteAttempt.streams
                }
                val fails = ++remoteTierFailures
                if (fails >= 3) {
                    remoteTierCooldownUntilMs = System.currentTimeMillis() + 2L * 60L * 1000L
                    remoteTierFailures = 0
                }
            }
            if (Thread.currentThread().isInterrupted) return emptyList()

            return braveStreams(videoId)
        } finally {
            ServiceList.YouTube.tokens = savedCookie
            extractorLock.unlock()
        }
    }

    actual fun liveHlsUrl(videoId: String): String? {
        try {
            extractorLock.lockInterruptibly()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        }
        try {
            NewPipe.setYoutubePlayerClient(if (savedCookie.isNotBlank()) CLIENT_WEB else CLIENT_VISIONOS)
            YoutubeApiDecoder.setLocalDecoder(faradayDecoder)
            pipePipeLiveHlsUrl(videoId, LOCAL_TIER)?.let { return it }
            if (Thread.currentThread().isInterrupted) return null
            YoutubeApiDecoder.setLocalDecoder(null)
            pipePipeLiveHlsUrl(videoId, REMOTE_TIER)?.let { return it }
            if (Thread.currentThread().isInterrupted) return null
            return braveLiveHlsUrl(videoId)
        } finally {
            extractorLock.unlock()
        }
    }

    private fun pipePipeLiveHlsUrl(
        videoId: String,
        tier: String,
    ): String? =
        runCatching {
            StreamInfo.getInfo(ServiceList.YouTube, "https://music.youtube.com/watch?v=$videoId").hlsUrl
        }.onFailure {
            Logger.w(TAG, "PipePipe[$tier] live extraction failed for $videoId: ${it.message}")
        }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?.also {
                ExtractSource.record(videoId, "PipePipe · $tier · live")
                Logger.d(TAG, "live HLS from PipePipe[$tier] for $videoId")
            }

    private fun braveLiveHlsUrl(videoId: String): String? =
        runCatching {
            BraveStreamInfo.getInfo(BraveServiceList.YouTube, "https://www.youtube.com/watch?v=$videoId").hlsUrl
        }.onFailure {
            Logger.w(TAG, "BravePipe live extraction failed for $videoId: ${it.message}")
        }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?.also {
                ExtractSource.record(videoId, "BravePipe · live")
                Logger.d(TAG, "live HLS from BravePipe for $videoId")
            }

    private fun pipePipeStreams(
        videoId: String,
        tier: String,
        playerClient: String,
    ): PipePipeAttempt {
        try {
            NewPipe.setYoutubePlayerClient(playerClient)
            val streamInfo =
                StreamInfo.getInfo(ServiceList.YouTube, "https://music.youtube.com/watch?v=$videoId")
            val streamsList = streamInfo.audioStreams + streamInfo.videoStreams + streamInfo.videoOnlyStreams
            val temp =
                streamsList
                    .mapNotNull {
                        (it.itagItem?.id ?: return@mapNotNull null) to it.content
                    }.toMutableList()
            val manifest = streamInfo.dashMpdUrl.takeIf { !it.isNullOrEmpty() } ?: streamInfo.hlsUrl
            if (!manifest.isNullOrEmpty()) temp.add(96 to manifest)
            val pipeResult = temp.toList()
            if (!pipeResult.hasRequiredItags()) {
                Logger.d(TAG, "PipePipe[$tier/$playerClient] missing required itags for $videoId (got=${pipeResult.map { it.first }})")
                return PipePipeAttempt(null)
            }
            if (!pipeResult.headCheckRandomStream()) {
                Logger.d(TAG, "PipePipe[$tier/$playerClient] stream URL HEAD check failed (non 2xx) for $videoId")
                if (tier == LOCAL_TIER) {
                    faradayDecoder.invalidate()
                }
                return PipePipeAttempt(null)
            }
            if (tier == LOCAL_TIER) {
                faradayDecoder.markCurrentSolverVerified()
            }
            val label = if (tier == LOCAL_TIER) faradayDecoder.lastOutcomeLabel else REMOTE_TIER
            ExtractSource.record(videoId, "PipePipe · $label")
            Logger.d(TAG, "extract source=PipePipe[$tier/$playerClient] itags=${pipeResult.map { it.first }} for $videoId")
            return PipePipeAttempt(pipeResult)
        } catch (e: Throwable) {
            Logger.w(TAG, "PipePipe[$tier/$playerClient] extractor failed for $videoId: ${e.message}")
            return PipePipeAttempt(null, botBlocked = isBotCheckError(e))
        }
    }

    private fun braveStreams(videoId: String): List<Pair<Int, String>> =
        runCatching {
            val streamInfo =
                BraveStreamInfo.getInfo(BraveServiceList.YouTube, "https://www.youtube.com/watch?v=$videoId")
            val streamsList = streamInfo.audioStreams + streamInfo.videoStreams + streamInfo.videoOnlyStreams
            val temp =
                streamsList
                    .mapNotNull {
                        (it.itagItem?.id ?: return@mapNotNull null) to it.content
                    }.toMutableList()
            val manifest = streamInfo.dashMpdUrl.takeIf { !it.isNullOrEmpty() } ?: streamInfo.hlsUrl
            if (!manifest.isNullOrEmpty()) temp.add(96 to manifest)
            val result = temp.toList()
            if (result.isEmpty() || !result.headCheckRandomStream()) {
                Logger.d(TAG, "BravePipe stream URL HEAD check failed or empty for $videoId")
                return@runCatching emptyList()
            }
            ExtractSource.record(videoId, "BravePipe")
            Logger.d(TAG, "extract source=BravePipe itags=${result.map { pair -> pair.first }} for $videoId")
            result
        }.onFailure {
            Logger.w(TAG, "BravePipe extractor failed for $videoId: ${it.message}")
        }.getOrElse { emptyList() }

    actual fun mergeAudioVideoDownload(filePath: String): DownloadProgress {
        val command =
            listOf(
                "-i",
                ("$filePath.mp4"),
                "-i",
                ("$filePath.webm"),
                "-c:v",
                "copy",
                "-c:a",
                "aac",
                "-map",
                "0:v:0",
                "-map",
                "1:a:0",
                "-shortest",
                "$filePath-SimpMusic.mp4",
            ).joinToString(" ")

        if (FileSystem.SYSTEM.exists("$filePath-SimpMusic.mp4".toPath())) {
            FileSystem.SYSTEM.delete("$filePath-SimpMusic.mp4".toPath())
        }

        val session =
            FFmpegKit.execute(
                command,
            )
        if (ReturnCode.isSuccess(session.returnCode)) {
            // SUCCESS
            Logger.d(TAG, "Command succeeded ${session.state}, ${session.returnCode}")
            try {
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
                FileSystem.SYSTEM.delete("$filePath.mp4".toPath())
            } catch (e: IOException) {
                e.printStackTrace()
            }
            return (DownloadProgress.VIDEO_DONE)
        } else if (ReturnCode.isCancel(session.returnCode)) {
            // CANCEL
            Logger.d(TAG, "Command cancelled ${session.state}, ${session.returnCode}")
            try {
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
                FileSystem.SYSTEM.delete("$filePath.mp4".toPath())
            } catch (e: IOException) {
                e.printStackTrace()
            }
            return (DownloadProgress.failed(session.failStackTrace ?: "Command cancelled"))
        } else {
            // FAILURE
            Logger.d(TAG, "Command failed ${session.state}, ${session.returnCode}, ${session.failStackTrace}")
            try {
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
                FileSystem.SYSTEM.delete("$filePath.mp4".toPath())
            } catch (e: IOException) {
                e.printStackTrace()
            }
            return (DownloadProgress.failed(session.failStackTrace ?: "FFmpeg command failed"))
        }
    }

    actual fun saveAudioWithThumbnail(
        filePath: String,
        track: SongItem,
    ): DownloadProgress {
        val command =
            listOf(
                "-i",
                ("$filePath.webm"),
                "-q:a 0",
                "$filePath.mp3",
            ).joinToString(" ")

        try {
            if (FileSystem.SYSTEM.exists("$filePath.mp3".toPath())) {
                FileSystem.SYSTEM.delete("$filePath.mp3".toPath())
            }
            if (FileSystem.SYSTEM.exists("$filePath-simpmusic.mp3".toPath())) {
                FileSystem.SYSTEM.delete("$filePath-simpmusic.mp3".toPath())
            }
        } catch (e: IOException) {
            e.printStackTrace()
        }

        val session =
            FFmpegKit.execute(
                command,
            )
        if (ReturnCode.isSuccess(session.returnCode)) {
            // SUCCESS
            Logger.d(TAG, "Command succeeded ${session.state}, ${session.returnCode}")
            try {
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
            } catch (e: IOException) {
                e.printStackTrace()
            }
        } else if (ReturnCode.isCancel(session.returnCode)) {
            // CANCEL
            Logger.d(TAG, "Command cancelled ${session.state}, ${session.returnCode}")
            try {
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
            } catch (e: IOException) {
                e.printStackTrace()
            }
            return (DownloadProgress.failed("Error"))
        } else {
            // FAILURE
            Logger.d(TAG, "Command failed ${session.state}, ${session.returnCode}, ${session.failStackTrace}")
            try {
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
            } catch (e: IOException) {
                e.printStackTrace()
            }
            return (DownloadProgress.failed("Error"))
        }

        val commandInject =
            listOf(
                "-i",
                "$filePath.mp3",
                "-i $filePath.jpg",
                "-map 0:a",
                "-map 1:v",
                "-c copy",
                "-id3v2_version 3",
                "-metadata",
                "title=\"${track.title}\"",
                "-metadata",
                "artist=\"${track.artists.joinToString(", ") { it.name }}\"",
                "-metadata",
                "album=\"${track.album?.name ?: track.title}\"",
                "-disposition:v:0 attached_pic",
                "$filePath-simpmusic.mp3",
            ).joinToString(" ")
        val sessionInject =
            FFmpegKit.execute(
                commandInject,
            )
        if (ReturnCode.isSuccess(sessionInject.returnCode)) {
            // SUCCESS
            Logger.d(TAG, "Command succeeded ${sessionInject.state}, ${sessionInject.returnCode}")
            try {
                FileSystem.SYSTEM.delete("$filePath.mp3".toPath())
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
            } catch (e: IOException) {
                e.printStackTrace()
            }
            return (DownloadProgress.AUDIO_DONE)
        } else if (ReturnCode.isCancel(sessionInject.returnCode)) {
            // CANCEL
            Logger.d(TAG, "Command cancelled ${sessionInject.state}, ${sessionInject.returnCode}")
            try {
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
                FileSystem.SYSTEM.delete("$filePath-simpmusic.mp3".toPath())
            } catch (e: IOException) {
                e.printStackTrace()
            }
            return (DownloadProgress.failed("Error"))
        } else {
            // FAILURE
            Logger.d(TAG, "Command failed ${sessionInject.state}, ${sessionInject.returnCode}, ${sessionInject.failStackTrace}")
            try {
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
                FileSystem.SYSTEM.delete("$filePath-simpmusic.mp3".toPath())
            } catch (e: IOException) {
                e.printStackTrace()
            }
            return (DownloadProgress.failed("Error"))
        }
    }
}
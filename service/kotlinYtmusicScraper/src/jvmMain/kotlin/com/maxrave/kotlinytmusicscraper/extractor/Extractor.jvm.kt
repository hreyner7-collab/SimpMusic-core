package com.maxrave.kotlinytmusicscraper.extractor

import com.maxrave.kotlinytmusicscraper.models.SongItem
import com.maxrave.kotlinytmusicscraper.models.response.DownloadProgress
import com.maxrave.kotlinytmusicscraper.utils.normalizeCookieString
import com.maxrave.logger.Logger
import dev.maxrave.pipepipe.extractor.NewPipe
import dev.maxrave.pipepipe.extractor.ServiceList
import dev.maxrave.pipepipe.extractor.services.youtube.YoutubeApiDecoder
import dev.maxrave.pipepipe.extractor.stream.StreamInfo
import java.util.concurrent.locks.ReentrantLock
import org.schabi.newpipe.extractor.NewPipe as BraveNewPipe
import org.schabi.newpipe.extractor.ServiceList as BraveServiceList
import org.schabi.newpipe.extractor.stream.StreamInfo as BraveStreamInfo

private const val TAG = "Extractor"
private const val LOCAL_TIER = "local"
private const val REMOTE_TIER = "pipepipe.dev"
private const val CLIENT_VISIONOS = "visionos"
private const val CLIENT_WEB = "web"
private const val CLIENT_TV_DOWNGRADED = "tv_downgraded"

actual class Extractor {
    private var newPipeDownloader = NewPipeDownloaderImpl(proxy = null)
    private var braveNewPipeDownloader = BraveNewPipeDownloaderImpl(proxy = null)
    private val faradayDecoder = FaradayJsDecoder()
    private val extractorLock = ReentrantLock()

    @Volatile
    private var savedCookie: String = ""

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
        try {
            extractorLock.lockInterruptibly()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return emptyList()
        }
        try {
            if (Thread.currentThread().isInterrupted) return emptyList()
            val effectiveCookie = if (noLogIn) "" else savedCookie
            ServiceList.YouTube.tokens = effectiveCookie
            val isSignedIn = effectiveCookie.isNotBlank()
            // Signed-in users route PipePipe through "web" so PipePipe attaches Cookie + SAPISIDHASH
            // and populates webStreamingData instead of failing on anonymous "visionos" bot checks.
            val primaryClient = if (isSignedIn) CLIENT_WEB else CLIENT_VISIONOS

            // Tier 1 — ciphers solved locally.
            // Re-registered every time: PipePipe drops the local decoder for good the first time it
            // throws, and the getter is package-private so its state cannot be read from here.
            YoutubeApiDecoder.setLocalDecoder(faradayDecoder)
            val localAttempt = pipePipeStreams(videoId, LOCAL_TIER, primaryClient)
            localAttempt.streams?.let { return it }

            if (localAttempt.botBlocked) {
                // Short-circuit: pipepipe.dev only changes JS cipher solving and cannot bypass a
                // YouTube bot-check; anonymous BravePipe also hits anonymous visionos.
                if (isSignedIn && primaryClient == CLIENT_WEB && !Thread.currentThread().isInterrupted) {
                    val tvAttempt = pipePipeStreams(videoId, LOCAL_TIER, CLIENT_TV_DOWNGRADED)
                    tvAttempt.streams?.let { return it }
                }
                return emptyList()
            }

            if (Thread.currentThread().isInterrupted) return emptyList()

            // Tier 2 — same extractor with no local decoder at all, so every challenge is solved at
            // api.pipepipe.dev. This is the tier a 403/cipher failure from tier 1 must reach.
            YoutubeApiDecoder.setLocalDecoder(null)
            val remoteAttempt = pipePipeStreams(videoId, REMOTE_TIER, primaryClient)
            remoteAttempt.streams?.let { return it }
            if (remoteAttempt.botBlocked || Thread.currentThread().isInterrupted) return emptyList()

            // Tier 3 — a different extractor entirely.
            return braveStreams(videoId)
        } finally {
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
            // The same three tiers as newPipePlayer, in the same order and for the same reasons.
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

    /**
     * One PipePipe extraction with whatever decoder is currently registered. Returns null streams
     * when the attempt produced nothing usable, plus [PipePipeAttempt.botBlocked] so the caller
     * can short-circuit redundant tiers on anti-bot rejections.
     */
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
            Logger.d(TAG, "extract source=BravePipe itags=${result.map { it.first }} for $videoId")
            result
        }.onFailure {
            Logger.w(TAG, "BravePipe extractor failed for $videoId: ${it.message}")
        }.getOrElse { emptyList() }

    actual fun mergeAudioVideoDownload(filePath: String): DownloadProgress = DownloadProgress.failed("Not supported on JVM")

    actual fun saveAudioWithThumbnail(
        filePath: String,
        track: SongItem,
    ): DownloadProgress = DownloadProgress.AUDIO_DONE
}
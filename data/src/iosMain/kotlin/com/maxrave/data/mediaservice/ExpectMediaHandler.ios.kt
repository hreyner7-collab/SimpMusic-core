package com.maxrave.data.mediaservice

import com.maxrave.common.ASC
import com.maxrave.common.CUSTOM_ORDER
import com.maxrave.common.Config.ALBUM_CLICK
import com.maxrave.common.Config.PLAYLIST_CLICK
import com.maxrave.common.Config.RADIO_CLICK
import com.maxrave.common.Config.RECOVER_TRACK_QUEUE
import com.maxrave.common.Config.SHARE
import com.maxrave.common.Config.SONG_CLICK
import com.maxrave.common.Config.VIDEO_CLICK
import com.maxrave.common.DESC
import com.maxrave.common.LOCAL_PLAYLIST_ID
import com.maxrave.common.LOCAL_PLAYLIST_ID_SAVED_QUEUE
import com.maxrave.common.TITLE
import com.maxrave.data.db.Converters
import com.maxrave.domain.data.entities.NewFormatEntity
import com.maxrave.domain.data.entities.SongEntity
import com.maxrave.domain.data.model.browse.album.Track
import com.maxrave.domain.data.model.mediaService.SponsorSkipSegments
import com.maxrave.domain.data.model.streams.YouTubeWatchEndpoint
import com.maxrave.domain.data.player.AudioOutput
import com.maxrave.domain.data.player.AudioOutputKind
import com.maxrave.domain.data.player.GenericCastState
import com.maxrave.domain.data.player.GenericCommandButton
import com.maxrave.domain.data.player.GenericMediaItem
import com.maxrave.domain.data.player.GenericMediaMetadata
import com.maxrave.domain.data.player.GenericPlaybackParameters
import com.maxrave.domain.data.player.PlayerConstants
import com.maxrave.domain.data.player.PlayerError
import com.maxrave.domain.extension.now
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.manager.DataStoreManager.Values.FALSE
import com.maxrave.domain.manager.DataStoreManager.Values.TRUE
import com.maxrave.domain.mediaservice.handler.ControlState
import com.maxrave.domain.mediaservice.handler.MediaPlayerHandler
import com.maxrave.domain.mediaservice.handler.NowPlayingTrackState
import com.maxrave.domain.mediaservice.handler.PlayerEvent
import com.maxrave.domain.mediaservice.handler.PlaylistType
import com.maxrave.domain.mediaservice.handler.QueueData
import com.maxrave.domain.mediaservice.handler.RepeatState
import com.maxrave.domain.mediaservice.handler.SimpleMediaState
import com.maxrave.domain.mediaservice.handler.SleepTimerState
import com.maxrave.domain.mediaservice.handler.ToastType
import com.maxrave.domain.mediaservice.player.MediaPlayerInterface
import com.maxrave.domain.mediaservice.player.MediaPlayerListener
import com.maxrave.domain.repository.AnalyticsRepository
import com.maxrave.domain.repository.DiscordRepository
import com.maxrave.domain.repository.LocalPlaylistRepository
import com.maxrave.domain.repository.SongRepository
import com.maxrave.domain.repository.StreamRepository
import com.maxrave.domain.utils.FilterState
import com.maxrave.domain.utils.Resource
import com.maxrave.domain.utils.smartArtistSpacedShuffle
import com.maxrave.domain.utils.toArrayListTrack
import com.maxrave.domain.utils.toSongEntity
import com.maxrave.domain.utils.toTrack
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient
import com.maxrave.logger.Logger
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import platform.UIKit.UIApplication
import platform.UIKit.UIBackgroundTaskIdentifier
import platform.UIKit.UIBackgroundTaskInvalid
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionInterruptionOptionKey
import platform.AVFAudio.AVAudioSessionInterruptionOptionShouldResume
import platform.AVFAudio.AVAudioSessionInterruptionTypeBegan
import platform.AVFAudio.AVAudioSessionInterruptionTypeEnded
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.AVFAudio.AVAudioSessionModeDefault
import platform.AVFAudio.AVAudioSessionPortAirPlay
import platform.AVFAudio.AVAudioSessionPortBluetoothA2DP
import platform.AVFAudio.AVAudioSessionPortBluetoothHFP
import platform.AVFAudio.AVAudioSessionPortBluetoothLE
import platform.AVFAudio.AVAudioSessionPortBuiltInSpeaker
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.AVAudioSessionPortHDMI
import platform.AVFAudio.AVAudioSessionPortHeadphones
import platform.AVFAudio.AVAudioSessionPortLineOut
import platform.AVFAudio.AVAudioSessionPortUSBAudio
import platform.AVFAudio.AVAudioSessionRouteChangeNotification
import platform.AVFAudio.AVAudioSessionRouteChangeReasonKey
import platform.AVFAudio.AVAudioSessionRouteChangeReasonOldDeviceUnavailable
import platform.AVFAudio.AVAudioSessionRouteSharingPolicyLongFormAudio
import platform.AVFAudio.currentRoute
import platform.AVFAudio.outputVolume
import platform.AVFAudio.setActive
import platform.AVFoundation.AVAudioTimePitchAlgorithmTimeDomain
import platform.AVFoundation.AVAudioTimePitchAlgorithmVarispeed
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemDidPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeErrorKey
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeNotification
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.CMTimeRangeValue
import platform.AVFoundation.audioTimePitchAlgorithm
import platform.AVFoundation.automaticallyWaitsToMinimizeStalling
import platform.AVFoundation.currentItem
import platform.AVFoundation.currentTime
import platform.AVFoundation.duration
import platform.AVFoundation.loadedTimeRanges
import platform.AVFoundation.pause
import platform.AVFoundation.play
import platform.AVFoundation.preferredForwardBufferDuration
import platform.AVFoundation.rate
import platform.AVFoundation.replaceCurrentItemWithPlayerItem
import platform.AVFoundation.seekToTime
import platform.AVFoundation.volume
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.Foundation.NSValue
import platform.Foundation.dataWithContentsOfURL
import platform.MediaPlayer.MPChangePlaybackPositionCommandEvent
import platform.MediaPlayer.MPMediaItemArtwork
import platform.MediaPlayer.MPMediaItemPropertyAlbumTitle
import platform.MediaPlayer.MPMediaItemPropertyArtist
import platform.MediaPlayer.MPMediaItemPropertyArtwork
import platform.MediaPlayer.MPMediaItemPropertyPlaybackDuration
import platform.MediaPlayer.MPMediaItemPropertyTitle
import platform.MediaPlayer.MPNowPlayingInfoCenter
import platform.MediaPlayer.MPNowPlayingInfoPropertyElapsedPlaybackTime
import platform.MediaPlayer.MPNowPlayingInfoPropertyPlaybackRate
import platform.MediaPlayer.MPRemoteCommandCenter
import platform.MediaPlayer.MPRemoteCommandHandlerStatusCommandFailed
import platform.MediaPlayer.MPRemoteCommandHandlerStatusSuccess
import platform.UIKit.UIGraphicsImageRenderer
import platform.UIKit.UIGraphicsImageRendererFormat
import platform.UIKit.UIImage
import kotlin.concurrent.Volatile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos

private const val IOS_MEDIA_TAG = "IosMediaHandler"

/**
 * Resolves the authoritative track duration on iOS.
 * Apple CoreMedia (`AVPlayerItem.duration`) frequently mis-reports ~2.0x duration on YouTube
 * fragmented MP4 (`itag=140`, `range=0-...`) audio streams. When authoritative metadata duration
 * (from YouTube `dur=` URL parameter, `NewFormatEntity.lengthSeconds`, or `SongEntity.durationSeconds`)
 * is known and `AVPlayerItem.duration` deviates wildly (> max(15s, 25%)), prefer metadata duration.
 */
internal fun resolveAccurateIosDurationMs(
    rawPlayerMs: Long,
    knownMetadataMs: Long,
): Long {
    if (knownMetadataMs > 0L) {
        if (rawPlayerMs <= 0L) return knownMetadataMs
        val toleranceMs = maxOf(15_000L, knownMetadataMs / 4L)
        if (abs(rawPlayerMs - knownMetadataMs) > toleranceMs) {
            return knownMetadataMs
        }
    }
    return rawPlayerMs.coerceAtLeast(0L)
}

internal fun extractStreamUrlDurationMs(url: String): Long {
    val match = Regex("""(?:[?&])dur=([0-9]+(?:\.[0-9]+)?)""").find(url) ?: return 0L
    val sec = match.groupValues.getOrNull(1)?.toDoubleOrNull() ?: return 0L
    return if (sec > 0.0 && sec.isFinite()) (sec * 1000.0).toLong() else 0L
}

actual fun createMediaServiceHandler(
    dataStoreManager: DataStoreManager,
    songRepository: SongRepository,
    streamRepository: StreamRepository,
    localPlaylistRepository: LocalPlaylistRepository,
    analyticsRepository: AnalyticsRepository,
    discordRepository: DiscordRepository,
    coroutineScope: CoroutineScope,
): MediaPlayerHandler =
    IosMediaPlayerHandlerImpl(
        dataStoreManager = dataStoreManager,
        songRepository = songRepository,
        streamRepository = streamRepository,
        localPlaylistRepository = localPlaylistRepository,
        analyticsRepository = analyticsRepository,
        discordRepository = discordRepository,
        coroutineScope = coroutineScope,
    )

@OptIn(ExperimentalForeignApi::class)
private class IosAvMediaPlayer(
    private val onTrackEnded: () -> Unit,
    private val onResolveAndPlay: (GenericMediaItem, Boolean, Long) -> Unit,
    private val onExternalPlayStateChanged: () -> Unit,
    private val onPlaybackSpeedChanged: () -> Unit,
) : MediaPlayerInterface {
    val avPlayer: AVPlayer =
        AVPlayer().apply {
            automaticallyWaitsToMinimizeStalling = true
        }
    val masteringConfig: IosMasteringConfig = IosMasteringConfig()

    private val items: MutableList<GenericMediaItem> = mutableListOf()
    private val shuffledOrder: MutableList<Int> = mutableListOf()
    private val listeners: MutableList<MediaPlayerListener> = mutableListOf()

    private var endObserver: Any? = null
    private var failObserver: Any? = null
    private var interruptionObserver: Any? = null
    private var routeChangeObserver: Any? = null
    private var volumeObserver: Any? = null
    private var wasPlayingBeforeInterruption: Boolean = false
    private var audioSessionConfigured: Boolean = false

    private var _currentIndex: Int = 0
    private var _playbackState: Int = PlayerConstants.STATE_IDLE
    private var _isPlaying: Boolean = false
    private var _fallbackDurationMs: Long = 0L

    private val _audioOutputs = MutableStateFlow<List<AudioOutput>>(emptyList())
    override val audioOutputs: StateFlow<List<AudioOutput>> = _audioOutputs.asStateFlow()

    override var shuffleModeEnabled: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) {
                rebuildShuffleOrder(pinCurrentFirst = true)
            } else {
                shuffledOrder.clear()
            }
            val timeline = getCurrentMediaTimeLine()
            notifyListeners { onShuffleModeEnabledChanged(value, timeline) }
        }

    override var repeatMode: Int = PlayerConstants.REPEAT_MODE_OFF
        set(value) {
            if (field == value) return
            field = value
            notifyListeners { onRepeatModeChanged(value) }
        }

    override var playWhenReady: Boolean = true

    override var playbackParameters: GenericPlaybackParameters = GenericPlaybackParameters.DEFAULT
        set(value) {
            val clampedSpeed = value.speed.coerceIn(0.25f, 4.0f)
            val clampedPitch = value.pitch.coerceIn(0.5f, 2.0f)
            field = GenericPlaybackParameters(speed = clampedSpeed, pitch = clampedPitch)
            applyPlaybackParametersToActivePlayer()
            onPlaybackSpeedChanged()
        }

    override val audioSessionId: Int = PlayerConstants.AUDIO_SESSION_ID_UNSET
    override var volume: Float = 1.0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            avPlayer.volume = field * sleepFadeFactor
            notifyListeners { onVolumeChanged(field) }
        }
    override var sleepFadeFactor: Float = 1.0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            avPlayer.volume = volume * field
        }
    override var crossfadeSuppressed: Boolean = false
    override var albumTrackIds: Set<String> = emptySet()
    override var skipSilenceEnabled: Boolean = false

    init {
        configureAudioSessionOnce(force = true)
        refreshSystemOutputVolume()
        refreshAudioOutputs()
        endObserver =
            NSNotificationCenter.defaultCenter.addObserverForName(
                name = AVPlayerItemDidPlayToEndTimeNotification,
                `object` = null,
                queue = null,
            ) { notification ->
                val finishedItem = notification?.`object`
                if (finishedItem != null && finishedItem !== avPlayer.currentItem) return@addObserverForName
                _isPlaying = false
                _playbackState = PlayerConstants.STATE_ENDED
                notifyListeners {
                    onIsPlayingChanged(false)
                    onPlaybackStateChanged(PlayerConstants.STATE_ENDED)
                }
                onTrackEnded()
            }
        failObserver =
            NSNotificationCenter.defaultCenter.addObserverForName(
                name = AVPlayerItemFailedToPlayToEndTimeNotification,
                `object` = null,
                queue = null,
            ) { notification ->
                val failedItem = notification?.`object`
                if (failedItem != null && failedItem !== avPlayer.currentItem) return@addObserverForName
                val err = notification?.userInfo?.get(AVPlayerItemFailedToPlayToEndTimeErrorKey) as? NSError
                println("SimpMusic iOS: AVPlayerItem failed: ${err?.localizedDescription ?: "unknown error"} (code=${err?.code})")
                _isPlaying = false
                _playbackState = PlayerConstants.STATE_IDLE
                notifyListeners {
                    onIsPlayingChanged(false)
                    onPlaybackStateChanged(PlayerConstants.STATE_IDLE)
                }
                onExternalPlayStateChanged()
            }
        interruptionObserver =
            NSNotificationCenter.defaultCenter.addObserverForName(
                name = AVAudioSessionInterruptionNotification,
                `object` = null,
                queue = null,
            ) { notification ->
                val info = notification?.userInfo ?: return@addObserverForName
                val type = (info[AVAudioSessionInterruptionTypeKey] as? NSNumber)?.unsignedLongValue ?: return@addObserverForName
                when (type) {
                    AVAudioSessionInterruptionTypeBegan -> {
                        wasPlayingBeforeInterruption = isPlaying
                        if (wasPlayingBeforeInterruption) {
                            pause()
                            onExternalPlayStateChanged()
                        }
                    }
                    AVAudioSessionInterruptionTypeEnded -> {
                        configureAudioSessionOnce(force = true)
                        val options = (info[AVAudioSessionInterruptionOptionKey] as? NSNumber)?.unsignedLongValue ?: 0uL
                        if (wasPlayingBeforeInterruption && (options and AVAudioSessionInterruptionOptionShouldResume) != 0uL) {
                            wasPlayingBeforeInterruption = false
                            play()
                            onExternalPlayStateChanged()
                        }
                    }
                }
            }
        routeChangeObserver =
            NSNotificationCenter.defaultCenter.addObserverForName(
                name = AVAudioSessionRouteChangeNotification,
                `object` = null,
                queue = null,
            ) { notification ->
                refreshSystemOutputVolume()
                refreshAudioOutputs()
                val info = notification?.userInfo ?: return@addObserverForName
                val reason = (info[AVAudioSessionRouteChangeReasonKey] as? NSNumber)?.unsignedLongValue ?: return@addObserverForName
                if (reason == AVAudioSessionRouteChangeReasonOldDeviceUnavailable && isPlaying) {
                    pause()
                    onExternalPlayStateChanged()
                }
            }
        volumeObserver =
            NSNotificationCenter.defaultCenter.addObserverForName(
                name = "AVSystemController_SystemVolumeDidChangeNotification",
                `object` = null,
                queue = null,
            ) { _ ->
                refreshSystemOutputVolume()
            }
    }

    private inline fun notifyListeners(block: MediaPlayerListener.() -> Unit) {
        if (listeners.isEmpty()) return
        for (listener in listeners.toList()) {
            runCatching { listener.block() }
        }
    }

    /**
     * Pure stereo long-form playback audio session configured ONCE (and on interruption recovery)
     * so normal track loads and play/pause toggles never block the Main Thread on synchronous
     * CoreAudio session IPC.
     */
    private fun configureAudioSessionOnce(force: Boolean = false) {
        if (audioSessionConfigured && !force) return
        runCatching {
            val session = AVAudioSession.sharedInstance()
            val ok =
                session.setCategory(
                    category = AVAudioSessionCategoryPlayback,
                    mode = AVAudioSessionModeDefault,
                    routeSharingPolicy = AVAudioSessionRouteSharingPolicyLongFormAudio,
                    options = 0uL,
                    error = null,
                )
            if (!ok) {
                session.setCategory(AVAudioSessionCategoryPlayback, error = null)
            }
            session.setActive(true, error = null)
            audioSessionConfigured = true
        }
    }

    fun refreshSystemOutputVolume() {
        runCatching {
            val sysVol = AVAudioSession.sharedInstance().outputVolume
            if (!sysVol.isNaN() && sysVol in 0f..1f) {
                masteringConfig.outputVolume = sysVol
            }
        }
    }

    override fun refreshAudioOutputs() {
        runCatching {
            val route = AVAudioSession.sharedInstance().currentRoute
            val rawOutputs = route.outputs
            val mapped =
                rawOutputs.mapNotNull { entry ->
                    val desc = entry as? AVAudioSessionPortDescription ?: return@mapNotNull null
                    val kind =
                        when (desc.portType) {
                            AVAudioSessionPortBuiltInSpeaker -> AudioOutputKind.DEVICE_SPEAKER
                            AVAudioSessionPortBluetoothA2DP,
                            AVAudioSessionPortBluetoothHFP,
                            AVAudioSessionPortBluetoothLE,
                            -> AudioOutputKind.BLUETOOTH
                            AVAudioSessionPortHeadphones,
                            AVAudioSessionPortLineOut,
                            -> AudioOutputKind.WIRED
                            AVAudioSessionPortUSBAudio -> AudioOutputKind.USB
                            AVAudioSessionPortHDMI -> AudioOutputKind.HDMI
                            AVAudioSessionPortAirPlay -> AudioOutputKind.OTHER
                            else -> AudioOutputKind.OTHER
                        }
                    AudioOutput(
                        id = desc.UID.ifBlank { desc.portName },
                        name = desc.portName.ifBlank { "iPhone Speaker" },
                        kind = kind,
                        isActive = true,
                    )
                }
            _audioOutputs.value =
                if (mapped.isNotEmpty()) {
                    mapped
                } else {
                    listOf(
                        AudioOutput(
                            id = "ios_speaker",
                            name = "iPhone Speaker",
                            kind = AudioOutputKind.DEVICE_SPEAKER,
                            isActive = true,
                        ),
                    )
                }
        }
    }

    fun setFallbackDurationMs(durationMs: Long) {
        if (durationMs > 0L) {
            _fallbackDurationMs = durationMs
        }
    }

    fun clearFallbackDurationMs() {
        _fallbackDurationMs = 0L
    }

    override fun setStudioMasteringEnabled(enabled: Boolean) {
        masteringConfig.studioMasteringEnabled = enabled
    }

    override fun setDynamicLoudnessEnabled(enabled: Boolean) {
        masteringConfig.dynamicLoudnessEnabled = enabled
        if (enabled) {
            refreshSystemOutputVolume()
        }
    }

    override fun setEqualizer(
        bandsDb: List<Float>,
        preampDb: Float,
    ) {
        masteringConfig.updateEqualizer(bandsDb, preampDb)
    }

    private fun applyPlaybackParametersToActivePlayer() {
        val item = avPlayer.currentItem
        if (item != null) {
            item.audioTimePitchAlgorithm =
                if (playbackParameters.pitch != 1.0f) {
                    AVAudioTimePitchAlgorithmVarispeed
                } else {
                    AVAudioTimePitchAlgorithmTimeDomain
                }
        }
        if (_isPlaying) {
            avPlayer.rate = playbackParameters.speed.coerceIn(0.25f, 4.0f)
        }
    }

    private fun rebuildShuffleOrder(pinCurrentFirst: Boolean) {
        shuffledOrder.clear()
        if (items.isEmpty()) return
        val remaining = items.indices.toMutableList()
        if (pinCurrentFirst && _currentIndex in items.indices) {
            remaining.remove(_currentIndex)
            remaining.shuffle()
            shuffledOrder.add(_currentIndex)
            shuffledOrder.addAll(remaining)
        } else {
            remaining.shuffle()
            shuffledOrder.addAll(remaining)
        }
    }

    private fun ensureShuffleOrderSynced() {
        if (!shuffleModeEnabled) return
        if (shuffledOrder.size != items.size) {
            rebuildShuffleOrder(pinCurrentFirst = true)
        }
    }

    fun currentOrderIndex(): Int {
        if (items.isEmpty()) return 0
        if (!shuffleModeEnabled) return _currentIndex.coerceIn(0, items.lastIndex)
        ensureShuffleOrderSynced()
        return shuffledOrder.indexOf(_currentIndex).takeIf { it >= 0 } ?: 0
    }

    fun loadUrlAndPlay(
        url: String,
        autoPlay: Boolean,
        seekPositionMs: Long = 0L,
    ) {
        configureAudioSessionOnce(force = false)
        val nsUrl = NSURL.URLWithString(url) ?: return
        val host = nsUrl.host ?: ""
        val item =
            if (host.contains("googlevideo.com", ignoreCase = true)) {
                val ua =
                    when {
                        url.contains("c=VISIONOS", ignoreCase = true) -> YouTubeClient.VISIONOS.userAgent
                        url.contains("c=IOS", ignoreCase = true) -> YouTubeClient.IOS.userAgent
                        url.contains("c=ANDROID_VR", ignoreCase = true) -> YouTubeClient.ANDROID_VR.userAgent
                        url.contains("c=ANDROID", ignoreCase = true) -> YouTubeClient.ANDROID.userAgent
                        else -> YouTubeClient.USER_AGENT_WEB
                    }
                val asset =
                    AVURLAsset.URLAssetWithURL(
                        URL = nsUrl,
                        options =
                            mapOf(
                                "AVURLAssetHTTPHeaderFieldsKey" to
                                    mapOf(
                                        "User-Agent" to ua,
                                    ),
                            ),
                    )
                AVPlayerItem.playerItemWithAsset(asset)
            } else {
                AVPlayerItem.playerItemWithURL(nsUrl)
            }
        val urlDurMs = extractStreamUrlDurationMs(url)
        if (urlDurMs > 0L) {
            _fallbackDurationMs = urlDurMs
        }
        item.preferredForwardBufferDuration = 15.0
        item.audioTimePitchAlgorithm =
            if (playbackParameters.pitch != 1.0f) {
                AVAudioTimePitchAlgorithmVarispeed
            } else {
                AVAudioTimePitchAlgorithmTimeDomain
            }
        attachStudioMasteringTap(item, masteringConfig)
        avPlayer.replaceCurrentItemWithPlayerItem(item)
        avPlayer.volume = volume * sleepFadeFactor
        if (seekPositionMs > 0L) {
            val target = CMTimeMakeWithSeconds(seekPositionMs / 1000.0, preferredTimescale = 1000)
            avPlayer.seekToTime(target)
        }
        _playbackState = PlayerConstants.STATE_READY
        if (autoPlay) {
            avPlayer.play()
            if (playbackParameters.speed != 1.0f) {
                avPlayer.rate = playbackParameters.speed.coerceIn(0.25f, 4.0f)
            }
            _isPlaying = true
        } else {
            avPlayer.pause()
            _isPlaying = false
        }
        notifyListeners {
            onPlaybackStateChanged(PlayerConstants.STATE_READY)
            onIsPlayingChanged(_isPlaying)
        }
    }

    override fun play() {
        configureAudioSessionOnce(force = false)
        playWhenReady = true
        avPlayer.play()
        if (playbackParameters.speed != 1.0f) {
            avPlayer.rate = playbackParameters.speed.coerceIn(0.25f, 4.0f)
        }
        _isPlaying = true
        _playbackState = PlayerConstants.STATE_READY
        notifyListeners { onIsPlayingChanged(true) }
    }

    override fun pause() {
        playWhenReady = false
        avPlayer.pause()
        _isPlaying = false
        notifyListeners { onIsPlayingChanged(false) }
    }

    override fun stop() {
        playWhenReady = false
        avPlayer.pause()
        avPlayer.replaceCurrentItemWithPlayerItem(null)
        _isPlaying = false
        _fallbackDurationMs = 0L
        _playbackState = PlayerConstants.STATE_IDLE
        notifyListeners {
            onIsPlayingChanged(false)
            onPlaybackStateChanged(PlayerConstants.STATE_IDLE)
        }
    }

    override fun seekTo(positionMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        val target = CMTimeMakeWithSeconds(clamped / 1000.0, preferredTimescale = 1000)
        avPlayer.seekToTime(target)
        notifyListeners { onSeeked(clamped) }
    }

    override fun seekTo(
        mediaItemIndex: Int,
        positionMs: Long,
    ) {
        if (mediaItemIndex in items.indices) {
            val sameItem = mediaItemIndex == _currentIndex && avPlayer.currentItem != null
            _currentIndex = mediaItemIndex
            if (sameItem && positionMs >= 0L) {
                seekTo(positionMs)
                if (playWhenReady && !_isPlaying) {
                    play()
                }
            } else {
                val targetItem = items[mediaItemIndex]
                notifyListeners { onMediaItemTransition(targetItem, PlayerConstants.MEDIA_ITEM_TRANSITION_REASON_SEEK) }
                onResolveAndPlay(targetItem, playWhenReady, positionMs.coerceAtLeast(0L))
            }
        }
    }

    override fun seekBack() {
        seekTo((currentPosition - 10_000L).coerceAtLeast(0L))
    }

    override fun seekForward() {
        val dur = duration
        val target = currentPosition + 10_000L
        seekTo(if (dur > 0L) target.coerceAtMost(dur) else target)
    }

    override fun seekToNext() {
        if (items.isEmpty()) return
        if (shuffleModeEnabled) {
            ensureShuffleOrderSynced()
            val curOrder = currentOrderIndex()
            val nextOrder =
                when {
                    curOrder < shuffledOrder.lastIndex -> curOrder + 1
                    repeatMode == PlayerConstants.REPEAT_MODE_ALL -> 0
                    else -> return
                }
            val nextUnshuffled = shuffledOrder.getOrNull(nextOrder) ?: return
            _currentIndex = nextUnshuffled
            val item = items[nextUnshuffled]
            playWhenReady = true
            notifyListeners { onMediaItemTransition(item, PlayerConstants.MEDIA_ITEM_TRANSITION_REASON_SEEK) }
            onResolveAndPlay(item, true, 0L)
        } else {
            val nextIdx =
                when {
                    _currentIndex < items.lastIndex -> _currentIndex + 1
                    repeatMode == PlayerConstants.REPEAT_MODE_ALL -> 0
                    else -> return
                }
            _currentIndex = nextIdx
            val item = items[nextIdx]
            playWhenReady = true
            notifyListeners { onMediaItemTransition(item, PlayerConstants.MEDIA_ITEM_TRANSITION_REASON_SEEK) }
            onResolveAndPlay(item, true, 0L)
        }
    }

    override fun seekToPrevious() {
        if (currentPosition > 3_000L) {
            seekTo(0L)
        } else {
            seekToPreviousMediaItem()
        }
    }

    override fun seekToPreviousMediaItem() {
        if (items.isEmpty()) return
        if (shuffleModeEnabled) {
            ensureShuffleOrderSynced()
            val curOrder = currentOrderIndex()
            val prevOrder =
                when {
                    curOrder > 0 -> curOrder - 1
                    repeatMode == PlayerConstants.REPEAT_MODE_ALL -> shuffledOrder.lastIndex
                    else -> {
                        seekTo(0L)
                        return
                    }
                }
            val prevUnshuffled = shuffledOrder.getOrNull(prevOrder) ?: return
            _currentIndex = prevUnshuffled
            val item = items[prevUnshuffled]
            playWhenReady = true
            notifyListeners { onMediaItemTransition(item, PlayerConstants.MEDIA_ITEM_TRANSITION_REASON_SEEK) }
            onResolveAndPlay(item, true, 0L)
        } else {
            val prevIdx =
                when {
                    _currentIndex > 0 -> _currentIndex - 1
                    repeatMode == PlayerConstants.REPEAT_MODE_ALL -> items.lastIndex
                    else -> {
                        seekTo(0L)
                        return
                    }
                }
            _currentIndex = prevIdx
            val item = items[prevIdx]
            playWhenReady = true
            notifyListeners { onMediaItemTransition(item, PlayerConstants.MEDIA_ITEM_TRANSITION_REASON_SEEK) }
            onResolveAndPlay(item, true, 0L)
        }
    }

    override fun prepare() {
        if (_playbackState == PlayerConstants.STATE_IDLE) {
            _playbackState = PlayerConstants.STATE_BUFFERING
        }
    }

    override fun setMediaItem(mediaItem: GenericMediaItem) {
        items.clear()
        items.add(mediaItem)
        _currentIndex = 0
        if (shuffleModeEnabled) {
            shuffledOrder.clear()
            shuffledOrder.add(0)
        }
        notifyListeners {
            onTimelineChanged(getCurrentMediaTimeLine(), "setMediaItem")
            onMediaItemTransition(mediaItem, PlayerConstants.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
        }
        onResolveAndPlay(mediaItem, playWhenReady, 0L)
    }

    override fun addMediaItem(mediaItem: GenericMediaItem) {
        val newIndex = items.size
        items.add(mediaItem)
        if (shuffleModeEnabled) {
            ensureShuffleOrderSynced()
            if (newIndex !in shuffledOrder) {
                // Insert randomly into the upcoming portion when shuffled.
                val curOrder = currentOrderIndex()
                val minInsert = (curOrder + 1).coerceAtMost(shuffledOrder.size)
                if (minInsert >= shuffledOrder.size) {
                    shuffledOrder.add(newIndex)
                } else {
                    val slot = (minInsert..shuffledOrder.size).random()
                    shuffledOrder.add(slot, newIndex)
                }
            }
        }
    }

    override fun addMediaItem(
        index: Int,
        mediaItem: GenericMediaItem,
    ) {
        val insertAt = index.coerceIn(0, items.size)
        items.add(insertAt, mediaItem)
        if (items.size > 1 && insertAt <= _currentIndex) {
            _currentIndex++
        }
        if (shuffleModeEnabled) {
            for (i in shuffledOrder.indices) {
                if (shuffledOrder[i] >= insertAt) {
                    shuffledOrder[i] = shuffledOrder[i] + 1
                }
            }
            val curOrder = currentOrderIndex()
            val orderInsert = (curOrder + 1).coerceIn(0, shuffledOrder.size)
            shuffledOrder.add(orderInsert, insertAt)
        }
    }

    /**
     * Inserts [mediaItem] at [index] in playlist order WITHOUT restarting active audio.
     * Used by `load()` / `updateCatalog()` when populating playlist tracks around the already-playing song.
     */
    fun addMediaItemSilently(
        index: Int,
        mediaItem: GenericMediaItem,
    ) {
        addMediaItem(index, mediaItem)
    }

    override fun removeMediaItem(index: Int) {
        if (index !in items.indices) return
        val wasCurrent = index == _currentIndex
        items.removeAt(index)
        if (shuffleModeEnabled) {
            shuffledOrder.removeAll { it == index }
            for (i in shuffledOrder.indices) {
                if (shuffledOrder[i] > index) {
                    shuffledOrder[i] = shuffledOrder[i] - 1
                }
            }
        }
        if (items.isEmpty()) {
            _currentIndex = 0
            stop()
            return
        }
        when {
            index < _currentIndex -> _currentIndex--
            wasCurrent -> {
                _currentIndex = _currentIndex.coerceAtMost(items.lastIndex)
                val replacement = items[_currentIndex]
                notifyListeners { onMediaItemTransition(replacement, PlayerConstants.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) }
                onResolveAndPlay(replacement, _isPlaying || playWhenReady, 0L)
            }
        }
    }

    override fun removeMediaItems(
        fromIndex: Int,
        toIndex: Int,
        onRemoved: (removedIds: List<String>) -> Unit,
    ) {
        val start = fromIndex.coerceIn(0, items.size)
        val end = toIndex.coerceIn(start, items.size)
        if (start >= end || _currentIndex in start until end) {
            onRemoved(emptyList())
            return
        }
        val removedIds = ArrayList<String>(end - start)
        for (i in start until end) {
            removedIds.add(items[i].mediaId)
        }
        items.subList(start, end).clear()
        val count = end - start
        if (_currentIndex >= end) {
            _currentIndex -= count
        }
        if (shuffleModeEnabled) {
            rebuildShuffleOrder(pinCurrentFirst = true)
        }
        onRemoved(removedIds)
    }

    override fun moveMediaItem(
        fromIndex: Int,
        toIndex: Int,
    ) {
        if (fromIndex !in items.indices || toIndex !in items.indices || fromIndex == toIndex) return
        val moved = items.removeAt(fromIndex)
        items.add(toIndex, moved)
        _currentIndex =
            when {
                _currentIndex == fromIndex -> toIndex
                fromIndex < _currentIndex && toIndex >= _currentIndex -> _currentIndex - 1
                fromIndex > _currentIndex && toIndex <= _currentIndex -> _currentIndex + 1
                else -> _currentIndex
            }
        if (shuffleModeEnabled) {
            for (i in shuffledOrder.indices) {
                val cur = shuffledOrder[i]
                shuffledOrder[i] =
                    when {
                        cur == fromIndex -> toIndex
                        fromIndex < cur && toIndex >= cur -> cur - 1
                        fromIndex > cur && toIndex <= cur -> cur + 1
                        else -> cur
                    }
            }
        }
    }

    override fun moveShuffledItem(
        fromShuffledIndex: Int,
        toShuffledIndex: Int,
    ) {
        if (!shuffleModeEnabled) return
        ensureShuffleOrderSynced()
        if (fromShuffledIndex !in shuffledOrder.indices || toShuffledIndex !in shuffledOrder.indices) return
        if (fromShuffledIndex == toShuffledIndex) return
        val moved = shuffledOrder.removeAt(fromShuffledIndex)
        shuffledOrder.add(toShuffledIndex, moved)
    }

    override fun clearMediaItems() {
        items.clear()
        shuffledOrder.clear()
        _currentIndex = 0
        stop()
    }

    override fun replaceMediaItem(
        index: Int,
        mediaItem: GenericMediaItem,
    ) {
        if (index in items.indices) {
            items[index] = mediaItem
        }
    }

    override fun getMediaItemAt(index: Int): GenericMediaItem? = items.getOrNull(index)

    override fun getCurrentMediaTimeLine(): List<GenericMediaItem> {
        if (!shuffleModeEnabled) return items.toList()
        ensureShuffleOrderSynced()
        return shuffledOrder.mapNotNull { items.getOrNull(it) }
    }

    override fun getUnshuffledIndex(shuffledIndex: Int): Int {
        if (!shuffleModeEnabled) return shuffledIndex
        ensureShuffleOrderSynced()
        return shuffledOrder.getOrNull(shuffledIndex) ?: shuffledIndex
    }

    fun notifyTimelineUpdated(reason: String) {
        val timeline = getCurrentMediaTimeLine()
        notifyListeners { onTimelineChanged(timeline, reason) }
    }

    override val isPlaying: Boolean
        get() = _isPlaying || avPlayer.rate > 0f

    override val currentPosition: Long
        get() {
            val sec = CMTimeGetSeconds(avPlayer.currentTime())
            return if (!sec.isNaN() && !sec.isInfinite() && sec >= 0.0) (sec * 1000.0).toLong() else 0L
        }

    override val duration: Long
        get() {
            val item = avPlayer.currentItem
            val rawMs =
                if (item != null) {
                    val sec = CMTimeGetSeconds(item.duration)
                    if (!sec.isNaN() && !sec.isInfinite() && sec > 0.0) {
                        (sec * 1000.0).toLong()
                    } else {
                        0L
                    }
                } else {
                    0L
                }
            return resolveAccurateIosDurationMs(rawPlayerMs = rawMs, knownMetadataMs = _fallbackDurationMs)
        }

    override val bufferedPosition: Long
        get() {
            val item = avPlayer.currentItem ?: return currentPosition
            val ranges = item.loadedTimeRanges
            var maxEndMs = currentPosition
            for (raw in ranges) {
                val nsVal = raw as? NSValue ?: continue
                val endSec =
                    nsVal.CMTimeRangeValue.useContents {
                        val s = if (start.timescale != 0) start.value.toDouble() / start.timescale.toDouble() else 0.0
                        val d = if (duration.timescale != 0) duration.value.toDouble() / duration.timescale.toDouble() else 0.0
                        s + d
                    }
                if (!endSec.isNaN() && !endSec.isInfinite() && endSec > 0.0) {
                    val ms = (endSec * 1000.0).toLong()
                    if (ms > maxEndMs) maxEndMs = ms
                }
            }
            return maxEndMs
        }

    override val bufferedPercentage: Int
        get() {
            val dur = duration
            return if (dur > 0L) ((bufferedPosition * 100L) / dur).toInt().coerceIn(0, 100) else 0
        }

    override val currentMediaItem: GenericMediaItem?
        get() = items.getOrNull(_currentIndex)

    override val currentMediaItemIndex: Int
        get() = _currentIndex

    override val mediaItemCount: Int
        get() = items.size

    override val contentPosition: Long
        get() = currentPosition

    override val playbackState: Int
        get() = _playbackState

    override fun hasNextMediaItem(): Boolean {
        if (items.size <= 1) return false
        return if (shuffleModeEnabled) {
            ensureShuffleOrderSynced()
            currentOrderIndex() < shuffledOrder.lastIndex
        } else {
            _currentIndex < items.lastIndex
        }
    }

    override fun hasPreviousMediaItem(): Boolean {
        if (items.size <= 1) return false
        return if (shuffleModeEnabled) {
            ensureShuffleOrderSynced()
            currentOrderIndex() > 0
        } else {
            _currentIndex > 0
        }
    }

    override fun addListener(listener: MediaPlayerListener) {
        if (listener !in listeners) listeners.add(listener)
    }

    override fun removeListener(listener: MediaPlayerListener) {
        listeners.remove(listener)
    }

    override fun release() {
        endObserver?.let { NSNotificationCenter.defaultCenter.removeObserver(it) }
        failObserver?.let { NSNotificationCenter.defaultCenter.removeObserver(it) }
        interruptionObserver?.let { NSNotificationCenter.defaultCenter.removeObserver(it) }
        routeChangeObserver?.let { NSNotificationCenter.defaultCenter.removeObserver(it) }
        volumeObserver?.let { NSNotificationCenter.defaultCenter.removeObserver(it) }
        endObserver = null
        failObserver = null
        interruptionObserver = null
        routeChangeObserver = null
        volumeObserver = null
        stop()
        listeners.clear()
    }
}

@OptIn(ExperimentalForeignApi::class)
private class IosMediaPlayerHandlerImpl(
    private val dataStoreManager: DataStoreManager,
    private val songRepository: SongRepository,
    private val streamRepository: StreamRepository,
    private val localPlaylistRepository: LocalPlaylistRepository,
    private val analyticsRepository: AnalyticsRepository,
    private val discordRepository: DiscordRepository,
    private val coroutineScope: CoroutineScope,
) : MediaPlayerHandler {
    private val _simpleMediaState = MutableStateFlow<SimpleMediaState>(SimpleMediaState.Initial)
    override val simpleMediaState: StateFlow<SimpleMediaState> = _simpleMediaState.asStateFlow()

    private val _nowPlaying = MutableStateFlow<GenericMediaItem?>(null)
    override val nowPlaying: StateFlow<GenericMediaItem?> = _nowPlaying.asStateFlow()

    private val _queueData = MutableStateFlow<QueueData?>(null)
    override val queueData: StateFlow<QueueData?> = _queueData.asStateFlow()

    private val _controlState =
        MutableStateFlow(
            ControlState(
                isPlaying = false,
                isShuffle = false,
                repeatState = RepeatState.None,
                isLiked = false,
                isNextAvailable = false,
                isPreviousAvailable = false,
                isCrossfading = false,
                volume = 1f,
            ),
        )
    override val controlState: StateFlow<ControlState> = _controlState.asStateFlow()

    private val _nowPlayingState = MutableStateFlow(NowPlayingTrackState.initial())
    override val nowPlayingState: StateFlow<NowPlayingTrackState> = _nowPlayingState.asStateFlow()

    private val _sleepTimerState = MutableStateFlow(SleepTimerState(isDone = false, timeRemaining = 0))
    override val sleepTimerState: StateFlow<SleepTimerState> = _sleepTimerState.asStateFlow()

    private val _skipSegments = MutableStateFlow<List<SponsorSkipSegments>?>(null)
    override val skipSegments: StateFlow<List<SponsorSkipSegments>?> = _skipSegments.asStateFlow()

    private val _format = MutableStateFlow<NewFormatEntity?>(null)
    override val format: StateFlow<NewFormatEntity?> = _format.asStateFlow()

    private val _currentSongIndex = MutableStateFlow(0)
    override val currentSongIndex: StateFlow<Int> = _currentSongIndex.asStateFlow()

    private val _castState = MutableStateFlow(GenericCastState.NOT_CASTING)
    override val castState: StateFlow<GenericCastState> = _castState.asStateFlow()

    override var onUpdateNotification: (List<GenericCommandButton>) -> Unit = {}
    override var pushPlayerError: (PlayerError) -> Unit = {}
    override var showToast: (ToastType) -> Unit = {}

    private var progressJob: Job? = null
    private var bufferedJob: Job? = null
    private var resolveJob: Job? = null
    private var resolveBgTaskId: UIBackgroundTaskIdentifier = UIBackgroundTaskInvalid
    private var formatJob: Job? = null
    private var artworkJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var loadJob: Job? = null
    private var relatedJob: Job? = null
    private var loadMoreJob: Job? = null
    private var toggleRadioJob: Job? = null
    private var saveQueueJob: Job? = null

    @Volatile private var loadGeneration: Long = 0L
    @Volatile private var sleepSongsRemaining: Int = 0
    private val restoreQueueMutex = Mutex()

    private var cachedArtworkUrl: String? = null
    private var cachedArtwork: MPMediaItemArtwork? = null
    private var lastReportedDurationMs: Long = 0L

    private val iosPlayer: IosAvMediaPlayer =
        IosAvMediaPlayer(
            onTrackEnded = { handleTrackEnded() },
            onResolveAndPlay = { item, autoPlay, seekPos -> resolveAndPlay(item, autoPlay, seekPos) },
            onExternalPlayStateChanged = {
                syncControlState()
                updateNowPlayingInfo()
            },
            onPlaybackSpeedChanged = {
                updateNowPlayingInfo()
            },
        )

    override val player: MediaPlayerInterface = iosPlayer

    init {
        setupRemoteCommandCenter()
        observeAudioSettings()
        restoreSavedPlaybackModes()
    }

    private fun nextGeneration(): Long {
        loadGeneration += 1L
        return loadGeneration
    }

    private fun cancelQueueJobs(cancelToggleRadio: Boolean = true) {
        loadJob?.cancel()
        loadJob = null
        relatedJob?.cancel()
        relatedJob = null
        loadMoreJob?.cancel()
        loadMoreJob = null
        if (cancelToggleRadio) {
            toggleRadioJob?.cancel()
            toggleRadioJob = null
        }
    }

    private fun restoreSavedPlaybackModes() {
        coroutineScope.launch(Dispatchers.IO) {
            runCatching {
                if (dataStoreManager.saveStateOfPlayback.first() == TRUE) {
                    val savedShuffle = dataStoreManager.shuffleKey.first() == TRUE
                    val savedRepeat = dataStoreManager.repeatKey.first()
                    withContext(Dispatchers.Main) {
                        iosPlayer.shuffleModeEnabled = savedShuffle
                        val repeatState =
                            when (savedRepeat) {
                                DataStoreManager.REPEAT_ONE -> {
                                    iosPlayer.repeatMode = PlayerConstants.REPEAT_MODE_ONE
                                    RepeatState.One
                                }
                                DataStoreManager.REPEAT_ALL -> {
                                    iosPlayer.repeatMode = PlayerConstants.REPEAT_MODE_ALL
                                    RepeatState.All
                                }
                                else -> {
                                    iosPlayer.repeatMode = PlayerConstants.REPEAT_MODE_OFF
                                    RepeatState.None
                                }
                            }
                        _controlState.update { it.copy(isShuffle = savedShuffle, repeatState = repeatState) }
                        syncControlState()
                    }
                }
            }
        }
    }

    private fun observeAudioSettings() {
        coroutineScope.launch {
            dataStoreManager.studioMasteringEnabled
                .distinctUntilChanged()
                .collectLatest { v ->
                    iosPlayer.setStudioMasteringEnabled(v == TRUE)
                }
        }
        coroutineScope.launch {
            dataStoreManager.dynamicLoudnessEnabled
                .distinctUntilChanged()
                .collectLatest { v ->
                    iosPlayer.setDynamicLoudnessEnabled(v == TRUE)
                }
        }
        coroutineScope.launch {
            combine(
                dataStoreManager.equalizerEnabled,
                dataStoreManager.equalizerBands,
                dataStoreManager.equalizerPreamp,
            ) { enabled, bands, preamp ->
                Triple(enabled == TRUE, bands, preamp)
            }.distinctUntilChanged().collect { (enabled, bands, preamp) ->
                iosPlayer.setEqualizer(
                    bandsDb =
                        if (enabled) {
                            bands.split(",").mapNotNull { it.trim().toFloatOrNull() }
                        } else {
                            emptyList()
                        },
                    preampDb = if (enabled) preamp else 0f,
                )
            }
        }
    }

    private fun setupRemoteCommandCenter() {
        val center = MPRemoteCommandCenter.sharedCommandCenter()
        center.playCommand.setEnabled(true)
        center.playCommand.addTargetWithHandler { _ ->
            if (iosPlayer.mediaItemCount == 0) {
                coroutineScope.launch { restoreQueueAndPlay() }
            } else {
                iosPlayer.play()
                startProgressUpdate()
                syncControlState()
                updateNowPlayingInfo()
            }
            MPRemoteCommandHandlerStatusSuccess
        }
        center.pauseCommand.setEnabled(true)
        center.pauseCommand.addTargetWithHandler { _ ->
            iosPlayer.pause()
            stopProgressUpdate()
            mayBeSaveRecentSong()
            syncControlState()
            updateNowPlayingInfo()
            MPRemoteCommandHandlerStatusSuccess
        }
        center.togglePlayPauseCommand.setEnabled(true)
        center.togglePlayPauseCommand.addTargetWithHandler { _ ->
            if (iosPlayer.isPlaying) {
                iosPlayer.pause()
                stopProgressUpdate()
                mayBeSaveRecentSong()
            } else if (iosPlayer.mediaItemCount == 0) {
                coroutineScope.launch { restoreQueueAndPlay() }
            } else {
                iosPlayer.play()
                startProgressUpdate()
            }
            syncControlState()
            updateNowPlayingInfo()
            MPRemoteCommandHandlerStatusSuccess
        }
        center.nextTrackCommand.setEnabled(true)
        center.nextTrackCommand.addTargetWithHandler { _ ->
            iosPlayer.seekToNext()
            MPRemoteCommandHandlerStatusSuccess
        }
        center.previousTrackCommand.setEnabled(true)
        center.previousTrackCommand.addTargetWithHandler { _ ->
            iosPlayer.seekToPrevious()
            updateNowPlayingInfo()
            MPRemoteCommandHandlerStatusSuccess
        }
        center.changePlaybackPositionCommand.setEnabled(true)
        center.changePlaybackPositionCommand.addTargetWithHandler { event ->
            val posEvent = event as? MPChangePlaybackPositionCommandEvent
                ?: return@addTargetWithHandler MPRemoteCommandHandlerStatusCommandFailed
            val targetMs = (posEvent.positionTime * 1000.0).toLong().coerceAtLeast(0L)
            iosPlayer.seekTo(targetMs)
            _simpleMediaState.value = SimpleMediaState.Progress(targetMs)
            updateNowPlayingInfo()
            MPRemoteCommandHandlerStatusSuccess
        }
        // Explicitly disable 10s skip commands so iOS Lock Screen & Control Center display
        // Music Next (>>) and Previous (<<) track buttons instead of Podcast ±10s buttons.
        center.skipForwardCommand.setEnabled(false)
        center.skipBackwardCommand.setEnabled(false)
    }

    private fun handleTrackEnded() {
        // Honour "after N songs" sleep timer before advancing.
        if (sleepSongsRemaining > 0) {
            sleepSongsRemaining--
            if (sleepSongsRemaining <= 0) {
                sleepTimerJob?.cancel()
                _sleepTimerState.value = SleepTimerState(isDone = true, timeRemaining = 0, songsRemaining = 0)
                stopProgressUpdate()
                syncControlState()
                updateNowPlayingInfo()
                return
            } else {
                _sleepTimerState.update { it.copy(songsRemaining = sleepSongsRemaining) }
            }
        }

        when (_controlState.value.repeatState) {
            RepeatState.One -> {
                iosPlayer.seekTo(0L)
                iosPlayer.play()
                startProgressUpdate()
                syncControlState()
                updateNowPlayingInfo()
            }
            RepeatState.All -> {
                iosPlayer.seekToNext()
            }
            RepeatState.None -> {
                if (iosPlayer.hasNextMediaItem()) {
                    iosPlayer.seekToNext()
                } else {
                    stopProgressUpdate()
                    _simpleMediaState.value = SimpleMediaState.Ended
                    syncControlState()
                    updateNowPlayingInfo()
                    // Trigger endless queue if enabled and user reached end of playlist.
                    loadMore()
                }
            }
        }
    }

    private fun observeFormatForTrack(videoId: String) {
        formatJob?.cancel()
        _format.value = null
        formatJob =
            coroutineScope.launch(Dispatchers.IO) {
                runCatching {
                    streamRepository.getFormatFlow(videoId).collectLatest { entity ->
                        _format.value = entity
                        val formatDurMs = entity?.lengthSeconds?.takeIf { it > 0 }?.times(1000L) ?: 0L
                        if (formatDurMs > 0L && _nowPlaying.value?.mediaId == videoId) {
                            withContext(Dispatchers.Main) {
                                if (_nowPlaying.value?.mediaId == videoId) {
                                    iosPlayer.setFallbackDurationMs(formatDurMs)
                                    val resolved = iosPlayer.duration
                                    if (resolved > 0L && resolved != lastReportedDurationMs) {
                                        lastReportedDurationMs = resolved
                                        _simpleMediaState.value = SimpleMediaState.Ready(resolved)
                                        updateNowPlayingInfo()
                                    }
                                }
                            }
                        }
                    }
                }
            }
    }

    private fun downscaleArtworkForLockScreen(image: UIImage): UIImage {
        val (w, h) = image.size.useContents { width to height }
        val maxDim = 256.0
        if (w <= maxDim && h <= maxDim) return image
        val scale = maxDim / maxOf(w, h)
        val targetW = (w * scale).coerceAtLeast(1.0)
        val targetH = (h * scale).coerceAtLeast(1.0)
        val fmt =
            UIGraphicsImageRendererFormat.defaultFormat().apply {
                this.scale = 1.0
                opaque = true
            }
        val renderer = UIGraphicsImageRenderer(size = CGSizeMake(targetW, targetH), format = fmt)
        return renderer.imageWithActions { _ ->
            image.drawInRect(CGRectMake(0.0, 0.0, targetW, targetH))
        }
    }

    private fun loadArtworkAsync(artworkUri: String?) {
        if (artworkUri.isNullOrBlank()) {
            cachedArtworkUrl = null
            cachedArtwork = null
            return
        }
        if (artworkUri == cachedArtworkUrl && cachedArtwork != null) return
        artworkJob?.cancel()
        artworkJob =
            coroutineScope.launch(Dispatchers.IO) {
                val image =
                    runCatching {
                        val nsUrl = NSURL.URLWithString(artworkUri) ?: return@runCatching null
                        val data = NSData.dataWithContentsOfURL(nsUrl) ?: return@runCatching null
                        val decoded = UIImage.imageWithData(data) ?: return@runCatching null
                        downscaleArtworkForLockScreen(decoded)
                    }.getOrNull()
                if (image != null) {
                    val artwork =
                        MPMediaItemArtwork(boundsSize = image.size) { _ ->
                            image
                        }
                    withContext(Dispatchers.Main) {
                        if (_nowPlaying.value?.metadata?.artworkUri == artworkUri) {
                            cachedArtworkUrl = artworkUri
                            cachedArtwork = artwork
                            updateNowPlayingInfo()
                        }
                    }
                }
            }
    }

    private fun beginResolveBackgroundTask() {
        endResolveBackgroundTask()
        resolveBgTaskId =
            UIApplication.sharedApplication.beginBackgroundTaskWithName("SimpMusicResolveNextTrack") {
                endResolveBackgroundTask()
            }
    }

    private fun endResolveBackgroundTask() {
        val taskId = resolveBgTaskId
        if (taskId != UIBackgroundTaskInvalid) {
            resolveBgTaskId = UIBackgroundTaskInvalid
            UIApplication.sharedApplication.endBackgroundTask(taskId)
        }
    }

    private fun resolveAndPlay(
        mediaItem: GenericMediaItem,
        autoPlay: Boolean,
        seekPositionMs: Long = 0L,
    ) {
        _nowPlaying.value = mediaItem
        _currentSongIndex.value = iosPlayer.currentMediaItemIndex
        val matchingTrack =
            _queueData.value?.data?.listTracks?.firstOrNull { it.videoId == mediaItem.mediaId }
        val fallbackDurMs =
            (matchingTrack?.durationSeconds?.takeIf { it > 0 }?.times(1000L)) ?: 0L
        iosPlayer.clearFallbackDurationMs()
        if (fallbackDurMs > 0L) {
            iosPlayer.setFallbackDurationMs(fallbackDurMs)
        }
        _nowPlayingState.value =
            NowPlayingTrackState(
                mediaItem = mediaItem,
                track = matchingTrack,
                songEntity = null,
            )
        _simpleMediaState.value = SimpleMediaState.Buffering(seekPositionMs)
        observeFormatForTrack(mediaItem.mediaId)
        loadArtworkAsync(mediaItem.metadata.artworkUri)
        syncControlState()
        updateNowPlayingInfo()

        // Proactively extend queue / endless radio when within 3 tracks of the end (matching Android).
        val remainingInQueue = iosPlayer.mediaItemCount - 1 - iosPlayer.currentOrderIndex()
        if (iosPlayer.mediaItemCount > 1 && remainingInQueue <= 3) {
            loadMore()
        }

        resolveJob?.cancel()
        beginResolveBackgroundTask()
        resolveJob =
            coroutineScope.launch(Dispatchers.IO) {
                try {
                var songEntity =
                    runCatching {
                        songRepository.getSongById(mediaItem.mediaId).firstOrNull()
                    }.getOrNull()
                if (songEntity == null && matchingTrack != null) {
                    val seeded = matchingTrack.toSongEntity()
                    runCatching {
                        songRepository.insertSong(seeded).lastOrNull()
                    }
                    songEntity = seeded
                }
                if (songEntity != null) {
                    // Record listening history & increment play count (matching Android).
                    runCatching {
                        songRepository.updateSongInLibrary(now(), songEntity.videoId)
                        songRepository.updateListenCount(songEntity.videoId)
                    }
                    val entityDurMs = songEntity.durationSeconds.takeIf { it > 0 }?.times(1000L) ?: 0L
                    withContext(Dispatchers.Main) {
                        if (_nowPlaying.value?.mediaId == mediaItem.mediaId) {
                            if (entityDurMs > 0L) {
                                iosPlayer.setFallbackDurationMs(entityDurMs)
                            }
                            _nowPlayingState.update { it.copy(songEntity = songEntity) }
                            _controlState.update { it.copy(isLiked = songEntity.liked) }
                        }
                    }
                }

                val directUrl =
                    mediaItem.uri?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                val streamUrl =
                    directUrl ?: runCatching {
                        streamRepository
                            .getStream(
                                dataStoreManager = dataStoreManager,
                                videoId = mediaItem.mediaId,
                                isDownloading = false,
                                isVideo = false,
                                muxed = false,
                            ).firstOrNull { !it.isNullOrBlank() }
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        println("SimpMusic iOS: stream resolve error for ${mediaItem.mediaId}: $err")
                    }.getOrNull()

                withContext(Dispatchers.Main) {
                    if (_nowPlaying.value?.mediaId != mediaItem.mediaId) return@withContext
                    if (!streamUrl.isNullOrBlank()) {
                        val host = NSURL.URLWithString(streamUrl)?.host ?: "unknown"
                        println("SimpMusic iOS: playing ${mediaItem.mediaId} via $host")
                        lastReportedDurationMs = 0L
                        iosPlayer.loadUrlAndPlay(streamUrl, autoPlay, seekPositionMs)
                        val dur = iosPlayer.duration
                        if (dur > 0L) {
                            lastReportedDurationMs = dur
                        }
                        _simpleMediaState.value = SimpleMediaState.Ready(dur)
                        if (autoPlay) {
                            startProgressUpdate()
                            startBufferedUpdate()
                        }
                        mayBeSaveRecentSong()
                    } else {
                        println("SimpMusic iOS: failed to resolve stream URL for ${mediaItem.mediaId}")
                        _simpleMediaState.value = SimpleMediaState.Initial
                        showToast(ToastType.PlayerError("Unable to resolve stream URL"))
                    }
                    syncControlState()
                    updateNowPlayingInfo()
                }
                } finally {
                    withContext(NonCancellable + Dispatchers.Main) {
                        endResolveBackgroundTask()
                    }
                }
            }
    }

    private fun syncControlState() {
        val current = _controlState.value
        val hasItems = iosPlayer.mediaItemCount > 0
        val nextAvail = iosPlayer.hasNextMediaItem() || (hasItems && current.repeatState == RepeatState.All)
        val prevAvail = iosPlayer.hasPreviousMediaItem() || hasItems
        val center = MPRemoteCommandCenter.sharedCommandCenter()
        center.nextTrackCommand.setEnabled(nextAvail)
        center.previousTrackCommand.setEnabled(prevAvail)
        _controlState.value =
            current.copy(
                isPlaying = iosPlayer.isPlaying,
                isShuffle = iosPlayer.shuffleModeEnabled,
                isNextAvailable = nextAvail,
                isPreviousAvailable = prevAvail,
                volume = iosPlayer.volume,
            )
    }

    /**
     * Pushes Lock Screen / Control Center metadata to iOS. Called ONLY on discrete state changes
     * (track change, play/pause, seek, speed change, duration resolved, artwork decoded) — NEVER
     * inside the 500ms progress tick, because iOS interpolates elapsed time natively and repeated
     * synchronous XPC writes with artwork caused 1-frame UI stutters on older iPhones.
     */
    private fun updateNowPlayingInfo() {
        val item = _nowPlaying.value ?: return
        val info = mutableMapOf<Any?, Any?>()
        item.metadata.title?.let { info[MPMediaItemPropertyTitle] = it }
        item.metadata.artist?.let { info[MPMediaItemPropertyArtist] = it }
        item.metadata.albumTitle?.let { info[MPMediaItemPropertyAlbumTitle] = it }
        if (cachedArtworkUrl == item.metadata.artworkUri && cachedArtwork != null) {
            info[MPMediaItemPropertyArtwork] = cachedArtwork
        }
        val durSec = iosPlayer.duration / 1000.0
        if (durSec > 0.0) {
            info[MPMediaItemPropertyPlaybackDuration] = durSec
        }
        info[MPNowPlayingInfoPropertyElapsedPlaybackTime] = iosPlayer.currentPosition / 1000.0
        info[MPNowPlayingInfoPropertyPlaybackRate] =
            if (iosPlayer.isPlaying) iosPlayer.playbackParameters.speed.toDouble() else 0.0
        MPNowPlayingInfoCenter.defaultCenter().nowPlayingInfo = info
    }

    private fun reorderQueueDataToPlayerOrder() {
        val timeline = iosPlayer.getCurrentMediaTimeLine()
        if (timeline.isEmpty()) return
        val existingTracks = _queueData.value?.data?.listTracks.orEmpty()
        if (existingTracks.isEmpty()) return
        val buckets = HashMap<String, ArrayDeque<Track>>(existingTracks.size)
        for (t in existingTracks) {
            buckets.getOrPut(t.videoId) { ArrayDeque() }.addLast(t)
        }
        val reordered = ArrayList<Track>(timeline.size)
        for (item in timeline) {
            val deque = buckets[item.mediaId]
            val track =
                if (deque != null && deque.isNotEmpty()) {
                    deque.removeFirst()
                } else {
                    existingTracks.firstOrNull { it.videoId == item.mediaId }
                }
            if (track != null) {
                reordered.add(track)
            }
        }
        if (reordered.isNotEmpty()) {
            _queueData.update { current ->
                current?.copy(data = current.data.copy(listTracks = reordered))
            }
        }
        _currentSongIndex.value = iosPlayer.currentMediaItemIndex
    }

    override fun setShuffle(enabled: Boolean) {
        if (iosPlayer.shuffleModeEnabled != enabled) {
            iosPlayer.shuffleModeEnabled = enabled
            reorderQueueDataToPlayerOrder()
        }
        if (_controlState.value.isShuffle != enabled) {
            _controlState.update { it.copy(isShuffle = enabled) }
        }
        syncControlState()
        coroutineScope.launch(Dispatchers.IO) {
            runCatching {
                if (dataStoreManager.saveStateOfPlayback.first() == TRUE) {
                    dataStoreManager.recoverShuffleAndRepeatKey(enabled, iosPlayer.repeatMode)
                }
            }
        }
    }

    override suspend fun onPlayerEvent(playerEvent: PlayerEvent) {
        when (playerEvent) {
            PlayerEvent.PlayPause -> {
                if (iosPlayer.isPlaying) {
                    iosPlayer.pause()
                    stopProgressUpdate()
                    mayBeSaveRecentSong()
                } else {
                    iosPlayer.play()
                    startProgressUpdate()
                }
                syncControlState()
                updateNowPlayingInfo()
            }
            PlayerEvent.Backward -> {
                iosPlayer.seekBack()
                _simpleMediaState.value = SimpleMediaState.Progress(iosPlayer.currentPosition)
                updateNowPlayingInfo()
            }
            PlayerEvent.Forward -> {
                iosPlayer.seekForward()
                _simpleMediaState.value = SimpleMediaState.Progress(iosPlayer.currentPosition)
                updateNowPlayingInfo()
            }
            PlayerEvent.Stop -> {
                iosPlayer.stop()
                stopProgressUpdate()
                stopBufferedUpdate()
                _simpleMediaState.value = SimpleMediaState.Initial
                syncControlState()
                updateNowPlayingInfo()
            }
            PlayerEvent.Next -> {
                iosPlayer.seekToNext()
            }
            PlayerEvent.Previous -> {
                iosPlayer.seekToPrevious()
                updateNowPlayingInfo()
            }
            PlayerEvent.SkipToPrevious -> {
                iosPlayer.seekToPreviousMediaItem()
            }
            PlayerEvent.Shuffle -> {
                setShuffle(!iosPlayer.shuffleModeEnabled)
            }
            PlayerEvent.Repeat -> {
                val nextRepeat =
                    when (_controlState.value.repeatState) {
                        RepeatState.None -> {
                            iosPlayer.repeatMode = PlayerConstants.REPEAT_MODE_ALL
                            RepeatState.All
                        }
                        RepeatState.All -> {
                            iosPlayer.repeatMode = PlayerConstants.REPEAT_MODE_ONE
                            RepeatState.One
                        }
                        RepeatState.One -> {
                            iosPlayer.repeatMode = PlayerConstants.REPEAT_MODE_OFF
                            RepeatState.None
                        }
                    }
                _controlState.update { it.copy(repeatState = nextRepeat) }
                syncControlState()
                mayBeSavePlaybackState()
            }
            is PlayerEvent.UpdateProgress -> {
                val dur = iosPlayer.duration
                val targetMs =
                    if (dur > 0L && playerEvent.newProgress.isFinite()) {
                        ((dur.toDouble() * playerEvent.newProgress.coerceIn(0f, 100f)) / 100.0)
                            .toLong()
                            .coerceIn(0L, dur)
                    } else {
                        playerEvent.newProgress.toLong().coerceAtLeast(0L)
                    }
                iosPlayer.seekTo(targetMs)
                _simpleMediaState.value = SimpleMediaState.Progress(targetMs)
                updateNowPlayingInfo()
            }
            PlayerEvent.ToggleLike -> {
                toggleLike()
            }
            is PlayerEvent.UpdateVolume -> {
                iosPlayer.volume = playerEvent.newVolume
                syncControlState()
            }
        }
    }

    override fun toggleRadio() {
        val gen = nextGeneration()
        cancelQueueJobs(cancelToggleRadio = true)
        toggleRadioJob =
            coroutineScope.launch(Dispatchers.IO) {
                val currentSong =
                    _nowPlayingState.value.songEntity
                        ?: _nowPlaying.value?.mediaId?.let { id -> songRepository.getSongById(id).firstOrNull() }
                        ?: return@launch
                Logger.d(IOS_MEDIA_TAG, "toggleRadio: ${currentSong.title}")
                songRepository
                    .getRadioFromEndpoint(
                        YouTubeWatchEndpoint(
                            videoId = currentSong.videoId,
                            playlistId = "RDAMVM${currentSong.videoId}",
                        ),
                    ).collectLatest { res ->
                        if (loadGeneration != gen) return@collectLatest
                        val data = res.data
                        if (res is Resource.Success && data != null && data.first.isNotEmpty()) {
                            val currentTrack = currentSong.toTrack()
                            val radioTracks =
                                buildList {
                                    add(currentTrack)
                                    data.first.forEach { t ->
                                        if (t.videoId != currentSong.videoId) add(t)
                                    }
                                }
                            withContext(Dispatchers.Main) {
                                if (loadGeneration != gen) return@withContext
                                setQueueData(
                                    QueueData.Data(
                                        listTracks = radioTracks,
                                        firstPlayedTrack = currentTrack,
                                        playlistId = "RDAMVM${currentSong.videoId}",
                                        playlistName = "\"${currentSong.title}\" Radio",
                                        playlistType = PlaylistType.RADIO,
                                        continuation = data.second,
                                    ),
                                )
                                // Keep the current track playing cleanly while replacing upcoming tracks!
                                load(downloaded = 0, index = 0)
                            }
                        } else {
                            Logger.w(IOS_MEDIA_TAG, "toggleRadio failed: ${res.message}")
                        }
                    }
            }
    }

    override fun toggleLike() {
        like(!_controlState.value.isLiked)
    }

    override fun like(liked: Boolean) {
        _controlState.update { it.copy(isLiked = liked) }
        val videoId = _nowPlaying.value?.mediaId ?: return
        coroutineScope.launch(Dispatchers.IO) {
            runCatching {
                songRepository.updateLikeStatus(videoId, if (liked) 1 else 0)
            }
        }
    }

    override fun resetSongAndQueue() {
        nextGeneration()
        cancelQueueJobs()
        resolveJob?.cancel()
        formatJob?.cancel()
        artworkJob?.cancel()
        stopProgressUpdate()
        stopBufferedUpdate()
        iosPlayer.clearMediaItems()
        _nowPlaying.value = null
        _nowPlayingState.value = NowPlayingTrackState.initial()
        _format.value = null
        _queueData.value = null
        _currentSongIndex.value = 0
        _simpleMediaState.value = SimpleMediaState.Initial
        syncControlState()
    }

    private suspend fun fadeOutForSleep(durationMs: Long) {
        val steps = 20
        val delayPerStep = (durationMs / steps).coerceAtLeast(25L)
        for (step in 1..steps) {
            val progress = step.toFloat() / steps
            iosPlayer.sleepFadeFactor = cos(progress * PI / 2.0).toFloat().coerceIn(0f, 1f)
            delay(delayPerStep)
        }
    }

    override fun sleepStart(minutes: Int) {
        if (minutes <= 0) {
            sleepStop()
            return
        }
        if (minutes == Int.MAX_VALUE - 3) {
            sleepAfterSongs(3)
            return
        }
        if (minutes == Int.MAX_VALUE - 5) {
            sleepAfterSongs(5)
            return
        }
        sleepSongsRemaining = if (minutes == Int.MAX_VALUE) 1 else 0
        sleepTimerJob?.cancel()
        iosPlayer.sleepFadeFactor = 1f
        // Publish active sleep timer state synchronously so UI badges and callers see it immediately.
        _sleepTimerState.value =
            if (minutes == Int.MAX_VALUE) {
                SleepTimerState(isDone = false, timeRemaining = -1, songsRemaining = 1)
            } else {
                SleepTimerState(isDone = false, timeRemaining = minutes, songsRemaining = 0)
            }
        sleepTimerJob =
            coroutineScope.launch(Dispatchers.Main) {
                var stoppedPlayback = false
                try {
                    if (minutes == Int.MAX_VALUE) {
                        var dur = iosPlayer.duration
                        while (dur <= 0L && isActive) {
                            delay(500L)
                            dur = iosPlayer.duration
                        }
                        val remaining = (dur - iosPlayer.currentPosition).coerceAtLeast(0L)
                        val fadeMs = 4_000L.coerceAtMost(remaining)
                        val tailMs = 500L.coerceAtMost((remaining - fadeMs).coerceAtLeast(0L))
                        delay((remaining - fadeMs - tailMs).coerceAtLeast(0L))
                        if (fadeMs > 0L) fadeOutForSleep(fadeMs)
                        if (tailMs > 0L) delay(tailMs)
                        iosPlayer.pause()
                        stoppedPlayback = true
                        sleepSongsRemaining = 0
                        stopProgressUpdate()
                        _sleepTimerState.value = SleepTimerState(isDone = true, timeRemaining = 0, songsRemaining = 0)
                        syncControlState()
                        updateNowPlayingInfo()
                    } else {
                        var remaining = minutes
                        _sleepTimerState.value = SleepTimerState(isDone = false, timeRemaining = remaining, songsRemaining = 0)
                        while (remaining > 0 && isActive) {
                            val isFinalMinute = remaining == 1
                            val fadeMs = 4_000L
                            val tailMs = 500L
                            delay(if (isFinalMinute) 60_000L - fadeMs - tailMs else 60_000L)
                            if (isFinalMinute) {
                                fadeOutForSleep(fadeMs)
                                delay(tailMs)
                            }
                            remaining--
                            _sleepTimerState.value =
                                SleepTimerState(isDone = remaining == 0, timeRemaining = remaining, songsRemaining = 0)
                        }
                        iosPlayer.pause()
                        stoppedPlayback = true
                        stopProgressUpdate()
                        syncControlState()
                        updateNowPlayingInfo()
                    }
                } finally {
                    if (!stoppedPlayback) {
                        iosPlayer.sleepFadeFactor = 1f
                    }
                }
            }
    }

    override fun sleepAfterSongs(songCount: Int) {
        if (songCount <= 0) {
            sleepStop()
            return
        }
        if (songCount == 1) {
            sleepStart(Int.MAX_VALUE)
            return
        }
        sleepTimerJob?.cancel()
        iosPlayer.sleepFadeFactor = 1f
        sleepSongsRemaining = songCount
        _sleepTimerState.value = SleepTimerState(isDone = false, timeRemaining = -1, songsRemaining = songCount)
    }

    override fun sleepStop() {
        sleepTimerJob?.cancel()
        sleepSongsRemaining = 0
        iosPlayer.sleepFadeFactor = 1f
        _sleepTimerState.value = SleepTimerState(isDone = false, timeRemaining = 0, songsRemaining = 0)
    }

    override fun removeMediaItem(position: Int) {
        val currentList = _queueData.value?.data?.listTracks.orEmpty()
        if (position !in currentList.indices) return
        val unshuffledPos = if (iosPlayer.shuffleModeEnabled) iosPlayer.getUnshuffledIndex(position) else position
        iosPlayer.removeMediaItem(unshuffledPos)
        _queueData.update { current ->
            val list = current?.data?.listTracks?.toMutableList() ?: return@update current
            if (position !in list.indices) return@update current
            list.removeAt(position)
            current.copy(data = current.data.copy(listTracks = list))
        }
        _currentSongIndex.value = iosPlayer.currentMediaItemIndex
        syncControlState()
    }

    override fun addMediaItem(
        mediaItem: GenericMediaItem,
        playWhenReady: Boolean,
    ) {
        iosPlayer.playWhenReady = playWhenReady
        iosPlayer.setMediaItem(mediaItem)
    }

    override fun clearMediaItems() {
        iosPlayer.clearMediaItems()
        syncControlState()
    }

    override fun addMediaItemList(mediaItemList: List<GenericMediaItem>) {
        mediaItemList.forEach { iosPlayer.addMediaItem(it) }
        iosPlayer.notifyTimelineUpdated("addMediaItemList")
        syncControlState()
    }

    override fun playMediaItemInMediaSource(index: Int) {
        val targetIndex = if (iosPlayer.shuffleModeEnabled) iosPlayer.getUnshuffledIndex(index) else index
        iosPlayer.playWhenReady = true
        iosPlayer.seekTo(targetIndex, 0L)
        syncControlState()
    }

    override fun currentSongIndex(): Int = iosPlayer.currentMediaItemIndex

    override fun currentOrderIndex(): Int = iosPlayer.currentOrderIndex()

    private fun moveQueueItem(
        from: Int,
        to: Int,
    ) {
        val tracks = _queueData.value?.data?.listTracks.orEmpty()
        if (from !in tracks.indices || to !in tracks.indices || from == to) return
        if (iosPlayer.shuffleModeEnabled) {
            iosPlayer.moveShuffledItem(from, to)
        } else {
            iosPlayer.moveMediaItem(from, to)
        }
        _queueData.update { current ->
            val list = current?.data?.listTracks?.toMutableList() ?: return@update current
            if (from !in list.indices || to !in list.indices) return@update current
            val moved = list.removeAt(from)
            list.add(to, moved)
            current.copy(data = current.data.copy(listTracks = list))
        }
        _currentSongIndex.value = iosPlayer.currentMediaItemIndex
        syncControlState()
    }

    override suspend fun swap(
        from: Int,
        to: Int,
    ) {
        moveQueueItem(from, to)
    }

    override fun resetCrossfade() {
        _controlState.update { it.copy(isCrossfading = false) }
    }

    override fun shufflePlaylist(randomTrackIndex: Int) {
        val queue = _queueData.value?.data ?: return
        val playlistId = queue.playlistId
        val firstPlayedTrack = queue.firstPlayedTrack ?: queue.listTracks.getOrNull(randomTrackIndex) ?: queue.listTracks.firstOrNull() ?: return
        val gen = nextGeneration()
        cancelQueueJobs()
        setShuffle(true)

        coroutineScope.launch {
            if (playlistId != null && playlistId.startsWith(LOCAL_PLAYLIST_ID)) {
                withContext(Dispatchers.IO) {
                    runCatching {
                        songRepository.insertSong(firstPlayedTrack.toSongEntity()).lastOrNull()
                        firstPlayedTrack.durationSeconds?.let {
                            songRepository.updateDurationSeconds(it, firstPlayedTrack.videoId)
                        }
                    }
                }
                if (loadGeneration != gen) return@launch
                withContext(Dispatchers.Main) {
                    _queueData.update { current ->
                        (current ?: QueueData()).copy(
                            queueState = QueueData.StateSource.STATE_CREATED,
                            data =
                                (current?.data ?: queue).copy(
                                    listTracks = listOf(firstPlayedTrack),
                                    firstPlayedTrack = firstPlayedTrack,
                                ),
                        )
                    }
                    iosPlayer.playWhenReady = true
                    iosPlayer.setMediaItem(firstPlayedTrack.toGenericMediaItem())
                }
                val longId = playlistId.replace(LOCAL_PLAYLIST_ID, "").toLongOrNull() ?: return@launch
                val localPlaylist =
                    withContext(Dispatchers.IO) {
                        localPlaylistRepository.getLocalPlaylist(longId).lastOrNull()?.data
                    }
                if (loadGeneration != gen) return@launch
                if (localPlaylist != null) {
                    val trackCount = localPlaylist.tracks?.size ?: 0
                    val listPosition =
                        (0 until trackCount).toMutableList().apply {
                            remove(randomTrackIndex)
                        }
                    if (listPosition.isEmpty()) {
                        _queueData.update { current ->
                            current?.copy(
                                queueState = QueueData.StateSource.STATE_INITIALIZED,
                                data = current.data.copy(continuation = null),
                            )
                        }
                        syncControlState()
                        return@launch
                    }
                    listPosition.shuffle()
                    val posStr = listPosition.joinToString(",")
                    _queueData.update { current ->
                        current?.copy(
                            data = current.data.copy(continuation = "SHUFFLE0_$posStr"),
                        )
                    }
                    loadMore()
                } else {
                    _queueData.update { current ->
                        current?.copy(
                            queueState = QueueData.StateSource.STATE_INITIALIZED,
                            data = current.data.copy(continuation = null),
                        )
                    }
                    syncControlState()
                }
            } else {
                // Remote or in-memory playlist shuffle: play the selected track immediately and shuffle the rest.
                val tracks = queue.listTracks
                if (tracks.isEmpty()) return@launch
                val startIdx = randomTrackIndex.coerceIn(0, tracks.lastIndex)
                val first = tracks[startIdx]
                withContext(Dispatchers.Main) {
                    if (loadGeneration != gen) return@withContext
                    iosPlayer.playWhenReady = true
                    iosPlayer.setMediaItem(first.toGenericMediaItem())
                    load(downloaded = 0, index = startIdx)
                }
            }
        }
    }

    override fun reshuffleRemainingQueue() {
        val tracks = _queueData.value?.data?.listTracks.orEmpty()
        val currentIdx = currentOrderIndex()
        if (currentIdx < 0 || currentIdx >= tracks.size - 2) return
        val tail = tracks.subList(currentIdx + 1, tracks.size)
        val anchorArtist = tracks[currentIdx].artists?.firstOrNull()?.name
        val reshuffledTail = smartArtistSpacedShuffle(tail, anchorArtist = anchorArtist)

        val workingIds = tracks.mapTo(ArrayList(tracks.size)) { it.videoId }
        for (offset in reshuffledTail.indices) {
            val targetIdx = currentIdx + 1 + offset
            val desiredId = reshuffledTail[offset].videoId
            var currentPos = -1
            for (scan in targetIdx until workingIds.size) {
                if (workingIds[scan] == desiredId) {
                    currentPos = scan
                    break
                }
            }
            if (currentPos > targetIdx) {
                moveQueueItem(currentPos, targetIdx)
                val moved = workingIds.removeAt(currentPos)
                workingIds.add(targetIdx, moved)
            }
        }
    }

    override fun loadMore() {
        val currentQueue = _queueData.value ?: return
        if (currentQueue.queueState == QueueData.StateSource.STATE_INITIALIZING) return
        val playlistId = currentQueue.data.playlistId
        val continuation = currentQueue.data.continuation
        val gen = loadGeneration

        if (playlistId != null && continuation != null) {
            if (playlistId.startsWith(LOCAL_PLAYLIST_ID)) {
                loadMoreJob?.cancel()
                loadMoreJob =
                    coroutineScope.launch(Dispatchers.IO) {
                        try {
                            _queueData.update { it?.copy(queueState = QueueData.StateSource.STATE_INITIALIZING) }
                            val longId = playlistId.replace(LOCAL_PLAYLIST_ID, "").toLongOrNull() ?: return@launch
                            if (continuation.startsWith("SHUFFLE")) {
                                val regex = Regex("(?<=SHUFFLE)\\d+(?=_)")
                                var offset = regex.find(continuation)?.value?.toIntOrNull() ?: return@launch
                                val posString = continuation.removePrefix("SHUFFLE${offset}_")
                                val listPosition =
                                    posString
                                        .removePrefix("[")
                                        .removeSuffix("]")
                                        .split(",")
                                        .mapNotNull { it.trim().toIntOrNull() }
                                if (listPosition.isEmpty()) return@launch
                                val start = 50 * offset
                                if (start >= listPosition.size) {
                                    _queueData.update { it?.copy(data = it.data.copy(continuation = null)) }
                                    return@launch
                                }
                                val theLastLoad = 50 * (offset + 1) >= listPosition.size
                                val slice = listPosition.subList(start, if (theLastLoad) listPosition.size else 50 * (offset + 1))
                                val pair = localPlaylistRepository.getPlaylistPairSongByListPosition(longId, slice).singleOrNull()
                                val songs =
                                    if (!pair.isNullOrEmpty()) {
                                        songRepository.getSongsByListVideoId(pair.map { it.songId }).lastOrNull().orEmpty()
                                    } else {
                                        emptyList()
                                    }
                                if (loadGeneration != gen) return@launch
                                if (songs.isNotEmpty()) {
                                    val anchor = _queueData.value?.data?.listTracks?.lastOrNull()?.artists?.firstOrNull()?.name
                                    val spaced =
                                        smartArtistSpacedShuffle(songs.toArrayListTrack(), anchorArtist = anchor)
                                            .toCollection(arrayListOf())
                                    loadMoreCatalog(spaced)
                                    offset++
                                    _queueData.update {
                                        it?.copy(
                                            data =
                                                it.data.copy(
                                                    continuation = if (!theLastLoad) "SHUFFLE${offset}_$posString" else null,
                                                ),
                                        )
                                    }
                                } else {
                                    _queueData.update { it?.copy(data = it.data.copy(continuation = null)) }
                                }
                            } else if (
                                continuation.startsWith(ASC) ||
                                continuation.startsWith(DESC) ||
                                continuation.startsWith(CUSTOM_ORDER) ||
                                continuation.startsWith(TITLE)
                            ) {
                                val filter =
                                    when {
                                        continuation.startsWith(ASC) -> FilterState.OlderFirst
                                        continuation.startsWith(DESC) -> FilterState.NewerFirst
                                        continuation.startsWith(CUSTOM_ORDER) -> FilterState.CustomOrder
                                        else -> FilterState.Title
                                    }
                                val converters = Converters()
                                when (filter) {
                                    FilterState.NewerFirst, FilterState.OlderFirst -> {
                                        val ts =
                                            (if (filter == FilterState.OlderFirst) continuation.removePrefix(ASC) else continuation.removePrefix(DESC))
                                                .toLongOrNull() ?: return@launch
                                        val dt = converters.fromTimestamp(ts) ?: return@launch
                                        val pair = localPlaylistRepository.getPlaylistPairSongByTime(longId, filter, dt).lastOrNull()
                                        val songs =
                                            if (!pair.isNullOrEmpty()) {
                                                songRepository.getSongsByListVideoId(pair.map { it.songId }).lastOrNull().orEmpty()
                                            } else {
                                                emptyList()
                                            }
                                        if (loadGeneration != gen) return@launch
                                        if (songs.isNotEmpty()) {
                                            loadMoreCatalog(songs.toArrayListTrack())
                                            val nextTs = pair?.lastOrNull()?.inPlaylist?.let { converters.dateToTimestamp(it) }
                                            _queueData.update {
                                                it?.copy(
                                                    data =
                                                        it.data.copy(
                                                            continuation = nextTs?.let { t -> (if (filter == FilterState.OlderFirst) ASC else DESC) + t },
                                                        ),
                                                )
                                            }
                                        } else {
                                            _queueData.update { it?.copy(data = it.data.copy(continuation = null)) }
                                        }
                                    }
                                    FilterState.Title, FilterState.CustomOrder -> {
                                        val offset =
                                            (if (filter == FilterState.CustomOrder) continuation.removePrefix(CUSTOM_ORDER) else continuation.removePrefix(TITLE))
                                                .toIntOrNull() ?: return@launch
                                        val pair = localPlaylistRepository.getPlaylistPairSongByOffset(longId, offset, filter).lastOrNull()
                                        val songs =
                                            if (!pair.isNullOrEmpty()) {
                                                songRepository.getSongsByListVideoId(pair.map { it.songId }).lastOrNull().orEmpty()
                                            } else {
                                                emptyList()
                                            }
                                        if (loadGeneration != gen) return@launch
                                        if (songs.isNotEmpty()) {
                                            loadMoreCatalog(songs.toArrayListTrack())
                                            _queueData.update {
                                                it?.copy(
                                                    data =
                                                        it.data.copy(
                                                            continuation =
                                                                if (filter == FilterState.CustomOrder) {
                                                                    CUSTOM_ORDER + (offset + 1)
                                                                } else {
                                                                    TITLE + (offset + 1)
                                                                },
                                                        ),
                                                )
                                            }
                                        } else {
                                            _queueData.update { it?.copy(data = it.data.copy(continuation = null)) }
                                        }
                                    }
                                }
                            }
                        } finally {
                            if (_queueData.value?.queueState == QueueData.StateSource.STATE_INITIALIZING) {
                                _queueData.update { it?.copy(queueState = QueueData.StateSource.STATE_INITIALIZED) }
                            }
                            withContext(Dispatchers.Main) { syncControlState() }
                        }
                    }
            } else {
                loadMoreJob?.cancel()
                loadMoreJob =
                    coroutineScope.launch(Dispatchers.IO) {
                        try {
                            _queueData.update { it?.copy(queueState = QueueData.StateSource.STATE_INITIALIZING) }
                            val response = songRepository.getContinueTrack(playlistId, continuation).lastOrNull()
                            if (loadGeneration != gen) return@launch
                            val list = response?.first
                            if (!list.isNullOrEmpty()) {
                                val existingIds = _queueData.value?.data?.listTracks?.mapTo(HashSet()) { it.videoId } ?: hashSetOf()
                                val deduped = list.filter { it.videoId !in existingIds }.distinctBy { it.videoId }.toCollection(arrayListOf())
                                if (deduped.isNotEmpty()) {
                                    loadMoreCatalog(deduped)
                                }
                                _queueData.update { it?.copy(data = it.data.copy(continuation = response.second)) }
                            } else {
                                _queueData.update { it?.copy(data = it.data.copy(continuation = null)) }
                                triggerEndlessQueueIfEnabled()
                            }
                        } finally {
                            if (_queueData.value?.queueState == QueueData.StateSource.STATE_INITIALIZING) {
                                _queueData.update { it?.copy(queueState = QueueData.StateSource.STATE_INITIALIZED) }
                            }
                            withContext(Dispatchers.Main) { syncControlState() }
                        }
                    }
            }
        } else {
            coroutineScope.launch(Dispatchers.IO) {
                triggerEndlessQueueIfEnabled()
            }
        }
    }

    private suspend fun triggerEndlessQueueIfEnabled() {
        val endless = runCatching { dataStoreManager.endlessQueue.first() == TRUE }.getOrDefault(false)
        if (!endless) return
        val lastTrack = _queueData.value?.data?.listTracks?.lastOrNull() ?: return
        val radioId = "RDAMVM${lastTrack.videoId}"
        if (radioId == _queueData.value?.data?.playlistId) return
        _queueData.update {
            it?.copy(
                queueState = QueueData.StateSource.STATE_INITIALIZED,
                data =
                    it.data.copy(
                        playlistId = radioId,
                        playlistType = PlaylistType.RADIO,
                    ),
            )
        }
        getRelated(lastTrack.videoId)
    }

    override fun getRelated(videoId: String) {
        if (_queueData.value?.queueState == QueueData.StateSource.STATE_INITIALIZING) return
        val gen = loadGeneration
        loadJob?.cancel()
        loadJob = null
        relatedJob?.cancel()
        loadMoreJob?.cancel()
        loadMoreJob = null
        relatedJob =
            coroutineScope.launch(Dispatchers.IO) {
                runCatching {
                    songRepository.getRelatedData(videoId).collect { response ->
                        if (loadGeneration != gen) return@collect
                        when (response) {
                            is Resource.Success -> {
                                val existingIds =
                                    _queueData.value?.data?.listTracks?.mapTo(HashSet()) { it.videoId }
                                        ?: hashSetOf()
                                existingIds.add(videoId)
                                val filtered =
                                    response.data
                                        ?.first
                                        ?.filter { it.videoId !in existingIds }
                                        ?.distinctBy { it.videoId }
                                        ?.toCollection(arrayListOf())
                                        ?: arrayListOf()
                                if (filtered.isNotEmpty()) {
                                    loadMoreCatalog(filtered)
                                }
                                _queueData.update { current ->
                                    (current ?: QueueData()).copy(
                                        queueState = QueueData.StateSource.STATE_INITIALIZED,
                                        data =
                                            (current?.data ?: QueueData.Data()).copy(
                                                continuation = response.data?.second,
                                            ),
                                    )
                                }
                                withContext(Dispatchers.Main) { syncControlState() }
                            }
                            is Resource.Error -> {
                                Logger.w(IOS_MEDIA_TAG, "getRelated error: ${response.message}")
                                _queueData.update { current ->
                                    current?.copy(
                                        queueState = QueueData.StateSource.STATE_INITIALIZED,
                                        data = current.data.copy(continuation = null),
                                    )
                                }
                                withContext(Dispatchers.Main) { syncControlState() }
                            }
                        }
                    }
                }.onFailure { err ->
                    Logger.w(IOS_MEDIA_TAG, "getRelated failed: ${err.message}")
                    _queueData.update { current ->
                        current?.copy(queueState = QueueData.StateSource.STATE_INITIALIZED)
                    }
                }
            }
    }

    override fun setQueueData(queueData: QueueData.Data) {
        cancelQueueJobs(cancelToggleRadio = false)
        _queueData.value =
            QueueData(
                queueState = QueueData.StateSource.STATE_CREATED,
                data = queueData,
            )
        iosPlayer.albumTrackIds =
            if (queueData.playlistType == PlaylistType.ALBUM) {
                queueData.listTracks.mapTo(HashSet()) { it.videoId }
            } else {
                emptySet()
            }
    }

    override fun getCurrentMediaItem(): GenericMediaItem? = iosPlayer.currentMediaItem

    override suspend fun moveItemUp(position: Int) {
        if (position > 0) moveQueueItem(position, position - 1)
    }

    override suspend fun moveItemDown(position: Int) {
        val size = _queueData.value?.data?.listTracks?.size ?: iosPlayer.mediaItemCount
        if (position < size - 1) moveQueueItem(position, position + 1)
    }

    override suspend fun moveItemToPlayNext(position: Int) {
        val current = currentOrderIndex()
        if (current < 0 || position == current || position == current + 1) return
        moveQueueItem(position, if (position < current) current else current + 1)
    }

    override fun addFirstMediaItemToIndex(
        mediaItem: GenericMediaItem?,
        index: Int,
    ) {
        if (mediaItem != null) {
            iosPlayer.moveMediaItem(0, index)
            _currentSongIndex.value = iosPlayer.currentMediaItemIndex
            syncControlState()
        }
    }

    override fun reset() {
        // Match Android MediaServiceHandlerImpl.reset(): clear queue metadata & cancel queue jobs
        // WITHOUT tearing down active playback (BaseViewModel calls reset() right before setQueueData()).
        nextGeneration()
        cancelQueueJobs()
        _queueData.value = QueueData()
    }

    /**
     * Populates the full playlist/album queue into [iosPlayer] around the currently playing track
     * WITHOUT stopping or restarting the active audio stream (exact Android parity).
     */
    override suspend fun load(
        downloaded: Int,
        index: Int?,
    ) {
        val tracks = _queueData.value?.data?.listTracks.orEmpty()
        if (tracks.isEmpty()) return
        _queueData.update { it?.copy(queueState = QueueData.StateSource.STATE_INITIALIZING) }

        val targetIndex = (index ?: 0).coerceIn(0, tracks.lastIndex)
        val clickedTrack = tracks[targetIndex]

        withContext(Dispatchers.Main) {
            val activeItem = iosPlayer.currentMediaItem
            val alreadyPlayingTarget =
                activeItem != null &&
                    activeItem.mediaId == clickedTrack.videoId &&
                    iosPlayer.mediaItemCount == 1

            if (alreadyPlayingTarget) {
                // Keep the playing item at slot 0 untouched while appending all other tracks,
                // then slide slot 0 into `targetIndex` with zero audio interruption!
                var insertIdx = 1
                for (i in tracks.indices) {
                    if (i == targetIndex) continue
                    iosPlayer.addMediaItemSilently(insertIdx++, tracks[i].toGenericMediaItem())
                }
                if (targetIndex != 0) {
                    iosPlayer.moveMediaItem(0, targetIndex)
                }
            } else {
                // Fresh load (e.g., direct load() call without prior setMediaItem).
                iosPlayer.clearMediaItems()
                tracks.forEach { iosPlayer.addMediaItem(it.toGenericMediaItem()) }
                iosPlayer.playWhenReady = true
                iosPlayer.seekTo(targetIndex, 0L)
            }

            _queueData.update { it?.copy(queueState = QueueData.StateSource.STATE_INITIALIZED) }
            if (iosPlayer.shuffleModeEnabled) {
                reorderQueueDataToPlayerOrder()
            } else {
                _currentSongIndex.value = iosPlayer.currentMediaItemIndex
            }
            iosPlayer.notifyTimelineUpdated("load")
            syncControlState()
            mayBeSaveRecentSong()
        }
    }

    override suspend fun loadMoreCatalog(
        listTrack: ArrayList<Track>,
        isAddToQueue: Boolean,
    ) {
        if (listTrack.isEmpty()) return
        withContext(Dispatchers.Main) {
            val startEmptyPlayer =
                isAddToQueue &&
                    _queueData.value?.data?.listTracks.isNullOrEmpty() &&
                    iosPlayer.mediaItemCount == 0
            var startedEmpty = false
            for (track in listTrack) {
                val item = track.toGenericMediaItem()
                if (startEmptyPlayer && !startedEmpty) {
                    startedEmpty = true
                    iosPlayer.playWhenReady = true
                    iosPlayer.setMediaItem(item)
                } else {
                    iosPlayer.addMediaItem(item)
                }
            }
            _queueData.update { current ->
                (current ?: QueueData())
                    .copy(queueState = QueueData.StateSource.STATE_INITIALIZED)
                    .addTrackList(listTrack)
            }
            if (iosPlayer.shuffleModeEnabled) {
                reorderQueueDataToPlayerOrder()
            }
            iosPlayer.notifyTimelineUpdated("loadMoreCatalog")
            syncControlState()
        }
    }

    override suspend fun updateCatalog(
        downloaded: Int,
        index: Int?,
    ): Boolean {
        load(downloaded = downloaded, index = index)
        return true
    }

    override fun addQueueToPlayer() {
        val tracks = _queueData.value?.data?.listTracks.orEmpty()
        iosPlayer.clearMediaItems()
        tracks.forEach { iosPlayer.addMediaItem(it.toGenericMediaItem()) }
        iosPlayer.notifyTimelineUpdated("addQueueToPlayer")
        syncControlState()
    }

    override fun loadPlaylistOrAlbum(index: Int?) {
        val gen = loadGeneration
        loadJob?.cancel()
        loadJob =
            coroutineScope.launch {
                if (loadGeneration != gen) return@launch
                load(downloaded = 0, index = index)
            }
    }

    override fun setCurrentSongIndex(index: Int) {
        _currentSongIndex.value = index
    }

    override suspend fun playNext(track: Track) {
        withContext(Dispatchers.Main) {
            val currentOrder = currentOrderIndex()
            val insertOrder =
                if (iosPlayer.mediaItemCount == 0) {
                    0
                } else {
                    (currentOrder + 1).coerceIn(0, iosPlayer.mediaItemCount)
                }
            if (iosPlayer.mediaItemCount == 0) {
                iosPlayer.playWhenReady = true
                iosPlayer.setMediaItem(track.toGenericMediaItem())
                _queueData.value =
                    QueueData(
                        queueState = QueueData.StateSource.STATE_INITIALIZED,
                        data = QueueData.Data(listTracks = listOf(track), firstPlayedTrack = track),
                    )
            } else {
                val insertUnshuffled = (iosPlayer.currentMediaItemIndex + 1).coerceIn(0, iosPlayer.mediaItemCount)
                iosPlayer.addMediaItem(insertUnshuffled, track.toGenericMediaItem())
                _queueData.update { current ->
                    val base = current ?: QueueData(queueState = QueueData.StateSource.STATE_INITIALIZED)
                    val idx = insertOrder.coerceIn(0, base.data.listTracks.size)
                    base.addToIndex(track, idx)
                }
                if (iosPlayer.shuffleModeEnabled) {
                    reorderQueueDataToPlayerOrder()
                }
                iosPlayer.notifyTimelineUpdated("playNext")
            }
            syncControlState()
        }
    }

    override suspend fun <T> loadMediaItem(
        anyTrack: T,
        type: String,
        index: Int?,
    ) {
        val track: Track? =
            when (anyTrack) {
                is Track -> anyTrack
                is SongEntity -> anyTrack.toTrack()
                else -> null
            }
        val mediaItem =
            when (anyTrack) {
                is Track -> anyTrack.toGenericMediaItem()
                is SongEntity -> anyTrack.toGenericMediaItem()
                is GenericMediaItem -> anyTrack
                else -> return
            }

        val gen = nextGeneration()
        cancelQueueJobs()

        if (track?.isExplicit == true) {
            val allowExplicit = runCatching { dataStoreManager.explicitContentEnabled.first() != FALSE }.getOrDefault(true)
            if (!allowExplicit) {
                showToast(ToastType.ExplicitContent)
                return
            }
        }
        if (loadGeneration != gen) return

        // Ensure _queueData holds at least the clicked track if caller didn't pre-populate a playlist.
        val existingTracks = _queueData.value?.data?.listTracks
        if (existingTracks.isNullOrEmpty() && track != null) {
            _queueData.value =
                QueueData(
                    queueState = QueueData.StateSource.STATE_CREATED,
                    data = QueueData.Data(listTracks = listOf(track), firstPlayedTrack = track),
                )
        } else {
            _queueData.update { it?.copy(queueState = QueueData.StateSource.STATE_CREATED) }
        }

        withContext(Dispatchers.Main) {
            if (loadGeneration != gen) return@withContext
            addMediaItem(mediaItem, playWhenReady = type != RECOVER_TRACK_QUEUE)
        }

        // Persist SongEntity + duration in Room immediately (matching Android).
        if (track != null) {
            coroutineScope.launch(Dispatchers.IO) {
                runCatching {
                    songRepository.insertSong(track.toSongEntity()).lastOrNull()
                    track.durationSeconds?.let {
                        songRepository.updateDurationSeconds(it, track.videoId)
                    }
                }
            }
        }

        // Populate full queue (playlist/album/radio OR related songs) — fixes disabled Next (`>>`) arrow!
        when (type) {
            SONG_CLICK, VIDEO_CLICK, SHARE -> {
                getRelated(mediaItem.mediaId)
            }
            PLAYLIST_CLICK, ALBUM_CLICK, RADIO_CLICK -> {
                loadPlaylistOrAlbum(index)
            }
            else -> {
                // If caller already populated multi-track queueData (e.g. recover/custom), hydrate it too.
                if ((_queueData.value?.data?.listTracks?.size ?: 0) > 1) {
                    loadPlaylistOrAlbum(index)
                } else {
                    _queueData.update { it?.copy(queueState = QueueData.StateSource.STATE_INITIALIZED) }
                }
            }
        }
    }

    override fun getPlayerDuration(): Long = iosPlayer.duration

    override fun getProgress(): Long = iosPlayer.currentPosition

    override fun startProgressUpdate() {
        progressJob?.cancel()
        progressJob =
            coroutineScope.launch(Dispatchers.Main) {
                while (isActive && iosPlayer.isPlaying) {
                    val pos = iosPlayer.currentPosition
                    val dur = iosPlayer.duration
                    if (dur > 0L && dur != lastReportedDurationMs) {
                        lastReportedDurationMs = dur
                        _simpleMediaState.value = SimpleMediaState.Ready(dur)
                        // Duration just became known — push once to Lock Screen.
                        updateNowPlayingInfo()
                    }
                    _simpleMediaState.value = SimpleMediaState.Progress(pos)
                    delay(500L)
                }
            }
    }

    override fun stopProgressUpdate() {
        progressJob?.cancel()
        progressJob = null
    }

    override fun startBufferedUpdate() {
        bufferedJob?.cancel()
        bufferedJob =
            coroutineScope.launch(Dispatchers.Main) {
                while (isActive && iosPlayer.isPlaying) {
                    val pct = iosPlayer.bufferedPercentage
                    val dur = iosPlayer.duration
                    if (dur > 0L && pct in 1..99) {
                        _simpleMediaState.value = SimpleMediaState.Loading(bufferedPercentage = pct, duration = dur)
                    }
                    if (pct >= 100) break
                    delay(1_500L)
                }
            }
    }

    override fun stopBufferedUpdate() {
        bufferedJob?.cancel()
        bufferedJob = null
    }

    override fun mayBeNormalizeVolume() = Unit

    override fun mayBeSaveRecentSong(runBlocking: Boolean) {
        val saveAction: suspend () -> Unit = {
            runCatching {
                val videoId = _nowPlayingState.value.songEntity?.videoId ?: _nowPlaying.value?.mediaId
                val qState = _queueData.value
                if (!videoId.isNullOrBlank() && qState?.queueState == QueueData.StateSource.STATE_INITIALIZED) {
                    dataStoreManager.saveRecentSong(videoId, iosPlayer.contentPosition)
                    dataStoreManager.setPlaylistFromSaved(qState.data.playlistName ?: "")
                    val snapshot = ArrayList(qState.data.listTracks)
                    if (snapshot.isNotEmpty()) {
                        songRepository.recoverQueue(snapshot)
                    }
                }
            }
        }
        if (runBlocking) {
            saveQueueJob?.cancel()
            runBlocking { saveAction() }
        } else {
            saveQueueJob?.cancel()
            saveQueueJob =
                coroutineScope.launch(Dispatchers.IO) {
                    delay(250L)
                    saveAction()
                }
        }
    }

    override fun mayBeSavePlaybackState() {
        coroutineScope.launch(Dispatchers.IO) {
            runCatching {
                if (dataStoreManager.saveStateOfPlayback.first() == TRUE) {
                    dataStoreManager.recoverShuffleAndRepeatKey(iosPlayer.shuffleModeEnabled, iosPlayer.repeatMode)
                }
            }
        }
    }

    override fun mayBeRestoreQueue() {
        coroutineScope.launch(Dispatchers.IO) {
            runCatching {
                if (dataStoreManager.saveRecentSongAndQueue.first() == TRUE) {
                    restoreSavedQueue(playWhenReady = false)
                }
            }
        }
    }

    override suspend fun restoreQueueAndPlay(): Boolean = restoreSavedQueue(playWhenReady = true)

    private suspend fun restoreSavedQueue(playWhenReady: Boolean): Boolean =
        restoreQueueMutex.withLock {
            if (iosPlayer.mediaItemCount > 0) {
                if (playWhenReady) {
                    withContext(Dispatchers.Main) {
                        iosPlayer.play()
                        startProgressUpdate()
                        syncControlState()
                        updateNowPlayingInfo()
                    }
                }
                return@withLock true
            }
            val recentId = runCatching { dataStoreManager.recentMediaId.first() }.getOrNull().orEmpty()
            if (recentId.isBlank()) return@withLock false
            val currentTrack =
                runCatching { songRepository.getSongById(recentId).lastOrNull()?.toTrack() }.getOrNull()
                    ?: return@withLock false
            val savedPosition = runCatching { dataStoreManager.recentPosition.first().toLongOrNull() ?: 0L }.getOrDefault(0L)
            val savedTracks =
                runCatching {
                    songRepository.getSavedQueue().singleOrNull()?.firstOrNull()?.listTrack.orEmpty()
                }.getOrDefault(emptyList())
            var idx = savedTracks.indexOfFirst { it.videoId == currentTrack.videoId }
            val listTracks =
                if (idx == -1) {
                    idx = 0
                    (listOf(currentTrack) + savedTracks).toCollection(arrayListOf())
                } else {
                    savedTracks.toCollection(arrayListOf())
                }
            val playlistName = runCatching { dataStoreManager.playlistFromSaved.first() }.getOrDefault("")
            setQueueData(
                QueueData.Data(
                    listTracks = listTracks,
                    firstPlayedTrack = currentTrack,
                    playlistId = LOCAL_PLAYLIST_ID_SAVED_QUEUE,
                    playlistName = playlistName,
                    playlistType = PlaylistType.PLAYLIST,
                    continuation = null,
                ),
            )
            withContext(Dispatchers.Main) {
                iosPlayer.playWhenReady = playWhenReady
                iosPlayer.setMediaItem(currentTrack.toGenericMediaItem())
            }
            load(downloaded = 0, index = idx)
            withContext(Dispatchers.Main) {
                if (savedPosition > 0L) {
                    iosPlayer.seekTo(savedPosition)
                    _simpleMediaState.value = SimpleMediaState.Progress(savedPosition)
                }
                syncControlState()
                updateNowPlayingInfo()
            }
            true
        }

    override fun shouldReleaseOnTaskRemoved(): Boolean = false

    override fun release() {
        mayBeSaveRecentSong(runBlocking = true)
        mayBeSavePlaybackState()
        nextGeneration()
        cancelQueueJobs()
        resolveJob?.cancel()
        formatJob?.cancel()
        artworkJob?.cancel()
        sleepTimerJob?.cancel()
        saveQueueJob?.cancel()
        stopProgressUpdate()
        stopBufferedUpdate()
        iosPlayer.release()
    }
}

private fun Track.toGenericMediaItem(): GenericMediaItem =
    GenericMediaItem(
        mediaId = videoId,
        uri = videoId,
        metadata =
            GenericMediaMetadata(
                title = title,
                artist = artists?.joinToString(", ") { it.name }.orEmpty(),
                albumTitle = album?.name,
                artworkUri = thumbnails?.lastOrNull()?.url,
                description = duration,
            ),
    )

private fun SongEntity.toGenericMediaItem(): GenericMediaItem =
    GenericMediaItem(
        mediaId = videoId,
        uri = videoId,
        metadata =
            GenericMediaMetadata(
                title = title,
                artist = artistName?.joinToString(", ") { it }.orEmpty(),
                albumTitle = albumName,
                artworkUri = thumbnails,
                description = duration,
            ),
    )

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
import com.maxrave.common.MERGING_DATA_TYPE
import com.maxrave.common.SPONSOR_BLOCK_MIN_SEGMENT_SECONDS
import com.maxrave.common.SPONSOR_BLOCK_SKIP_MARGIN_MS
import com.maxrave.common.SponsorBlockType
import com.maxrave.common.TITLE
import com.maxrave.data.db.Converters
import com.maxrave.data.lastfm.LastfmScrobbler
import com.maxrave.data.mediaservice.mac.MacOSMediaIntegration
import com.maxrave.data.mediaservice.mac.MacOSRemoteCommandListener
import com.maxrave.data.mediaservice.mac.NowPlayingInfo
import com.maxrave.domain.data.entities.NewFormatEntity
import com.maxrave.domain.data.entities.SongEntity
import com.maxrave.domain.data.model.browse.album.Track
import com.maxrave.domain.data.model.mediaService.SponsorSkipSegments
import com.maxrave.domain.data.model.searchResult.songs.Artist
import com.maxrave.domain.data.model.streams.YouTubeWatchEndpoint
import com.maxrave.domain.data.player.AppOnScreen
import com.maxrave.domain.data.player.AudioEffects
import com.maxrave.domain.data.player.StereoWidener
import com.maxrave.domain.data.player.DelayEffect
import com.maxrave.domain.data.player.EightDDirection
import com.maxrave.domain.data.player.EightDEffect
import com.maxrave.domain.data.player.GenericCastState
import com.maxrave.domain.data.player.GenericCommandButton
import com.maxrave.domain.data.player.GenericMediaItem
import com.maxrave.domain.data.player.GenericMediaMetadata
import com.maxrave.domain.data.player.GenericPlaybackParameters
import com.maxrave.domain.data.player.GenericTracks
import com.maxrave.domain.data.player.KaraokeEffect
import com.maxrave.domain.data.player.PlayerConstants
import com.maxrave.domain.data.player.PlayerError
import com.maxrave.domain.data.player.ReverbEffect
import com.maxrave.domain.data.player.ReverbPreset
import com.maxrave.domain.extension.isBefore
import com.maxrave.domain.extension.isVideo
import com.maxrave.domain.extension.now
import com.maxrave.domain.extension.toGenericMediaItem
import com.maxrave.domain.extension.toSongEntity
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.manager.DataStoreManager.Values.FALSE
import com.maxrave.domain.manager.DataStoreManager.Values.TRUE
import com.maxrave.domain.mediaservice.handler.ControlState
import com.maxrave.domain.mediaservice.handler.MediaPlayerHandler
import com.maxrave.domain.mediaservice.handler.NowPlayingTrackState
import com.maxrave.domain.mediaservice.handler.PlayerEvent
import com.maxrave.domain.mediaservice.handler.PlaylistType
import com.maxrave.domain.mediaservice.handler.QueueData
import com.maxrave.domain.mediaservice.handler.RadioQueueTrim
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
import com.maxrave.domain.utils.MusicVideoType
import com.maxrave.domain.utils.isRadioQueueId
import com.maxrave.domain.utils.PlaybackBlocklistState
import com.maxrave.domain.utils.Resource
import com.maxrave.domain.utils.connectArtists
import com.maxrave.domain.utils.isEndlessQueueId
import com.maxrave.domain.utils.playbackBlocklistFlow
import com.maxrave.domain.utils.smartArtistSpacedShuffle
import com.maxrave.domain.utils.toArrayListTrack
import com.maxrave.domain.utils.toListName
import com.maxrave.domain.utils.toSongEntity
import com.maxrave.domain.utils.toTrack
import com.maxrave.logger.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.cancellable
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.koin.mp.KoinPlatform.getKoin
import org.simpmusic.nowplayingcenter.NPYC
import org.simpmusic.nowplayingcenter.domain.NowPlayingListener
import org.simpmusic.nowplayingcenter.domain.Platform
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.time.Duration.Companion.milliseconds

private val TAG = "JvmMediaPlayerHandler"

// Ceiling on how far the published position may run ahead of the last real reading from mpv.
// Sized just above the largest staircase step measured on this machine (~520 ms), so an ordinary
// gap is bridged while a genuine stall stops the number rather than letting it drift.
private const val SMOOTH_MAX_LEAD_MS = 600L

// A jump wider than this is a seek or a track change, not the staircase — take the real value
// immediately instead of easing towards it.
private const val SMOOTH_SNAP_MS = 1_000L

// Position tick while no window is on screen (AppOnScreen). Nothing draws the position then, and a
// minimized window still renders on Windows and Linux, so 50 ms ticks were 20 frames a second of
// it. A second still serves what reads the ticks off screen: SponsorBlock (a skip can now land up to
// a second late), the watch-time pings, the 5 s position save and the scrobbler.
private const val OFF_SCREEN_TICK_MS = 1_000L

private const val MAX_CONSECUTIVE_ERROR_SKIPS = 5

class JvmMediaPlayerHandlerImpl(
    private val dataStoreManager: DataStoreManager,
    private val songRepository: SongRepository,
    private val streamRepository: StreamRepository,
    private val localPlaylistRepository: LocalPlaylistRepository,
    private val analyticsRepository: AnalyticsRepository,
    private val discordRepository: DiscordRepository,
    private val coroutineScope: CoroutineScope,
    playerOverride: MediaPlayerInterface? = null,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
) : MediaPlayerHandler,
    MediaPlayerListener {
    private val backgroundScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // Smoothing state for the position this handler PUBLISHES. Measured on 2026-09-12: mpv moves
    // `time-pos` only three to four times a second, in steps of 250-500 ms, so the raw number is a
    // staircase and every progress bar and clock in the app inherits it. Upstream cannot do better
    // — mpv#13695 asks for a finer property and is still open, and mpv#4195 shows property
    // observation is coarser still — so the client has to fill the gaps in itself, which is exactly
    // what mpv#15253 tells client authors to do.
    //
    // Only what is PUBLISHED is smoothed. Everything that reads the player to decide something —
    // the crossfade trigger, the sleep timer, the position persist, the scrobbler — still sees
    // mpv's own number.
    private var smoothAnchorMs = -1L
    private var smoothAnchorAtNanos = 0L
    private var smoothLastPublishedMs = -1L

    /**
     * Drops the smoothing so the very next tick publishes mpv's own number.
     *
     * Called wherever the position is MOVED rather than allowed to advance. The numeric guard in
     * [smoothedPosition] cannot stand in for this: the most the published value can ever run ahead
     * is [SMOOTH_MAX_LEAD_MS], so a backwards seek shorter than that is arithmetically
     * indistinguishable from having simply extrapolated too far — and treated as the latter, the
     * bar would sit still instead of following the drag.
     */
    private fun resetPositionSmoothing() {
        smoothAnchorMs = -1L
        smoothLastPublishedMs = -1L
    }

    private fun smoothedPosition(rawMs: Long): Long {
        val playing = _controlState.value.isPlaying
        val currentUiState = _simpleMediaState.value
        val isBufferingUi =
            player.playbackState == PlayerConstants.STATE_BUFFERING ||
                currentUiState is SimpleMediaState.Loading ||
                currentUiState is SimpleMediaState.Buffering
        val nowNanos = System.nanoTime()
        val resync =
            !playing ||
                isBufferingUi ||
                smoothAnchorMs < 0L ||
                rawMs <= 0L ||
                kotlin.math.abs(rawMs - smoothLastPublishedMs) > SMOOTH_SNAP_MS
        if (resync) {
            smoothAnchorMs = rawMs
            smoothAnchorAtNanos = nowNanos
            smoothLastPublishedMs = rawMs
            return rawMs
        }
        if (rawMs != smoothAnchorMs) {
            smoothAnchorMs = rawMs
            smoothAnchorAtNanos = nowNanos
        }
        val speed = player.playbackParameters.speed.takeIf { it > 0f } ?: 1f
        val elapsedMs = ((nowNanos - smoothAnchorAtNanos) / 1_000_000L * speed).toLong()
        val predictedMs = smoothAnchorMs + elapsedMs.coerceAtMost(SMOOTH_MAX_LEAD_MS)
        val publishedMs = maxOf(smoothLastPublishedMs, predictedMs)
        smoothLastPublishedMs = publishedMs
        return publishedMs
    }

    // Linux (MPRIS) and Windows (SMTC) both go through NPYC/JMTC; macOS uses the
    // dedicated MacOSMediaIntegration below. runCatching keeps a failed native
    // init from taking down the whole handler — every nypc call site is already
    // null-safe, so a null here simply disables system media controls.
    private val nypc =
        if (playerOverride == null && (getPlatform() is Platform.Linux || getPlatform() is Platform.Windows)) {
            runCatching { NPYC(getPlatform()) }.getOrNull()
        } else {
            null
        }

    // macOS Media Integration (Now Playing Center + Remote Command Center)
    private val macOSMediaIntegration: MacOSMediaIntegration? by lazy {
        if (MacOSMediaIntegration.isSupported()) {
            MacOSMediaIntegration.getInstance()
        } else {
            null
        }
    }

    private fun getPlatform(): Platform {
        val os = System.getProperty("os.name").lowercase()
        return if (os.contains("win")) {
            Platform.Windows
        } else if (os.contains("mac")) {
            Platform.MacOs
        } else {
            Platform.Linux(
                "SimpMusic",
                // MPRIS DesktopEntry: GNOME takes the media widget's icon from "<this>.desktop",
                // so it must name the file the AppImage's AppRun installs (desktopApp/build.gradle.kts).
                "com-maxrave-simpmusic-MainKt",
            )
        }
    }

    override val player: MediaPlayerInterface = playerOverride ?: getKoin().get()

    @Volatile
    private var discordRPC: RichPresenceClient? = null

    /**
     * Built here rather than injected: it needs nothing this handler does not already hold, and
     * threading it through [createMediaServiceHandler] would mean changing that expect signature
     * and all three actuals for one dependency.
     */
    private val lastfmScrobbler = LastfmScrobbler(dataStoreManager)
    override var onUpdateNotification: (List<GenericCommandButton>) -> Unit = {}
    override var showToast: (ToastType) -> Unit = {}
    override var pushPlayerError: (PlayerError) -> Unit = {}
    private val _simpleMediaState = MutableStateFlow<SimpleMediaState>(SimpleMediaState.Initial)
    override val simpleMediaState: StateFlow<SimpleMediaState> = _simpleMediaState.asStateFlow()

    private val _nowPlaying = MutableStateFlow<GenericMediaItem?>(player.currentMediaItem)
    override val nowPlaying: StateFlow<GenericMediaItem?> = _nowPlaying.asStateFlow()

    private val _queueData =
        MutableStateFlow<QueueData>(
            QueueData(
                queueState = QueueData.StateSource.STATE_CREATED,
                data = QueueData.Data(),
            ),
        )
    override val queueData = _queueData.asStateFlow()

    private val _controlState =
        MutableStateFlow<ControlState>(
            ControlState(
                isPlaying = player.isPlaying,
                isShuffle = player.shuffleModeEnabled,
                repeatState =
                    when (player.repeatMode) {
                        PlayerConstants.REPEAT_MODE_ONE -> {
                            RepeatState.One
                        }

                        PlayerConstants.REPEAT_MODE_ALL -> {
                            RepeatState.All
                        }

                        PlayerConstants.REPEAT_MODE_OFF -> {
                            RepeatState.None
                        }

                        else -> {
                            RepeatState.None
                        }
                    },
                isLiked = false,
                isNextAvailable = player.hasNextMediaItem(),
                isPreviousAvailable = player.hasPreviousMediaItem(),
                isCrossfading = false,
                volume = player.volume,
            ),
        )

    override val controlState: StateFlow<ControlState> = _controlState.asStateFlow()

    private val _nowPlayingState = MutableStateFlow<NowPlayingTrackState>(NowPlayingTrackState.initial())
    override val nowPlayingState: StateFlow<NowPlayingTrackState> = _nowPlayingState.asStateFlow()

    private val _sleepTimerState = MutableStateFlow<SleepTimerState>(SleepTimerState(false, 0))
    override val sleepTimerState: StateFlow<SleepTimerState> = _sleepTimerState.asStateFlow()

    // SponsorBlock skip segments
    private val _skipSegments: MutableStateFlow<List<SponsorSkipSegments>?> = MutableStateFlow<List<SponsorSkipSegments>?>(null)
    override val skipSegments: StateFlow<List<SponsorSkipSegments>?> = _skipSegments.asStateFlow()

    // SponsorBlock's ticked categories, kept current by a collector in init; null while SponsorBlock is
    // off or not loaded yet. The per-tick skip check reads this instead of asking DataStore on every 50 ms tick: those
    // reads (one for the switch plus one per category) kept landing in the middle of the 5 s position
    // save on Windows (see ReadsWaitForWritesStorage).
    private val sponsorBlockCategories = MutableStateFlow<Set<String>?>(null)

    private val _format: MutableStateFlow<NewFormatEntity?> = MutableStateFlow<NewFormatEntity?>(null)
    override val format: StateFlow<NewFormatEntity?> = _format.asStateFlow()

    private val _currentSongIndex: MutableStateFlow<Int> = MutableStateFlow(player.currentMediaItemIndex)
    override val currentSongIndex: StateFlow<Int> = _currentSongIndex.asStateFlow()

    // Desktop never casts; expose a fixed not-casting state to satisfy the interface.
    override val castState: StateFlow<GenericCastState> = MutableStateFlow(GenericCastState.NOT_CASTING).asStateFlow()

    // List of Specific variables

    private var skipSilent = false

    private var normalizeVolume = false

    private var watchTimeList: ArrayList<Float> = arrayListOf()

    private var volumeNormalizationJob: Job? = null

    private var sleepTimerJob: Job? = null

    @Volatile
    private var sleepSongsRemaining: Int = 0

    @Volatile
    private var lastTransitionMediaId: String? = null

    @Volatile
    private var currentBlocklist: PlaybackBlocklistState = PlaybackBlocklistState()

    @Volatile
    private var blockedSkipStreak: Int = 0

    @Volatile
    private var endlessQueueEnabled: Boolean = false

    @Volatile
    private var saveStateOfPlaybackEnabled: Boolean = false

    @Volatile
    private var lastRawPositionMs: Long = 0L

    private val consecutiveErrorSkips = AtomicInteger(0)

    @Volatile
    private var lastErrorMediaId: String? = null

    @Volatile
    private var explicitContentAllowed: Boolean = true

    private var errorAutoSkipJob: Job? = null

    private var initPlaybackJob: Job? = null

    private var nypcNowPlayingJob: Job? = null

    private var nypcButtonsJob: Job? = null

    private var nypcDurationJob: Job? = null

    private val watchTimeLock = Any()

    /** How long the sleep timer spends ramping the volume down before it stops playback. */
    private val sleepFadeDurationMs = 5_000L

    /** Steps in that ramp — 50, matching the crossfade ramp, so 100ms per step at 5 seconds. */
    private val sleepFadeSteps = 50

    /**
     * Silence held after the ramp before playback is actually stopped.
     *
     * On Android the gain sits ahead of the audio sink, which buffers 250–750 ms, so pausing the
     * instant the ramp hits zero still cuts at roughly -12 dBFS. Desktop rides the device mixer and
     * is immediate, but keeps the same tail: it costs nothing during silence and keeps both
     * platforms on one timeline.
     */
    private val sleepFadeTailMs = 800L

    private var getSkipSegmentsJob: Job? = null

    private var getFormatJob: Job? = null

    private var progressJob: Job? = null

    private var bufferedJob: Job? = null

    private var updateNotificationJob: Job? = null

    private var toggleLikeJob: Job? = null

    private var loadJob: Job? = null
    private var getRelatedJob: Job? = null
    private var loadMoreJob: Job? = null
    private var toggleRadioJob: Job? = null
    private var shufflePlaylistJob: Job? = null
    private val loadMediaItemGeneration = AtomicLong(0L)
    private val restoreQueueMutex = Mutex()

    private fun cancelQueueLoadingJobs(
        cancelToggleRadio: Boolean = true,
        cancelShufflePlaylist: Boolean = true,
    ) {
        loadJob?.cancel()
        loadJob = null
        getRelatedJob?.cancel()
        getRelatedJob = null
        loadMoreJob?.cancel()
        loadMoreJob = null
        if (cancelToggleRadio) {
            toggleRadioJob?.cancel()
            toggleRadioJob = null
        }
        if (cancelShufflePlaylist) {
            shufflePlaylistJob?.cancel()
            shufflePlaylistJob = null
        }
    }

    private var songEntityJob: Job? = null

    private var jobWatchtime: Job? = null

    private var getDataOfNowPlayingTrackStateJob: Job? = null

    // Discord Rich Presence is pushed event-driven (song change, resume, seek, speed) instead of on
    // the 100ms progress tick: the gateway only tolerates a few presence updates per minute, so the
    // old 10Hz spam kept disconnecting the socket and froze presence on the previous song (#2236).
    // Ordering uses a monotonic sequence (rpcEventSeq), NOT wall-clock time, since the wall clock can
    // step backward (NTP/manual) and would otherwise freeze presence. Snapshots are written with a
    // compare-and-keep-newest update (never overwriting a newer `seq` with an older one, regardless of
    // suspend-resume interleaving) and conflated through a single sender (rpcSenderJob), which drops
    // any snapshot older than the last one it handled and drops snapshots while playback isn't active
    // (per controlState.isPlaying) so a stale in-flight send can't resurrect presence after pause/close.
    private val rpcEventSeq = AtomicLong(0L)

    private data class RpcSnapshot(
        val song: SongEntity,
        val progressMs: Long,
        val durationMs: Long,
        val speed: Float,
        val seq: Long,
    )

    private val rpcSnapshotFlow = MutableStateFlow<RpcSnapshot?>(null)

    @Volatile
    private var rpcSenderJob: Job? = null

    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }

    private fun fromListIntToString(list: List<Int>?): String? = list?.let { json.encodeToString(list) }

    private fun fromStringToListInt(value: String?): List<Int>? =
        try {
            value?.let { json.decodeFromString<List<Int>>(it) }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }

    //
    init {
        player.addListener(this)
        progressJob = Job()
        bufferedJob = Job()
        sleepTimerJob = Job()
        volumeNormalizationJob = Job()
        updateNotificationJob = Job()
        toggleLikeJob = Job()
        loadJob = Job()
        songEntityJob = Job()
        getSkipSegmentsJob = Job()
        getFormatJob = Job()
        jobWatchtime = Job()
        skipSilent = runBlocking { dataStoreManager.skipSilent.first() == TRUE }
        backgroundScope.launch {
            dataStoreManager.explicitContentEnabled.collectLatest { enabled ->
                explicitContentAllowed = enabled != FALSE
            }
        }
        backgroundScope.launch {
            dataStoreManager.playbackBlocklistFlow().collectLatest { state ->
                currentBlocklist = state
            }
        }
        // Collected rather than read once like the settings around it: the equalizer is adjusted
        // while music is playing, and a curve that only takes effect after a restart is useless
        // for judging what you just changed.
        backgroundScope.launch {
            combine(
                dataStoreManager.equalizerEnabled,
                dataStoreManager.equalizerBands,
                dataStoreManager.equalizerPreamp,
            ) { enabled, bands, preamp -> Triple(enabled == TRUE, bands, preamp) }
                .distinctUntilChanged()
                .collect { (enabled, bands, preamp) ->
                    // Switched off sends a flat curve rather than skipping the call: the filter
                    // chain has to actually come out of mpv, and the stored bands are left alone
                    // so switching back on returns to the user's own shape.
                    player.setEqualizer(
                        bandsDb =
                            if (enabled) bands.split(",").mapNotNull { it.trim().toFloatOrNull() } else emptyList(),
                        preampDb = if (enabled) preamp else 0f,
                    )
                }
        }
        // A collector of its own rather than more legs on the equalizer's: `combine` takes at most
        // five flows with a lambda, and these seven fold into two halves that each stand alone.
        backgroundScope.launch {
            val delayEffects =
                combine(
                    dataStoreManager.delayEnabled,
                    dataStoreManager.delayTimeMs,
                    dataStoreManager.delayFeedback,
                    dataStoreManager.delayMix,
                ) { enabled, timeMs, feedback, mix ->
                    // Off is null rather than a zero mix: the filter has to actually come out of
                    // mpv's chain, and the stored values are left alone so switching back on
                    // returns to the user's own settings.
                    if (enabled == TRUE) DelayEffect(timeMs = timeMs, feedback = feedback, mix = mix) else null
                }
            val reverbEffects =
                combine(
                    dataStoreManager.reverbEnabled,
                    dataStoreManager.reverbPreset,
                    dataStoreManager.reverbMix,
                ) { enabled, presetName, mix ->
                    if (enabled == TRUE) {
                        ReverbEffect(
                            // A room written by a newer build is a name this one has never heard
                            // of; falling back beats letting valueOf take the whole collector down.
                            preset = runCatching { ReverbPreset.valueOf(presetName) }.getOrDefault(ReverbPreset.HALL),
                            mix = mix,
                        )
                    } else {
                        null
                    }
                }
            val widenEffect =
                combine(dataStoreManager.stereoWidenEnabled, dataStoreManager.stereoWidenAmount) { enabled, amount ->
                    if (enabled == TRUE) StereoWidener.widthFor(amount) else null
                }
            combine(delayEffects, reverbEffects, widenEffect) { echo, room, width ->
                AudioEffects(delay = echo, reverb = room, stereoWidth = width)
            }
                .distinctUntilChanged()
                .collect { effects -> player.setAudioEffects(effects) }
        }
        backgroundScope.launch {
            combine(
                dataStoreManager.eightDEnabled,
                dataStoreManager.eightDDirection,
                dataStoreManager.eightDPeriodSeconds,
            ) { enabled, direction, seconds ->
                if (enabled == TRUE) {
                    EightDEffect(EightDDirection.fromStored(direction), seconds).normalized()
                } else {
                    null
                }
            }.distinctUntilChanged().collect { player.setEightD(it) }
        }
        backgroundScope.launch {
            var lastKaraoke: KaraokeEffect? = null
            dataStoreManager.getString(KaraokeEffect.DATASTORE_KEY).collect { raw ->
                val effect = KaraokeEffect.decodeFromJson(raw)
                if (effect != lastKaraoke) {
                    lastKaraoke = effect
                    player.setKaraokeEffect(effect)
                }
            }
        }
        normalizeVolume =
            runBlocking { dataStoreManager.normalizeVolume.first() == TRUE }
        coroutineScope.launch {
            dataStoreManager.studioMasteringEnabled.distinctUntilChanged().collectLatest { v ->
                player.setStudioMasteringEnabled(v == TRUE)
            }
        }
        coroutineScope.launch {
            dataStoreManager.dynamicLoudnessEnabled.distinctUntilChanged().collectLatest { v ->
                player.setDynamicLoudnessEnabled(v == TRUE)
            }
        }
        coroutineScope.launch {
            dataStoreManager.maxBassLevel.distinctUntilChanged().collectLatest { level ->
                player.setMaxBassLevel(level)
            }
        }
        _nowPlaying.value = player.currentMediaItem
        saveStateOfPlaybackEnabled = runBlocking { dataStoreManager.saveStateOfPlayback.first() } == TRUE
        backgroundScope.launch {
            dataStoreManager.saveStateOfPlayback.collectLatest { value ->
                saveStateOfPlaybackEnabled = value == TRUE
            }
        }
        backgroundScope.launch {
            dataStoreManager.endlessQueue.collectLatest { value ->
                endlessQueueEnabled = value == TRUE
            }
        }
        if (saveStateOfPlaybackEnabled) {
            Logger.d(TAG, "SaveStateOfPlayback TRUE")
            val shuffleKey = runBlocking { dataStoreManager.shuffleKey.first() }
            val repeatKey = runBlocking { dataStoreManager.repeatKey.first() }
            Logger.d(TAG, "Shuffle: $shuffleKey")
            Logger.d(TAG, "Repeat: $repeatKey")
            val restoredShuffle = shuffleKey == TRUE
            val restoredRepeatMode =
                when (repeatKey) {
                    DataStoreManager.REPEAT_ONE -> PlayerConstants.REPEAT_MODE_ONE
                    DataStoreManager.REPEAT_ALL -> PlayerConstants.REPEAT_MODE_ALL
                    else -> PlayerConstants.REPEAT_MODE_OFF
                }
            player.shuffleModeEnabled = restoredShuffle
            player.repeatMode = restoredRepeatMode
            // Ensure controlState is in sync after restore, regardless of listener callbacks
            _controlState.update {
                it.copy(
                    isShuffle = restoredShuffle,
                    repeatState =
                        when (restoredRepeatMode) {
                            PlayerConstants.REPEAT_MODE_ONE -> RepeatState.One
                            PlayerConstants.REPEAT_MODE_ALL -> RepeatState.All
                            else -> RepeatState.None
                        },
                )
            }
        }
        player.volume = runBlocking { dataStoreManager.playerVolume.first() }
        mayBeRestoreQueue()
        nypc?.setListener(
            object : NowPlayingListener {
                override fun onPlayPause() {
                    coroutineScope.launch {
                        onPlayerEvent(PlayerEvent.PlayPause)
                    }
                }

                override fun onNext() {
                    coroutineScope.launch {
                        onPlayerEvent(PlayerEvent.Next)
                    }
                }

                override fun onPrevious() {
                    coroutineScope.launch {
                        onPlayerEvent(PlayerEvent.Previous)
                    }
                }

                override fun onStop() {
                    coroutineScope.launch {
                        onPlayerEvent(PlayerEvent.Stop)
                    }
                }
            },
        )
        // Initialize macOS media integration
        initializeMacOSMediaIntegration()
        coroutineScope.launch {
            val controlStateJob =
                launch {
                    controlState
                        .map { Triple(it.isLiked, it.repeatState, it.isShuffle) }
                        .distinctUntilChanged()
                        .collectLatest {
                            updateNotification()
                        }
                }
            val sponsorBlockCategoriesJob =
                launch {
                    combine(
                        SponsorBlockType.toList().map { type ->
                            dataStoreManager.getString(type.value).map { if (it == TRUE) type.value else null }
                        },
                    ) { ticked -> ticked.filterNotNull().toSet() }
                        .combine(dataStoreManager.sponsorBlockEnabled) { ticked, enabled -> ticked.takeIf { enabled == TRUE } }
                        .collect { sponsorBlockCategories.value = it }
                }
            val skipSegmentsJob =
                launch {
                    simpleMediaState
                        .filter { it is SimpleMediaState.Progress }
                        .collect { state ->
                            val categories = sponsorBlockCategories.value
                            val segments = skipSegments.value
                            if (categories == null || segments.isNullOrEmpty()) return@collect
                            val duration = player.duration
                            if (duration <= 0L) return@collect
                            val current = ((state as SimpleMediaState.Progress).progress.toFloat() / duration) * 100f
                            for (skip in segments) {
                                if (categories.contains(skip.category)) {
                                    if (skip.segment.size < 2 || skip.videoDuration <= 0.0) {
                                        continue
                                    }
                                    if (skip.segment[1] - skip.segment[0] < SPONSOR_BLOCK_MIN_SEGMENT_SECONDS) {
                                        continue
                                    }
                                    val firstPart = ((skip.segment[0] / skip.videoDuration) * 100).toFloat()
                                    val secondPart =
                                        ((skip.segment[1] / skip.videoDuration) * 100).toFloat()
                                    if (current in firstPart..secondPart) {
                                        Logger.w(TAG, "Seek to $secondPart")
                                        Logger.d(TAG, "Seek to Cr: $current, First: $firstPart, Second: $secondPart")
                                        skipSegment(
                                            ((secondPart * duration).toLong() / 100 + SPONSOR_BLOCK_SKIP_MARGIN_MS)
                                                .coerceIn(0L, duration),
                                        )
                                        showToast(ToastType.SponsorBlockSkip(skip.category))
                                    }
                                }
                            }
                        }
                }
            val playbackJob =
                launch {
                    format.collectLatest { formatTemp ->
                        if (dataStoreManager.sendBackToGoogle.first() == TRUE) {
                            if (formatTemp != null && !formatTemp.expiredTime.isBefore(now())) {
                                println("format in viewModel: $formatTemp")
                                Logger.d(TAG, "Collect format ${formatTemp.videoId}")
                                Logger.w(TAG, "Format expire at ${formatTemp.expiredTime}")
                                Logger.i(TAG, "AtrUrl ${formatTemp.playbackTrackingAtrUrl}")
                                initPlayback(
                                    formatTemp.playbackTrackingVideostatsPlaybackUrl,
                                    formatTemp.playbackTrackingAtrUrl,
                                    formatTemp.playbackTrackingVideostatsWatchtimeUrl,
                                    formatTemp.cpn,
                                )
                            }
                        }
                    }
                }
            val playbackSpeedPitchJob =
                launch {
                    combine(dataStoreManager.playbackSpeed, dataStoreManager.pitch) { speed, pitch ->
                        Pair(speed, pitch)
                    }.distinctUntilChanged().collectLatest { pair ->
                        Logger.d(TAG, "Playback speed: ${pair.first}, Pitch: ${pair.second}")
                        player.playbackParameters =
                            GenericPlaybackParameters(
                                pair.first,
                                2f.pow(pair.second.toFloat() / 12),
                            )
                        Logger.d(TAG, "Playback current speed: ${player.playbackParameters.speed}, Pitch: ${player.playbackParameters.pitch}")
                        // A speed change shifts the RPC start/end timestamps (Discord renders the bar
                        // from timestamps client-side), so refresh presence while actively playing.
                        if (player.isPlaying) {
                            nowPlayingState.value.songEntity?.let { updateDiscordRpc(it) }
                        }
                    }
                }
            val discordRPCEnabledJob =
                launch {
                    // Run Rich Presence only when enabled AND logged in; a client built with a blank
                    // token loops reconnect forever (issue #2157). Combining both flows also tears
                    // the RPC down as soon as the user logs out.
                    combine(
                        dataStoreManager.richPresenceEnabled,
                        discordRepository.loggedIn,
                    ) { enabled, loggedIn ->
                        enabled == TRUE && loggedIn
                    }.distinctUntilChanged()
                        .collectLatest { shouldRun ->
                            if (shouldRun) {
                                // Both branches below are independently idempotent: a toggle
                                // on→off→on race must not skip (re)creating whichever of
                                // discordRPC/rpcSenderJob dropped out (#Fix 6).
                                if (discordRPC == null) {
                                    discordRPC = createRichPresenceClient(discordRepository)
                                }
                                if (rpcSenderJob?.isActive != true) {
                                    // One sender for the whole RPC lifetime: collectLatest cancels an
                                    // in-flight send (socket spin-wait or artwork HTTP) the moment a
                                    // newer snapshot arrives, giving both ordering and latest-wins.
                                    rpcSenderJob =
                                        coroutineScope.launch(Dispatchers.IO) {
                                            var lastHandledSeq = 0L
                                            rpcSnapshotFlow.filterNotNull().collectLatest { snap ->
                                                if (snap.seq < lastHandledSeq) return@collectLatest
                                                lastHandledSeq = snap.seq
                                                // Drop it if playback stopped meanwhile — e.g. a
                                                // seek's updateDiscordRpc() suspends at
                                                // playbackSpeed.first() and its snapshot lands here
                                                // after onIsPlayingChanged(false) already closed the
                                                // RPC (Fix 1). controlState.value is a safe field
                                                // read from Dispatchers.IO, unlike player.isPlaying.
                                                if (!controlState.value.isPlaying) return@collectLatest
                                                discordRPC
                                                    ?.updateSong(snap.progressMs, snap.durationMs, snap.speed, snap.song)
                                                    ?.onFailure {
                                                        if (it !is CancellationException) {
                                                            Logger.e(
                                                                TAG,
                                                                "Discord RPC update failed: ${it.message}",
                                                            )
                                                        }
                                                    }
                                            }
                                        }
                                    nowPlayingState.value.songEntity?.let { song ->
                                        updateDiscordRpc(song)
                                    }
                                }
                            } else {
                                // NonCancellable: this cleanup must run to completion even if a newer
                                // upstream emission cancels this collectLatest action mid-flight,
                                // otherwise the next `shouldRun` pass could see a half-torn-down state
                                // (Fix 6).
                                withContext(NonCancellable) {
                                    rpcSenderJob?.cancel()
                                    rpcSenderJob = null
                                    if (discordRPC?.isRpcRunning() == true) {
                                        discordRPC?.closeRPC()
                                    }
                                    discordRPC = null
                                    // Drop any retained snapshot so a relaunched sender (fresh
                                    // lastHandledSeq = 0) can't replay a stale update to the freshly
                                    // created socket on an off→on toggle (Fix B). rpcEventSeq itself is
                                    // NOT reset — it must stay monotonic across toggles.
                                    rpcSnapshotFlow.value = null
                                }
                            }
                        }
                }
            controlStateJob.join()
            sponsorBlockCategoriesJob.join()
            skipSegmentsJob.join()
            playbackJob.join()
            playbackSpeedPitchJob.join()
            discordRPCEnabledJob.join()
        }
    }

    private fun getDataOfNowPlayingState(mediaItem: GenericMediaItem) {
        val videoId =
            if (mediaItem.isVideo()) {
                mediaItem.mediaId.removePrefix(MERGING_DATA_TYPE.VIDEO)
            } else {
                mediaItem.mediaId
            }
        val track =
            queueData.value.data.listTracks
                ?.find { it.videoId == videoId }
        _nowPlayingState.update {
            it.copy(
                mediaItem = mediaItem,
                track = track,
            )
        }
        _format.value = null
        _skipSegments.value = null
        getDataOfNowPlayingTrackStateJob?.cancel()
        getDataOfNowPlayingTrackStateJob =
            coroutineScope.launch {
                Logger.w(TAG, "getDataOfNowPlayingState: $videoId")
                songRepository.getSongById(videoId).cancellable().singleOrNull().let { songEntity ->
                    // Both branches resolve to an entity that already carries the up-scaled
                    // thumbnail, so the now-playing state, Discord RPC and the OS media panels
                    // get the high-res URL immediately instead of waiting for the DB flow to
                    // re-emit. The regex matches any "=w<n>" / "-h<n>" size segment, not just
                    // w120, so 60/226/etc. are up-scaled too (parity with Android).
                    val song: SongEntity =
                        if (songEntity != null) {
                            _controlState.update { it.copy(isLiked = songEntity.liked) }
                            val thumbUrl =
                                Regex("=w\\d+-h\\d+").replace(
                                    track?.thumbnails?.lastOrNull()?.url
                                        ?: songEntity.thumbnails
                                        ?: "http://i.ytimg.com/vi/${songEntity.videoId}/maxresdefault.jpg",
                                    "=w544-h544",
                                )
                            if (songEntity.thumbnails != thumbUrl) {
                                songRepository.updateThumbnailsSongEntity(thumbUrl, songEntity.videoId).singleOrNull()?.let {
                                    Logger.d(TAG, "getDataOfNowPlayingState: Updated thumbs $it")
                                }
                            }
                            // Rows written before the parsers carried YouTube's real MUSIC_VIDEO_TYPE_*
                            // hold an invented label ("Song", "video", a view count). They are corrected
                            // here as the user plays them rather than by a migration. normalize() drops
                            // anything that is not a real type, so an unknown never overwrites a known one.
                            MusicVideoType.normalize(track?.videoType)?.let { freshVideoType ->
                                if (songEntity.videoType != freshVideoType) {
                                    songRepository.updateVideoTypeSongEntity(freshVideoType, songEntity.videoId).singleOrNull()?.let {
                                        Logger.d(TAG, "getDataOfNowPlayingState: Updated videoType $it")
                                    }
                                }
                            }
                            songRepository.updateSongInLibrary(now(), songEntity.videoId).singleOrNull().let {
                                Logger.d(TAG, "getDataOfNowPlayingState: $it")
                            }
                            songRepository.updateListenCount(songEntity.videoId)
                            songEntity.copy(thumbnails = thumbUrl)
                        } else {
                            _controlState.update { it.copy(isLiked = false) }
                            val thumbUrl =
                                Regex("=w\\d+-h\\d+").replace(
                                    track?.thumbnails?.lastOrNull()?.url
                                        ?: mediaItem.metadata.artworkUri
                                        ?: "http://i.ytimg.com/vi/$videoId/maxresdefault.jpg",
                                    "=w544-h544",
                                )
                            val newSong =
                                (track?.toSongEntity() ?: mediaItem.toSongEntity()).copy(
                                    thumbnails = thumbUrl,
                                )
                            songRepository
                                .insertSong(newSong)
                                .singleOrNull()
                                ?.let {
                                    Logger.d(TAG, "getDataOfNowPlayingState: $it")
                                }
                            newSong
                        }
                    _nowPlayingState.update {
                        it.copy(
                            songEntity = song,
                        )
                    }
                    updateDiscordRpc(song)
                    // Launched separately: "now playing" is a network round trip, and this job
                    // still has the rest of the track state to publish.
                    coroutineScope.launch {
                        runCatching { lastfmScrobbler.onTrackStarted(song) }
                    }
                    nypcNowPlayingJob?.cancel()
                    nypcNowPlayingJob =
                        backgroundScope.launch {
                            runCatching {
                                nypc?.setNowPlaying(
                                    song.title,
                                    song.artistName?.joinToString(", ") ?: "",
                                    song.albumName ?: "",
                                    song.thumbnails,
                                )
                            }.onFailure { e ->
                                if (e !is CancellationException) {
                                    Logger.w(TAG, "nypc.setNowPlaying failed: ${e.message}")
                                }
                            }
                        }
                    updateMacOSNowPlayingInfo(song)
                }
                songEntityJob?.cancel()
                songEntityJob =
                    coroutineScope.launch {
                        songRepository.getSongAsFlow(videoId).cancellable().filterNotNull().collectLatest { songEntity ->
                            if (dataStoreManager.explicitContentEnabled.first() == FALSE && songEntity.isExplicit) {
                                showToast(ToastType.ExplicitContent)
                                if (player.hasNextMediaItem()) {
                                    player.seekToNext()
                                } else if (player.hasPreviousMediaItem()) {
                                    player.seekToPrevious()
                                } else {
                                    player.stop()
                                }
                                return@collectLatest
                            }
                            _nowPlayingState.update {
                                it.copy(
                                    songEntity = songEntity,
                                )
                            }
                            _controlState.update {
                                it.copy(
                                    isLiked = songEntity.liked,
                                )
                            }
                        }
                    }
                if (dataStoreManager.sponsorBlockEnabled.first() == TRUE) {
                    getSkipSegments(videoId)
                }
                if (dataStoreManager.sendBackToGoogle.first() == TRUE) {
                    getFormat(videoId)
                }
            }
    }

    private fun getSkipSegments(videoId: String) {
        _skipSegments.value = null
        getSkipSegmentsJob?.cancel()
        getSkipSegmentsJob =
            coroutineScope.launch {
                streamRepository.getSkipSegments(videoId).collect { response ->
                    when (response) {
                        is Resource.Success -> {
                            _skipSegments.value = response.data
                        }

                        is Resource.Error -> {
                            Logger.e(TAG, "getSkipSegments: ${response.message}")
                            _skipSegments.value = null
                        }
                    }
                }
            }
    }

    private fun getFormat(mediaId: String?) {
        getFormatJob?.cancel()
        getFormatJob =
            coroutineScope.launch {
                if (mediaId != null) {
                    streamRepository.getFormatFlow(mediaId).cancellable().collectLatest { f ->
                        Logger.d(TAG, "Get format for $mediaId: itag ${f?.itag}, expires ${f?.expiredTime}")
                        if (f != null) {
                            _format.emit(f)
                        } else {
                            _format.emit(null)
                        }
                    }
                }
            }
    }

    private fun initPlayback(
        playback: String?,
        atr: String?,
        watchTime: String?,
        cpn: String?,
    ) {
        initPlaybackJob?.cancel()
        jobWatchtime?.cancel()
        initPlaybackJob =
            coroutineScope.launch {
                if (playback != null && atr != null && watchTime != null && cpn != null) {
                    synchronized(watchTimeLock) {
                        watchTimeList = arrayListOf()
                    }
                    streamRepository
                        .initPlayback(playback, atr, watchTime, cpn, queueData.value.data.playlistId)
                        .collect {
                            if (it.first == 204) {
                                Logger.d("Check initPlayback", "Success")
                                synchronized(watchTimeLock) {
                                    watchTimeList.add(0f)
                                    watchTimeList.add(5.54f)
                                    watchTimeList.add(it.second)
                                }
                                updateWatchTime()
                            }
                        }
                }
            }
    }

    private fun updateWatchTime() {
        jobWatchtime?.cancel()
        jobWatchtime =
            coroutineScope.launch {
                simpleMediaState.collect { state ->
                    if (state is SimpleMediaState.Progress) {
                        val value = state.progress
                        if (value > 0) {
                            val second = (value / 1000).toFloat()
                            val lastMark = synchronized(watchTimeLock) { watchTimeList.lastOrNull() }
                            if (lastMark != null && second in lastMark..lastMark + 1.2f) {
                                val watchTimeUrl =
                                    _format.value?.playbackTrackingVideostatsWatchtimeUrl
                                val cpn = _format.value?.cpn
                                if (second + 20.23f < (player.duration / 1000).toFloat()) {
                                    val snapshot =
                                        synchronized(watchTimeLock) {
                                            watchTimeList.add(second + 20.23f)
                                            ArrayList(watchTimeList)
                                        }
                                    if (watchTimeUrl != null && cpn != null) {
                                        streamRepository
                                            .updateWatchTime(
                                                watchTimeUrl,
                                                snapshot,
                                                cpn,
                                                queueData.value.data.playlistId,
                                            ).collect { response ->
                                                if (response == 204) {
                                                    Logger.d("Check updateWatchTime", "Success")
                                                }
                                            }
                                    }
                                    Logger.w("Check updateWatchTime", snapshot.toString())
                                } else {
                                    synchronized(watchTimeLock) {
                                        watchTimeList.clear()
                                    }
                                    if (watchTimeUrl != null && cpn != null) {
                                        streamRepository
                                            .updateWatchTimeFull(
                                                watchTimeUrl,
                                                cpn,
                                                queueData.value.data.playlistId,
                                            ).collect { response ->
                                                if (response == 204) {
                                                    Logger.d("Check updateWatchTimeFull", "Success")
                                                }
                                            }
                                    }
                                    Logger.w("Check updateWatchTime", "[]")
                                }
                            }
                        }
                    }
                }
            }
    }

    private fun updateNypcButtons(
        isPlaying: Boolean,
        canGoNext: Boolean,
        canGoPrevious: Boolean,
    ) {
        if (nypc == null) return
        nypcButtonsJob?.cancel()
        nypcButtonsJob =
            backgroundScope.launch {
                runCatching {
                    nypc.setButtonEnabled(
                        isPlaying = isPlaying,
                        canGoNext = canGoNext,
                        canGoPrevious = canGoPrevious,
                    )
                }.onFailure { e ->
                    if (e !is CancellationException) {
                        Logger.w(TAG, "nypc.setButtonEnabled failed: ${e.message}")
                    }
                }
            }
    }

    private fun updateNypcDuration(durationMs: Long) {
        if (nypc == null || durationMs <= 0L) return
        nypcDurationJob?.cancel()
        nypcDurationJob =
            backgroundScope.launch {
                runCatching {
                    nypc.setDuration(durationMs)
                }.onFailure { e ->
                    if (e !is CancellationException) {
                        Logger.w(TAG, "nypc.setDuration failed: ${e.message}")
                    }
                }
            }
    }

    private fun updateNextPreviousTrackAvailability() {
        val nextAvailable = player.hasNextMediaItem()
        val prevAvailable =
            (player.hasPreviousMediaItem() || currentOrderIndex() == 0) &&
                !(
                    player.repeatMode == PlayerConstants.REPEAT_MODE_ALL &&
                        currentOrderIndex() == 0 &&
                        queueData.value.data.playlistId?.isEndlessQueueId() == true
                )
        var snapshot: ControlState? = null
        _controlState.update { state ->
            state
                .copy(
                    isNextAvailable = nextAvailable,
                    // On the first track of the queue Previous restarts it, so the button stays usable there,
                    // except under Repeat All in a radio or a mix, where it would wrap round to the end of a
                    // queue that keeps loading more.
                    isPreviousAvailable = prevAvailable,
                ).also { snapshot = it }
        }
        snapshot?.let {
            updateNypcButtons(
                isPlaying = it.isPlaying,
                canGoNext = it.isNextAvailable,
                canGoPrevious = it.isPreviousAvailable,
            )
        }
        updateMacOSCommandsEnabled()
    }

    private fun addMediaItemNotSet(
        mediaItem: GenericMediaItem,
        index: Int? = null,
        notifyAvailability: Boolean = true,
    ) {
        com.maxrave.domain.data.player.TrackMetadataRegistry.putFromMediaItem(mediaItem)
        index?.let {
            player.addMediaItem(it, mediaItem)
        } ?: player.addMediaItem(mediaItem)
        if (notifyAvailability) {
            updateNextPreviousTrackAvailability()
        }
    }

    private fun moveMediaItem(
        fromIndex: Int,
        newIndex: Int,
    ) {
        player.moveMediaItem(fromIndex, newIndex)
        _currentSongIndex.value = player.currentMediaItemIndex
    }

    private fun skipSegment(position: Long) {
        resetPositionSmoothing()
        if (position in 0..player.duration) {
            player.seekTo(position)
        } else if (position > player.duration) {
            player.seekToNext()
        }
        // SponsorBlock skip moves the position without going through onPlayerEvent; refresh presence
        // so Discord's client-side rendered progress bar reflects the new timestamps.
        if (controlState.value.isPlaying) {
            nowPlayingState.value.songEntity?.let { updateDiscordRpc(it) }
        }
    }

    private fun updateNotification() {
        val state = _controlState.value
        onUpdateNotification.invoke(
            listOf(
                GenericCommandButton.Like(state.isLiked),
                GenericCommandButton.Repeat(repeatState = state.repeatState),
                GenericCommandButton.Radio,
                GenericCommandButton.Shuffle(isShuffled = state.isShuffle),
            ),
        )
    }

    // Region: Override functions
    override fun startProgressUpdate() {
        // Cancel any previous loop first: both onIsPlayingChanged(true) and PlayerEvent.PlayPause
        // land here, and VLC re-emits isPlaying=true on rebuffer/next-track, so a leaked loop
        // would otherwise multiply the UI updates and the periodic position writes (#2152).
        progressJob?.cancel()
        progressJob =
            coroutineScope.launch {
                // Persist the playback position to DataStore on this interval so a hard quit
                // or crash while playing still restores the correct position instead of
                // restarting the track from the beginning (#2152, parity with Android). The
                // position is otherwise only saved on pause / track change / release, which
                // misses uninterrupted playback.
                val positionPersistIntervalMs = 5_000L
                // 50 ms, which is only safe BECAUSE the published position is smoothed below.
                //
                // _simpleMediaState is a StateFlow of a data class, so a tick carrying the same
                // value as the previous one is swallowed and the UI gets nothing that round. While
                // this loop published mpv's raw number — a staircase changing three or four times a
                // second — most ticks were duplicates, and which ones survived depended on where
                // the tick happened to land: the clock visibly sped up and slowed down, and ticking
                // faster made it worse. The smoothed value is derived from the wall clock, so it
                // differs on every tick and nothing is swallowed. Rate is now free to choose, and
                // twice as many even steps reads better than half as many.
                var sinceLastPositionSaveMs = 0L
                while (true) {
                    val activeTickMs =
                        com.maxrave.domain.mediaservice.handler.PlaybackTimelinePrecision.currentTickIntervalMs()
                    val intervalMs = if (AppOnScreen.onScreen.value) activeTickMs else OFF_SCREEN_TICK_MS
                    delay(intervalMs.milliseconds)
                    val rawPos = player.currentPosition
                    lastRawPositionMs = rawPos.coerceAtLeast(0L)
                    if (rawPos >= 1_000L && player.duration > 0L && consecutiveErrorSkips.get() != 0) {
                        consecutiveErrorSkips.set(0)
                        lastErrorMediaId = null
                    }
                    val uiState = _simpleMediaState.value
                    val keepBufferingUi =
                        rawPos <= 0L && (uiState is SimpleMediaState.Loading || uiState is SimpleMediaState.Buffering)
                    if (!keepBufferingUi) {
                        _simpleMediaState.value = SimpleMediaState.Progress(smoothedPosition(rawPos))
                    }
                    updateMacOSElapsedTime()
                    sinceLastPositionSaveMs += intervalMs
                    if (sinceLastPositionSaveMs >= positionPersistIntervalMs) {
                        sinceLastPositionSaveMs = 0
                        mayBeSaveRecentPosition()
                        // Riding the existing 5s tick instead of adding one: the scrobble point is
                        // half the track or four minutes, so five seconds of granularity is plenty.
                        lastfmScrobbler.onProgress(rawPos)
                    }
                }
            }
    }

    override fun startBufferedUpdate() {
        // Same reason as startProgressUpdate: this is reached once per track load and once per
        // stall, and stopBufferedUpdate only ever cancels the newest job — so without this every
        // earlier loop survives and keeps pushing Loading every 500 ms, forever. After a handful of
        // tracks those leaked loops drown out the progress updates that clear the loading flag.
        bufferedJob?.cancel()
        bufferedJob =
            coroutineScope.launch {
                while (true) {
                    delay(500)
                    // Tracks whose catalog metadata carries no duration would otherwise stay at
                    // 0:00 forever on desktop; VLC only knows the real length once the media is
                    // parsed, so backfill it here (parity with Android).
                    val current = nowPlayingState.value.songEntity
                    if (current?.durationSeconds == 0 && player.duration > 0L) {
                        _nowPlayingState.update {
                            it.copy(
                                songEntity =
                                    current.copy(
                                        durationSeconds = (player.duration / 1000).toInt(),
                                    ),
                            )
                        }
                    }
                    if (player.bufferedPosition > player.currentPosition) {
                        _simpleMediaState.value = SimpleMediaState.Ready(player.duration)
                        break
                    }
                    _simpleMediaState.value =
                        SimpleMediaState.Loading(player.bufferedPercentage, player.duration)
                }
            }
    }

    override fun stopProgressUpdate() {
        progressJob?.cancel()
        Logger.w(TAG, "stopProgressUpdate: ${progressJob?.isActive}")
    }

    override fun stopBufferedUpdate() {
        bufferedJob?.cancel()
        // Deliberately emits nothing. This runs when buffering *ends*, so publishing Loading here
        // said the opposite of what happened — and because it is the last write of
        // onIsLoadingChanged(false), it was the value the UI actually settled on.
    }

    override suspend fun onPlayerEvent(playerEvent: PlayerEvent) {
        when (playerEvent) {
            is PlayerEvent.UpdateVolume -> {
                Logger.w(TAG, "onPlayerEvent: UpdateVolume ${playerEvent.newVolume}")
                player.volume = playerEvent.newVolume
            }

            PlayerEvent.Backward -> {
                resetPositionSmoothing()
                player.seekBack()
                // A seek moves the position and Discord renders the progress bar client-side from the
                // start/end timestamps (no periodic push), so refresh presence while playing.
                if (player.isPlaying) {
                    nowPlayingState.value.songEntity?.let { updateDiscordRpc(it) }
                }
            }

            PlayerEvent.Forward -> {
                resetPositionSmoothing()
                player.seekForward()
                if (player.isPlaying) {
                    nowPlayingState.value.songEntity?.let { updateDiscordRpc(it) }
                }
            }

            PlayerEvent.PlayPause -> {
                errorAutoSkipJob?.cancel()
                if (player.isPlaying || (player.playWhenReady && player.playbackState == PlayerConstants.STATE_BUFFERING)) {
                    stopProgressUpdate()
                    player.pause()
                } else if (player.mediaItemCount == 0) {
                    restoreQueueAndPlay()
                } else {
                    consecutiveErrorSkips.set(0)
                    lastErrorMediaId = null
                    player.play()
                }
            }

            PlayerEvent.Next -> {
                errorAutoSkipJob?.cancel()
                consecutiveErrorSkips.set(0)
                lastErrorMediaId = null
                resetCrossfade()
                player.playWhenReady = true
                player.seekToNext()
            }

            PlayerEvent.Previous -> {
                errorAutoSkipJob?.cancel()
                consecutiveErrorSkips.set(0)
                lastErrorMediaId = null
                resetCrossfade()
                player.playWhenReady = true
                player.seekToPrevious()
            }

            PlayerEvent.SkipToPrevious -> {
                errorAutoSkipJob?.cancel()
                consecutiveErrorSkips.set(0)
                lastErrorMediaId = null
                resetCrossfade()
                player.playWhenReady = true
                player.seekToPreviousMediaItem()
            }

            PlayerEvent.Stop -> {
                errorAutoSkipJob?.cancel()
                consecutiveErrorSkips.set(0)
                lastErrorMediaId = null
                stopProgressUpdate()
                stopBufferedUpdate()
                player.stop()
                _nowPlayingState.value = NowPlayingTrackState.initial()
                clearMacOSNowPlayingInfo()
                updateNypcButtons(isPlaying = false, canGoNext = false, canGoPrevious = false)
            }

            is PlayerEvent.UpdateProgress -> {
                val duration = player.duration
                if (duration > 0L && playerEvent.newProgress.isFinite()) {
                    resetPositionSmoothing()
                    val targetMs =
                        ((duration.toDouble() * playerEvent.newProgress.coerceIn(0f, 100f)) / 100.0)
                            .toLong()
                            .coerceIn(0L, duration)
                    player.seekTo(targetMs)
                    if (player.isPlaying) {
                        nowPlayingState.value.songEntity?.let { updateDiscordRpc(it) }
                    }
                }
            }

            PlayerEvent.Shuffle -> {
                setShuffle(!player.shuffleModeEnabled)
            }

            PlayerEvent.Repeat -> {
                when (player.repeatMode) {
                    PlayerConstants.REPEAT_MODE_OFF -> {
                        player.repeatMode = PlayerConstants.REPEAT_MODE_ALL
                        _controlState.update { it.copy(repeatState = RepeatState.All) }
                    }

                    PlayerConstants.REPEAT_MODE_ONE -> {
                        player.repeatMode = PlayerConstants.REPEAT_MODE_OFF
                        _controlState.update { it.copy(repeatState = RepeatState.None) }
                    }

                    PlayerConstants.REPEAT_MODE_ALL -> {
                        player.repeatMode = PlayerConstants.REPEAT_MODE_ONE
                        _controlState.update { it.copy(repeatState = RepeatState.One) }
                    }

                    else -> {
                        when (controlState.first().repeatState) {
                            RepeatState.None -> {
                                player.repeatMode = PlayerConstants.REPEAT_MODE_ALL
                                _controlState.update { it.copy(repeatState = RepeatState.All) }
                            }

                            RepeatState.One -> {
                                player.repeatMode = PlayerConstants.REPEAT_MODE_OFF
                                _controlState.update { it.copy(repeatState = RepeatState.None) }
                            }

                            RepeatState.All -> {
                                player.repeatMode = PlayerConstants.REPEAT_MODE_ONE
                                _controlState.update { it.copy(repeatState = RepeatState.One) }
                            }
                        }
                    }
                }
                mayBeSavePlaybackState()
            }

            PlayerEvent.ToggleLike -> {
                toggleLike()
            }
        }
    }

    override fun setShuffle(enabled: Boolean) {
        if (player.shuffleModeEnabled != enabled) {
            player.shuffleModeEnabled = enabled
        }
        if (_controlState.value.isShuffle != enabled) {
            _controlState.update { it.copy(isShuffle = enabled) }
        }
        backgroundScope.launch {
            if (dataStoreManager.saveStateOfPlayback.first() == TRUE) {
                dataStoreManager.recoverShuffleAndRepeatKey(enabled, player.repeatMode)
            }
        }
    }

    override fun toggleRadio() {
        loadMediaItemGeneration.incrementAndGet()
        cancelQueueLoadingJobs(cancelToggleRadio = true)
        toggleRadioJob =
            coroutineScope.launch {
                val currentSong = nowPlayingState.value.songEntity ?: return@launch
                Logger.d(TAG, "toggleRadio: ${currentSong.title}")
                songRepository
                    .getRadioFromEndpoint(
                        YouTubeWatchEndpoint(
                            videoId = currentSong.videoId,
                            playlistId = "RDAMVM${currentSong.videoId}",
                        ),
                    ).collectLatest { res ->
                        val data = res.data
                        when (res) {
                            is Resource.Success if (data != null && data.first.isNotEmpty()) -> {
                                setQueueData(
                                    QueueData.Data(
                                        listTracks = data.first,
                                        firstPlayedTrack = data.first.first(),
                                        playlistId = "RDAMVM${currentSong.videoId}",
                                        playlistName = "\"${currentSong.title}\" Radio",
                                        playlistType = PlaylistType.RADIO,
                                        continuation = data.second,
                                    ),
                                )
                                clearMediaItemsInternal(cancelToggleRadio = false)
                                currentSong.durationSeconds.let {
                                    songRepository.updateDurationSeconds(it, currentSong.videoId)
                                }
                                addMediaItem(currentSong.toGenericMediaItem(), playWhenReady = true)
                                loadPlaylistOrAlbum(0)
                            }

                            else -> {
                                Logger.e(TAG, "toggleRadio: ${res.message}")
                            }
                        }
                    }
            }
    }

    override fun toggleLike() {
        Logger.w(TAG, "toggleLike: ${nowPlayingState.value.mediaItem.mediaId}")
        toggleLikeJob?.cancel()
        toggleLikeJob =
            coroutineScope.launch {
                var id = (player.currentMediaItem?.mediaId ?: "")
                if (id.contains("Video")) {
                    id = id.removePrefix("Video")
                }
                songRepository.updateLikeStatus(
                    id,
                    if (!(controlState.first().isLiked)) 1 else 0,
                )
                // removed artificial 200ms catalog delay
            }
    }

    override fun like(liked: Boolean) {
        _controlState.update { it.copy(isLiked = liked) }
    }

    override fun resetSongAndQueue() {
        errorAutoSkipJob?.cancel()
        consecutiveErrorSkips.set(0)
        lastErrorMediaId = null
        loadMediaItemGeneration.incrementAndGet()
        cancelQueueLoadingJobs()
        player.clearMediaItems()
        _queueData.value = QueueData()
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
        sleepTimerJob =
            coroutineScope.launch(mainDispatcher) {
                var stoppedPlayback = false
                try {
                    if (minutes == Int.MAX_VALUE) {
                        // "End of current song" mode: use sentinel -1 to indicate this special state
                        _sleepTimerState.update {
                            it.copy(isDone = false, timeRemaining = -1, songsRemaining = 1)
                        }
                        // Poll until player duration is available (may be -1 initially)
                        var duration = player.duration
                        while (duration <= 0L) {
                            delay(500)
                            duration = player.duration
                        }
                        val remaining = (duration - player.currentPosition).coerceAtLeast(0L)
                        val fadeMs = sleepFadeDurationMs.coerceAtMost(remaining)
                        val tailMs = sleepFadeTailMs.coerceAtMost(remaining - fadeMs)
                        delay(remaining - fadeMs - tailMs)
                        fadeOutForSleep(fadeMs)
                        delay(tailMs)
                        player.pause()
                        stoppedPlayback = true
                        sleepSongsRemaining = 0
                        _sleepTimerState.update {
                            it.copy(isDone = true, timeRemaining = 0, songsRemaining = 0)
                        }
                    } else {
                        _sleepTimerState.update {
                            it.copy(isDone = false, timeRemaining = minutes, songsRemaining = 0)
                        }
                        var count = minutes
                        while (count > 0) {
                            val isFinalMinute = count == 1
                            delay(
                                if (isFinalMinute) 60 * 1000L - sleepFadeDurationMs - sleepFadeTailMs else 60 * 1000L,
                            )
                            if (isFinalMinute) {
                                fadeOutForSleep(sleepFadeDurationMs)
                                delay(sleepFadeTailMs)
                            }
                            count--
                            _sleepTimerState.update {
                                it.copy(isDone = false, timeRemaining = count, songsRemaining = 0)
                            }
                        }
                        player.pause()
                        stoppedPlayback = true
                        _sleepTimerState.update {
                            it.copy(isDone = true, timeRemaining = 0, songsRemaining = 0)
                        }
                    }
                } finally {
                    if (!stoppedPlayback) player.sleepFadeFactor = 1f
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
        player.sleepFadeFactor = 1f
        sleepSongsRemaining = songCount
        _sleepTimerState.value = SleepTimerState(isDone = false, timeRemaining = -1, songsRemaining = songCount)
    }

    /**
     * Ramps [player]'s sleep-fade attenuation down to silence over [durationMs].
     *
     * Uses the same equal-power (cosine) curve as the crossfade ramp: loudness is perceived
     * logarithmically, so a linear ramp sounds like it drops away early and then lingers near the
     * bottom. Leaves the factor at zero: the caller holds that silence for [sleepFadeTailMs] before
     * pausing, and only restores the factor afterwards.
     */
    private suspend fun fadeOutForSleep(durationMs: Long) {
        if (durationMs <= 0L) return
        // Fewer steps than the nominal 50 for a very short fade, so the ramp cannot outlast the
        // budget it was given: 50 steps at the 1ms floor would take 50ms regardless of duration.
        val steps = sleepFadeSteps.toLong().coerceAtMost(durationMs).toInt()
        val delayPerStep = (durationMs / steps).coerceAtLeast(1L)
        for (step in 1..steps) {
            val progress = step.toFloat() / steps
            player.sleepFadeFactor = cos(progress * PI / 2).toFloat()
            delay(delayPerStep)
        }
    }

    override fun sleepStop() {
        sleepTimerJob?.cancel()
        sleepSongsRemaining = 0
        _sleepTimerState.value = SleepTimerState(false, 0, 0)
    }

    override fun removeMediaItem(position: Int) {
        // A position handed in from the queue screen can be stale: a radio trims its played history
        // off the front while that screen is open. Check it against the queue as it is now, and
        // apply the removal to the current list rather than to a copy taken before.
        if (position !in queueData.value.data.listTracks.indices) return
        // The queue shows the shuffled order while shuffle is on, the player removes by playlist
        // position; the same translation playMediaItemInMediaSource makes when a row is tapped.
        player.removeMediaItem(if (player.shuffleModeEnabled) player.getUnshuffledIndex(position) else position)
        _queueData.update {
            val list = it.data.listTracks.toMutableList()
            if (position !in list.indices) return@update it
            list.removeAt(position)
            it.copy(
                data =
                    it.data.copy(
                        listTracks = list,
                    ),
            )
        }
        _currentSongIndex.value = player.currentMediaItemIndex
    }

    override fun addMediaItem(
        mediaItem: GenericMediaItem,
        playWhenReady: Boolean,
    ) {
        com.maxrave.domain.data.player.TrackMetadataRegistry.putFromMediaItem(mediaItem)
        player.setMediaItem(mediaItem, playWhenReady)
    }

    override fun clearMediaItems() {
        clearMediaItemsInternal(cancelToggleRadio = true)
    }

    private fun clearMediaItemsInternal(
        cancelToggleRadio: Boolean,
        cancelShufflePlaylist: Boolean = true,
        bumpGeneration: Boolean = true,
    ) {
        errorAutoSkipJob?.cancel()
        consecutiveErrorSkips.set(0)
        lastErrorMediaId = null
        if (bumpGeneration) {
            loadMediaItemGeneration.incrementAndGet()
        }
        cancelQueueLoadingJobs(
            cancelToggleRadio = cancelToggleRadio,
            cancelShufflePlaylist = cancelShufflePlaylist,
        )
        _queueData.update {
            it.copy(
                queueState = QueueData.StateSource.STATE_CREATED,
            )
        }
        player.clearMediaItems()
    }

    override fun addMediaItemList(mediaItemList: List<GenericMediaItem>) {
        for (mediaItem in mediaItemList) {
            addMediaItemNotSet(mediaItem, notifyAvailability = false)
        }
        updateNextPreviousTrackAvailability()
    }

    override fun playMediaItemInMediaSource(index: Int) {
        val i = if (player.shuffleModeEnabled) player.getUnshuffledIndex(index) else index
        if (i !in 0 until player.mediaItemCount) return
        errorAutoSkipJob?.cancel()
        consecutiveErrorSkips.set(0)
        lastErrorMediaId = null
        resetCrossfade()
        player.playWhenReady = true
        player.seekTo(i, 0)
    }

    override fun currentSongIndex(): Int = player.currentMediaItemIndex

    override fun currentOrderIndex(): Int =
        if (player.shuffleModeEnabled) {
            queueData.value.data.listTracks.indexOfLast {
                it.videoId == player.currentMediaItem?.mediaId?.removePrefix(MERGING_DATA_TYPE.VIDEO)
            }
        } else {
            currentSongIndex()
        }

    override suspend fun swap(
        from: Int,
        to: Int,
    ) {
        if (from < to) {
            for (i in from until to) {
                moveItemDown(i)
            }
        } else {
            for (i in from downTo to + 1) {
                moveItemUp(i)
            }
        }
    }

    override fun resetCrossfade() {
        _controlState.update {
            it.copy(
                isCrossfading = false,
            )
        }
    }

    override fun setKaraokeEffect(effect: KaraokeEffect) {
        player.setKaraokeEffect(effect.clamped())
    }

    override fun shufflePlaylist(randomTrackIndex: Int) {
        val playlistId = _queueData.value.data.playlistId ?: return
        val firstPlayedTrack = _queueData.value.data.firstPlayedTrack ?: return
        val gen = loadMediaItemGeneration.incrementAndGet()
        cancelQueueLoadingJobs()
        setShuffle(true)
        shufflePlaylistJob =
            coroutineScope.launch {
                if (playlistId.startsWith(LOCAL_PLAYLIST_ID)) {
                    songRepository.insertSong(firstPlayedTrack.toSongEntity()).collect {
                        Logger.w(TAG, "Inserted song: ${firstPlayedTrack.title}")
                    }
                    if (loadMediaItemGeneration.get() != gen) return@launch
                    clearMediaItemsInternal(
                        cancelToggleRadio = true,
                        cancelShufflePlaylist = false,
                        bumpGeneration = false,
                    )
                    firstPlayedTrack.durationSeconds?.let {
                        songRepository.updateDurationSeconds(it, firstPlayedTrack.videoId)
                    }
                    if (loadMediaItemGeneration.get() != gen) return@launch
                    addMediaItem(firstPlayedTrack.toGenericMediaItem(), playWhenReady = true)
                    val longId = playlistId.replace(LOCAL_PLAYLIST_ID, "").toLongOrNull() ?: return@launch
                    val localPlaylist = localPlaylistRepository.getLocalPlaylist(longId).lastOrNull()?.data
                    if (loadMediaItemGeneration.get() != gen) return@launch
                    if (localPlaylist != null) {
                        Logger.w(TAG, "shufflePlaylist: Local playlist track size ${localPlaylist.tracks?.size}")
                        val trackCount = localPlaylist.tracks?.size ?: 0
                        val listPosition =
                            (0 until trackCount).toMutableList().apply {
                                remove(randomTrackIndex)
                            }
                        if (listPosition.isEmpty()) {
                            _queueData.update {
                                it.copy(
                                    queueState = QueueData.StateSource.STATE_INITIALIZED,
                                    data = it.data.copy(continuation = null),
                                )
                            }
                            updateNextPreviousTrackAvailability()
                            return@launch
                        }
                        listPosition.shuffle()
                        _queueData.update {
                            it.copy(
                                // After shuffle prefix is offset and list position
                                data =
                                    it.data.copy(
                                        continuation = "SHUFFLE0_${fromListIntToString(listPosition)}",
                                    ),
                            )
                        }
                        loadMore()
                    } else {
                        _queueData.update {
                            it.copy(
                                queueState = QueueData.StateSource.STATE_INITIALIZED,
                                data = it.data.copy(continuation = null),
                            )
                        }
                        updateNextPreviousTrackAvailability()
                    }
                }
            }
    }

    override fun loadMore() {
        if (queueData.value.queueState == QueueData.StateSource.STATE_INITIALIZING) return
        // Separate local and remote data
        // Local Add Prefix to PlaylistID to differentiate between local and remote
        // Local: LC-PlaylistID
        val playlistId = _queueData.value.data.playlistId ?: return
        Logger.w("Check loadMore", playlistId.toString())
        val continuation = _queueData.value.data.continuation
        Logger.w("Check loadMore", continuation.toString())
        if (continuation != null) {
            if (playlistId.startsWith(LOCAL_PLAYLIST_ID)) {
                loadMoreJob?.cancel()
                loadMoreJob =
                    coroutineScope.launch {
                        try {
                            _queueData.update {
                                it.copy(
                                    queueState = QueueData.StateSource.STATE_INITIALIZING,
                                )
                            }
                            val longId =
                                try {
                                    playlistId.replace(LOCAL_PLAYLIST_ID, "").toLong()
                                } catch (e: NumberFormatException) {
                                    return@launch
                                }
                            Logger.w("Check loadMore", longId.toString())
                            if (continuation.startsWith("SHUFFLE")) {
                        val regex = Regex("(?<=SHUFFLE)\\d+(?=_)")
                        var offset = regex.find(continuation)?.value?.toInt() ?: return@launch
                        val posString = continuation.removePrefix("SHUFFLE${offset}_")
                        val listPosition = fromStringToListInt(posString) ?: return@launch
                        val theLastLoad = 50 * (offset + 1) >= listPosition.size
                        localPlaylistRepository
                            .getPlaylistPairSongByListPosition(
                                longId,
                                listPosition.subList(50 * offset, if (theLastLoad) listPosition.size else 50 * (offset + 1)),
                            ).singleOrNull()
                            ?.let { pair ->
                                Logger.w("Check loadMore response", pair.size.toString())
                                songRepository.getSongsByListVideoId(pair.map { it.songId }).lastOrNull()?.let { songs ->
                                    if (songs.isNotEmpty()) {
                                        val anchorArtist = queueData.value.data.listTracks.lastOrNull()?.artists?.firstOrNull()?.name
                                        val spacedAllowed =
                                            smartArtistSpacedShuffle(
                                                currentBlocklist.filterAllowed(songs.toArrayListTrack()),
                                                anchorArtist = anchorArtist,
                                            ).toCollection(arrayListOf())
                                        if (spacedAllowed.isNotEmpty()) {
                                            loadMoreCatalog(spacedAllowed)
                                        }
                                        offset++
                                        _queueData.update {
                                            it.copy(
                                                data =
                                                    it.data.copy(
                                                        continuation =
                                                            if (!theLastLoad) {
                                                                "SHUFFLE${offset}_$posString"
                                                            } else {
                                                                null
                                                            },
                                                    ),
                                            )
                                        }
                                    }
                                }
                            }
                    } else if (
                        continuation.startsWith(ASC) ||
                        continuation.startsWith(DESC) ||
                        continuation.startsWith(CUSTOM_ORDER) ||
                        continuation.startsWith(TITLE)
                    ) {
                        val filter =
                            if (continuation.startsWith(ASC)) {
                                FilterState.OlderFirst
                            } else if (continuation.startsWith(DESC)) {
                                FilterState.NewerFirst
                            } else if (continuation.startsWith(CUSTOM_ORDER)) {
                                FilterState.CustomOrder
                            } else {
                                FilterState.Title
                            }
                        val converters = Converters()

                        when (filter) {
                            FilterState.NewerFirst, FilterState.OlderFirst -> {
                                val localDateTime =
                                    try {
                                        val timestampString =
                                            if (filter == FilterState.OlderFirst) {
                                                continuation.removePrefix(ASC)
                                            } else {
                                                continuation.removePrefix(DESC)
                                            }
                                        val timestamp = timestampString.toLong()
                                        converters.fromTimestamp(timestamp)
                                            ?: return@launch
                                    } catch (e: Exception) {
                                        Logger.e(TAG, "loadMore: Failed to parse timestamp", e)
                                        return@launch
                                    }
                                localPlaylistRepository
                                    .getPlaylistPairSongByTime(
                                        longId,
                                        filter,
                                        localDateTime,
                                    ).lastOrNull()
                                    ?.let { pair ->
                                        Logger.w("Check loadMore response", pair.size.toString())
                                        val songs =
                                            if (pair.isNotEmpty()) {
                                                songRepository.getSongsByListVideoId(pair.map { it.songId }).lastOrNull().orEmpty()
                                            } else {
                                                emptyList()
                                            }
                                        if (songs.isNotEmpty()) {
                                            loadMoreCatalog(songs.toArrayListTrack())
                                            val nextTs =
                                                pair.lastOrNull()?.inPlaylist?.let { inPlaylist ->
                                                    converters.dateToTimestamp(inPlaylist)
                                                }
                                            _queueData.update {
                                                it.copy(
                                                    data =
                                                        it.data.copy(
                                                            continuation =
                                                                nextTs?.let {
                                                                    (if (filter == FilterState.OlderFirst) ASC else DESC) + it
                                                                },
                                                        ),
                                                )
                                            }
                                        } else {
                                            _queueData.update {
                                                it.copy(
                                                    queueState = QueueData.StateSource.STATE_INITIALIZED,
                                                    data = it.data.copy(continuation = null),
                                                )
                                            }
                                            reorderShuffledQueue(player.getCurrentMediaTimeLine())
                                        }
                                    }
                            }

                            FilterState.Title, FilterState.CustomOrder -> {
                                val offset =
                                    if (filter == FilterState.CustomOrder) {
                                        continuation.removePrefix(CUSTOM_ORDER).toIntOrNull() ?: return@launch
                                    } else {
                                        continuation.removePrefix(TITLE).toIntOrNull() ?: return@launch
                                    }
                                localPlaylistRepository
                                    .getPlaylistPairSongByOffset(
                                        longId,
                                        offset,
                                        filter,
                                    ).lastOrNull()
                                    ?.let { pair ->
                                        Logger.w("Check loadMore response", pair.size.toString())
                                        val songs =
                                            if (pair.isNotEmpty()) {
                                                songRepository.getSongsByListVideoId(pair.map { it.songId }).lastOrNull().orEmpty()
                                            } else {
                                                emptyList()
                                            }
                                        if (songs.isNotEmpty()) {
                                            loadMoreCatalog(songs.toArrayListTrack())
                                            _queueData.update {
                                                it.copy(
                                                    data =
                                                        it.data.copy(
                                                            continuation =
                                                                if (filter == FilterState.CustomOrder) {
                                                                    CUSTOM_ORDER + (offset + 1)
                                                                } else {
                                                                    TITLE + (offset + 1).toString()
                                                                },
                                                        ),
                                                )
                                            }
                                        } else {
                                            _queueData.update {
                                                it.copy(
                                                    queueState = QueueData.StateSource.STATE_INITIALIZED,
                                                    data = it.data.copy(continuation = null),
                                                )
                                            }
                                            reorderShuffledQueue(player.getCurrentMediaTimeLine())
                                        }
                                    }
                            }
                        }
                            }
                        } finally {
                            if (_queueData.value.queueState == QueueData.StateSource.STATE_INITIALIZING) {
                                _queueData.update {
                                    it.copy(queueState = QueueData.StateSource.STATE_INITIALIZED)
                                }
                            }
                        }
                    }
            } else {
                loadMoreJob?.cancel()
                loadMoreJob =
                    coroutineScope.launch {
                        try {
                            _queueData.update {
                                it.copy(
                                    queueState = QueueData.StateSource.STATE_INITIALIZING,
                                )
                            }
                            Logger.w(TAG, "Check loadMore continuation $continuation")
                    songRepository
                        .getContinueTrack(
                            playlistId,
                            continuation,
                            fromPlaylist = !playlistId.isRadioQueueId(),
                        )
                        .lastOrNull()
                        .let { response ->
                            val list = response?.first
                            if (list != null) {
                                val filtered = currentBlocklist.filterAllowed(list).toCollection(arrayListOf())
                                Logger.d(TAG, "Check loadMore response: ${filtered.size}/${list.size} tracks")
                                if (filtered.isNotEmpty()) {
                                    loadMoreCatalog(filtered)
                                }
                                _queueData.update {
                                    it.copy(
                                        data =
                                            it.data.copy(
                                                continuation = response.second,
                                            ),
                                    )
                                }
                            } else {
                                _queueData.update {
                                    it.copy(
                                        data =
                                            it.data.copy(
                                                continuation = null,
                                            ),
                                    )
                                }
                                if (runBlocking { dataStoreManager.endlessQueue.first() } == TRUE) {
                                    Logger.w(TAG, "loadMore: Endless Queue")
                                    val lastTrack =
                                        queueData.value.data.listTracks
                                            .lastOrNull() ?: return@launch
                                    val radioId = "RDAMVM${lastTrack.videoId}"
                                    if (radioId == queueData.value.data.playlistId) {
                                        Logger.w(TAG, "loadMore: Already in radio mode")
                                        return@launch
                                    }
                                    _queueData.update {
                                        it.copy(
                                            data =
                                                it.data.copy(
                                                    playlistId = radioId,
                                                    // Past the list the user picked: a radio from
                                                    // here on, like the other Endless branch below.
                                                    playlistType = PlaylistType.RADIO,
                                                ),
                                            queueState = QueueData.StateSource.STATE_INITIALIZED,
                                        )
                                    }
                                    reorderShuffledQueue(player.getCurrentMediaTimeLine())
                                    Logger.d("Check loadMore", "queueData: ${queueData.value}")
                                    getRelated(lastTrack.videoId)
                                }
                            }
                        }
                        } finally {
                            if (_queueData.value.queueState == QueueData.StateSource.STATE_INITIALIZING) {
                                _queueData.update {
                                    it.copy(queueState = QueueData.StateSource.STATE_INITIALIZED)
                                }
                            }
                        }
                    }
            }
        } else if (runBlocking { dataStoreManager.endlessQueue.first() } == TRUE) {
            Logger.w(TAG, "loadMore: Endless Queue")
            val lastTrack =
                queueData.value.data.listTracks
                    .lastOrNull() ?: return
            _queueData.update {
                it.copy(
                    queueState = QueueData.StateSource.STATE_INITIALIZED,
                    data =
                        it.data.copy(
                            playlistId = "RDAMVM${lastTrack.videoId}",
                            // Past the end of what the user picked, this queue IS a radio: from here
                            // on it is extended by the radio of its last track and grows without end.
                            // Saying so keeps the type honest and lets the history trim apply, while
                            // the album snapshot for the crossfade rule was already taken at load.
                            playlistType = PlaylistType.RADIO,
                        ),
                )
            }
            reorderShuffledQueue(player.getCurrentMediaTimeLine())
            Logger.d("Check loadMore", "queueData: ${queueData.value}")
            getRelated(lastTrack.videoId)
        }
    }

    override fun getRelated(videoId: String) {
        if (queueData.value.queueState == QueueData.StateSource.STATE_INITIALIZING) return
        loadJob?.cancel()
        loadJob = null
        getRelatedJob?.cancel()
        loadMoreJob?.cancel()
        loadMoreJob = null
        getRelatedJob =
            coroutineScope.launch {
                songRepository.getRelatedData(videoId).collect { response ->
                    when (response) {
                        is Resource.Success -> {
                            val existingIds = queueData.value.data.listTracks.mapTo(HashSet()) { it.videoId }
                            existingIds.add(videoId)
                            val filtered = response.data?.first
                                ?.filter { it.videoId !in existingIds && !currentBlocklist.isTrackBlocked(it) }
                                ?.distinctBy { it.videoId }
                                ?.toCollection(arrayListOf())
                                ?: arrayListOf()
                            loadMoreCatalog(filtered)
                            _queueData.update {
                                it.copy(
                                    data =
                                        it.data.copy(
                                            continuation = response.data?.second,
                                        ),
                                )
                            }
                        }

                        is Resource.Error -> {
                            Logger.d("Check Related", "getRelated: ${response.message}")
                            _queueData.update {
                                it.copy(
                                    queueState = QueueData.StateSource.STATE_INITIALIZED,
                                    data =
                                        it.data.copy(
                                            continuation = null,
                                        ),
                                )
                            }
                            reorderShuffledQueue(player.getCurrentMediaTimeLine())
                        }
                    }
                }
            }
    }

    override fun setQueueData(queueData: QueueData.Data) {
        com.maxrave.domain.data.player.TrackMetadataRegistry.putAll(queueData.listTracks)
        queueData.firstPlayedTrack?.let { com.maxrave.domain.data.player.TrackMetadataRegistry.put(it) }
        cancelQueueLoadingJobs(cancelToggleRadio = false)
        _queueData.update {
            it.copy(
                data = queueData,
                queueState = QueueData.StateSource.STATE_CREATED,
            )
        }
        // Snapshot which tracks came from the album, for the crossfade rule. Taken at load time
        // because endless queue appends to this same queue afterwards, and those additions are not
        // album tracks — that boundary is exactly where crossfade should resume.
        player.albumTrackIds =
            if (queueData.playlistType == PlaylistType.ALBUM) {
                queueData.listTracks.map { it.videoId }.toSet()
            } else {
                emptySet()
            }
        Logger.d(TAG, "setQueueData: ${queueData.listTracks.size} tracks")
    }

    override fun getCurrentMediaItem(): GenericMediaItem? = player.currentMediaItem

    override suspend fun moveItemUp(position: Int) = moveQueueItem(position, position - 1)

    override suspend fun moveItemDown(position: Int) = moveQueueItem(position, position + 1)

    override suspend fun moveItemToPlayNext(position: Int) {
        val current = currentOrderIndex()
        // Already playing, or already next: nothing to move.
        if (current < 0 || position == current || position == current + 1) return
        // Once the track leaves its slot, everything after that slot shifts up by one: the slot
        // right after the current track is `current` for a track coming from behind it.
        moveQueueItem(position, if (position < current) current else current + 1)
    }

    override fun reshuffleRemainingQueue() {
        val tracks = queueData.value.data.listTracks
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

    /**
     * Moves the queue track at [from] to [to], in the player and in queueData alike.
     *
     * The positions are the ones the queue shows, and with shuffle on that is the shuffled order:
     * the move then goes to the player's shuffle order. Moving the playlist instead touched a
     * different track than the one picked, and rebuilt the whole shuffle on top.
     */
    private fun moveQueueItem(
        from: Int,
        to: Int,
    ) {
        val tracks = queueData.value.data.listTracks
        // Checked against the queue as it is now, for the reason in removeMediaItem.
        if (from !in tracks.indices || to !in tracks.indices || from == to) return
        val movedId = tracks[from].videoId
        if (player.shuffleModeEnabled) player.moveShuffledItem(from, to) else moveMediaItem(from, to)
        _queueData.update {
            val list = it.data.listTracks.toMutableList()
            // The player reports the move from its own thread, and its timeline event rebuilds the
            // queue in the moved order. If that got here first, the track is no longer at `from`,
            // and moving again would move it twice.
            if (list.getOrNull(from)?.videoId != movedId || to !in list.indices) return@update it
            list.add(to, list.removeAt(from))
            it.copy(
                data = it.data.copy(listTracks = list),
            )
        }
        _currentSongIndex.value = player.currentMediaItemIndex
    }

    override fun addFirstMediaItemToIndex(
        mediaItem: GenericMediaItem?,
        index: Int,
    ) {
        if (mediaItem != null) {
            Logger.d("MusicSource", "addFirstMediaItem: ${mediaItem.mediaId}")
            moveMediaItem(0, index)
        }
    }

    override fun reset() {
        loadMediaItemGeneration.incrementAndGet()
        cancelQueueLoadingJobs()
        _queueData.value = QueueData()
    }

    override suspend fun load(
        downloaded: Int,
        index: Int?,
    ) {
        updateCatalog(downloaded, index).let {
            if (index != 0 && index != null) {
                moveMediaItem(0, index)
            }
            updateNextPreviousTrackAvailability()
            _queueData.update {
                it.copy(
                    queueState = QueueData.StateSource.STATE_INITIALIZED,
                )
            }
            reorderShuffledQueue(player.getCurrentMediaTimeLine())
        }
    }

    override suspend fun loadMoreCatalog(
        listTrack: ArrayList<Track>,
        isAddToQueue: Boolean,
    ) {
        com.maxrave.domain.data.player.TrackMetadataRegistry.putAll(listTrack)
        Logger.d("Queue", listTrack.map { it.title }.toString())
        val startEmptyPlayer =
            isAddToQueue &&
                queueData.value.data.listTracks.isEmpty() &&
                player.mediaItemCount == 0
        var startedEmptyPlayer = false
        _queueData.update {
            it.copy(
                queueState = QueueData.StateSource.STATE_INITIALIZING,
            )
        }
        val catalogMetadata: ArrayList<Track> = arrayListOf()
        for (i in 0 until listTrack.size) {
            val track = listTrack[i]
            var thumbUrl =
                track.thumbnails?.lastOrNull()?.url
                    ?: "http://i.ytimg.com/vi/${track.videoId}/maxresdefault.jpg"
            if (thumbUrl.contains("w120")) {
                thumbUrl = Regex("([wh])120").replace(thumbUrl, "$1544")
            }
            val artistName: String = track.artists.toListName().connectArtists()
            val isSong =
                (
                    track.thumbnails?.lastOrNull()?.height != 0 &&
                        track.thumbnails?.lastOrNull()?.height == track.thumbnails?.lastOrNull()?.width &&
                        track.thumbnails?.lastOrNull()?.height != null
                ) &&
                    (
                        !thumbUrl
                            .contains("hq720") &&
                            !thumbUrl
                                .contains("maxresdefault") &&
                            !thumbUrl.contains("sddefault")
                    )
            if (track.artists.isNullOrEmpty()) {
                songRepository
                    .getSongInfo(track.videoId)
                    .lastOrNull()
                    .let { songInfo ->
                        if (songInfo != null) {
                            catalogMetadata.add(
                                track.copy(
                                    artists =
                                        listOf(
                                            Artist(
                                                songInfo.authorId,
                                                songInfo.author ?: "",
                                            ),
                                        ),
                                ),
                            )
                            val mediaItem =
                                GenericMediaItem(
                                    mediaId = track.videoId,
                                    uri = track.videoId,
                                    metadata =
                                        GenericMediaMetadata(
                                            title = track.title,
                                            artist = songInfo.author ?: "",
                                            albumTitle = track.album?.name,
                                            artworkUri = thumbUrl,
                                            description = if (isSong) MERGING_DATA_TYPE.SONG else MERGING_DATA_TYPE.VIDEO,
                                        ),
                                    customCacheKey = track.videoId,
                                )
                            if (startEmptyPlayer && !startedEmptyPlayer) {
                                startedEmptyPlayer = true
                                addMediaItem(mediaItem, playWhenReady = true)
                            } else {
                                addMediaItemNotSet(mediaItem)
                            }
                        } else {
                            val mediaItem =
                                GenericMediaItem(
                                    mediaId = track.videoId,
                                    uri = track.videoId,
                                    metadata =
                                        GenericMediaMetadata(
                                            title = track.title,
                                            artist = "Various Artists",
                                            albumTitle = track.album?.name,
                                            artworkUri = thumbUrl,
                                            description = if (isSong) MERGING_DATA_TYPE.SONG else MERGING_DATA_TYPE.VIDEO,
                                        ),
                                    customCacheKey = track.videoId,
                                )
                            if (startEmptyPlayer && !startedEmptyPlayer) {
                                startedEmptyPlayer = true
                                addMediaItem(mediaItem, playWhenReady = true)
                            } else {
                                addMediaItemNotSet(mediaItem)
                            }
                            catalogMetadata.add(
                                track.copy(
                                    artists = listOf(Artist("", "Various Artists")),
                                ),
                            )
                        }
                    }
            } else {
                val mediaItem =
                    GenericMediaItem(
                        mediaId = track.videoId,
                        uri = track.videoId,
                        metadata =
                            GenericMediaMetadata(
                                title = track.title,
                                artist = artistName,
                                albumTitle = track.album?.name,
                                artworkUri = thumbUrl,
                                description = if (isSong) MERGING_DATA_TYPE.SONG else MERGING_DATA_TYPE.VIDEO,
                            ),
                        customCacheKey = track.videoId,
                    )
                if (startEmptyPlayer && !startedEmptyPlayer) {
                    startedEmptyPlayer = true
                    addMediaItem(mediaItem, playWhenReady = true)
                } else {
                    addMediaItemNotSet(mediaItem)
                }
                catalogMetadata.add(track)
            }
            Logger.d(
                "MusicSource",
                "updateCatalog: ${track.title}, ${catalogMetadata.size}",
            )
            Logger.d("MusicSource", "updateCatalog: ${track.title}")
        }
        // Intent, not observed: isPlaying is also false while paused OR while the next track
        // is still preparing, so reading it here let a background queue append strip a live
        // play-intent mid-load and the incoming track came up silent.
        if (!startedEmptyPlayer && !player.playWhenReady && isAddToQueue) {
            player.playWhenReady = false
        }
        _queueData.update {
            it
                .copy(
                    queueState = QueueData.StateSource.STATE_INITIALIZED,
                ).addTrackList(catalogMetadata)
        }
        // Right after a batch is the only moment the queue grows, and the moment both lists are
        // known to be aligned again.
        trimRadioHistoryIfNeeded()
        reorderShuffledQueue(player.getCurrentMediaTimeLine())
    }

    override suspend fun updateCatalog(
        downloaded: Int,
        index: Int?,
    ): Boolean {
        _queueData.update {
            it.copy(
                queueState = QueueData.StateSource.STATE_INITIALIZING,
            )
        }
        val tempQueue: ArrayList<Track> = arrayListOf()
        tempQueue.addAll(queueData.value.data.listTracks)
        com.maxrave.domain.data.player.TrackMetadataRegistry.putAll(tempQueue)
        val chunkedList = tempQueue.chunked(100)
        // Reset queue
        _queueData.update {
            it.copy(
                data =
                    it.data.copy(
                        listTracks = arrayListOf(),
                    ),
            )
        }
        val current = if (index != null) tempQueue.getOrNull(index) else null
        var globalIdx = 0
        chunkedList.forEach { list ->
            val catalogMetadata: ArrayList<Track> = arrayListOf()
            Logger.w("SimpleMediaServiceHandler", "Catalog size: ${tempQueue.size}")
            Logger.w("SimpleMediaServiceHandler", "Skip index: $index")
            for (i in list.indices) {
                val track = list[i]
                val thisIdx = globalIdx++
                if (index != null && thisIdx == index) continue
                var thumbUrl =
                    track.thumbnails?.lastOrNull()?.url
                        ?: "http://i.ytimg.com/vi/${track.videoId}/maxresdefault.jpg"
                if (thumbUrl.contains("w120")) {
                    thumbUrl = Regex("([wh])120").replace(thumbUrl, "$1544")
                }
                val isSong =
                    (
                        track.thumbnails?.lastOrNull()?.height != 0 &&
                            track.thumbnails?.lastOrNull()?.height == track.thumbnails?.lastOrNull()?.width &&
                            track.thumbnails?.lastOrNull()?.height != null
                    ) &&
                        (
                            !thumbUrl
                                .contains("hq720") &&
                                !thumbUrl
                                    .contains("maxresdefault") &&
                                !thumbUrl.contains("sddefault")
                        )
                if (downloaded == 1) {
                    if (track.artists.isNullOrEmpty()) {
                        songRepository.getSongInfo(track.videoId).lastOrNull().let { songInfo ->
                            if (songInfo != null) {
                                val mediaItem =
                                    GenericMediaItem(
                                        mediaId = track.videoId,
                                        uri = track.videoId,
                                        metadata =
                                            GenericMediaMetadata(
                                                title = track.title,
                                                artist = songInfo.author ?: "",
                                                albumTitle = track.album?.name,
                                                artworkUri = thumbUrl,
                                                description = if (isSong) MERGING_DATA_TYPE.SONG else MERGING_DATA_TYPE.VIDEO,
                                            ),
                                        customCacheKey = track.videoId,
                                    )
                                addMediaItemNotSet(mediaItem)
                                catalogMetadata.add(
                                    track.copy(
                                        artists =
                                            listOf(
                                                Artist(
                                                    songInfo.authorId,
                                                    songInfo.author ?: "",
                                                ),
                                            ),
                                    ),
                                )
                            } else {
                                val mediaItem =
                                    GenericMediaItem(
                                        mediaId = track.videoId,
                                        uri = track.videoId,
                                        metadata =
                                            GenericMediaMetadata(
                                                title = track.title,
                                                artist = "Various Artists",
                                                albumTitle = track.album?.name,
                                                artworkUri = thumbUrl,
                                                description = if (isSong) MERGING_DATA_TYPE.SONG else MERGING_DATA_TYPE.VIDEO,
                                            ),
                                        customCacheKey = track.videoId,
                                    )
                                addMediaItemNotSet(mediaItem)
                                catalogMetadata.add(
                                    track.copy(
                                        artists = listOf(Artist("", "Various Artists")),
                                    ),
                                )
                            }
                        }
                    } else {
                        val mediaItem =
                            GenericMediaItem(
                                mediaId = track.videoId,
                                uri = track.videoId,
                                metadata =
                                    GenericMediaMetadata(
                                        title = track.title,
                                        artist = track.artists.toListName().connectArtists(),
                                        albumTitle = track.album?.name,
                                        artworkUri = thumbUrl,
                                        description = if (isSong) MERGING_DATA_TYPE.SONG else MERGING_DATA_TYPE.VIDEO,
                                    ),
                                customCacheKey = track.videoId,
                            )
                        addMediaItemNotSet(mediaItem)
                        catalogMetadata.add(track)
                    }
                    Logger.d("MusicSource", "updateCatalog: ${track.title}, ${catalogMetadata.size}")
                } else {
                    val artistName: String = track.artists.toListName().connectArtists()
                    if (track.artists.isNullOrEmpty()) {
                        songRepository
                            .getSongInfo(track.videoId)
                            .cancellable()
                            .lastOrNull()
                            .let { songInfo ->
                                if (songInfo != null) {
                                    catalogMetadata.add(
                                        track.copy(
                                            artists =
                                                listOf(
                                                    Artist(
                                                        songInfo.authorId,
                                                        songInfo.author ?: "",
                                                    ),
                                                ),
                                        ),
                                    )
                                    addMediaItemNotSet(
                                        GenericMediaItem(
                                            mediaId = track.videoId,
                                            uri = track.videoId,
                                            metadata =
                                                GenericMediaMetadata(
                                                    title = track.title,
                                                    artist = songInfo.author ?: "",
                                                    albumTitle = track.album?.name,
                                                    artworkUri = thumbUrl,
                                                    description = if (isSong) MERGING_DATA_TYPE.SONG else MERGING_DATA_TYPE.VIDEO,
                                                ),
                                            customCacheKey = track.videoId,
                                        ),
                                    )
                                } else {
                                    val mediaItem =
                                        GenericMediaItem(
                                            mediaId = track.videoId,
                                            uri = track.videoId,
                                            metadata =
                                                GenericMediaMetadata(
                                                    title = track.title,
                                                    artist = "Various Artists",
                                                    albumTitle = track.album?.name,
                                                    artworkUri = thumbUrl,
                                                    description = if (isSong) MERGING_DATA_TYPE.SONG else MERGING_DATA_TYPE.VIDEO,
                                                ),
                                            customCacheKey = track.videoId,
                                        )
                                    addMediaItemNotSet(mediaItem)
                                    catalogMetadata.add(
                                        track.copy(
                                            artists = listOf(Artist("", "Various Artists")),
                                        ),
                                    )
                                }
                            }
                    } else {
                        addMediaItemNotSet(
                            GenericMediaItem(
                                mediaId = track.videoId,
                                uri = track.videoId,
                                metadata =
                                    GenericMediaMetadata(
                                        title = track.title,
                                        artist = artistName,
                                        albumTitle = track.album?.name,
                                        artworkUri = thumbUrl,
                                        description = if (isSong) MERGING_DATA_TYPE.SONG else MERGING_DATA_TYPE.VIDEO,
                                    ),
                                customCacheKey = track.videoId,
                            ),
                        )
                        catalogMetadata.add(track)
                    }
                    Logger.d(
                        "MusicSource",
                        "updateCatalog: ${track.title}, ${catalogMetadata.size}",
                    )
                    Logger.d("MusicSource", "updateCatalog: ${track.title}")
                }
            }
            _queueData.update {
                it.addTrackList(catalogMetadata)
            }
            // removed artificial 200ms catalog delay
        }
        if (current != null && index != null) {
            _queueData.update {
                it.addToIndex(current, index)
            }
        }
        Logger.w("SimpleMediaServiceHandler", "current queue: ${player.mediaItemCount}")
        return true
    }

    override fun addQueueToPlayer() {
        loadJob?.cancel()
        getRelatedJob?.cancel()
        getRelatedJob = null
        loadMoreJob?.cancel()
        loadMoreJob = null
        loadJob =
            coroutineScope.launch {
                load()
            }
    }

    override fun loadPlaylistOrAlbum(index: Int?) {
        loadJob?.cancel()
        getRelatedJob?.cancel()
        getRelatedJob = null
        loadMoreJob?.cancel()
        loadMoreJob = null
        loadJob =
            coroutineScope.launch {
                load(index = index)
            }
    }

    override fun setCurrentSongIndex(index: Int) {
        _currentSongIndex.value = index
    }

    override suspend fun playNext(track: Track) {
        _queueData.update {
            it.copy(
                queueState = QueueData.StateSource.STATE_INITIALIZING,
            )
        }
        // Only the insertion is recorded, never a copy of the whole queue: getSongInfo below can
        // suspend, and a radio may trim its played history meanwhile. Writing an older copy back
        // would undo that trim in queueData but not in the player, leaving the two offset for good.
        var inserted: Pair<Int, Track>? = null
        var thumbUrl =
            track.thumbnails?.lastOrNull()?.url
                ?: "http://i.ytimg.com/vi/${track.videoId}/maxresdefault.jpg"
        thumbUrl = Regex("=w\\d+-h\\d+").replace(thumbUrl, "=w544-h544")
        val artistName: String = track.artists.toListName().connectArtists()
        val isSong =
            (
                track.thumbnails?.lastOrNull()?.height != 0 &&
                    track.thumbnails?.lastOrNull()?.height == track.thumbnails?.lastOrNull()?.width &&
                    track.thumbnails?.lastOrNull()?.height != null
            ) &&
                (
                    !thumbUrl
                        .contains("hq720") &&
                        !thumbUrl
                            .contains("maxresdefault") &&
                        !thumbUrl.contains("sddefault")
                )
        if ((player.currentMediaItemIndex + 1 in 0..queueData.value.data.listTracks.size)) {
            if (track.artists.isNullOrEmpty()) {
                songRepository.getSongInfo(track.videoId).cancellable().lastOrNull().let { songInfo ->
                    if (songInfo != null) {
                        val withArtist =
                            track.copy(
                                artists =
                                    listOf(
                                        Artist(
                                            songInfo.authorId,
                                            songInfo.author ?: "",
                                        ),
                                    ),
                            )
                        inserted = (player.currentMediaItemIndex + 1) to withArtist
                        addMediaItemNotSet(
                            GenericMediaItem(
                                mediaId = track.videoId,
                                uri = track.videoId,
                                metadata =
                                    GenericMediaMetadata(
                                        title = track.title,
                                        artist = songInfo.author ?: "",
                                        albumTitle = track.album?.name,
                                        artworkUri = thumbUrl,
                                        description = if (isSong) MERGING_DATA_TYPE.SONG else MERGING_DATA_TYPE.VIDEO,
                                    ),
                                customCacheKey = track.videoId,
                            ),
                            player.currentMediaItemIndex + 1,
                        )
                    } else {
                        val mediaItem =
                            GenericMediaItem(
                                mediaId = track.videoId,
                                uri = track.videoId,
                                metadata =
                                    GenericMediaMetadata(
                                        title = track.title,
                                        artist = "Various Artists",
                                        albumTitle = track.album?.name,
                                        artworkUri = thumbUrl,
                                        description = if (isSong) MERGING_DATA_TYPE.SONG else MERGING_DATA_TYPE.VIDEO,
                                    ),
                                customCacheKey = track.videoId,
                            )
                        addMediaItemNotSet(mediaItem, player.currentMediaItemIndex + 1)
                        val withArtist = track.copy(artists = listOf(Artist("", "Various Artists")))
                        inserted = (player.currentMediaItemIndex + 1) to withArtist
                    }
                }
            } else {
                addMediaItemNotSet(
                    GenericMediaItem(
                        mediaId = track.videoId,
                        uri = track.videoId,
                        metadata =
                            GenericMediaMetadata(
                                title = track.title,
                                artist = artistName,
                                albumTitle = track.album?.name,
                                artworkUri = thumbUrl,
                                description = if (isSong) MERGING_DATA_TYPE.SONG else MERGING_DATA_TYPE.VIDEO,
                            ),
                        customCacheKey = track.videoId,
                    ),
                    player.currentMediaItemIndex + 1,
                )
                inserted = (player.currentMediaItemIndex + 1) to track
            }
            Logger.d(
                "MusicSource",
                "updateCatalog: ${track.title}, at ${inserted?.first}",
            )
            Logger.d("MusicSource", "updateCatalog: ${track.title}")
        }
        _queueData.update {
            val tracks = it.data.listTracks
            it
                .copy(
                    data =
                        it.data.copy(
                            listTracks =
                                inserted?.let { (at, next) ->
                                    tracks.toMutableList().apply { add(at.coerceIn(0, size), next) }
                                } ?: tracks,
                        ),
                    queueState = QueueData.StateSource.STATE_INITIALIZED,
                )
        }
        reorderShuffledQueue(player.getCurrentMediaTimeLine())
    }

    override suspend fun <T> loadMediaItem(
        anyTrack: T,
        type: String,
        index: Int?,
    ) {
        val track =
            when (anyTrack) {
                is Track -> anyTrack
                is SongEntity -> anyTrack.toTrack()
                else -> return
            }
        val gen = loadMediaItemGeneration.incrementAndGet()
        errorAutoSkipJob?.cancel()
        consecutiveErrorSkips.set(0)
        lastErrorMediaId = null
        cancelQueueLoadingJobs()
        if (track.isExplicit && !explicitContentAllowed) {
            showToast(ToastType.ExplicitContent)
            return
        }
        if (loadMediaItemGeneration.get() != gen) return
        com.maxrave.domain.data.player.TrackMetadataRegistry.put(track)
        _queueData.update {
            it.copy(
                queueState = QueueData.StateSource.STATE_CREATED,
            )
        }
        addMediaItem(track.toGenericMediaItem(), playWhenReady = type != RECOVER_TRACK_QUEUE)
        backgroundScope.launch {
            runCatching {
                songRepository.insertSong(track.toSongEntity()).singleOrNull()?.let {
                    Logger.d(TAG, "Inserted song: ${track.title}")
                }
                track.durationSeconds?.let {
                    songRepository.updateDurationSeconds(it, track.videoId)
                }
            }
        }
        when (type) {
            SONG_CLICK, VIDEO_CLICK, SHARE -> {
                // Give Track #0 350ms of uncontested VIP network & CPU headroom before fetching radio queue.
                getRelatedJob =
                    coroutineScope.launch {
                        delay(350L)
                        if (loadMediaItemGeneration.get() == gen) {
                            getRelated(track.videoId)
                        }
                    }
            }

            PLAYLIST_CLICK, ALBUM_CLICK, RADIO_CLICK -> {
                loadPlaylistOrAlbum(index)
            }
        }
    }

    override fun getPlayerDuration(): Long = player.duration

    override fun getProgress(): Long = player.currentPosition

    private var saveQueueJob: Job? = null

    override fun mayBeSaveRecentSong(runBlocking: Boolean) {
        val unit =
            suspend {
                // Skip while the playing song is unknown or the queue is mid-rebuild:
                // updateCatalog clears listTracks and re-inserts the current track only at
                // the end, so saving in that window persists a queue missing the current
                // track (plus a blank media id), which desyncs the next restore.
                val videoId = nowPlayingState.value.songEntity?.videoId
                if (videoId != null && queueData.value.queueState == QueueData.StateSource.STATE_INITIALIZED) {
                    dataStoreManager.saveRecentSong(
                        videoId,
                        player.contentPosition,
                    )
                    dataStoreManager.setPlaylistFromSaved(queueData.value.data.playlistName ?: "")
                    Logger.d(
                        "Check saved",
                        player.currentMediaItem
                            ?.metadata
                            ?.title
                            .toString(),
                    )
                    val temp: ArrayList<Track> = ArrayList(_queueData.value.data.listTracks)
                    Logger.d("Check recover queue", "Saved ${temp.size} tracks for the next launch")
                    songRepository.recoverQueue(temp)
                }
            }
        if (runBlocking) {
            saveQueueJob?.cancel()
            runBlocking { unit() }
        } else {
            saveQueueJob?.cancel()
            saveQueueJob =
                coroutineScope.launch {
                    delay(250L)
                    unit()
                }
        }
    }

    /**
     * Lightweight periodic persistence of just the playback position (#2152).
     * Unlike [mayBeSaveRecentSong] this does NOT rewrite the whole saved queue, so it is
     * cheap enough to call every few seconds while a track plays uninterrupted. The saved
     * media id + position are what [mayBeRestoreQueue] reads to resume on next launch.
     */
    private fun mayBeSaveRecentPosition() {
        coroutineScope.launch {
            val videoId = nowPlayingState.value.songEntity?.videoId ?: return@launch
            dataStoreManager.saveRecentSong(videoId, player.contentPosition)
        }
    }

    override fun mayBeNormalizeVolume() {
//        runBlocking {
//            normalizeVolume = dataStoreManager.normalizeVolume.first() == TRUE
//        }
//        if (!normalizeVolume) {
//            // TODO: loudness enhancer
//            volumeNormalizationJob?.cancel()
//            player.volume = 1f
//            return
//        }
//
//        if (loudnessEnhancer == null && player.audioSessionId != PlayerConstants.AUDIO_SESSION_ID_UNSET) {
//            try {
//                loudnessEnhancer = LoudnessEnhancer(player.audioSessionId)
//            } catch (e: Exception) {
//                Logger.e(TAG, "mayBeNormalizeVolume: ${e.message}")
//                e.printStackTrace()
//            }
//        }

//        player.currentMediaItem?.mediaId?.let { songId ->
//            val videoId =
//                if (songId.contains("Video")) {
//                    songId.removePrefix("Video")
//                } else {
//                    songId
//                }
//            volumeNormalizationJob?.cancel()
//            volumeNormalizationJob =
//                coroutineScope.launch(Dispatchers.Main) {
//                    fun Float?.toMb() = ((this ?: 0f) * 100).toInt()
//                    streamRepository
//                        .getFormatFlow(videoId)
//                        .cancellable()
//                        .distinctUntilChanged()
//                        .collectLatest { format ->
//                            if (format != null) {
//                                val loudnessMb =
//                                    format.loudnessDb.toMb().let {
//                                        if (it !in -2000..2000) {
//                                            0
//                                        } else {
//                                            it
//                                        }
//                                    }
//                                Logger.d(TAG, "Loudness: ${format.loudnessDb} db, $loudnessMb")
//                                try {
//                                    loudnessEnhancer?.setTargetGain(0f.toMb() - loudnessMb)
//                                    loudnessEnhancer?.enabled = true
//                                    Logger.w(
//                                        TAG,
//                                        "mayBeNormalizeVolume: ${loudnessEnhancer?.targetGain}",
//                                    )
//                                } catch (e: Exception) {
//                                    Logger.e(TAG, "mayBeNormalizeVolume: ${e.message}")
//                                    e.printStackTrace()
//                                }
//                                try {
//                                    secondLoudnessEnhancer?.setTargetGain(0f.toMb() - loudnessMb)
//                                    secondLoudnessEnhancer?.enabled = true
//                                    Logger.w(
//                                        TAG,
//                                        "mayBeNormalizeVolume: ${secondLoudnessEnhancer?.targetGain}",
//                                    )
//                                } catch (e: Exception) {
//                                    Logger.e(TAG, "mayBeNormalizeVolume: ${e.message}")
//                                    e.printStackTrace()
//                                }
//                            }
//                        }
//                }
//        }
    }

    override fun mayBeSavePlaybackState() {
        if (runBlocking { dataStoreManager.saveStateOfPlayback.first() } == TRUE) {
            runBlocking {
                dataStoreManager.recoverShuffleAndRepeatKey(
                    player.shuffleModeEnabled,
                    player.repeatMode,
                )
            }
        }
    }

    override fun mayBeRestoreQueue() {
        coroutineScope.launch { restoreSavedQueue(playWhenReady = false) }
    }

    override suspend fun restoreQueueAndPlay(): Boolean = restoreSavedQueue(playWhenReady = true)

    /**
     * Loads the persisted queue back into the player.
     *
     * [playWhenReady] separates startup restore (prime the player only) from playback
     * resumption - a `play` from MPRIS, SMTC or NowPlayingCenter while nothing is loaded -
     * which has to end up playing. Serialized so the two callers cannot load the queue twice;
     * see the Android handler for why resumption starts the track before the queue behind it.
     */
    private suspend fun restoreSavedQueue(playWhenReady: Boolean): Boolean =
        restoreQueueMutex.withLock {
            if (player.mediaItemCount > 0) {
                // Already restored, or the app was running all along.
                if (playWhenReady) player.play()
                return@withLock true
            }
            val currentPlayingTrack =
                songRepository
                    .getSongById(dataStoreManager.recentMediaId.first())
                    .lastOrNull()
                    ?.toTrack() ?: return@withLock false
            // Snapshot the position before touching the player: loading the queue fires
            // onMediaItemTransition -> mayBeSaveRecentSong, which rewrites the stored
            // position before the seek below would otherwise read it.
            val savedPosition = dataStoreManager.recentPosition.first().toLongOrNull() ?: 0L
            val savedTracks =
                songRepository
                    .getSavedQueue()
                    .singleOrNull()
                    ?.firstOrNull()
                    ?.listTrack
                    .orEmpty()
            // The saved queue may not contain the saved track (e.g. persisted while the
            // queue was being rebuilt). Put the track at the front then: updateCatalog
            // skips listTracks[index] as "already in the player", so index must point at
            // the playing track or the UI queue and the player playlist end up shifted
            // against each other.
            var index = savedTracks.indexOfFirst { it.videoId == currentPlayingTrack.videoId }
            val listTracks =
                if (index == -1) {
                    index = 0
                    (listOf(currentPlayingTrack) + savedTracks).toCollection(arrayListOf())
                } else {
                    savedTracks.toCollection(arrayListOf())
                }
            setQueueData(
                QueueData.Data(
                    listTracks = listTracks,
                    firstPlayedTrack = currentPlayingTrack,
                    playlistId = LOCAL_PLAYLIST_ID_SAVED_QUEUE,
                    playlistName = dataStoreManager.playlistFromSaved.first(),
                    playlistType = PlaylistType.PLAYLIST,
                    continuation = null,
                ),
            )
            // playWhenReady is the whole difference: the track starts loading (and so reaches
            // BUFFERING) right here, before the queue behind it, and the seek below then lands
            // it on the saved index and position.
            addMediaItem(currentPlayingTrack.toGenericMediaItem(), playWhenReady = playWhenReady)
            if (playWhenReady && savedPosition > 0L) {
                player.seekTo(0, savedPosition)
            }
            loadPlaylistOrAlbum(index = index)
            loadJob?.join()
            resetCrossfade()
            if (!playWhenReady) {
                player.seekTo(index, savedPosition)
                // Announce the restored position once. Nothing plays after a restore
                // (playWhenReady = false above), and startProgressUpdate only runs while
                // isPlaying — so no state is ever published and the UI sits at 0:00 on a
                // queue the user left half-finished, until they press play.
                _simpleMediaState.value = SimpleMediaState.Progress(savedPosition)
                val warmVideoId = currentPlayingTrack.videoId
                backgroundScope.launch {
                    delay(250)
                    runCatching {
                        streamRepository
                            .getStream(
                                dataStoreManager,
                                warmVideoId,
                                isDownloading = false,
                                isVideo = false,
                            ).lastOrNull()
                    }
                }
            }
            true
        }

    override fun shouldReleaseOnTaskRemoved() =
        runBlocking {
            dataStoreManager.killServiceOnExit.first() == TRUE
        }

    override fun release() {
        Logger.w("ServiceHandler", "Starting release process")
        nypc?.removeListener()
        // Release macOS media integration
        clearMacOSNowPlayingInfo()
        macOSMediaIntegration?.release()
        try {
            if (discordRPC?.isRpcRunning() == true) {
                discordRPC?.closeRPC()
            }
            discordRPC = null
            // Save state first
            mayBeSaveRecentSong(true)
            mayBeSavePlaybackState()

            // Stop and release player
            player.removeListener(this)

            // Release audio effects
//            try {
//                loudnessEnhancer?.enabled = false
//                loudnessEnhancer?.release()
//                loudnessEnhancer = null
//
//                secondLoudnessEnhancer?.enabled = false
//                secondLoudnessEnhancer?.release()
//                secondLoudnessEnhancer = null
//            } catch (e: Exception) {
//                Logger.e("ServiceHandler", "Error releasing audio effects ${e.message}")
//            }

            // Cancel all jobs
            progressJob?.cancel()
            progressJob = null
            bufferedJob?.cancel()
            bufferedJob = null
            sleepTimerJob?.cancel()
            sleepTimerJob = null
            volumeNormalizationJob?.cancel()
            volumeNormalizationJob = null
            toggleLikeJob?.cancel()
            toggleLikeJob = null
            updateNotificationJob?.cancel()
            updateNotificationJob = null
            cancelQueueLoadingJobs()
            songEntityJob?.cancel()
            songEntityJob = null
            getSkipSegmentsJob?.cancel()
            getSkipSegmentsJob = null
            getFormatJob?.cancel()
            getFormatJob = null
            jobWatchtime?.cancel()
            jobWatchtime = null
            getDataOfNowPlayingTrackStateJob?.cancel()
            getDataOfNowPlayingTrackStateJob = null
            rpcSenderJob?.cancel()
            rpcSenderJob = null

            // Cancel coroutine scope
            coroutineScope.cancel()
            backgroundScope.cancel()

            Logger.w("ServiceHandler", "Handler released successfully. Scope active: ${coroutineScope.isActive}")
        } catch (e: Exception) {
            Logger.e("ServiceHandler", "Error during release ${e.message}")
        }
    }

    override fun onVolumeChanged(volume: Float) {
        super.onVolumeChanged(volume)
        _controlState.update {
            it.copy(
                volume = volume,
            )
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        val loaded =
            player.bufferedPosition.let {
                if (it > 0) {
                    it
                } else {
                    0
                }
            }
        val current =
            player.currentPosition.let {
                if (it > 0) {
                    it
                } else {
                    0
                }
            }
        when (playbackState) {
            PlayerConstants.STATE_IDLE -> {
                stopBufferedUpdate()
                _simpleMediaState.value = SimpleMediaState.Initial
                Logger.d(TAG, "onPlaybackStateChanged: Idle")
            }

            PlayerConstants.STATE_ENDED -> {
                stopBufferedUpdate()
                _simpleMediaState.value = SimpleMediaState.Ended
                Logger.d(TAG, "onPlaybackStateChanged: Ended")
            }

            PlayerConstants.STATE_READY -> {
                stopBufferedUpdate()
                Logger.d(TAG, "onPlaybackStateChanged: Ready")
                _simpleMediaState.value = SimpleMediaState.Ready(player.duration)
            }

            else -> {
                if (current >= loaded) {
                    _simpleMediaState.value = SimpleMediaState.Buffering(player.currentPosition)
                    Logger.d(TAG, "onPlaybackStateChanged: Buffering")
                }
            }
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        _controlState.value = _controlState.value.copy(isPlaying = isPlaying)
        if (isPlaying) {
            lastErrorMediaId = null
            startProgressUpdate()
            nowPlayingState.value.songEntity?.let { updateDiscordRpc(it) }
        } else {
            stopProgressUpdate()
            mayBeSaveRecentSong()
            mayBeSavePlaybackState()
            if (discordRPC?.isRpcRunning() == true) {
                discordRPC?.closeRPC()
            }
        }
        updateNextPreviousTrackAvailability()
        updateMacOSPlaybackState(isPlaying)
    }

    override fun onSeeked(positionMs: Long) {
        // Paused, the progress ticker is stopped, so nothing else tells the UI the position moved:
        // every seek bar, clock and lyric line would wait for play to catch up (#2480). Unlike the
        // Android twin there is no Discord refresh here: each seek branch already does it.
        if (!player.isPlaying) {
            _simpleMediaState.value = SimpleMediaState.Progress(positionMs)
        }
    }

    override fun onMediaItemTransition(
        mediaItem: GenericMediaItem?,
        reason: Int,
    ) {
        lastErrorMediaId = null
        resetPositionSmoothing()
        Logger.w(TAG, "Checking current state before transition ${simpleMediaState.value}")
        if (mediaItem != null) {
            val matchedTrack = queueData.value.data.listTracks.firstOrNull { it.videoId == mediaItem.mediaId }
            val isBlocked =
                currentBlocklist.isSongIdBlocked(mediaItem.mediaId) ||
                    (matchedTrack != null && currentBlocklist.isTrackBlocked(matchedTrack))
            val maxSkips = (queueData.value.data.listTracks.size - 1).coerceAtLeast(0)
            if (isBlocked && blockedSkipStreak < maxSkips && player.hasNextMediaItem()) {
                blockedSkipStreak += 1
                coroutineScope.launch(mainDispatcher) {
                    if (player.hasNextMediaItem()) {
                        player.seekToNext()
                    }
                }
                return
            }
        }
        blockedSkipStreak = 0
        val transitionedId = mediaItem?.mediaId
        if (transitionedId != null && transitionedId != lastTransitionMediaId) {
            lastTransitionMediaId = transitionedId
            if (sleepSongsRemaining > 1) {
                sleepSongsRemaining -= 1
                if (sleepSongsRemaining == 1) {
                    sleepStart(Int.MAX_VALUE)
                } else {
                    _sleepTimerState.update {
                        it.copy(isDone = false, timeRemaining = -1, songsRemaining = sleepSongsRemaining)
                    }
                }
            }
        }
        val lastPlayed = nowPlayingState.value.songEntity
        val currentState = simpleMediaState.value
        if (currentState is SimpleMediaState.Progress && lastPlayed != null && lastPlayed.durationSeconds > 0) {
            mayBeTrackingListeningLocal(lastPlayed, currentState.progress)
        }
        Logger.w(TAG, "Smooth Switching Transition Current Position: ${player.currentPosition}")
        mayBeNormalizeVolume()
        Logger.w(TAG, "REASON onMediaItemTransition: $reason")
        Logger.d(TAG, "Media Item Transition Media Item: ${mediaItem?.metadata?.title}")
        if (mediaItem?.mediaId != _nowPlaying.value?.mediaId) {
            _nowPlaying.value = mediaItem
        }
        if (mediaItem?.mediaId != nowPlayingState.value.mediaItem.mediaId) {
            Logger.w(TAG, "onMediaItemTransition: ${mediaItem?.mediaId}")
            if (mediaItem != null) {
                getDataOfNowPlayingState(mediaItem)
            } else {
                _nowPlayingState.update {
                    NowPlayingTrackState
                        .initial()
                }
            }
        } else if (mediaItem != null) {
            // Repeat-one replays the same mediaId without reloading now-playing data, so the RPC
            // timestamps would otherwise keep the previous play's start/end. Refresh them so Discord's
            // progress bar restarts with the track.
            nowPlayingState.value.songEntity?.let { updateDiscordRpc(it) }
        }
        queueData.value.data.listTracks.let { list ->
            if ((list.size > 3 || runBlocking { dataStoreManager.endlessQueue.first() == TRUE }) &&
                list.size - player.currentMediaItemIndex < 3 &&
                list.size - player.currentMediaItemIndex >= 0 &&
                queueData.value.queueState == QueueData.StateSource.STATE_INITIALIZED
            ) {
                Logger.d("Check loadMore", "loadMore")
                loadMore()
            }
        }
        updateNextPreviousTrackAvailability()
        updateNotification()
        if (player.currentMediaItemIndex == 0) {
            resetCrossfade()
        }
        mayBeSaveRecentSong()
    }

    private fun mayBeTrackingListeningLocal(
        song: SongEntity,
        currentPositionMillis: Long,
    ) {
        coroutineScope.launch {
            val trackingEnabled = dataStoreManager.localTrackingEnabled.first() == TRUE
            if (!trackingEnabled) {
                return@launch
            }
            val percent = (currentPositionMillis / (song.durationSeconds * 1000f))
            Logger.w(TAG, "${song.title} - $currentPositionMillis ms listened, duration: ${song.durationSeconds * 1000} ms, percent: $percent")
            if (percent < 0.2f) {
                Logger.d(TAG, "Not enough listening time for ${song.title}, skipping tracking")
                return@launch
            }
            Logger.d(TAG, "Tracking listening for ${song.title} at position $currentPositionMillis ms")
            analyticsRepository
                .insertPlaybackEvent(
                    videoId = song.videoId,
                    channelIds = song.artistId ?: emptyList(),
                    albumBrowseId = song.albumId,
                    durationSecond = song.durationSeconds.toLong(),
                    listenedSecond =
                        if (percent >= 0.8f) {
                            song.durationSeconds.toLong()
                        } else {
                            (currentPositionMillis / 1000)
                        },
                ).collect {
                    Logger.d(TAG, "Inserted playback event for ${song.title}: $it")
                }
        }
    }

    private fun updateDiscordRpc(song: SongEntity) {
        coroutineScope.launch {
            // Grab the sequence number as the FIRST statement — before any suspension point — so it
            // reflects true event order. A monotonic counter (not wall-clock time) so an NTP/manual
            // clock step backward can't freeze the ordering guard in the sender (Fix A).
            val seq = rpcEventSeq.incrementAndGet()
            val snapshot =
                RpcSnapshot(
                    song = song,
                    progressMs = getProgress(),
                    durationMs = getPlayerDuration(),
                    speed = dataStoreManager.playbackSpeed.first(),
                    seq = seq,
                )
            // Compare-and-keep-newest: the playbackSpeed.first() suspend above means two calls to
            // updateDiscordRpc() can interleave and resolve out of order, so a plain `.value = ...`
            // write could let an older call clobber a newer one. Keep whichever has the higher seq.
            rpcSnapshotFlow.update { cur -> if (cur == null || seq >= cur.seq) snapshot else cur }
        }
    }

    override fun onTracksChanged(tracks: GenericTracks) {
        Logger.d(TAG, "onTracksChanged: ${tracks.groups.size}")
    }

    override fun onPlayerError(error: PlayerError) {
        stopBufferedUpdate()
        stopProgressUpdate()
        when (error.errorCode) {
            PlayerConstants.ERROR_CODE_TIMEOUT -> {
                Logger.w("Player Error", "onPlayerError (${error.errorCode}): ${error.message}")
                showToast(ToastType.PlayerError(error.errorCodeName))
            }

            else -> {
                Logger.e("Player Error", "onPlayerError (${error.errorCode}): ${error.message}")
                pushPlayerError(error)
                showToast(ToastType.PlayerError(error.errorCodeName))
            }
        }
        val failedMediaId = player.currentMediaItem?.mediaId
        if (failedMediaId != null && failedMediaId == lastErrorMediaId) {
            return
        }
        lastErrorMediaId = failedMediaId
        errorAutoSkipJob?.cancel()
        if (player.playWhenReady && player.hasNextMediaItem() && consecutiveErrorSkips.get() < MAX_CONSECUTIVE_ERROR_SKIPS) {
            consecutiveErrorSkips.incrementAndGet()
            errorAutoSkipJob =
                coroutineScope.launch {
                    delay(300L)
                    if (player.playWhenReady && player.hasNextMediaItem()) {
                        player.seekToNext()
                    }
                }
        } else {
            // Do NOT call player.pause() here — that poisons playWhenReady=false and races user Next presses.
            _controlState.update { it.copy(isPlaying = false) }
        }
    }

    override fun onShuffleModeEnabledChanged(
        shuffleModeEnabled: Boolean,
        list: List<GenericMediaItem>,
    ) {
        when (shuffleModeEnabled) {
            true -> {
                _controlState.value = _controlState.value.copy(isShuffle = true)
            }

            false -> {
                _controlState.value = _controlState.value.copy(isShuffle = false)
            }
        }
        reorderShuffledQueue(list)
        updateNextPreviousTrackAvailability()
    }

    override fun onCrossfadeStateChanged(isCrossfading: Boolean) {
        _controlState.update {
            it.copy(isCrossfading = isCrossfading)
        }
        // A radio batch lands 1–3 s after the transition that asked for it, which with crossfade on
        // is mid-fade, and the adapters refuse to trim while fading (the fade remembers the track it
        // may revert to as a playlist POSITION). Retry the moment the fade ends, or users with
        // crossfade on would never have their radio history trimmed at all.
        //
        // Posted, never run inline, so the removal always queues BEHIND whatever the adapter posts
        // in the same step — e.g. a seek to an index Next has just computed. The mpv adapter already
        // delivers this through a queue; Android's calls it directly, and running the trim inline
        // there made that seek land ~47 tracks later. Same shape on both so neither depends on it.
        if (!isCrossfading) coroutineScope.launch { trimRadioHistoryIfNeeded() }
    }

    override fun onTimelineChanged(
        list: List<GenericMediaItem>,
        reason: String,
    ) {
        super.onTimelineChanged(list, reason)
        Logger.d(TAG, "onTimelineChanged: $reason, items: ${list.size}")
        reorderShuffledQueue(list)
    }

    override fun onRepeatModeChanged(repeatMode: Int) {
        updateNextPreviousTrackAvailability()
        when (repeatMode) {
            PlayerConstants.REPEAT_MODE_OFF -> {
                _controlState.value =
                    _controlState.value.copy(repeatState = RepeatState.None)
            }

            PlayerConstants.REPEAT_MODE_ONE -> {
                _controlState.value =
                    _controlState.value.copy(repeatState = RepeatState.One)
            }

            PlayerConstants.REPEAT_MODE_ALL -> {
                _controlState.value =
                    _controlState.value.copy(repeatState = RepeatState.All)
            }
        }
    }

    /**
     * Publishes exactly one state, and it matches the argument.
     *
     * It used to write three times in a row — Loading unconditionally, then maybe Ready, then
     * Loading again from stopBufferedUpdate. `_simpleMediaState` is a StateFlow collected from
     * another thread, so it conflates those writes and the UI only ever saw the last one: Loading
     * when buffering had just *finished*, Ready when it had just *started*. Both backwards. And
     * since the adapter calls this with `false` immediately after announcing STATE_READY, every
     * track start and every resume ended with the UI stuck showing a spinner.
     *
     * The old escape hatch also compared `bufferedPercentage * duration` (a 0–100 percent times
     * milliseconds) against `currentPosition` (milliseconds) — off by about a hundredfold, so it
     * was true almost always. Comparing the two positions directly is what it meant to say.
     */
    override fun onIsLoadingChanged(isLoading: Boolean) {
        Logger.d(
            TAG,
            "onIsLoadingChanged: $isLoading (buffered=${player.bufferedPosition}ms, " +
                "position=${player.currentPosition}ms, duration=${player.duration}ms)",
        )
        if (isLoading) {
            // Already holding more than the playhead needs: the stall is nominal, so do not put a
            // spinner over playback that is about to continue.
            if (player.bufferedPosition > player.currentPosition) {
                stopBufferedUpdate()
                _simpleMediaState.value = SimpleMediaState.Ready(player.duration)
            } else {
                startBufferedUpdate()
                _simpleMediaState.value =
                    SimpleMediaState.Loading(player.bufferedPercentage, player.duration)
            }
        } else {
            stopBufferedUpdate()
            _simpleMediaState.value = SimpleMediaState.Ready(player.duration)
        }
    }

    private fun reorderShuffledQueue(list: List<GenericMediaItem>) {
        val listTrack = queueData.value.data.listTracks
        // Runs once per appended track — about 50 times per radio batch — so it is written to stay
        // cheap as the queue grows (#2504): a map lookup instead of a nested search, and sizes in
        // the log instead of every title. Building those three title strings cost more than the
        // matching did, and the result is thrown away whenever the sizes disagree anyway.
        val byId = HashMap<String, Track>(listTrack.size)
        listTrack.forEach { track ->
            if (!byId.containsKey(track.videoId)) byId[track.videoId] = track
        }
        val sorted = list.mapNotNull { byId[it.mediaId] }
        Logger.d(TAG, "Reordering shuffled queue: player ${list.size}, queue ${listTrack.size}, matched ${sorted.size}")
        if (sorted.size != listTrack.size) return
        _queueData.update {
            // Only over the list this was computed from. On Desktop this can run on the UI thread (Add
            // to queue) while a radio trim cuts the queue on the player thread, and writing `sorted`
            // over the cut list would put the trimmed tracks back — for good, since the player no
            // longer has them. Whatever changed the list fires a timeline event that reorders again.
            if (it.data.listTracks !== listTrack) {
                it
            } else {
                it.copy(
                    data =
                        it.data.copy(
                            listTracks = sorted,
                        ),
                )
            }
        }
    }

    /**
     * True from the moment a radio trim is asked for until the player answers it. Two requests in
     * flight would both be computed from the same untrimmed queue, and the second would pass every
     * guard in the adapter and cut again. An atomic, because Add to queue reaches
     * [trimRadioHistoryIfNeeded] from a view model on the UI thread while the player thread reaches
     * it too.
     */
    private val radioTrimInFlight = AtomicBoolean(false)

    /**
     * Asks the player to drop the oldest played tracks of a radio queue.
     *
     * A radio grows without end and everything that walks the queue gets more expensive with it
     * (#2504). A playlist or album is only trimmed once endless queue has carried it past the list
     * the user picked, at which point it is re-typed as radio; see [RadioQueueTrim.appliesTo] for
     * why the type alone does not decide it.
     *
     * Nothing is asked unless the player's list and [queueData] are aligned and the ids at the
     * front match. [queueData] is not touched here at all: the adapter applies the removal later on
     * the player thread, may refuse it there, and reports what it actually did to
     * [onRadioHistoryRemoved] from inside the removal. Waiting for the timeline event instead does
     * not work here — the adapter queues its listener calls, so the batch's own add events, carrying
     * snapshots from before the cut, arrive first.
     */
    private fun trimRadioHistoryIfNeeded() {
        if (radioTrimInFlight.get()) return
        val data = queueData.value.data
        if (!RadioQueueTrim.appliesTo(data.playlistType, data.playlistId)) return
        // Shuffle splits the two index spaces: `currentMediaItemIndex` and the indices
        // `removeMediaItems` takes both count the player's UNSHUFFLED playlist, while the timeline
        // and `listTracks` are in shuffled order. The oldest-played tracks are then not a range in
        // the playlist at all, so trimming by index there would delete upcoming tracks. Radio with
        // shuffle on simply keeps its full history.
        if (player.shuffleModeEnabled) return
        val listTracks = data.listTracks
        val playerItems = player.getCurrentMediaTimeLine()
        if (playerItems.size != listTracks.size) return
        val drop = RadioQueueTrim.countToDropFromFront(player.currentMediaItemIndex, listTracks.size)
        if (drop <= 0) return
        if (playerItems.take(drop).map { it.mediaId } != listTracks.take(drop).map { it.videoId }) return
        if (!radioTrimInFlight.compareAndSet(false, true)) return
        Logger.d(TAG, "Radio trim requested: dropping $drop of ${listTracks.size}")
        player.removeMediaItems(0, drop) { removedIds -> onRadioHistoryRemoved(removedIds) }
    }

    /**
     * The player's answer to [trimRadioHistoryIfNeeded], called on the player thread from inside
     * the removal — so [queueData] is cut in the same step as the player's list, and never on a
     * guess made from a later timeline event.
     */
    private fun onRadioHistoryRemoved(removedIds: List<String>) {
        radioTrimInFlight.set(false)
        if (removedIds.isEmpty()) return
        var cut = false
        _queueData.update { state ->
            val remaining = RadioQueueTrim.afterFrontRemoved(state.data.listTracks, removedIds) { it.videoId }
            cut = remaining != null
            if (remaining == null) state else state.copy(data = state.data.copy(listTracks = remaining))
        }
        if (cut) {
            Logger.d(TAG, "Trimmed radio history: dropped ${removedIds.size}")
        } else {
            // ponytail: only a queue edited in the few ms between the request and the removal lands
            // here, and it is left alone — rebuilding it from the player could clobber a queue the
            // user has just started. If this log shows up in practice, reconcile by id once it settles.
            Logger.e(TAG, "Radio trim: the ${removedIds.size} tracks the player dropped no longer lead the queue")
        }
    }

    /**
     * Initialize macOS Now Playing Center and Remote Command Center
     */
    private fun initializeMacOSMediaIntegration() {
        macOSMediaIntegration?.let { integration ->
            if (integration.initialize()) {
                integration.setRemoteCommandListener(
                    object : MacOSRemoteCommandListener {
                        override fun onPlay() {
                            Logger.d(TAG, "macOS Remote: Play")
                            coroutineScope.launch {
                                onPlayerEvent(PlayerEvent.PlayPause)
                            }
                        }

                        override fun onPause() {
                            Logger.d(TAG, "macOS Remote: Pause")
                            coroutineScope.launch {
                                onPlayerEvent(PlayerEvent.PlayPause)
                            }
                        }

                        override fun onTogglePlayPause() {
                            Logger.d(TAG, "macOS Remote: Toggle Play/Pause")
                            coroutineScope.launch {
                                onPlayerEvent(PlayerEvent.PlayPause)
                            }
                        }

                        override fun onStop() {
                            Logger.d(TAG, "macOS Remote: Stop")
                            coroutineScope.launch {
                                onPlayerEvent(PlayerEvent.Stop)
                            }
                        }

                        override fun onNextTrack() {
                            Logger.d(TAG, "macOS Remote: Next Track")
                            coroutineScope.launch {
                                onPlayerEvent(PlayerEvent.Next)
                            }
                        }

                        override fun onPreviousTrack() {
                            Logger.d(TAG, "macOS Remote: Previous Track")
                            coroutineScope.launch {
                                onPlayerEvent(PlayerEvent.Previous)
                            }
                        }

                        override fun onSeekForward() {
                            Logger.d(TAG, "macOS Remote: Seek Forward")
                            coroutineScope.launch {
                                onPlayerEvent(PlayerEvent.Forward)
                            }
                        }

                        override fun onSeekBackward() {
                            Logger.d(TAG, "macOS Remote: Seek Backward")
                            coroutineScope.launch {
                                onPlayerEvent(PlayerEvent.Backward)
                            }
                        }

                        override fun onChangePlaybackPosition(positionSeconds: Double) {
                            Logger.d(TAG, "macOS Remote: Seek to ${positionSeconds}s")
                            coroutineScope.launch {
                                player.seekTo((positionSeconds * 1000).toLong())
                                // Mirrors the Forward/Backward RPC refresh: a scrub moves the
                                // position, so Discord's client-side timestamps need refreshing too.
                                if (controlState.value.isPlaying) {
                                    nowPlayingState.value.songEntity?.let { updateDiscordRpc(it) }
                                }
                            }
                        }
                    },
                )
                Logger.d(TAG, "macOS media integration initialized successfully")
            }
        }
    }
    // ========== macOS Now Playing Integration ==========

    /**
     * Update macOS Now Playing info with current media item
     */
    private fun updateMacOSNowPlayingInfo(songEntity: SongEntity) {
        macOSMediaIntegration?.updateNowPlayingInfo(
            NowPlayingInfo(
                title = songEntity.title,
                artist = songEntity.artistName?.connectArtists() ?: "Unknown Artist",
                album = songEntity.albumName ?: "",
                durationSeconds = getPlayerDuration() / 1000.0,
                elapsedTimeSeconds = player.contentPosition / 1000.0,
                playbackRate = 1.0,
                artworkUrl = songEntity.thumbnails,
                queueIndex = player.currentMediaItemIndex,
                queueCount = queueData.value.data.listTracks.size,
            ),
        )

        // Update remote command buttons enabled state
        updateMacOSCommandsEnabled()

        // Load artwork asynchronously
        val artworkUrl = songEntity.thumbnails
        if (!artworkUrl.isNullOrEmpty()) {
            coroutineScope.launch {
                macOSMediaIntegration?.loadAndSetArtwork(artworkUrl)
            }
        }
    }

    /**
     * Update macOS Now Playing playback state
     */
    private fun updateMacOSPlaybackState(isPlaying: Boolean) {
        macOSMediaIntegration?.updatePlaybackState(isPlaying)
    }

    /**
     * Update macOS remote command buttons enabled state
     */
    private fun updateMacOSCommandsEnabled() {
        val hasNext = _controlState.value.isNextAvailable
        val hasPrevious = _controlState.value.isPreviousAvailable
        val canSeek = getPlayerDuration() > 0
        macOSMediaIntegration?.updateCommandsEnabled(
            hasNext = hasNext,
            hasPrevious = hasPrevious,
            canSeek = canSeek,
        )
    }

    /**
     * Update macOS Now Playing elapsed time (called periodically)
     */
    private fun updateMacOSElapsedTime() {
        macOSMediaIntegration?.updateElapsedTime(player.currentPosition / 1000.0, 1.0)
    }

    /**
     * Clear macOS Now Playing info
     */
    private fun clearMacOSNowPlayingInfo() {
        macOSMediaIntegration?.clearNowPlayingInfo()
    }
}

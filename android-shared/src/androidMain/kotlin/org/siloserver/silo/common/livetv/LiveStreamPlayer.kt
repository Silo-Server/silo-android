package org.siloserver.silo.common.livetv

import android.content.Context
import android.os.SystemClock
import android.view.accessibility.CaptioningManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Timeline
import androidx.media3.common.Tracks
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.VideoSize
import androidx.media3.common.util.Util
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.session.MediaSession
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import java.lang.ref.WeakReference
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.player.probe.LiveStreamActivity
import org.siloserver.silo.network.apiv2.LiveTvV2Api
import org.siloserver.silo.network.apiv2.TvHevc

data class StreamStatus(
    val loading: Boolean = true,
    val failed: Boolean = false,
    val paused: Boolean = false,
    val behind: Boolean = false,
    // A new selection needs immediate acknowledgement, even for a very short tune.
    val tuning: Boolean = loading,
    /** A live channel only: its picture is being brought back, or why it is not playing. */
    val live: LiveSessionState = LiveSessionState.Idle,
) {
    /** The picture stopped and comes back by itself. */
    val recovering: Boolean get() = live is LiveSessionState.Recovering
}

/** A picture that stands still for less than this passes without a word. */
internal const val STALL_SHOWN_MS = 3_000L

/**
 * The playlist says how far behind live to start: a source that arrives unevenly
 * asks for more room than a fixed distance would leave. The speed stays at 1, or
 * the player would hurry to win back a pause the viewer made.
 */
internal fun liveItem(url: String): MediaItem = MediaItem.Builder().setUri(url).setLiveConfiguration(
    MediaItem.LiveConfiguration.Builder().setMinPlaybackSpeed(1f).setMaxPlaybackSpeed(1f).build(),
).build()

/** As the web player does. Nobody hears the difference. */
private const val EASING_SPEED = .95f
private const val EASING_CHECK_MS = 500L

/** Why a skip went no further. */
enum class LiveSkipLimit { Live, Oldest, Unavailable }

/** One live player per Live TV destination. Resizing its surface never opens another session. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class LiveStreamPlayer(
    private val transport: HttpDataSource.Factory,
    /** Speed tests wait while a channel opens or plays: one would take the bandwidth the picture needs. */
    private val liveActivity: LiveStreamActivity = LiveStreamActivity(),
    private val hevc: suspend (Context) -> TvHevc? = { null },
) : ViewModel() {
    private var output = WeakReference<Context>(null)
    private val status = MutableStateFlow(StreamStatus())
    val state = status.asStateFlow()

    /** Observable: leaving the app ends the player, and coming back makes another. */
    internal var engine by mutableStateOf<ExoPlayer?>(null)
        private set
    private var mediaSession: MediaSession? = null
    internal val mediaButtons = LiveMediaButtons()

    /** The picture's own shape, for Picture in Picture. */
    internal var videoSize by mutableStateOf(VideoSize.UNKNOWN)
        private set

    private val picture = object : LivePicture {
        override fun load(url: String, closeToLive: Boolean) {
            val player = engine ?: return
            quickReloadAt = Long.MIN_VALUE / 2
            behind = false
            started = false
            easesBack = closeToLive
            stopEasing()
            player.setMediaItem(liveItem(url))
            player.prepare()
            watchForStall(player)
        }

        override fun halt() {
            stall?.cancel()
            stopEasing()
            engine?.stop()
        }
    }
    private val session = LiveStreamSession(
        scope = viewModelScope,
        cleanup = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        picture = picture,
        now = SystemClock::elapsedRealtime,
        onState = { publish() },
        limits = { output.get()?.let { hevc(it) } },
        onSession = { current ->
            val advertised = current.inventory?.captions.orEmpty()
            timeshiftSeconds = current.timeshiftSeconds
            loadControl?.rewinds = current.timeshiftSeconds > 0
            if (services != advertised) {
                services = advertised
                engine?.let { updateCaptions(it, it.currentTracks) }
            }
        },
        onMovedToLive = { movedToLive = it },
    )

    /** The viewer pressed Play and is at live, not where they had paused. */
    internal var movedToLive by mutableStateOf<MovedToLive?>(null)
        private set

    internal fun dismissMovedToLive() {
        movedToLive = null
    }

    private var timeshiftSeconds = 0
    private var behind = false
    private var started = false
    private var brokeWhilePaused = false
    private var quickReloadAt = Long.MIN_VALUE / 2
    private var stall: Job? = null

    /** The channel started nearer to live than its playlist wants it to stay. */
    private var easesBack = false
    private var easing: Job? = null
    private var loadControl: LiveLoadControl? = null

    /** The viewer went elsewhere in the channel, and the picture isn't there yet. */
    private var seeking = false

    /** The player's own way back to live, which is no seek of the viewer. */
    private var reloading = false

    /** Remote buttons on TV; on a phone, the system's own controls in Picture in Picture. */
    internal fun connectRemote(context: Context) {
        if (mediaSession == null) {
            // A stream has nothing before or after it, so the system gets no buttons for that.
            val stream = object : ForwardingPlayer(player(context)) {
                override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon()
                    .removeAll(
                        Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                        Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    ).build()

                override fun isCommandAvailable(command: Int) = availableCommands.contains(command)
            }
            mediaSession = MediaSession.Builder(context.applicationContext, stream)
                .setId(UUID.randomUUID().toString())
                .setCallback(mediaButtons)
                .build()
        }
    }

    private var services = emptyList<String>()
    private val captionChoices = MutableStateFlow<List<LiveTrack>>(emptyList())
    val captions = captionChoices.asStateFlow()

    // Only offer caption services that the source advertised and Media3 can actually render.
    private fun updateCaptions(player: ExoPlayer, tracks: Tracks) {
        if (player !== engine) return
        val groups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT && it.isSupported }
        val choices = groups.flatMap { group ->
            (0 until group.length).mapNotNull { index ->
                if (!group.isTrackSupported(index)) return@mapNotNull null
                val format = group.getTrackFormat(index)
                val advertised = services.any { name ->
                    name.equals(format.label, true) || name.equals("CC${format.accessibilityChannel}", true) ||
                        name.equals("SERVICE${format.accessibilityChannel}", true)
                } || (services.size == 1 && groups.size == 1 && group.length == 1)
                if (!advertised) return@mapNotNull null
                group.isTrackSelected(index) to {
                    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
                        .build()
                }
            }
        }
        captionChoices.value = if (choices.isEmpty()) emptyList() else listOf(
            LiveTrack(captionLabel(0), choices.none { it.first }) { disableCaptions(player) },
        ) + choices.mapIndexed { index, (selected, select) -> LiveTrack(captionLabel(index + 1), selected, select) }
    }

    /** 0 is off. Service names such as CC1 mean nothing to a viewer, and none of them says which language it is. */
    private var captionLabel: (Int) -> String = { "" }

    private fun disableCaptions(player: ExoPlayer) {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
    }

    fun player(context: Context): ExoPlayer = engine ?: build(context, LiveLoadControl { session.lastStallAt }.also { loadControl = it })

    private fun build(context: Context, holds: LiveLoadControl) = ExoPlayer.Builder(context.applicationContext)
        // Live delivery is anonymous. Keep the saved server's TLS policy for every HLS read.
        .setMediaSourceFactory(HlsMediaSource.Factory(transport))
        .setLoadControl(holds)
        .setAudioAttributes(AudioAttributes.DEFAULT, true)
        .setHandleAudioBecomingNoisy(true)
        .build().also { player ->
            engine = player
            // The texts, not the context: this player outlives the activity.
            val off = context.getString(R.string.player_tracks_subtitlesOff)
            val first = context.getString(R.string.tv_live_captions_first)
            val numbered = context.getString(R.string.tv_live_captions_numbered)
            captionLabel = { number ->
                when (number) {
                    0 -> off
                    1 -> first
                    else -> numbered.format(LocaleFormat.integer(number))
                }
            }
            disableCaptions(player)
            player.addListener(object : Player.Listener {
                override fun onTracksChanged(tracks: Tracks) = updateCaptions(player, tracks)

                override fun onVideoSizeChanged(size: VideoSize) {
                    videoSize = size
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    when (playbackState) {
                        Player.STATE_READY -> {
                            stall?.cancel()
                            started = true
                            if (easesBack) easeBack(player)
                            seeking = false
                            session.pictureStarted()
                        }
                        Player.STATE_BUFFERING -> {
                            if (started && !seeking && player.playWhenReady) session.stallBegan()
                            watchForStall(player)
                        }
                        Player.STATE_ENDED -> session.pictureBroke()
                    }
                    publish()
                }

                override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
                    if (reason != Player.DISCONTINUITY_REASON_SEEK || reloading) return
                    seeking = true
                    session.stallEnded()
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    session.setPaused(!playWhenReady)
                    if (playWhenReady) resumed(player) else stall?.cancel()
                    publish()
                }

                override fun onRenderedFirstFrame() = session.frameShown()

                override fun onPlayerError(error: PlaybackException) {
                    val code = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
                    val retired = code == 410 || error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
                    val now = SystemClock.elapsedRealtime()
                    when {
                        // The place is kept for the viewer, who asks for the picture by resuming.
                        !player.playWhenReady -> brokeWhilePaused = true
                        session.failedBeforeFrame() -> Unit
                        // A retired media playlist needs a fresh master, not a second session.
                        retired && now - quickReloadAt > QUICK_RELOAD_MS -> {
                            quickReloadAt = now
                            // Only a pause leaves a viewer that far behind. A long stall gets no notice about one.
                            if (code != 410 && behind) movedToLive = MovedToLive.PausedTooLong
                            reloading = true
                            player.seekToDefaultPosition()
                            player.prepare()
                            reloading = false
                        }
                        else -> session.pictureBroke()
                    }
                }
            })
        }

    private fun resumed(player: ExoPlayer) {
        if (player.mediaItemCount == 0) return
        if (brokeWhilePaused) {
            brokeWhilePaused = false
            if (session.failedBeforeFrame()) return
            player.prepare()
        }
        if (started) {
            if (timeshiftSeconds == 0) player.seekToDefaultPosition() else behind = true
        }
        if (player.playbackState == Player.STATE_BUFFERING) watchForStall(player)
    }

    /**
     * A channel that starts on its first part has little loaded. It plays a little slower until it is as far
     * behind live as the playlist wants it. Media3 does so by itself only where the playlist has dates.
     */
    private fun easeBack(player: ExoPlayer) {
        easesBack = false
        easing = viewModelScope.launch {
            player.setPlaybackSpeed(EASING_SPEED)
            // A pause ends it too, or leaves less to do: live goes on meanwhile.
            do delay(EASING_CHECK_MS) while (isTooCloseToLive(player))
            stopEasing()
        }
    }

    /** By what the playlist says of all players. The point it gives this one to start at is nearer to live. */
    private fun isTooCloseToLive(player: ExoPlayer): Boolean {
        val playlist = (player.currentManifest as? HlsManifest)?.mediaPlaylist ?: return false
        val control = playlist.serverControl
        val wantedUs = listOf(control.partHoldBackUs, control.holdBackUs).firstOrNull { it != C.TIME_UNSET } ?: return false
        return Util.usToMs(playlist.durationUs - wantedUs) < player.currentPosition
    }

    private fun stopEasing() {
        easing?.cancel()
        easing = null
        engine?.setPlaybackSpeed(1f)
    }

    /** A connection that went quiet gives no error for half a minute, so standing still is timed here. */
    private fun watchForStall(player: ExoPlayer) {
        stall?.cancel()
        if (!player.playWhenReady) return
        val from = SystemClock.elapsedRealtime()
        stall = viewModelScope.launch {
            if (started) {
                standingStill(from, STALL_SHOWN_MS)
                session.pictureStalled()
                standingStill(from, STALL_BROKE_MS)
            } else {
                delay(LOAD_LIMIT_MS)
            }
            // A decoder can hang without an error, so a picture that never came counts as one.
            if (!session.failedBeforeFrame()) session.pictureBroke()
        }
    }

    /** Returns once the picture stands still for [ms] since [from], not counting what it is only held for. */
    private suspend fun standingStill(from: Long, ms: Long) {
        while (true) {
            val since = loadControl?.standsStillSince(from) ?: from
            val left = since + ms - SystemClock.elapsedRealtime()
            if (left <= 0) return
            delay(left.coerceAtMost(STALL_CHECK_MS))
        }
    }

    private fun publish() {
        val player = engine
        // What is buffered plays on while a session that ended is replaced. The trouble shows when the picture stops.
        val current = session.state.let {
            if (it is LiveSessionState.Recovering && player?.isPlaying == true) LiveSessionState.Playing(it.channelId) else it
        }
        status.value = StreamStatus(
            loading = when (current) {
                is LiveSessionState.Playing -> player?.playbackState == Player.STATE_BUFFERING
                is LiveSessionState.Stopped -> false
                else -> true
            },
            failed = current is LiveSessionState.Stopped,
            paused = player?.playWhenReady == false,
            behind = behind,
            tuning = current is LiveSessionState.Tuning || current == LiveSessionState.Idle,
            live = current,
        )
        liveActivity.report(
            this,
            opensOrPlays = !status.value.paused && current != LiveSessionState.Idle && current !is LiveSessionState.Stopped,
        )
    }

    fun tune(api: LiveTvV2Api, id: String, context: Context, canGoBack: Boolean, startPaused: Boolean = false) {
        output = WeakReference(context)
        val player = player(context)
        if (session.state.channelId == id && session.state !is LiveSessionState.Stopped) return
        player.stop()
        player.clearMediaItems()
        services = emptyList()
        captionChoices.value = emptyList()
        disableCaptions(player)
        // The session first: to it, a paused player that is let go would be Play on the channel before.
        session.watch(id, canGoBack, startPaused) { api.streamClient() }
        begin(player, play = !startPaused)
    }

    fun retry(context: Context) {
        output = WeakReference(context)
        val player = player(context)
        session.retry()
        begin(player, play = true)
    }

    // Each tune starts with autoplay. A pause before the playlist arrives must survive prepare().
    private fun begin(player: ExoPlayer, play: Boolean) {
        brokeWhilePaused = false
        movedToLive = null
        behind = false
        started = false
        seeking = false
        player.playWhenReady = play
    }

    internal fun networkReturned() = session.networkReturned()

    internal fun sessionEnded(id: String) = session.sessionEnded(id)

    fun toggle() {
        val player = engine ?: return
        player.playWhenReady = !player.playWhenReady
    }

    /**
     * Moves by [seconds] within what the channel keeps. Returns what stopped the move short, or null.
     * The live end counts as reached a little before it: the picture there is always some seconds old.
     */
    fun skip(seconds: Double): LiveSkipLimit? {
        val player = engine ?: return null
        val window = Timeline.Window()
        if (timeshiftSeconds == 0 || player.currentTimeline.isEmpty) return LiveSkipLimit.Unavailable
        player.currentTimeline.getWindow(player.currentMediaItemIndex, window)
        if (!window.isSeekable) return LiveSkipLimit.Unavailable
        val from = player.currentPosition
        val target = from + (seconds * 1_000).toLong()
        val live = window.defaultPositionMs
        if (seconds > 0 && target >= live - LIVE_EDGE_MS) {
            if (from < live - LIVE_EDGE_MS) goLive()
            return LiveSkipLimit.Live
        }
        // The oldest moment leaves the playlist while the viewer looks at it.
        if (seconds < 0 && from <= OLDEST_MS) return LiveSkipLimit.Oldest
        player.seekTo(target.coerceAtLeast(OLDEST_MS / 2))
        behind = true
        publish()
        return if (target < OLDEST_MS / 2) LiveSkipLimit.Oldest else null
    }

    fun goLive() {
        val player = engine ?: return
        player.seekToDefaultPosition()
        player.play()
        behind = false
        publish()
    }

    /** [keepReason]: the app may come back, and a channel that had stopped then still says why. */
    fun stop(keepReason: Boolean = false) {
        stall?.cancel()
        stopEasing()
        if (!keepReason || session.state !is LiveSessionState.Stopped) session.leave()
        mediaSession?.release()
        mediaSession = null
        engine?.release()
        engine = null
        loadControl = null
        videoSize = VideoSize.UNKNOWN
        services = emptyList()
        captionChoices.value = emptyList()
    }

    override fun onCleared() = stop()

    private companion object {
        const val QUICK_RELOAD_MS = 30_000L
        const val LIVE_EDGE_MS = 5_000L
        const val OLDEST_MS = 10_000L
        const val STALL_BROKE_MS = 12_000L

        /** What is loaded during a stall can move its limits. */
        const val STALL_CHECK_MS = 250L

        /** How long a playlist may take to show its first picture. */
        const val LOAD_LIMIT_MS = 20_000L
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun StreamVideo(player: LiveStreamPlayer, modifier: Modifier = Modifier) {
    val reach = rememberUpdatedState(LocalLiveControlsReachPx.current)
    fun placeCaptions(view: PlayerView) {
        val captions = view.subtitleView ?: return
        // Live captions are drawn inside the content frame, which may already clear the controls.
        val frame = captions.parent as android.view.View
        captions.keepAbove(reach.value - (view.height - frame.top - captions.bottom))
    }
    val engine = player.engine ?: return
    // A view keeps its surface through every resize. Another player gets a view of its own.
    key(engine) {
        AndroidView(
            modifier = modifier,
            factory = { context ->
                PlayerView(context).apply {
                    useController = false
                    isFocusable = false
                    isClickable = false
                    // A picture that is being brought back stays under the message about it.
                    setKeepContentOnPlayerReset(true)
                    this.player = engine
                    subtitleView?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> placeCaptions(this) }
                }
            },
            onRelease = { it.player = null },
            update = ::placeCaptions,
        )
    }
}

/**
 * Keeps every caption above the lowest [coveredPx] of this view. Broadcast
 * captions name their line on the screen, counted from an edge, so only a
 * smaller screen moves them. The letters keep the size they have without it.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun SubtitleView.keepAbove(coveredPx: Int) {
    if (height <= 0) return
    val covered = coveredPx.coerceIn(0, height / 2)
    setPadding(0, 0, 0, covered)
    val viewers = context.getSystemService(CaptioningManager::class.java)?.takeIf { it.isEnabled }?.fontScale ?: 1f
    setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * viewers * height / (height - covered))
}

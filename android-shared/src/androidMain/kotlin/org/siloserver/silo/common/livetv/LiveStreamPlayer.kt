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
import androidx.media3.common.Format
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.player.PlaybackStatsContext
import org.siloserver.silo.common.player.PlayerStatsSnapshot
import org.siloserver.silo.common.player.probe.LiveStreamActivity
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.LiveTvV2Api
import org.siloserver.silo.network.apiv2.TvStreamApi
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
    /** A live channel only: its first frame is on the screen, or it can be heard where there is no picture. */
    val started: Boolean = false,
) {
    /** The channel plays or is paused: not on its way, not coming back and not stopped. */
    val hasPicture: Boolean get() = !tuning && !failed && !recovering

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

/** Why a skip went nowhere. */
enum class LiveSkipLimit { Live, Unavailable }

/**
 * The part of a channel the viewer can move through, on its player's own time line, in seconds.
 * Apple TV's `LiveTVRewind`.
 */
data class LiveSpan(
    /** The oldest moment there still is. */
    val start: Double,
    /** Where the viewer would be had they not paused or rewound. */
    val live: Double,
    val position: Double,
    /** How close to [start] the viewer can go: the oldest moment leaves while they look at it. */
    val room: Double = 0.0,
    /** Further behind than this is worth a "Go to live". */
    val lag: Double = AT_LIVE,
) {
    val earliest: Double get() = (start + room).coerceAtMost(live)
    val behind: Double get() = (live - position).coerceAtLeast(0.0)
    val isBehind: Boolean get() = behind > lag

    fun clamped(seconds: Double): Double = seconds.coerceIn(earliest, live)

    /** Why there is nowhere left to go that way. Part of the way is still a move. */
    fun limit(seconds: Double): LiveSkipLimit? =
        if (seconds > 0) LiveSkipLimit.Live.takeIf { behind <= AT_LIVE }
        else LiveSkipLimit.Unavailable.takeIf { position - earliest < 1 }

    companion object {
        /** Closer to live than this is live. */
        const val AT_LIVE = 5.0

        /** A scheduled channel's stream starts some seconds late by itself, and one skip back is still live. */
        const val SCHEDULED_LAG = 20.0
    }
}

/** A sound track of a live channel. The app that shows it names it. */
class LiveAudioTrack(val format: Format, val selected: Boolean, val select: () -> Unit)

/**
 * Where live channels end their sessions. It outlives their players, and a change of login waits for it: a stop
 * sent with the next login is refused, and the session would go on holding its stream.
 *
 * It also knows which session belongs to which viewing. Only the server's answer to its stop, or that it is gone,
 * ends one.
 */
class LiveStreamCleanup(private val now: () -> Long = SystemClock::elapsedRealtime) {
    private val ends = SupervisorJob()
    internal val scope = CoroutineScope(ends + Dispatchers.Main.immediate)

    /** [stop] is under way. [lostAt]: the last stop, or the start, got no answer that says what became of the session. */
    private data class Stream(
        val viewing: String?,
        val stop: Job? = null,
        val lostAt: Long? = null,
        val connection: TvStreamApi? = null,
    ) {
        /** Its channel has not let go of it. */
        val inUse get() = stop == null && lostAt == null
    }

    /** By session, or by the start that has yet to name one. */
    private val streams = MutableStateFlow<Map<String, Stream>>(emptyMap())

    /** Emits when a session begins or ends. */
    internal val changes: Flow<*> get() = streams

    internal val ledger = object : LiveStreamLedger {
        override fun starts(attempt: String, viewing: String?) = streams.update { it + (attempt to Stream(viewing)) }

        override fun answered(attempt: String, session: String?) = streams.update { all ->
            val stream = all[attempt]
            if (stream == null) all else all - attempt + listOfNotNull(session?.let { it to Stream(stream.viewing) })
        }

        override fun unanswered(attempt: String) = change(attempt) { it.copy(lostAt = now()) }

        override fun ended(session: String) = streams.update { it - session }
    }

    private fun change(id: String, change: (Stream) -> Stream) = streams.update { all -> all[id]?.let { all + (id to change(it)) } ?: all }

    internal suspend fun stop(connection: TvStreamApi, id: String) {
        val attempt = Job()
        streams.update { it + (id to (it[id] ?: Stream(viewing = null)).copy(stop = attempt)) }
        try {
            val answer = connection.stop(id)
            if (answer is ApiResult.Success || answer is ApiResult.Error && answer.code in SESSION_GONE) ledger.ended(id)
        } finally {
            change(id) { it.copy(stop = null, lostAt = it.lostAt ?: now(), connection = connection) }
            attempt.complete()
        }
    }

    /** The channel goes on under another viewing. */
    internal fun renamed(from: String, to: String) =
        streams.update { all -> all.mapValues { (_, it) -> if (it.viewing == from && it.inUse) it.copy(viewing = to) else it } }

    private fun forgetExpired() = streams.update { all -> all.filterValues { it.lostAt == null || now() - it.lostAt < SESSION_EXPIRES_MS } }

    internal fun isOpen(viewing: String): Boolean {
        forgetExpired()
        return streams.value.values.any { it.viewing == viewing }
    }

    internal fun isInUse(viewing: String) = streams.value.values.any { it.viewing == viewing && it.inUse }

    /** Waits for the stops of [viewing] that are on their way, and sends those again that got no answer. */
    internal suspend fun release(viewing: String) = finish { it.viewing == viewing }

    private suspend fun finish(isMeant: (Stream) -> Boolean) {
        forgetExpired()
        for ((id, stream) in streams.value.filterValues(isMeant)) {
            stream.stop?.join()
            val lost = streams.value[id] ?: continue
            if (lost.lostAt != null && lost.connection != null) stop(lost.connection, id)
        }
    }

    /** Returns once every stop asked for so far is over: true when the server answered them all. */
    suspend fun settled(): Boolean {
        ends.children.toList().joinAll()
        finish { !it.inUse }
        return streams.value.values.all { it.inUse }
    }

    companion object {
        /** A start that is given up can take 35 seconds to answer, and its session is stopped after that. */
        const val LIMIT_MS = 50_000L

        /** The server ends a session nobody has reported on for as long. */
        internal const val SESSION_EXPIRES_MS = 90_000L
        private val SESSION_GONE = setOf(404, 410)
    }
}

/** One live player per Live TV destination. Resizing its surface never opens another session. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class LiveStreamPlayer(
    private val transport: HttpDataSource.Factory,
    /** Speed tests wait while a channel opens or plays: one would take the bandwidth the picture needs. */
    private val liveActivity: LiveStreamActivity = LiveStreamActivity(),
    private val cleanup: LiveStreamCleanup = LiveStreamCleanup(),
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
        cleanup = cleanup.scope,
        ledger = cleanup.ledger,
        end = cleanup::stop,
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
    private var startSeen = false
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

    /** The viewer's other devices. While they play along, Play and Pause are for all of them. */
    internal var rooms: LiveRooms? = null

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

                override fun play() {
                    if (rooms?.setRooms(playing = true) != true) super.play()
                }

                override fun pause() {
                    if (rooms?.setRooms(playing = false) != true) super.pause()
                }

                override fun setPlayWhenReady(playWhenReady: Boolean) {
                    if (rooms?.setRooms(playWhenReady) != true) super.setPlayWhenReady(playWhenReady)
                }

                // Rooms that play together stay at live.
                private fun alone(seek: () -> Unit) { if (rooms?.grouped != true) seek() }

                override fun seekTo(positionMs: Long) = alone { super.seekTo(positionMs) }
                override fun seekTo(mediaItemIndex: Int, positionMs: Long) = alone { super.seekTo(mediaItemIndex, positionMs) }
                override fun seekBack() = alone { super.seekBack() }
                override fun seekForward() = alone { super.seekForward() }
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
                override fun onTracksChanged(tracks: Tracks) {
                    updateCaptions(player, tracks)
                    updateAudio(player, tracks)
                }

                override fun onVideoSizeChanged(size: VideoSize) {
                    videoSize = size
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    when (playbackState) {
                        Player.STATE_READY -> {
                            stall?.cancel()
                            started = true
                            soundStarted(player)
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

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    soundStarted(player)
                    publish()
                }

                override fun onRenderedFirstFrame() {
                    session.frameShown()
                    startSeen = true
                    publish()
                }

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

    /** A channel of sound alone never renders a frame. It is there once it plays, and not while it is paused. */
    private fun soundStarted(player: ExoPlayer) {
        if (player.isPlaying && !player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) startSeen = true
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
            started = startSeen,
        )
        liveActivity.report(
            this,
            opensOrPlays = !status.value.paused && current != LiveSessionState.Idle && current !is LiveSessionState.Stopped,
        )
    }

    /** [clear] holds the start until nothing else plays. False from it refuses the channel. */
    fun tune(
        api: LiveTvV2Api,
        id: String,
        context: Context,
        canGoBack: Boolean,
        startPaused: Boolean = false,
        /** What the other devices know this channel by, now. */
        viewing: () -> String? = { null },
        clear: suspend () -> Boolean = { true },
    ) {
        output = WeakReference(context)
        val player = player(context)
        if (session.state.channelId == id && session.state !is LiveSessionState.Stopped && !session.isHeld) return
        player.stop()
        player.clearMediaItems()
        services = emptyList()
        captionChoices.value = emptyList()
        audioChoices.value = emptyList()
        liveAnchor = null
        disableCaptions(player)
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_AUDIO).build()
        // The session first: to it, a paused player that is let go would be Play on the channel before.
        session.watch(id, canGoBack, startPaused, viewing) { if (clear()) api.streamClient() else null }
        begin(player, play = !startPaused)
    }

    /** Stops a channel that opens, and keeps the session of the one before it. [tune] says which of them comes. */
    internal fun hold() = session.hold()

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
        startSeen = false
        seeking = false
        player.playWhenReady = play
    }

    internal fun networkReturned() = session.networkReturned()

    internal fun sessionEnded(id: String) = session.sessionEnded(id)

    fun toggle() {
        val player = engine ?: return
        player.playWhenReady = !player.playWhenReady
    }

    /** False without a player, as before a channel is tuned. */
    fun setPlaying(playing: Boolean): Boolean {
        val player = engine ?: return false
        player.playWhenReady = playing
        return true
    }

    /** The player's own level, from 0 to 1. Null without a player. */
    var volume: Float?
        get() = engine?.volume
        set(value) {
            if (value != null) engine?.volume = value.coerceIn(0f, 1f)
        }

    /** Live moves on in jumps, a segment at a time, so between them it is counted. */
    private var liveAnchor: Pair<Double, Long>? = null

    /** How far this channel can be rewound and where the viewer is, or null when it can't be. */
    fun span(): LiveSpan? {
        val player = engine ?: return null
        val window = window(player) ?: return null
        // A window slides along its period, which stands still.
        val from = window.positionInFirstPeriodMs / 1_000.0
        val end = from + window.defaultPositionMs / 1_000.0
        val now = SystemClock.elapsedRealtime()
        val counted = liveAnchor?.let { (at, since) -> at + (now - since) / 1_000.0 }
        val live = counted?.takeIf { it >= end && it - end < LIVE_DRIFT_SECONDS } ?: end
        liveAnchor = live to now
        val atLive = !behind && player.playWhenReady
        return LiveSpan(
            start = from,
            live = live,
            position = if (atLive) live else (from + player.currentPosition / 1_000.0).coerceAtMost(live),
            room = OLDEST_MS / 1_000.0,
        )
    }

    /** As the player's own position has it. 0 where the channel can't be rewound, or nothing says. */
    internal fun secondsBehind(): Double {
        val player = engine ?: return 0.0
        val window = window(player) ?: return 0.0
        return (window.defaultPositionMs - player.currentPosition) / 1_000.0
    }

    private fun window(player: ExoPlayer): Timeline.Window? {
        if (timeshiftSeconds == 0 || player.currentTimeline.isEmpty) return null
        return Timeline.Window().also { player.currentTimeline.getWindow(player.currentMediaItemIndex, it) }.takeIf { it.isSeekable }
    }

    /** Moves by [seconds] within what the channel keeps. Returns why it couldn't, or null. */
    fun skip(seconds: Double): LiveSkipLimit? {
        if (engine == null) return null
        val span = span()?.takeUnless { rooms?.grouped == true } ?: return LiveSkipLimit.Unavailable
        span.limit(seconds)?.let { return it }
        // A short step back from live is no way to live, however near it stays.
        if (seconds > 0) seekTo(span.position + seconds) else moveTo(span.position + seconds, span)
        return null
    }

    /**
     * Goes to a place on [span]'s time line. The end of it is live, which counts as reached a little before
     * it: the picture there is always some seconds old. A paused channel stays paused.
     */
    fun seekTo(seconds: Double) {
        val span = span()?.takeUnless { rooms?.grouped == true } ?: return
        if (seconds >= span.live - LiveSpan.AT_LIVE) moveToLive() else moveTo(seconds, span)
    }

    private fun moveTo(seconds: Double, span: LiveSpan) {
        val player = engine ?: return
        player.seekTo(((span.clamped(seconds) - span.start) * 1_000).toLong())
        behind = true
        publish()
    }

    /** How the picture fills the screen, as `AspectRatioFrameLayout` names it. */
    var resizeMode by mutableStateOf(0)

    private val audioChoices = MutableStateFlow<List<LiveAudioTrack>>(emptyList())
    val audio = audioChoices.asStateFlow()

    private fun updateAudio(player: ExoPlayer, tracks: Tracks) {
        if (player !== engine) return
        audioChoices.value = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.flatMap { group ->
            (0 until group.length).filter(group::isTrackSupported).map { index ->
                LiveAudioTrack(group.getTrackFormat(index), group.isTrackSelected(index)) {
                    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
                        .build()
                }
            }
        }
    }

    /** What reaches the screen now, or null without a picture. */
    fun stats(): Pair<PlayerStatsSnapshot, PlaybackStatsContext>? {
        val player = engine ?: return null
        val video = player.videoFormat
        val audio = player.audioFormat
        if (video == null && audio == null) return null
        return PlayerStatsSnapshot(
            videoCodec = video?.codecs ?: video?.sampleMimeType,
            videoMimeType = video?.sampleMimeType,
            videoWidth = video?.width?.takeIf { it > 0 },
            videoHeight = video?.height?.takeIf { it > 0 },
            resolution = video?.takeIf { it.width > 0 && it.height > 0 }?.let { "${it.width}x${it.height}" },
            frameRate = video?.frameRate?.takeIf { it > 0 },
            audioCodec = audio?.codecs ?: audio?.sampleMimeType,
            audioChannels = audio?.channelCount?.takeIf { it > 0 },
            droppedFrames = player.videoDecoderCounters?.droppedBufferCount ?: 0,
        ) to PlaybackStatsContext(
            isPlaying = player.isPlaying,
            isPaused = !player.playWhenReady,
            bufferedAheadSeconds = player.totalBufferedDuration / 1_000.0,
        )
    }

    /** The sleep timer ran out. */
    fun pause() {
        engine?.playWhenReady = false
    }

    /** False without a player, as before a channel is tuned. */
    fun goLive(): Boolean {
        val player = engine ?: return false
        moveToLive()
        player.play()
        return true
    }

    private fun moveToLive() {
        engine?.seekToDefaultPosition()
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
        audioChoices.value = emptyList()
        liveAnchor = null
    }

    override fun onCleared() = stop()

    private companion object {
        const val QUICK_RELOAD_MS = 30_000L
        const val OLDEST_MS = 10_000L

        /** Further ahead of the playlist than this, the count is wrong and starts again. */
        const val LIVE_DRIFT_SECONDS = 20.0
        const val STALL_BROKE_MS = 12_000L

        /** What is loaded during a stall can move its limits. */
        const val STALL_CHECK_MS = 250L

        /** How long a playlist may take to show its first picture. */
        const val LOAD_LIMIT_MS = 20_000L
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun StreamVideo(
    player: LiveStreamPlayer,
    modifier: Modifier = Modifier,
    /** How far up the picture the controls can push captions. */
    maxLift: Float = CAPTION_LIFT,
) {
    val reach = rememberUpdatedState(LocalLiveControlsReachPx.current)
    fun placeCaptions(view: PlayerView) {
        val captions = view.subtitleView ?: return
        // Live captions are drawn inside the content frame, which may already clear the controls.
        val frame = captions.parent as android.view.View
        captions.keepAbove(reach.value - (view.height - frame.top - captions.bottom), maxLift)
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
            update = {
                it.resizeMode = player.resizeMode
                placeCaptions(it)
            },
        )
    }
}

/** Captions keep half of the picture, whatever covers the rest. */
const val CAPTION_LIFT = 0.5f

/** On a TV the controls reach past the middle while a row is open. */
const val TV_CAPTION_LIFT = 0.75f

/**
 * Keeps every caption above the lowest [coveredPx] of this view. Broadcast
 * captions name their line on the screen, counted from an edge, so only a
 * smaller screen moves them. The letters keep the size they have without it.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun SubtitleView.keepAbove(coveredPx: Int, maxLift: Float = CAPTION_LIFT) {
    if (height <= 0) return
    val covered = coveredPx.coerceIn(0, (height * maxLift).toInt())
    setPadding(0, 0, 0, covered)
    val viewers = context.getSystemService(CaptioningManager::class.java)?.takeIf { it.isEnabled }?.fontScale ?: 1f
    setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * viewers * height / (height - covered))
}

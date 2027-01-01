package org.siloserver.silo.android.cast

import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Looper
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.siloserver.silo.common.settings.SeekIntervalStore
import org.siloserver.silo.model.settings.SeekIntervalPair
import org.siloserver.silo.cast.SiloCastPlaybackState
import org.siloserver.silo.common.player.SiloMediaSessionBitmapLoader
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.common.R as CommonR
import kotlin.math.roundToLong

/**
 * Publishes Silo Remote Control as an Android Media3 session. The player is a
 * projection of the TV's state: system play/pause/seek/next commands are sent
 * over SiloCast and incoming TV state invalidates the Media3 timeline.
 *
 * Keeping this session in a MediaSessionService also gives an engaged remote
 * session a foreground-service lifetime while the TV is playing, so swiping
 * away the phone UI does not immediately tear down the control socket.
 */
@UnstableApi
class SiloCastMediaSessionService : MediaSessionService() {
    private val controller: SiloCastController by inject()
    private val catalogRepository: CatalogRepository by inject()
    private val liveTvStore: LiveTvStore by inject()
    private val serverRegistry: ServerRegistry by inject()
    private val spoilerStore: org.siloserver.silo.common.settings.EpisodeSpoilerStore by inject()
    private val seekIntervalStore: SeekIntervalStore by inject()

    private lateinit var player: SiloCastRemotePlayer
    private var mediaSession: MediaSession? = null
    private var mediaSessionBitmapLoader: SiloMediaSessionBitmapLoader? = null
    private lateinit var scope: CoroutineScope

    /** A start reached this service. One that stops before that still owes the system a notification, and it ends the app. */
    private var isStarted = false
    private var stateJob: Job? = null
    private var artworkJob: Job? = null
    private var seekIntervalJob: Job? = null
    private var artworkContentId: String? = null
    private var artworkUrl: String? = null

    override fun onCreate() {
        super.onCreate()
        // The local player's SiloPlaybackService can run in this process at the
        // same time: it outlives the player screen, and a download plays on the
        // phone while a TV is playing. Media3 refuses a second session with the
        // same id, and both services would otherwise post their media
        // notification under Media3's default id, each replacing the other's.
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setNotificationId(NOTIFICATION_ID)
                .build(),
        )
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        player = SiloCastRemotePlayer(Looper.getMainLooper(), controller) { tv -> getString(CommonR.string.cast_playingOn, tv) }
        val bitmapLoader = SiloMediaSessionBitmapLoader(this)
        mediaSessionBitmapLoader = bitmapLoader
        mediaSession = MediaSession.Builder(this, player)
            .setId(SESSION_ID)
            .setBitmapLoader(bitmapLoader)
            .build()
            .also(::addSession)

        stateJob = scope.launch {
            controller.state.collect { state ->
                val playback = state.playbackState
                player.update(
                    playback = playback,
                    targetName = state.connectedTarget?.name,
                    artworkUrl = artworkUrl.takeIf { playback?.artworkKey == artworkContentId },
                )
                if (isStarted && playback?.isIdle != false) pauseAllPlayersAndStopSelf()
            }
        }
        // Notification / headset seek increments follow the profile-wide video
        // intervals live; a server without them keeps the fixed 10s/30s.
        seekIntervalJob = scope.launch {
            seekIntervalStore.state.collect { state ->
                player.updateSeekIntervals(state.video(SiloCastRemotePlayer.LEGACY_SEEK_INTERVALS))
            }
        }
        artworkJob = scope.launch {
            kotlinx.coroutines.flow.combine(
                controller.state, spoilerStore.state, serverRegistry.activeEntry,
            ) { remote, spoilers, viewer ->
                // What this phone may read of it belongs to the profile here, not to the TV's.
                Triple(remote.playbackState?.artworkKey, spoilers.prefs, viewer?.let { Triple(it.id, it.accountId, it.profileId) })
            }
                .distinctUntilChanged()
                .collectLatest { (key, prefs) ->
                    artworkContentId = key
                    artworkUrl = null
                    player.updateArtwork(key, artworkUrl = null)
                    if (key.isNullOrBlank()) return@collectLatest
                    fun show(artwork: SiloCastArtwork) {
                        if (artworkContentId != key) return
                        // Wide backdrop is intentional for Android's wide
                        // system media canvas; the poster is only a fallback.
                        artworkUrl = artwork.backdropUrl ?: artwork.posterUrl ?: artwork.channel?.logoUrl
                        player.updateArtwork(key, artworkUrl)
                    }

                    val playing = controller.state.value.playbackState
                    val contentId = playing?.contentId
                    val channel = playing?.channel
                    val title = if (contentId.isNullOrBlank()) null else resolveCastArtwork(catalogRepository, contentId, prefs)
                    if (channel != null) liveTvStore.followCastArtwork(channel.id) { show(it.withTitle(title)) }
                    else if (title != null) show(title)
                }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        isStarted = true
        if (controller.state.value.playbackState?.isIdle != false) {
            passThroughForeground()
            pauseAllPlayersAndStopSelf()
        }
        return START_NOT_STICKY
    }

    /**
     * What plays can end within a moment of its start. Media3's request for the foreground then reaches the system
     * after this service has stopped, and starts it once more. The system ends the app if a service started that way
     * stops without having been in the foreground. Media3 stops its own services like this.
     */
    private fun passThroughForeground() {
        val channel = NotificationChannelCompat.Builder(
            DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW,
        ).setName(getString(DefaultMediaNotificationProvider.DEFAULT_CHANNEL_NAME_RESOURCE_ID)).build()
        NotificationManagerCompat.from(this).createNotificationChannel(channel)
        val notification = NotificationCompat.Builder(this, channel.id)
            .setSmallIcon(androidx.media3.session.R.drawable.media3_notification_small_icon)
            .build()
        // Refused to an app in the background that was started without such a request, and not needed then.
        runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Media3's default stops a paused session as soon as Recents dismisses
        // the Activity. Keep an active remote session for the foreground grace
        // window; once it is no longer foreground, the platform requires stop.
        val hasRemoteMedia = controller.state.value.playbackState?.isIdle == false
        if (!hasRemoteMedia || !isPlaybackOngoing()) {
            super.onTaskRemoved(rootIntent)
        }
    }

    override fun onDestroy() {
        stateJob?.cancel()
        artworkJob?.cancel()
        seekIntervalJob?.cancel()
        scope.cancel()
        mediaSession?.let { session ->
            removeSession(session)
            session.release()
        }
        mediaSession = null
        mediaSessionBitmapLoader?.close()
        mediaSessionBitmapLoader = null
        player.release()
        super.onDestroy()
    }

    private companion object {
        const val SESSION_ID = "silocast-remote"

        /** Not Media3's default 1001, which the local player's notification uses. */
        const val NOTIFICATION_ID = 1002
    }
}

/** What a picture belongs to: the title, and the channel it is on. */
private val SiloCastPlaybackState.artworkKey: String?
    get() = listOfNotNull(channel?.id, contentId?.takeIf(String::isNotBlank)).joinToString("/").ifEmpty { null }

@UnstableApi
internal class SiloCastRemotePlayer(
    looper: Looper,
    private val controller: SiloCastController,
    /** The session subtitle "Playing on <TV>" for a title without its own. */
    private val playingOn: (String) -> String,
) : SimpleBasePlayer(looper) {
    private var playback: SiloCastPlaybackState? = null
    private var targetName: String? = null
    private var artworkContentId: String? = null
    private var artworkUrl: String? = null
    private var seekIntervals: SeekIntervalPair = LEGACY_SEEK_INTERVALS

    fun updateSeekIntervals(intervals: SeekIntervalPair) {
        verifyApplicationThread()
        if (intervals == seekIntervals) return
        seekIntervals = intervals
        invalidateState()
    }

    fun update(
        playback: SiloCastPlaybackState?,
        targetName: String?,
        artworkUrl: String?,
    ) {
        verifyApplicationThread()
        this.playback = playback
        this.targetName = targetName
        this.artworkContentId = playback?.artworkKey
        this.artworkUrl = artworkUrl
        invalidateState()
    }

    fun updateArtwork(key: String?, artworkUrl: String?) {
        verifyApplicationThread()
        if (playback?.artworkKey != key) return
        artworkContentId = key
        this.artworkUrl = artworkUrl
        invalidateState()
    }

    override fun getState(): State {
        val remote = playback
        val contentId = remote?.artworkKey
            ?: return State.Builder()
                .setAvailableCommands(Player.Commands.Builder().add(Player.COMMAND_RELEASE).build())
                .setPlaybackState(Player.STATE_IDLE)
                .build()

        // A channel has no end to count down to.
        val durationMs = remote.duration
            .takeIf { it.isFinite() && it > 0.0 && remote.channel == null }
            ?.times(1000.0)
            ?.roundToLong()
            ?: C.TIME_UNSET
        val positionMs = controller.displayTime()
            .takeIf { it.isFinite() }
            ?.times(1000.0)
            ?.roundToLong()
            ?.coerceAtLeast(0L)
            ?.let { position ->
                if (durationMs == C.TIME_UNSET) position else position.coerceAtMost(durationMs)
            }
            ?: 0L
        val wantsToPlay = controller.isPlaying() || remote.isLoading || remote.isBuffering
        val playbackState = if (remote.isLoading || remote.isBuffering) {
            Player.STATE_BUFFERING
        } else {
            Player.STATE_READY
        }
        val metadata = MediaMetadata.Builder()
            .setTitle(remote.title)
            .setSubtitle(remote.subtitle ?: targetName?.let(playingOn))
            .setIsPlayable(true)
            .apply {
                remote.subtitle?.takeIf(String::isNotBlank)?.let { setArtist(it) }
                if (durationMs != C.TIME_UNSET) setDurationMs(durationMs)
                artworkUrl
                    ?.takeIf { artworkContentId == contentId && it.isNotBlank() }
                    ?.let { setArtworkUri(Uri.parse(it)) }
            }
            .build()
        val mediaItem = MediaItem.Builder()
            .setMediaId(contentId)
            .setMediaMetadata(metadata)
            .build()
        val itemData = MediaItemData.Builder(remote.sessionId ?: contentId)
            .setMediaItem(mediaItem)
            .setMediaMetadata(metadata)
            .setDurationUs(if (durationMs == C.TIME_UNSET) C.TIME_UNSET else durationMs * 1_000L)
            .setIsSeekable(durationMs != C.TIME_UNSET)
            .build()
        val commands = Player.Commands.Builder()
            .addAll(
                Player.COMMAND_STOP,
                Player.COMMAND_RELEASE,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_GET_METADATA,
            )
            .apply {
                if (remote.channel?.canPause != false) add(Player.COMMAND_PLAY_PAUSE)
                if (remote.channel == null) {
                    addAll(
                        Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                        Player.COMMAND_SEEK_BACK,
                        Player.COMMAND_SEEK_FORWARD,
                    )
                }
                if (remote.hasNextEpisode) add(Player.COMMAND_SEEK_TO_NEXT)
            }
            .build()

        return State.Builder()
            .setAvailableCommands(commands)
            .setPlaylist(listOf(itemData))
            .setCurrentMediaItemIndex(0)
            .setPlaybackState(playbackState)
            .setIsLoading(remote.isLoading || remote.isBuffering)
            .setPlayWhenReady(wantsToPlay, Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE)
            .setContentPositionMs(positionMs)
            .setSeekBackIncrementMs(seekIntervals.backMs)
            .setSeekForwardIncrementMs(seekIntervals.forwardMs)
            .setPlaybackParameters(
                PlaybackParameters(
                    remote.playbackSpeed.toFloat().takeIf { it.isFinite() && it > 0f } ?: 1f,
                ),
            )
            .build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        controller.setPlaying(playWhenReady)
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int,
    ): ListenableFuture<*> {
        if (seekCommand == Player.COMMAND_SEEK_TO_NEXT) {
            controller.playNext()
        } else if (positionMs != C.TIME_UNSET) {
            controller.seek(positionMs.coerceAtLeast(0L) / 1000.0)
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        controller.stopPlayback()
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> = Futures.immediateVoidFuture()

    companion object {
        /** Fixed increments used before the revision-9 profile setting. */
        val LEGACY_SEEK_INTERVALS = SeekIntervalPair(backSeconds = 10, forwardSeconds = 30)
    }
}

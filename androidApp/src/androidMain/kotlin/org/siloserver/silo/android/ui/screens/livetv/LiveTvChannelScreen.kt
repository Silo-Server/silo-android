package org.siloserver.silo.android.ui.screens.livetv

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.android.cast.SiloCastController
import org.siloserver.silo.android.cast.SiloCastPlay
import org.siloserver.silo.android.ui.navigation.LocalBottomChromeInset
import org.siloserver.silo.android.ui.navigation.Route
import org.siloserver.silo.android.ui.navigation.SoloPlayer
import org.siloserver.silo.android.ui.navigation.SoloPlayerWindow
import org.siloserver.silo.android.ui.screens.audiobook.LocalAudiobookSession
import org.siloserver.silo.android.ui.screens.cast.SiloCastReplaceDialog
import org.siloserver.silo.android.ui.screens.cast.SiloCastTargetPickerSheet
import org.siloserver.silo.android.ui.screens.player.MobileChannelPlayback
import org.siloserver.silo.android.ui.screens.player.PlayerScreen
import org.siloserver.silo.android.ui.screens.player.PlayerViewModel
import org.siloserver.silo.android.ui.screens.watchparty.WatchPartySoloGuardDialog
import org.siloserver.silo.android.ui.screens.watchparty.rememberWatchPartySoloGuard
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.livetv.LivePictureInPicture
import org.siloserver.silo.common.livetv.ChannelReleases
import org.siloserver.silo.common.livetv.LiveStreamPlayer
import org.siloserver.silo.common.livetv.LiveTrack
import org.siloserver.silo.common.livetv.LiveTvFormat
import org.siloserver.silo.common.livetv.LiveViewer
import org.siloserver.silo.common.livetv.LiveViewerLayout
import org.siloserver.silo.common.livetv.ReportScheduledPause
import org.siloserver.silo.common.livetv.ScheduledChannelWaiting
import org.siloserver.silo.common.livetv.StreamStatus
import org.siloserver.silo.common.livetv.TrackPlayback
import org.siloserver.silo.common.livetv.rememberLiveRooms
import org.siloserver.silo.common.pip.SiloPictureInPictureCoordinator
import org.siloserver.silo.common.player.video.ChannelPlaybackContext
import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.livetv.ChannelPhase
import org.siloserver.silo.livetv.ChannelPlay
import org.siloserver.silo.livetv.GuideView
import org.siloserver.silo.model.livetv.TvHomeRow
import org.siloserver.silo.viewmodel.GuideFilter
import org.siloserver.silo.viewmodel.LiveTvChannelViewModel
import org.siloserver.silo.viewmodel.LiveTvGuideViewModel

/**
 * Holds the view model store of the one player a channel has mounted. Each
 * program of a channel gets a new player, a new view model and a new playback
 * session; clearing the store of the one before stops its session. Scoped to
 * the channel screen's back-stack entry, so a rotation keeps the player.
 */
internal class ChannelPlayerStores : ViewModel() {
    private val stores = LinkedHashMap<String, ViewModelStore>()

    /** The store of the player mounted for [key]. Asking changes nothing else, so composition may ask. */
    fun storeFor(key: String): ViewModelStore = stores.getOrPut(key) { ViewModelStore() }

    /**
     * Clears the store of every player but [key]'s, which stops their
     * sessions. Called once a composition is applied, before the new player
     * starts its own session.
     */
    fun keepOnly(key: String?) {
        val gone = stores.keys.filter { it != key }
        for (old in gone) stores.remove(old)?.clear()
    }

    fun release() = keepOnly(null)

    override fun onCleared() = release()
}

@Composable
internal fun ScheduledPicture(
    viewer: LiveViewer,
    viewModel: LiveTvChannelViewModel,
    format: LiveTvFormat,
) {
    val state by viewModel.state.collectAsState()
    val stores: ChannelPlayerStores = viewModel()
    val play = state.play?.takeIf { state.phase == ChannelPhase.Playing && state.channelId == viewer.channel?.id }
    val activity = androidx.activity.compose.LocalActivity.current
    DisposableEffect(viewModel) {
        viewer.releaseScheduled = stores::release
        onDispose {
            viewer.releaseScheduled = null
            if (activity?.isChangingConfigurations != true) stores.release()
        }
    }
    LifecycleResumeEffect(viewModel) {
        viewModel.session.resumed()
        onPauseOrDispose { }
    }
    if (play == null) {
        ScheduledChannelWaiting(viewer, viewModel, release = stores::release)
        return
    }
    key(play.mountKey) {
        ChannelPlayer(play, stores, viewModel, viewer, format)
    }
}

@Composable
private fun ChannelPlayer(
    play: ChannelPlay,
    stores: ChannelPlayerStores,
    viewModel: LiveTvChannelViewModel,
    viewer: LiveViewer,
    format: LiveTvFormat,
) {
    val session = viewModel.session
    val state by viewModel.state.collectAsState()
    val owner = remember(play.mountKey) {
        val store = stores.storeFor(play.mountKey)
        object : ViewModelStoreOwner {
            override val viewModelStore: ViewModelStore = store
        }
    }
    // The player of the program before goes once this one is in the tree.
    SideEffect { stores.keepOnly(play.mountKey) }
    val context = remember(play.mountKey) { ChannelPlaybackContext(play.fileId, maySeek = { viewer.rooms?.grouped != true }, session::livePositionSeconds) }
    val channel = remember(play.mountKey) {
        MobileChannelPlayback(
            context = context,
            onEnded = { session.playerEnded(play) },
            onStartFailed = { transient, reason, noStream -> session.playerStartFailed(play, transient, reason, noStream) },
            onPlayback = { position, playing -> session.playerReported(play, context.onSchedule(position), playing) },
            onTransport = { viewer.scheduledLive = it },
            onSystemPress = { viewer.rooms?.setRooms(it) == true },
            onSystemSeek = { viewer.rooms?.takeIf { it.grouped }?.goLive() },
        )
    }
    CompositionLocalProvider(
        LocalViewModelStoreOwner provides owner,
        org.siloserver.silo.common.player.LocalPlayerTimeZoneId provides format::playerZoneId,
    ) {
        val playerViewModel: PlayerViewModel = koinViewModel()
        val ui by playerViewModel.uiState.collectAsState()
        ReportScheduledPause(viewModel, ui.isPaused, ui.sessionId)
        val off = stringResource(CommonR.string.player_tracks_subtitlesOff)
        val audioLabels = ui.audioTracks.indices.map { index ->
            org.siloserver.silo.android.ui.screens.player.playerAudioLabel(ui.audioTracks, index)
        }
        val subtitleLabels = ui.subtitleTracks.indices.map { index ->
            org.siloserver.silo.android.ui.screens.player.subtitleTrackLabel(ui.subtitleTracks[index], index)
        }
        val audio = remember(audioLabels, ui.selectedAudioIndex) {
            audioLabels.mapIndexed { index, label ->
                LiveTrack(label, index == ui.selectedAudioIndex) { playerViewModel.onSelectAudio(index) }
            }
        }
        val subtitles = remember(subtitleLabels, ui.selectedSubtitleIndex, off) {
            if (subtitleLabels.isEmpty()) emptyList() else listOf(
                LiveTrack(off, ui.selectedSubtitleIndex < 0) { playerViewModel.onSelectSubtitle(-1) },
            ) + subtitleLabels.mapIndexed { index, label ->
                val unique = if (subtitleLabels.count { it == label } > 1) "$label · ${index + 1}" else label
                LiveTrack(unique, index == ui.selectedSubtitleIndex) { playerViewModel.onSelectSubtitle(index) }
            }
        }
        DisposableEffect(playerViewModel) {
            viewer.scheduledToggle = playerViewModel::onPlayPause
            viewer.seek = { delta ->
                playerViewModel.seekImmediate((playerViewModel.playbackClock.value.position + delta)
                    .coerceIn(0.0, context.livePositionSeconds()))
            }
            onDispose {
                viewer.scheduledToggle = null
                viewer.seek = null
                viewer.audio = emptyList()
                viewer.subtitles = emptyList()
            }
        }
        SideEffect {
            viewer.audio = audio
            viewer.subtitles = subtitles
            viewer.scheduledStatus = StreamStatus(
                loading = ui.awaitingFirstFrame || (ui.isBuffering && !ui.isPlaying),
                tuning = ui.awaitingFirstFrame,
                paused = ui.isPaused,
                behind = state.behindLive,
            )
        }
        PlayerScreen(
            contentId = play.contentId,
            initialFileId = play.fileId,
            channel = channel,
            // The server ended the play for good. The guide stays.
            onClose = viewer::close,
            // Only a Watch Party opens these.
            onOpenPartyHub = {},
            onOpenPartyLobby = {},
            viewModel = playerViewModel,
        )
    }
}

// Links, guide selections and retries share the player handoff. Browsing
// and dismissing the party dialog must leave the audiobook running.
internal fun channelPlaybackRequest(
    guard: (() -> Unit) -> Unit,
    stopAudiobook: () -> Unit,
    /** Runs a start once solo video has let go of the one playback engine. */
    afterSoloVideo: (start: () -> Unit) -> Unit,
): (() -> Unit) -> Unit = { play ->
    guard {
        stopAudiobook()
        afterSoloVideo(play)
    }
}

/** How long the server may take to answer a stop, as on a TV. */
internal const val STOP_TIMEOUT_MS = 15_000L

private const val HOME_SOURCE_KEY = "tvHomeSource"
private const val HOME_FILTER_KEY = "tvHomeFilter"
private const val HOME_CHANNEL_KEY = "tvHomeChannel"

/** Tells the Live tab, on top of the back stack now, which Home row and channel it was opened for. */
internal fun NavHostController.openLiveTabFor(row: TvHomeRow, channelId: String?) {
    currentBackStackEntry?.savedStateHandle?.apply {
        set(HOME_SOURCE_KEY, row.source)
        set(HOME_FILTER_KEY, row.collectionId ?: row.group)
        set(HOME_CHANNEL_KEY, channelId)
    }
}

@Composable
fun LiveTvDestination(
    activePlayback: kotlinx.coroutines.flow.MutableStateFlow<LiveViewer?>,
    navController: NavHostController,
    onExit: () -> Unit,
    onOpenInLibrary: (String) -> Unit,
    deepLink: Boolean = false,
    initialChannel: String? = null,
    /** Set in the Live tab: the guide has no Back, shows [profileMenu] and scrolls beneath the tab bar's glass. */
    tabGlass: HazeState? = null,
    profileMenu: (@Composable () -> Unit)? = null,
) {
    val guide: LiveTvGuideViewModel = koinViewModel()
    val scheduled: LiveTvChannelViewModel = koinViewModel()
    val viewer: LiveViewer = viewModel()
    val guard = rememberWatchPartySoloGuard()
    WatchPartySoloGuardDialog(guard)
    val audiobook = LocalAudiobookSession.current
    val soloPlayer: SoloPlayer = koinInject()
    val scope = rememberCoroutineScope()
    val requestPlay = channelPlaybackRequest(
        guard::run,
        stopAudiobook = { audiobook?.stop() },
        afterSoloVideo = { start ->
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                soloPlayer.end()
                start()
            }
        },
    )
    val silocast: SiloCastController = koinInject()
    val resources = LocalResources.current
    val context = LocalContext.current
    val devices: RemoteDevices = koinInject()
    val stream: LiveStreamPlayer = koinViewModel()
    val releases: ChannelReleases = koinInject()
    /** A channel another device is being picked for. */
    var playOn by remember { mutableStateOf<SiloCastPlay.Channel?>(null) }
    val handover = viewModel {
        ChannelHandover(
            silocast, viewer, devices.state, tuneRooms = { silocast.tuneRooms(devices, it) },
            giveWay = { viewer.giveWay(stream, scheduled) }, settled = releases::settled,
        )
    }
    val pass by rememberUpdatedState(requestPlay)
    val window = LocalActivity.current
    DisposableEffect(viewer, silocast, handover, guard) {
        viewer.playElsewhere = { station, here ->
            handover.cancel()
            val press = silocast.press()
            // A Watch Party is asked about first, as for a title.
            if (press == null) here(pass) else guard.run { handover.send(station, press, here) }
        }
        onDispose {
            viewer.playElsewhere = null
            // The viewer left the page before the TV could say whether it plays channels.
            if (window?.isChangingConfigurations != true) handover.cancel()
        }
    }
    LaunchedEffect(handover.next) {
        val next = handover.next ?: return@LaunchedEffect
        handover.taken(next)
        when (next) {
            is ChannelHandover.Next.Here -> next.play(pass)
            ChannelHandover.Next.Remote -> navController.navigate(Route.SiloCastRemote.route) { launchSingleTop = true }
            is ChannelHandover.Next.Say -> Toast.makeText(context, next.why.resolve(resources), Toast.LENGTH_LONG).show()
        }
    }
    if (viewer.channel != null) SiloCastReplaceDialog(silocast)
    playOn?.let { play ->
        SiloCastTargetPickerSheet(
            play = play,
            onDismiss = { playOn = null },
            onLaunched = {
                handover.cancel()
                handover.sent(play)
            },
            controller = silocast,
        )
    }
    viewer.TrackPlayback(activePlayback)
    val store = koinInject<org.siloserver.silo.livetv.LiveTvStore>()
    // Solo video opens in a window of its own over the channel and takes the
    // playback engine. Composition rests while that window covers this one.
    LaunchedEffect(soloPlayer, viewer) {
        soloPlayer.window.collect {
            if (it == SoloPlayerWindow.None || viewer.channel == null) return@collect
            viewer.close()
            stream.stop()
            scheduled.session.close()
            viewer.releaseScheduled?.invoke()
        }
    }
    val rooms = rememberLiveRooms(
        devices, viewer, stream, scheduled, guide, store, LocalActivity.current, requestPlay,
        releases = releases,
        close = {
            viewer.close()
            viewer.stopSessions(stream, scheduled)
            viewer.releaseScheduled?.invoke()
        },
    )
    val smallWindow = koinInject<SiloPictureInPictureCoordinator>()
    val smallWindowEnabled by koinInject<PlayerSettingsStore>().pictureInPictureEnabledFlow.collectAsState(initial = true)
    LiveWindow(viewer)
    LaunchedEffect(deepLink, initialChannel) {
        // Both a row heading and a channel card carry the Home filter. Consume it before tuning
        // so minimizing the player restores the same row without resetting later guide choices.
        val handle = navController.currentBackStackEntry?.savedStateHandle
        val source = handle?.remove<String>(HOME_SOURCE_KEY)
        if (handle != null && source != null) {
            val value = handle.remove<String>(HOME_FILTER_KEY)
            guide.showView(GuideView.OnNow)
            // The tab keeps its last search, which would hide channels of the row.
            guide.clearSearch()
            when (source) {
                "favorites" -> guide.setFilter(GuideFilter.Favorites)
                "collection" -> value?.let { guide.setFilter(GuideFilter.Collection(it)) }
                "group" -> value?.let { guide.setFilter(GuideFilter.Group(it)) }
            }
        }
        // A card of a Home row opens its channel here in the tab.
        handle?.remove<String>(HOME_CHANNEL_KEY)?.let { viewer.open(it, store, guide, requestPlay) }
        if (deepLink) viewer.openInitialChannel(initialChannel, store, guide, requestPlay)
    }
    LaunchedEffect(viewer.link) {
        viewer.link?.let { viewer.followLink(it, store, guide, requestPlay) }
        viewer.link = null
    }
    val bottomBar = LocalBottomChromeInset.current
    LiveViewerLayout(
        bottomBar = bottomBar,
        requestPlay = requestPlay,
        tv = false,
        viewer = viewer,
        stream = stream,
        api = koinInject(),
        store = store,
        guide = guide,
        scheduled = scheduled,
        owner = LocalLifecycleOwner.current,
        onExit = onExit,
        awaitStopped = { withTimeoutOrNull(STOP_TIMEOUT_MS) { releases.settled() } != null },
        backHandler = { enabled, action -> BackHandler(enabled, action) },
        listing = { watch ->
            // Above the small player nothing of the list lies under the tab bar.
            CompositionLocalProvider(LocalBottomChromeInset provides if (viewer.docked) 0.dp else bottomBar) {
                Box(if (tabGlass != null) Modifier.hazeSource(tabGlass) else Modifier) {
                    LiveTvGuideScreen(
                        viewModel = guide,
                        onBackClick = onExit.takeIf { tabGlass == null },
                        onWatchChannel = watch,
                        onPlayOn = { channel ->
                            val play = silocast.pick(channel)
                            if (play != null) guard.run { playOn = play }
                        },
                        onOpenInLibrary = onOpenInLibrary,
                        viewer = viewer,
                        profileMenu = profileMenu,
                    )
                }
            }
        },
        scheduledVideo = { format -> ScheduledPicture(viewer, scheduled, format) },
        rooms = rooms,
        pictureInPicture = remember(smallWindow, smallWindowEnabled) { LivePictureInPicture(smallWindow, smallWindowEnabled) },
    )
}

@Composable
private fun LiveWindow(viewer: LiveViewer) {
    val activity = androidx.activity.compose.LocalActivity.current ?: return
    val config = androidx.compose.ui.platform.LocalConfiguration.current
    val active = viewer.channel != null && !viewer.docked
    val compact = config.smallestScreenWidthDp < 600 && !activity.isInMultiWindowMode
    val size = LocalWindowInfo.current.containerSize
    val immersive = active && (viewer.expanded || size.width > size.height)
    DisposableEffect(activity, active && viewer.expanded && compact) {
        val before = activity.requestedOrientation
        val rotate = active && viewer.expanded && compact
        if (rotate) activity.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        onDispose { if (rotate) activity.requestedOrientation = before }
    }
    DisposableEffect(activity, immersive) {
        val window = activity.window
        val bars = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        val types = androidx.core.view.WindowInsetsCompat.Type.systemBars()
        if (immersive) {
            bars.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(types)
        }
        onDispose { if (immersive) bars.show(types) }
    }
}

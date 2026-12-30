package org.siloserver.silo.tv.ui.screens.livetv

import androidx.activity.compose.BackHandler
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
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import org.siloserver.silo.common.livetv.LiveStreamPlayer
import org.siloserver.silo.common.livetv.LiveTrack
import org.siloserver.silo.common.livetv.LiveTvFormat
import org.siloserver.silo.common.livetv.LiveViewer
import org.siloserver.silo.common.livetv.LiveViewerLayout
import org.siloserver.silo.common.livetv.ReportScheduledPause
import org.siloserver.silo.common.livetv.ScheduledChannelWaiting
import org.siloserver.silo.common.livetv.StreamStatus
import org.siloserver.silo.common.livetv.TrackPlayback
import org.siloserver.silo.common.livetv.rememberChannelDisplay
import org.siloserver.silo.common.player.ChannelDisplayMode
import org.siloserver.silo.common.player.playbackDisplayId
import org.siloserver.silo.common.player.video.ChannelPlaybackContext
import org.siloserver.silo.livetv.ChannelPhase
import org.siloserver.silo.livetv.ChannelPlay
import org.siloserver.silo.livetv.GuideView
import org.siloserver.silo.tv.cast.TvSiloCastReceiver
import org.siloserver.silo.tv.ui.screens.player.PlayerTrackEntry
import org.siloserver.silo.tv.ui.screens.player.TvChannelPlayback
import org.siloserver.silo.tv.ui.screens.player.TvPlayerLaunchArgs
import org.siloserver.silo.tv.ui.screens.player.TvPlayerRemoteKeyBridge
import org.siloserver.silo.tv.ui.screens.player.TvPlayerScreen
import org.siloserver.silo.tv.ui.screens.player.TvPlayerViewModel
import org.siloserver.silo.tv.ui.screens.player.audioChoiceLabel
import org.siloserver.silo.tv.ui.screens.player.buildTvSubtitleHudOptions
import org.siloserver.silo.tv.ui.screens.player.selectedServerAudioTrackIndex
import org.siloserver.silo.tv.ui.screens.player.tvLabelResources
import org.siloserver.silo.tv.ui.screens.watchparty.TvWatchPartyPlayGuardDialog
import org.siloserver.silo.tv.ui.screens.watchparty.rememberTvWatchPartyPlayGuard
import org.siloserver.silo.tv.ui.shell.TvLiveNavigation
import org.siloserver.silo.viewmodel.GuideFilter
import org.siloserver.silo.viewmodel.LiveTvChannelViewModel
import org.siloserver.silo.viewmodel.LiveTvGuideViewModel

/**
 * Holds the view model store of the one player a channel has mounted. Each
 * program of a channel gets a new player, a new view model and a new playback
 * session; clearing the store of the one before stops its session.
 */
internal class TvChannelPlayerStores : ViewModel() {
    private val stores = LinkedHashMap<String, ViewModelStore>()

    /** The player in the tree, until its store is cleared. */
    private var mounted by mutableStateOf<String?>(null)

    /** Whether no other player is left. One that is has yet to stop its session. */
    fun isFreeFor(key: String): Boolean = mounted == null || mounted == key

    /** The store of the player mounted for [key]. Asking changes nothing else, so composition may ask. */
    fun storeFor(key: String): ViewModelStore = stores.getOrPut(key) { ViewModelStore() }

    /** Clears the store of every player but [key]'s, which stops their sessions. */
    fun keepOnly(key: String?) {
        val gone = stores.keys.filter { it != key }
        for (old in gone) stores.remove(old)?.clear()
        mounted = key
    }

    fun release() = keepOnly(null)

    override fun onCleared() = release()
}

/**
 * Holds one [player] at a time, that of [mountKey], and [waiting] while there is none. The player before goes
 * first: a player's view model asks for its session as soon as it exists, and the stop of an older session
 * after that would end the start ("Playback start was superseded").
 */
@Composable
internal fun TvChannelPlayerSlot(
    stores: TvChannelPlayerStores,
    mountKey: String?,
    waiting: @Composable () -> Unit,
    player: @Composable (ViewModelStoreOwner) -> Unit,
) {
    if (mountKey == null || !stores.isFreeFor(mountKey)) {
        waiting()
        SideEffect { stores.release() }
        return
    }
    key(mountKey) {
        val owner = remember {
            val store = stores.storeFor(mountKey)
            object : ViewModelStoreOwner {
                override val viewModelStore: ViewModelStore = store
            }
        }
        SideEffect { stores.keepOnly(mountKey) }
        player(owner)
    }
}

@Composable
internal fun ScheduledPicture(
    viewer: LiveViewer,
    viewModel: LiveTvChannelViewModel,
    format: LiveTvFormat,
    display: ChannelDisplayMode,
    onExit: () -> Unit,
) {
    val state by viewModel.state.collectAsState()
    val stores: TvChannelPlayerStores = viewModel()
    val play = state.play?.takeIf { state.phase == ChannelPhase.Playing && state.channelId == viewer.channel?.id }
    val activity = androidx.activity.compose.LocalActivity.current
    DisposableEffect(viewModel) {
        onDispose {
            if (activity?.isChangingConfigurations != true) stores.release()
        }
    }
    LifecycleResumeEffect(viewModel) {
        viewModel.session.resumed()
        onPauseOrDispose { }
    }
    TvChannelPlayerSlot(
        stores, play?.mountKey,
        waiting = { ScheduledChannelWaiting(viewer, viewModel, release = {}) },
    ) { owner -> if (play != null) TvChannelPlayer(play, owner, viewModel, viewer, format, display, onExit) }
}

@Composable
private fun TvChannelPlayer(
    play: ChannelPlay,
    owner: ViewModelStoreOwner,
    viewModel: LiveTvChannelViewModel,
    viewer: LiveViewer,
    format: LiveTvFormat,
    display: ChannelDisplayMode,
    onExit: () -> Unit,
) {
    val session = viewModel.session
    val state by viewModel.state.collectAsState()
    var moves by remember(play.mountKey) { mutableStateOf(false) }
    val channel = remember(play.mountKey) {
        TvChannelPlayback(
            context = ChannelPlaybackContext(fileId = play.fileId, livePositionSeconds = session::livePositionSeconds),
            display = display,
            onEnded = { session.playerEnded(play) },
            onStartFailed = { transient -> session.playerStartFailed(play, transient) },
            onPlayback = { position, playing -> session.playerReported(play, position, playing) },
            onPictureMoves = { moves = true },
            onTransport = { viewer.scheduledLive = it },
        )
    }
    // The player's view model starts loading as soon as it exists: bind the
    // playback display first, so its first capability probe describes the
    // panel that will show the picture (as the library player's route does).
    val playerContext = androidx.compose.ui.platform.LocalContext.current
    val capabilityDetector = org.koin.compose.koinInject<org.siloserver.silo.common.player.PlaybackCapabilityDetector>()
    val displayId = playerContext.playbackDisplayId()
    remember(displayId, capabilityDetector) { capabilityDetector.bindPlaybackDisplay(displayId) }
    CompositionLocalProvider(
        LocalViewModelStoreOwner provides owner,
        org.siloserver.silo.common.player.LocalPlayerTimeZoneId provides format::playerZoneId,
    ) {
        val playerViewModel: TvPlayerViewModel = koinViewModel(
            parameters = {
                parametersOf(
                    TvPlayerLaunchArgs(
                        contentId = play.contentId,
                        preferredFileId = play.fileId,
                        versionChosen = true,
                        channel = channel.context,
                    ),
                )
            },
        )
        val ui by playerViewModel.uiState.collectAsState()
        ReportScheduledPause(viewModel, ui.isPaused, ui.sessionId)
        val resources = tvLabelResources()
        val catalog = ui.fileVersions.firstOrNull { it.fileId == (ui.selectedFileId ?: ui.mediaFileId) }?.audioTracks.orEmpty()
        val chosen = ui.desiredAudioOrdinal?.takeIf { ui.desiredAudioConfirmed } ?: selectedServerAudioTrackIndex(
            ui.audioTracks.firstOrNull { it.isSelected }?.index, catalog, ui.playbackPlan?.selectedTracks?.audioIndex,
        )
        val audio = remember(catalog, chosen, ui.audioTracks, resources) {
            if (catalog.isEmpty()) ui.audioTracks.map { track ->
                LiveTrack(audioChoiceLabel(track, track.index, resources), track.isSelected) {
                    playerViewModel.remoteSelectAudio(track.index)
                }
            } else catalog.mapIndexed { index, track ->
                val entry = PlayerTrackEntry(
                    index, track.title.orEmpty(), track.language, index == chosen,
                    codecOrMime = track.codec, channelCount = track.channels ?: 0,
                )
                LiveTrack(audioChoiceLabel(entry, index, resources), entry.isSelected) {
                    playerViewModel.selectAudioOption(index)
                }
            }
        }
        val subtitles = remember(
            ui.subtitleTracks, ui.subtitleUrls, ui.committedSubtitleIdentity, ui.preferredTextLanguage, resources,
        ) {
            buildTvSubtitleHudOptions(ui.subtitleUrls, ui.subtitleTracks, ui.preferredTextLanguage, resources)
                .filterNot { it.unplayable }
                .map { option ->
                    LiveTrack(option.label, option.plays(ui.committedSubtitleIdentity)) {
                        playerViewModel.selectSubtitleOption(option.identity)
                    }
                }
        }
        DisposableEffect(playerViewModel) {
            viewer.scheduledToggle = playerViewModel::onPlayPause
            viewer.seek = { delta ->
                playerViewModel.seekImmediate((playerViewModel.playbackClock.value.position + delta)
                    .coerceIn(0.0, session.livePositionSeconds().coerceAtLeast(0.0)))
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
                loading = !moves || (ui.isBuffering && !ui.isPlaying),
                tuning = !moves,
                paused = ui.isPaused,
                behind = state.behindLive,
            )
        }
        TvPlayerScreen(
            contentId = play.contentId,
            onExit = onExit,
            onReturnToWatchPartyLobby = { },
            preferredFileId = play.fileId,
            versionChosen = true,
            channel = channel,
            viewModel = playerViewModel,
        )
    }
}

// Only the scheduled player registers with SiloCast. A phone Stop, session
// failure or lifecycle teardown closes without this and keeps the phone.
internal fun LiveViewer.closeOnTv(returnControl: () -> Unit) {
    val station = channel ?: return
    if (station.mode != "live") returnControl()
    close()
}

// The approved selection updates the viewer synchronously. Hand back on
// that same turn, before Compose disposes the scheduled player's registration.
internal fun LiveViewer.tvPlaybackRequest(
    guard: (() -> Unit) -> Unit,
    returnControl: () -> Unit,
): (() -> Unit) -> Unit = { play ->
    guard {
        val previous = channel
        play()
        if (previous != null && previous.mode != "live" && channel?.mode == "live") returnControl()
    }
}

@Composable
fun LiveTvDestination(
    liveNavigation: TvLiveNavigation,
    onNavigate: (TvLiveNavigation.Target) -> Unit,
    activePlayback: kotlinx.coroutines.flow.MutableStateFlow<LiveViewer?>,
    onExit: () -> Unit,
    onOpenInLibrary: (String) -> Unit,
) {
    val guide: LiveTvGuideViewModel = koinViewModel()
    val scheduled: LiveTvChannelViewModel = koinViewModel()
    val viewer: LiveViewer = viewModel()
    val receiver = koinInject<TvSiloCastReceiver>()
    val closeOnTv = remember(viewer, receiver) { { viewer.closeOnTv(receiver::returnControlToTv) } }
    val guard = rememberTvWatchPartyPlayGuard()
    val requestPlay = remember(viewer, guard, receiver) {
        viewer.tvPlaybackRequest(guard::requestPlay, receiver::returnControlToTv)
    }
    TvWatchPartyPlayGuardDialog(guard)
    viewer.TrackPlayback(activePlayback)
    val stream: LiveStreamPlayer = koinViewModel()
    val store = koinInject<org.siloserver.silo.livetv.LiveTvStore>()
    val liveTvAvailable by store.available.collectAsState()
    LaunchedEffect(Unit) {
        val request = liveNavigation.homeRequest ?: return@LaunchedEffect
        liveNavigation.homeRequest = null
        guide.showView(GuideView.OnNow)
        val row = request.row
        when (row.source) {
            "favorites" -> guide.setFilter(GuideFilter.Favorites)
            "collection" -> row.collectionId?.let { guide.setFilter(GuideFilter.Collection(it)) }
            "group" -> row.group?.let { guide.setFilter(GuideFilter.Group(it)) }
        }
        request.watchId?.let { viewer.open(it, store, guide, requestPlay) }
        request.details?.let(guide::selectOnNow)
    }
    val display = rememberChannelDisplay(viewer, scheduled)
    LiveViewerLayout(
        requestPlay = requestPlay,
        tv = true,
        viewer = viewer,
        stream = stream,
        api = koinInject(),
        store = store,
        guide = guide,
        scheduled = scheduled,
        owner = LocalLifecycleOwner.current,
        onExit = onExit,
        onClosePlayer = { viewer.leave(guide, close = closeOnTv) },
        onOpenGuide = { viewer.leave(guide, GuideView.FullGuide, closeOnTv) },
        backHandler = { enabled, action -> BackHandler(enabled, action) },
        listing = { watch ->
            TvLiveTvGuideScreen(
                guide,
                onBack = onExit,
                onWatchChannel = watch,
                onOpenInLibrary = onOpenInLibrary,
                liveNavigation = liveNavigation,
                liveTvAvailable = liveTvAvailable,
                onNavigate = onNavigate,
            )
        },
        scheduledVideo = { format -> ScheduledPicture(viewer, scheduled, format, display, onExit = { viewer.leave(guide) }) },
        bindTransport = { dispatch ->
            DisposableEffect(dispatch) {
                TvPlayerRemoteKeyBridge.install(dispatch, inWatchParty = false)
                onDispose { TvPlayerRemoteKeyBridge.clear(dispatch) }
            }
        },
    )
}

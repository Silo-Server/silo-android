package org.siloserver.silo.tv.ui.screens.livetv

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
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
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.livetv.LiveSpan
import org.siloserver.silo.common.player.ActivePlayerHolder
import org.siloserver.silo.common.player.PlaybackStatsContext
import org.siloserver.silo.common.player.PlaybackStatsSection
import org.siloserver.silo.common.player.PlayerStatsSnapshot
import org.siloserver.silo.common.player.SleepTimerController
import org.siloserver.silo.common.player.sections
import org.siloserver.silo.common.settings.SeekIntervalStore
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.livetv.PlayerRows
import org.siloserver.silo.livetv.RecentChannelIds
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.player.trackLanguageDisplayName
import org.siloserver.silo.tv.ui.screens.cast.TvHandBackScreen
import org.siloserver.silo.tv.ui.screens.player.LEGACY_TV_VIDEO_SEEK_INTERVALS
import org.siloserver.silo.tv.ui.screens.player.resizeModeForVideoFillMode
import org.siloserver.silo.tv.ui.screens.player.tvPlayingFacts
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import androidx.activity.compose.LocalActivity
import org.siloserver.silo.common.livetv.LiveStreamCleanup
import org.siloserver.silo.common.player.PlaybackSessionLifecycle
import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.livetv.LiveStreamPlayer
import org.siloserver.silo.common.livetv.LiveTrack
import org.siloserver.silo.common.livetv.LiveTvFormat
import org.siloserver.silo.common.livetv.LiveViewer
import org.siloserver.silo.common.livetv.LiveViewerLayout
import org.siloserver.silo.common.livetv.ReportScheduledPause
import org.siloserver.silo.common.livetv.ScheduledChannelWaiting
import org.siloserver.silo.common.livetv.StreamStatus
import org.siloserver.silo.common.livetv.TrackPlayback
import org.siloserver.silo.common.livetv.LiveRooms
import org.siloserver.silo.common.livetv.rememberChannelDisplay
import org.siloserver.silo.common.livetv.rememberLiveRooms
import org.siloserver.silo.common.livetv.settledWith
import org.siloserver.silo.common.player.ChannelDisplayMode
import org.siloserver.silo.common.player.playbackDisplayId
import org.siloserver.silo.common.player.video.ChannelPlaybackContext
import org.siloserver.silo.livetv.ChannelPhase
import org.siloserver.silo.livetv.ChannelPlay
import org.siloserver.silo.livetv.GuideView
import org.siloserver.silo.tv.cast.TvSiloCastReceiver
import org.siloserver.silo.tv.ui.screens.player.PlayerTrackEntry
import org.siloserver.silo.tv.ui.screens.player.TvBackKey
import org.siloserver.silo.tv.ui.screens.player.TvChannelPlayback
import org.siloserver.silo.tv.ui.screens.player.TvPlayerLaunchArgs
import org.siloserver.silo.tv.ui.screens.player.TvPlayerRemoteKeyBridge
import org.siloserver.silo.tv.ui.screens.player.TvPlayerScreen
import org.siloserver.silo.tv.ui.screens.player.TvPlayerViewModel
import org.siloserver.silo.tv.ui.screens.player.VideoFillMode
import org.siloserver.silo.tv.ui.screens.player.audioChoiceLabel
import org.siloserver.silo.tv.ui.screens.player.buildTvSubtitleHudOptions
import org.siloserver.silo.tv.ui.screens.player.playingAudioLanguage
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
    picture: TvChannelPicture,
    remote: TvChannelRemote,
    onExit: () -> Unit,
) {
    val state by viewModel.state.collectAsState()
    val stores: TvChannelPlayerStores = viewModel()
    val play = state.play?.takeIf { state.phase == ChannelPhase.Playing && state.channelId == viewer.channel?.id }
    val activity = androidx.activity.compose.LocalActivity.current
    DisposableEffect(viewModel) {
        // Composition is not there to remove the player while the activity is made anew.
        viewer.releaseScheduled = { if (activity?.isChangingConfigurations == true) stores.release() }
        onDispose {
            viewer.releaseScheduled = null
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
    ) { owner -> if (play != null) TvChannelPlayer(play, owner, viewModel, viewer, format, display, picture, remote, onExit) }
}

@Composable
private fun TvChannelPlayer(
    play: ChannelPlay,
    owner: ViewModelStoreOwner,
    viewModel: LiveTvChannelViewModel,
    viewer: LiveViewer,
    format: LiveTvFormat,
    display: ChannelDisplayMode,
    picture: TvChannelPicture,
    remote: TvChannelRemote,
    onExit: () -> Unit,
) {
    val session = viewModel.session
    val state by viewModel.state.collectAsState()
    var moves by remember(play.mountKey) { mutableStateOf(false) }
    val context = remember(play.mountKey) { ChannelPlaybackContext(play.fileId, session::livePositionSeconds) }
    val channel = remember(play.mountKey) {
        TvChannelPlayback(
            context = context,
            display = display,
            onEnded = { session.playerEnded(play) },
            onStartFailed = { transient, reason, noStream -> session.playerStartFailed(play, transient, reason, noStream) },
            onPlayback = { position, playing -> session.playerReported(play, context.onSchedule(position), playing) },
            onPictureMoves = { moves = true },
            onTransport = { viewer.scheduledLive = it },
            onSystemPress = { viewer.rooms?.setRooms(it) == true },
            onSystemSeek = { viewer.rooms?.takeIf { it.grouped }?.goLive() },
            onRemote = { remote.program = it },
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
                        channel = channel.context,
                    ),
                )
            },
        )
        // Without the clock, which only what is on screen follows.
        val ui by playerViewModel.presentationState.collectAsState()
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
            buildTvSubtitleHudOptions(ui.subtitleUrls, ui.subtitleTracks, ui.preferredTextLanguage, resources).map { option ->
                LiveTrack(option.label, option.plays(ui.committedSubtitleIdentity)) {
                    playerViewModel.selectSubtitleOption(option.identity)
                }
            }
        }
        DisposableEffect(playerViewModel) {
            viewer.scheduledToggle = playerViewModel::onPlayPause
            viewer.scheduledSpan = {
                val live = context.livePositionSeconds()
                LiveSpan(
                    start = 0.0, live = live, position = playerViewModel.playbackClock.value.position.coerceAtMost(live),
                    lag = LiveSpan.SCHEDULED_LAG,
                ).takeIf { !playerViewModel.uiState.value.awaitingFirstFrame }
            }
            viewer.scheduledSeek = { playerViewModel.seekImmediate(it.coerceIn(0.0, context.livePositionSeconds())) }
            picture.library = playerViewModel
            onDispose {
                viewer.scheduledToggle = null
                viewer.scheduledSpan = null
                viewer.scheduledSeek = null
                picture.library = null
                picture.audio = emptyList()
                picture.subtitles = emptyList()
                picture.chapters = emptyList()
                picture.facts = { emptyList() }
                picture.stats = { emptyList() }
            }
        }
        val subtitlesOff = stringResource(R.string.player_tracks_subtitlesOff)
        val audioName = audio.firstOrNull { it.selected }?.name
        val subtitleName = subtitles.firstOrNull { it.selected }?.name ?: subtitlesOff
        val activePlayer = koinInject<ActivePlayerHolder>()
        // The same ones as long as the names are, or the controls would be drawn again with each change here.
        val facts: @Composable () -> List<Pair<String, String>> = remember(playerViewModel, audioName, subtitleName) {
            {
                val now by playerViewModel.presentationState.collectAsState()
                tvPlayingFacts(now.stats, now.playbackPlan, audioName, subtitleName)
            }
        }
        val stats: @Composable () -> List<PlaybackStatsSection> = remember(playerViewModel, subtitleName) {
            {
                val now by playerViewModel.presentationState.collectAsState()
                val buffered by produceState(activePlayer.bufferedAheadSeconds()) {
                    while (true) {
                        delay(1_000)
                        value = activePlayer.bufferedAheadSeconds()
                    }
                }
                now.stats.sections(
                    PlaybackStatsContext(
                        plan = now.playbackPlan, container = now.container, subtitles = subtitleName,
                        audioLanguage = trackLanguageDisplayName(now.playingAudioLanguage(), LocaleFormat.interfaceLocale()),
                        isPlaying = now.isPlaying, isPaused = now.isPaused, bufferedAheadSeconds = buffered,
                    ),
                    LocalResources.current,
                    tv = true,
                )
            }
        }
        SideEffect {
            picture.audio = audio
            picture.subtitles = subtitles
            picture.chapters = ui.chapters
            picture.facts = facts
            picture.stats = stats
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
            channel = channel,
            viewModel = playerViewModel,
        )
    }
}

private fun ActivePlayerHolder.bufferedAheadSeconds(): Double? =
    player.value?.let { (it.bufferedPosition - it.currentPosition).coerceAtLeast(0L) / 1_000.0 }

/** What the live player tells the controls about its picture. */
@Composable
private fun TvLivePicture(stream: LiveStreamPlayer, picture: TvChannelPicture, sleepTimer: SleepTimerController, rooms: LiveRooms) {
    val tracks by stream.audio.collectAsState()
    val captions by stream.captions.collectAsState()
    val resources = tvLabelResources()
    val audio = remember(tracks, resources) {
        tracks.mapIndexed { index, track ->
            val entry = PlayerTrackEntry(
                index, track.format.label.orEmpty(), track.format.language, track.selected,
                codecOrMime = track.format.codecs ?: track.format.sampleMimeType,
                channelCount = track.format.channelCount.coerceAtLeast(0),
            )
            LiveTrack(audioChoiceLabel(entry, index, resources), track.selected, track.select)
        }
    }
    val off = stringResource(R.string.player_tracks_subtitlesOff)
    val audioName = audio.firstOrNull { it.selected }?.name
    val subtitleName = captions.firstOrNull { it.selected }?.name ?: off
    // Off comes first. The Info row only says whether they show; Stats names them.
    val subtitlesOn = stringResource(if (captions.indexOfFirst { it.selected } > 0) R.string.options_on else R.string.options_off)
    // The timer goes on from one kind of channel to the other. Each player pauses its own picture.
    LaunchedEffect(stream, rooms) { sleepTimer.configure { if (!rooms.setRooms(playing = false)) stream.pause() } }
    LaunchedEffect(picture.fillMode) { stream.resizeMode = resizeModeForVideoFillMode(picture.fillMode) }
    DisposableEffect(picture) {
        onDispose {
            picture.audio = emptyList()
            picture.subtitles = emptyList()
        }
    }
    val facts: @Composable () -> List<Pair<String, String>> = remember(stream, audioName, subtitlesOn) {
        { tvPlayingFacts(liveStats(stream)?.first ?: PlayerStatsSnapshot(), null, audioName, subtitlesOn) }
    }
    val stats: @Composable () -> List<PlaybackStatsSection> = remember(stream, subtitleName) {
        {
            liveStats(stream)?.let { (stats, context) -> stats.sections(context.copy(subtitles = subtitleName), LocalResources.current, tv = true) }.orEmpty()
        }
    }
    SideEffect {
        picture.audio = audio
        picture.subtitles = captions
        picture.facts = facts
        picture.stats = stats
    }
}

/** Read again each second, for as long as someone looks. */
@Composable
private fun liveStats(stream: LiveStreamPlayer) = produceState(stream.stats(), stream) {
    while (true) {
        delay(1_000)
        value = stream.stats()
    }
}.value

/** The rows of channels, for as long as Live TV is open. */
internal class TvPlayerRows(store: LiveTvStore, recentIds: RecentChannelIds, val tip: TvListTip) : ViewModel() {
    val rows = PlayerRows(store, recentIds, viewModelScope)

    init {
        viewModelScope.launch { store.profileChanges.collect { rows.reset() } }
    }

    fun watched(channel: TvChannel) {
        rows.watched(channel.id)
        rows.refresh(channel)
    }
}

// A connected phone would cover the guide the viewer goes back to. A phone Stop, session
// failure or lifecycle teardown closes without this and keeps the phone.
internal fun LiveViewer.closeOnTv(returnControl: () -> Unit) {
    if (channel == null) return
    returnControl()
    close()
}

@Composable
fun LiveTvDestination(
    liveNavigation: TvLiveNavigation,
    onNavigate: (TvLiveNavigation.Target) -> Unit,
    activePlayback: kotlinx.coroutines.flow.MutableStateFlow<LiveViewer?>,
    /** A phone's launch of a channel, until this screen takes it. */
    channelLaunch: TvSiloCastReceiver.Launch?,
    onChannelLaunchTaken: () -> Unit,
    onExit: () -> Unit,
    onOpenInLibrary: (String) -> Unit,
) {
    val guide: LiveTvGuideViewModel = koinViewModel()
    val scheduled: LiveTvChannelViewModel = koinViewModel()
    val viewer: LiveViewer = viewModel()
    val receiver = koinInject<TvSiloCastReceiver>()
    val closeOnTv = remember(viewer, receiver) { { viewer.closeOnTv(receiver::returnControlToTv) } }
    val guard = rememberTvWatchPartyPlayGuard()
    val requestPlay = rememberPicksUnderOwnLogin(viewer, receiver, guard::requestPlay)
    val isLent by receiver.isLent.collectAsState()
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
    val channelSettings = koinInject<TvChannelSettings>()
    // A change of login comes with a change of channel.
    val settings = remember(viewer.viewing?.id) { channelSettings.current() }
    val currentSettings by rememberUpdatedState(settings)
    val scope = rememberCoroutineScope()
    val picture = remember { TvChannelPicture { mode -> scope.launch { currentSettings.setVideoGravity(mode.wireValue) } } }
    LaunchedEffect(settings) { settings.videoGravityFlow.collect { picture.fillMode = VideoFillMode.fromWire(it) } }
    val context = LocalContext.current
    val remote = remember(viewer, stream, scheduled, receiver) {
        TvChannelRemote(
            viewer, stream, scheduled, picture, receiver,
            leave = { viewer.leave(guide) },
            startAgain = {
                when {
                    viewer.channel?.mode == "live" -> stream.retry(context)
                    viewer.scheduledStop != null -> viewer.retryScheduled()
                    else -> viewer.channel?.id?.let { id ->
                        scheduled.session.close()
                        scheduled.session.open(id)
                    }
                }
            },
        )
    }
    val devices: RemoteDevices = koinInject()
    val lifecycle: PlaybackSessionLifecycle = koinInject()
    val cleanup: LiveStreamCleanup = koinInject()
    val rooms = rememberLiveRooms(
        devices, viewer, stream, scheduled, guide, store, LocalActivity.current, requestPlay,
        settled = { cleanup.settledWith(lifecycle) },
        close = remote::stop,
    )
    SideEffect { remote.rooms = rooms }
    val scheduledPlayers: TvChannelPlayerStores = viewModel()
    BindChannelRemote(remote, viewer, guide, receiver, channelLaunch, onChannelLaunchTaken, guard::requestPlay) {
        viewer.stopSessions(stream, scheduled)
        scheduledPlayers.release()
    }
    val rows: TvPlayerRows = koinViewModel()
    val sleepTimer = koinInject<SleepTimerController>()
    // It goes on from one channel to the next, and ends with the last: it must not pause a film started later.
    val isWatching = viewer.channel != null
    val activity = androidx.activity.compose.LocalActivity.current
    DisposableEffect(isWatching) {
        onDispose { if (isWatching && activity?.isChangingConfigurations != true) sleepTimer.cancel() }
    }
    val seekIntervals = koinInject<SeekIntervalStore>()
    fun skipSteps() = seekIntervals.state.value.video(LEGACY_TV_VIDEO_SEEK_INTERVALS)
    DisposableEffect(viewer, rows) {
        viewer.onPictureShown = { rows.watched(it) }
        onDispose { viewer.onPictureShown = null }
    }
    val recent by rows.rows.state.collectAsState()
    LaunchedEffect(viewer, recent) { viewer.earlierChannel = recent.recent.firstOrNull()?.channel }
    val isLive = viewer.channel?.mode == "live"
    if (isLive) TvLivePicture(stream, picture, sleepTimer, rooms)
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
        onClosePlayer = { if (!remote.backFromLaunch()) viewer.leave(guide, close = closeOnTv) },
        onOpenGuide = { viewer.leave(guide, GuideView.FullGuide, closeOnTv) },
        awaitStopped = receiver::awaitStopped,
        // With the activity the receiver stops, and that hands the phone's login back.
        endsOnRebuild = { channelSettings.isBorrowed },
        rooms = rooms,
        backHandler = { enabled, action -> BackHandler(enabled, action) },
        listing = { watch ->
            if (isLent) TvHandBackScreen(receiver) else TvLiveTvGuideScreen(
                guide,
                onBack = onExit,
                onWatchChannel = watch,
                onOpenInLibrary = onOpenInLibrary,
                liveNavigation = liveNavigation,
                liveTvAvailable = liveTvAvailable,
                onNavigate = onNavigate,
            )
        },
        scheduledVideo = { format -> ScheduledPicture(viewer, scheduled, format, display, picture, remote, onExit = { viewer.leave(guide) }) },
        skipSeconds = { skipSteps().let { it.backSeconds.toDouble() to it.forwardSeconds.toDouble() } },
        tvControls = { shown ->
            val steps by seekIntervals.state.collectAsState()
            val pair = steps.video(LEGACY_TV_VIDEO_SEEK_INTERVALS)
            TvChannelControls(
                controls = shown, picture = picture, rows = rows.rows, store = store, sleepTimer = sleepTimer,
                skipBackSeconds = pair.backSeconds, skipForwardSeconds = pair.forwardSeconds, onOpenRooms = rooms.pick,
            )
        },
        tvList = { TvChannelList(it, viewer, store, guide, rows.rows, rows.tip) },
        bindTransport = { dispatch ->
            val backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            DisposableEffect(dispatch, backDispatcher) {
                val back = TvBackKey { backDispatcher?.onBackPressed() }
                val keys = { key: KeyEvent -> back.handle(key.keyCode, key.action, key.downTime, key.isCanceled) || dispatch(key) }
                TvPlayerRemoteKeyBridge.install(keys, inWatchParty = false)
                onDispose { TvPlayerRemoteKeyBridge.clear(keys) }
            }
        },
    )
}

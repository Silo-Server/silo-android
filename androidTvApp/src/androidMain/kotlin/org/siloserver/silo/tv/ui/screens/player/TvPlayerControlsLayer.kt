package org.siloserver.silo.tv.ui.screens.player

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.siloserver.silo.common.remote.RemoteControls
import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.R as CommonR

/** What the controls need from the player's screen. Every call goes to its latest state. */
internal class TvControlsActions(
    val openMenu: (TvPlayerMenu) -> Unit,
    val timelineFocused: (Boolean) -> Unit,
    val buttonFocused: (TvTransportTarget) -> Unit,
    val lastButton: () -> TvTransportTarget,
    val focusLanded: (nonce: Int) -> Unit,
    val skip: (direction: Int) -> Unit,
    val commitScrub: () -> Unit,
    val selectChapter: (Int) -> Unit,
    /** Leaves this player for another title, in its library where that is known. */
    val playInstead: (contentId: String, itemType: String, libraryId: Int?) -> Unit,
    val returnToPoint: () -> Unit,
    val returnToTitle: (TvTitleReturn) -> Unit,
)

/**
 * The controls over the picture, with everything they show. Apart from
 * `TvPlayerScreen`, whose method is too large for ART to compile (see
 * `TvPlayerOverlays`).
 */
@Composable
internal fun BoxScope.TvPlayerControlsLayer(
    viewModel: TvPlayerViewModel,
    state: TvPlayerViewModel.UiState,
    visible: Boolean,
    watchParty: TvWatchPartyScreenController?,
    canSeek: Boolean,
    canPlayPause: Boolean,
    devices: RemoteDevices,
    timeline: TvTimelineSource,
    shelfState: TvShelfState,
    playbackSpeed: Double,
    menus: List<TvPlayerMenu>,
    openMenu: TvPlayerMenu?,
    menuAnchors: SnapshotStateMap<TvPlayerMenu, Int>,
    subtitleLabel: String?,
    scrubThumbnail: ImageBitmap?,
    focusRequest: TvIdleOverlayFocusRequest,
    returnPoint: Double?,
    returnProgress: () -> Float,
    titleReturns: TvTitleReturns,
    libraryId: Int?,
    skipBackSeconds: Int,
    skipForwardSeconds: Int,
    actions: TvControlsActions,
) {
    // Built with the first opening and kept, asleep, for the next.
    var built by remember { mutableStateOf(false) }
    SideEffect { if (visible) built = true }
    val solo = watchParty == null
    val started = !state.awaitingFirstFrame
    if (visible && solo && !state.hudOpen && state.sessionId != null) {
        RemoteControls(devices, state.sessionId, Modifier.align(Alignment.TopEnd).padding(24.dp))
    }
    LaunchedEffect(visible) { if (visible) viewModel.renewChapterPictures() }
    TvReadyChapterPictures(state.chapters, timeline.clock, started && canSeek)

    val offer by titleReturns.offer.collectAsState()
    val offered = offer?.takeIf { solo && titleReturns.standsFor(it, state.contentId) }
    TvTitleReturnTimer(titleReturns, offered, started, visible)
    // The pick did not start, and the title it left is back.
    LaunchedEffect(state.nextUpStartFailure) {
        if (state.nextUpStartFailure != null) titleReturns.offer.value?.let(titleReturns::clear)
    }

    // The host can take the right to seek away while a place is being picked.
    LaunchedEffect(canSeek) { if (!canSeek) viewModel.cancelScrub() }

    if (!visible && !built) return
    // In a room, transport authority gates what the local
    // member may drive: a guest who can't seek gets a disabled
    // scrubber + skip; play/pause only under guest_play_pause.
    // Stats change with every bandwidth sample. The Info row stays built while the controls are hidden, and must not follow them there.
    val shownState = remember { mutableStateOf(state) }
    SideEffect { if (visible) shownState.value = state }
    val latestSubtitleLabel by rememberUpdatedState(subtitleLabel)
    val latestActions by rememberUpdatedState(actions)
    val latestLibraryId by rememberUpdatedState(libraryId)
    fun picked(contentId: String) {
        // The state here leaves the clock out.
        val left = viewModel.uiState.value
        // Going back would end the shuffle.
        if (left.shuffle != null) return
        titleReturns.picked(
            TvTitleReturn(
                contentId = left.contentId, itemType = left.contentType, fileId = left.selectedFileId ?: left.mediaFileId,
                libraryId = latestLibraryId, position = left.position, title = left.title,
                seriesId = left.seriesId, seriesTitle = left.seriesTitle, seasonNumber = left.seasonNumber,
                episodeNumber = left.episodeNumber, episodeLabels = left.episodeLabels, airDate = left.episodeAirDate,
            ),
            next = contentId,
        )
    }
    // One object while its rows are the same, so the rows are left alone.
    val shelfContent = remember(
        viewModel, solo, canSeek, state.chapters, state.upcomingEpisodes, state.onDeckItems, state.overview, state.seasonNumber,
        state.nextEpisode, state.shuffle != null,
    ) {
        TvShelfContent(
            chapters = if (canSeek) state.chapters else emptyList(),
            chapterStill = viewModel::chapterThumbnail,
            onSelectChapter = { latestActions.selectChapter(it) },
            upcoming = when {
                !solo -> emptyList()
                // A shuffle knows only its next pick.
                state.shuffle != null || state.upcomingEpisodes.isEmpty() -> listOfNotNull(state.nextEpisode)
                else -> state.upcomingEpisodes
            },
            playingSeason = state.seasonNumber,
            onPlayUpcoming = { episode ->
                viewModel.setControlsVisible(false)
                picked(episode.contentId)
                if (episode.contentId == viewModel.uiState.value.nextEpisode?.contentId) {
                    viewModel.playNextEpisodeNow()
                } else {
                    latestActions.playInstead(episode.contentId, "episode", latestLibraryId)
                }
            },
            onDeck = if (solo) state.onDeckItems else emptyList(),
            onPlayOnDeck = { item ->
                picked(item.contentId)
                latestActions.playInstead(item.contentId, item.type, null)
            },
            overview = state.overview,
            facts = {
                tvPlayingFacts(
                    stats = shownState.value.stats,
                    playbackPlan = shownState.value.playbackPlan,
                    audioLabel = tvPlayingAudioLabel(shownState.value),
                    subtitleLabel = latestSubtitleLabel ?: stringResource(CommonR.string.player_tracks_subtitlesOff),
                )
            },
            onOpenInfo = { latestActions.openMenu(TvPlayerMenu.Info) },
        )
    }
    val grouped = devices.state.collectAsState().value.isGrouped(state.sessionId)
    TvPlayerIdleOverlay(
        visible = visible,
        title = state.seriesTitle?.takeIf { it.isNotBlank() } ?: state.title,
        subtitle = tvPlayerSubtitle(state),
        timeline = timeline,
        shelf = shelfContent,
        shelfState = shelfState,
        playbackSpeed = playbackSpeed,
        menus = menus,
        openMenu = openMenu,
        onOpenMenu = { latestActions.openMenu(it) },
        onMenuPlaced = { menu, x -> if (menuAnchors[menu] != x) menuAnchors[menu] = x },
        onTimelineFocusChanged = { latestActions.timelineFocused(it) },
        onButtonFocused = { latestActions.buttonFocused(it) },
        lastButton = { latestActions.lastButton() },
        isPaused = state.isPaused,
        isScrubbing = state.isScrubbing,
        scrubPreviewSec = state.scrubPreviewSec,
        scrubThumbnail = scrubThumbnail,
        onPlayPause = {
            // A local hold (audio focus, sleep timer) is the
            // viewer's own to clear, whatever the room policy.
            if (canPlayPause || viewModel.isRoomHeld) {
                viewModel.togglePlayback(devices, watchParty)
                viewModel.setControlsVisible(true)
            }
        },
        onSkipBack = { latestActions.skip(-1) },
        onSkipForward = { latestActions.skip(1) },
        onBeginScrub = {
            // In a room the scrub starts from a pending seek's
            // target, where the overlay already shows the playhead.
            if (canSeek) {
                viewModel.beginScrub(watchParty?.playback?.relativeSeekOrigin(viewModel.uiState.value.position))
            }
            canSeek
        },
        onUpdateScrub = { sec -> viewModel.updateScrubPreview(sec) },
        onCommitScrub = { latestActions.commitScrub() },
        onCancelScrub = { viewModel.cancelScrub() },
        focusRequest = focusRequest,
        onFocusLanded = { latestActions.focusLanded(it) },
        onNextEpisode = if (viewModel.offersNextButton()) {
            { viewModel.onUserRequestedNextUp() }
        } else {
            null
        },
        picksAnother = state.nextEpisode?.isEpisode == false,
        titleReturnLabel = offered?.left?.let { stringResource(CommonR.string.player_returnToTitle, tvTitleReturnName(it, state)) },
        onReturnToTitle = { offered?.left?.let { latestActions.returnToTitle(it) } },
        returnLabel = returnPoint?.let { stringResource(CommonR.string.player_returnTo, formatScrubberTime(it)) },
        returnProgress = returnProgress,
        onReturn = { latestActions.returnToPoint() },
        onHide = { viewModel.setControlsVisible(false) },
        cornerTaken = !solo || grouped,
        skipBackSeconds = skipBackSeconds,
        skipForwardSeconds = skipForwardSeconds,
        // The others in a party or group go on while one of them picks.
        pausesToPick = solo && !grouped,
        playIntent = { viewModel.currentPlayIntent },
    )
}

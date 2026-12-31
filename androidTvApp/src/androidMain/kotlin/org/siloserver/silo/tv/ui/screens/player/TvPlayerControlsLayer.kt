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
import org.siloserver.silo.common.player.trickplay.trickplayTarget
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
    /** Leaves this player for another title. */
    val playInstead: (contentId: String, itemType: String) -> Unit,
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
    val offered = offer?.takeIf { solo && it.playing == state.contentId }
    TvTitleReturnTimer(titleReturns, offered, started, visible)

    if (!visible && !built) return
    // In a room, transport authority gates what the local
    // member may drive: a guest who can't seek gets a disabled
    // scrubber + skip; play/pause only under guest_play_pause.
    val latestState by rememberUpdatedState(state)
    val latestSubtitleLabel by rememberUpdatedState(subtitleLabel)
    val latestActions by rememberUpdatedState(actions)
    val latestLibraryId by rememberUpdatedState(libraryId)
    fun picked(contentId: String) {
        // The state here leaves the clock out.
        val left = viewModel.uiState.value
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
    val chapterSource = trickplayTarget(
        state.contentId, state.mediaFileId, state.fileVersions, streaming = !state.sessionId.isNullOrEmpty(),
    )
    // One object while its rows are the same, so the rows are left alone.
    val shelfContent = remember(
        viewModel, solo, canSeek, state.chapters, chapterSource, state.upcomingEpisodes, state.onDeckItems, state.overview, state.seasonNumber,
    ) {
        TvShelfContent(
            chapters = if (canSeek) state.chapters else emptyList(),
            chapterSource = chapterSource,
            chapterStill = viewModel::chapterThumbnail,
            onSelectChapter = { latestActions.selectChapter(it) },
            upcoming = if (solo) state.upcomingEpisodes else emptyList(),
            playingSeason = state.seasonNumber,
            onPlayUpcoming = { episode ->
                viewModel.setControlsVisible(false)
                picked(episode.contentId)
                if (episode.contentId == viewModel.uiState.value.nextEpisode?.contentId) {
                    viewModel.playNextEpisodeNow()
                } else {
                    latestActions.playInstead(episode.contentId, "episode")
                }
            },
            onDeck = if (solo) state.onDeckItems else emptyList(),
            onPlayOnDeck = { item ->
                picked(item.contentId)
                latestActions.playInstead(item.contentId, item.type)
            },
            overview = state.overview,
            facts = {
                tvPlayingFacts(
                    stats = latestState.stats,
                    playbackPlan = latestState.playbackPlan,
                    audioLabel = tvPlayingAudioLabel(latestState),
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
        },
        onUpdateScrub = { sec -> viewModel.updateScrubPreview(sec) },
        onCommitScrub = { latestActions.commitScrub() },
        onCancelScrub = { viewModel.cancelScrub() },
        focusRequest = focusRequest,
        onFocusLanded = { latestActions.focusLanded(it) },
        // Only an episode has a next one to name; the view model
        // owns that predicate so the button and the automatic
        // trigger cannot disagree.
        onNextEpisode = if (viewModel.canShowNextUpNow() && state.nextEpisode?.isEpisode == true) {
            { viewModel.onUserRequestedNextUp() }
        } else {
            null
        },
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

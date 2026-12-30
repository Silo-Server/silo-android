package org.siloserver.silo.android.ui.screens.player

import androidx.lifecycle.compose.LifecycleStartEffect
import kotlinx.coroutines.flow.MutableStateFlow
import org.siloserver.silo.companion.PlayerCompanionState
import org.siloserver.silo.common.player.playMethodLabel
import androidx.compose.ui.platform.LocalResources
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.model.catalog.editionLabel
import android.graphics.Rect
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import org.siloserver.silo.common.player.allowsAudioDelay
import org.siloserver.silo.common.player.video.markerSkipTarget
import org.siloserver.silo.common.player.video.ManualMarkerKind
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.player.NoticeTone
import org.siloserver.silo.common.player.PlayerNotice
import org.siloserver.silo.common.player.menuLabel
import org.siloserver.silo.common.player.playerNotice
import org.siloserver.silo.common.player.SleepTimerState
import org.siloserver.silo.domain.player.BufferingQualityNotice
import org.siloserver.silo.domain.player.BufferingQualityPill
import org.siloserver.silo.domain.player.IntroAutoSkipState
import org.siloserver.silo.model.playback.PLAYBACK_QUALITY_AUTO
import org.siloserver.silo.model.playback.playbackQualityMenu
import org.siloserver.silo.model.playback.playbackQualityValueLabel
import org.siloserver.silo.model.watchtogether.MemberRole
import org.siloserver.silo.model.watchtogether.RoomSnapshot
import org.siloserver.silo.watchtogether.RoomTransportIntent
import org.siloserver.silo.watchtogether.roomTransportAuthorized
import org.siloserver.silo.playback.statusLabelFor
import org.siloserver.silo.playback.timingActionsFor
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.EpisodeCodeStyle

/** How long a failed AI subtitle job stays on screen when its sheet was closed. */
private const val AI_FAILURE_NOTICE_MS = 8_000L

/** Stands in for the companion where the player has none. */
private val NoCompanion = MutableStateFlow(PlayerCompanionState())

/**
 * Full-screen overlay composable that layers gesture handling, transport controls,
 * and contextual buttons (skip intro, next episode) on top of the video surface.
 *
 * Also manages bottom sheet display for subtitle, audio, quality, and version selection.
 */
@Composable
fun PlayerOverlay(
    state: PlayerViewModel.PlayerUiState,
    viewModel: PlayerViewModel,
    roomSnapshot: RoomSnapshot? = null,
    // True for the whole life of a Watch Party player, even while the room
    // snapshot is briefly unavailable, so its gates never fall back to solo.
    inRoom: Boolean = roomSnapshot != null,
    inGroup: Boolean = false,
    // Playback is held locally (audio focus, sleep timer, background): Play
    // stays available so the viewer can resume this device.
    roomSuspended: Boolean = false,
    // The party's current status line (waiting, catching up, host away,
    // reconnecting); null shows the member count.
    roomStatus: String? = null,
    // This member's unanswered room seek target: skips start from it and the
    // timeline holds on it until the room's command lands.
    roomPendingSeekSeconds: Double? = null,
    onRoomMarker: (Double, RoomTransportIntent) -> Unit = { _, _ -> },
    // Where a room skip starts from the live position, read at press time:
    // the pending room seek target, else the position itself.
    roomSeekOrigin: (Double) -> Double = { it },
    isFastForwardHoldActive: Boolean = false,
    orientationLockSupported: Boolean,
    isOrientationLocked: Boolean,
    landscape: Boolean,
    onToggleOrientationLock: () -> Unit,
    onRotate: () -> Unit,
    touchesLocked: Boolean,
    onLockTouches: () -> Unit,
    /** How far the controls reach into the picture from the top and the bottom of the window, in pixels. */
    onControlsReachChanged: (top: Int, bottom: Int) -> Unit,
    alwaysShowControls: Boolean = false,
    tabletopMode: Boolean = false,
    tabletopPaneHeight: Dp? = null,
    onNextUpVideoBoundsChanged: (Rect) -> Unit,
    brightnessFraction: Float,
    onSetBrightness: (Float) -> Unit,
    // The loading spinner is up (PlayerScreen owns its timing). It fills the
    // play disc while the controls show and stands alone while they don't.
    spinnerVisible: Boolean = false,
    onBack: () -> Unit,
    onPlayPause: () -> Unit,
    onSeek: (Double) -> Unit,
    onSkipBy: (Double) -> Unit,
    onToggleControls: () -> Unit,
    onFastForwardHold: (Boolean) -> Unit = {},
    onSelectSubtitle: (Int) -> Unit,
    onSelectAudio: (Int) -> Unit,
    onSelectVersion: (Int) -> Unit,
    // Google Cast (Chromecast) button rendered in the transport top bar; the
    // modifier dresses it as a player disc.
    castSlot: @Composable (Modifier) -> Unit = {},
    onOpenRooms: (() -> Unit)? = null,
    pictureInPictureAvailable: Boolean = false,
    onEnterPictureInPicture: () -> Unit = {},
    // Left edge (root px) of an open docked menu, null when none is open, so
    // the subtitle canvas can re-center in the visible part of the picture.
    onDockedMenuEdgeChanged: (Float?) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    // Sheet visibility — one bool per sheet. iOS uses a sealed `activeSheet`
    // enum, but Compose Material 3 needs each ModalBottomSheet to own its
    // `rememberModalBottomSheetState`, so per-sheet bools are the natural
    // fit (and the sheets can't be nested anyway).
    var trackPicker by remember { mutableStateOf<TrackPicker?>(null) }
    var qualitySheetVisible by remember { mutableStateOf(false) }
    var versionSheetVisible by remember { mutableStateOf(false) }
    var settingsSheetVisible by remember { mutableStateOf(false) }
    var subtitleStyleVisible by remember { mutableStateOf(false) }
    var sleepTimerVisible by remember { mutableStateOf(false) }
    var chaptersSheetVisible by remember { mutableStateOf(false) }
    var statsSheetVisible by remember { mutableStateOf(false) }
    var subtitleSearchVisible by remember { mutableStateOf(false) }
    var aiTranslateVisible by remember { mutableStateOf(false) }
    val companionState by (viewModel.companion?.state ?: NoCompanion).collectAsState()
    var showTotal by rememberSaveable { mutableStateOf(false) }

    // All entry points use the effective grant, including marker buttons.
    val seekEnabled = !inRoom || roomTransportAuthorized(roomSnapshot, RoomTransportIntent.Seek)
    val playPauseEnabled = !inRoom ||
        roomSuspended ||
        roomTransportAuthorized(roomSnapshot, RoomTransportIntent.PlayPause)
    val isRoomHost = roomSnapshot?.selfRole == MemberRole.Host
    // In a party an intro never skips on its own; members who may seek get
    // the Skip pill as a room seek, and nobody else sees it (D8).
    val introPillAllowed = !inRoom || seekEnabled

    // Auto plus at least one selectable resolution. Offline files have no menu.
    val qualityOptions = remember(state.playbackPlan) {
        playbackQualityMenu(state.playbackPlan?.availableQualities.orEmpty())
    }
    val activeQualityId = state.activeQualityId(qualityOptions)
    val hasQualityMenu = qualityOptions.isNotEmpty()
    // A party plays exactly the room's file: no version picker.
    val hasVersionMenu = state.versions.size > 1 && !inRoom

    // In a party, Back opens the party panel (PlayerScreen); solo backs out.
    val handleBack: () -> Unit = onBack
    val gatedSeek: (Double) -> Unit = { pos -> if (seekEnabled) onSeek(pos) }
    val shownPosition = roomPendingSeekSeconds?.takeIf { inRoom } ?: state.position
    // Resolved profile-wide video intervals; read at press time so a change
    // made in settings applies to the next skip without restarting playback.
    val seekIntervals by viewModel.seekIntervals.collectAsState()
    val gatedSkipForward: () -> Unit = {
        if (seekEnabled) {
            val step = viewModel.seekIntervals.value.forwardSeconds.toDouble()
            if (inRoom) {
                // Read at press time: a second skip before the composition
                // shows the first one's target must still build on it.
                val live = viewModel.uiState.value
                gatedSeek(roomSkipTarget(roomSeekOrigin(live.position), step, live.duration))
            } else {
                onSkipBy(step)
            }
        }
    }
    val gatedSkipBackward: () -> Unit = {
        if (seekEnabled) {
            val step = viewModel.seekIntervals.value.backSeconds.toDouble()
            if (inRoom) {
                val live = viewModel.uiState.value
                gatedSeek(roomSkipTarget(roomSeekOrigin(live.position), -step, live.duration))
            } else {
                onSkipBy(-step)
            }
        }
    }
    val gatedPlayPause: () -> Unit = { if (playPauseEnabled) onPlayPause() }
    val speedEnabled = !inRoom && !inGroup

    val context = LocalContext.current
    val strings = LocalResources.current

    val introSkipState by viewModel.introSkipState.collectAsState()
    val trickplayThumbnail by viewModel.trickplayThumbnail.collectAsState()
    val introSkipCountdownRun by viewModel.introSkipCountdownRun.collectAsState()
    val introSkipTimerRunning by viewModel.introSkipTimerRunning.collectAsState()
    val segmentSkipState by viewModel.segmentSkipState.collectAsState()
    val segmentSkipCountdownRun by viewModel.segmentSkipCountdownRun.collectAsState()
    val segmentSkipTimerRunning by viewModel.segmentSkipTimerRunning.collectAsState()
    // The recap and credits pill, as drawn: it yields to Up Next and to the
    // intro pill, and its only action is a seek, so members who may not seek
    // never see it.
    val visibleSegmentSkipState = if (
        !state.showUpNext && !(introSkipState.isVisible && introPillAllowed) && seekEnabled && !state.isLoading
    ) {
        segmentSkipState
    } else {
        IntroAutoSkipState.Hidden
    }
    // Back while a timed pill is up dismisses it and is consumed; a second Back
    // behaves normally, because by then no pill is showing and this handler is
    // disabled. The pill that returns with the controls does not take Back,
    // and Up Next, which hides the pills, keeps it. The player has no other
    // BackHandler of its own — sheets live in their own dialog windows, so an
    // open sheet's Back never reaches here.
    BackHandler(enabled = !touchesLocked && introSkipState.isTimed && introPillAllowed && !state.showUpNext) {
        viewModel.onDismissIntroPrompt()
    }
    BackHandler(enabled = !touchesLocked && visibleSegmentSkipState.isTimed) { viewModel.onDismissSegmentPrompt() }
    val bufferingPill by viewModel.bufferingPill.collectAsState()
    val bufferingCountdownRun by viewModel.bufferingCountdownRun.collectAsState()
    val bufferingTimerRunning by viewModel.bufferingTimerRunning.collectAsState()
    val bufferingNoticeKind by viewModel.bufferingNotice.collectAsState()
    // Hidden under Next Up, as the intro pill is.
    val bufferingPillShown = bufferingPill.isVisible && !state.showUpNext
    // Back on a buffering pill is consumed: Keep quality on the prompt, hide
    // on the undo. The controller holds its pill while a skip pill shows;
    // should both still be up, the timed skip pill takes Back.
    BackHandler(
        enabled = !touchesLocked && bufferingPillShown &&
            !(introSkipState.isTimed && introPillAllowed) &&
            !visibleSegmentSkipState.isTimed,
    ) {
        viewModel.onBufferingBack()
    }
    // Keep the confirmation visible without exposing a seek action to touch
    // or accessibility. The ordinary Undo button returns on unlock.
    val lockedSkip = touchesLocked && introSkipState is IntroAutoSkipState.Skipped
    var showSkipNotice by remember(lockedSkip) { mutableStateOf(lockedSkip) }
    LaunchedEffect(lockedSkip) {
        if (lockedSkip) {
            kotlinx.coroutines.delay(5_000)
            showSkipNotice = false
        }
    }
    val skipNotice = if (showSkipNotice) {
        PlayerNotice(stringResource(CommonR.string.introSkip_pill_undoCaption), NoticeTone.Info)
    } else null
    val bufferingNotice = bufferingNoticeKind?.let { kind ->
        PlayerNotice(
            stringResource(
                when (kind) {
                    BufferingQualityNotice.LOWERED -> CommonR.string.bufferingQuality_lowered
                    BufferingQualityNotice.CANT_LOWER -> CommonR.string.bufferingQuality_cantLower
                },
            ),
            NoticeTone.Info,
        )
    }
    val sleepTimerState by viewModel.sleepTimerState.collectAsState()
    val sleepTimerDefault by viewModel.sleepTimerDefaultMinutes.collectAsState()
    val videoGravity by viewModel.videoGravity.collectAsState()
    val playbackSpeed by viewModel.playbackSpeed.collectAsState()
    val notice by viewModel.notice.collectAsState()
    val subtitleTools by viewModel.subtitleTools.collectAsState()
    val liveSubtitles by viewModel.liveSubtitleSummary.collectAsState()
    val secondarySubtitles by viewModel.secondarySubtitleState.collectAsState()
    val subtitleSync by viewModel.subtitleSyncState.collectAsState()
    val subtitleSyncNotice by viewModel.subtitleSyncNotice.collectAsState()
    // Pinch-to-scale (iOS parity): pinch-out steps Fit -> Fill -> Stretch,
    // pinch-in steps back, clamped at both ends. No-op steps (already at an
    // end) skip the toast so a clamped pinch stays quiet.
    val stepVideoGravity: (Boolean) -> Unit = { expand ->
        val nextGravity = if (expand) {
            nextMobileVideoGravity(videoGravity)
        } else {
            previousMobileVideoGravity(videoGravity)
        }
        if (nextGravity != videoGravity) {
            viewModel.onSetVideoGravity(nextGravity)
            Toast.makeText(context, strings.getString(mobileVideoGravityLabel(nextGravity)), Toast.LENGTH_SHORT).show()
        }
    }
    // A notice about a remote command from the control socket, shown for a while.
    val remoteMessage by viewModel.remoteMessage.collectAsState()
    LaunchedEffect(remoteMessage?.id) {
        remoteMessage?.let { message ->
            kotlinx.coroutines.delay(message.notice.seconds * 1_000L)
            viewModel.clearRemoteMessage()
        }
    }

    // An AI job that fails while its sheet is closed would otherwise go unseen.
    // It uses the notice surface, which fits the whole reason in landscape.
    var aiFailureNotice by remember { mutableStateOf<PlayerNotice?>(null) }
    val aiJobFailure by viewModel.aiJobFailure.collectAsState()
    LaunchedEffect(aiJobFailure) {
        aiJobFailure?.let { failure ->
            // An open sheet shows the reason itself.
            if (!aiTranslateVisible) {
                aiFailureNotice = PlayerNotice(
                    strings.getString(CommonR.string.player_notice_aiSubtitlesFailed, failure.message.text(context)),
                    NoticeTone.Warning,
                )
            }
            viewModel.consumeAiJobFailure(failure)
        }
    }
    // A session notice outranks the failure below, so the countdown runs only
    // while the failure is the notice on screen.
    LaunchedEffect(aiFailureNotice, notice) {
        if (aiFailureNotice != null && notice == null) {
            kotlinx.coroutines.delay(AI_FAILURE_NOTICE_MS)
            aiFailureNotice = null
        }
    }
    // The buffering notice waits while this one holds the slot, so it keeps
    // its full time for when it can show.
    val aiFailureNoticeShown = aiFailureNotice != null
    SideEffect { viewModel.onAiFailureNoticeChanged(aiFailureNoticeShown) }
    DisposableEffect(viewModel) { onDispose { viewModel.onAiFailureNoticeChanged(false) } }

    // Without a track there is no picker to open to discover a search or
    // creation provider. Probe on reveal in that case, and refresh on entry.
    val subtitleToolsAvailable = state.sessionId != null && state.mediaFileId != null
    val showSearchAction = subtitleToolsAvailable && subtitleTools.providerSearchAvailable == true
    val showTranslateAction = subtitleToolsAvailable && (
        subtitleTools.activeJob != null ||
            (subtitleTools.aiStatus?.enabled == true && state.subtitleTracks.any(::isTranslatableSource)) ||
            (subtitleTools.aiStatus?.transcribeEnabled == true && state.audioTracks.isNotEmpty())
        )
    val hasSubtitles = state.subtitleTracks.isNotEmpty() || showSearchAction || showTranslateAction
    val needsSubtitleProbe = !touchesLocked && subtitleToolsAvailable && !hasSubtitles && (alwaysShowControls || state.showControls)
    LaunchedEffect(needsSubtitleProbe, state.mediaFileId) {
        if (needsSubtitleProbe) viewModel.refreshSubtitleTools()
    }
    LaunchedEffect(trackPicker) {
        if (trackPicker == TrackPicker.Subtitles) viewModel.onTracksSheetOpened()
    }

    val menuHandoff = remember { PlayerMenuHandoff() }
    // A menu that is not drawn (no plan, or Version in a party) must not hide the controls.
    val anyMenuOpen = trackPicker != null || (qualitySheetVisible && hasQualityMenu) ||
        (versionSheetVisible && hasVersionMenu) || settingsSheetVisible ||
        subtitleStyleVisible || sleepTimerVisible || chaptersSheetVisible || statsSheetVisible ||
        subtitleSearchVisible || aiTranslateVisible || companionState.open
    // Next Up and the lock cover the drawer; they end what it was asking for too.
    LaunchedEffect(state.showUpNext, touchesLocked) {
        if (state.showUpNext || touchesLocked) viewModel.companion?.close()
    }
    LifecycleStartEffect(viewModel) {
        viewModel.companion?.setBackground(false)
        onStopOrDispose { viewModel.companion?.setBackground(true) }
    }
    LaunchedEffect(anyMenuOpen) { viewModel.onMenuOpenChanged(anyMenuOpen) }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val menuPresentation = playerMenuPresentationFor(
            widthDp = maxWidth.value,
            heightDp = maxHeight.value,
            tabletopMode = tabletopMode || tabletopPaneHeight != null,
        )
        // A docked menu replaces the controls; the picture beside it stays clear.
        val menuDocked = anyMenuOpen && menuPresentation == PlayerMenuPresentation.Docked
        CompositionLocalProvider(
            LocalPlayerMenuPresentation provides menuPresentation,
            LocalPlayerMenuHandoff provides menuHandoff,
            LocalPlayerMenuDockReporter provides onDockedMenuEdgeChanged,
        ) {
        // Gesture layer stays out of the tree while controls are visible so
        // full-screen pointer handlers cannot consume taps meant for buttons.
        // Nothing to toggle or skip until the item's first frame.
        if (!touchesLocked && !alwaysShowControls && !state.showControls && !state.showUpNext &&
            !state.awaitingFirstFrame && !anyMenuOpen
        ) {
            PlayerGestureHandler(
                onToggleControls = onToggleControls,
                onSkipForward = gatedSkipForward,
                onSkipBackward = gatedSkipBackward,
                seekEnabled = seekEnabled,
                skipBackSeconds = seekIntervals.backSeconds,
                skipForwardSeconds = seekIntervals.forwardSeconds,
                // Paused, 2x has nothing to speed up: a hold leaves the touch free for a drag, as on iOS.
                onFastForwardHold = onFastForwardHold.takeIf { speedEnabled && !state.isPaused },
                onPinchVideoGravity = stepVideoGravity,
                onDismiss = handleBack,
                // Only allow swipe-down-to-dismiss once playback is established —
                // during the initial load a stray volume swipe must not close the
                // player.
                dismissEnabled = state.isPlaying || state.isPaused,
                modifier = Modifier.zIndex(0f),
            )
        }

        // The first load shows only the spinner; the controls arrive with the
        // item's first frame.
        val controlsShown = !touchesLocked && (alwaysShowControls || state.showControls) && !state.showUpNext && !menuDocked &&
            !state.awaitingFirstFrame
        // A skip pill that timed out comes back, untimed, while these controls show.
        LaunchedEffect(controlsShown) { viewModel.onOverlayControlsShownChanged(controlsShown) }
        DisposableEffect(viewModel) { onDispose { viewModel.onOverlayControlsShownChanged(false) } }
        // Up Next draws the spinner in its own video frame.
        if (spinnerVisible && !controlsShown && !state.showUpNext) {
            PlayerLoadingSpinner(modifier = Modifier.align(Alignment.Center))
        }

        AnimatedVisibility(
            visible = isFastForwardHoldActive,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(top = 64.dp)
                .zIndex(3f),
        ) {
            PlayerStatusChip {
                Text(text = "2×", style = PlayerType.PillLabel.copy(fontSize = 15.sp))
            }
        }

        // Notice overlay (top-left). Driven by PlaybackSessionLifecycle.notice — surfaces
        // server-reconnecting / suspend warnings as a transient toast. Stacks above the
        // buffering spinner; fine to obscure briefly during Reconnecting (the spinner is
        // a redundant signal at that point).
        // While the buffering pill shows, the anchor rises above the controls so
        // the pill stays tappable, and drops below the top bar so it covers no
        // control (the sleep timer chip's rule). The live subtitle notice drops
        // too: it stays while playback waits for the first lines.
        val noticeBelowTopBar = controlsShown && (bufferingPillShown || liveSubtitles.notice != null)
        val noticeInsets = if (noticeBelowTopBar && isCompactLandscape(maxWidth, maxHeight)) {
            WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
        } else {
            WindowInsets.safeDrawing
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(noticeInsets)
                .padding(top = if (noticeBelowTopBar) 72.dp else 16.dp, start = 16.dp)
                .zIndex(if (bufferingPillShown) 9f else 0f),
            contentAlignment = Alignment.TopStart,
        ) {
            // A session notice (reconnecting, suspended) outranks an AI failure,
            // and both outrank a buffering notice.
            PlayerNoticeOverlay(
                notice = notice ?: aiFailureNotice ?: skipNotice ?: liveSubtitles.notice?.playerNotice() ?: bufferingNotice,
                bufferingPill = if (bufferingPillShown) bufferingPill else BufferingQualityPill.Hidden,
                bufferingCountdownRun = bufferingCountdownRun,
                bufferingTimerRunning = bufferingTimerRunning,
                bufferingActionsEnabled = !touchesLocked,
                onBufferingLower = viewModel::onBufferingLower,
                onBufferingKeep = viewModel::onBufferingKeep,
                onBufferingRestore = viewModel::onBufferingRestore,
            )
        }

        // Subtitle sync card (top-right, below the top bar's actions): follows
        // a sync this viewer started, whether or not the controls show.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(top = 72.dp, end = 16.dp)
                .zIndex(9f),
            contentAlignment = Alignment.TopEnd,
        ) {
            SubtitleSyncCard(
                notice = subtitleSyncNotice,
                onDismiss = if (touchesLocked) null else viewModel::dismissSubtitleSyncNotice,
            )
        }

        // Remote command notice (top-center), shown for a few
        // seconds regardless of controls visibility. zIndex above the controls
        // layer + WT badge so it's never obscured.
        remoteMessage?.let { message ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(top = 64.dp)
                    .zIndex(10f),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier
                        .padding(horizontal = 16.dp)
                        .widthIn(max = 420.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(PlayerChrome.Smoke)
                        .border(1.dp, PlayerChrome.PanelStroke, RoundedCornerShape(16.dp))
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                ) {
                    Text(
                        text = message.notice.title.text(),
                        style = PlayerType.HudTitle,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    // The server lets a message run to 2,048 characters.
                    Text(
                        text = message.notice.text.text(),
                        style = PlayerType.RowTitle,
                        textAlign = TextAlign.Center,
                        maxLines = 8,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // Watch Party status (top-center): the room's status line, or the
        // member count, and the code for the host. Stays visible regardless of
        // controls visibility so members always know the room status.
        if (roomSnapshot != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(top = 16.dp),
                contentAlignment = Alignment.TopCenter,
            ) {
                PlayerStatusChip {
                    Icon(
                        imageVector = Icons.Rounded.Groups,
                        contentDescription = null,
                        tint = PlayerChrome.Paper,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    val label = roomStatus
                        ?: pluralStringResource(CommonR.plurals.player_watchParty_memberCount, roomSnapshot.memberCount, roomSnapshot.memberCount)
                    Text(
                        text = label,
                        style = PlayerType.PillLabel.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium),
                        maxLines = 2,
                        modifier = Modifier.widthIn(max = 360.dp),
                    )
                    if (isRoomHost && roomSnapshot.code.isNotBlank()) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = stringResource(CommonR.string.player_watchParty_code, roomSnapshot.code), style = PlayerType.Time.copy(color = PlayerChrome.Graphite))
                    }
                }
            }
        }

        // Keep the timer visible when the controls hide, including under touch lock.
        val sleepTimerTopPadding = if (controlsShown) 72.dp else 16.dp
        AnimatedVisibility(
            visible = sleepTimerState is SleepTimerState.Active,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(top = sleepTimerTopPadding, end = 16.dp)
                .zIndex(2f),
        ) {
            val active = sleepTimerState as? SleepTimerState.Active
            if (active != null) {
                SleepTimerChip(remainingSeconds = active.remainingSeconds)
            }
        }

        // Status messages keep updating. Remove every transport, skip action
        // and menu from hit testing and accessibility until the viewer unlocks.
        if (touchesLocked) return@CompositionLocalProvider

        // Lift captions only when the controls and video share the same pane.
        var bottomReach by remember { mutableStateOf(0.dp) }
        var captionReach by remember { mutableStateOf(0.dp) }
        var topReach by remember { mutableStateOf(0.dp) }
        val controlsOverVideo = controlsShown && !tabletopMode
        val reachPx = with(LocalDensity.current) { if (controlsOverVideo) captionReach.roundToPx() else 0 }
        val topReachPx = with(LocalDensity.current) { if (controlsOverVideo) topReach.roundToPx() else 0 }
        LaunchedEffect(topReachPx, reachPx) { onControlsReachChanged(topReachPx, reachPx) }
        DisposableEffect(Unit) { onDispose { onControlsReachChanged(0, 0) } }

        // Transport controls (shown/hidden with animation)
        AnimatedVisibility(
            visible = controlsShown,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .fillMaxSize()
                .zIndex(1f)
                .pointerInput(controlsShown, alwaysShowControls) {
                    if (controlsShown && !alwaysShowControls) detectTapGestures { onToggleControls() }
                },
        ) {
            PlayerControls(
                title = state.title,
                subtitle = state.displaySubtitle(),
                eyebrow = playerEyebrow(state),
                audioLabel = if (state.audioTracks.size > 1) {
                    playerAudioLabel(state.audioTracks, state.selectedAudioIndex)
                } else null,
                subtitleLabel = if (hasSubtitles) {
                    playerSubtitleLabel(state.subtitleTracks, state.selectedSubtitleIndex)
                } else null,
                subtitlesActive = state.selectedSubtitleIndex >= 0,
                pictureInPictureAvailable = pictureInPictureAvailable,
                onEnterPictureInPicture = onEnterPictureInPicture,
                isPlaying = state.isPlaying,
                isPaused = state.isPaused,
                isLoading = spinnerVisible,
                position = shownPosition,
                duration = state.duration,
                showTotal = showTotal,
                onToggleTime = {
                    showTotal = !showTotal
                    viewModel.showControls()
                },
                bufferedPosition = state.bufferedPosition,
                chapters = state.chapters,
                markers = state.markerTimeline,
                isOrientationLocked = isOrientationLocked,
                orientationLockSupported = orientationLockSupported,
                tabletopMode = tabletopMode,
                playbackSpeed = if (speedEnabled) playbackSpeed else 1.0,
                playbackSpeedEnabled = speedEnabled,
                // A shuffle replaces the series order: no sequential next episode.
                nextEpisode = state.nextEpisode.takeUnless { inRoom || state.shuffle != null },
                brightnessFraction = brightnessFraction,
                seekEnabled = seekEnabled,
                playPauseEnabled = playPauseEnabled,
                onBack = handleBack,
                onPlayPause = gatedPlayPause,
                onSeek = gatedSeek,
                skipBackSeconds = seekIntervals.backSeconds,
                skipForwardSeconds = seekIntervals.forwardSeconds,
                onSkipForward = gatedSkipForward,
                onSkipBackward = gatedSkipBackward,
                onToggleOrientationLock = onToggleOrientationLock,
                onOpenTracks = { trackPicker = it },
                onOpenSettings = { settingsSheetVisible = true },
                catchUp = companionState.offer,
                onOpenCatchUp = { viewModel.companion?.open() },
                onSetPlaybackSpeed = viewModel::onSetPlaybackSpeed,
                onPlayNextEpisode = viewModel::playUpNextNow,
                onSetBrightness = onSetBrightness,
                onScrubbingChange = viewModel::onScrubbingChanged,
                scrubThumbnail = trickplayThumbnail,
                onScrubTarget = viewModel::showTrickplay,
                castSlot = castSlot,
                onOpenRooms = onOpenRooms,
                onBottomReachChanged = { timeline, captions ->
                    bottomReach = timeline
                    captionReach = captions
                },
                onTopReachChanged = { topReach = it },
            )
        }

        // The measured reach includes the bottom safe inset on tabletop.
        val bottomEndSlotModifier = Modifier
            .align(Alignment.BottomEnd)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .padding(bottom = maxOf(120.dp, bottomReach + 8.dp), end = 24.dp)
            .zIndex(2f)

        // Intro skip pill (Hidden / Asking / Skipped).
        // Shares the bottom-end slot with the Up Next card; intro and credits
        // never overlap in practice, but the card wins the slot if both could show.
        if (!state.showUpNext && introPillAllowed) {
            Box(
                modifier = bottomEndSlotModifier,
                contentAlignment = Alignment.BottomEnd,
            ) {
                IntroAutoSkipBanner(
                    state = introSkipState,
                    onSelect = {
                        if (seekEnabled) viewModel.selectIntroPromptTarget()?.let { target ->
                            if (inRoom) onRoomMarker(target, RoomTransportIntent.SkipIntro)
                            else onSeek(target)
                        }
                    },
                    totalSeconds = viewModel.introSkipTotalSeconds,
                    countdownRun = introSkipCountdownRun,
                    timerRunning = introSkipTimerRunning,
                )
            }
        }

        // Recap and credits pill: timed like the intro pill, and back without a
        // timer while the controls show after it timed out.
        if (visibleSegmentSkipState.isVisible) {
            val target = markerSkipTarget(state.position, state.markerTimeline)
            Box(modifier = bottomEndSlotModifier, contentAlignment = Alignment.BottomEnd) {
                IntroAutoSkipBanner(
                    state = visibleSegmentSkipState,
                    onSelect = {
                        if (seekEnabled) viewModel.selectSegmentPromptTarget()?.let { seconds ->
                            if (inRoom && target?.kind == ManualMarkerKind.Recap) {
                                onRoomMarker(seconds, RoomTransportIntent.SkipRecap)
                            } else onSeek(seconds)
                        }
                    },
                    totalSeconds = viewModel.introSkipTotalSeconds,
                    countdownRun = segmentSkipCountdownRun,
                    timerRunning = segmentSkipTimerRunning,
                    skipLabel = stringResource(
                        if (target?.kind == ManualMarkerKind.Recap) {
                            CommonR.string.marker_skipRecap
                        } else {
                            CommonR.string.marker_skipCredits
                        },
                    ),
                )
            }
        }

        var retainedUpNextInfo by remember { mutableStateOf<PlayerViewModel.NextEpisodeInfo?>(null) }
        LaunchedEffect(state.showUpNext, state.nextEpisode) {
            state.nextEpisode?.let { retainedUpNextInfo = it }
            if (!state.showUpNext) {
                kotlinx.coroutines.delay(220)
                retainedUpNextInfo = null
            }
        }

        // Full-screen Next-Up screen (iOS PlayerNextUpScreen parity — replaced
        // the old compact corner card). The countdown ring's total is the
        // largest countdown value seen since the screen appeared (the pre-end
        // countdown tracks real remaining time, so there is no fixed total).
        var upNextCountdownTotal by remember { mutableStateOf(0) }
        LaunchedEffect(state.showUpNext, state.upNextCountdownSeconds) {
            if (!state.showUpNext) {
                upNextCountdownTotal = 0
            } else {
                state.upNextCountdownSeconds?.let { seconds ->
                    if (seconds > upNextCountdownTotal) upNextCountdownTotal = seconds
                }
            }
        }
        AnimatedVisibility(
            visible = state.showUpNext,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.zIndex(3f),
        ) {
            PlayerNextUpScreen(
                // The retained card covers the fade-out only; a shuffle that
                // can no longer play anything shows Finished while open.
                nextEpisode = state.nextEpisode
                    ?: retainedUpNextInfo.takeUnless { state.showUpNext && state.shuffle != null },
                lookup = state.nextUpLookup,
                finishedTitle = state.finishedTitle,
                finishedItemIsEpisode = state.contentType == "episode",
                starting = state.isNextUpTransitioning,
                onVideoBoundsChanged = onNextUpVideoBoundsChanged,
                spinnerVisible = spinnerVisible,
                onDeckItems = state.onDeckItems,
                videoEnded = state.upNextVideoEnded,
                countdownSeconds = state.upNextCountdownSeconds,
                countdownTotalSeconds = upNextCountdownTotal.coerceAtLeast(1),
                autoPlayEnabled = viewModel.autoPlayNextEnabled.collectAsState().value,
                onPlayNow = viewModel::playUpNextNow,
                onKeepWatching = viewModel::dismissUpNext,
                onToggleAutoPlay = {
                    viewModel.onSetAutoPlayNext(!viewModel.autoPlayNextEnabled.value)
                },
                onPlayOnDeckItem = viewModel::playOnDeckItemNow,
                onBack = handleBack,
                compactTabletop = tabletopMode,
                shuffle = state.shuffle,
                startFailure = state.upNextStartFailure,
                earlyEnd = state.upNextEarlyEnd,
                onPickAnother = viewModel::pickAnotherShuffle,
                onStopShuffling = {
                    // Stop shuffling leaves the player, back to where the shuffle started.
                    viewModel.stopShuffling()
                    handleBack()
                },
            )
        }

        // Player menus. In landscape they dock beside the picture (see
        // PlayerMenu); the controls step aside while one is open.
        // Audio and Subtitles each open their own picker.
        TracksSheet(
            picker = trackPicker,
            audioTracks = state.audioTracks,
            selectedAudioIndex = state.selectedAudioIndex,
            subtitles = state.subtitleTracks,
            selectedSubtitleIndex = state.selectedSubtitleIndex,
            preferredSubtitleLanguage = state.preferredTextLanguage ?: state.offlineSubtitleLanguage,
            onSelectAudio = onSelectAudio,
            onSelectSubtitle = onSelectSubtitle,
            onDismiss = { trackPicker = null },
            showSearchAction = showSearchAction,
            showTranslateAction = showTranslateAction,
            onSearchSubtitles = {
                trackPicker = null
                subtitleSearchVisible = true
            },
            onTranslateWithAi = {
                trackPicker = null
                aiTranslateVisible = true
            },
            subtitleStatus = subtitleSync::statusLabelFor,
            timingActions = subtitleSync.timingActionsFor(
                state.subtitleTracks.getOrNull(state.selectedSubtitleIndex)?.syncKey
                    .takeIf { liveSubtitles.track == null },
            ),
            onSyncSubtitle = viewModel::requestSubtitleSync,
            onResetTiming = viewModel::resetSubtitleTiming,
            tabletopPaneHeight = tabletopPaneHeight,
            liveSubtitleLabel = liveSubtitles.track?.menuLabel(),
            secondarySubtitles = secondarySubtitles,
            onSelectSecondarySubtitle = viewModel::selectSecondarySubtitle,
        )

        if (subtitleSearchVisible) {
            SubtitleSearchSheet(
                tools = subtitleTools,
                preferredLanguage = state.preferredTextLanguage,
                onSearch = viewModel::searchSubtitles,
                onDownload = viewModel::downloadSubtitle,
                onDismiss = {
                    subtitleSearchVisible = false
                    viewModel.onSearchSheetClosed()
                },
                onBack = {
                    subtitleSearchVisible = false
                    trackPicker = TrackPicker.Subtitles
                    viewModel.onSearchSheetClosed()
                },
                tabletopPaneHeight = tabletopPaneHeight,
            )
        }

        if (aiTranslateVisible) {
            AiTranslateSheet(
                tools = subtitleTools,
                subtitleTracks = state.subtitleTracks,
                audioTracks = state.audioTracks,
                spokenLanguage = state.audioTracks.getOrNull(state.selectedAudioIndex)?.language,
                preferredLanguage = state.preferredTextLanguage,
                onRefreshQuota = viewModel::refreshAiQuota,
                onSubmit = viewModel::startAiJob,
                onCancelJob = viewModel::cancelAiJob,
                onDismiss = {
                    aiTranslateVisible = false
                    viewModel.onTranslateSheetClosed()
                },
                onBack = {
                    aiTranslateVisible = false
                    trackPicker = TrackPicker.Subtitles
                    viewModel.onTranslateSheetClosed()
                },
                tabletopPaneHeight = tabletopPaneHeight,
            )
        }

        viewModel.companion?.takeIf { companionState.open }?.let { companion ->
            CatchUpSheet(
                state = companionState,
                companion = companion,
                canSeek = seekEnabled,
                onPlayFrom = { seconds ->
                    gatedSeek(seconds)
                    // A moment chosen is a moment to watch. In a room or a group everyone's play state stays.
                    if (!inRoom && !inGroup && viewModel.uiState.value.isPaused) gatedPlayPause()
                },
                tabletopPaneHeight = tabletopPaneHeight,
            )
        }

        if (qualitySheetVisible && hasQualityMenu) {
            PlaybackQualitySheet(
                options = qualityOptions,
                activeId = activeQualityId,
                // A learned limit holds this Auto plan down.
                autoLimitedAfterBuffering = state.playbackPlan?.bandwidthLimit != null &&
                    activeQualityId == PLAYBACK_QUALITY_AUTO,
                inRoom = inRoom,
                onSelect = viewModel::onSelectQuality,
                onDismiss = { qualitySheetVisible = false },
                onBack = { settingsSheetVisible = true },
                tabletopPaneHeight = tabletopPaneHeight,
            )
        }

        if (versionSheetVisible && hasVersionMenu) {
            VersionSelector(
                versions = state.versions,
                selectedIndex = state.selectedVersionIndex,
                onSelect = onSelectVersion,
                onDismiss = { versionSheetVisible = false },
                onBack = { settingsSheetVisible = true },
                tabletopPaneHeight = tabletopPaneHeight,
            )
        }

        val subtitlesFollowSystemCaptions by viewModel.subtitleBrightnessState.matchesDevice.collectAsState()

        // Glass-style playback settings sheet (speed / aspect / HDR / auto-skip / auto-play)
        PlayerSettingsSheet(
            isVisible = settingsSheetVisible,
            onDismiss = { settingsSheetVisible = false },
            playbackSpeed = playbackSpeed,
            onSetPlaybackSpeed = viewModel::onSetPlaybackSpeed,
            videoGravity = videoGravity,
            onSetVideoGravity = viewModel::onSetVideoGravity,
            letterboxExpansion = viewModel.letterboxExpansion.collectAsState().value,
            onSetLetterboxExpansion = viewModel::onSetLetterboxExpansion,
            introSkipMode = viewModel.introSkipMode.collectAsState().value,
            onSetIntroSkipMode = viewModel::onSetIntroSkipMode,
            autoPlayNextEnabled = viewModel.autoPlayNextEnabled.collectAsState().value,
            onSetAutoPlayNext = viewModel::onSetAutoPlayNext,
            hdrEnabled = viewModel.hdrEnabled.collectAsState().value,
            onSetHdrEnabled = viewModel::onSetHdrEnabled,
            dolbyVisionEnabled = viewModel.dolbyVisionEnabled.collectAsState().value,
            onSetDolbyVisionEnabled = viewModel::onSetDolbyVisionEnabled,
            showPlaybackSpeed = speedEnabled,
            showQuality = hasQualityMenu,
            qualityLabel = playbackQualityValueLabel(qualityOptions, activeQualityId, state.qualityPreference).text(),
            onOpenQuality = {
                settingsSheetVisible = false
                qualitySheetVisible = true
            },
            showVersion = hasVersionMenu,
            versionLabel = playerVersionLabel(state.versions, state.selectedVersionIndex),
            onOpenVersion = {
                settingsSheetVisible = false
                versionSheetVisible = true
            },
            chapterLabel = if (seekEnabled && state.chapters.isNotEmpty()) {
                chapterTitleAt(state.chapters, shownPosition).orEmpty()
            } else null,
            onOpenChapters = { chaptersSheetVisible = true },
            rotateLabel = if (orientationLockSupported) {
                stringResource(
                    if (landscape) CommonR.string.player_orientation_rotateToPortrait
                    else CommonR.string.player_orientation_rotateToLandscape,
                )
            } else null,
            onRotate = onRotate,
            onLockTouches = onLockTouches,
            subtitleStyleLabel = if (subtitlesFollowSystemCaptions) {
                stringResource(CommonR.string.player_subtitles_usingDevice)
            } else {
                subtitleStyleSummary(viewModel.subtitleAppearance.collectAsState().value)
            },
            onOpenSubtitleStyle = {
                settingsSheetVisible = false
                subtitleStyleVisible = true
            },
            onOpenSleepTimer = {
                settingsSheetVisible = false
                sleepTimerVisible = true
            },
            stats = state.stats,
            playMethod = playMethodLabel(state.playbackPlan, state.playsLocalFile, LocalResources.current),
            onOpenPlaybackStats = {
                settingsSheetVisible = false
                statsSheetVisible = true
            },
            audioDelayMs = viewModel.audioDelayMs.collectAsState().value,
            audioDelayEnabled = viewModel.audioOutputPath.collectAsState().value.allowsAudioDelay(
                planClaimsPassthrough = state.playbackPlan?.claims?.audio?.passthrough,
            ),
            onSetAudioDelay = viewModel::onSetAudioDelay,
            subtitleDelayMs = viewModel.subtitleDelayMs.collectAsState().value,
            subtitleDelaySavedToProfile = viewModel.subtitleDelaySavedToProfile.collectAsState().value,
            onSetSubtitleDelay = viewModel::onSetSubtitleDelay,
            sleepTimerState = sleepTimerState,
            tabletopPaneHeight = tabletopPaneHeight,
        )

        PlaybackStatsSheet(
            isVisible = statsSheetVisible,
            sections = if (statsSheetVisible) {
                state.statsSections(if (speedEnabled) playbackSpeed else 1.0, secondarySubtitles.selected)
            } else {
                emptyList()
            },
            onDismiss = { statsSheetVisible = false },
            onBack = {
                statsSheetVisible = false
                settingsSheetVisible = true
            },
            tabletopPaneHeight = tabletopPaneHeight,
        )

        // A guest can lose permission while the chapter picker is open.
        ChaptersSheet(
            isVisible = chaptersSheetVisible,
            chapters = state.chapters,
            position = state.position,
            duration = state.duration,
            onSelect = { idx ->
                viewModel.onSeekToChapter(idx)?.let(gatedSeek)
            },
            onDismiss = { chaptersSheetVisible = false },
            onBack = { settingsSheetVisible = true },
            tabletopPaneHeight = tabletopPaneHeight,
        )

        // Subtitle styling sheet — opened from the "Subtitle Style" row in
        // PlayerSettingsSheet. Material 3 sheets can't nest, so the parent sheet
        // dismisses itself before we open this one.
        SubtitleStyleSheet(
            isVisible = subtitleStyleVisible,
            appearance = viewModel.subtitleAppearance.collectAsState().value,
            showTextOpacity = viewModel.subtitleTextOpacitySupported.collectAsState().value,
            onUpdate = viewModel::onEditSubtitleAppearance,
            brightness = viewModel.subtitleBrightnessState.let { brightness ->
                if (!brightness.supported.collectAsState().value) return@let null
                SubtitleBrightnessControls(
                    brightness = brightness.brightness.collectAsState().value,
                    activeRange = brightness.activeDynamicRange.collectAsState().value,
                    deviceOverride = brightness.deviceOverride.collectAsState().value,
                    enabled = !subtitlesFollowSystemCaptions,
                    onChange = brightness::setBrightness,
                    onDeviceOverrideChanged = brightness::setDeviceOverride,
                )
            },
            followsSystemCaptions = subtitlesFollowSystemCaptions,
            onDismiss = { subtitleStyleVisible = false },
            onBack = {
                subtitleStyleVisible = false
                settingsSheetVisible = true
            },
            tabletopPaneHeight = tabletopPaneHeight,
        )

        // Sleep timer picker — opened from the "Sleep Timer" row in
        // PlayerSettingsSheet. Same nested-sheet caveat as Subtitle Style above.
        SleepTimerSheet(
            isVisible = sleepTimerVisible,
            activeState = sleepTimerState,
            defaultMinutes = sleepTimerDefault,
            onStart = viewModel::onStartSleepTimer,
            onCancel = viewModel::onCancelSleepTimer,
            onDismiss = { sleepTimerVisible = false },
            onBack = {
                sleepTimerVisible = false
                settingsSheetVisible = true
            },
            tabletopPaneHeight = tabletopPaneHeight,
        )
        }
    }
}

/**
 * Sleep-timer status pill anchored top-right. Shows clock icon + "23m 17s"
 * remaining countdown. Non-interactive in v1 — cancel via the bottom sheet.
 */
@Composable
private fun SleepTimerChip(remainingSeconds: Int) {
    PlayerStatusChip {
        Icon(
            imageVector = Icons.Rounded.Bedtime,
            contentDescription = stringResource(CommonR.string.player_sleepTimer_active),
            tint = PlayerChrome.Paper,
            modifier = Modifier.size(14.dp),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(text = formatRemaining(remainingSeconds), style = PlayerType.Time)
    }
}

/** A small capsule for status that sits on the picture. Darker than a button, as it holds only text. */
@Composable
private fun PlayerStatusChip(content: @Composable RowScope.() -> Unit) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(Color.Black.copy(alpha = 0.55f))
            .border(1.dp, PlayerChrome.DiscRim, RoundedCornerShape(20.dp))
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/**
 * The small line above the title: "MOVIE · 2026", or "SEVERANCE · S2:E4" for
 * an episode, whose title is then the episode's own.
 */
@Composable
internal fun playerEyebrow(state: PlayerViewModel.PlayerUiState): String {
    val series = state.seriesTitle?.takeIf { it.isNotBlank() }
    if (series != null) {
        val code = if (state.seasonNumber != null && state.episodeNumber != null) {
            EpisodeLabel.text(
                state.seasonNumber, state.episodeNumber, state.episodeLabels, state.episodeAirDate, EpisodeCodeStyle.Colon,
            ).text()
        } else {
            null
        }
        return listOfNotNull(series, code).joinToString(" · ")
    }
    val kind = when {
        state.contentType == "movie" -> stringResource(CommonR.string.player_eyebrow_movie)
        else -> null
    }
    return listOfNotNull(kind, state.subtitle.takeIf { it.isNotBlank() }).joinToString(" · ")
}

/** "Large · White · Box" for the settings menu's Subtitle style row. */
@Composable
internal fun subtitleStyleSummary(appearance: org.siloserver.silo.model.settings.SubtitleAppearance): String {
    val size = stringResource(
        when (appearance.fontSize) {
            org.siloserver.silo.model.settings.SubtitleFontSizePreset.Small -> CommonR.string.player_subtitles_size_small
            org.siloserver.silo.model.settings.SubtitleFontSizePreset.Medium -> CommonR.string.player_subtitles_size_medium
            org.siloserver.silo.model.settings.SubtitleFontSizePreset.Large -> CommonR.string.player_subtitles_size_large
            org.siloserver.silo.model.settings.SubtitleFontSizePreset.XLarge -> CommonR.string.player_subtitles_size_extraLarge
            else -> CommonR.string.player_subtitles_size_largest
        },
    )
    val background = stringResource(
        when (appearance.backgroundStyle) {
            org.siloserver.silo.model.settings.SubtitleBackgroundStylePreset.Box -> CommonR.string.player_subtitles_background_box
            org.siloserver.silo.model.settings.SubtitleBackgroundStylePreset.Shadow -> CommonR.string.player_subtitles_background_shadow
            org.siloserver.silo.model.settings.SubtitleBackgroundStylePreset.Outline -> CommonR.string.player_subtitles_background_outline
            else -> CommonR.string.player_hud_subtitleBackgroundNone
        },
    )
    return "$size · $background"
}

// Directional gravity steps, clamped at both ends (iOS nextVideoGravity /
// previousVideoGravity in MobilePlayerGestureLayer — no wrap-around).
internal fun nextMobileVideoGravity(current: String): String = when (current) {
    "fit" -> "fill"
    "fill" -> "stretch"
    "stretch" -> "stretch"
    else -> "fill"
}

internal fun previousMobileVideoGravity(current: String): String = when (current) {
    "stretch" -> "fill"
    "fill" -> "fit"
    else -> "fit"
}

@androidx.annotation.StringRes
internal fun mobileVideoGravityLabel(value: String): Int = when (value) {
    "fill" -> CommonR.string.player_aspect_fill
    "stretch" -> CommonR.string.player_aspect_stretch
    else -> CommonR.string.player_aspect_fit
}

/**
 * Current version for the Playback menu.
 */
@Composable
internal fun playerVersionLabel(
    versions: List<org.siloserver.silo.model.catalog.FileVersion>,
    selectedIndex: Int,
): String {
    val version = versions.getOrNull(selectedIndex) ?: return stringResource(CommonR.string.player_versions_auto)
    val unknownResolution = stringResource(CommonR.string.player_versions_unknownResolution)
    return buildString {
        version.editionLabel?.let { append(it).append(" · ") }
        append(version.resolution ?: unknownResolution)
        if (version.hdr) append(" HDR")
    }
}

@Composable
internal fun playerAudioLabel(
    tracks: List<org.siloserver.silo.model.catalog.AudioTrack>,
    selectedIndex: Int,
): String {
    val track = tracks.getOrNull(selectedIndex) ?: return stringResource(CommonR.string.player_tracks_audioDefault)
    // Language first, not title: a container's audio title is often the full
    // codec string ("ATSC A/52B (AC-3, E-AC-3)") and swamps the row.
    val strings = trackLabelStrings()
    val presentation = audioTrackPresentation(track, selectedIndex, strings)
    return listOfNotNull(presentation.title, audioChannelsDisplayName(track.channels, strings)).joinToString(" · ")
}

@Composable
internal fun playerSubtitleLabel(
    tracks: List<org.siloserver.silo.model.playback.PlayerSubtitleInfo>,
    selectedIndex: Int,
): String {
    val off = stringResource(CommonR.string.player_tracks_subtitlesOff)
    if (selectedIndex < 0) return off
    return subtitleTrackShortLabel(tracks.getOrNull(selectedIndex), selectedIndex, trackLabelStrings()) ?: off
}

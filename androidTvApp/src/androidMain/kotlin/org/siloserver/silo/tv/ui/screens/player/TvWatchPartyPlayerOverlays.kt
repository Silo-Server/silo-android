package org.siloserver.silo.tv.ui.screens.player

import org.siloserver.silo.common.i18n.uiText
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.i18n.stringResourceWithNames
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.zIndex
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.siloserver.silo.common.ui.components.rememberProfileServerUrl
import org.siloserver.silo.common.watchparty.WatchPartyPreviews
import org.siloserver.silo.model.watchtogether.MemberRole
import org.siloserver.silo.model.watchtogether.RoomPhase
import org.siloserver.silo.model.watchtogether.RoomSnapshot
import org.siloserver.silo.model.watchtogether.SetSelectionRequest
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.WatchPartySelection
import org.siloserver.silo.repository.WatchTogetherRepository
import org.siloserver.silo.tv.ui.components.rememberTvDialogInitialFocus
import org.siloserver.silo.tv.ui.focus.TvRestoreFocusOnModalDismiss
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.focus.tvModalFocusBoundary
import org.siloserver.silo.tv.ui.screens.watchparty.PARTY_KEY_OPTIONS
import org.siloserver.silo.tv.ui.screens.watchparty.TvPartyNotice
import org.siloserver.silo.tv.ui.screens.watchparty.TvPartyPickMode
import org.siloserver.silo.tv.ui.screens.watchparty.TvPartyRoomActions
import org.siloserver.silo.tv.ui.screens.watchparty.TvWatchPartyConfirmDialog
import org.siloserver.silo.tv.ui.screens.watchparty.TvWatchPartyInvitePage
import org.siloserver.silo.tv.ui.screens.watchparty.TvWatchPartyOptionsOverlay
import org.siloserver.silo.tv.ui.screens.watchparty.TvWatchPartyPicker
import org.siloserver.silo.tv.ui.screens.watchparty.TvWatchPartyRoomView
import org.siloserver.silo.tv.ui.screens.watchparty.rememberTvPartyFocus
import org.siloserver.silo.tv.ui.screens.watchparty.rememberTvStagedPreview
import org.siloserver.silo.tv.ui.screens.watchparty.rememberTvWatchPartyReconnectNotice
import org.siloserver.silo.tv.ui.screens.watchparty.tvPartyAnchorKey
import org.siloserver.silo.tv.ui.screens.watchparty.tvWatchPartyLeftBehind
import org.siloserver.silo.tv.ui.screens.watchparty.tvWatchPartyNameList
import org.siloserver.silo.tv.ui.screens.watchparty.tvWatchPartyWaitingFor
import org.siloserver.silo.tv.ui.theme.DarkBackground
import org.siloserver.silo.viewmodel.WatchPartyItem
import org.siloserver.silo.viewmodel.memberState
import org.siloserver.silo.watchtogether.WatchPartyAvailabilityRepository
import org.siloserver.silo.watchtogether.watchPartyEligibility
import org.siloserver.silo.watchtogether.watchPartyErrorText
import org.siloserver.silo.watchtogether.watchPartyInviteUrl
import org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs

/**
 * The Watch Party layer over the TV player: the non-focusable status overlay
 * and the party panel that Back opens over the retained player.
 *
 * The panel is a focusable popup; the player keeps running underneath and
 * closing the panel never tears it down. Focus returns to the player when it
 * closes. Kept out of [TvPlayerScreen] so that composable stays within ART's
 * JIT method-size limit.
 */
@Composable
internal fun TvWatchPartyPlayerOverlays(
    watchParty: TvWatchPartyScreenController,
    panelOpen: Boolean,
    isInPictureInPictureMode: Boolean,
    playerFocus: FocusRequester,
    playerFocused: Boolean,
    onPanelOpenChange: (Boolean) -> Unit,
    /** The player's terminal exit; it leaves the party on the way out. */
    exit: () -> Unit,
    repository: WatchTogetherRepository = koinInject(),
    previews: WatchPartyPreviews = koinInject(),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val room by watchParty.playback.room.collectAsState()
    val latestPlayerFocused by rememberUpdatedState(playerFocused)
    if (!isInPictureInPictureMode && !panelOpen) {
        TvWatchPartyStatusOverlay(watchParty = watchParty, room = room, repository = repository)
    }
    if (!isInPictureInPictureMode && panelOpen) {
        val titleFinished by watchParty.playback.titleFinished.collectAsState()
        TvWatchPartyPanel(
            room = room,
            playbackEnded = titleFinished,
            repository = repository,
            onClose = { onPanelOpenChange(false) },
            onReturnToLobby = {
                onPanelOpenChange(false)
                scope.launch {
                    val result = repository.stopPlayback()
                    if (result !is ApiResult.Success) {
                        Toast.makeText(
                            context,
                            watchPartyErrorText(result, uiText(CommonR.string.player_watchParty_stopFailed)).text(context),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            },
            onReplaceTitle = { item, playing ->
                previews.put(item)
                scope.launch {
                    val result = repository.replaceSelection(
                        SetSelectionRequest(item.contentId, item.fileId, item.libraryId),
                        playing,
                    )
                    if (result !is ApiResult.Success) {
                        Toast.makeText(
                            context,
                            watchPartyErrorText(result, uiText(CommonR.string.watchParty_error_switchPartyTo, item.title)).text(context),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            },
            onLeave = {
                onPanelOpenChange(false)
                exit()
            },
            onEndForEveryone = {
                onPanelOpenChange(false)
                watchParty.endForEveryone()
                exit()
            },
        )
    }
    TvRestoreFocusOnModalDismiss(
        visible = panelOpen && !isInPictureInPictureMode,
        opener = playerFocus,
        isOpenerFocused = { latestPlayerFocused },
    )
}

/**
 * Status that explains what the party is doing, top-center. Never focusable
 * and never announced on every update; it only reports.
 */
@Composable
private fun TvWatchPartyStatusOverlay(
    watchParty: TvWatchPartyScreenController,
    room: RoomSnapshot?,
    repository: WatchTogetherRepository,
) {
    val catchingUp by watchParty.playback.catchingUp.collectAsState()
    val connection by repository.connectionState.collectAsState()
    val reconnect = rememberTvWatchPartyReconnectNotice(connection = connection, inRoom = room != null)

    // "Continuing without …": members the room stopped waiting for, shown
    // for a few seconds each time the room leaves someone behind.
    var leftBehind by remember { mutableStateOf<List<String>>(emptyList()) }
    var leftBehindNonce by remember { mutableIntStateOf(0) }
    LaunchedEffect(watchParty) {
        var previous: RoomSnapshot? = null
        watchParty.playback.room.collect { next ->
            val names = tvWatchPartyLeftBehind(previous, next)
            if (names.isNotEmpty()) {
                leftBehind = names
                leftBehindNonce++
            }
            previous = next
        }
    }
    LaunchedEffect(leftBehindNonce) {
        if (leftBehindNonce == 0) return@LaunchedEffect
        delay(LEFT_BEHIND_NOTICE_MS)
        leftBehind = emptyList()
    }

    val playing = room?.phase == RoomPhase.Playing
    val hostAway = playing && room?.selfRole != MemberRole.Host && room?.hostConnected == false
    val waitingFor = if (catchingUp) null else tvWatchPartyWaitingFor(room)
    if (reconnect == null && !hostAway && !catchingUp && waitingFor == null && leftBehind.isEmpty()) return

    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = 20.dp)
            .zIndex(6f),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (reconnect != null) TvPartyNotice(title = reconnect)
            if (hostAway) {
                TvPartyNotice(
                    title = stringResource(CommonR.string.player_watchParty_hostDisconnected),
                    detail = stringResource(CommonR.string.player_watchParty_hostAwayNote),
                )
            }
            if (catchingUp) {
                TvPartyNotice(
                    title = stringResource(CommonR.string.player_watchParty_catchingUp),
                    detail = stringResource(CommonR.string.player_watchParty_keptPlaying)
                        .takeIf { room?.selfIgnoreWait == true },
                )
            }
            if (waitingFor != null) {
                TvPartyNotice(
                    title = if (waitingFor.isEmpty()) {
                        stringResource(CommonR.string.player_watchParty_syncing)
                    } else {
                        stringResourceWithNames(CommonR.string.player_watchParty_syncingWaitingFor, tvWatchPartyNameList(waitingFor))
                    },
                )
            }
            if (leftBehind.isNotEmpty()) {
                TvPartyNotice(
                    title = stringResourceWithNames(CommonR.string.player_watchParty_continuingWithout, tvWatchPartyNameList(leftBehind)),
                )
            }
        }
    }
}

/**
 * The party room over the retained player, as tvOS does it: Back inside party
 * playback opens the lobby itself, with Return to playback as the primary
 * action. Invitation, playback policy, Return everyone to lobby, End, and
 * Leave all live where they do in the lobby (the code pill and "···").
 */
@Composable
private fun TvWatchPartyPanel(
    room: RoomSnapshot?,
    playbackEnded: Boolean,
    repository: WatchTogetherRepository,
    onClose: () -> Unit,
    onReturnToLobby: () -> Unit,
    /** The host picked another title for the party to play now. */
    onReplaceTitle: (WatchPartyItem, playing: WatchPartySelection) -> Unit,
    onLeave: () -> Unit,
    onEndForEveryone: () -> Unit,
    availability: WatchPartyAvailabilityRepository = koinInject(),
) {
    val pending by repository.pendingAction.collectAsState()
    val connection by repository.connectionState.collectAsState()
    val suggestions by repository.suggestions.collectAsState()
    val features = availability.features
    val eligibility = watchPartyEligibility(
        room = room,
        features = features,
        busy = pending != null,
        personalVotesKnown = false,
    )
    val isHost = eligibility.isHost
    val serverUrl = rememberProfileServerUrl()
    val inviteUrl = room?.takeIf { isHost }?.let { watchPartyInviteUrl(serverUrl, it.invitePath) }
    val reconnect = rememberTvWatchPartyReconnectNotice(connection = connection, inRoom = room != null)
    val staged = rememberTvStagedPreview(
        contentId = room?.selectedContentId,
        fileId = room?.selectedFileId,
        libraryId = room?.selectedLibraryId,
        suggestions = suggestions,
        refreshKey = room?.phase,
    )
    val focus = rememberTvPartyFocus()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var optionsOpen by remember { mutableStateOf(false) }
    var inviteOpen by remember { mutableStateOf(false) }
    var confirmEnd by remember { mutableStateOf(false) }
    var confirmLeave by remember { mutableStateOf(false) }
    // The picker replaces the title it was opened over, and closes when the party moves on from it.
    val playing = WatchPartySelection(connection.generation, room?.selectionRevision ?: 0L)
    var pickerOpen by remember(playing) { mutableStateOf(false) }
    val modalOpen = pickerOpen || optionsOpen || inviteOpen || confirmEnd || confirmLeave
    var opener by remember { mutableStateOf<String?>(null) }
    fun openModal(open: () -> Unit) {
        opener = focus.focusedKey
        open()
    }
    val anchor = room
        ?.let { tvPartyAnchorKey(it, features, suggestions, staged?.unavailable == true, playbackEnded) }
        ?: PARTY_KEY_OPTIONS
    // The focusable popup hands focus to its first control (the code pill)
    // on its own, so put it on Return to playback once the room is laid out.
    LaunchedEffect(anchor, room != null) {
        if (room == null || modalOpen) return@LaunchedEffect
        requestFocusUntilObserved(
            maxAttempts = PANEL_FOCUS_ATTEMPTS,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = focus.requester(anchor)::requestFocus,
            isFocused = { focus.isFocused(anchor) },
        )
    }

    Popup(
        alignment = Alignment.Center,
        onDismissRequest = onClose,
        properties = PopupProperties(
            focusable = true,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            clippingEnabled = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(DarkBackground)
                .tvModalFocusBoundary()
                .then(rememberTvDialogInitialFocus(focus.requester(anchor))),
        ) {
            if (room != null) {
                TvWatchPartyRoomView(
                    room = room,
                    suggestions = suggestions,
                    features = features,
                    eligibility = eligibility,
                    personalVotesKnown = false,
                    connection = connection,
                    staged = staged,
                    focus = focus,
                    notice = reconnect,
                    actions = TvPartyRoomActions(
                        onInvite = { openModal { inviteOpen = true } },
                        onOptions = { openModal { optionsOpen = true } },
                        onChooseTitle = { openModal { pickerOpen = true } },
                        onReturnToPlayback = onClose,
                        onReturnToLobby = onReturnToLobby,
                    ),
                    playbackEnded = playbackEnded,
                )
            }
        }
    }

    if (pickerOpen && room != null) {
        TvWatchPartyPicker(
            mode = TvPartyPickMode.Replace,
            members = room.members,
            memberState = if (features?.memberState == true) {
                { contentId -> repository.memberState(contentId, features) }
            } else {
                null
            },
            onPick = { item ->
                pickerOpen = false
                onReplaceTitle(item, playing)
            },
            onOpenSeries = null,
            onDismiss = { pickerOpen = false },
        )
    }
    if (optionsOpen && room != null) {
        fun submit(change: suspend () -> ApiResult<Unit>) {
            scope.launch {
                val result = change()
                if (result !is ApiResult.Success) {
                    Toast.makeText(
                        context,
                        watchPartyErrorText(result, uiText(CommonR.string.player_watchParty_policyFailed)).text(context),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
        TvWatchPartyOptionsOverlay(
            room = room,
            features = features,
            eligibility = eligibility,
            onSetMode = {},
            onSetPolicy = { policy -> submit { repository.setPlaybackControls(room, policy) } },
            onSetAutoAdvance = { enabled -> submit { repository.setAutoAdvance(room, enabled) } },
            onStopPlayback = {
                optionsOpen = false
                onReturnToLobby()
            },
            onEnd = {
                optionsOpen = false
                confirmEnd = true
            },
            onLeave = {
                optionsOpen = false
                if (isHost) confirmLeave = true else onLeave()
            },
            onDismiss = { optionsOpen = false },
        )
    }
    if (inviteOpen && room != null) {
        TvWatchPartyInvitePage(
            code = room.code,
            inviteUrl = inviteUrl,
            backdropUrl = staged?.backdropUrl,
            backdropThumbhash = staged?.backdropThumbhash,
            backdropHidden = staged?.spoilers?.hidesBackdrop(LocalEpisodeSpoilerPrefs.current, staged.backdropUrl) == true,
            onDismiss = { inviteOpen = false },
        )
    }
    if (confirmEnd) {
        TvWatchPartyConfirmDialog(
            title = stringResource(CommonR.string.watchParty_end_confirmTitle),
            message = stringResource(CommonR.string.player_watchParty_endMessage),
            confirmLabel = stringResource(CommonR.string.player_watchParty_endConfirm),
            destructive = true,
            onConfirm = {
                confirmEnd = false
                onEndForEveryone()
            },
            onDismiss = { confirmEnd = false },
        )
    }
    if (confirmLeave) {
        TvWatchPartyConfirmDialog(
            title = stringResource(CommonR.string.player_watchParty_leaveTitle),
            message = stringResource(CommonR.string.player_watchParty_hostLeaveNote),
            confirmLabel = stringResource(CommonR.string.watchParty_options_leave),
            destructive = true,
            onConfirm = {
                confirmLeave = false
                onLeave()
            },
            onDismiss = { confirmLeave = false },
        )
    }
    TvRestoreFocusOnModalDismiss(
        visible = modalOpen,
        opener = opener?.let(focus::requester),
        isOpenerFocused = { focus.isFocused(opener) },
    )
}

private const val LEFT_BEHIND_NOTICE_MS = 6_000L
private const val PANEL_FOCUS_ATTEMPTS = 10

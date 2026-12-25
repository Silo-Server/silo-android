package org.siloserver.silo.android.ui.screens.watchparty

import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.text
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.model.watchtogether.GuestControlPolicy
import org.siloserver.silo.model.watchtogether.MemberRole
import org.siloserver.silo.model.watchtogether.RoomSnapshot
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.WatchPartySelection
import org.siloserver.silo.repository.WatchTogetherRepository
import org.siloserver.silo.viewmodel.WatchPartyItem
import org.siloserver.silo.viewmodel.memberState
import org.siloserver.silo.watchtogether.WatchPartyAvailability
import org.siloserver.silo.watchtogether.WatchPartyAvailabilityRepository
import org.siloserver.silo.watchtogether.WatchPartyEligibility
import org.siloserver.silo.watchtogether.watchPartyErrorText

/**
 * The party panel over a retained party player (Back opens it). It is the
 * room itself, as Apple's `WatchPartyRoomPanel` reopens the lobby over the
 * player: "Now watching · together", the seats with playback states, the
 * code pill and "···" options, and Return to playback as the primary action.
 * Closing it only closes the panel; the player keeps playing underneath.
 */
@Composable
internal fun WatchPartyPanelSheet(
    room: RoomSnapshot?,
    eligibility: WatchPartyEligibility,
    inviteUrl: String?,
    /** The player under this panel reached the end of the title. */
    playbackEnded: Boolean,
    onReturnToLobby: () -> Unit,
    /** The host picked another title for the party to play now. */
    onReplaceTitle: (WatchPartyItem, playing: WatchPartySelection) -> Unit,
    onEndForEveryone: () -> Unit,
    onLeave: () -> Unit,
    onDismiss: () -> Unit,
) {
    val repository: WatchTogetherRepository = koinInject()
    val availabilityRepository: WatchPartyAvailabilityRepository = koinInject()
    val availability by availabilityRepository.availability.collectAsState()
    val suggestions by repository.suggestions.collectAsState()
    val personalVotesKnown by repository.personalVotesKnown.collectAsState()
    val connection by repository.connectionState.collectAsState()
    val context = LocalContext.current
    val policyError = stringResource(CommonR.string.watchParty_error_policy)
    val scope = rememberCoroutineScope()
    val isHost = room?.selfRole == MemberRole.Host
    var inviteOpen by rememberSaveable { mutableStateOf(false) }
    var confirmEnd by rememberSaveable { mutableStateOf(false) }
    var confirmHostLeave by rememberSaveable { mutableStateOf(false) }
    // The picker replaces the title it was opened over, and closes when the party moves on from it.
    val playing = WatchPartySelection(connection.generation, room?.selectionRevision ?: 0L)
    var pickerOpen by rememberSaveable(playing) { mutableStateOf(false) }

    if (room == null) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }

    val staged = rememberWatchPartyStagedTitle(room, suggestions)
    val features = (availability as? WatchPartyAvailability.Available)?.features
    val reconnectSince = connection.disconnectedAtMs.takeIf { !connection.writable }
    val showReconnect = rememberWatchPartyReconnectNotice(
        disconnected = !connection.writable,
        since = reconnectSince,
    )

    val actions = object : WatchPartyRoomActions {
        override fun invite() {
            inviteOpen = true
        }

        override fun chooseTitle() {
            pickerOpen = true
        }

        override fun returnToPlayback() = onDismiss()

        override fun setPolicy(policy: GuestControlPolicy) = submit { repository.setPlaybackControls(room, policy) }
        override fun setAutoAdvance(enabled: Boolean) = submit { repository.setAutoAdvance(room, enabled) }

        private fun submit(change: suspend () -> ApiResult<Unit>) {
            scope.launch {
                val result = change()
                if (result !is ApiResult.Success) {
                    Toast.makeText(
                        context,
                        watchPartyErrorText(result, UiText.Raw(policyError)).text(context),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }

        override fun returnEveryoneToLobby() = onReturnToLobby()

        override fun leave() {
            if (isHost) confirmHostLeave = true else onLeave()
        }

        override fun end() {
            confirmEnd = true
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        WatchPartyRoomContent(
            room = room,
            staged = staged,
            suggestions = suggestions,
            personalVotesKnown = personalVotesKnown,
            features = features,
            eligibility = eligibility,
            connected = connection.writable,
            showReconnect = showReconnect,
            firstConnect = reconnectSince == null || reconnectSince == 0L,
            actions = actions,
            onBack = null,
            playbackEnded = playbackEnded,
        )
    }

    if (pickerOpen) {
        WatchPartyPicker(
            mode = WatchPartyPickMode.Replace,
            roomMembers = room.members,
            memberState = { contentId -> repository.memberState(contentId, features) },
            onPick = { item -> onReplaceTitle(item, playing) },
            onOpenSeries = null,
            onDismiss = { pickerOpen = false },
        )
    }
    if (inviteOpen) {
        WatchPartyInviteSheet(code = room.code, inviteUrl = inviteUrl, onDismiss = { inviteOpen = false })
    }
    if (confirmEnd) {
        WatchPartyEndDialog(
            onConfirm = {
                confirmEnd = false
                onEndForEveryone()
            },
            onDismiss = { confirmEnd = false },
        )
    }
    if (confirmHostLeave) {
        WatchPartyHostLeaveDialog(
            onConfirm = {
                confirmHostLeave = false
                onLeave()
            },
            onDismiss = { confirmHostLeave = false },
        )
    }
}

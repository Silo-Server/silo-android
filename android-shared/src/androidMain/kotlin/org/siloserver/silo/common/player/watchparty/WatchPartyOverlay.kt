package org.siloserver.silo.common.player.watchparty

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.watchparty.watchPartyTime
import org.siloserver.silo.model.watchtogether.PartyActivity
import org.siloserver.silo.model.watchtogether.PartyTransition
import org.siloserver.silo.model.watchtogether.RoomPhase
import org.siloserver.silo.model.watchtogether.RoomPlaybackState
import org.siloserver.silo.model.watchtogether.RoomSnapshot
import org.siloserver.silo.util.parseRfc3339ToEpochMillis

/** The countdown covers the already mounted player. Only an accepted room
 * command can release it. Keep showing the cover during the command lead. */
@Composable
fun WatchPartyOverlay(
    party: WatchPartyPlayback,
    room: RoomSnapshot?,
    title: String?,
    playing: Boolean,
    onGuestBack: () -> Unit,
    tv: Boolean = false,
    touchesLocked: Boolean = false,
) {
    if (room == null || room.phase != RoomPhase.Playing) return
    val pending = room.upNext
    var waitingForPlay by remember(room.roomId, room.selectionRevision) { mutableStateOf(pending != null) }
    LaunchedEffect(pending, playing, room.playbackState) {
        if (pending != null) {
            waitingForPlay = true
        } else if (playing || room.playbackState == RoomPlaybackState.Paused) {
            waitingForPlay = false
        } else if (waitingForPlay) {
            // Reveal the normal connection, buffering and recovery UI if
            // the scheduled play never arrives.
            delay(2_500)
            waitingForPlay = false
        }
    }
    if (pending != null || waitingForPlay) {
        // A dialog owns a separate window above Unlock. Keep tracking the
        // room during the lead-in, but leave input to the lock until it ends.
        if (touchesLocked) return
        val scope = rememberCoroutineScope()
        val context = LocalContext.current
        val offset by party.clock.collectAsState()
        val deadline = pending?.let { parseRfc3339ToEpochMillis(it.startsAt) }
        val seconds by produceState<Long?>(null, deadline, offset.offsetMs) {
            val end = deadline ?: return@produceState
            val adjustment = offset.offsetMs ?: return@produceState
            while (true) {
                val remaining = end - (System.currentTimeMillis() + adjustment)
                value = (remaining.coerceAtLeast(0L) + 999L) / 1000L
                if (remaining <= 0) break
                delay(150)
            }
        }
        var submitting by remember(room.roomId, pending?.transitionId) { mutableStateOf(false) }
        fun send(choice: CountdownChoice) {
            if (pending == null || submitting) return
            submitting = true
            scope.launch {
                try {
                    if (!party.advance(room, pending.transitionId, choice)) {
                        Toast.makeText(context, R.string.watchParty_banner_reconnecting, Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    // Sending only enqueues a frame. Ignore further input until
                    // the room responds, allowing a retry if the response is lost.
                    withTimeoutOrNull(2_500) {
                        party.room.first { snapshot ->
                            val next = snapshot?.upNext
                            next == null || next.transitionId != pending.transitionId ||
                                (choice == CountdownChoice.PlayNow && next.startsAt != pending.startsAt)
                        }
                    }
                } finally {
                    submitting = false
                }
            }
        }
        Dialog(
            onDismissRequest = {
                if (!submitting) {
                    if (room.selfCanManageRoom && pending != null) send(CountdownChoice.Cancel) else onGuestBack()
                }
            },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            PartyCountdown(
                pending = pending,
                seconds = seconds,
                title = title,
                host = room.selfCanManageRoom,
                enabled = !submitting,
                tv = tv,
                onAction = ::send,
            )
        }
    } else {
        var current by remember(room.roomId, room.selectionRevision) { mutableStateOf<PartyActivity?>(null) }
        LaunchedEffect(party, room.selectionRevision) {
            party.activity.collectLatest { event ->
                if (event.action == "seek") delay(220)
                current = event
                delay(2_500)
                current = null
            }
        }
        current?.let { PartyActivityCard(it, tv) }
    }
}

internal enum class CountdownChoice { PlayNow, Cancel, ChangeTitle }

@Composable
internal fun PartyCountdown(
    pending: PartyTransition?,
    seconds: Long?,
    title: String?,
    host: Boolean,
    enabled: Boolean,
    tv: Boolean,
    onAction: (CountdownChoice) -> Unit,
) {
    val focus = remember { FocusRequester() }
    val actionVisible = host && pending != null
    val padding = if (tv) 48.dp else 22.dp
    val status = when {
        pending == null -> stringResource(R.string.watchParty_next_starting)
        seconds == null || seconds <= 0 -> stringResource(R.string.watchParty_next_preparing)
        else -> stringResource(R.string.watchParty_next_countdown, LocaleFormat.integer(seconds))
    }
    Box(
        Modifier.fillMaxSize()
            .background(Brush.linearGradient(listOf(Color(0xFF152131), Color(0xFF08090C), Color(0xFF1C1B26))))
            .safeDrawingPadding().padding(padding),
        contentAlignment = Alignment.CenterStart,
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            BasicText(
                stringResource(R.string.watchParty_next_title),
                style = TextStyle(color = Color(0xFFB3BDD0), fontSize = 15.sp, fontWeight = FontWeight.Medium),
            )
            if (!title.isNullOrBlank()) BasicText(
                title,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(color = Color.White, fontSize = if (tv) 34.sp else 26.sp, fontWeight = FontWeight.Bold),
            )
            BasicText(status, style = TextStyle(color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold))
            if (pending != null && pending.participantCount > 0) BasicText(
                stringResource(
                    R.string.watchParty_next_ready,
                    LocaleFormat.integer(pending.readyCount),
                    LocaleFormat.integer(pending.participantCount),
                ),
                style = TextStyle(color = Color(0xFFCCD4DD), fontSize = 15.sp),
            )
            if (actionVisible) {
                // Keep to the Compose layout APIs available on both mobile and TV.
                val changeTitle = stringResource(R.string.watchParty_button_changeTitle)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.padding(top = 8.dp),
                ) {
                    CountdownButton(stringResource(R.string.watchParty_next_playNow), !tv, enabled, Modifier.focusRequester(focus)) {
                        onAction(CountdownChoice.PlayNow)
                    }
                    CountdownButton(stringResource(R.string.watchParty_next_cancel), false, enabled) { onAction(CountdownChoice.Cancel) }
                    if (tv) CountdownButton(changeTitle, false, enabled) { onAction(CountdownChoice.ChangeTitle) }
                }
                if (!tv) CountdownButton(changeTitle, false, enabled) { onAction(CountdownChoice.ChangeTitle) }
            }
        }
    }
    LaunchedEffect(tv, actionVisible, enabled) { if (tv && actionVisible && enabled) focus.requestFocus() }
}

@Composable
private fun CountdownButton(
    label: String,
    primary: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    action: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    BasicText(
        label,
        style = TextStyle(
            color = if (focused || primary) Color.Black else Color.White,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
        ),
        modifier = modifier.onFocusChanged { focused = it.isFocused }
            .background(if (focused || primary) Color.White else Color(0xFF303440), RoundedCornerShape(30.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = action)
            .padding(horizontal = 22.dp, vertical = 14.dp),
    )
}

@Composable
internal fun PartyActivityCard(activity: PartyActivity, tv: Boolean) {
    val name = activity.actorName
    val message = when (activity.action) {
        "joined" -> stringResourceWithNames(R.string.watchParty_activity_joined, name)
        "left" -> stringResourceWithNames(R.string.watchParty_activity_left, name)
        "play" -> stringResourceWithNames(R.string.watchParty_activity_play, name)
        "pause" -> stringResourceWithNames(R.string.watchParty_activity_pause, name)
        "seek" -> stringResourceWithNames(R.string.watchParty_activity_seek, name, watchPartyTime(activity.positionSeconds ?: return))
        "skip_intro" -> stringResourceWithNames(R.string.watchParty_activity_skipIntro, name)
        "skip_recap" -> stringResourceWithNames(R.string.watchParty_activity_skipRecap, name)
        else -> return
    }
    Box(Modifier.fillMaxSize().safeDrawingPadding().padding(if (tv) 32.dp else 16.dp)) {
        BasicText(
            message,
            modifier = Modifier.widthIn(max = 360.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }
                .background(Color(0xDE11131A), RoundedCornerShape(22.dp))
                .padding(horizontal = 17.dp, vertical = 11.dp),
            style = TextStyle(color = Color.White, fontSize = if (tv) 16.sp else 14.sp, fontWeight = FontWeight.Medium),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

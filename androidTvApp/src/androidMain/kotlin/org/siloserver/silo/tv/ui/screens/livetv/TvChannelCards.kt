package org.siloserver.silo.tv.ui.screens.livetv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.currentNumberLocale
import org.siloserver.silo.common.livetv.LiveTvChannelTile
import org.siloserver.silo.common.livetv.LiveTvFormat
import org.siloserver.silo.common.livetv.LiveHeldPress
import org.siloserver.silo.common.livetv.LiveVerticalPress
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.livetv.OnNowEntry
import org.siloserver.silo.model.livetv.TvProgram
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.screens.player.LiveRed
import org.siloserver.silo.tv.ui.screens.player.TvPlayerChrome
import org.siloserver.silo.tv.ui.screens.player.TvPlayerMetrics
import org.siloserver.silo.tv.ui.screens.player.TvPlayerType
import org.siloserver.silo.tv.ui.screens.player.givesWay
import org.siloserver.silo.tv.ui.screens.player.playerCard

/**
 * OK for a short press, and [onHold] after half a second of it. [onHeldReleased] ends such a press.
 * The card gives way for as long as neither has come.
 */
@Composable
private fun Modifier.tapOrHold(onTap: () -> Unit, onHold: () -> Unit, onHeldReleased: () -> Unit): Modifier {
    val scope = rememberCoroutineScope()
    val tap by rememberUpdatedState(onTap)
    val hold by rememberUpdatedState(onHold)
    val released by rememberUpdatedState(onHeldReleased)
    val pressed = remember { mutableStateOf(false) }
    val press = remember {
        object {
            var timer: Job? = null
            var held = false
        }
    }
    fun letGo() {
        press.timer?.cancel()
        press.timer = null
        pressed.value = false
    }
    return givesWay(pressed).onFocusChanged { if (!it.hasFocus) letGo() }.onPreviewKeyEvent { event ->
        if (event.key != Key.DirectionCenter && event.key != Key.Enter && event.key != Key.NumPadEnter) return@onPreviewKeyEvent false
        val key = event.nativeKeyEvent
        if (event.type == KeyEventType.KeyDown) {
            if (key.repeatCount == 0) {
                press.held = false
                press.timer?.cancel()
                pressed.value = true
                press.timer = scope.launch {
                    LiveHeldPress.awaitHold(LiveVerticalPress.HOLD_MS)
                    press.held = true
                    pressed.value = false
                    hold()
                }
            }
        } else if (event.type == KeyEventType.KeyUp) {
            // Without its beginning, the press was another control's.
            val began = press.timer != null
            letGo()
            when {
                press.held -> released()
                !began || key.isCanceled -> Unit
                // By the system's own clock: a busy main thread can see the release before the timer has run.
                key.eventTime - key.downTime >= LiveVerticalPress.HOLD_MS -> {
                    hold()
                    released()
                }
                else -> tap()
            }
            press.held = false
        }
        true
    }
}

/** What the player's cards call what is on. */
@Composable
private fun playerTitle(entry: OnNowEntry): String =
    entry.now?.heading ?: stringResource(if (entry.noListing) R.string.tv_guide_noListings else R.string.tv_guide_nothingScheduled)

/** A channel and what it shows. */
@Composable
internal fun TvChannelCard(
    /** As it was read. What it says is worked out for [nowMs]. */
    entry: OnNowEntry,
    favorite: Boolean,
    watching: Boolean,
    nowMs: Long,
    format: LiveTvFormat,
    focus: Modifier,
    /** Its panel is open. */
    lit: Boolean,
    onSelect: () -> Unit,
    onHold: () -> Unit,
    onHeldReleased: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hasFocus by interaction.collectIsFocusedAsState()
    val focused = hasFocus || lit
    val ink = if (focused) Color.Black else Color.White
    val faint = ink.copy(alpha = 0.74f)
    val shown = entry.at(nowMs)
    val onAir = shown.now
    val unplayable = entry.channel.cannotPlay
    val status = when {
        unplayable -> stringResource(R.string.tv_live_unplayable)
        watching -> stringResource(R.string.tv_player_watching)
        else -> onAir?.let { format.timeLeft(it.endMs, nowMs) }
    }
    val spoken = listOfNotNull(
        format.cardDescription(shown.withChannel(entry.channel.copy(favorite = favorite))), status.takeUnless { unplayable },
    ).joinToString(", ")
    val more = stringResource(R.string.detail_moreOptions)
    Column(
        focus
            .size(ChannelCardSize)
            .tapOrHold(onSelect, onHold, onHeldReleased)
            .focusable(interactionSource = interaction)
            .semantics(mergeDescendants = true) {
                contentDescription = spoken
                role = Role.Button
                selected = watching
                onClick { onSelect(); true }
                // Not held with TalkBack, so there is no release to wait for.
                onLongClick(more) { onHold(); onHeldReleased(); true }
            }
            .playerCard(focused, isCurrent = watching)
            .padding(horizontal = 11.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LiveTvChannelTile(entry.channel, 32.dp)
            Column {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        entry.channel.name, style = TvPlayerType.CardName.copy(color = ink),
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                    )
                    if (favorite) Icon(Icons.Rounded.Star, contentDescription = null, tint = faint, modifier = Modifier.size(12.dp))
                }
                entry.channel.number?.takeIf(String::isNotBlank)?.let {
                    Text(it, style = TvPlayerType.CardDetail.copy(color = faint), maxLines = 1, modifier = Modifier.padding(top = 1.5.dp))
                }
            }
        }
        Text(
            playerTitle(shown),
            style = TvPlayerType.HeaderLine.copy(color = ink, fontWeight = FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 7.dp),
        )
        Spacer(Modifier.weight(1f))
        if (onAir != null) {
            Box(Modifier.fillMaxWidth().height(2.5.dp).background(ink.copy(alpha = 0.22f), CircleShape)) {
                Box(Modifier.fillMaxWidth(onAir.progress(nowMs)).fillMaxHeight().background(LiveRed, CircleShape))
            }
        }
        Text(
            status ?: " ", style = TvPlayerType.CardDetail.copy(color = faint), maxLines = 1,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

internal val ChannelCardSize = DpSize(205.dp, 113.dp)

/** Opens the whole channel list, at either end of the row it goes on from. */
@Composable
internal fun TvAllChannelsCard(scope: String, focus: Modifier, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val ink = if (focused) Color.Black else Color.White
    Column(
        focus
            .size(ChannelCardSize)
            .givesWay(interaction.collectIsPressedAsState())
            .playerCard(focused, isCurrent = false)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(start = 11.dp, end = 11.dp, top = 28.dp),
    ) {
        Icon(Icons.AutoMirrored.Rounded.List, contentDescription = null, tint = ink, modifier = Modifier.size(22.dp))
        Text(
            stringResource(R.string.tv_player_allChannels), style = TvPlayerType.CardName.copy(color = ink), maxLines = 1,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp),
        )
        Text(
            scope, style = TvPlayerType.CardDetail.copy(color = ink.copy(alpha = 0.74f)),
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 1.5.dp),
        )
    }
}

/** The most the server lists after the program that is on. */
private const val UPCOMING = 5

/**
 * Everything about a channel card, from holding OK on it. It is drawn while OK
 * is still down and takes focus once it is up, so the release presses nothing.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun BoxScope.TvChannelPanel(
    /** The card's own data, shown until the rest is read. */
    entry: OnNowEntry,
    watching: Boolean,
    ready: Boolean,
    store: LiveTvStore,
    format: LiveTvFormat,
    onWatch: () -> Unit,
    /** Null for a card of another row. */
    onRemoveRecent: (() -> Unit)?,
) {
    val channel = entry.channel
    val scope = rememberCoroutineScope()
    val marks by store.favoriteMarks.collectAsState()
    var isRead by remember(channel.id) { mutableStateOf(false) }
    // Lists leave a program's description out.
    var described by remember(channel.id) { mutableStateOf<TvProgram?>(null) }
    val item by produceState(entry.at(store.serverNow()), channel.id) {
        val answer = store.onNow(channel.id, upcoming = UPCOMING) as? ApiResult.Success
        answer?.data?.items?.firstOrNull { it.channel.id == channel.id }?.let { value = it }
        value.now?.program?.takeIf { it.description.isNullOrBlank() }?.let {
            described = (store.program(it.id) as? ApiResult.Success)?.data
        }
        isRead = true
    }
    val now = item.now
    val favorite = store.isFavorite(item, marks)
    val overview = now?.let {
        listOf(described?.takeIf { read -> read.id == it.program.id }?.description, it.program.description, it.summary?.overview)
            .firstOrNull { text -> !text.isNullOrBlank() }
    }
    val following = item.following.filter { it.program.hasListing }.take(2)
    val first = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(ready) {
        if (ready) requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = first::requestFocus,
            isFocused = { focused },
        )
    }
    val line = TvPlayerType.HeaderLine.copy(color = Color.White)
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)), contentAlignment = Alignment.Center) {
        Column(
            Modifier.width(540.dp).background(Color(0xFF171717), PanelShape).border(0.5.dp, Color.White.copy(alpha = 0.18f), PanelShape)
                .padding(horizontal = 28.dp, vertical = 24.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                LiveTvChannelTile(channel, 26.dp)
                channel.number?.takeIf(String::isNotBlank)?.let { Text(it, style = line.copy(fontWeight = FontWeight.Bold), maxLines = 1) }
                Text(channel.name, style = line, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(
                playerTitle(item),
                style = TvPlayerType.HeaderTitle.copy(color = Color.White),
                maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 8.dp).semantics { heading() },
            )
            now?.let { format.episodeLine(it.program) }?.let {
                Text(it, style = line, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 3.dp))
            }
            if (now != null) {
                // An episode has its number instead.
                val isEpisode = now.summary?.type == "episode" || now.seasonNumber != null || now.episodeNumber != null
                val year = (now.summary?.year ?: now.program.year)?.takeIf { it > 0 && !isEpisode }
                Text(
                    listOfNotNull(
                        format.zonedTimeRange(now.startMs, now.endMs), year?.let { LocaleFormat.integer(it, currentNumberLocale()) }, now.rating,
                    ).joinToString(" · "),
                    style = TvPlayerType.CardName.copy(color = Color.White.copy(alpha = 0.76f), fontWeight = FontWeight.Medium),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 3.dp),
                )
            }
            if (overview != null) {
                Text(
                    overview, style = line.copy(color = Color.White.copy(alpha = 0.88f), fontWeight = FontWeight.Normal, lineHeight = 21.6.sp),
                    maxLines = 6, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 7.dp),
                )
            } else if (!isRead && !item.noListing) {
                // Its room, so that the buttons hardly move once it is read.
                Spacer(Modifier.padding(top = 7.dp).height(38.dp))
            }
            if (following.isNotEmpty()) {
                val faint = Color.White.copy(alpha = 0.72f)
                Text(
                    stringResource(R.string.home_addRow_sectionSchedule),
                    style = TvPlayerType.CardTitle.copy(color = faint), modifier = Modifier.padding(top = 12.dp),
                )
                val program = TvPlayerType.ControlLabel.copy(color = Color.White)
                Row(Modifier.padding(top = 2.5.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.5.dp)) {
                        following.forEach {
                            Text(
                                format.time(it.startMs), maxLines = 1,
                                style = program.copy(color = faint, fontWeight = FontWeight.Normal, fontFeatureSettings = "tnum"),
                            )
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(2.5.dp)) {
                        following.forEach { Text(it.program.title, style = program, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    }
                }
            }
            Row(
                Modifier.padding(top = 17.dp)
                    .onFocusChanged { focused = it.hasFocus }
                    .focusGroup()
                    .focusProperties { exit = { FocusRequester.Cancel } },
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                // While OK is still down the panel is only drawn, with what it leads to lit.
                if (!watching) {
                    PanelButton(stringResource(R.string.tv_detail_watch), Icons.Rounded.PlayArrow, ready, !ready, Modifier.focusRequester(first), onWatch)
                }
                PanelButton(
                    stringResource(if (favorite) R.string.tv_menu_removeFavorite else R.string.tv_menu_addFavorite),
                    if (favorite) Icons.Rounded.Star else Icons.Rounded.StarBorder, ready, !ready && watching,
                    if (watching) Modifier.focusRequester(first) else Modifier,
                ) { scope.launch { store.setFavorite(channel.id, !favorite) } }
                if (onRemoveRecent != null) {
                    PanelButton(stringResource(R.string.tv_player_removeRecent), Icons.Rounded.Close, ready, false, Modifier, onRemoveRecent)
                }
            }
        }
    }
}

private val PanelShape = RoundedCornerShape(14.dp)

/** Drawn as the buttons under the timeline are. */
@Composable
private fun PanelButton(label: String, icon: ImageVector, enabled: Boolean, lit: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hasFocus by interaction.collectIsFocusedAsState()
    val focused = hasFocus || lit
    val ink = if (focused) Color.Black else Color.White
    Row(
        modifier
            .height(TvPlayerMetrics.ButtonHeight)
            .background(if (focused) Color.White else TvPlayerChrome.ButtonRest, CircleShape)
            .border(0.75.dp, if (focused) Color.Transparent else TvPlayerChrome.ButtonRing, CircleShape)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, contentDescription = null, tint = ink, modifier = Modifier.size(16.dp))
        Text(label, style = TvPlayerType.ControlLabel.copy(color = ink), maxLines = 1)
    }
}

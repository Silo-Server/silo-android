package org.siloserver.silo.tv.ui.screens.livetv

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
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
import androidx.compose.material.icons.rounded.Star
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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R
import org.siloserver.silo.common.livetv.LiveTvChannelTile
import org.siloserver.silo.common.livetv.LiveTvFormat
import org.siloserver.silo.common.livetv.LiveVerticalPress
import org.siloserver.silo.livetv.GUIDE_WINDOW_MS
import org.siloserver.silo.livetv.GuideCell
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.livetv.OnNowEntry
import org.siloserver.silo.livetv.guideNowViewStart
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.screens.player.LiveRed
import org.siloserver.silo.tv.ui.screens.player.TvPlayerChrome
import org.siloserver.silo.tv.ui.screens.player.TvPlayerType

private val CardShape = RoundedCornerShape(10.dp)
private val CardRest = Color(0xE6292929)

/** OK for a short press, and [onHold] after half a second of it. [onHeldReleased] ends such a press. */
@Composable
private fun Modifier.tapOrHold(onTap: () -> Unit, onHold: () -> Unit, onHeldReleased: () -> Unit): Modifier {
    val scope = rememberCoroutineScope()
    val tap by rememberUpdatedState(onTap)
    val hold by rememberUpdatedState(onHold)
    val released by rememberUpdatedState(onHeldReleased)
    val press = remember {
        object {
            var timer: Job? = null
            var held = false
        }
    }
    return onPreviewKeyEvent { event ->
        if (event.key != Key.DirectionCenter && event.key != Key.Enter && event.key != Key.NumPadEnter) return@onPreviewKeyEvent false
        if (event.type == KeyEventType.KeyDown) {
            if (event.nativeKeyEvent.repeatCount == 0) {
                press.held = false
                press.timer?.cancel()
                press.timer = scope.launch {
                    delay(LiveVerticalPress.HOLD_MS)
                    press.held = true
                    hold()
                }
            }
        } else if (event.type == KeyEventType.KeyUp) {
            // Without its beginning, the press was another control's.
            val began = press.timer != null
            press.timer?.cancel()
            press.timer = null
            if (press.held) released() else if (began) tap()
            press.held = false
        }
        true
    }
}

/** A channel and what it shows. */
@Composable
internal fun TvChannelCard(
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
    val ink = if (focused) TvPlayerChrome.Ink else TvPlayerChrome.Paper
    val onAir = entry.now?.takeIf { nowMs in it.startMs until it.endMs }
    val status = if (watching) stringResource(R.string.tv_player_watching) else onAir?.let { format.timeLeft(it.endMs, nowMs) }
    val spoken = listOfNotNull(
        format.cardDescription(entry.withChannel(entry.channel.copy(favorite = favorite))), status,
    ).joinToString(", ")
    val details = stringResource(R.string.player_info_selectForDetails)
    Column(
        focus
            .size(205.dp, 113.dp)
            .tapOrHold(onSelect, onHold, onHeldReleased)
            .focusable(interactionSource = interaction)
            .semantics(mergeDescendants = true) {
                contentDescription = spoken
                role = Role.Button
                selected = watching
                onClick { onSelect(); true }
                // Not held with TalkBack, so there is no release to wait for.
                onLongClick(details) { onHold(); onHeldReleased(); true }
            }
            .background(if (focused) TvPlayerChrome.Paper else if (watching) Color(0xE6474747) else CardRest, CardShape)
            .padding(horizontal = 11.dp, vertical = 9.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LiveTvChannelTile(entry.channel, 32.dp)
            Column {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        entry.channel.name, style = TvPlayerType.ButtonLabel.copy(color = ink),
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                    )
                    // The channel list's own star.
                    if (favorite) Icon(
                        Icons.Rounded.Star, contentDescription = null,
                        tint = if (focused) Color(0xFF885400) else Color(0xFFFFCD57), modifier = Modifier.size(14.dp),
                    )
                }
                entry.channel.number?.takeIf(String::isNotBlank)?.let {
                    Text(it, style = TvPlayerType.Figures.copy(color = ink.copy(alpha = 0.74f)), maxLines = 1)
                }
            }
        }
        Text(
            entry.now?.heading ?: format.nothingOn(entry),
            style = TvPlayerType.ButtonLabel.copy(color = ink), maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp),
        )
        Spacer(Modifier.weight(1f))
        if (onAir != null) {
            Box(Modifier.fillMaxWidth().height(2.5.dp).background(ink.copy(alpha = 0.22f), CircleShape)) {
                Box(Modifier.fillMaxWidth(onAir.progress(nowMs)).fillMaxHeight().background(LiveRed, CircleShape))
            }
        }
        Text(
            status ?: " ", style = TvPlayerType.RowDetail.copy(color = ink.copy(alpha = 0.74f)), maxLines = 1,
            modifier = Modifier.padding(top = 3.dp),
        )
    }
}

/** Ends a row of channels: the rest of its group is in the list. */
@Composable
internal fun TvAllChannelsCard(scope: String, focus: Modifier, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val ink = if (focused) TvPlayerChrome.Ink else TvPlayerChrome.Paper
    Column(
        focus
            .size(150.dp, 113.dp)
            .background(if (focused) TvPlayerChrome.Paper else CardRest, CardShape)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(11.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        Icon(Icons.AutoMirrored.Rounded.List, contentDescription = null, tint = ink, modifier = Modifier.size(22.dp))
        Text(stringResource(R.string.tv_player_allChannels), style = TvPlayerType.ButtonLabel.copy(color = ink), maxLines = 1)
        Text(
            scope, style = TvPlayerType.RowDetail.copy(color = ink.copy(alpha = 0.74f)),
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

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
    val now = entry.now
    val scope = rememberCoroutineScope()
    val marks by store.favoriteMarks.collectAsState()
    val favorite = marks[channel.id]?.favorite ?: channel.favorite
    val overview by produceState(now?.summary?.overview ?: now?.program?.description, channel.id) {
        if (value.isNullOrBlank() && now != null) {
            (store.program(now.program.id) as? ApiResult.Success)?.data?.description?.let { value = it }
        }
    }
    val following by produceState(emptyList<GuideCell>(), channel.id) {
        val from = store.serverNow()
        // The server reads whole half hours.
        val start = guideNowViewStart(from)
        val row = (store.channelRow(channel.id, start, start + GUIDE_WINDOW_MS) as? ApiResult.Success)?.data?.page?.items?.firstOrNull()
        value = row?.cells.orEmpty().filter { it.startMs > from && it.program != null && !it.noListing }.take(2)
    }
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
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)), contentAlignment = Alignment.Center) {
        Column(
            Modifier.width(540.dp).background(Color(0xFF171717), RoundedCornerShape(14.dp))
                .padding(horizontal = 28.dp, vertical = 24.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                LiveTvChannelTile(channel, 26.dp)
                Text(LiveTvFormat.channelName(channel), style = TvPlayerType.Row, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(
                now?.heading ?: format.nothingOn(entry),
                style = TvPlayerType.Title.copy(fontSize = 23.sp, lineHeight = 28.sp),
                maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 8.dp).semantics { heading() },
            )
            now?.let { format.episodeLine(it.program) }?.let {
                Text(it, style = TvPlayerType.Row, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 3.dp))
            }
            val facts = now?.let {
                (listOf(format.timeRange(it.startMs, it.endMs)) + format.summaryFacts(it.summary, it.program)).joinToString(" · ")
            }
            if (facts != null) {
                Text(facts, style = TvPlayerType.RowDetail, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 3.dp))
            }
            overview?.takeIf(String::isNotBlank)?.let {
                Text(
                    it, style = TvPlayerType.Body.copy(color = TvPlayerChrome.Paper.copy(alpha = 0.88f), lineHeight = 20.sp),
                    maxLines = 6, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp),
                )
            }
            if (following.isNotEmpty()) {
                Text(
                    stringResource(R.string.home_addRow_sectionSchedule),
                    style = TvPlayerType.RowDetail.copy(fontWeight = FontWeight.SemiBold), modifier = Modifier.padding(top = 12.dp),
                )
                following.forEach { cell ->
                    Row(Modifier.padding(top = 3.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(format.time(cell.startMs), style = TvPlayerType.Figures, maxLines = 1)
                        Text(format.cellTitle(cell), style = TvPlayerType.ButtonLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            Row(
                Modifier.padding(top = 18.dp)
                    .onFocusChanged { focused = it.hasFocus }
                    .focusGroup()
                    .focusProperties { exit = { FocusRequester.Cancel } },
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!watching) PanelButton(stringResource(R.string.tv_detail_watch), ready, Modifier.focusRequester(first), onWatch)
                PanelButton(
                    stringResource(if (favorite) R.string.tv_menu_removeFavorite else R.string.tv_menu_addFavorite), ready,
                    if (watching) Modifier.focusRequester(first) else Modifier,
                ) { scope.launch { store.setFavorite(channel.id, !favorite) } }
                if (onRemoveRecent != null) PanelButton(stringResource(R.string.tv_player_removeRecent), ready, Modifier, onRemoveRecent)
            }
        }
    }
}

@Composable
private fun PanelButton(label: String, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Box(
        modifier
            .height(38.dp)
            .background(if (focused) TvPlayerChrome.Paper else Color(0xFF333333), CircleShape)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = TvPlayerType.ButtonLabel.copy(color = if (focused) TvPlayerChrome.Ink else TvPlayerChrome.Paper), maxLines = 1)
    }
}

package org.siloserver.silo.tv.ui.screens.livetv

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Star
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.livetv.LiveProgramArt
import org.siloserver.silo.common.livetv.LiveTvChannelColors
import org.siloserver.silo.common.livetv.LiveTvChannelTile
import org.siloserver.silo.common.livetv.LivePlaceholder
import org.siloserver.silo.common.livetv.LiveTvFormat
import org.siloserver.silo.common.livetv.MarkedTitle
import org.siloserver.silo.common.livetv.cardsOnScreen
import org.siloserver.silo.livetv.ListWindow
import org.siloserver.silo.livetv.OnNowEntry
import org.siloserver.silo.tv.ui.focus.requestTvContentInitialFocus
import org.siloserver.silo.tv.ui.theme.FocusedContainer
import org.siloserver.silo.tv.ui.theme.FocusedContent
import org.siloserver.silo.tv.ui.theme.SiloOnSurface

private const val ON_NOW_COLUMNS = 4

/** The place of the card the remote is or was on. */
internal class TvOnNowFocus(val index: androidx.compose.runtime.MutableIntState) {
    /** The card moved under the remote, or another was asked for: focus follows it to where it is. */
    var follow by mutableStateOf(false)

    fun moveBy(rows: Int) = goTo((index.intValue + rows).coerceAtLeast(0))

    fun goTo(row: Int) {
        index.intValue = row
        follow = true
    }
}

@Composable
internal fun rememberTvOnNowFocus(): TvOnNowFocus {
    val index = rememberSaveable { androidx.compose.runtime.mutableIntStateOf(0) }
    return remember { TvOnNowFocus(index) }
}

/**
 * The landing view of Live TV on a TV: large cards, four across, each a
 * channel with what it shows now. Select watches the channel; holding Select
 * (or Menu) opens the details, where the favorite toggle lives.
 *
 * Focus always has a card to stand on: the one it was on, or the first, when
 * a refresh, a filter or a closing panel would otherwise leave it nowhere.
 * Cards are named by their place, so one that is still being read can be
 * stood on and keeps focus when its channel arrives.
 * [focusWanted] says when focus is wanted: nothing else on the page holds it.
 */
@Composable
internal fun TvOnNowGrid(
    cards: ListWindow<OnNowEntry>,
    playingId: String?,
    nowMs: Long,
    format: LiveTvFormat,
    /** Held by the screen with [focused], so the cards and focus are where they were after a look at the Full Guide. */
    gridState: androidx.compose.foundation.lazy.grid.LazyGridState,
    focused: TvOnNowFocus,
    focusWanted: () -> Boolean,
    /** Changes when a panel closes, so focus is looked after again. */
    focusEpoch: Any?,
    onFocused: () -> Unit,
    /** The cards on screen, and the one the remote is on. */
    onLook: (first: Int, last: Int, anchor: Int) -> Unit,
    /** Up from the first row of cards: to the search field when it is open, else to the menu. */
    onUpFromTop: () -> Unit,
    onWatch: (OnNowEntry) -> Unit,
    onDetails: (OnNowEntry) -> Unit,
) {
    val wantsFocus by rememberUpdatedState(focusWanted)
    val claims = remember { HashMap<Int, TvFocusClaim>() }

    LaunchedEffect(gridState) {
        snapshotFlow { gridState.cardsOnScreen?.let { it to focused.index.intValue } }
            .filterNotNull()
            .distinctUntilChanged()
            .collect { (shown, at) -> onLook(shown.first, shown.last, if (at in shown) at else shown.first) }
    }
    LaunchedEffect(cards.total, cards.move, focused.follow, focusEpoch, playingId) {
        val held = claims.values.any { it.focused }
        if (cards.total == 0 || (if (held) !focused.follow else !wantsFocus())) {
            // The remote is elsewhere: the next card it goes to is where it is.
            if (!held) focused.follow = false
            return@LaunchedEffect
        }
        val target = focused.index.intValue.coerceIn(0, cards.total - 1)
        if (gridState.cardsOnScreen?.contains(target) != true) gridState.scrollToItem(target)
        // Lazy placement can register the first card after navigation has
        // finished. Re-read its requester on every attempt, and count only
        // focus observed on the card itself as a successful handoff.
        requestTvContentInitialFocus(
            awaitAttempt = { delay(60) },
            isContentFocused = { claims[target]?.focused == true },
            requestFocus = { (held || wantsFocus()) && claims[target]?.requester?.requestFocus() == true },
        )
        focused.follow = false
    }

    val largeText = LocalDensity.current.fontScale > 1.2f
    val fullColumns = if (largeText) ON_NOW_COLUMNS - 1 else ON_NOW_COLUMNS
    val columns = if (playingId == null) fullColumns else fullColumns - 1
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        state = gridState,
        modifier = Modifier.fillMaxSize().padding(end = if (playingId != null) 230.dp else 0.dp),
        contentPadding = PaddingValues(top = 6.dp, bottom = 12.dp, start = 4.dp, end = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(cards.total) { index ->
            val entry = cards[index]
            val claim = remember(index) { TvFocusClaim() }
            DisposableEffect(claim, claims) {
                claims[index] = claim
                onDispose { claims.remove(index, claim) }
            }
            TvOnNowCard(
                entry = entry,
                playing = entry != null && entry.channel.id == playingId,
                nowMs = nowMs,
                format = format,
                expanded = largeText,
                modifier = claim.modifier
                    .onFocusChanged {
                        if (it.isFocused && !focused.follow) {
                            focused.index.intValue = index
                            onFocused()
                        }
                    }
                    .onPreviewKeyEvent { event ->
                        // Which button sits above a card is an accident of layout; Up always lands on the same one.
                        if (index < columns && event.key == Key.DirectionUp) {
                            if (event.type == KeyEventType.KeyDown) onUpFromTop()
                            true
                        } else {
                            false
                        }
                    },
                onWatch = { entry?.let(onWatch) },
                onDetails = { entry?.let(onDetails) },
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun TvOnNowCard(
    /** Null while the card is being read. */
    entry: OnNowEntry?,
    playing: Boolean,
    nowMs: Long,
    format: LiveTvFormat,
    modifier: Modifier,
    onWatch: () -> Unit,
    onDetails: () -> Unit,
    expanded: Boolean = false,
) {
    val now = entry?.now
    val shape = RoundedCornerShape(12.dp)
    val loading = stringResource(CommonR.string.tv_onNow_loading)
    val spoken = entry?.let(format::cardDescription) ?: loading
    val detailsLabel = stringResource(CommonR.string.tv_onNow_details)
    Surface(
        onClick = onWatch,
        onLongClick = onDetails,
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.Transparent,
            contentColor = SiloOnSurface,
            focusedContainerColor = FocusedContainer,
            focusedContentColor = FocusedContent,
            pressedContainerColor = FocusedContainer,
            pressedContentColor = FocusedContent,
        ),
        border = ClickableSurfaceDefaults.border(
            focusedBorder = Border(BorderStroke(3.dp, Color.White), shape = shape),
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.03f),
        modifier = modifier
            .fillMaxWidth()
            .onPreviewKeyEvent { event ->
                // Menu opens the details, like holding Select.
                if (event.key == Key.Menu) {
                    if (event.type == KeyEventType.KeyUp) onDetails()
                    true
                } else {
                    false
                }
            }
            .semantics {
                contentDescription = spoken
                // Holding Select and Menu both open the details; a screen reader offers it by name.
                onLongClick(label = detailsLabel) { onDetails(); true }
            },
    ) {
        if (entry == null) {
            Column(Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                LivePlaceholder(Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                listOf(.55f, .85f, .65f).forEach { part -> LivePlaceholder(Modifier.padding(start = 6.dp).fillMaxWidth(part).height(13.dp)) }
            }
            return@Surface
        }
        Column(Modifier.fillMaxWidth().alpha(if (entry.channel.cannotPlay) .55f else 1f).clearAndSetSemantics { }) {

            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp))) {
                LiveProgramArt(entry, Modifier.fillMaxSize())
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0x66000000), Color.Transparent, Color(0x99000000)))))
                val badge = when {
                    entry.channel.cannotPlay -> stringResource(CommonR.string.tv_live_unplayable)
                    now != null -> format.timeLeft(now.endMs, nowMs)
                    entry.noListing -> null
                    else -> stringResource(CommonR.string.tv_onNow_offAir)
                }
                badge?.let {
                    Text(it, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                        modifier = Modifier.padding(7.dp).clip(CircleShape).background(Color(0xBC000000)).padding(horizontal = 7.dp, vertical = 3.dp))
                }
                if (entry.channel.favorite) Icon(Icons.Rounded.Star, null, Modifier.align(Alignment.TopEnd).padding(7.dp)
                    .size(23.dp).clip(CircleShape).background(Color(0xCF000000)).padding(3.dp), tint = Color(0xFFFFCA44))

                if (now != null || entry.noListing) {
                    Icon(if (playing) Icons.Rounded.Fullscreen else Icons.Rounded.PlayArrow, null, Modifier.align(Alignment.BottomEnd).padding(8.dp)
                        .size(24.dp).clip(CircleShape).background(Color(0xB8000000)).padding(3.dp), tint = Color.White)
                }
                if (now != null) {
                    Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp).background(Color(0x55FFFFFF))) {
                        Box(Modifier.fillMaxWidth(now.progress(nowMs)).height(3.dp).background(LiveTvChannelColors.accent(entry.channel)))
                    }
                }
            }
            Column(Modifier.padding(horizontal = 6.dp, vertical = 5.dp)) {
                val zone = if (format.showsZoneLine) " · " + format.zoneName() else ""
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LiveTvChannelTile(entry.channel, 21.dp)
                    val station = LiveTvFormat.channelName(entry.channel)
                    Text(station, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(start = 5.dp))
                }
                val title = if (now != null && now.heading == entry.channel.name) stringResource(CommonR.string.tv_player_live)
                    else now?.heading ?: format.nothingOn(entry)
                MarkedTitle(now?.mark(nowMs), color = LocalContentColor.current, size = 12) { modifier ->
                    Text(title, fontWeight = if (entry.noListing) FontWeight.Normal else FontWeight.Bold, fontSize = 15.sp, maxLines = 2,
                        modifier = modifier.alpha(if (entry.noListing) .7f else 1f),
                        lineHeight = 17.sp, overflow = TextOverflow.Ellipsis)
                }
                val secondary = LocalContentColor.current.copy(alpha = .86f)
                if (now != null) {
                    val facts = format.secondLine(now) ?: (format.timeRange(now.startMs, now.endMs) + zone)
                    Text(facts, fontSize = 14.sp, lineHeight = 17.sp, color = secondary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                val match = format.upcomingMatch(entry.channel, nowMs)
                if (match != null) Text(match, fontSize = 14.sp, lineHeight = 17.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = if (expanded) 2 else 1, overflow = TextOverflow.Ellipsis)
                else entry.next?.takeUnless { entry.noListing || it.heading == entry.channel.name }?.let { next ->
                    // Home has a fixed height shelf. Keep the next program identifiable
                    // there, and allow its time and title to wrap on the wider guide cards.
                    val upcoming = if (!expanded && LocalDensity.current.fontScale > 1.2f) {
                        stringResource(CommonR.string.tv_player_next, next.heading)
                    } else {
                        val separator = if (expanded) "\n" else " · "
                        stringResource(CommonR.string.tv_onNow_upNext) + " · " + format.time(next.startMs) + zone + separator + next.heading
                    }
                    Text(upcoming,
                        fontSize = 14.sp, lineHeight = 17.sp, color = secondary,
                        maxLines = if (expanded) 2 else 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

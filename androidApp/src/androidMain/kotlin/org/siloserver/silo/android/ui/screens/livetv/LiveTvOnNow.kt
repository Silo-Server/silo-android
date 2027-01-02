package org.siloserver.silo.android.ui.screens.livetv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import org.siloserver.silo.android.ui.components.ErrorView
import org.siloserver.silo.android.ui.navigation.LocalBottomChromeInset
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.livetv.LiveProgramArt
import org.siloserver.silo.common.livetv.LiveTvChannelColors
import org.siloserver.silo.common.livetv.LiveTvChannelTile
import org.siloserver.silo.common.livetv.MarkedTitle
import org.siloserver.silo.common.livetv.rememberLiveTvFormat
import org.siloserver.silo.livetv.LiveTvHomeRow
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.common.livetv.LivePlaceholder
import org.siloserver.silo.common.livetv.LiveTvFormat
import org.siloserver.silo.common.livetv.cardsOnScreen
import org.siloserver.silo.common.ui.components.DeferImagePresentationWhileScrolling
import org.siloserver.silo.livetv.ListWindow
import org.siloserver.silo.livetv.OnNowEntry
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.viewmodel.GuideUiState
import org.siloserver.silo.viewmodel.LiveTvGuideViewModel

/**
 * On Now: a card for every channel with what it shows
 * now. Cards widen with the system text size. Only the cards on
 * screen are composed, so only their artwork is fetched.
 */
@Composable
internal fun OnNowContent(
    state: GuideUiState,
    format: LiveTvFormat,
    viewModel: LiveTvGuideViewModel,
    /** Held by the screen, so the cards are where they were after a look at the Full Guide. */
    gridState: androidx.compose.foundation.lazy.grid.LazyGridState,
    onWatchChannel: (String) -> Unit,
    playingId: String?,
) {
    val onNow = state.onNow
    Box(modifier = Modifier.fillMaxSize()) {
        when {
            onNow == null && state.onNowFailed -> ErrorView(
                message = stringResource(CommonR.string.tv_onNow_loadFailed),
                onRetry = viewModel::reload,
            )
            onNow == null -> GuideLoading(stringResource(CommonR.string.tv_onNow_loading))
            onNow.total == 0 && !state.onNowLoading -> EmptyGuide(state, viewModel)
            else -> OnNowCards(onNow, state.clockOffsetMs, format, viewModel, gridState, onWatchChannel, playingId)
        }
        if ((state.onNowLoading || state.onNowPartial) && onNow != null) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(2.dp).align(Alignment.TopCenter))
        }
    }
}

@Composable
private fun OnNowCards(
    cards: ListWindow<OnNowEntry>,
    clockOffsetMs: Long,
    format: LiveTvFormat,
    viewModel: LiveTvGuideViewModel,
    gridState: androidx.compose.foundation.lazy.grid.LazyGridState,
    onWatchChannel: (String) -> Unit,
    playingId: String?,
) {
    // Progress and "time left" move with the server's clock.
    val nowMs = rememberServerNow(clockOffsetMs)
    // Only the cards on screen are read, and read again when one of their programs ends.
    LaunchedEffect(gridState, viewModel) {
        snapshotFlow { gridState.cardsOnScreen }.filterNotNull().distinctUntilChanged()
            .collect { viewModel.lookAtCards(it.first, it.last) }
    }
    BoxWithConstraints {
        val columns = liveCardColumns(maxWidth.value, LocalDensity.current.fontScale)
        DeferImagePresentationWhileScrolling(gridState) {
            LazyVerticalGrid(
                columns = GridCells.Fixed(columns),
                state = gridState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 40.dp + LocalBottomChromeInset.current),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(cards.total) { index ->
                    val entry = cards[index]
                    if (entry == null) LoadingCard() else OnNowCard(
                        entry = entry,
                        playing = entry.channel.id == playingId,
                        nowMs = nowMs,
                        format = format,
                        onWatch = { onWatchChannel(entry.channel.id) },
                        onDetails = { viewModel.selectOnNow(entry) },
                        onToggleFavorite = { viewModel.toggleFavorite(entry.channel) },
                    )
                }
            }
        }
    }
}

/** A card whose channel is still being read keeps its place, at the height of a full one. */
@Composable
private fun LoadingCard() {
    val loading = stringResource(CommonR.string.tv_onNow_loading)
    val line = with(LocalDensity.current) { 15.sp.toDp() }
    Column(Modifier.fillMaxWidth().semantics { contentDescription = loading }) {
        LivePlaceholder(Modifier.fillMaxWidth().aspectRatio(16f / 9f))
        Column(Modifier.padding(6.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            LivePlaceholder(Modifier.fillMaxWidth(.6f).height(line))
            LivePlaceholder(Modifier.fillMaxWidth(.9f).height(line))
            LivePlaceholder(Modifier.fillMaxWidth(.7f).height(line))
        }
    }
}

internal fun liveCardColumns(widthDp: Float, fontScale: Float): Int {
    val minimum = when {
        fontScale > 1.25f -> 285
        widthDp >= 600f -> 200
        else -> 156
    }
    // Two 16dp edges with 12dp between adjacent cards.
    return ((widthDp - 20f) / (minimum + 12)).toInt().coerceIn(1, 5)
}

@Composable
internal fun HomeOnNowRow(live: LiveTvHomeRow, onWatch: (String) -> Unit, openRow: () -> Unit) {
    val store = org.koin.compose.koinInject<LiveTvStore>()
    val zone by store.chosenTimeZone.collectAsState()
    val format = rememberLiveTvFormat(zone, live.onNow.utcOffsets)
    val nowMs = rememberServerNow(live.onNow.clockOffsetMs)
    val title = live.row.title.ifBlank { stringResource(CommonR.string.tv_view_onNow) }
    val width = if (LocalDensity.current.fontScale > 1.25f) 285.dp else 210.dp
    Column {
        Row(
            modifier = Modifier.clickable(onClick = openRow).padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f, fill = false).semantics { heading() })
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, stringResource(CommonR.string.tv_title))
        }
        GuideZone(format, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp))
        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(live.onNow.items, key = { it.channel.id }) { entry ->
                Box(Modifier.width(width)) {
                    OnNowCard(
                        entry, playing = false, nowMs, format,
                        onWatch = { onWatch(entry.channel.id) },
                        onDetails = openRow,
                        onToggleFavorite = null,
                    )
                }
            }
        }
    }
}

@Composable
private fun OnNowCard(
    entry: OnNowEntry,
    playing: Boolean,
    nowMs: Long,
    format: LiveTvFormat,
    onWatch: () -> Unit,
    onDetails: () -> Unit,
    onToggleFavorite: (() -> Unit)?,
) {
    val now = entry.now
    val spoken = format.cardDescription(entry)
    // A live channel plays whatever its guide says is on.
    val playable = now != null || entry.noListing || entry.channel.mode == "live"
    Column(
        Modifier.fillMaxWidth().alpha(if (entry.channel.cannotPlay) .55f else 1f).clickable(
            role = androidx.compose.ui.semantics.Role.Button,
            onClickLabel = stringResource(when {
                playable -> CommonR.string.tv_menu_watch
                onToggleFavorite == null -> CommonR.string.tv_title
                else -> CommonR.string.tv_menu_details
            }),
            onClick = if (playable) onWatch else onDetails,
        ).semantics { contentDescription = spoken; selected = playing },
    ) {

        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp))) {
            LiveProgramArt(entry, Modifier.fillMaxSize())
            if (playing) Box(Modifier.fillMaxSize().border(2.dp, Color.White, RoundedCornerShape(12.dp)))
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0x66000000), Color.Transparent, Color(0x99000000)))))
            val badge = when {
                entry.channel.cannotPlay -> stringResource(CommonR.string.tv_live_unplayable)
                now != null -> format.timeLeft(now.endMs, nowMs)
                entry.noListing -> null
                else -> stringResource(CommonR.string.tv_onNow_offAir)
            }
            badge?.let {
                Text(it, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                    modifier = Modifier.padding(start = 7.dp, top = 7.dp, end = 46.dp).clip(CircleShape).background(Color(0xBC000000)).padding(horizontal = 7.dp, vertical = 3.dp))
            }
            Box(Modifier.align(Alignment.TopEnd)) {
                if (onToggleFavorite != null) FavoriteStar(entry.channel, onToggleFavorite)
                else if (entry.channel.favorite) Icon(Icons.Rounded.Star, null,
                    Modifier.padding(7.dp).size(30.dp).clip(CircleShape).background(Color(0xBC000000)).padding(4.dp),
                    tint = Color(0xFFFBBF24))
            }

            if (playable) {
                Icon(if (playing) Icons.Rounded.Fullscreen else Icons.Rounded.PlayArrow, null, Modifier.align(Alignment.BottomEnd).padding(8.dp)
                    .size(24.dp).clip(CircleShape).background(Color(0xB8000000)).padding(3.dp), tint = Color.White)
            }
            if (now != null) {
                Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp).background(Color(0x55FFFFFF))) {
                    Box(Modifier.fillMaxWidth(now.progress(nowMs)).height(3.dp).background(LiveTvChannelColors.accent(entry.channel)))
                }
            }
        }
        Column(Modifier.padding(horizontal = 6.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LiveTvChannelTile(entry.channel, 21.dp)
                Text(LiveTvFormat.channelName(entry.channel), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(start = 5.dp))
                if (onToggleFavorite != null) IconButton(onClick = onDetails, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Rounded.Info, stringResource(CommonR.string.tv_menu_details) + ", " + entry.channel.name, Modifier.size(18.dp))
                }

            }
            MarkedTitle(now?.mark(nowMs), color = MaterialTheme.colorScheme.onSurface) { modifier ->
                Text(if (now != null && now.heading == entry.channel.name) stringResource(CommonR.string.tv_player_live)
                        else now?.heading ?: format.nothingOn(entry), modifier,
                    fontWeight = if (entry.noListing) FontWeight.Normal else FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (entry.noListing) .7f else 1f),
                    fontSize = 15.sp, lineHeight = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            now?.let {
                Text(format.secondLine(it) ?: format.timeRange(it.startMs, it.endMs),
                    fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = .76f))
            }
            val match = format.upcomingMatch(entry.channel, nowMs)
            if (match != null) Text(match, fontSize = 12.sp, lineHeight = 15.sp, fontWeight = FontWeight.SemiBold,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            else entry.next?.takeUnless { entry.noListing || it.heading == entry.channel.name }?.let {
                Text(stringResource(CommonR.string.tv_onNow_upNext) + " · " + format.upNext(it), fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = .7f), lineHeight = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun FavoriteStar(channel: TvChannel, onToggle: () -> Unit) {
    // Named for its channel: on a screen of cards a bare "Add to favorites" says nothing.
    val label = stringResource(if (channel.favorite) CommonR.string.tv_menu_removeFavorite else CommonR.string.tv_menu_addFavorite) +
        ", " + stringResource(CommonR.string.tv_guide_spoken_channel, LiveTvFormat.channelName(channel))
    IconButton(onClick = onToggle) {
        Icon(
            if (channel.favorite) Icons.Rounded.Star else Icons.Rounded.StarBorder,
            contentDescription = label,
            modifier = Modifier.size(31.dp).clip(CircleShape).background(Color(0xBC000000)).padding(4.dp),
            tint = if (channel.favorite) Color(0xFFFBBF24) else Color.White,
        )
    }
}

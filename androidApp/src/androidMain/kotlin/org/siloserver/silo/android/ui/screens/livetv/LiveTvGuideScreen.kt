package org.siloserver.silo.android.ui.screens.livetv

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animate
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.LiveTv
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlin.math.roundToInt
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import org.siloserver.silo.android.ui.components.EmptyStateView
import org.siloserver.silo.android.ui.components.ErrorView
import org.siloserver.silo.android.ui.components.SiloTopBar
import org.siloserver.silo.android.ui.navigation.LocalBottomChromeInset
import org.siloserver.silo.android.ui.navigation.LocalBottomNavScrolledToTop
import org.siloserver.silo.android.ui.navigation.OnTabReselected
import org.siloserver.silo.android.ui.navigation.ReportBottomNavPageTop
import org.siloserver.silo.android.ui.theme.SiloSurfaceElevated
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.livetv.FollowList
import org.siloserver.silo.common.livetv.GuideGlide
import org.siloserver.silo.common.livetv.LiveFilterMenu
import org.siloserver.silo.common.livetv.LivePlaceholder
import org.siloserver.silo.common.livetv.LiveSearch
import org.siloserver.silo.common.livetv.LiveTvChannelColors
import org.siloserver.silo.common.livetv.LiveTvChannelTile
import org.siloserver.silo.common.livetv.LiveTvFormat
import org.siloserver.silo.common.livetv.LiveViewer
import org.siloserver.silo.common.livetv.MarkedTitle
import org.siloserver.silo.common.livetv.channelFilters
import org.siloserver.silo.common.livetv.detailCell
import org.siloserver.silo.common.livetv.glideToTop
import org.siloserver.silo.common.livetv.prepareGlide
import org.siloserver.silo.common.livetv.rememberLiveTvFormat
import org.siloserver.silo.common.livetv.rowsOnScreen
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.livetv.GUIDE_STEP_MS
import org.siloserver.silo.livetv.GuideBlock
import org.siloserver.silo.livetv.GuideCell
import org.siloserver.silo.livetv.GuideRow
import org.siloserver.silo.livetv.GuideView
import org.siloserver.silo.livetv.ListWindow
import org.siloserver.silo.livetv.clampGuideView
import org.siloserver.silo.livetv.guideBlocks
import org.siloserver.silo.livetv.guideGlideLimit
import org.siloserver.silo.livetv.guideNowViewStart
import org.siloserver.silo.model.livetv.ProgramMark
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.util.parseRfc3339ToEpochMillis
import org.siloserver.silo.viewmodel.GuideFilter
import org.siloserver.silo.viewmodel.GuideNotice
import org.siloserver.silo.viewmodel.GuideUiState
import org.siloserver.silo.viewmodel.LiveTvGuideViewModel

// Programs shorter than this are too narrow to draw or to tap one by one.
private const val MIN_BLOCK_MS = 5 * 60_000L
private val ChannelColumnWidth = 116.dp

// A cell at least this wide shows its program's picture beside its title.
private val ThumbnailMinCellWidth = 188.dp

// This much of a cell must be in view for its program's mark to stand beside the title, with a picture or without.
private val MarkMinCellWidth = 230.sp
private val BaseRowHeight = 66.dp

/**
 * The Live TV guide on a phone: channels down the side, time across, both
 * axes scrolled by touch. Tapping what is on now, or a channel, watches it;
 * tapping any other program opens its details.
 */
@Composable
fun LiveTvGuideScreen(
    viewModel: LiveTvGuideViewModel,
    /** Null in the Live tab, which has nothing to go back to. */
    onBackClick: (() -> Unit)?,
    onWatchChannel: (channelId: String) -> Unit,
    onPlayOn: (TvChannel) -> Unit,
    onOpenInLibrary: (contentId: String) -> Unit,
    viewer: LiveViewer,
    /** The profile button at the end of the header, in the Live tab. */
    profileMenu: (@Composable () -> Unit)? = null,
) {
    val state by viewModel.state.collectAsState()
    val format = rememberLiveTvFormat(state.chosenTimeZone, state.utcOffsets)
    val place = rememberGuideScroll(state)
    val shownList: ScrollableState = if (state.view == GuideView.OnNow) place.onNow else place.rows
    ReportBottomNavPageTop(shownList)
    val showTabBar = LocalBottomNavScrolledToTop.current
    LaunchedEffect(state.view) { if (!shownList.canScrollBackward) showTabBar() }
    OnTabReselected {
        if (state.view == GuideView.OnNow) place.onNow.animateScrollToItem(0) else viewModel.resetGuide()
    }
    val filters = channelFilters(state.lineup)
    var searching by rememberSaveable { mutableStateOf(state.search.isNotEmpty()) }
    var query by rememberSaveable { mutableStateOf(state.search) }
    // Back from the player, the results are what the viewer returns to, not the keyboard.
    val searchedBefore = remember { searching }
    LaunchedEffect(query) {
        if (query.isNotEmpty()) delay(250)
        viewModel.search(query)
    }
    // A search looks at Now; closing it goes back to the time the viewer had scrolled to, with their channel.
    var timeBeforeSearch by rememberSaveable { mutableStateOf<Long?>(null) }
    fun openSearch() {
        timeBeforeSearch = place.time.value
        place.time.value = null
        searching = true
    }
    // Can be asked for while the player hides the guide, with the search saved.
    var searchClears by rememberSaveable { mutableIntStateOf(state.searchClears) }
    LaunchedEffect(state.searchClears) {
        if (state.searchClears > searchClears) {
            query = ""
            searching = false
            timeBeforeSearch = null
        }
        searchClears = state.searchClears
    }
    fun cancelSearch() {
        query = ""
        searching = false
        place.time.value = timeBeforeSearch
    }
    BackHandler(searching || viewer.returnToPlayer) { if (searching) cancelSearch() else viewer.restore() }
    var collectionsOpen by rememberSaveable { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val strings = LocalResources.current

    // Coming back to the guide (from a channel, from the background) reads it
    // once; while it is off screen it reads nothing.
    LifecycleResumeEffect(viewModel) {
        viewModel.resumed()
        onPauseOrDispose { viewModel.paused() }
    }

    // The notice stays in the state while its message is on screen: clearing
    // it first would restart this effect and take the message away with it.
    LaunchedEffect(state.notice) {
        when (val notice = state.notice ?: return@LaunchedEffect) {
            is GuideNotice.CollectionHidden -> {
                val result = snackbar.showSnackbar(
                    message = strings.getString(CommonR.string.tv_collections_hiddenNotice, notice.collection.name),
                    actionLabel = strings.getString(CommonR.string.tv_collections_undo),
                    duration = SnackbarDuration.Long,
                )
                if (result == SnackbarResult.ActionPerformed) viewModel.setCollectionHidden(notice.collection, hidden = false)
            }
            GuideNotice.FavoriteFailed -> snackbar.showSnackbar(strings.getString(CommonR.string.tv_favorite_saveFailed))
            GuideNotice.CollectionFailed -> snackbar.showSnackbar(strings.getString(CommonR.string.tv_collections_saveFailed))
        }
        viewModel.noticeShown()
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).imePadding()) {
        val scale = LocalDensity.current.fontScale
        val titleReserve = 64.dp * scale
        val onBack = if (viewer.returnToPlayer) viewer::restore else onBackClick
        // The header's margins, search, and Back or the profile button.
        val buttons = if (onBack != null && profileMenu != null) 160.dp else 112.dp
        val filtersBelowTitle = maxWidth < buttons + titleReserve + 112.dp * scale
        val filterWidth = if (filtersBelowTitle) maxWidth - 80.dp else minOf(196.dp, maxWidth - buttons - titleReserve)
        val showFilters = !state.notAvailable && (!searching || state.filter != GuideFilter.All)
        @Composable fun Filters() {
            LiveFilterMenu(
                choices = filters,
                selected = filters.firstOrNull { it.filter == state.filter } ?: filters.first(),
                tv = false,
                onChoose = { viewModel.setFilter(it.filter) },
                modifier = Modifier.widthIn(max = filterWidth.coerceAtLeast(48.dp)),
                onCollections = if (state.lineup.allCollections.isNotEmpty()) ({ collectionsOpen = true }) else null,
                onHideCollection = if (state.filter is GuideFilter.Collection) viewModel::hideSelectedCollection else null,
            )
            if (!searching) IconButton(onClick = ::openSearch) {
                Icon(Icons.Rounded.Search, stringResource(CommonR.string.nav_search))
            }
        }
        Column(modifier = Modifier.fillMaxSize()) {
            SiloTopBar(
                title = stringResource(CommonR.string.tv_title),
                onBackClick = onBack,
                actions = {
                    if (showFilters && !filtersBelowTitle) Filters()
                    if (profileMenu != null) Box(Modifier.padding(end = 12.dp)) { profileMenu() }
                },
            )
            if (showFilters && filtersBelowTitle) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Filters()
                }
            }
            when {
                state.notAvailable -> EmptyStateView(
                    title = stringResource(CommonR.string.tv_unavailable_title),
                    subtitle = stringResource(CommonR.string.tv_unavailable_body),
                    icon = Icons.Outlined.LiveTv,
                )
                else -> {
                    ViewSwitch(state.view) {
                        // The guide starts over: closing the search does not go back to an earlier place.
                        if (it == GuideView.FullGuide) timeBeforeSearch = null
                        viewModel.setView(it)
                    }
                    GuideZone(format, Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
                    if (searching) Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp)) {
                        LiveSearch(query, { query = it }, false, ::cancelSearch, takeFocus = !searchedBefore)
                    }
                    val noMatches = when (state.view) {
                        GuideView.OnNow -> state.onNow?.total == 0 && (state.onNowPartial || !state.onNowLoading)
                        GuideView.FullGuide -> state.guide?.total == 0 && (state.partial || !state.loading)
                    }
                    val checking = if (state.view == GuideView.OnNow) state.onNowPartial else state.partial
                    if (state.search.isNotBlank() && noMatches) {
                        Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
                            Text(stringResource(if (checking) CommonR.string.tv_search_checkingPrograms else CommonR.string.search_empty))
                            TextButton(onClick = ::cancelSearch) { Text(stringResource(CommonR.string.search_clear)) }
                        }
                    } else when (state.view) {
                        GuideView.OnNow -> OnNowContent(state, format, viewModel, place.onNow, onWatchChannel, viewer.channel?.id)
                        GuideView.FullGuide -> GuideContent(state, format, viewModel, place, onWatchChannel, viewer.channel?.id)
                    }
                }
            }
        }
        if (!collectionsOpen) SnackbarHost(snackbar, modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = LocalBottomChromeInset.current))
    }

    state.selection?.let { selection ->
        LiveTvProgramSheet(
            selection = selection,
            format = format,
            nowMs = rememberServerNow(state.clockOffsetMs),
            state = state,
            onDismiss = viewModel::clearSelection,
            onWatch = {
                viewModel.clearSelection()
                onWatchChannel(selection.channel.id)
            },
            onPlayOn = {
                viewModel.clearSelection()
                onPlayOn(selection.channel)
            },
            onToggleFavorite = { viewModel.toggleFavorite(selection.channel) },
            onOpenInLibrary = { contentId ->
                viewModel.clearSelection()
                onOpenInLibrary(contentId)
            },
        )
    }
    if (collectionsOpen) {
        LiveTvCollectionsSheet(
            snackbar = snackbar,
            lineup = state.lineup,
            onSetHidden = { collection, hidden -> viewModel.setCollectionHidden(collection, hidden) },
            onDismiss = { collectionsOpen = false },
        )
    }
}

private fun serverNow(clockOffsetMs: Long): Long = System.currentTimeMillis() + clockOffsetMs

@Composable
internal fun rememberServerNow(clockOffsetMs: Long): Long {
    var nowMs by remember(clockOffsetMs) { mutableLongStateOf(serverNow(clockOffsetMs)) }
    LaunchedEffect(clockOffsetMs) {
        while (true) {
            delay(15_000)
            nowMs = serverNow(clockOffsetMs)
        }
    }
    return nowMs
}

/**
 * Where the viewer is in each view: how far the cards and the rows are
 * scrolled and the time at the grid's edge. Held above both views, so a look
 * at the other one comes back to the same place.
 */
internal class GuideScroll(
    val onNow: androidx.compose.foundation.lazy.grid.LazyGridState,
    val rows: androidx.compose.foundation.lazy.LazyListState,
    /** The time the viewer scrolled to; null at Now, which moves with the clock. */
    val time: androidx.compose.runtime.MutableState<Long?>,
    gliding: androidx.compose.runtime.MutableState<Boolean>,
) {
    /** The guide starts over: the grid is on its way to the first channel and to Now. */
    var gliding by gliding

    /** How much time the grid shows at once. */
    var viewMs = 0L

    /** Before the first rows are laid out: rows and hours farther away are not held any more. */
    fun startGlide(nowMs: Long) {
        rows.prepareGlide()
        time.value = time.value?.let {
            val end = guideNowViewStart(nowMs)
            val limit = guideGlideLimit(viewMs)
            it.coerceIn(end - limit, end + limit)
        }
        gliding = true
    }
}

@Composable
private fun rememberGuideScroll(state: GuideUiState): GuideScroll {
    val onNow = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    val rows = androidx.compose.foundation.lazy.rememberLazyListState()
    val time = rememberSaveable { mutableStateOf<Long?>(null) }
    // Now can be asked for from the player, while the guide is off screen with its place saved.
    var nowRequests by rememberSaveable { mutableIntStateOf(state.nowRequests) }
    LaunchedEffect(state.nowRequests) {
        if (state.nowRequests != nowRequests) time.value = null
        nowRequests = state.nowRequests
    }
    FollowList(state.onNow?.move, onNow)
    // Saved, so that a screen made anew on the way still arrives.
    val gliding = rememberSaveable { mutableStateOf(false) }
    val place = remember(onNow, rows, time, gliding) { GuideScroll(onNow, rows, time, gliding) }
    FollowList(state.guide?.move, rows) { place.startGlide(serverNow(state.clockOffsetMs)) }
    return place
}

@Composable
private fun GuideContent(
    state: GuideUiState,
    format: LiveTvFormat,
    viewModel: LiveTvGuideViewModel,
    place: GuideScroll,
    onWatchChannel: (String) -> Unit,
    playingId: String?,
) {
    val guide = state.guide
    Column(Modifier.fillMaxSize()) {
        if (state.incomplete) Text(stringResource(CommonR.string.tv_guide_incomplete))
        Box(modifier = Modifier.fillMaxSize()) {
            when {
                guide == null && state.failed -> ErrorView(
                    message = stringResource(CommonR.string.tv_guide_loadFailed),
                    onRetry = viewModel::reload,
                )
                guide == null -> GuideLoading(stringResource(CommonR.string.tv_guide_loading))
                guide.total == 0 && !state.loading -> EmptyGuide(state, viewModel)
                else -> GuideGrid(
                    guide = guide,
                    clockOffsetMs = state.clockOffsetMs,
                    format = format,
                    playingId = playingId,
                    place = place,
                    onLook = viewModel::lookAtGrid,
                    onDetails = viewModel::select,
                    onSelect = { channel, cell ->
                        val now = serverNow(state.clockOffsetMs)
                        if (now in cell.startMs until cell.endMs && (cell.program != null || cell.shortPrograms > 0 || channel.mode == "live")) {
                            onWatchChannel(channel.id)
                        } else viewModel.select(channel, cell)
                    },
                    onWatchChannel = onWatchChannel,
                )
            }
            if ((state.loading || state.partial) && guide != null) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(2.dp).align(Alignment.TopCenter))
            }
        }
    }
}

@Composable
internal fun GuideZone(format: LiveTvFormat, modifier: Modifier = Modifier) {
    if (format.showsZoneLine) Text(
        stringResource(CommonR.string.tv_guide_zoneNamed, format.zoneName()),
        modifier = modifier,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun GuideLoading(label: String) {
    Column(
        Modifier.fillMaxSize().semantics(mergeDescendants = true) {},
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        CircularProgressIndicator(Modifier.size(38.dp), trackColor = MaterialTheme.colorScheme.outline)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

/** On Now or Full Guide: two choices of one switch, the chosen one filled. */
@Composable
private fun ViewSwitch(view: GuideView, onChoose: (GuideView) -> Unit) {
    val label = stringResource(CommonR.string.tv_view_label)
    Row(
        modifier = Modifier
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(50))
            .background(SiloSurfaceElevated)
            .border(BorderStroke(1.dp, MaterialTheme.colorScheme.outline), RoundedCornerShape(50))
            .padding(3.dp)
            .selectableGroup()
            .semantics { contentDescription = label },
    ) {
        listOf(GuideView.FullGuide to CommonR.string.tv_view_fullGuide, GuideView.OnNow to CommonR.string.tv_view_onNow).forEach { (choice, text) ->
            val selected = view == choice
            // A segment is a touch target of its own: 48 dp tall whatever the text needs.
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(if (selected) MaterialTheme.colorScheme.onSurface else Color.Transparent)
                    .weight(1f)
                    .selectable(selected = selected, role = Role.RadioButton, onClick = { onChoose(choice) })
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Text(
                    text = stringResource(text),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    color = if (selected) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
internal fun EmptyGuide(state: GuideUiState, viewModel: LiveTvGuideViewModel) {
    if (state.filter == GuideFilter.All) {
        EmptyStateView(
            title = stringResource(CommonR.string.tv_guide_empty_title),
            subtitle = stringResource(CommonR.string.tv_guide_empty_body),
            icon = Icons.Outlined.LiveTv,
        )
        return
    }
    val favorites = state.filter == GuideFilter.Favorites
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(stringResource(if (favorites) CommonR.string.tv_guide_emptyFavorites_title else CommonR.string.search_empty),
            style = MaterialTheme.typography.titleMedium)
        if (favorites) Text(stringResource(CommonR.string.tv_guide_emptyFavorites_hint))
        TextButton(onClick = { viewModel.setFilter(GuideFilter.All) }) {
            Text(stringResource(CommonR.string.library_clearFilters))
        }
    }
}

@Composable
private fun GuideGrid(
    guide: ListWindow<GuideRow>,
    place: GuideScroll,
    /** The rows and the time on screen. */
    onLook: (first: Int, last: Int, fromMs: Long, toMs: Long) -> Unit,
    clockOffsetMs: Long,
    format: LiveTvFormat,
    playingId: String?,
    onSelect: (TvChannel, GuideCell) -> Unit,
    onDetails: (TvChannel, GuideCell) -> Unit,
    onWatchChannel: (String) -> Unit,
) {
    val listState = place.rows
    val time = place.time
    val density = LocalDensity.current
    // Rows grow with the font size, so two lines of large text still fit.
    val rowHeight = BaseRowHeight * density.fontScale.coerceIn(1f, 1.7f)
    // A label stacks the day under the time. Let both text lines grow with
    // accessibility settings and start the marker at their actual edge.
    val typography = MaterialTheme.typography
    val rulerHeight = with(density) {
        maxOf(48.dp, typography.labelSmall.lineHeight.toDp() * 2 + 10.dp)
    }
    val nowMs = rememberServerNow(clockOffsetMs)
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val viewportPx = with(density) { (maxWidth - ChannelColumnWidth).toPx() }.coerceAtLeast(1f)
        // Keep one half hour in view, widening short slots when larger text needs it.
        // Fifteen minutes should still leave room for two words on a phone.
        val minuteWidth = with(density) { (viewportPx / 60).coerceIn(5.6.dp.toPx(), 6.dp.toPx()) }
        val pxPerMs = minOf(minuteWidth * density.fontScale.coerceIn(1f, 1.7f), viewportPx / 30) / 60_000f
        val viewMs = (viewportPx / pxPerMs).toLong()
        SideEffect { place.viewMs = viewMs }
        // The time at the left edge of every row. It is an instant, not a
        // place in the hours that happen to be loaded: other hours arrive, and
        // the half hour turns, without anything on screen moving.
        val clock by rememberUpdatedState(nowMs)
        val edgeMs = remember(time) { { time.value ?: guideNowViewStart(clock) } }
        val scrollable = rememberScrollableState { delta ->
            val before = edgeMs()
            val after = clampGuideView(before - (delta / pxPerMs).toLong(), viewMs, clock)
            time.value = after
            (before - after) * pxPerMs
        }
        LaunchedEffect(place.gliding) {
            if (!place.gliding) return@LaunchedEffect
            try {
                coroutineScope {
                    launch { listState.glideToTop() }
                    // Takes over from a fling through the hours. A finger takes over from it.
                    if (time.value != null) launch {
                        scrollable.scroll {
                            val end = guideNowViewStart(clock)
                            val from = edgeMs() - end
                            animate(1f, 0f, animationSpec = GuideGlide) { left, _ -> time.value = end + (from * left).toLong() }
                            time.value = null
                        }
                    }
                }
            } finally {
                place.gliding = false
            }
        }
        LaunchedEffect(listState, edgeMs, viewMs) {
            // The hours a glide passes are not read: it is at Now in a moment.
            fun lookMs() = if (place.gliding) guideNowViewStart(clock) else edgeMs()
            snapshotFlow { listState.rowsOnScreen?.let { it to lookMs().floorDiv(LOOK_STEP_MS) * LOOK_STEP_MS } }
                .filterNotNull()
                .distinctUntilChanged()
                .collect { (rows, fromMs) -> onLook(rows.first, rows.last, fromMs, fromMs + viewMs + LOOK_STEP_MS) }
        }
        val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
        val nowLineColor = Color(0xFFFF4556)
        val channelColumnPx = with(density) { ChannelColumnWidth.toPx() }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .scrollable(scrollable, Orientation.Horizontal, reverseDirection = rtl)
                .drawWithContent {
                    // Keep the marker behind the titles. Only the ticks between rows are opaque.
                    val x = channelColumnPx + (nowMs - edgeMs()) * pxPerMs
                    if (x >= channelColumnPx && x <= size.width) {
                        val lineX = if (rtl) size.width - x else x
                        val top = rulerHeight.toPx()
                        val visible = listState.layoutInfo.visibleItemsInfo
                        val last = visible.lastOrNull()
                        val bottom = minOf(size.height, top + (last?.let { it.offset + it.size } ?: 0))
                        drawLine(nowLineColor.copy(alpha = .32f), Offset(lineX, top), Offset(lineX, bottom), strokeWidth = 1.5.dp.toPx())
                        drawContent()
                        drawCircle(nowLineColor, 4.dp.toPx(), Offset(lineX, top - 4.dp.toPx()))
                        visible.forEach { item ->
                            val y = top + item.offset
                            if (y >= top) drawLine(nowLineColor, Offset(lineX, y - 4.dp.toPx()), Offset(lineX, y + 4.dp.toPx()), strokeWidth = 2.dp.toPx())
                        }
                    } else drawContent()
                },
        ) {
            Ruler(edgeMs, viewMs, pxPerMs, nowMs, format, rulerHeight)
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 32.dp + LocalBottomChromeInset.current)) {
                items(guide.total) { index ->
                    val row = guide[index]
                    val dimmed = row?.channel?.cannotPlay == true
                    Row(
                        modifier = Modifier.fillMaxWidth().height(rowHeight).padding(vertical = 2.dp)
                            .alpha(if (dimmed) .55f else 1f),
                    ) {
                        if (row == null) {
                            LoadingRow()
                            return@Row
                        }
                        ChannelCell(row.channel, format, onClick = { onWatchChannel(row.channel.id) })
                        BlockStrip(
                            row = row,
                            pxPerMs = pxPerMs,
                            edgeMs = edgeMs,
                            viewportPx = viewportPx,
                            nowMs = nowMs,
                            format = format,
                            playingId = playingId,
                            onSelect = onSelect,
                            onDetails = onDetails,
                            onShowTime = { time.value = clampGuideView(it, viewMs, nowMs) },
                        )
                    }
                }
            }
        }
    }
}

// The hours to read follow the time on screen in steps, not with every pixel of a scroll.
private const val LOOK_STEP_MS = 10 * 60_000L

/** A row whose channel is still being read keeps its place in the list. */
@Composable
private fun RowScope.LoadingRow() {
    val loading = stringResource(CommonR.string.tv_guide_loading)
    LivePlaceholder(
        Modifier.width(ChannelColumnWidth).fillMaxHeight().padding(start = 8.dp, end = 4.dp).semantics { contentDescription = loading },
    )
    LivePlaceholder(Modifier.weight(1f).fillMaxHeight().padding(horizontal = 1.dp))
}

@Composable
private fun Ruler(
    edgeMs: () -> Long,
    viewMs: Long,
    pxPerMs: Float,
    nowMs: Long,
    format: LiveTvFormat,
    rulerHeight: Dp,
) {
    val ticks by remember(edgeMs, viewMs) {
        derivedStateOf {
            val first = edgeMs().floorDiv(GUIDE_STEP_MS)
            (first..first + viewMs / GUIDE_STEP_MS + 1).map { it * GUIDE_STEP_MS }
        }
    }
    Row(modifier = Modifier.fillMaxWidth().height(rulerHeight), verticalAlignment = Alignment.CenterVertically) {
        Spacer(Modifier.width(ChannelColumnWidth))
        // Times on the ruler are read with each cell; the ruler itself is decoration for TalkBack.
        BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxHeight().clipToBounds().semantics(mergeDescendants = true) { }) {
            val labelLimit = constraints.maxWidth.toFloat()
            // The first label in full view carries the day while the viewer browses another one.
            val firstShown by remember(edgeMs) { derivedStateOf { (edgeMs() + GUIDE_STEP_MS - 1).floorDiv(GUIDE_STEP_MS) * GUIDE_STEP_MS } }
            ticks.forEach { tick ->
                androidx.compose.runtime.key(tick) {
                    Column(
                        modifier = Modifier
                            .drawWithContent {
                                val left = (tick - edgeMs()) * pxPerMs
                                if (left >= -1f && left + size.width <= labelLimit) drawContent()
                            }
                            .offset { IntOffset(((tick - edgeMs()) * pxPerMs).roundToInt(), 0) }
                            .widthIn(max = with(LocalDensity.current) { (GUIDE_STEP_MS * pxPerMs).toDp() })
                            .padding(start = 6.dp, top = 6.dp),
                    ) {
                        Text(format.time(tick), style = MaterialTheme.typography.labelSmall, maxLines = 1)
                        if (!format.sameDay(tick, tick - GUIDE_STEP_MS) || (tick == firstShown && !format.sameDay(nowMs, tick))) {
                            Text(format.day(tick), style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChannelCell(channel: TvChannel, format: LiveTvFormat, onClick: () -> Unit) {
    val spoken = listOfNotNull(
        format.channelSpoken(channel), stringResource(CommonR.string.tv_live_unplayable).takeIf { channel.cannotPlay },
    ).joinToString(", ")
    val watch = stringResource(CommonR.string.tv_menu_watch)
    Column(
        modifier = Modifier
            .width(ChannelColumnWidth)
            .fillMaxHeight()
            .padding(start = 8.dp, end = 4.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surface)
            .clickable(onClickLabel = watch, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = spoken; heading() }
            .padding(horizontal = 6.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        // The cell says the number, the name and the star once, in its own description.
        Column(Modifier.clearAndSetSemantics { }, horizontalAlignment = Alignment.CenterHorizontally) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                LiveTvChannelTile(channel, size = 24.dp)
                channel.number?.takeIf { it.isNotBlank() }?.let { number ->
                    Text(number, fontSize = 12.sp, lineHeight = 14.sp, maxLines = 1)
                }
                if (channel.favorite) Icon(Icons.Rounded.Star, null, Modifier.size(14.dp), tint = Color(0xFFFBBF24))
            }
            Text(
                channel.name, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                maxLines = if (channel.cannotPlay) 1 else 2, overflow = TextOverflow.Ellipsis, lineHeight = 14.sp,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
            )
            if (channel.cannotPlay) Text(
                stringResource(CommonR.string.tv_live_unplayable), fontSize = 11.sp, lineHeight = 13.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** One row's programs. Only the blocks near the viewport are composed. */
@Composable
private fun RowScope.BlockStrip(
    row: GuideRow,
    pxPerMs: Float,
    edgeMs: () -> Long,
    viewportPx: Float,
    nowMs: Long,
    format: LiveTvFormat,
    playingId: String?,
    onSelect: (TvChannel, GuideCell) -> Unit,
    onDetails: (TvChannel, GuideCell) -> Unit,
    onShowTime: (Long) -> Unit,
) {
    val channel = row.channel
    val density = LocalDensity.current
    val accent = LiveTvChannelColors.accent(channel)
    // Grouped for the rows on screen only, not for the whole lineup.
    val blocks = remember(row.cells) { guideBlocks(row.cells, MIN_BLOCK_MS) }
    val viewMs = (viewportPx / pxPerMs).toLong()
    val visible by remember(blocks, viewMs, edgeMs) {
        derivedStateOf {
            // A margin of one viewport on each side, so scrolling recomposes
            // a row only when a block enters or leaves.
            val first = blocks.indexOfFirst { it.endMs > edgeMs() - viewMs }
            val last = blocks.indexOfLast { it.startMs < edgeMs() + 2 * viewMs }
            if (first < 0) IntRange.EMPTY else first..last
        }
    }
    val details = stringResource(CommonR.string.tv_menu_details)
    Box(modifier = Modifier.weight(1f).fillMaxHeight().clipToBounds()) {
        // Hours that are still being read, before or after those held.
        val unread by remember(row.startMs, row.endMs, viewMs, edgeMs) {
            derivedStateOf { edgeMs() < row.startMs || edgeMs() + viewMs > row.endMs }
        }
        if (unread) LivePlaceholder(
            Modifier.fillMaxSize().padding(horizontal = 1.dp).layout { measurable, constraints ->
                val from = ((row.endMs - edgeMs()) * pxPerMs).roundToInt().coerceIn(0, constraints.maxWidth)
                val to = ((row.startMs - edgeMs()) * pxPerMs).roundToInt().coerceIn(0, constraints.maxWidth)
                val (left, right) = if (from < constraints.maxWidth) from to constraints.maxWidth else 0 to to
                val span = measurable.measure(Constraints.fixed((right - left).coerceAtLeast(0), constraints.maxHeight))
                layout(constraints.maxWidth, constraints.maxHeight) { span.placeRelative(left, 0) }
            },
        )
        visible.forEach { index ->
            val block = blocks.getOrNull(index)
            if (block != null) {
                androidx.compose.runtime.key(block.key) {
                    val startPx = { (block.startMs - edgeMs()) * pxPerMs }
                    val widthPx = (block.endMs - block.startMs) * pxPerMs
                    val width = with(density) { widthPx.toDp() }
                    val onNow = block.startMs <= nowMs && nowMs < block.endMs
                    val unavailable = block.empty
                    val description = format.cellDescription(channel, block, nowMs)
                    val selected = onNow && playingId == channel.id
                    val tunes = onNow && (!unavailable || channel.mode == "live")
                    // A picture where the cell is wide enough to keep its text beside it.
                    val artWidth = with(density) { (ThumbnailMinCellWidth * fontScale.coerceAtLeast(1f)).toPx() }
                    val wrapWidth = with(density) { 80.sp.toPx() }
                    val markWidth = with(density) { MarkMinCellWidth.toPx() }
                    val marked by remember(block.startMs, edgeMs, pxPerMs, widthPx, markWidth, viewportPx) {
                        derivedStateOf { startPx().let { minOf(it + widthPx, viewportPx) - maxOf(it, 0f) } >= markWidth }
                    }
                    val space by remember(block.startMs, edgeMs, pxPerMs, widthPx, artWidth, wrapWidth, viewportPx) {
                        derivedStateOf {
                            val left = startPx()
                            val visiblePx = minOf(left + widthPx, viewportPx) - maxOf(left, 0f)
                            when {
                                visiblePx >= artWidth -> BlockSpace.Artwork
                                visiblePx >= wrapWidth -> BlockSpace.Title
                                else -> BlockSpace.Compact
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .offset { IntOffset(startPx().roundToInt(), 0) }
                            // A program can be wider than the screen: its width is
                            // its length, not what the row has room for.
                            .wrapContentWidth(Alignment.Start, unbounded = true)
                            .width(width)
                            .fillMaxHeight()
                            .padding(horizontal = 1.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(
                                when {
                                    unavailable -> Color.Transparent
                                    onNow -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f)
                                    else -> SiloSurfaceElevated
                                },
                            )
                            .border(
                                when {
                                    selected -> BorderStroke(2.dp, MaterialTheme.colorScheme.onSurface)
                                    // What is on now carries its channel's color.
                                    onNow && !unavailable -> BorderStroke(1.dp, accent.copy(alpha = 0.7f))
                                    else -> BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                                },
                                RoundedCornerShape(8.dp),
                            )
                            .combinedClickable(
                                onClickLabel = if (tunes) stringResource(CommonR.string.tv_menu_watch) else details,
                                role = Role.Button,
                                onLongClickLabel = if (tunes) details else null,
                                onLongClick = if (tunes) ({ onDetails(channel, block.detailCell(nowMs)) }) else null,
                                onClick = { onSelect(channel, block.detailCell(nowMs)) },
                            )
                            .semantics { contentDescription = description; this.selected = selected },
                    ) {
                        // Text only where there is room for it, and kept in view
                        // while its program runs off the left edge.
                        if (width >= 44.dp) {
                            val mark = block.single?.program?.mark(onNow).takeIf { marked }
                            BlockText(block, mark, format, unavailable, viewportPx, startPx, space)
                        }
                    }
                }
            }
        }
        // A search found this channel by what it shows later. Tapping the match goes there.
        val match = format.upcomingMatch(channel, nowMs)
        val matchMs = channel.matched?.programStartAt?.let(::parseRfc3339ToEpochMillis)
        if (match != null && matchMs != null) {
            val hidden by remember(matchMs, viewMs, edgeMs) { derivedStateOf { matchMs !in edgeMs() until edgeMs() + viewMs * 3 / 4 } }
            if (hidden) Text(
                match, fontSize = 12.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp).widthIn(max = 220.dp).clip(RoundedCornerShape(50))
                    .background(MaterialTheme.colorScheme.onSurface)
                    .clickable(role = Role.Button) { onShowTime(matchMs - MATCH_LEAD_MS) }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            )
        }
    }
}

private const val MATCH_LEAD_MS = 10 * 60_000L

private enum class BlockSpace { Compact, Title, Artwork }

@Composable
private fun BlockText(
    block: GuideBlock,
    /** Null as well when there is no room for it. */
    mark: ProgramMark?,
    format: LiveTvFormat,
    unavailable: Boolean,
    viewportPx: Float,
    startPx: () -> Float,
    space: BlockSpace,
) {
    Row(
        modifier = Modifier
            // Keep text out from under the pinned station rail. Measure against the visible
            // remainder so long titles wrap or ellipsize before the next program.
            .layout { measurable, constraints ->
                val left = startPx().roundToInt()
                val shift = (-left).coerceIn(0, constraints.maxWidth)
                val available = minOf(constraints.maxWidth - shift, viewportPx.roundToInt() - maxOf(left, 0)).coerceAtLeast(0)
                val content = measurable.measure(constraints.copy(minWidth = 0, maxWidth = available))
                layout(constraints.maxWidth, content.height) { content.placeRelative(shift, 0) }
            }
            .fillMaxHeight()
            // The cell says all of this once, in its own description.
            .clearAndSetSemantics { },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val summary = block.single?.summary
        val backdrop = summary?.backdropUrl?.takeIf { it.isNotBlank() }
        val art = backdrop ?: block.single?.program?.imageUrl?.takeIf { it.isNotBlank() }
        // A picture that is gone gives its room back to the title.
        var failed by remember(art) { mutableStateOf(false) }
        if (space == BlockSpace.Artwork && art != null && !failed && LocalDensity.current.fontScale <= 1.2f) {
            ThumbhashImage(
                url = art,
                thumbhash = summary?.backdropThumbhash?.takeIf { backdrop != null },
                contentDescription = null,
                onError = { failed = true },
                modifier = Modifier.padding(start = 5.dp).fillMaxHeight(0.82f).aspectRatio(16f / 9f).clip(RoundedCornerShape(6.dp)),
            )
        }
        Column(
            modifier = Modifier.padding(horizontal = 8.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            MarkedTitle(mark, color = MaterialTheme.colorScheme.onSurface, size = 10) { modifier ->
                Text(
                    text = format.blockTitle(block),
                    modifier = modifier,
                    fontSize = 13.sp,
                    fontWeight = if (unavailable) FontWeight.Normal else FontWeight.SemiBold,
                    color = if (unavailable) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    maxLines = if (space == BlockSpace.Compact) 1 else 2,
                    lineHeight = 15.sp,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val cell = block.single
            if (cell != null && !unavailable) {
                val episode = cell.program?.let(format::episodeLine)
                Text(
                    text = episode ?: format.programRange(cell),
                    // A partial clock is ambiguous. Keep the full range in Details and TalkBack.
                    modifier = if (episode != null) Modifier else Modifier.layout { measurable, constraints ->
                        val range = measurable.measure(constraints.copy(maxWidth = Constraints.Infinity))
                        if (range.width <= constraints.maxWidth) {
                            layout(range.width, range.height) { range.placeRelative(0, 0) }
                        } else layout(0, 0) {}
                    },
                    fontSize = 11.sp,
                    lineHeight = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

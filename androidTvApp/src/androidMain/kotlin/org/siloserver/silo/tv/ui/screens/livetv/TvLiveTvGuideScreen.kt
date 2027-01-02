package org.siloserver.silo.tv.ui.screens.livetv

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material.icons.outlined.CalendarViewMonth
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Star
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.center
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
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
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.displayUppercase
import org.siloserver.silo.common.livetv.FollowList
import org.siloserver.silo.common.livetv.LiveFilterMenu
import org.siloserver.silo.common.livetv.LiveFilterSetting
import org.siloserver.silo.common.livetv.LiveSearch
import org.siloserver.silo.common.livetv.LiveTvChannelColors
import org.siloserver.silo.common.livetv.LiveTvChannelTile
import org.siloserver.silo.common.livetv.LiveTvFormat
import org.siloserver.silo.common.livetv.channelFilters
import org.siloserver.silo.common.livetv.rememberLiveTvFormat
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.livetv.GuideColor
import org.siloserver.silo.livetv.GuideHero
import org.siloserver.silo.livetv.GuideView
import org.siloserver.silo.livetv.TvChannelColor
import org.siloserver.silo.livetv.find
import org.siloserver.silo.livetv.guideHero
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.tv.ui.components.TvErrorScreen
import org.siloserver.silo.tv.ui.shell.TvLiveNavigation
import org.siloserver.silo.tv.ui.shell.TvRootDestination
import org.siloserver.silo.tv.ui.shell.TvTopMenuBar
import org.siloserver.silo.tv.ui.shell.TvTopMenuPanel
import org.siloserver.silo.tv.ui.theme.DarkBackground
import org.siloserver.silo.tv.ui.theme.DarkSurfaceElevated
import org.siloserver.silo.tv.ui.theme.SiloOnSurface
import org.siloserver.silo.tv.ui.theme.SiloSecondaryText
import org.siloserver.silo.tv.ui.theme.Spacing
import org.siloserver.silo.tv.ui.theme.TvSkyline
import org.siloserver.silo.tv.ui.theme.appleTvText
import org.siloserver.silo.tv.ui.theme.fromLayoutStart
import org.siloserver.silo.tv.ui.theme.tvTextGrowth
import org.siloserver.silo.viewmodel.GuideFilter
import org.siloserver.silo.viewmodel.GuideNotice
import org.siloserver.silo.viewmodel.LiveTvGuideViewModel

/**
 * The Live TV guide on a TV: every move is a D-pad move. Left and Right step
 * through a channel's programs, Up and Down change the channel at the same
 * time of day, Select watches the channel, and holding Select (or Menu)
 * opens a program's details.
 *
 * Focus always has a home: the grid keeps the channel and time it was on
 * ([TvGuideFocus]), and takes focus back there whenever a closing panel, the
 * menu or the player gives it up.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvLiveTvGuideScreen(
    viewModel: LiveTvGuideViewModel,
    onBack: () -> Unit,
    onWatchChannel: (channelId: String) -> Unit,
    onOpenInLibrary: (contentId: String) -> Unit,
    liveNavigation: TvLiveNavigation,
    liveTvAvailable: Boolean,
    onNavigate: (TvLiveNavigation.Target) -> Unit,
) {
    val state by viewModel.state.collectAsState()
    val format = rememberLiveTvFormat(state.chosenTimeZone, state.utcOffsets)
    val denied = state.notAvailable
    var collectionsOpen by remember(denied) { mutableStateOf(false) }
    // Where both views are scrolled and what the remote was on, kept while the other one is looked at.
    val onNowGridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    val onNowFocus = rememberTvOnNowFocus()
    val gridState = rememberLazyListState()
    val gridFocus = rememberTvGuideFocus()
    val gridClaim = remember { TvFocusClaim() }
    // The rows stay under the viewer when the list puts them elsewhere; another list opens where it says.
    FollowList(
        state.onNow?.move,
        goTo = { row ->
            onNowFocus.goTo(row)
            onNowGridState.requestScrollToItem(row)
        },
        moveBy = { rows ->
            onNowFocus.moveBy(rows)
            onNowGridState.requestScrollToItem(
                (onNowGridState.firstVisibleItemIndex + rows).coerceAtLeast(0), onNowGridState.firstVisibleItemScrollOffset,
            )
        },
    )
    // Guide was chosen with the guide on screen: the remote stays on it until the grid has glided to its start.
    var startsOver by remember { mutableStateOf(false) }
    FollowList(
        state.guide?.move,
        glide = { gridFocus.startGlide(gridState) },
        goTo = { row ->
            gridFocus.gliding = false
            startsOver = false
            gridFocus.row = row
            gridState.requestScrollToItem((row - 2).coerceAtLeast(0))
        },
        moveBy = { rows ->
            gridFocus.row = (gridFocus.row + rows).coerceAtLeast(0)
            gridState.requestScrollToItem(
                (gridState.firstVisibleItemIndex + rows).coerceAtLeast(0), gridState.firstVisibleItemScrollOffset,
            )
        },
    )
    val filterFocus = remember { TvFocusClaim() }
    val clearFocus = remember { TvFocusClaim() }
    val filtered = state.filter != GuideFilter.All || state.search.isNotEmpty()
    var headerFocused by remember { mutableStateOf(false) }
    var headerRequest by remember { mutableIntStateOf(0) }
    val hasLiveTab = liveTvAvailable && !denied
    val accessFocus = remember { TvGuideAccessFocus() }
    // The view on screen, in the controls above the listing: the way in from the menu, and out to it.
    val viewFocus = remember { TvFocusClaim() }
    var controlsFocused by remember { mutableStateOf(false) }
    // Back led from the listing to the controls: Down returns to the same channel, past an open search field.
    var returnsToList by remember { mutableStateOf(false) }
    var listHasFocus by remember { mutableStateOf(false) }
    val searchFocus = remember { TvFocusClaim() }
    var filtersOpen by remember(denied) { mutableStateOf(false) }
    var searching by rememberSaveable { mutableStateOf(state.search.isNotEmpty()) }
    val searchField = remember { TvFocusClaim() }
    var query by rememberSaveable { mutableStateOf(state.search) }
    // Back from the player with a search open, the viewer returns to its results and not to the field.
    val searchedBefore = remember { searching }
    var entry by remember { mutableIntStateOf(1) }
    // The remote is to go to the list that Clear opens, unless the viewer goes on meanwhile.
    var clearing by remember { mutableStateOf(false) }
    val retryFocus = remember { TvFocusClaim() }
    val failed = if (state.view == GuideView.FullGuide) state.guide == null && state.failed else state.onNow == null && state.onNowFailed
    val options = channelFilters(state.lineup)
    LaunchedEffect(query, denied) {
        if (denied) return@LaunchedEffect
        if (query.isNotEmpty()) delay(250)
        viewModel.search(query)
    }
    val focusScope = androidx.compose.runtime.key(denied) { rememberCoroutineScope() }

    fun cancelSearch() {
        searching = false
        gridFocus.searchClosed()
        query = ""
        focusScope.launch { searchFocus.claim() }
    }
    BackHandler {
        when {
            denied -> onBack()
            searching -> cancelSearch()
            headerFocused -> onBack()
            controlsFocused -> headerRequest++
            else -> {
                returnsToList = listHasFocus
                focusScope.launch { viewFocus.claim() }
            }
        }
    }
    // The outgoing Home shell still owns focus during the navigation fade.
    // Claim a station only after this destination has resumed, including when
    // cached rows were already composed during the transition.
    var resumed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(viewModel) {
        resumed = true
        viewModel.resumed()
        onPauseOrDispose {
            resumed = false
            viewModel.paused()
        }
    }

    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis() + state.clockOffsetMs) }
    LaunchedEffect(state.clockOffsetMs) {
        while (true) {
            nowMs = System.currentTimeMillis() + state.clockOffsetMs
            delay(15_000)
        }
    }

    var screenHasFocus by remember { mutableStateOf(false) }
    // A list read anew leaves the screen for a moment, and Android hands the remote's focus to the
    // menu. The list is owed it back, unless the viewer goes on from the menu first.
    val hasRows = ((if (state.view == GuideView.FullGuide) state.guide?.total else state.onNow?.total) ?: 0) > 0
    var focusOwed by remember { mutableStateOf(false) }
    fun enterGrid() {
        // No row to stand on: what narrows the guide is the way out of an empty one.
        focusScope.launch { if ((state.guide?.total ?: 0) > 0) gridClaim.claim() else if (filtered) clearFocus.claim() else filterFocus.claim() }
    }

    /** The search goes first, and the filter with the next press. The remote goes to the first channel. */
    fun clear() {
        searching = false
        query = ""
        gridFocus.forgetSearch()
        gridFocus.toNow()
        viewModel.clearSearchOrFilter()
        // The button can be gone before the channels are there.
        focusScope.launch { viewFocus.claim() }
        entry++
        clearing = true
    }

    // Now is an explicit ask: the grid returns to the current time, and so does the remote.
    var nowRequests by rememberSaveable { mutableIntStateOf(state.nowRequests) }
    LaunchedEffect(state.nowRequests) {
        if (state.nowRequests != nowRequests) gridFocus.toNow()
        nowRequests = state.nowRequests
    }

    if (denied) {
        // The filter, editor, and detail windows can disappear without a
        // dismiss callback. Cancel any pending request for their old contents.
        LaunchedEffect(Unit) {
            searching = false
            query = ""
            entry = 0
        }
        LaunchedEffect(state.selection) {
            if (state.selection != null) viewModel.clearSelection()
        }
    }
    val noticeId = state.noticeId
    val notice = if (resumed && hasLiveTab) viewModel.availableNotice(noticeId) else null
    val undo = notice as? GuideNotice.CollectionHidden
    LaunchedEffect(resumed, denied, hasLiveTab, noticeId) {
        if (!resumed) return@LaunchedEffect
        if (hasLiveTab) viewModel.refreshNoticeLineup(noticeId)
        val undoVisible = viewModel.availableNotice(noticeId) is GuideNotice.CollectionHidden
        if (accessFocus.requestHeader(denied, hasLiveTab, undoVisible)) headerRequest++
    }
    val focusBlocked = denied || !resumed || filtersOpen || (searching && entry == 0) ||
        state.selection != null || collectionsOpen || undo != null
    // The first rows arrived, or a panel closed, and nothing on the page holds
    // focus: the grid takes it, where the viewer was. A filter keeps its focus.
    LaunchedEffect(state.guide == null, hasRows, focusBlocked, state.view) {
        if (state.view == GuideView.FullGuide && state.guide != null && !focusBlocked) {
            delay(50)
            if (!screenHasFocus || focusOwed) enterGrid()
            focusOwed = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkBackground)
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown) {
                    accessFocus.onNavigation()
                    focusOwed = false
                    // Who goes on elsewhere is not fetched back. Select on Retry goes on to the list.
                    val moves = event.key != Key.DirectionCenter && event.key != Key.Enter && event.key != Key.NumPadEnter
                    if (headerFocused || (if (failed) moves else clearing)) entry = 0
                    clearing = false
                }
                false
            }
            .onFocusChanged { screenHasFocus = it.hasFocus },
    ) {
        Column(Modifier.fillMaxSize()) {
            val fullGuide = state.view == GuideView.FullGuide && !denied
            val toControls: () -> Unit = { focusScope.launch { viewFocus.claim() } }
            val toTop: () -> Unit = {
                if (searching) focusScope.launch { searchField.claim() } else toControls()
            }
            val openProfile = { onNavigate(TvLiveNavigation.Target.Panel(TvTopMenuPanel.Profile)) }
            TvTopMenuBar(
                selectedRoot = null,
                destinations = liveNavigation.roots,
                accountState = liveNavigation.account,
                onSelectRoot = { onNavigate(TvLiveNavigation.Target.Root(it)) },
                onSelectTab = { onNavigate(TvLiveNavigation.Target.Root(TvRootDestination.LibraryType(it))) },
                onSearchClick = { onNavigate(TvLiveNavigation.Target.Search) },
                onLiveTvClick = toControls.takeIf { hasLiveTab },
                isLiveTvActive = hasLiveTab,
                onProfileClick = openProfile,
                onProfileDwell = {},
                onProfileBlur = {},
                onEnterProfileMenu = openProfile,
                onEnterPanel = { onNavigate(TvLiveNavigation.Target.Panel(it)) },
                onMoveDown = toControls,
                isMenuFocused = headerFocused,
                onMenuFocusChange = { _, _ -> },
                modifier = Modifier.onFocusChanged { headerFocused = it.hasFocus },
                isFocusSuppressed = false,
                focusRequest = headerRequest,
            )
            Column(Modifier.fillMaxSize()) {
                val hero = remember(state.guide, gridFocus.row, gridFocus.place, nowMs / 60_000) {
                    guideHero(state.guide?.get(gridFocus.row), gridFocus.place.timeAt(nowMs))
                }
                if (!denied) GuideControls(
                    view = state.view,
                    viewFocus = viewFocus,
                    onView = {
                        if (it == GuideView.FullGuide) gridFocus.forgetSearch()
                        startsOver = viewModel.setView(it)
                        if (!startsOver) entry++
                    },
                    onUp = { headerRequest++ },
                    onDown = {
                        when {
                            searching && !returnsToList -> focusScope.launch { searchField.claim() }
                            !hasRows -> return@GuideControls false
                            // The grid takes the remote itself when it is at its start.
                            startsOver -> Unit
                            fullGuide -> enterGrid()
                            else -> entry++
                        }
                        true
                    },
                    modifier = Modifier.padding(horizontal = GuideMargin).onFocusChanged {
                        controlsFocused = it.hasFocus
                        if (!it.hasFocus) returnsToList = false
                    }.onPreviewKeyEvent { event ->
                        // Who goes along the controls comes down on what lies below them.
                        if (event.key == Key.DirectionLeft || event.key == Key.DirectionRight) returnsToList = false
                        false
                    },
                ) {
                    val scope = options.firstOrNull { it.filter == state.filter } ?: options.first()
                    if (filtered) GuideAction(
                        stringResource(if (state.search.isEmpty()) CommonR.string.filters_clear else CommonR.string.settings_search_clear),
                        Icons.Rounded.Close, selected = false, clearFocus.modifier, onClick = ::clear,
                    )
                    LiveFilterMenu(
                        choices = options,
                        selected = scope,
                        tv = true,
                        onChoose = { viewModel.setFilter(it.filter) },
                        onCollections = if (state.lineup.allCollections.isEmpty()) null else ({ collectionsOpen = true }),
                        onHideCollection = if (state.filter is GuideFilter.Collection) viewModel::hideSelectedCollection else null,
                        onExpandedChange = { filtersOpen = it },
                        setting = {
                            LiveFilterSetting(
                                stringResource(CommonR.string.web_tv_guide_colorBy_label), GuideColor.entries.map { stringResource(it.label) },
                                selected = state.color.ordinal,
                            ) { viewModel.setColor(GuideColor.entries[it]) }
                        },
                        trigger = { open ->
                            GuideAction(
                                scope.title, if (scope.filter == GuideFilter.Favorites) Icons.Rounded.Star else Icons.Rounded.FilterList,
                                selected = scope.filter != GuideFilter.All, filterFocus.modifier.widthIn(max = 280.dp), showChevron = true, onClick = open,
                            )
                        },
                    )
                    GuideAction(
                        stringResource(CommonR.string.nav_search), Icons.Rounded.Search, selected = searching,
                        searchFocus.modifier.focusProperties { end = FocusRequester.Cancel },
                    ) {
                        if (searching) cancelSearch() else {
                            entry = 0
                            searching = true
                            gridFocus.searchOpened()
                        }
                    }
                }
                if (searching && !denied) {
                    Box(
                        searchField.modifier.fillMaxWidth().padding(horizontal = GuideMargin).padding(top = 8.dp).onPreviewKeyEvent { event ->
                            if (event.key != Key.DirectionUp) return@onPreviewKeyEvent false
                            if (event.type == KeyEventType.KeyDown) toControls()
                            true
                        },
                    ) {
                        LiveSearch(query, {
                            query = it
                            entry = 0
                        }, true, ::cancelSearch, takeFocus = !searchedBefore) {
                            // A single-line editor consumes D-pad Down. Enter the
                            // matching station at the browsed time, even if the
                            // field was edited inside the debounce interval.
                            viewModel.search(query)
                            entry++
                        }
                    }
                }
                Spacer(Modifier.height(if (fullGuide) 8.dp else 16.dp))
                if (fullGuide) ProgramPreview(hero, format, nowMs, state.incomplete)
                // The hours go on to the edge of the screen, like the rows at its foot.
                val toEdge = fullGuide && (state.guide?.total ?: 0) > 0
                Box(
                    Modifier.fillMaxSize().then(
                        if (toEdge) Modifier.padding(start = GuideMargin) else Modifier.padding(horizontal = TvSkyline.safeAreaX),
                    ).onFocusChanged {
                        if (listHasFocus && !it.hasFocus && !hasRows) focusOwed = true
                        listHasFocus = it.hasFocus
                    },
                ) {
                    when {
                        denied -> GuideMessage(
                            stringResource(CommonR.string.tv_unavailable_title),
                            stringResource(CommonR.string.tv_unavailable_body),
                        )
                        else -> {
                            LaunchedEffect(entry, state.view, state.guide == null, focusBlocked) {
                                if (entry > 0 && fullGuide && state.guide != null && !focusBlocked) {
                                    entry = 0
                                    enterGrid()
                                }
                            }
                            val guide = state.guide
                            val onNow = state.onNow
                            // The remote still goes to the list when a retry brings it.
                            LaunchedEffect(failed, focusBlocked) { if (entry > 0 && failed && !focusBlocked) retryFocus.claim() }
                            when {
                                state.view == GuideView.OnNow && onNow == null && state.onNowFailed -> TvErrorScreen(
                                    message = stringResource(CommonR.string.tv_onNow_loadFailed),
                                    onRetry = viewModel::reload,
                                    modifier = retryFocus.modifier,
                                )
                                state.view == GuideView.OnNow && onNow == null -> {
                                    GuideLoading(stringResource(CommonR.string.tv_onNow_loading))
                                }
                                state.view == GuideView.OnNow && onNow != null && onNow.total == 0 -> {
                                    EmptyGuideMessage(state.filter, state.search, state.onNowPartial)
                                    // No card to stand on: what narrows the list is the way out.
                                    LaunchedEffect(onNow, state.onNowLoading, focusBlocked, entry) {
                                        if (!focusBlocked && (!screenHasFocus || focusOwed || entry > 0) && !state.onNowLoading) {
                                            entry = 0
                                            if (filtered) clearFocus.claim() else filterFocus.claim()
                                            focusOwed = false
                                        }
                                    }
                                }
                                state.view == GuideView.OnNow && onNow != null -> TvOnNowGrid(
                                    cards = onNow,
                                    nowMs = nowMs,
                                    format = format,
                                    gridState = onNowGridState,
                                    focused = onNowFocus,
                                    focusWanted = { (!screenHasFocus || focusOwed || entry > 0) && !focusBlocked },
                                    onFocused = {
                                        focusOwed = false
                                        if (resumed) entry = 0
                                    },
                                    focusEpoch = focusBlocked to entry,
                                    onLook = viewModel::lookAtCards,
                                    onUpFromTop = toTop,
                                    onWatch = { entry -> onWatchChannel(entry.channel.id) },
                                    onDetails = viewModel::selectOnNow,
                                )
                                guide == null && state.failed -> TvErrorScreen(
                                    message = stringResource(CommonR.string.tv_guide_loadFailed),
                                    onRetry = viewModel::reload,
                                    modifier = retryFocus.modifier,
                                )
                                guide == null -> {
                                    GuideLoading(stringResource(CommonR.string.tv_guide_loading))
                                }
                                guide.total == 0 -> EmptyGuideMessage(state.filter, state.search, state.partial)
                                else -> TvGuideGrid(
                                    guide = guide,
                                    focus = gridFocus,
                                    listState = gridState,
                                    claim = gridClaim,
                                    waiting = startsOver && !gridFocus.gliding,
                                    nowMs = nowMs,
                                    format = format,
                                    onLook = viewModel::lookAtGrid,
                                    onUpFromTop = toTop,
                                    onStartedOver = {
                                        // Whoever went on from the switch meanwhile stays where they are.
                                        if (startsOver && viewFocus.focused) enterGrid()
                                        startsOver = false
                                    },
                                    onWatch = { channel -> onWatchChannel(channel.id) },
                                    onDetails = viewModel::select,
                                    color = state.color,
                                    overrun = GuideMargin,
                                )
                            }
                        }
                    }
                }
            }
        }
        if (undo != null) androidx.compose.runtime.key(noticeId) {
            TvHiddenCollectionNotice(
                name = undo.collection.name,
                onUndo = { viewModel.finishNotice(noticeId, undo = true) },
                onDismiss = { viewModel.finishNotice(noticeId) },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 36.dp),
            )
        }
        val failure = when (notice) {
            GuideNotice.FavoriteFailed -> CommonR.string.tv_favorite_saveFailed
            GuideNotice.CollectionFailed -> CommonR.string.tv_collections_saveFailed
            else -> null
        }
        if (failure != null) {
            LaunchedEffect(noticeId) {
                delay(4_000)
                viewModel.finishNotice(noticeId)
            }
            Text(
                text = stringResource(failure),
                color = SiloOnSurface,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 36.dp)
                    .background(DarkSurfaceElevated, RoundedCornerShape(10.dp))
                    .padding(horizontal = 18.dp, vertical = 10.dp),
            )
        }
    }

    if (!denied) state.selection?.let { selection ->
        val next = when {
            selection.cell.noListing -> null
            state.view == GuideView.OnNow -> state.onNow?.find(selection.channel.id)?.next?.let { format.upNext(it) }
            else -> state.guide?.find(selection.channel.id)?.cells
                ?.firstOrNull { it.startMs >= selection.cell.endMs && it.program != null }
                ?.let { format.time(it.startMs) + " · " + it.program?.title.orEmpty() }
        }
        TvProgramDetailPanel(
            selection = selection,
            next = next,
            format = format,
            nowMs = nowMs,
            onDismiss = viewModel::clearSelection,
            onWatch = {
                viewModel.clearSelection()
                onWatchChannel(selection.channel.id)
            },
            onToggleFavorite = { viewModel.toggleFavorite(selection.channel) },
            onOpenInLibrary = { contentId ->
                viewModel.clearSelection()
                onOpenInLibrary(contentId)
            },
        )
    }
    if (collectionsOpen) {
        TvCollectionsPanel(
            lineup = state.lineup,
            onSetHidden = { collection, hidden -> viewModel.setCollectionHidden(collection, hidden) },
            onDismiss = { collectionsOpen = false },
        )
    }
}

/**
 * Guide or On Now, then the filter and the search, as on Apple TV. [onDown] says whether it had somewhere to
 * go: with an empty list, focus looks for what is below by itself.
 */
@Composable
private fun GuideControls(
    view: GuideView,
    viewFocus: TvFocusClaim,
    onView: (GuideView) -> Unit,
    onUp: () -> Unit,
    onDown: () -> Boolean,
    modifier: Modifier,
    filters: @Composable RowScope.() -> Unit,
) {
    val label = stringResource(CommonR.string.tv_view_label)
    Row(
        modifier.fillMaxWidth().padding(top = 8.dp).onPreviewKeyEvent { event ->
            when (event.key) {
                Key.DirectionUp -> {
                    if (event.type == KeyEventType.KeyDown) onUp()
                    true
                }
                Key.DirectionDown -> event.type == KeyEventType.KeyDown && onDown()
                else -> false
            }
        }.focusGroup(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Row(
            Modifier.semantics { contentDescription = label }.background(Color.White.copy(alpha = .08f), CircleShape),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            val views = listOf(
                Triple(GuideView.FullGuide, CommonR.string.tv_guide_guide, Icons.Outlined.CalendarViewMonth),
                Triple(GuideView.OnNow, CommonR.string.tv_view_onNow, Icons.Outlined.GridView),
            )
            views.forEachIndexed { index, (choice, name, icon) ->
                GuideAction(
                    stringResource(name), icon, selected = choice == view,
                    (if (choice == view) viewFocus.modifier else Modifier)
                        .focusProperties { if (index == 0) start = FocusRequester.Cancel },
                ) { onView(choice) }
            }
        }
        filters()
    }
}

private val GuideColor.label: Int
    get() = when (this) {
        GuideColor.Type -> CommonR.string.web_tv_guide_colorBy_type
        GuideColor.Channel -> CommonR.string.web_tv_guide_colorBy_channel
        GuideColor.None -> CommonR.string.web_tv_guide_colorBy_none
    }

/** One of the controls above the guide. */
@Composable
private fun GuideAction(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    modifier: Modifier = Modifier,
    showChevron: Boolean = false,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val growth by animateFloatAsState(if (focused) 1.05f else 1f, spring(), label = "focus")
    val tint = if (focused) Color.Black else Color.White.copy(alpha = if (selected) 1f else .75f)
    Row(
        modifier.onFocusChanged { focused = it.isFocused }
            .graphicsLayer {
                scaleX = growth
                scaleY = growth
            }
            .background(if (focused) Color.White else Color.White.copy(alpha = if (selected) .22f else .08f), CircleShape)
            // Focus already turns it white, which a highlight would gray.
            .clickable(null, indication = null, role = Role.Button, onClick = onClick)
            .semantics { this.selected = selected }
            .heightIn(min = 28.dp).padding(horizontal = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint)
        Text(
            label, Modifier.weight(1f, fill = false), tint, fontSize = appleTvText(26), fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis, style = GuideText.fromLayoutStart(),
        )
        if (showChevron) Icon(Icons.Rounded.ExpandMore, null, Modifier.size(16.dp), tint)
    }
}

/** The sides of the guide and what stands above it. They line up with Apple TV's. */
private val GuideMargin = Spacing.safeArea
private val PreviewHeight = 98.dp

@Composable
private fun ProgramPreview(hero: GuideHero?, format: LiveTvFormat, nowMs: Long, incomplete: Boolean) {
    // Keep the ruler stationary as the remote moves between gaps and programs.
    val scale = tvTextGrowth().coerceAtMost(1.7f)
    Row(
        Modifier.padding(horizontal = GuideMargin).padding(bottom = 6.dp).fillMaxWidth().height(PreviewHeight * scale),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
        verticalAlignment = Alignment.Top,
    ) {
        if (hero == null) return@Row
        val cell = hero.cell
        val program = cell.program
        val summary = cell.summary
        val named = program != null || cell.shortPrograms > 0
        val kind = program?.programKind
        val kindName = kind?.let { stringResource(it.label) }
        // The type has a label of its own beside them, and is not said twice.
        val facts = if (program == null) "" else
            (listOfNotNull(format.episodeLine(program)) + format.summaryFacts(summary, program))
                .filterNot { it.equals(kindName, ignoreCase = true) || it.equals(kind?.wire, ignoreCase = true) }.joinToString(" · ")
        val next = hero.next
        // Hours that could not be read are drawn as empty time, so the preview says that some were not.
        val detail = if (incomplete) stringResource(CommonR.string.tv_guide_incomplete) else
            summary?.overview?.takeIf(String::isNotBlank) ?: program?.description?.takeIf(String::isNotBlank)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                if (named && nowMs in cell.startMs until cell.endMs) PreviewText(
                    stringResource(CommonR.string.tv_guide_onNow).displayUppercase(), 20,
                    Modifier.background(GuideRed, CircleShape).padding(horizontal = 6.dp, vertical = 1.5.dp), weight = FontWeight.Bold,
                )
                LiveTvChannelTile(hero.channel, 20.dp, guide = true)
                PreviewText(
                    LiveTvFormat.channelName(hero.channel), 24, Modifier.weight(1f, fill = false), alpha = .8f, weight = FontWeight.SemiBold,
                )
                if (hero.channel.cannotPlay) PreviewText(
                    stringResource(CommonR.string.tv_live_unplayable), 23,
                    Modifier.background(Color.White.copy(alpha = .22f), CircleShape).padding(horizontal = 6.dp, vertical = 1.dp),
                    weight = FontWeight.SemiBold,
                )
                if (named) {
                    val range = format.programBounds(cell).let { (start, end) -> format.zonedTimeRange(start, end) }
                    val day = format.day(cell.startMs).takeUnless { format.sameDay(cell.startMs, nowMs) }
                    PreviewText(listOfNotNull(day, range).joinToString(" · "), 24, alpha = .8f)
                } else if (format.showsZoneLine) {
                    PreviewText(stringResource(CommonR.string.tv_guide_zoneNamed, format.zoneName()), 24, alpha = .6f)
                }
            }
            val titleColor = Color.White.copy(alpha = if (cell.noListing) .6f else 1f)
            Marked(program?.mark(onAir = nowMs in cell.startMs until cell.endMs), titleColor) { modifier ->
                Text(format.cellTitle(cell), modifier, color = titleColor, fontSize = appleTvText(44), lineHeight = appleTvText(52),
                    fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, style = GuideText.fromLayoutStart())
            }
            if (kind != null || facts.isNotEmpty()) Row(
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                if (kind != null) TvKindLabel(kind, GuideText.copy(Color.White.copy(alpha = .75f), appleTvText(24)))
                if (facts.isNotEmpty()) PreviewText(facts, 24, alpha = .75f)
            }
            // Found by a program that comes on later: say which and when.
            val match = format.upcomingMatch(hero.channel, nowMs)
            if (detail != null) PreviewText(detail, 23, alpha = .7f, maxLines = if (next == null && match == null) 2 else 1)
            if (match != null) PreviewText(match, 22, weight = FontWeight.Bold)
            else if (next != null) PreviewText(
                listOf(stringResource(CommonR.string.tv_onNow_upNext), format.time(next.startMs), next.program?.title.orEmpty()).joinToString(" · "),
                22, alpha = .7f,
            )
        }
        PreviewPicture(
            hero.channel, summary?.backdropUrl?.takeIf(String::isNotBlank) ?: program?.imageUrl?.takeIf(String::isNotBlank),
            summary?.backdropThumbhash,
        )
    }
}

@Composable
private fun PreviewText(
    text: String, points: Int, modifier: Modifier = Modifier, alpha: Float = 1f, weight: FontWeight = FontWeight.Normal, maxLines: Int = 1,
) = Text(
    text, modifier, color = Color.White.copy(alpha = alpha), fontSize = appleTvText(points), lineHeight = appleTvText(points * 6 / 5), fontWeight = weight,
    maxLines = maxLines, overflow = TextOverflow.Ellipsis, style = GuideText.fromLayoutStart(),
)

/** The program's picture, or its channel's mark on the channel's color while there is none. */
@Composable
private fun PreviewPicture(channel: TvChannel, url: String?, thumbhash: String?) {
    // A held arrow loads no picture on its way.
    var rested by remember { mutableStateOf(url) }
    LaunchedEffect(url) {
        delay(180)
        rested = url
    }
    val color = TvChannelColor.of(channel.color) ?: TvChannelColor.Slate
    Box(
        Modifier.height(PreviewHeight).aspectRatio(16f / 9f).clip(RoundedCornerShape(11.dp)).drawWithCache {
            val fill = LiveTvChannelColors.tile(color)
            val back = Brush.linearGradient(listOf(fill.copy(alpha = .72f), fill.copy(alpha = .12f)))
            val signal = LiveTvChannelColors.accent(color).copy(alpha = .12f)
            // The shadow of the tile.
            val radius = 48.dp.toPx()
            val under = size.center + Offset(0f, 7.5.dp.toPx())
            val shadow = Brush.radialGradient(
                0f to Color.Black.copy(alpha = .3f), .4f to Color.Black.copy(alpha = .22f), 1f to Color.Transparent, center = under, radius = radius,
            )
            onDrawBehind {
                drawRect(back)
                drawSignal(signal)
                drawCircle(shadow, radius, under)
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        LiveTvChannelTile(channel, 45.dp, guide = true)
        if (url != null && rested == url) ThumbhashImage(
            url = url, thumbhash = thumbhash, contentDescription = null, modifier = Modifier.fillMaxSize(),
            // Without a blurred preview the mark stays while the picture is on its way, and when it can't be loaded.
            transparent = true,
        )
    }
}

/** Three waves that go out to the right, much larger than the picture: Apple TV's sign of a broadcast. */
private fun DrawScope.drawSignal(color: Color) {
    val height = size.height
    val from = Offset(height * .58f, height / 2)
    listOf(.493f to 41f, .866f to 60f, 1.236f to 60f).forEach { (part, angle) ->
        val radius = height * part
        drawArc(
            color, -angle, angle * 2, useCenter = false, topLeft = from - Offset(radius, radius), size = Size(radius * 2, radius * 2),
            style = Stroke(height * .168f, cap = StrokeCap.Round),
        )
    }
}

/** Says what is on its way, under the same spinner the other screens use. */
@Composable
private fun GuideLoading(text: String) {
    Column(
        Modifier.fillMaxSize().semantics(mergeDescendants = true) { },
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator(modifier = Modifier.size(38.dp), strokeWidth = 3.dp)
        Text(text, style = MaterialTheme.typography.bodyLarge, color = SiloSecondaryText)
    }
}

@Composable
private fun EmptyGuideMessage(
    filter: GuideFilter,
    search: String,
    /** The search goes on: the server is still reading what is coming up. */
    checking: Boolean,
) {
    if (search.isNotBlank() || filter is GuideFilter.Group) {
        GuideMessage(stringResource(if (checking) CommonR.string.tv_search_checkingPrograms else CommonR.string.search_empty), "")
        return
    }
    val (title, body) = when (filter) {
        GuideFilter.All -> CommonR.string.tv_guide_empty_title to CommonR.string.tv_guide_empty_body
        GuideFilter.Favorites -> CommonR.string.tv_guide_emptyFavorites_title to CommonR.string.tv_guide_emptyFavorites_hint
        is GuideFilter.Collection -> CommonR.string.tv_guide_emptyCollection_title to CommonR.string.tv_guide_emptyCollection_body
    }
    GuideMessage(stringResource(title), stringResource(body))
}

@Composable
private fun GuideMessage(title: String, body: String) {
    Column(
        modifier = Modifier.fillMaxSize().padding(48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(title, style = MaterialTheme.typography.headlineSmall, color = SiloOnSurface, modifier = Modifier.semantics { heading() })
        Spacer(Modifier.height(8.dp))
        if (body.isNotEmpty()) Text(body, style = MaterialTheme.typography.bodyLarge, color = SiloSecondaryText)
    }
}

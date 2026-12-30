package org.siloserver.silo.tv.ui.screens.livetv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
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
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.siloserver.silo.common.R
import org.siloserver.silo.common.livetv.FollowList
import org.siloserver.silo.common.livetv.LiveListChoice
import org.siloserver.silo.common.livetv.LiveListOpener
import org.siloserver.silo.common.livetv.LiveSearch
import org.siloserver.silo.common.livetv.LiveTvList
import org.siloserver.silo.common.livetv.LiveTvListMetrics
import org.siloserver.silo.common.livetv.LiveViewer
import org.siloserver.silo.common.livetv.rowsOnScreen
import org.siloserver.silo.livetv.GUIDE_WINDOW_MS
import org.siloserver.silo.livetv.GuideCell
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.livetv.OnNowEntry
import org.siloserver.silo.livetv.PlayerRows
import org.siloserver.silo.livetv.guideNowViewStart
import org.siloserver.silo.livetv.indexOf
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.viewmodel.GuideFilter
import org.siloserver.silo.viewmodel.LiveTvGuideViewModel
import org.siloserver.silo.viewmodel.asListFilter
import org.siloserver.silo.viewmodel.searchWords

/** What the channel column shows. */
internal sealed interface TvListPane {
    data object Channels : TvListPane
    data object Groups : TvListPane
    data object Collections : TvListPane

    /** The next programs of one channel: the small guide. */
    data class Schedule(val entry: OnNowEntry) : TvListPane
}

/** One entry of the side menu. */
internal sealed interface TvListMenuEntry {
    data object Search : TvListMenuEntry
    data object Recent : TvListMenuEntry
    data class Listed(val filter: GuideFilter) : TvListMenuEntry
    data object EveryCollection : TvListMenuEntry
    data object EveryGroup : TvListMenuEntry
    data object HideTips : TvListMenuEntry
}

/** A section with more names than this holds one entry that lists them, after the one in use. */
internal const val MOST_NAMES = 10

internal fun tvListNames(all: List<GuideFilter>, inUse: GuideFilter, more: TvListMenuEntry): List<TvListMenuEntry> =
    if (all.size <= MOST_NAMES) all.map { TvListMenuEntry.Listed(it) }
    else all.filter { it == inUse }.map { TvListMenuEntry.Listed(it) } + more

/** What the server says about the channel the viewer rests on, beyond its row. */
internal data class TvChannelAbout(val description: String?, val following: List<GuideCell>)

/** What is selected. Only the text under the picture and the schedule read it, so a move leaves the list alone. */
@Stable
internal class TvListRest {
    var entry by mutableStateOf<OnNowEntry?>(null)

    /** A later program picked in the schedule. */
    var cell by mutableStateOf<GuideCell?>(null)

    /** By channel and what is on, so it is read again when the next program starts. */
    private val about = mutableStateMapOf<Pair<String, String?>, TvChannelAbout>()

    /** What later programs are about, by program: lists leave it out. */
    val programs = mutableStateMapOf<String, String>()

    fun aboutOf(entry: OnNowEntry): TvChannelAbout? = about[key(entry)]

    fun note(entry: OnNowEntry, found: TvChannelAbout) {
        about[key(entry)] = found
    }

    private fun key(entry: OnNowEntry) = entry.channel.id to entry.now?.program?.id
}

/**
 * The TV player's channel list: a side menu, the channels, and the next
 * programs of one of them in the same column. Apple TV's
 * `LiveTVChannelBrowser`. It stands on the physical left in every language.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun BoxScope.TvChannelList(
    host: LiveTvList,
    viewer: LiveViewer,
    store: LiveTvStore,
    guide: LiveTvGuideViewModel,
    rows: PlayerRows,
    tip: TvListTip,
) {
    val guideState by guide.state.collectAsState()
    val lineup = guideState.lineup
    val kept = remember { viewer.listChoice }
    val start = remember { viewer.listStart ?: host.station.id }
    var filter by remember { mutableStateOf(kept?.filter ?: guideState.filter) }
    var showsRecent by remember { mutableStateOf(kept?.recent == true) }
    var searching by remember { mutableStateOf(kept?.search != null) }
    var query by remember { mutableStateOf(kept?.search.orEmpty()) }
    // The viewer chose what is listed, so an answer without the channel stands.
    var chosen by remember { mutableStateOf(kept != null) }
    var recent by remember { mutableStateOf<List<OnNowEntry>?>(null) }
    var pane by remember { mutableStateOf<TvListPane>(TvListPane.Channels) }
    var menuOpen by remember { mutableStateOf(false) }
    var fieldHasFocus by remember { mutableStateOf(false) }
    var names by remember { mutableStateOf("") }
    val rest = remember { TvListRest() }
    var showsTip by remember { mutableStateOf(viewer.listOpener == LiveListOpener.Button && tip.isNeeded) }
    LaunchedEffect(Unit) { if (viewer.listOpener == LiveListOpener.Hold) tip.noteHold() }

    val directory = remember(viewer, store) { viewer.directory(store) }
    val listed by directory.state.collectAsState()
    val window = listed.window.takeUnless { showsRecent }
    val words = searchWords(query).takeIf { searching }.orEmpty()
    SideEffect {
        if (chosen) viewer.listChoice = LiveListChoice(filter, query.takeIf { words.isNotEmpty() }, showsRecent)
    }
    // The server keeps the other lists up to date. This one is read again when a program in it ends.
    LaunchedEffect(rows, showsRecent) {
        while (true) {
            val read = rows.allRecent() ?: recent.orEmpty()
            recent = read
            if (!showsRecent) break
            val now = store.serverNow()
            val change = read.mapNotNull { it.changesAtMs }.filter { it > now }.minOrNull() ?: Long.MAX_VALUE
            delay((change - now).coerceIn(1_000, RECENT_FRESH_MS))
        }
    }

    // Opens on the channel playing. A search starts at its best match.
    var opened by remember { mutableStateOf(false) }
    LaunchedEffect(directory, filter, words, showsRecent) {
        if (showsRecent) return@LaunchedEffect
        if (words.isNotEmpty()) delay(SEARCH_REST_MS)
        directory.open(filter.asListFilter(words), start.takeIf { words.isEmpty() })
        opened = true
    }
    LifecycleStartEffect(directory, opened, showsRecent) {
        directory.setActive(opened && !showsRecent)
        onStopOrDispose { directory.setActive(false) }
    }
    // A filter left from the guide gives way when it doesn't hold the channel.
    LaunchedEffect(window?.move?.opened) {
        val answer = directory.state.value.window ?: return@LaunchedEffect
        if (chosen || !opened) return@LaunchedEffect
        if (filter == GuideFilter.All || answer.indexOf(start) >= 0) chosen = true else filter = GuideFilter.All
    }

    val list = rememberLazyListState()
    val count = if (showsRecent) recent?.size else window?.total
    fun entryAt(index: Int): OnNowEntry? = if (showsRecent) recent?.getOrNull(index) else window?.get(index)
    var focusedRow by remember { mutableStateOf<Int?>(null) }
    // The row focus is on its way to, and the one it was on last.
    var target by remember { mutableStateOf<Int?>(null) }
    var lastRow by remember { mutableStateOf<Int?>(null) }
    val rowFocus = remember { FocusRequester() }
    val otherFocus = remember { FocusRequester() }
    var otherHasFocus by remember { mutableStateOf(false) }
    if (!showsRecent) FollowList(window?.move, { list.requestScrollToItem(it) }) { by ->
        list.requestScrollToItem((list.firstVisibleItemIndex + by).coerceAtLeast(0), list.firstVisibleItemScrollOffset)
        focusedRow?.let { target = it + by }
        lastRow = lastRow?.plus(by)
    }
    LaunchedEffect(list, directory, showsRecent) {
        if (showsRecent) return@LaunchedEffect
        snapshotFlow { list.rowsOnScreen?.let { it to focusedRow } }.filterNotNull().collect { (on, focused) ->
            directory.look(on.first, on.last, focused?.takeIf { it in on } ?: on.first)
        }
    }
    // A newly opened list shows its channel, or its top. A refresh never moves focus.
    LaunchedEffect(count == null, showsRecent, window?.move?.opened) {
        if (count == null || (!showsRecent && !opened)) return@LaunchedEffect
        val at = if (showsRecent) recent?.indexOfFirst { it.channel.id == start } ?: -1 else window?.indexOf(start) ?: -1
        val row = at.coerceAtLeast(0)
        if (count > 0 && list.rowsOnScreen?.contains(row) != true) list.scrollToItem(row)
        lastRow = row
        if (!menuOpen && !(searching && fieldHasFocus) && pane == TvListPane.Channels) target = row
    }
    // What had focus can go: the message when an empty list fills, a row when the list shrinks.
    // Focus that the viewer has moved to the menu or the search stays there.
    val before = remember { arrayOf<Int?>(null) }
    LaunchedEffect(count) {
        val was = before[0]
        before[0] = count
        if (was == null || count == null || pane != TvListPane.Channels || menuOpen || fieldHasFocus) return@LaunchedEffect
        val row = lastRow ?: 0
        if ((was == 0) != (count == 0) || row >= count) target = row
    }
    LaunchedEffect(listed.failed) {
        if (count == null && listed.failed && pane == TvListPane.Channels && !menuOpen && !fieldHasFocus) target = 0
    }
    fun enterColumn() {
        target = lastRow ?: 0
    }
    LaunchedEffect(target, pane, menuOpen, count) {
        if (menuOpen) return@LaunchedEffect
        val row = target ?: return@LaunchedEffect
        val rowsShown = pane == TvListPane.Channels && (count ?: 0) > 0
        if (rowsShown) {
            val at = row.coerceIn(0, count!! - 1)
            if (list.rowsOnScreen?.contains(at) != true) list.scrollToItem(at)
            snapshotFlow { list.rowsOnScreen?.contains(at) == true }.first { it }
            requestFocusUntilObserved(
                maxAttempts = TvContentInitialFocusMaxAttempts, awaitAttempt = { withFrameNanos { } },
                requestFocus = rowFocus::requestFocus, isFocused = { focusedRow == at },
            )
        } else {
            // The names, the schedule, or what stands in for a list.
            requestFocusUntilObserved(
                maxAttempts = TvContentInitialFocusMaxAttempts, awaitAttempt = { withFrameNanos { } },
                requestFocus = otherFocus::requestFocus, isFocused = { otherHasFocus },
            )
        }
        target = null
    }

    fun show(next: TvListPane) {
        pane = next
        enterColumn()
    }
    fun closeMenu() {
        menuOpen = false
        enterColumn()
    }
    fun choose(next: GuideFilter?) {
        chosen = true
        searching = false
        query = ""
        showsRecent = next == null
        if (next != null) {
            filter = next
            // The guide shares it, and keeps it after the player.
            guide.setFilter(next)
        }
        lastRow = null
        pane = TvListPane.Channels
        menuOpen = false
        rest.entry = null
        target = 0
    }
    fun openSchedule() {
        val entry = focusedRow?.let(::entryAt)?.takeIf { it.next != null } ?: return
        lastRow = focusedRow
        show(TvListPane.Schedule(entry))
    }
    fun open(entry: TvListMenuEntry) {
        when (entry) {
            TvListMenuEntry.Search -> {
                chosen = true
                filter = GuideFilter.All
                showsRecent = false
                searching = true
                pane = TvListPane.Channels
                menuOpen = false
            }
            TvListMenuEntry.Recent -> choose(null)
            is TvListMenuEntry.Listed -> choose(entry.filter)
            TvListMenuEntry.EveryGroup -> {
                names = ""
                menuOpen = false
                show(TvListPane.Groups)
            }
            TvListMenuEntry.EveryCollection -> {
                names = ""
                menuOpen = false
                show(TvListPane.Collections)
            }
            TvListMenuEntry.HideTips -> {
                tip.hide()
                showsTip = false
                closeMenu()
            }
        }
    }
    val current = when {
        searching -> TvListMenuEntry.Search
        showsRecent -> TvListMenuEntry.Recent
        else -> TvListMenuEntry.Listed(filter)
    }
    BackHandler(menuOpen || pane != TvListPane.Channels) {
        if (menuOpen) closeMenu() else show(TvListPane.Channels)
    }

    // A row can load, or its program end, while the viewer rests on it.
    SideEffect {
        val fresh = focusedRow?.let(::entryAt)
        if (fresh != null && fresh != rest.entry) rest.entry = fresh
    }

    // Read once the viewer rests: steps through the list are about a third of a second apart.
    LaunchedEffect(rest) {
        snapshotFlow { rest.entry?.let { it.channel.id to it.now?.program?.id } }.filterNotNull().collectLatest { (id) ->
            if (rest.entry?.let(rest::aboutOf) != null) return@collectLatest
            delay(REST_MS)
            val entry = rest.entry ?: return@collectLatest
            val from = store.serverNow()
            val begin = guideNowViewStart(from)
            val row = (store.channelRow(id, begin, begin + GUIDE_WINDOW_MS) as? ApiResult.Success)?.data?.page?.items?.firstOrNull()
            val known = entry.now?.let { it.summary?.overview?.takeIf(String::isNotBlank) ?: it.program.description }
            val description = known ?: entry.now?.let { (store.program(it.program.id) as? ApiResult.Success)?.data?.description }
            rest.note(
                entry,
                TvChannelAbout(
                    description, row?.cells.orEmpty().filter { it.startMs > from && it.program != null && !it.noListing }.take(SCHEDULE_LENGTH),
                ),
            )
        }
    }

    LaunchedEffect(rest) {
        snapshotFlow { rest.cell?.program }.filterNotNull().collectLatest { program ->
            if (program.id in rest.programs || !program.description.isNullOrBlank()) return@collectLatest
            delay(REST_MS)
            (store.program(program.id) as? ApiResult.Success)?.data?.description?.let { rest.programs[program.id] = it }
        }
    }

    val direction = LocalLayoutDirection.current
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        TvListDetails(host, rest, showsTip, direction)
        Box(
            Modifier
                .align(AbsoluteAlignment.CenterLeft)
                .width(LiveTvListMetrics.Width)
                .fillMaxHeight()
                // On the group itself, or each row would refuse to hand over to the menu.
                .focusProperties { exit = { FocusRequester.Cancel } }
                .focusGroup()
                .onPreviewKeyEvent { event ->
                    val left = event.key == Key.DirectionLeft
                    if (!left && event.key != Key.DirectionRight) return@onPreviewKeyEvent false
                    // A cursor in a text moves first.
                    if (fieldHasFocus && !menuOpen && (query.isNotEmpty() || names.isNotEmpty())) return@onPreviewKeyEvent false
                    if (event.type != KeyEventType.KeyDown || event.nativeKeyEvent.repeatCount != 0) return@onPreviewKeyEvent true
                    when {
                        menuOpen -> if (!left) closeMenu()
                        !left -> if (pane == TvListPane.Channels) openSchedule()
                        pane != TvListPane.Channels -> show(TvListPane.Channels)
                        else -> {
                            lastRow = focusedRow ?: lastRow
                            target = null
                            menuOpen = true
                        }
                    }
                    true
                },
        ) {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                Box(
                    Modifier
                        .absoluteOffset(x = LiveTvListMetrics.Rail)
                        .width(LiveTvListMetrics.Column)
                        .fillMaxHeight()
                        .background(ColumnFill)
                        // Drawn over it, so nothing in the column is drawn again.
                        .drawWithContent {
                            drawContent()
                            if (menuOpen) drawRect(Color.Black.copy(alpha = 0.65f))
                        }
                        .focusProperties { canFocus = !menuOpen },
                ) {
                    val other = Modifier.focusRequester(otherFocus).onFocusChanged { otherHasFocus = it.isFocused }
                    when (val shown = pane) {
                        TvListPane.Channels -> Column(Modifier.fillMaxSize()) {
                            if (searching) {
                                TvListField(query, { query = it }, takeFocus = kept?.search == null, {
                                    fieldHasFocus = it
                                    // No channel is selected while typing.
                                    if (it) rest.entry = null
                                }) { target = 0 }
                            } else {
                                TvListHeading(scopeName(filter, showsRecent, lineup.collections), count)
                            }
                            when {
                                count == null && listed.failed && !showsRecent -> TvListMessage(
                                    stringResource(R.string.tv_onNow_loadFailed), stringResource(R.string.common_retry), other, directory::retry,
                                )
                                count == null -> TvListMessage(stringResource(R.string.tv_onNow_loading), null, other) {}
                                count == 0 -> TvListMessage(
                                    when {
                                        words.isNotEmpty() && listed.partial -> stringResource(R.string.tv_search_checkingPrograms)
                                        words.isNotEmpty() || showsRecent -> stringResource(R.string.search_empty)
                                        filter == GuideFilter.Favorites -> stringResource(R.string.tv_guide_emptyFavorites_title)
                                        filter is GuideFilter.Collection -> stringResource(R.string.tv_guide_emptyCollection_title)
                                        else -> stringResource(R.string.tv_guide_empty_title)
                                    },
                                    stringResource(R.string.tv_player_allChannels), other,
                                ) { choose(GuideFilter.All) }
                                else -> LazyColumn(
                                    state = list,
                                    contentPadding = PaddingValues(start = 10.dp, end = 10.dp, bottom = 22.dp),
                                    modifier = Modifier.fillMaxSize(),
                                ) {
                                    // Rows are named by their place, so focus stays while a channel is read.
                                    items(count) { index ->
                                        val entry = entryAt(index)
                                        TvListChannelRow(
                                            entry = entry,
                                            watching = entry?.channel?.id == host.station.id,
                                            nowMs = host.now,
                                            format = host.format,
                                            modifier = Modifier
                                                .then(if (index == target?.coerceIn(0, count - 1)) Modifier.focusRequester(rowFocus) else Modifier)
                                                .onFocusChanged {
                                                    if (it.isFocused) {
                                                        focusedRow = index
                                                        lastRow = index
                                                        rest.cell = null
                                                        rest.entry = entry
                                                    } else if (focusedRow == index) focusedRow = null
                                                },
                                        ) {
                                            when (entry?.channel?.id) {
                                                null -> Unit
                                                host.station.id -> host.onClose()
                                                else -> host.onPick(entry.channel)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        TvListPane.Groups -> TvListNames(
                            title = stringResource(R.string.tv_player_allGroups),
                            names = lineup.groups.map { TvListName(GuideFilter.Group(it.name), it.name, it.channelCount) },
                            inUse = filter, query = names, onQuery = { names = it }, onField = { fieldHasFocus = it },
                            first = other, onDown = { target = 0 }, onChoose = ::choose,
                        )
                        TvListPane.Collections -> TvListNames(
                            title = stringResource(R.string.tv_player_allCollections),
                            names = lineup.collections.map { TvListName(GuideFilter.Collection(it.id), it.name, it.channelCount) },
                            inUse = filter, query = names, onQuery = { names = it }, onField = { fieldHasFocus = it },
                            first = other, onDown = { target = 0 }, onChoose = ::choose,
                        )
                        is TvListPane.Schedule -> TvListSchedule(
                            entry = shown.entry, rest = rest, host = host, first = other,
                            onWatch = { if (shown.entry.channel.id == host.station.id) host.onClose() else host.onPick(shown.entry.channel) },
                        )
                    }
                }
                TvListMenu(
                    open = menuOpen,
                    current = current,
                    hasRecent = !recent.isNullOrEmpty(),
                    collections = tvListNames(lineup.collections.map { GuideFilter.Collection(it.id) }, filter, TvListMenuEntry.EveryCollection),
                    groups = tvListNames(lineup.groups.map { GuideFilter.Group(it.name) }, filter, TvListMenuEntry.EveryGroup),
                    lineup = lineup,
                    offersHideTips = showsTip,
                    onWiden = { menuOpen = true },
                    onChoose = ::open,
                    modifier = Modifier.align(AbsoluteAlignment.CenterLeft),
                )
            }
        }
    }
}

internal val ColumnFill = Color(0xFF141519)
private const val SEARCH_REST_MS = 250L
private const val REST_MS = 400L
private const val RECENT_FRESH_MS = 60_000L

/** As many later programs as the small guide shows. */
private const val SCHEDULE_LENGTH = 5

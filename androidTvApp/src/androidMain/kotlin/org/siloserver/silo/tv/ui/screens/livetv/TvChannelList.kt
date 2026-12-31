package org.siloserver.silo.tv.ui.screens.livetv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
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
import org.siloserver.silo.common.livetv.LiveTvList
import org.siloserver.silo.common.livetv.LiveTvListMetrics
import org.siloserver.silo.common.livetv.LiveViewer
import org.siloserver.silo.common.livetv.rowsOnScreen
import org.siloserver.silo.livetv.ListFilter
import org.siloserver.silo.livetv.ListWindow
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.livetv.OnNowEntry
import org.siloserver.silo.livetv.OnNowProgram
import org.siloserver.silo.livetv.PlayerRows
import org.siloserver.silo.livetv.indexOf
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.livetv.TvGroup
import org.siloserver.silo.model.livetv.TvProgramKind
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
    data object Kinds : TvListPane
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

    /** The type of program, which narrows any of the others. */
    data object Kind : TvListMenuEntry
    data object EveryCollection : TvListMenuEntry
    data object EveryGroup : TvListMenuEntry
    data object HideTips : TvListMenuEntry
}

/** A section with more names than this holds one entry that lists them, after the one in use. */
internal const val MOST_NAMES = 10

internal fun tvListNames(all: List<GuideFilter>, inUse: GuideFilter, more: TvListMenuEntry): List<TvListMenuEntry> =
    if (all.size <= MOST_NAMES) all.map { TvListMenuEntry.Listed(it) }
    else all.filter { it == inUse }.map { TvListMenuEntry.Listed(it) } + more

/**
 * How many channels are listed, once that is known: a group says it itself, and other lists when all
 * their rows are read. A type leaves only a part of a group.
 */
internal fun tvListCount(filter: GuideFilter, kind: TvProgramKind?, groups: List<TvGroup>, window: ListWindow<OnNowEntry>?): Int? {
    val group = (filter as? GuideFilter.Group)?.takeIf { kind == null }
    return groups.firstOrNull { it.name == group?.name }?.channelCount
        ?: window?.let { held -> held.total.takeIf { it == held.items.size } }
}

/** What is selected. Only the text under the picture and the schedule read it, so a move leaves the list alone. */
@Stable
internal class TvListRest(private val playing: String) {
    /** The channel the viewer was on last, as the list has it. Null until they are on one. */
    var entry by mutableStateOf<OnNowEntry?>(null)

    /** A later program they are on in the schedule. */
    var program by mutableStateOf<OnNowProgram?>(null)

    /** The channel they rested on last, with what follows. */
    private var read by mutableStateOf<OnNowEntry?>(null)

    /** What programs are about, by program: lists leave it out. */
    private val descriptions = mutableStateMapOf<String, String>()

    private val channelId: String get() = entry?.channel?.id ?: playing

    /** [listed] as it was read last. */
    fun known(listed: OnNowEntry): OnNowEntry = read?.takeIf { it.channel.id == listed.channel.id } ?: listed

    /** What stands under the picture: before the viewer is on a channel, the one playing. */
    val shown: OnNowEntry? get() = entry?.let(::known) ?: read?.takeIf { it.channel.id == playing }

    fun about(program: OnNowProgram?): String? =
        program?.let { it.program.description ?: descriptions[it.program.id] }?.takeIf(String::isNotBlank)

    /** Reads the channel the viewer rests on, and again whenever it shows something else. */
    suspend fun follow(store: LiveTvStore) = snapshotFlow { channelId }.collectLatest { id ->
        if (read?.channel?.id == id) describe(read?.now, store) else {
            // Steady steps through the list are about a third of a second apart.
            delay(REST_MS)
            read(id, store)
        }
        while (true) {
            // Nothing is kept of a read that failed: the next visit tries again.
            val changeMs = read?.takeIf { it.channel.id == id }?.changesAtMs ?: return@collectLatest
            // One that has passed already is asked for again in a while.
            delay((changeMs + 1_000 - store.serverNow()).coerceAtLeast(FOLLOW_FLOOR_MS))
            read(id, store)
        }
    }

    private suspend fun read(id: String, store: LiveTvStore) {
        val answer = store.onNow(id, upcoming = SCHEDULE_LENGTH) as? ApiResult.Success ?: return
        val found = answer.data.items.firstOrNull { it.channel.id == id } ?: return
        read = found
        describe(found.now, store)
    }

    suspend fun describe(program: OnNowProgram?, store: LiveTvStore) {
        if (program == null || about(program) != null) return
        (store.program(program.program.id) as? ApiResult.Success)?.data?.description?.let { descriptions[program.program.id] = it }
    }
}

/**
 * The TV player's channel list: a side menu, the channels, and the next
 * programs of one of them in the same column. Apple TV's
 * `LiveTVChannelBrowser`. It stands on the physical left in every language, and
 * inside it follows the language's direction.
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
    val marks by store.favoriteMarks.collectAsState()
    val kept = remember { viewer.listChoice }
    // Where a list opens. A card of the player's rows names another channel than the one playing, for one opening.
    var start by remember { mutableStateOf(viewer.listStart ?: host.station.id) }
    var filter by remember { mutableStateOf(kept?.filter ?: guideState.filter) }
    var kind by remember { mutableStateOf(kept?.kind) }
    var showsRecent by remember { mutableStateOf(kept?.recent == true) }
    var searching by remember { mutableStateOf(kept?.search != null) }
    var query by remember { mutableStateOf(kept?.search.orEmpty()) }
    // The viewer chose what is listed, so an answer without the channel stands.
    var chosen by remember { mutableStateOf(kept != null) }
    // Read once they are listed. Until then it is enough that there are some.
    var recent by remember { mutableStateOf<List<OnNowEntry>?>(null) }
    val hadRecent = remember { rows.hasRecent }
    var pane by remember { mutableStateOf<TvListPane>(TvListPane.Channels) }
    var menuOpen by remember { mutableStateOf(false) }
    var fieldHasFocus by remember { mutableStateOf(false) }
    // Counts the times the viewer chose Search. Until the field has focus nothing else may take it.
    var searchAsked by remember { mutableIntStateOf(0) }
    var fieldIsNext by remember { mutableStateOf(false) }
    var names by remember { mutableStateOf("") }
    val rest = remember { TvListRest(playing = host.station.id) }
    var showsTip by remember { mutableStateOf(viewer.listOpener == LiveListOpener.Button && tip.isNeeded) }
    LaunchedEffect(Unit) { if (viewer.listOpener == LiveListOpener.Hold) tip.noteHold() }

    val directory = remember(viewer, store) { viewer.directory(store) }
    val listed by directory.state.collectAsState()
    val words = searchWords(query).takeIf { searching }.orEmpty()
    val asked = filter.asListFilter(words, kind)
    // What the list was opened with, and how often. The rows of another one must not take focus, though
    // those of a search stay while the next letter is typed.
    var opened by remember { mutableStateOf<ListFilter?>(null) }
    var openings by remember { mutableIntStateOf(0) }
    val isOpen = !showsRecent && opened?.copy(search = words) == asked
    val window = listed.window.takeIf { isOpen }
    val failed = isOpen && listed.failed
    SideEffect {
        if (chosen) viewer.listChoice = LiveListChoice(filter, query.takeIf { words.isNotEmpty() }, showsRecent, kind)
    }
    // The server keeps the other lists up to date. This one is read again when a program in it ends, or the lineup changed.
    LaunchedEffect(rows, showsRecent, lineup) {
        while (showsRecent) {
            val read = rows.allRecent() ?: recent.orEmpty()
            recent = read
            val now = store.serverNow()
            val change = read.mapNotNull { it.changesAtMs }.filter { it > now }.minOrNull() ?: Long.MAX_VALUE
            delay((change - now).coerceIn(1_000, RECENT_FRESH_MS))
        }
    }
    val recentShown = remember(recent, kind, marks) {
        recent?.filter { kind == null || it.now?.program?.programKind == kind }
            ?.map { it.withChannel(store.withFavorites(it.channel, it.readStamp)) }
    }

    // Opens on the channel playing. A search starts at its best match, unless the viewer returns to it.
    var returns by remember { mutableStateOf(kept?.search != null) }
    LaunchedEffect(directory, asked, showsRecent) {
        if (showsRecent) {
            opened = null
            return@LaunchedEffect
        }
        if (words.isNotEmpty() && opened != null) delay(SEARCH_REST_MS)
        directory.open(asked, start.takeIf { words.isEmpty() || returns })
        returns = false
        opened = asked
        openings++
    }
    LifecycleStartEffect(directory, isOpen) {
        directory.setActive(isOpen)
        onStopOrDispose { directory.setActive(false) }
    }
    // A collection can be hidden or taken away under the viewer.
    LaunchedEffect(lineup, filter) {
        val id = (filter as? GuideFilter.Collection)?.id ?: return@LaunchedEffect
        if (lineup.loaded && lineup.collections.none { it.id == id }) filter = GuideFilter.All
    }
    // The server knows of that before the lineup held here does.
    LaunchedEffect(failed) { if (failed && filter is GuideFilter.Collection) store.reloadLineup() }
    // A filter left from the guide gives way when it doesn't hold the channel.
    LaunchedEffect(window?.move?.opened) {
        if (chosen || window == null) return@LaunchedEffect
        if (filter == GuideFilter.All || window.indexOf(start) >= 0) chosen = true else filter = GuideFilter.All
    }

    val list = remember(showsRecent, openings) { LazyListState() }
    val count = if (showsRecent) recentShown?.size else window?.total
    fun entryAt(index: Int): OnNowEntry? = if (showsRecent) recentShown?.getOrNull(index) else window?.get(index)
    fun rowOf(channelId: String): Int =
        if (showsRecent) recentShown.orEmpty().indexOfFirst { it.channel.id == channelId } else window?.indexOf(channelId) ?: -1
    var focusedRow by remember { mutableStateOf<Int?>(null) }
    // The row focus is on its way to, and the one it was on last.
    var target by remember { mutableStateOf<Int?>(null) }
    var lastRow by remember { mutableStateOf<Int?>(null) }
    val rowFocus = remember { FocusRequester() }
    val otherFocus = remember { FocusRequester() }
    var otherHasFocus by remember { mutableStateOf(false) }
    // The height of the column under its heading, known before there are rows in it.
    val viewport = remember { intArrayOf(0) }
    val density = LocalDensity.current
    /** The scroll offset that puts a row in the middle. The list itself stops at its ends. */
    fun centered(row: Dp = TvListRowHeight): Int = with(density) { (row.roundToPx() - viewport[0]) / 2 }.coerceAtMost(0)
    /** Focus is the column's own to place: not in the menu, nor in the search. */
    fun placesFocus() = pane == TvListPane.Channels && !menuOpen && !fieldHasFocus && !fieldIsNext
    if (!showsRecent) FollowList(window?.move, { list.requestScrollToItem(it, centered()) }) { by ->
        list.requestScrollToItem((list.firstVisibleItemIndex + by).coerceAtLeast(0), list.firstVisibleItemScrollOffset)
        focusedRow?.let { target = it + by }
        lastRow = lastRow?.plus(by)
    }
    // The recent ones have no such window: focus goes along with the channel it is on.
    val recentBefore = remember { arrayOf<List<OnNowEntry>?>(null) }
    SideEffect {
        val before = recentBefore[0].takeIf { showsRecent }
        recentBefore[0] = recentShown
        if (before == null || before === recentShown) return@SideEffect
        val row = lastRow?.let(before::getOrNull)?.let { rowOf(it.channel.id) } ?: -1
        if (row < 0 || row == lastRow) return@SideEffect
        if (focusedRow != null) target = row
        lastRow = row
    }
    LaunchedEffect(list, directory) {
        if (showsRecent) return@LaunchedEffect
        snapshotFlow { list.rowsOnScreen?.let { it to focusedRow } }.filterNotNull().collect { (on, focused) ->
            directory.look(on.first, on.last, (focused ?: lastRow)?.takeIf { it in on } ?: on.first)
        }
    }

    // A newly opened list shows its channel, or its top. A refresh never moves focus.
    LaunchedEffect(count == null, list, kind, window?.move?.opened) {
        if (count == null) return@LaunchedEffect
        val row = rowOf(start).coerceAtLeast(0)
        list.requestScrollToItem(row, centered())
        lastRow = row
        if (placesFocus()) target = row
    }
    // What had focus can go: the message when an empty list fills, a row when the list shrinks.
    // Focus that the viewer has moved to the menu or the search stays there.
    val before = remember { arrayOf<Int?>(null) }
    LaunchedEffect(count) {
        val was = before[0]
        before[0] = count
        if (was == null || count == null || !placesFocus()) return@LaunchedEffect
        val row = lastRow ?: 0
        if ((was == 0) != (count == 0) || row >= count) target = row
    }
    LaunchedEffect(count == null, failed) { if (count == null && placesFocus()) target = 0 }

    fun enterColumn() {
        target = lastRow ?: 0
    }
    LaunchedEffect(target, pane, menuOpen, count, list) {
        if (menuOpen) return@LaunchedEffect
        val row = target ?: return@LaunchedEffect
        val rowsShown = pane == TvListPane.Channels && (count ?: 0) > 0
        if (rowsShown) {
            val at = row.coerceIn(0, count!! - 1)
            if (list.rowsOnScreen?.contains(at) != true) list.scrollToItem(at, centered())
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
        fieldHasFocus = false
        enterColumn()
    }
    fun closeMenu() {
        menuOpen = false
        enterColumn()
    }
    /** Another list, or the same one from its start again. It opens on the channel playing. */
    fun land(changes: Boolean) {
        chosen = true
        if (changes) opened = null
        start = host.station.id
        lastRow = null
        pane = TvListPane.Channels
        menuOpen = false
        fieldIsNext = false
        rest.entry = null
        target = if (changes) 0 else rowOf(start).coerceAtLeast(0)
    }
    fun choose(next: GuideFilter?) {
        val changes = words.isNotEmpty() || showsRecent != (next == null) || (next != null && next != filter)
        searching = false
        query = ""
        showsRecent = next == null
        if (next != null) {
            filter = next
            // The guide shares it, and keeps it after the player.
            guide.setFilter(next)
        }
        land(changes)
    }
    fun chooseKind(next: TvProgramKind?) {
        val changes = next != kind
        kind = next
        land(changes)
    }
    fun openSchedule() {
        val entry = focusedRow?.let(::entryAt)?.takeIf { it.at(host.now).next != null } ?: return
        chosen = true
        lastRow = focusedRow
        focusedRow = null
        rest.program = null
        show(TvListPane.Schedule(entry))
    }
    fun watch(channel: TvChannel) = if (channel.id == host.station.id) host.onClose() else host.onPick(channel)
    fun open(entry: TvListMenuEntry) {
        when (entry) {
            TvListMenuEntry.Search -> {
                chosen = true
                start = host.station.id
                filter = GuideFilter.All
                guide.setFilter(GuideFilter.All)
                showsRecent = false
                searching = true
                pane = TvListPane.Channels
                menuOpen = false
                target = null
                fieldIsNext = true
                searchAsked++
            }
            TvListMenuEntry.Recent -> choose(null)
            is TvListMenuEntry.Listed -> choose(entry.filter)
            TvListMenuEntry.Kind -> {
                menuOpen = false
                show(TvListPane.Kinds)
            }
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
    LaunchedEffect(rest) { rest.follow(store) }
    LaunchedEffect(rest) { snapshotFlow { rest.program }.collectLatest { rest.describe(it, store) } }

    TvListDetails(host, rest, showsTip)
    val towardsMenu = if (LocalLayoutDirection.current == LayoutDirection.Rtl) Key.DirectionRight else Key.DirectionLeft
    Box(
        Modifier
            .align(AbsoluteAlignment.CenterLeft)
            .width(LiveTvListMetrics.Width)
            .fillMaxHeight()
            // On the group itself, or each row would refuse to hand over to the menu.
            .focusProperties { exit = { FocusRequester.Cancel } }
            .focusGroup()
            .onPreviewKeyEvent { event ->
                if (event.key != Key.DirectionLeft && event.key != Key.DirectionRight) return@onPreviewKeyEvent false
                // A cursor in a text moves first.
                if (fieldHasFocus && !menuOpen && (if (pane == TvListPane.Channels) query else names).isNotEmpty()) return@onPreviewKeyEvent false
                if (event.type != KeyEventType.KeyDown || event.nativeKeyEvent.repeatCount != 0) return@onPreviewKeyEvent true
                val back = event.key == towardsMenu
                when {
                    menuOpen -> if (!back) closeMenu()
                    !back -> if (pane == TvListPane.Channels) openSchedule()
                    pane != TvListPane.Channels -> show(TvListPane.Channels)
                    else -> {
                        lastRow = focusedRow ?: lastRow
                        target = null
                        fieldIsNext = false
                        menuOpen = true
                    }
                }
                true
            },
    ) {
        Box(
            Modifier
                .padding(start = LiveTvListMetrics.Rail)
                .fillMaxSize()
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
                        TvListField(query, { query = it }, stringResource(R.string.nav_search), searchAsked, {
                            fieldHasFocus = it
                            if (it) fieldIsNext = false
                        }, ::enterColumn)
                        kind?.let { TvListKindLine(it) }
                    } else {
                        TvListHeading(
                            scopeName(filter, showsRecent, lineup.collections),
                            if (showsRecent) count else tvListCount(filter, kind, lineup.groups, window), kind,
                        )
                    }
                    Box(Modifier.weight(1f).fillMaxWidth().onSizeChanged { viewport[0] = it.height }) {
                        when {
                            count == null && failed -> TvListRetry(other, directory::retry)
                            count == null -> TvListLoading(other)
                            count == 0 -> TvListEmpty(
                                stringResource(
                                    when {
                                        !showsRecent && listed.partial -> R.string.tv_search_checkingPrograms
                                        kind != null -> R.string.web_tv_typeFilter_empty_title
                                        else -> R.string.search_empty
                                    },
                                ),
                                stringResource(if (kind != null) R.string.web_tv_typeFilter_all else R.string.tv_player_allChannels), other,
                            ) { if (kind != null) chooseKind(null) else choose(GuideFilter.All) }
                            else -> {
                                LazyColumn(
                                    state = list,
                                    contentPadding = PaddingValues(start = 10.dp, end = 10.dp, bottom = 22.dp),
                                    verticalArrangement = Arrangement.spacedBy(TvListRowGap),
                                    modifier = Modifier.fillMaxSize(),
                                ) {
                                    // Rows are named by their place, so focus stays while a channel is read.
                                    items(count) { index ->
                                        val entry = entryAt(index)
                                        val isTarget = index == target?.coerceIn(0, count - 1)
                                        TvListChannelRow(
                                            entry = entry?.at(host.now),
                                            watching = entry?.channel?.id == host.station.id,
                                            nowMs = host.now,
                                            format = host.format,
                                            modifier = Modifier
                                                // The list ends for the remote where its rows are not read yet.
                                                .focusProperties { canFocus = !menuOpen && (entry != null || isTarget || focusedRow == index) }
                                                .then(if (isTarget) Modifier.focusRequester(rowFocus) else Modifier)
                                                .onFocusChanged {
                                                    if (it.isFocused) {
                                                        focusedRow = index
                                                        lastRow = index
                                                        rest.program = null
                                                        if (entry != null) rest.entry = entry
                                                    } else if (focusedRow == index) focusedRow = null
                                                },
                                        ) { entry?.let { watch(it.channel) } }
                                    }
                                }
                                if (!showsRecent) TvListMore(list) { window?.get(it) != null }
                            }
                        }
                    }
                }
                TvListPane.Kinds -> TvListKinds(kind, other, ::chooseKind)
                TvListPane.Groups -> TvListNames(
                    title = stringResource(R.string.tv_player_allGroups),
                    searchLabel = stringResource(R.string.tv_player_searchGroups),
                    names = remember(lineup.groups) { lineup.groups.map { TvListName(GuideFilter.Group(it.name), it.name, it.channelCount) } },
                    inUse = filter, query = names, onQuery = { names = it }, onField = { fieldHasFocus = it },
                    first = other, centered = ::centered, onDown = { target = 0 }, onChoose = ::choose,
                )
                TvListPane.Collections -> TvListNames(
                    title = stringResource(R.string.tv_player_allCollections),
                    searchLabel = stringResource(R.string.nav_search),
                    names = remember(lineup.collections) {
                        lineup.collections.map { TvListName(GuideFilter.Collection(it.id), it.name, it.channelCount) }
                    },
                    inUse = filter, query = names, onQuery = { names = it }, onField = { fieldHasFocus = it },
                    first = other, centered = ::centered, onDown = { target = 0 }, onChoose = ::choose,
                )
                is TvListPane.Schedule -> TvListSchedule(
                    channel = shown.entry, rest = rest, host = host, serverNow = store::serverNow, first = other,
                    onWatch = { watch(shown.entry.channel) },
                )
            }
        }
        TvListMenu(
            open = menuOpen,
            current = current,
            kind = kind,
            hasRecent = recent?.isNotEmpty() ?: hadRecent,
            hasKinds = store.liveChannels.collectAsState().value,
            collections = tvListNames(lineup.collections.map { GuideFilter.Collection(it.id) }, filter, TvListMenuEntry.EveryCollection),
            groups = tvListNames(lineup.groups.map { GuideFilter.Group(it.name) }, filter, TvListMenuEntry.EveryGroup),
            lineup = lineup,
            offersHideTips = showsTip,
            onWiden = { menuOpen = true },
            onChoose = { open(it) },
            modifier = Modifier.align(Alignment.CenterStart),
        )
    }
}

internal val ColumnFill = Color(0xFF141519)
private const val SEARCH_REST_MS = 250L
private const val REST_MS = 400L
private const val FOLLOW_FLOOR_MS = 15_000L
private const val RECENT_FRESH_MS = 60_000L

/** As many later programs as the small guide shows. */
private const val SCHEDULE_LENGTH = 5

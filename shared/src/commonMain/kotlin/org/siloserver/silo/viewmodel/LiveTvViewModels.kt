package org.siloserver.silo.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.livetv.ChannelPager
import org.siloserver.silo.livetv.ChannelSession
import org.siloserver.silo.livetv.GUIDE_SHIFT_MS
import org.siloserver.silo.livetv.GUIDE_WINDOW_MS
import org.siloserver.silo.livetv.GuideCell
import org.siloserver.silo.livetv.GuideRequest
import org.siloserver.silo.livetv.GuideRow
import org.siloserver.silo.livetv.GuideView
import org.siloserver.silo.livetv.GuideViewPreference
import org.siloserver.silo.livetv.ListAsk
import org.siloserver.silo.livetv.ListFilter
import org.siloserver.silo.livetv.ListMove
import org.siloserver.silo.livetv.ListPage
import org.siloserver.silo.livetv.ListWindow
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.livetv.OnNowEntry
import org.siloserver.silo.livetv.OnNowList
import org.siloserver.silo.livetv.OnNowProgram
import org.siloserver.silo.livetv.TvLineup
import org.siloserver.silo.livetv.TvUtcOffsets
import org.siloserver.silo.livetv.find
import org.siloserver.silo.livetv.guideHoursFor
import org.siloserver.silo.livetv.guideNowViewStart
import org.siloserver.silo.livetv.guideWindowStart
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.livetv.TvCapabilities
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.livetv.TvCollection
import org.siloserver.silo.model.livetv.TvGuideCell
import org.siloserver.silo.model.livetv.TvProgram
import org.siloserver.silo.model.livetv.TvProgramKind
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.map
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.util.formatEpochMillisRfc3339
import org.siloserver.silo.util.wallClockMillis

/** Which channels the guide shows. */
sealed interface GuideFilter {
    data object All : GuideFilter
    data object Favorites : GuideFilter
    data class Collection(val id: String) : GuideFilter

    /** One group of the source's channels. */
    data class Group(val name: String) : GuideFilter
}

/** The filter as the lists are read with it. */
fun GuideFilter.asListFilter(search: String = "", kind: TvProgramKind? = null): ListFilter = ListFilter(
    collectionId = (this as? GuideFilter.Collection)?.id,
    favoritesOnly = this == GuideFilter.Favorites,
    search = search,
    group = (this as? GuideFilter.Group)?.name,
    kind = kind,
)

/** How long the remote stays on a program before its description is read. Steady steps are about 300 ms apart. */
private const val PREVIEW_REST_MS = 400L

/** A description read this long ago is read again: guides change, and picture addresses expire. */
private const val DESCRIBED_FOR_MS = 10 * 60_000L
private const val MAX_DESCRIBED = 50

/** The program (or stretch of unavailable time) whose details are open. */
data class GuideSelection(
    val channel: TvChannel,
    val cell: GuideCell,
    /**
     * The catalog item the slot plays: description and artwork. Null until read, for unavailable time,
     * and where the program itself came with its summary.
     */
    val item: ItemDetail? = null,
    val itemLoading: Boolean = false,
    val itemFailed: Boolean = false,
) {
    /** The title in the library, once it is known that the profile can open it. */
    val libraryId: String?
        get() = item?.contentId ?: cell.summary?.mediaItemId?.takeIf { it.isNotBlank() && !itemLoading && !itemFailed }
}

/** One-shot messages the guide shows briefly. */
sealed interface GuideNotice {
    /** A collection was hidden; the notice offers Undo. */
    data class CollectionHidden(val collection: TvCollection) : GuideNotice
    data object FavoriteFailed : GuideNotice
    data object CollectionFailed : GuideNotice
}

data class GuideUiState(
    /** Which of the two guide views is on screen; the Full Guide unless this device remembers otherwise. */
    val view: GuideView = GuideView.FullGuide,
    /** What is on the channels around the viewer; null until read. */
    val onNow: ListWindow<OnNowEntry>? = null,
    val onNowLoading: Boolean = false,
    val onNowFailed: Boolean = false,
    /** The search isn't finished: the server is still reading what is coming up. */
    val onNowPartial: Boolean = false,
    val lineup: TvLineup = TvLineup(),
    val filter: GuideFilter = GuideFilter.All,
    val search: String = "",

    /** The rows of the grid around the viewer, over the hours around the time on screen; null until read. */
    val guide: ListWindow<GuideRow>? = null,
    val loading: Boolean = true,
    val failed: Boolean = false,
    /** As [onNowPartial], for the grid. */
    val partial: Boolean = false,
    /** Server time minus this device's clock, for the now-line. */
    val clockOffsetMs: Long = 0L,
    /** The zone the profile picked for Live TV, or null while times follow the device. */
    val chosenTimeZone: String? = null,
    /** The profile zone's offsets as both views' answers gave them, for writing times. */
    val utcOffsets: TvUtcOffsets = TvUtcOffsets.None,
    val selection: GuideSelection? = null,
    val notice: GuideNotice? = null,
    /** The server said this profile has no Live TV. */
    val notAvailable: Boolean = false,
    /** Counts the viewer asking for now, so a grid scrolled away from it returns. */
    val nowRequests: Int = 0,
    /** Counts the times the search was cleared from outside the guide, whose field then empties too. */
    val searchClears: Int = 0,
    /** Repeated writes can produce the same message. Each gets its own display time. */
    val noticeId: Long = 0,
) {
    /** Part of a row held could not be read; it ends in unread time. */
    val incomplete: Boolean get() = guide?.items?.any { it.incomplete } == true

    /** The channel as either view holds it. */
    fun channel(id: String): TvChannel? =
        onNow?.find(id)?.channel ?: guide?.find(id)?.channel ?: lineup.first?.takeIf { it.id == id }
}

/**
 * The Live TV guide of the phone and TV apps: On Now's cards and the Full
 * Guide's grid. Each view says which rows it shows, and the grid also which
 * hours; only those and a few around them are read and held, so a lineup of
 * tens of thousands of channels opens as fast as one of ten.
 *
 * The view on screen is read again when the server says its programs or
 * channels changed, in place. The other one is read when it is shown.
 */
class LiveTvGuideViewModel(
    private val store: LiveTvStore,
    private val catalog: CatalogRepository,
    private val now: () -> Long = ::wallClockMillis,
    /** Remembers the view last chosen on this device. */
    private val viewPreference: GuideViewPreference = GuideViewPreference.None,
    /** The width artwork is asked for, for cards, cell thumbnails and the hero alike, so each image is fetched once. */
    private val backdropWidth: Int = 640,
) : ViewModel() {
    private val _state = MutableStateFlow(GuideUiState(view = viewPreference.read() ?: GuideView.FullGuide))
    val state: StateFlow<GuideUiState> = _state.asStateFlow()

    private var detailJob: Job? = null

    private val _preview = MutableStateFlow<TvProgram?>(null)

    /**
     * The live program the grid's preview was last read for ([previewOf]), with what the guide leaves out.
     * Apart from [state], so that a description arriving draws the preview again and not the grid.
     */
    val preview: StateFlow<TvProgram?> = _preview.asStateFlow()
    private var previewJob: Job? = null

    /** Live programs read for the preview, the oldest first, so going back over them asks for nothing. */
    private val described = LinkedHashMap<String, DescribedProgram>()

    private class DescribedProgram(val program: TvProgram, val readAtMs: Long, val owner: Int)

    /** The guide is on screen. While it is not, nothing is read; [resumed] reads once. */
    private var onScreen = true

    /** The hours the grid's rows are read for. */
    private var hoursStartMs = guideWindowStart(serverNow())

    private val cards = OnNowList(store, viewModelScope, now) { filter, ask -> store.onNow(filter, ask, backdropWidth) }
    private val grid = ChannelPager<GuideRow>(
        viewModelScope, { it.withChannel(store.withFavorites(it.channel, it.readStamp)) }, ::readGuide,
    )

    /** The channel the viewer was on before a search, to come back to. */
    private var beforeSearch: String? = null
    private var onNowAnchor = 0
    private var gridAnchor = 0

    /** How much time the grid shows at once. */
    private var gridSpanMs = 0L

    init {
        _state.update { it.copy(chosenTimeZone = store.chosenTimeZone.value) }
        store.ensureLineup()
        viewModelScope.launch {
            cards.state.collect { list ->
                _state.update {
                    it.copy(onNow = list.window, onNowLoading = list.loading, onNowFailed = list.failed, onNowPartial = list.partial)
                        .refreshingSelection()
                }
            }
        }
        viewModelScope.launch {
            grid.state.collect { list ->
                _state.update { it.copy(guide = list.window, loading = list.loading, failed = list.failed, partial = list.partial).refreshingSelection() }
            }
        }
        viewModelScope.launch { cards.utcOffsets.collect { read -> _state.update { it.copy(utcOffsets = it.utcOffsets.plus(read)) } } }
        viewModelScope.launch {
            store.favoriteMarks.collect {
                grid.redraw()
                _state.update { it.refreshingSelection() }
            }
        }
        viewModelScope.launch {
            store.lineup.collect { lineup ->
                val before = _state.value.filter
                _state.update { it.copy(lineup = lineup).keepingFilter() }
                // The filter's collection left the lists (hidden from the
                // manage view, or taken away): the rows on screen are its
                // rows, so the guide is read again for the filter it fell back to.
                if (_state.value.filter != before) openLists()
            }
        }
        viewModelScope.launch {
            store.clockOffsetMs.collect { offset -> _state.update { it.copy(clockOffsetMs = offset) } }
        }
        viewModelScope.launch {
            store.chosenTimeZone.collect { zone ->
                if (zone == _state.value.chosenTimeZone) return@collect
                // Times already on screen were written with the zone before.
                _state.update { it.copy(chosenTimeZone = zone, utcOffsets = TvUtcOffsets.None) }
                openLists(keepPlace = true)
            }
        }
        viewModelScope.launch { store.knownUnavailable.collect { gone -> _state.update { it.copy(notAvailable = gone) } } }
        // `tv.guide_changed`, `tv.collections_changed` with a new revision and
        // a reconnect snapshot all arrive here: the grid on screen reads again, as the cards do by themselves.
        viewModelScope.launch { merge(store.guideReloads, store.clockSteps).collect { grid.refresh() } }
        viewModelScope.launch { store.networkReturns.collect { grid.retry() } }
        activate()
    }

    /**
     * The viewer picked On Now or the Full Guide: it is remembered on this device. The Full Guide starts
     * over, also when it is on screen already: true when it glides there ([ListMove.glide]).
     */
    fun setView(view: GuideView): Boolean {
        val glides = view == GuideView.FullGuide && resetGuide()
        showView(view, persist = true)
        return glides
    }

    /** Puts the grid at its first channel, at Now. The filter and the search stay. */
    fun resetGuide(): Boolean {
        beforeSearch = null
        gridAnchor = 0
        val start = guideNowViewStart(serverNow())
        val glides = grid.goToTop(stale = moveHours(start, start + gridSpanMs))
        // A glide goes to the first row and to Now together.
        if (!glides) showNow()
        return glides
    }

    fun showView(view: GuideView, persist: Boolean = false) {
        if (persist) viewPreference.write(view)
        if (_state.value.view == view) return
        _state.update { it.copy(view = view) }
        activate()
    }

    /** Which On Now cards are on screen, and the one the viewer is on. */
    fun lookAtCards(first: Int, last: Int, anchor: Int = first) {
        onNowAnchor = anchor
        cards.look(first, last, anchor)
    }

    /** Which rows of the grid are on screen, the one the viewer is on, and the time shown. */
    fun lookAtGrid(first: Int, last: Int, fromMs: Long, toMs: Long, anchor: Int = first) {
        gridAnchor = anchor
        gridSpanMs = toMs - fromMs
        // The guide is about to start over: its hours stay those around Now, though a fling still runs through others.
        grid.look(first, last, anchor, stale = !grid.startsOver && moveHours(fromMs, toMs))
    }

    /** Whether the time from [fromMs] to [toMs] needs other hours than the ones the grid is read for. */
    private fun moveHours(fromMs: Long, toMs: Long): Boolean {
        val hours = guideHoursFor(fromMs, toMs, hoursStartMs, serverNow())
        val moved = hours != hoursStartMs
        hoursStartMs = hours
        return moved
    }

    private val listFilter: ListFilter
        get() = _state.value.let { it.filter.asListFilter(it.search) }

    /** Reads for the view on screen, and only for it. */
    private fun activate() {
        // Asked for each: the cards' first read can end with the grid on screen instead.
        cards.setActive(onScreen && _state.value.view == GuideView.OnNow)
        grid.setActive(onScreen && _state.value.view == GuideView.FullGuide)
    }

    /** Another list, or other times: both views start over, at [around] when their list holds it. */
    private fun openLists(around: String? = null, keepPlace: Boolean = false) {
        val current = _state.value
        cards.open(listFilter, if (keepPlace) current.onNow?.get(onNowAnchor)?.channel?.id else around)
        grid.open(if (keepPlace) current.guide?.get(gridAnchor)?.channel?.id else around)
        onNowAnchor = 0
        gridAnchor = 0
    }

    /** Puts both views at [channelId], at Now: the player leaves the viewer in the guide at the channel they watched. */
    fun goTo(channelId: String) {
        cards.goTo(channelId)
        grid.goTo(channelId)
        showNow()
    }

    private suspend fun readGuide(ask: ListAsk): ApiResult<ListPage<GuideRow>> {
        val request = GuideRequest(
            startMs = hoursStartMs,
            endMs = hoursStartMs + GUIDE_WINDOW_MS,
            filter = listFilter,
            includeSummary = true,
            backdropWidth = backdropWidth,
        )
        return store.guide(request, ask).map { read ->
            _state.update { it.copy(utcOffsets = it.utcOffsets.plus(read.utcOffsets)) }
            read.page
        }
    }

    /**
     * The guide is on screen again (the app came back, the device woke, the
     * channel screen closed): the rows there are read once.
     */
    fun resumed() {
        if (onScreen) return
        onScreen = true
        store.ensureLineup()
        activate()
    }

    /** The guide left the screen: events are not read for it until [resumed]. */
    fun paused() {
        onScreen = false
        activate()
    }

    /** The details show the channel's star as the page does. */
    private fun GuideUiState.refreshingSelection(): GuideUiState {
        val open = selection ?: return this
        val favorite = store.favoriteMarks.value[open.channel.id]?.takeIf { it.settledAt == null }?.favorite
            ?: channel(open.channel.id)?.favorite
            // A channel on no list here (unlisted, opened from an older read): its own mark, if any.
            ?: store.favoriteMarks.value[open.channel.id]?.favorite
        if (favorite == null || favorite == open.channel.favorite) return this
        return copy(selection = open.copy(channel = open.channel.copy(favorite = favorite)))
    }

    private fun serverNow(): Long = now() + store.clockOffsetMs.value

    /** A filter on a collection that left the lists falls back to All. */
    private fun GuideUiState.keepingFilter(): GuideUiState {
        val current = filter as? GuideFilter.Collection ?: return this
        if (!lineup.loaded || lineup.collections.any { it.id == current.id }) return this
        return copy(filter = GuideFilter.All)
    }

    /** Words after the eighth are more than the server reads. */
    fun search(text: String) {
        val query = searchWords(text)
        val current = _state.value
        if (current.search == query) return
        if (current.search.isEmpty()) {
            beforeSearch = if (current.view == GuideView.OnNow) current.onNow?.get(onNowAnchor)?.channel?.id
                else current.guide?.get(gridAnchor)?.channel?.id
        }
        _state.update { it.copy(search = query) }
        openLists(around = beforeSearch.takeIf { query.isEmpty() })
    }

    /** Ends a search left in the guide, for a visit that asks for something else. */
    fun clearSearch() {
        search("")
        beforeSearch = null
        _state.update { it.copy(searchClears = it.searchClears + 1) }
    }

    fun setFilter(filter: GuideFilter) {
        if (_state.value.filter == filter) return
        beforeSearch = null
        _state.update { it.copy(filter = filter) }
        openLists()
    }

    fun showNow() = _state.update { it.copy(nowRequests = it.nowRequests + 1) }

    /** Try again after a failed read. */
    fun reload() {
        if (_state.value.view == GuideView.OnNow) cards.retry() else grid.retry()
    }

    /** Opens the details of what [entry]'s channel shows now. */
    fun selectOnNow(entry: OnNowEntry) {
        val nowMs = serverNow()
        select(entry.channel, entry.cell(nowMs))
    }

    private fun OnNowEntry.cell(nowMs: Long): GuideCell {
        val onAir = now
        return if (onAir != null) onAir.cell() else {
            val endMs = changesAtMs?.takeIf { it > nowMs } ?: (nowMs + GUIDE_SHIFT_MS)
            GuideCell(
                key = "now:$nowMs",
                startMs = nowMs,
                endMs = endMs,
                cell = TvGuideCell(
                    formatEpochMillisRfc3339(nowMs),
                    formatEpochMillisRfc3339(endMs),
                    if (noListing) TvGuideCell.STATUS_PROGRAM else TvGuideCell.STATUS_UNAVAILABLE,
                    program = TvProgram(id = "", listing = TvProgram.LISTING_NONE).takeIf { noListing },
                ),
            )
        }
    }

    private fun OnNowProgram.cell() = GuideCell(
        key = "program:${program.id}",
        startMs = startMs,
        endMs = endMs,
        cell = TvGuideCell(program.startAt, program.endAt, TvGuideCell.STATUS_PROGRAM, program),
        summary = summary,
    )

    /** Opens the details of [program], which the player shows on [channel]. */
    fun select(channel: TvChannel, program: OnNowProgram) = select(channel, program.cell())

    /**
     * The grid's preview rests on [cell]. A live program's description is not in the guide, so it is read
     * once the viewer stays: a program passed on the way is never asked for.
     */
    fun previewOf(channel: TvChannel, cell: GuideCell) {
        previewJob?.cancel()
        val program = cell.program ?: return
        if (channel.mode != TvCapabilities.MODE_LIVE || cell.summary != null) return
        val held = held(program.id)
        if (held != null) {
            _preview.value = held
            return
        }
        previewJob = viewModelScope.launch {
            delay(PREVIEW_REST_MS)
            (store.program(program.id) as? ApiResult.Success)?.data?.let {
                hold(it)
                _preview.value = it
            }
        }
    }

    private fun held(programId: String): TvProgram? = described[programId]
        ?.takeIf { it.owner == store.profileGeneration && now() - it.readAtMs in 0 until DESCRIBED_FOR_MS }?.program

    private fun hold(program: TvProgram) {
        described.remove(program.id)
        described[program.id] = DescribedProgram(program, now(), store.profileGeneration)
        if (described.size > MAX_DESCRIBED) described.remove(described.keys.first())
    }

    /** Opens the details of [cell] on [channel]. */
    fun select(channel: TvChannel, cell: GuideCell) {
        detailJob?.cancel()
        // The details read the program themselves. The preview asks again when they close.
        previewJob?.cancel()
        val program = cell.program
        val nowMs = serverNow()
        // A run of short programs names none of them. While it is on, what is playing is read by itself.
        val readsNow = cell.shortPrograms > 0 && nowMs >= cell.startMs && nowMs < cell.endMs
        val live = channel.mode == TvCapabilities.MODE_LIVE && program?.mediaItemId == null
        val held = program?.takeIf { live }?.let { held(it.id) }
        val shown = if (held == null) cell else cell.copy(cell = cell.cell.copy(program = held))
        _state.update {
            it.copy(selection = GuideSelection(channel, shown, itemLoading = held == null && (program != null || readsNow)))
                .refreshingSelection()
        }
        if (readsNow) {
            detailJob = viewModelScope.launch {
                val entry = (store.onNow(channel.id, backdropWidth) as? ApiResult.Success)?.data?.items?.firstOrNull()
                if (_state.value.selection?.cell !== cell) return@launch
                if (entry?.now != null) select(channel, entry.cell(serverNow()))
                else _state.update { it.copy(selection = it.selection?.copy(itemLoading = false)) }
            }
            return
        }
        if (program == null || held != null) return
        detailJob = viewModelScope.launch {
            val itemId = program.mediaItemId?.takeIf { it.isNotBlank() }
            // An older server tells what a scheduled program is about only as the catalog item it plays.
            val early = itemId?.takeUnless { store.programDetails }?.let { async { catalogItem(it) } }
            // The width sizes a scheduled program's artwork. A live one has none to size.
            val full = (store.program(program.id, backdropWidth.takeUnless { live }) as? ApiResult.Success)?.data
            if (live && full != null) hold(full)
            val item = when {
                live -> null
                full?.summary != null -> {
                    early?.cancel()
                    null
                }
                early != null -> early.await()
                else -> (itemId ?: full?.mediaItemId)?.let { catalogItem(it) }
            }
            _state.update { state ->
                val open = state.selection?.takeIf { it.cell.key == cell.key && it.channel.id == channel.id }
                    ?: return@update state
                state.copy(
                    selection = open.copy(
                        cell = cell.copy(cell = cell.cell.copy(program = full ?: program), summary = full?.summary ?: cell.summary),
                        item = item,
                        itemLoading = false,
                        itemFailed = !live && item == null && full?.summary == null,
                    ),
                )
            }
        }
    }

    private suspend fun catalogItem(id: String): ItemDetail? =
        (catalog.getItemDetailForPrefetch(id) as? ApiResult.Success)?.data

    fun clearSelection() {
        detailJob?.cancel()
        _state.update { it.copy(selection = null) }
    }

    /**
     * Turns [channel]'s star: [channel] is the channel as some list on the
     * page draws it. The store marks the new value at once, every list here
     * shows it, and the writes of quick taps go out in order.
     */
    fun toggleFavorite(channel: TvChannel) {
        val favorite = !channel.favorite
        val owner = store.profileGeneration
        viewModelScope.launch {
            if (owner != store.profileGeneration) return@launch
            val answer = store.setFavorite(channel.id, favorite)
            if (answer !is ApiResult.Success) postNotice(owner, GuideNotice.FavoriteFailed)
        }
    }

    /** Hides the collection the filter is on, and offers Undo. */
    fun hideSelectedCollection() {
        val id = (_state.value.filter as? GuideFilter.Collection)?.id ?: return
        val collection = _state.value.lineup.collections.firstOrNull { it.id == id } ?: return
        setFilter(GuideFilter.All)
        setCollectionHidden(collection, hidden = true, announce = true)
    }

    /** The manage view's switch, and Undo. */
    fun setCollectionHidden(collection: TvCollection, hidden: Boolean, announce: Boolean = false) {
        val owner = store.profileGeneration
        viewModelScope.launch {
            if (owner != store.profileGeneration) return@launch
            val answer = store.setCollectionHidden(collection.id, hidden)
            when {
                answer !is ApiResult.Success -> postNotice(owner, GuideNotice.CollectionFailed)
                announce && hidden -> postNotice(owner, GuideNotice.CollectionHidden(collection))
            }
        }
    }

    private var noticeOwner = store.profileGeneration

    private fun postNotice(owner: Int, notice: GuideNotice) {
        if (owner != store.profileGeneration) return
        noticeOwner = owner
        _state.update { it.copy(notice = notice, noticeId = it.noticeId + 1) }
    }

    /** Capability can return without a lineup revision. Re-read the lists
     * cleared on denial before restoring a collection's Undo. */
    suspend fun refreshNoticeLineup(id: Long) {
        if (noticeOwner != store.profileGeneration || !store.available.value ||
            _state.value.noticeId != id || _state.value.notice !is GuideNotice.CollectionHidden ||
            store.lineup.value.loaded) return
        // A read started before denial will discard its response. Queue a
        // current read behind it, even when the revision stayed the same.
        store.reloadLineup().join()
    }

    /** A restored grant may cover different collections. Only the current
     * authorized lists can supply a name and an Undo target. */
    fun availableNotice(id: Long): GuideNotice? {
        val current = _state.value
        if (id != current.noticeId || noticeOwner != store.profileGeneration ||
            current.notAvailable || !store.available.value) return null
        val notice = current.notice
        if (notice !is GuideNotice.CollectionHidden) return notice
        val collection = store.lineup.value.allCollections.firstOrNull { it.id == notice.collection.id }
        return collection?.let { GuideNotice.CollectionHidden(it) }
    }

    /** A timeout, Back or Undo may arrive after access or the message changed. */
    fun finishNotice(id: Long, undo: Boolean = false) {
        val notice = availableNotice(id) ?: return
        noticeShown()
        if (undo && notice is GuideNotice.CollectionHidden) setCollectionHidden(notice.collection, hidden = false)
    }

    fun noticeShown() = _state.update { it.copy(notice = null) }
}

/** What a search sends: at most 200 characters, and the eight words the server reads. */
fun searchWords(text: String): String =
    text.trim().take(200).split(Regex("\\s+")).filter { it.isNotEmpty() }.take(8).joinToString(" ")

/**
 * Watching Live TV: owns the [ChannelSession] for as long as the channel
 * screen is on the back stack.
 */
class LiveTvChannelViewModel(
    store: LiveTvStore,
    log: (String) -> Unit = {},
    now: () -> Long = ::wallClockMillis,
) : ViewModel() {
    val session = ChannelSession(store, viewModelScope, now, log)
    val state get() = session.state
    private val serverOffset = store.clockOffsetMs
    private val clock = now

    /** Server time now, for "what is on" in the channel list. */
    fun serverNow(): Long = clock() + serverOffset.value

    override fun onCleared() {
        session.close()
        super.onCleared()
    }
}

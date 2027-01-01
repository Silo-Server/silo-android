package org.siloserver.silo.livetv

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.livetv.TvProgramKind
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.isTvNotFound

/** Rows read at a time. The guide answers at most 50 a page. */
internal const val LIST_PAGE = 40

/** Rows held around the viewer, whatever the length of the list. */
internal const val LIST_HELD = 160

/** Rows kept ready past either end of the screen; a screen that holds more keeps as many as it holds. */
private const val LIST_AHEAD = 12

/** A row of a channel list: On Now's card or the guide's row. */
interface ListedChannel<T> {
    val channel: TvChannel

    /** When it was asked for ([LiveTvStore.readStamp]), for the favorite marks laid over it. */
    val readStamp: Long

    /** This row with [channel] in it; the same row when nothing changes, so a screen need not draw it again. */
    fun withChannel(channel: TvChannel): T
}

/** Which channels a list keeps. */
data class ListFilter(
    val collectionId: String? = null,
    val favoritesOnly: Boolean = false,
    val search: String = "",
    val group: String? = null,
    /** Channels that show this type of program now. Only the TV player's channel list narrows by it. */
    val kind: TvProgramKind? = null,
)

/** One read of a list: from [offset] on, or the page that holds the channel [around]. */
data class ListAsk(val offset: Int, val limit: Int, val around: String? = null)

/** What a read answered. Pages combine only while their [revision] is the same. */
data class ListPage<T>(
    val offset: Int,
    val total: Int,
    val items: List<T>,
    val revision: String,
    /** A search the server is still indexing programs for: it may find more in a moment. */
    val partial: Boolean = false,
    /** What is on decides who is in the list, so it is read again for as long as it is shown. */
    val byKind: Boolean = false,
) {
    /** The server did not learn in time what is on, and says so with no channels. */
    internal val isUnread: Boolean get() = byKind && partial && total == 0
}

/**
 * Where a list put the viewer's row, counted since it was last opened. A
 * screen that sees another [opened] goes to row [by]; one that sees another
 * [by] moves by the difference, so the rows on screen stay where they are.
 * With [glide] the list on screen starts over: it scrolls to its first row
 * instead of opening there, and a guide with it to Now.
 */
data class ListMove(val opened: Int = 0, val by: Int = 0, val glide: Boolean = false)

/** The rows held of a list of [total] rows. Every place has an index; one outside the window is not read yet. */
data class ListWindow<T>(
    val total: Int,
    val start: Int,
    val items: List<T>,
    val revision: String,
    val move: ListMove = ListMove(),
) {
    val end: Int get() = start + items.size

    operator fun get(index: Int): T? = items.getOrNull(index - start)
}

fun <T : ListedChannel<T>> ListWindow<T>.indexOf(channelId: String?): Int =
    items.indexOfFirst { it.channel.id == channelId }.let { if (it < 0) -1 else start + it }

fun <T : ListedChannel<T>> ListWindow<T>.find(channelId: String?): T? = items.firstOrNull { it.channel.id == channelId }

data class ListState<T>(
    /** Null until the first page arrives. */
    val window: ListWindow<T>? = null,
    /** The first page, or the rows on screen, are being read. */
    val loading: Boolean = false,
    /** The last read failed. It is tried again by itself; rows already held stay. */
    val failed: Boolean = false,
    /** The server is still reading what is coming up: this search may find more in a moment, and is asked again by itself. */
    val partial: Boolean = false,
)

/**
 * Holds the rows of one channel list around the viewer, so neither memory nor
 * traffic depends on how many channels the list has. The screen says which
 * rows it shows ([look]); what is missing around them is read by place, one
 * page after the other, and rows far from them are let go.
 *
 * Nothing on screen goes away for a read. When the list changes under the
 * viewer (another revision), the row they are on is looked up again and the
 * window moves with it ([ListMove]). An answer goes by the row they are on
 * when it arrives, so one they scrolled away from never pulls them back.
 * Reads name a place, not a cursor, so there is nothing to expire while a
 * guide is left open.
 */
class ChannelPager<T : ListedChannel<T>>(
    private val scope: CoroutineScope,
    /** Laid over each row as it is shown: the profile's own favorite marks. */
    private val dress: (T) -> T = { it },
    private val read: suspend (ListAsk) -> ApiResult<ListPage<T>>,
) {
    /** From less to more: what is out of date. */
    private enum class Refresh {
        /** The rows on screen, in place among the others. */
        Screen,

        /** Every row held is out of date. */
        All,
    }

    private val _state = MutableStateFlow(ListState<T>())
    val state: StateFlow<ListState<T>> = _state.asStateFlow()

    private var held: ListWindow<T>? = null
    private var move = ListMove()

    // The rows on screen, and the one the viewer is on: focused, or first.
    private var first = 0
    private var last = 0
    private var anchor = 0

    private var refresh: Refresh? = null

    /** The refresh whose read is on its way: it is still owed when that read is given up. */
    private var refreshing: Refresh? = null

    /** The channel whose place in the list is asked for. */
    private var seek: String? = null

    /** The channel the viewer was on is no longer in the list: the rows at its place are taken as they are. */
    private var gone: String? = null

    /** The first rows are being read for [goToTop]; the ones on screen stay until they arrive. */
    var startsOver = false
        private set

    /** The rows, and the viewer's own among them, that [goTo] left for a channel this list may not hold. */
    private var left: Pair<ListWindow<T>, Int>? = null
    private var active = false

    /** The one reader. Whatever it read is dropped once it is not this one any more. */
    private var job: Job? = null
    private var partialJob: Job? = null
    private var partial = false
    private var partialReads = 0
    private var failures = 0

    /** The reader waits after a failed read. */
    private var waiting = false

    val screen: IntRange get() = first..last

    /** Shows another list, from its top or, with [around], at that channel when the list holds it. */
    fun open(around: String? = null) = open(around, null)

    private fun open(around: String?, left: Pair<ListWindow<T>, Int>?) {
        stop()
        partialJob?.cancel()
        partial = false
        partialReads = 0
        held = null
        move = ListMove(move.opened + 1)
        showAt(0)
        refresh = null
        gone = null
        startsOver = false
        this.left = left
        seek = around
        failures = 0
        _state.value = ListState(loading = active)
        run()
    }

    /** The screen goes to [row] and still holds as many: it reports its rows again only when they differ. */
    private fun showAt(row: Int) {
        last = row + last - first
        first = row
        anchor = row
    }

    /**
     * Puts the screen at a channel of this list: at once when its row is held, else as [open] does.
     * When the list does not hold the channel, the viewer is back at the row they were on.
     */
    fun goTo(channelId: String) {
        val window = held
        val row = window?.indexOf(channelId) ?: -1
        if (row >= 0) return standOn(row)
        // Off screen, one can follow another before the list is read: the row left first still counts.
        open(channelId, window?.let { it to anchor } ?: left)
    }

    /**
     * Puts the screen at the first row. A list on screen glides there ([ListMove.glide]), once the rows it
     * needs are read; the answer says whether it does. One off screen opens there. What is on its way was
     * asked for another place, so it is dropped. [stale] as in [look].
     */
    fun goToTop(stale: Boolean = false): Boolean {
        val window = held
        val readsFirst = stale || startsOver || window != null && window.start > 0
        if (window == null || !active && readsFirst) {
            open()
            return false
        }
        stop()
        seek = null
        gone = null
        if (readsFirst) {
            startsOver = true
            owe(Refresh.All)
            run()
        } else standOn(0, glide = active)
        return active
    }

    /** The screen opens again on [row], which is held. */
    private fun standOn(row: Int, glide: Boolean = false) {
        startsOver = false
        move = ListMove(move.opened + 1, row, glide)
        showAt(row)
        redraw()
        run()
    }

    /**
     * The screen shows the rows [first] to [last]; the viewer is on [anchor].
     * [stale] when it shows something else of them than was read, such as
     * other hours: what is on its way is then not waited for.
     */
    fun look(first: Int, last: Int, anchor: Int = first, stale: Boolean = false) {
        this.first = first
        this.last = maxOf(first, last)
        this.anchor = anchor
        // The viewer goes on over rows that could not be read: they are tried soon, though not at every row.
        if (waiting) failures = 1
        if (stale) {
            stop()
            owe(Refresh.All)
        }
        run()
    }

    /** While a list is off screen nothing is read for it. Back on screen, its rows are read again where they were. */
    fun setActive(value: Boolean) {
        if (active == value) return
        active = value
        if (value && held != null) owe(Refresh.All)
        if (value && waiting) stop()
        run()
    }

    /** The rows are out of date: they are read again where the viewer is, and stay until the new ones arrive. */
    fun refresh() {
        owe(Refresh.All)
        // The server just said so: it can be reached.
        if (waiting) stop()
        run()
    }

    /** Only what is on screen is out of date. */
    fun refreshScreen() {
        owe(Refresh.Screen)
        run()
    }

    private fun owe(kind: Refresh?) {
        refresh = listOfNotNull(refresh, kind).maxOrNull()
    }

    /** Try again now: what waits after a failure, or hangs on a connection that is gone, starts over. */
    fun retry() {
        stop()
        failures = 0
        run()
    }

    /** The marks laid over the rows changed. */
    fun redraw() = publish(_state.value.loading, _state.value.failed)

    private fun stop() {
        job?.cancel()
        job = null
        waiting = false
        owe(refreshing)
        refreshing = null
    }

    private fun run() {
        if (!active || job?.isActive == true) return
        // On the main thread a launch runs at once, and with it whoever watches the state. They
        // must find this reader here, or they start a second one that nothing can stop.
        scope.launch(start = CoroutineStart.LAZY) { readWhatIsMissing() }.also { job = it }.start()
    }

    private suspend fun readWhatIsMissing() {
        while (active) {
            val ask = nextAsk() ?: break
            val kind = refresh
            refresh = null
            refreshing = kind
            show(loading = held == null || kind == Refresh.All, failed = failures > 0 && held == null)
            val answer = readFull(ask)
            currentCoroutineContext().ensureActive()
            refreshing = null
            when {
                answer is ApiResult.Success -> {
                    failures = 0
                    // Rows that are held say more than an answer without any.
                    if (!answer.data.isUnread || (held?.total ?: 0) == 0) take(ask, kind, answer.data)
                    // This list is read for hours: each check that is not finished gets its own time.
                    if (answer.data.byKind && !answer.data.partial) partialReads = 0
                    partial = answer.data.partial && partialReads < PARTIAL_READS
                    if (partial) refreshSoon()
                    show(loading = false, failed = false)
                }
                ask.around != null && answer.isTvNotFound() -> {
                    seek = null
                    val before = left.also { left = null }
                    // Opened at a channel the list does not hold: its top is read next, or what the viewer left.
                    if (before != null) {
                        held = before.first
                        owe(Refresh.All)
                        standOn(before.second)
                    } else if (held != null) {
                        gone = ask.around
                        owe(Refresh.All)
                    }
                }
                else -> {
                    owe(kind)
                    // The viewer is told, instead of left where they asked to go away from.
                    if (startsOver) startOver(null)
                    show(loading = false, failed = true)
                    waitAfterFailure()
                }
            }
        }
    }

    /** Whoever watches the state may open another list as they are told: this reader is done then. */
    private suspend fun show(loading: Boolean, failed: Boolean) {
        publish(loading, failed)
        currentCoroutineContext().ensureActive()
    }

    /** Longer after each failure in a row, in steps so that [look] can shorten it. */
    private suspend fun waitAfterFailure() {
        failures += 1
        waiting = true
        var waitedMs = 0L
        while (waitedMs < minOf(RETRY_MS shl minOf(failures - 1, 4), MAX_RETRY_MS)) {
            delay(RETRY_MS)
            waitedMs += RETRY_MS
        }
        waiting = false
    }

    private fun refreshSoon() {
        if (partialJob?.isActive == true) return
        partialReads += 1
        partialJob = scope.launch {
            delay(PARTIAL_WAIT_MS)
            partialJob = null
            refresh()
        }
    }

    /** The list on screen goes on with [rows], its first ones, or with none while they cannot be read. */
    private fun startOver(rows: ListWindow<T>?) {
        startsOver = false
        held = rows
        move = ListMove(move.opened + 1, 0, glide = true)
        showAt(0)
    }

    private fun nextAsk(): ListAsk? {
        if (startsOver) return ListAsk(0, LIST_PAGE)
        seek?.let { return ListAsk(0, LIST_PAGE, it) }
        val window = held ?: return ListAsk(0, LIST_PAGE)
        val lastRow = (window.total - 1).coerceAtLeast(0)
        val from = first.coerceIn(0, lastRow)
        val to = last.coerceIn(from, lastRow)
        val shown = to - from + 1
        val lead = ((LIST_PAGE - shown) / 2).coerceIn(0, LIST_AHEAD)
        when (refresh) {
            Refresh.All -> return ListAsk((from - lead).coerceAtLeast(0), LIST_PAGE)
            Refresh.Screen -> return ListAsk(from, shown.coerceAtMost(LIST_PAGE))
            null -> Unit
        }
        if (window.total == 0) return null
        val ahead = maxOf(LIST_AHEAD, shown)
        return when {
            // Far from what is held, as after a long fling: only the rows there matter.
            from > window.end + LIST_PAGE || to < window.start - LIST_PAGE ->
                ListAsk((from - lead).coerceAtLeast(0), LIST_PAGE)
            to + ahead >= window.end && window.end < window.total ->
                ListAsk(window.end, minOf(LIST_PAGE, window.total - window.end))
            from - ahead < window.start && window.start > 0 -> {
                val offset = (window.start - LIST_PAGE).coerceAtLeast(0)
                ListAsk(offset, window.start - offset)
            }
            else -> null
        }
    }

    /** A page can hold fewer rows than asked: the rest is read, so that pages meet without a hole. */
    private suspend fun readFull(ask: ListAsk): ApiResult<ListPage<T>> {
        var page = when (val answer = read(ask)) {
            is ApiResult.Success -> answer.data
            else -> return answer
        }
        if (ask.around != null) return ApiResult.Success(page)
        while (page.items.size < ask.limit && page.offset + page.items.size < page.total) {
            val rest = when (val answer = read(ListAsk(page.offset + page.items.size, ask.limit - page.items.size))) {
                is ApiResult.Success -> answer.data
                else -> return answer
            }
            // The list changed between the two; the next read starts from what is true now.
            if (rest.revision != page.revision || rest.items.isEmpty()) {
                return ApiResult.Error(0, "list_changed", "The channel list changed while it was read.")
            }
            page = page.copy(items = page.items + rest.items)
        }
        return ApiResult.Success(page)
    }

    private fun take(ask: ListAsk, kind: Refresh?, page: ListPage<T>) {
        val window = held
        seek = null
        left = null
        if (startsOver) return startOver(page.window())
        if (window == null) {
            // Just opened: the screen goes to the channel asked for, or to the top.
            val row = ask.around?.let { page.indexOf(it) }?.takeIf { it >= 0 } ?: 0
            hold(page.window())
            showAt(row)
            move = move.copy(by = row)
            return
        }
        if (page.revision == window.revision && kind != Refresh.All) {
            hold(window.join(page))
            return
        }
        // The list, or the hours a guide shows of it, changed. The viewer stays on the channel
        // they are on by now, or at their row when that is not read yet or its channel is gone.
        val id = window[anchor]?.channel?.id
        val index = if (id == null || id == gone) anchor else page.indexOf(id)
        if (index < 0 && id != ask.around) {
            seek = id
            owe(kind)
            return
        }
        gone = null
        hold(page.window())
        if (index >= 0) moveBy(index - anchor)
    }

    private fun ListPage<T>.indexOf(channelId: String): Int =
        items.indexOfFirst { it.channel.id == channelId }.let { if (it < 0) -1 else offset + it }

    // A page past the end of a list that got shorter holds nothing; the rows before the end are read next.
    private fun ListPage<T>.window() = ListWindow(total, if (items.isEmpty()) minOf(offset, total) else offset, items, revision)

    private fun ListWindow<T>.join(page: ListPage<T>): ListWindow<T> {
        val pageEnd = page.offset + page.items.size
        if (page.offset > end || pageEnd < start) return page.window()
        val before = items.take((page.offset - start).coerceAtLeast(0))
        val after = items.drop((pageEnd - start).coerceAtLeast(0))
        return copy(total = page.total, start = minOf(start, page.offset), items = before + page.items + after)
    }

    private fun hold(window: ListWindow<T>) {
        val extra = window.items.size - LIST_HELD
        held = if (extra <= 0) window else {
            val from = ((first + last) / 2 - LIST_HELD / 2 - window.start).coerceIn(0, extra)
            window.copy(start = window.start + from, items = window.items.subList(from, from + LIST_HELD).toList())
        }
    }

    private fun moveBy(rows: Int) {
        if (rows == 0) return
        first += rows
        last += rows
        anchor += rows
        move = move.copy(by = move.by + rows)
    }

    private fun publish(loading: Boolean, failed: Boolean) {
        _state.value = ListState(
            held?.let { it.copy(items = it.items.map(dress), move = move) }, loading, failed, partial,
        )
    }

    private companion object {
        const val RETRY_MS = 2_000L
        const val MAX_RETRY_MS = 30_000L
        const val PARTIAL_WAIT_MS = 1_500L

        /** Half a minute of asking again. By then the search shows what it has. */
        const val PARTIAL_READS = 20
    }
}

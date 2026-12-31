package org.siloserver.silo.livetv

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.map

/**
 * A list of channels with what each has on: the On Now cards, and the
 * channels under the player. It holds the rows around the viewer
 * ([ChannelPager]) and reads those on screen again when one of their programs
 * ends, so an open list costs a few rows now and then and not the lineup.
 */
class OnNowList(
    private val store: LiveTvStore,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val read: suspend (ListFilter, ListAsk) -> ApiResult<ListAnswer<OnNowEntry>>,
) {
    private var filter = ListFilter()
    private val pager = ChannelPager<OnNowEntry>(scope, { it.withChannel(store.withFavorites(it.channel, it.readStamp)) }) { ask ->
        read(filter, ask).map { answer ->
            _utcOffsets.value = _utcOffsets.value.plus(answer.utcOffsets)
            answer.page
        }
    }
    val state: StateFlow<ListState<OnNowEntry>> = pager.state

    private val _utcOffsets = MutableStateFlow(TvUtcOffsets.None)
    val utcOffsets: StateFlow<TvUtcOffsets> = _utcOffsets.asStateFlow()

    private var active = false
    private var changeJob: Job? = null
    private var kindJob: Job? = null

    /** When the rows on screen were last read because a program ended, and which rows those were. */
    private var lastChangeRead: Pair<IntRange, Long>? = null

    init {
        scope.launch { store.favoriteMarks.collect { pager.redraw() } }
        // The programs or channels changed: the rows are read again in place.
        scope.launch { store.guideReloads.collect { pager.refresh() } }
        scope.launch {
            store.clockSteps.collect {
                // The time of the last read is by the clock before.
                lastChangeRead = null
                pager.refresh()
            }
        }
        scope.launch { store.networkReturns.collect { pager.retry() } }
        scope.launch { pager.state.collect { scheduleChangeRead() } }
    }

    /** Shows the channels [filter] keeps from the top, or at the channel [around] when it keeps that one. */
    fun open(filter: ListFilter, around: String? = null) {
        this.filter = filter
        _utcOffsets.value = TvUtcOffsets.None
        pager.open(around)
        followKind()
    }

    /** Puts the screen at [channelId] when this list holds it. */
    fun goTo(channelId: String) = pager.goTo(channelId)

    fun look(first: Int, last: Int, anchor: Int = first) {
        pager.look(first, last, anchor)
        scheduleChangeRead()
    }

    fun setActive(value: Boolean) {
        if (active == value) return
        active = value
        // Coming back reads the rows on screen, also those whose program ended meanwhile.
        if (value) lastChangeRead = pager.screen to now()
        pager.setActive(value)
        if (value) scheduleChangeRead() else changeJob?.cancel()
        followKind()
    }

    /**
     * A channel joins a list of one type when its next program starts, which
     * no row on screen can tell. So the clock reads such a list again.
     */
    private fun followKind() {
        kindJob?.cancel()
        if (!active || filter.kind == null) return
        kindJob = scope.launch {
            while (true) {
                delay(KIND_FRESH_MS)
                pager.refresh()
            }
        }
    }

    fun retry() = pager.retry()

    private fun scheduleChangeRead() {
        changeJob?.cancel()
        if (!active) return
        val window = state.value.window ?: return
        val shown = pager.screen
        val changeMs = shown.mapNotNull { window[it] }.earliestChangeMs() ?: return
        // Known before it runs, or one that is due at once would hide the next one, which its read schedules.
        scope.launch(start = CoroutineStart.LAZY) {
            while (true) {
                val untilChange = changeMs + CHANGE_SLACK_MS - store.serverNow()
                // A channel of clips a few seconds long lags by the floor instead of
                // being read without rest. Rows just scrolled to are read sooner.
                val floor = lastChangeRead?.let { (rows, atMs) ->
                    atMs + (if (rows == shown) SAME_ROWS_FLOOR_MS else NEW_ROWS_FLOOR_MS) - now()
                } ?: 0L
                val wait = maxOf(untilChange, floor)
                if (wait <= 0) break
                // A delay does not count the time a device sleeps.
                delay(minOf(wait, 30_000L))
            }
            lastChangeRead = shown to now()
            pager.refreshScreen()
        }.also { changeJob = it }.start()
    }

    private companion object {
        /** Past the end of a program by this much, the server's clock has crossed it too. */
        const val CHANGE_SLACK_MS = 1_000L
        const val SAME_ROWS_FLOOR_MS = 20_000L
        const val NEW_ROWS_FLOOR_MS = 2_000L
        const val KIND_FRESH_MS = 30_000L
    }
}

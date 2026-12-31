package org.siloserver.silo.livetv

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.isTvNotFound

/**
 * The channels the profile watched last on this device, newest first. Only ids
 * are kept: what a channel is called and shows is read again each time.
 */
interface RecentChannelIds {
    fun load(): List<String>

    fun save(ids: List<String>)
}

/** The newest first, without repeats, and no more than are worth keeping. */
fun withRecentChannel(ids: List<String>, channelId: String): List<String> =
    (listOf(channelId) + ids.filter { it != channelId }).take(RECENT_KEPT)

private const val RECENT_KEPT = 20

/** The two rows of channels under the player's buttons. */
class PlayerRows(
    private val store: LiveTvStore,
    private val recentIds: RecentChannelIds,
    private val scope: CoroutineScope,
) {
    /** The part of the lineup a channel belongs to. */
    sealed interface Scope {
        val name: String

        data class Group(override val name: String) : Scope
        data class Collection(val id: String, override val name: String) : Scope
    }

    /** The channels around the one playing, in the list's own order. */
    data class Neighbours(val scope: Scope, val items: List<OnNowEntry>, val hasEarlier: Boolean, val hasLater: Boolean)

    data class State(val recent: List<OnNowEntry> = emptyList(), val neighbours: Neighbours? = null)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** What each recent channel shows, good until its program ends. */
    private val known = HashMap<String, OnNowEntry>()
    /** The channel the neighbours were read for, and until when they hold. */
    private var around: Pair<String, Long>? = null
    private var lineup: TvLineup? = null
    private var reading: Job? = null

    /** [channelId] shows a picture: it is the newest from now on. */
    fun watched(channelId: String) {
        val before = recentIds.load()
        if (before.firstOrNull() != channelId) recentIds.save(withRecentChannel(before, channelId))
    }

    /** Whether a list of the recent channels is worth offering, without reading any of them. */
    val hasRecent: Boolean get() = recentIds.load().isNotEmpty()

    /** Every recent channel that can be watched now, for a list. Null when none could be read. */
    suspend fun allRecent(): List<OnNowEntry>? {
        val ids = recentIds.load()
        val read = coroutineScope { ids.map { async { entry(it) } }.awaitAll() }.filterNotNull()
        return read.takeIf { ids.isEmpty() || it.isNotEmpty() }
    }

    /** Takes a channel out of the recent ones. The next one takes its place at the end of the row. */
    fun removeRecent(id: String, playing: TvChannel) {
        recentIds.save(recentIds.load().filter { it != id })
        _state.update { held -> held.copy(recent = held.recent.filter { it.channel.id != id }) }
        refresh(playing)
    }

    /** Reads both rows for the channel that plays, where they are out of date. */
    fun refresh(playing: TvChannel) {
        // What was read can hold channels the profile no longer has.
        store.lineup.value.let { now ->
            if (lineup !== now) {
                lineup = now
                known.clear()
                around = null
            }
        }
        // The one playing leaves the row at once, not when the answer is here.
        val held = _state.value
        val neighbours = held.neighbours?.takeIf { row -> row.items.any { it.channel.id == playing.id } }
        // The row that goes has to be read again for the channel it was around.
        if (held.neighbours != null && neighbours == null) around = null
        _state.value = State(held.recent.filter { it.channel.id != playing.id }, neighbours)
        reading?.cancel()
        reading = scope.launch {
            launch { readRecent(playing.id) }
            launch { readNeighbours(playing) }
        }
    }

    fun reset() {
        reading?.cancel()
        reading = null
        around = null
        known.clear()
        _state.value = State()
    }

    private var failed = false

    private suspend fun readRecent(playing: String) {
        val ids = recentIds.load().filter { it != playing }
        val found = mutableListOf<OnNowEntry>()
        var rest = ids
        failed = false
        while (found.size < RECENT_SHOWN && rest.isNotEmpty()) {
            val batch = rest.take(RECENT_SHOWN - found.size)
            rest = rest.drop(batch.size)
            found += coroutineScope { batch.map { async { entry(it) } }.awaitAll() }.filterNotNull()
        }
        // A failed read must not empty the row.
        if (!failed || found.isNotEmpty()) _state.update { it.copy(recent = found) }
    }

    /** One the profile can't watch now is left out, and comes back when it can. */
    private suspend fun entry(id: String): OnNowEntry? {
        val held = known[id]
        val until = held?.changesAtMs
        if (held != null && until != null && until > store.serverNow()) return held
        return when (val answer = store.onNow(id)) {
            is ApiResult.Success -> answer.data.items.firstOrNull { it.channel.id == id && !it.channel.cannotPlay }
                .also { if (it == null) known.remove(id) else known[id] = it }
            // A failed read says nothing about the channel.
            else -> if (answer.isTvNotFound()) null.also { known.remove(id) } else held.also { failed = true }
        }
    }

    private suspend fun readNeighbours(playing: TvChannel) {
        val (heldFor, until) = around ?: (null to 0L)
        if (heldFor == playing.id && store.serverNow() < until) return
        // A scheduled channel has no group, so it goes by the first collection that holds it.
        val scope = playing.group?.takeIf { it.isNotBlank() }?.let { Scope.Group(it) }
            ?: store.lineup.value.collections.firstOrNull { playing.id in it.channelIds }?.let { Scope.Collection(it.id, it.name) }
        if (scope == null) return _state.update { it.copy(neighbours = null) }
        val filter = when (scope) {
            is Scope.Group -> ListFilter(group = scope.name)
            is Scope.Collection -> ListFilter(collectionId = scope.id)
        }
        val answer = store.onNow(filter, ListAsk(0, PAGE, around = playing.id), null)
        if (answer !is ApiResult.Success) return
        val page = answer.data.page
        val now = store.serverNow()
        val index = page.items.indexOfFirst { it.channel.id == playing.id }
        val row = if (index < 0) null else {
            val from = (index - REACH).coerceAtLeast(0)
            val to = (index + REACH).coerceAtMost(page.items.lastIndex)
            Neighbours(
                scope = scope,
                items = page.items.subList(from, to + 1).toList(),
                hasEarlier = page.offset + from > 0,
                hasLater = page.offset + to + 1 < page.total,
            ).takeIf { it.items.size > 1 }
        }
        around = playing.id to minOf(
            row?.items?.mapNotNull { it.changesAtMs }?.filter { it > now }?.minOrNull() ?: Long.MAX_VALUE,
            now + NEIGHBOURS_FRESH_MS,
        )
        _state.update { it.copy(neighbours = row) }
    }

    private companion object {
        /** How many recent channels the row shows, and how many stand on either side of the one playing. */
        const val RECENT_SHOWN = 7
        const val REACH = 10
        const val PAGE = 50

        /** They hold until the first program in them ends, and at most this long. */
        const val NEIGHBOURS_FRESH_MS = 10 * 60_000L
    }
}

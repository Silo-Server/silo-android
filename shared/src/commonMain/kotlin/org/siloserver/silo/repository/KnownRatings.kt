package org.siloserver.silo.repository

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.siloserver.silo.model.catalog.ItemDetail

/**
 * The newest rating the server is known to have for each title rated since the
 * app started. An answer to a request that began before a rating was saved
 * still carries the old one, and may not bring it back. Kept for one identity
 * generation: a newer one starts empty.
 */
internal class KnownRatings {
    private data class Known(val rating: Int?, val at: Long)

    private data class State(val generation: Long = 0, val clock: Long = 0, val titles: Map<String, Known> = emptyMap())

    private val state = MutableStateFlow(State())

    /** Counts saves. Take it before asking the server for a title, and pass it to [answered]. */
    fun now(): Long = state.value.clock

    /** The server accepted [rating] just now. */
    fun saved(itemId: String, rating: Int?, generation: Long) = edit(generation) {
        it.copy(clock = it.clock + 1, titles = it.titles + (itemId to Known(rating, it.clock + 1)))
    }

    /** The server answered a request made at [askedAt] with [rating], which counts unless one was saved since. */
    fun answered(itemId: String, rating: Int?, askedAt: Long, generation: Long) = edit(generation) {
        val known = it.titles[itemId]
        if (known == null || known.at > askedAt) it
        else it.copy(titles = it.titles + (itemId to Known(rating, askedAt)))
    }

    /** An answer or offline copy, with the newest rating known in place of its own. */
    fun newest(itemId: String, detail: ItemDetail, generation: Long): ItemDetail {
        val known = state.value.takeIf { it.generation == generation }?.titles?.get(itemId) ?: return detail
        return detail.copy(userRating = known.rating)
    }

    private fun edit(generation: Long, change: (State) -> State) = state.update {
        when {
            generation < it.generation -> it
            generation > it.generation -> change(State(generation, it.clock))
            else -> change(it)
        }
    }
}

package org.siloserver.silo.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.launch
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorTextOrNull
import org.siloserver.silo.model.catalog.RatingScore
import org.siloserver.silo.network.ApiResult

/**
 * The viewer's own ratings of movies and series, shared by every title page.
 *
 * A choice shows at once. One write per title runs at a time; a choice made
 * meanwhile waits, and only the newest is sent. A write that fails puts back
 * the last rating the server reported or accepted. Leaving a page is what
 * saves on the phone, so writes run in [scope] rather than the page's, and a
 * page opened during one shows the new rating. Everything here belongs to one
 * account and profile and is dropped when that changes.
 */
class TitleRatings(
    private val personalData: PersonalDataRepository,
    private val catalog: CatalogRepository,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    /** Why the last change was not saved. Each failure is its own instance, so a page shows it once. */
    class Failure internal constructor(
        /** The server's reason for refusing it; null when it gave none. */
        val reason: UiText?,
    )

    /** [score] is 1 to 10, null when unrated or not read yet; the server hasn't accepted it while [isSaving]. */
    data class Rating(val score: Int? = null, val isSaving: Boolean = false, val failure: Failure? = null)

    /**
     * The account and profile a choice is made under. Take it with [owner] when
     * the viewer starts to rate, not when the rating is saved: closing a page
     * can save, and switching profile closes pages.
     */
    class Owner internal constructor(internal val generation: Long)

    /** Take one with [beginRead] before fetching a title, and pass it to [read]. */
    class ReadStamp internal constructor(internal val generation: Long, internal val clock: Long)

    private data class Title(
        val shown: Int? = null,
        /** The last rating the server reported or accepted. */
        val confirmed: Int? = null,
        val sending: Boolean = false,
        /** [Ratings.clock] when the viewer or the server last changed this rating. */
        val changedAt: Long = 0,
        val failure: Failure? = null,
    )

    private data class Ratings(val generation: Long, val clock: Long = 0, val titles: Map<String, Title> = emptyMap())

    private val identity = personalData.memberships.generation
    private val ratings = MutableStateFlow(Ratings(identity.value))

    fun rating(itemId: String): Flow<Rating> = combine(ratings, identity) { all, generation ->
        all.titles[itemId]?.takeIf { all.generation == generation }?.let { Rating(it.shown, it.sending, it.failure) } ?: Rating()
    }.distinctUntilChanged()

    fun owner(): Owner = Owner(identity.value)

    fun beginRead(): ReadStamp = ReadStamp(identity.value, ratings.value.clock)

    /** The rating in a title the server just answered with. Ignored when it may be older than a change. */
    fun read(itemId: String, stamp: ReadStamp, rating: Int?) {
        edit(stamp.generation, itemId) { title, _ ->
            if (title != null && (title.sending || title.changedAt > stamp.clock)) title
            else (title ?: Title()).copy(shown = rating, confirmed = rating)
        }
    }

    /** The rating in a title's offline copy: only for a title nothing newer is known about. */
    fun readCached(itemId: String, rating: Int?) {
        edit(identity.value, itemId) { title, _ -> title ?: Title(shown = rating, confirmed = rating) }
    }

    /** [owner] rates a title [score] (1 to 10), or removes the rating with null. Dropped once someone else is active. */
    fun rate(itemId: String, score: Int?, owner: Owner) {
        val generation = owner.generation
        if (generation != identity.value) return
        val before = edit(generation, itemId) { title, now ->
            (title ?: Title()).copy(shown = RatingScore.of(score).serverValue, sending = true, changedAt = now, failure = null)
        }
        // A write already running picks the new choice up when it ends.
        if (before?.sending != true) scope.launch { send(itemId, generation) }
    }

    /** [failure] was shown. */
    fun dismissFailure(itemId: String, failure: Failure) {
        edit(identity.value, itemId) { title, _ -> if (title?.failure === failure) title.copy(failure = null) else title }
    }

    private suspend fun send(itemId: String, generation: Long) {
        while (true) {
            // Ends in the same step that finds nothing left to save, so a choice made meanwhile is never left unsent.
            val title = edit(generation, itemId) { title, _ ->
                if (title?.shown == title?.confirmed) title?.copy(sending = false) else title
            } ?: return
            val rating = title.shown
            if (rating == title.confirmed) return
            val result = write(itemId, rating, generation)
            if (result !is ApiResult.Success) {
                // Only a refusal has words a viewer can use; an outage or a server fault doesn't name the rating.
                val reason = (result as? ApiResult.Error)?.takeIf { it.code in 400..499 }?.errorTextOrNull()
                edit(generation, itemId) { current, now ->
                    current?.copy(shown = current.confirmed, sending = false, changedAt = now, failure = Failure(reason))
                }
                return
            }
            edit(generation, itemId) { current, now -> current?.copy(confirmed = rating, changedAt = now) }
        }
    }

    /** Null when storage or the client threw, which must not take the app down with this scope. */
    private suspend fun write(itemId: String, rating: Int?, generation: Long): ApiResult<Unit>? = try {
        personalData.performPersonalWrite(personalData.beginRating(itemId, rating, generation)).also {
            if (it is ApiResult.Success) keepOfflineCopy(itemId, rating, generation)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /** The server has the rating, so a copy that can't be written only waits for the next load. */
    private suspend fun keepOfflineCopy(itemId: String, rating: Int?, generation: Long) {
        try {
            catalog.recordUserRating(itemId, rating, generation)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /**
     * Applies [change] to a title of [generation] and returns the title as it
     * was. Nothing changes, and the answer is null, once another account or
     * profile is active.
     */
    private fun edit(generation: Long, itemId: String, change: (title: Title?, now: Long) -> Title?): Title? {
        val before = ratings.getAndUpdate { all ->
            if (generation != identity.value) return@getAndUpdate all
            val current = if (all.generation == generation) all else Ratings(generation, all.clock)
            val now = current.clock + 1
            val changed = change(current.titles[itemId], now) ?: return@getAndUpdate current
            current.copy(
                clock = if (changed.changedAt == now) now else current.clock,
                titles = current.titles + (itemId to changed),
            )
        }
        return before.titles[itemId].takeIf { before.generation == generation && generation == identity.value }
    }
}

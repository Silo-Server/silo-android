package org.siloserver.silo.audiobook

import org.siloserver.silo.model.catalog.LeafItemUserData
import org.siloserver.silo.network.api.ProgressSince
import org.siloserver.silo.network.api.ServerProgress
import org.siloserver.silo.repository.port.LocalPlaybackProgress
import org.siloserver.silo.viewmodel.withLocalProgress
import kotlin.math.abs

/** Places in a book this close (seconds) are the same one. */
const val SAME_BOOK_PLACE_SECONDS = 1.0

/** The end of a book, as the detail pages count it. */
private const val BOOK_END_SECONDS = 5.0

/**
 * Where a book stands: its user data with the newest place in it.
 * [detailHasIt]: the book's detail shows this device's place, or the newer one
 * that won. The progress record alone doesn't count: the detail is what is kept
 * for offline, and an older one must not win there.
 */
internal data class BookPlace(val userData: LeafItemUserData?, val detailHasIt: Boolean = false)

/**
 * The newest place in a book: this device's last one, or the server's.
 *
 * [detail] is the user data that came with the book. It was read before this
 * place, which may have reached the server since, so the server's progress
 * record speaks for it whenever there is one. [readSaved] reads that, only when
 * it can matter, and gives null when it can't be read.
 *
 * That the server acknowledged a place doesn't mean it kept it: it drops places
 * near a book's start and end, by limits an administrator sets. So a missing
 * place only means that the progress was cleared once this device has seen the
 * server with it. Until then the place stays, because losing one is worse than
 * bringing back one that was cleared elsewhere.
 */
internal suspend fun LocalPlaybackProgress.newestAgainst(
    detail: LeafItemUserData?,
    readSaved: suspend () -> ProgressSince?,
): BookPlace {
    val ours = BookPlace(over(detail))
    if (isSamePlaceAs(detail)) return BookPlace(detail, detailHasIt = true)
    if (!seenOnServer && detail.place() == null && detail?.played != true) {
        // A finish the server accepted leaves no place to lose.
        return if (acknowledged && isAtEnd()) BookPlace(detail) else ours
    }

    val saved = readSaved()
    val record = saved?.record
    val answer = if (record != null) detail.with(record) else detail
    val answerPlace = answer.place()
    val sampledAtSecond = sampledAtMs / 1000
    return when {
        seenOnServer || isSamePlaceAs(answer) -> BookPlace(answer)
        saved?.clocksAgree == true -> when {
            record == null || record.savedAtSecond < sampledAtSecond -> ours
            // Finished in that same second: it was this very place that finished it.
            record.savedAtSecond == sampledAtSecond && answerPlace == null -> ours
            else -> BookPlace(answer, detailHasIt = detail.showsPlaceOf(answer))
        }
        // From here nobody can say which is newer.
        answerPlace == null -> ours
        acknowledged && record != null -> BookPlace(answer)
        !acknowledged && record == null -> ours
        else -> if (positionSeconds > answerPlace) ours else BookPlace(answer)
    }
}

/**
 * The newest place against a [stored] detail, when the server can't be asked.
 * One that never showed this device's place is older than it, also when this
 * place is further back.
 */
internal fun LocalPlaybackProgress.newestAgainstStored(stored: LeafItemUserData?): LeafItemUserData? =
    if (seenOnServer) stored else over(stored)

private fun LocalPlaybackProgress.over(detail: LeafItemUserData?): LeafItemUserData =
    (detail ?: LeafItemUserData()).withLocalProgress(this)

/** A finished book has no place: the server drops the one at its end. */
private fun LocalPlaybackProgress.isSamePlaceAs(server: LeafItemUserData?): Boolean =
    server.place()?.let { abs(it - positionSeconds) < SAME_BOOK_PLACE_SECONDS }
        ?: (server?.played == true && isAtEnd())

private fun LocalPlaybackProgress.isAtEnd(): Boolean =
    durationSeconds != null && positionSeconds >= durationSeconds - BOOK_END_SECONDS

private fun LeafItemUserData?.showsPlaceOf(answer: LeafItemUserData?): Boolean {
    val place = place()
    val answerPlace = answer.place()
    if (place == null || answerPlace == null) return place == answerPlace && this?.played == answer?.played
    return abs(place - answerPlace) < SAME_BOOK_PLACE_SECONDS
}

private fun LeafItemUserData?.place(): Double? = this?.positionSeconds?.takeIf { it > 0.0 }

private fun LeafItemUserData?.with(record: ServerProgress): LeafItemUserData = (this ?: LeafItemUserData()).copy(
    played = record.completed,
    isInProgress = record.positionSeconds > 0.0,
    positionSeconds = record.positionSeconds,
)

package org.siloserver.silo.viewmodel

import org.siloserver.silo.model.catalog.isAudiobookItemType
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.isBookLikeItemType
import org.siloserver.silo.repository.port.UserItemStatePort
import org.siloserver.silo.repository.port.isNewerPlace
import org.siloserver.silo.repository.port.LocalReading
import org.siloserver.silo.model.book.BookCard
import org.siloserver.silo.model.book.openTarget
import org.siloserver.silo.model.book.stateId
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.LeafItemUserData
import org.siloserver.silo.model.catalog.withLastPlayedFile
import org.siloserver.silo.model.catalog.MediaItemUserState
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.repository.port.LocalContentState
import org.siloserver.silo.repository.port.LocalPlaybackProgress

/** [readAtMs] is when the read that returned [sections] started; see [withLocalContentState]. */
fun applyLocalStateOverlay(
    sections: List<ResolvedSection>,
    contentStates: Map<String, LocalContentState>,
    progressStates: Map<String, LocalPlaybackProgress>,
    readAtMs: Long,
    readingStates: Map<String, LocalReading> = emptyMap(),
): List<ResolvedSection> {
    if (contentStates.isEmpty() && progressStates.isEmpty() && readingStates.isEmpty()) return sections
    return sections.map { section ->
        section.copy(
            items = section.items.map { item ->
                item.withLocalContentState(item.localContentState(contentStates), readAtMs)
                    .withLocalPlace(progressStates, readingStates)
            },
        )
    }
}

/**
 * The books on these library rows where this device last left them. Home lays
 * everything it knows over its rows instead, with [applyLocalStateOverlay].
 */
suspend fun UserItemStatePort.withLocalBookPlaces(sections: List<ResolvedSection>): List<ResolvedSection> {
    val ids = sections.flatMap { it.items }.filter { it.isBookCard }.flatMap { it.placeIds() }.distinct()
    if (ids.isEmpty()) return sections
    return applyLocalStateOverlay(
        sections, emptyMap(), localPlaybackProgressForContent(ids), readAtMs = 0L, waitingEbookPlaces(ids),
    )
}

/**
 * Catalog cards with the marks and favorites this device has saved since the
 * read that started at [readAtMs], and the books where it last left them.
 */
suspend fun UserItemStatePort.withLocalState(items: List<BrowseItem>, readAtMs: Long): List<BrowseItem> {
    if (items.isEmpty()) return items
    val marks = localContentStates(items.map { it.contentId }.distinct())
    val books = items.filter { it.isBookCard }.flatMap { it.placeIds() }.distinct()
    val progress = if (books.isEmpty()) emptyMap() else localPlaybackProgressForContent(books)
    val reading = if (books.isEmpty()) emptyMap() else waitingEbookPlaces(books)
    return items.map { item ->
        val marked = marks[item.contentId]?.let { item.copy(userState = item.userState.withLocalContentState(it, readAtMs)) } ?: item
        if (marked.isBookCard) marked.withLocalPlace(progress, reading) else marked
    }
}

/** Every ID this card's local state can be kept under; see model/book/BookIds.kt. */
fun SectionItem.localStateIds(): List<String> = (listOf(contentId, stateId) + placeIds()).distinct()

/** A place belongs to what opens: for a book, its edition, and the audiobook beside an ebook. */
private fun SectionItem.placeIds(): List<String> = listOfNotNull(openTarget?.contentId ?: contentId, book?.audiobook?.contentId)
private fun BrowseItem.placeIds(): List<String> = listOfNotNull(openTarget?.contentId ?: contentId, book?.audiobook?.contentId)

private val SectionItem.isBookCard: Boolean get() = book != null || isAudiobookItemType(type) || isBookLikeItemType(type)
private val BrowseItem.isBookCard: Boolean get() = book != null || isAudiobookItemType(type) || isBookLikeItemType(type)

/** The watched mark of the card itself, and the favorite of the title it stands for. */
private fun SectionItem.localContentState(states: Map<String, LocalContentState>): LocalContentState? {
    val own = states[contentId]
    if (stateId == contentId) return own
    val title = states[stateId]
    return if (own == null) title?.copy(watched = null) else own.copy(favorite = title?.favorite)
}

/** How far a card says someone is. A book's card says it on [book]; an ebook's own card as a share of a duration of 1. */
private data class CardPlace(val positionSeconds: Double?, val durationSeconds: Double?, val book: BookCard?)

private fun SectionItem.withLocalPlace(progress: Map<String, LocalPlaybackProgress>, reading: Map<String, LocalReading>): SectionItem {
    if (!isBookCard) return applyLocalPlaybackProgress(this, progress[contentId])
    val place = CardPlace(positionSeconds, durationSeconds, book).withLocal(placeIds(), progressUpdatedAt, userState?.played == true, progress, reading)
    return copy(positionSeconds = place.positionSeconds, durationSeconds = place.durationSeconds, book = place.book)
}

private fun BrowseItem.withLocalPlace(progress: Map<String, LocalPlaybackProgress>, reading: Map<String, LocalReading>): BrowseItem {
    val place = CardPlace(positionSeconds, durationSeconds, book).withLocal(placeIds(), progressUpdatedAt, userState?.played == true, progress, reading)
    return copy(positionSeconds = place.positionSeconds, durationSeconds = place.durationSeconds, book = place.book)
}

// A book's local place is one of its audiobook or its ebook, still waiting to
// reach the server. It stands whether it is ahead of the server's or behind,
// unless the card names a newer time ([serverTime]): then the book was opened
// elsewhere since.
private fun CardPlace.withLocal(
    ids: List<String>,
    serverTime: String?,
    played: Boolean,
    progress: Map<String, LocalPlaybackProgress>,
    reading: Map<String, LocalReading>,
): CardPlace {
    var place = this
    progress[ids.first()]?.takeIf { isNewerPlace(it.serverTimeMs, serverTime) }?.let { local ->
        val length = local.durationSeconds ?: durationSeconds
        place = CardPlace(
            positionSeconds = local.positionSeconds,
            durationSeconds = length,
            book = book?.let { it.copy(progressRatio = local.shareOf(length ?: it.durationSeconds?.toDouble()) ?: it.progressRatio) },
        )
    }
    reading[ids.first()]?.takeIf { !played && isNewerPlace(it.atMs, serverTime) }?.let { local ->
        val read = local.progress.takeIf { it > 0 }
        place = if (book == null) CardPlace(read, 1.0, null) else place.copy(book = book.copy(progressRatio = read))
    }
    val beside = book?.audiobook ?: return place
    val share = progress[beside.contentId]?.shareOf(beside.durationSeconds?.toDouble()) ?: return place
    return place.copy(book = place.book?.copy(audiobook = beside.copy(progressRatio = share)))
}

private fun LocalPlaybackProgress.shareOf(length: Double?): Double? =
    (durationSeconds ?: length)?.takeIf { it > 0 }?.let { (positionSeconds / it).coerceIn(0.0, 1.0) }

// Local progress is a downloaded playback position still waiting to reach the
// server (`UserItemStatePort.localPlaybackProgress`), so it is newer than the
// server's answer and wins whether it is ahead or behind. Once synced there is
// none, and the server's answer, including a watched title's lack of one, stands.
fun applyLocalPlaybackProgress(
    item: SectionItem,
    progress: LocalPlaybackProgress?,
): SectionItem {
    val local = progress ?: return item
    return item.copy(
        positionSeconds = local.positionSeconds,
        durationSeconds = local.durationSeconds ?: item.durationSeconds,
    )
}

fun applyLocalPlaybackProgress(
    detail: ItemDetail,
    progress: LocalPlaybackProgress?,
): ItemDetail {
    val local = progress ?: return detail
    val current = detail.userData
    val updated = (current ?: LeafItemUserData()).withLocalProgress(local)
    return detail.copy(userData = updated)
}

fun applyLocalPlaybackProgress(
    episode: EpisodeListItem,
    progress: LocalPlaybackProgress?,
): EpisodeListItem {
    val local = progress ?: return episode
    val current = episode.userData
    val updated = (current ?: LeafItemUserData()).withLocalProgress(local)
    return episode.copy(userData = updated)
}

private fun SectionItem.withLocalContentState(state: LocalContentState?, readAtMs: Long): SectionItem {
    if (state == null) return this
    return copy(userState = userState.withLocalContentState(state, readAtMs))
}

/**
 * [this] server state with the local projection laid over it. A local
 * `watched` value replaces `played` until the server has it and has been read
 * since ([readAtMs], when the read that returned this state started): the title
 * may have been played after it was marked, here or on another device, and the
 * stored mark never learns of that. While the mark stands, the episode counts
 * describe the state before it and are dropped. Afterwards they are the newer
 * answer and stay, so a series marked unwatched and then partly rewatched shows
 * its episodes left.
 */
fun MediaItemUserState?.withLocalContentState(state: LocalContentState, readAtMs: Long): MediaItemUserState {
    val base = this ?: MediaItemUserState()
    val watched = if (state.watched != null && state.markStands(readAtMs)) base.withPlayed(state.watched) else base
    return watched.copy(isFavorite = state.favorite ?: base.isFavorite)
}

internal fun LeafItemUserData.withLocalProgress(progress: LocalPlaybackProgress): LeafItemUserData =
    withLastPlayedFile(progress.fileId).copy(
        isInProgress = true,
        positionSeconds = progress.positionSeconds,
        durationSeconds = progress.durationSeconds ?: durationSeconds,
        lastFileId = progress.fileId,
    )

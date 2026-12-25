package org.siloserver.silo.viewmodel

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
): List<ResolvedSection> {
    if (contentStates.isEmpty() && progressStates.isEmpty()) return sections
    return sections.map { section ->
        section.copy(
            items = section.items.map { item ->
                val state = item.localContentState(contentStates)
                val progress = progressStates[item.progressId]
                item
                    .withLocalContentState(state, readAtMs)
                    .let { applyLocalPlaybackProgress(it, progress) }
            },
        )
    }
}

/** Every ID this card's local state can be kept under; see model/book/BookIds.kt. */
fun SectionItem.localStateIds(): List<String> = listOf(contentId, stateId, progressId).distinct()

/** Progress belongs to what opens: for a book, its edition. */
private val SectionItem.progressId: String get() = openTarget?.contentId ?: contentId

/** The watched mark of the card itself, and the favorite of the title it stands for. */
private fun SectionItem.localContentState(states: Map<String, LocalContentState>): LocalContentState? {
    val own = states[contentId]
    if (stateId == contentId) return own
    val title = states[stateId]
    return if (own == null) title?.copy(watched = null) else own.copy(favorite = title?.favorite)
}

// Local progress is a downloaded playback position still waiting to reach the
// server (`UserItemStatePort.localPlaybackProgress`), so it is newer than the
// server's answer and wins whether it is ahead or behind. Once synced there is
// none, and the server's answer, including a watched title's lack of one, stands.
fun applyLocalPlaybackProgress(
    item: SectionItem,
    progress: LocalPlaybackProgress?,
): SectionItem {
    val local = progress ?: return item
    val duration = local.durationSeconds ?: item.durationSeconds
    return item.copy(
        positionSeconds = local.positionSeconds,
        durationSeconds = duration,
        book = item.book?.let { book ->
            val length = duration ?: book.durationSeconds?.toDouble()
            if (length == null || length <= 0) book
            else book.copy(progressRatio = (local.positionSeconds / length).coerceIn(0.0, 1.0))
        },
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

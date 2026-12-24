package org.siloserver.silo.android.ui.screens.detail

import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.cast.SiloCastLaunchRequest
import org.siloserver.silo.cast.SiloCastPlaybackRequest
import org.siloserver.silo.common.ui.detailResumePosition
import org.siloserver.silo.model.catalog.EpisodeRange
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.WatchDetail
import org.siloserver.silo.model.catalog.normalizedEditionKey
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.playback.selectDetailPlaybackVersion
import org.siloserver.silo.repository.CatalogRepository

internal sealed interface DetailTvAction {
    data class Play(
        val contentId: String,
        val fromBeginning: Boolean = false,
        // No TV at the tap means the viewer must choose one in the picker.
        val targetDeviceId: String? = null,
    ) : DetailTvAction
    data class Pick(val request: SiloCastLaunchRequest? = null) : DetailTvAction
}

internal val ItemDetail.canPlayDirectlyOnTv: Boolean
    get() = type == "movie" || type == "episode"

/** Read the position and the files under the same viewer and library as the page. */
internal suspend fun CatalogRepository.detailTvLaunch(
    play: DetailTvAction.Play,
    state: ItemDetailUiState,
    libraryId: Int?,
    preferredQuality: String?,
): SiloCastLaunchRequest? {
    val owner = captureWatchAuthority() ?: return null
    val result = withTimeoutOrNull(3_000) { getWatchDetail(play.contentId, owner, libraryId) }
    if (!isWatchAuthorityCurrent(owner)) return null
    // Only a transient failure can fall back to the page. A refusal or a
    // changed identity must never send a cached file to a TV.
    val fresh = when (result) {
        is ApiResult.Success -> result.data
        is ApiResult.Error -> if (result.code in 500..599) null else return null
        is ApiResult.NetworkError, null -> null
    }
    val playback = state.tvPlayback(play, fresh, libraryId, preferredQuality) ?: return null
    return SiloCastLaunchRequest(owner.serverId, playback)
}

internal fun ItemDetailUiState.tvPlayback(
    play: DetailTvAction.Play,
    fresh: WatchDetail?,
    libraryId: Int?,
    preferredQuality: String?,
): SiloCastPlaybackRequest? {
    if (isProvisional || detail == null) return null
    // A rail Play can name a different episode, or precede its selector load.
    val page = detail.takeIf { it.contentId == play.contentId && it.canPlayDirectlyOnTv }
        ?: selectedEpisodeDetail?.takeIf { it.contentId == play.contentId }
    val versions = fresh?.versions ?: page?.versions ?: return null
    val variants = fresh?.playbackVariants ?: page?.playbackVariants.orEmpty()
    val displayedProgress = page?.let(::displayUserData)
    // An empty watch response clears old progress, except for an episode
    // folded into a shared video whose position lives on its anchor row.
    val watch = when {
        fresh == null -> displayedProgress
        fresh.userData != null -> fresh.userData
        else -> EpisodeRange.anchorOf(episodes, play.contentId)?.userData
    }
    val shown = page?.let {
        val index = detailDisplayVersionIndex(
            it.versions, it.playbackVariants, selectedVersionIndex.takeIf { hasExplicitVersionSelection },
            selectedEditionId, displayedProgress, preferredQuality, selectedVersionIndex,
        )
        it.versions.getOrNull(index)
    }
    // Track ordinals describe the displayed file, even when Version is Auto.
    val pinned = page != null &&
        (hasExplicitVersionSelection || hasExplicitAudioSelection || pickedSubtitleIndex != null)
    // Keep the displayed cut, but follow its resume point to the right part.
    val edition = shown?.let { normalizedEditionKey(it.editionKey) }
        ?: selectedEditionId.takeIf { page != null }
    val start = selectDetailPlaybackVersion(
        versions = versions,
        variants = variants,
        pinnedFileId = shown?.fileId.takeIf { pinned },
        editionId = edition,
        lastFileId = watch?.lastFileId,
        lastEditionKey = watch?.lastEditionKey,
        inProgress = !play.fromBeginning && detailResumePosition(watch) != null,
        preferredQuality = preferredQuality,
    ) ?: return null
    val sameFile = start.fileId == shown?.fileId
    if (pinned && !sameFile) return null
    if (edition != null && normalizedEditionKey(start.editionKey) != edition) return null
    val resume = if (play.fromBeginning) null else detailResumePosition(watch, start, versions)
    return SiloCastPlaybackRequest(
        contentId = play.contentId,
        libraryId = libraryId,
        fileId = start.fileId,
        pinsVersion = true.takeIf { pinned },
        audioTrackIndex = selectedAudioIndex.takeIf { sameFile && hasExplicitAudioSelection },
        // Not a restored one: the TV would take it as a pick, ahead of a newer
        // choice on the server, and nothing here pins the file it belongs to.
        subtitleTrackIndex = pickedSubtitleIndex.takeIf { sameFile },
        startFromBeginning = play.fromBeginning,
        // A null override lets the receiver reuse progress from another cut.
        resumePosition = resume ?: 0.0,
    )
}

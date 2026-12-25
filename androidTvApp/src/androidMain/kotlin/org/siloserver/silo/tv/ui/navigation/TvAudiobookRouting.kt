package org.siloserver.silo.tv.ui.navigation

import org.siloserver.silo.model.catalog.isAudiobookItemType
import org.siloserver.silo.model.catalog.isBookItemType
import org.siloserver.silo.model.catalog.isBookLikeItemType
import org.siloserver.silo.common.player.video.VideoPlayerRouteArgs

/**
 * Decide the playback route for a Play action on the TV detail screen.
 *
 * Audiobook-type items ([isAudiobookItemType]) open the dedicated
 * [TvRoute.AudiobookPlayer]; everything else opens the video [TvRoute.Player].
 * A book ([opensPageInsteadOfPlaying]) opens its page: it has no files, and its
 * ID must never reach a player.
 * Pure: returns the route string, with no Android or Nav types.
 */
fun tvPlayDestinationFor(
    itemType: String?,
    contentId: String,
    fileId: Int?,
): String =
    tvPlayDestinationFor(
        itemType = itemType,
        contentId = contentId,
        fileId = fileId,
        resumePositionSeconds = null,
    )

fun tvPlayDestinationFor(
    itemType: String?,
    contentId: String,
    fileId: Int?,
    resumePositionSeconds: Double?,
    audioTrackIndex: Int? = null,
    audioPickedThisSession: Boolean = false,
    subtitleTrackIndex: Int? = null,
    quality: String? = null,
    libraryId: Int? = null,
): String = tvPlayDestinationFor(
    itemType = itemType,
    contentId = contentId,
    fileId = fileId,
    resumePositionSeconds = resumePositionSeconds,
    audioTrackIndex = audioTrackIndex,
    audioPickedThisSession = audioPickedThisSession,
    subtitleSelection = explicitTvSubtitleLaunchSelection(subtitleTrackIndex),
    quality = quality,
    libraryId = libraryId,
)

fun tvPlayDestinationFor(
    itemType: String?,
    contentId: String,
    fileId: Int?,
    resumePositionSeconds: Double?,
    audioTrackIndex: Int?,
    audioPickedThisSession: Boolean,
    subtitleSelection: TvSubtitleLaunchSelection?,
    quality: String? = null,
    libraryId: Int? = null,
    /** The viewer picked [fileId]'s version: the start pins it. */
    versionChosen: Boolean = false,
): String =
    if (opensPageInsteadOfPlaying(itemType)) {
        TvRoute.ItemDetail(contentId = contentId, libraryId = libraryId).route
    } else if (isAudiobookItemType(itemType)) {
        // Audiobooks have no audio/subtitle track selection — ignore the indexes.
        TvRoute.AudiobookPlayer(
            libraryId = libraryId,
            contentId = contentId,
            fileId = fileId,
            startPositionSeconds = resumePositionSeconds,
        ).route
    } else {
        TvRoute.Player(
            contentId = contentId,
            fileId = fileId,
            versionChosen = versionChosen,
            quality = quality,
            libraryId = libraryId,
            resumePositionSeconds = resumePositionSeconds,
            audioTrackIndex = audioTrackIndex,
            audioPickedThisSession = audioPickedThisSession,
            subtitleTrackIndex = subtitleSelection?.selectionIndex,
            subtitleAutoResolved = subtitleSelection?.autoResolved == true,
        ).route
    }

/** A book, whose audiobook edition plays from its page, or something to read, which TV has no reader for. */
internal fun opensPageInsteadOfPlaying(itemType: String?): Boolean =
    isBookItemType(itemType) || isBookLikeItemType(itemType)

/** Parsed, bounded playback parameters accepted from the app-owned `silo://play` link. */
internal data class TvPlaybackDeepLinkArgs(
    val fileId: Int? = null,
    val quality: String? = null,
    val audioTrackIndex: Int? = null,
    val subtitleTrackIndex: Int? = null,
)

internal fun parseTvPlaybackDeepLinkArgs(
    queryParameter: (String) -> String?,
): TvPlaybackDeepLinkArgs = TvPlaybackDeepLinkArgs(
    fileId = queryParameter("fileId")?.toIntOrNull()?.takeIf { it > 0 },
    quality = VideoPlayerRouteArgs.normalizeQuality(queryParameter(VideoPlayerRouteArgs.QUALITY)),
    audioTrackIndex = queryParameter("audioTrackIndex")?.toIntOrNull()?.takeIf { it >= 0 },
    subtitleTrackIndex = queryParameter("subtitleTrackIndex")?.toIntOrNull()?.takeIf { it >= -1 },
)

/**
 * Whether the current player entry represents this exact app-owned play link.
 *
 * Arrival gating must compare the full request, not only content identity. A
 * warm deep link can deliberately replay the same file with another subtitle,
 * audio track or quality. Treating the title already on screen as "arrived"
 * consumed that new link before navigation and left the old player state live.
 */
internal fun tvPlaybackDeepLinkArrived(
    currentRoute: String?,
    currentContentId: String?,
    currentFileId: Int?,
    currentQuality: String?,
    currentAudioTrackIndex: Int?,
    currentSubtitleTrackIndex: Int?,
    itemType: String?,
    contentId: String,
    requested: TvPlaybackDeepLinkArgs,
): Boolean {
    if (currentContentId != contentId) return false
    if (opensPageInsteadOfPlaying(itemType)) return currentRoute == TvRoute.ItemDetail.ROUTE
    if (isAudiobookItemType(itemType)) {
        return currentRoute == TvRoute.AudiobookPlayer.ROUTE &&
            currentFileId == requested.fileId
    }
    return currentRoute == TvRoute.Player.ROUTE &&
        currentFileId == requested.fileId &&
        VideoPlayerRouteArgs.normalizeQuality(currentQuality) == requested.quality &&
        currentAudioTrackIndex == requested.audioTrackIndex &&
        currentSubtitleTrackIndex == requested.subtitleTrackIndex
}

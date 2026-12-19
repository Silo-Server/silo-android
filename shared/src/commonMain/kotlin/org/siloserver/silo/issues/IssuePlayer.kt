package org.siloserver.silo.issues

import org.siloserver.silo.model.playback.PlaybackExecutionPlan
import kotlin.math.roundToLong

/** The player's published state, including the source timeline omitted from presentationState. */
interface IssuePlayer {
    val contentId: String
    val contentType: String?
    val title: String
    val sessionId: String?
    val playbackPlan: PlaybackExecutionPlan?
    val mediaFileId: Int?
    val streamUrl: String?
    val position: Double
    val awaitingFirstFrame: Boolean
    val isPaused: Boolean
    val isLoading: Boolean
    val isNextUpTransitioning: Boolean
}

val IssuePlayer.canReportPlayback: Boolean
    get() = !isLoading && !awaitingFirstFrame && !isNextUpTransitioning && contentId.isNotBlank() &&
        (contentType == "movie" || contentType == "episode") && !sessionId.isNullOrBlank() &&
        playbackPlan != null && position.isFinite() &&
        streamUrl?.let { it.isNotBlank() && !it.startsWith("file:") && !it.startsWith("content:") } == true

fun IssuePlayer.playingSubject(delayMs: Int): IssueSubject? {
    if (!canReportPlayback) return null
    val type = checkNotNull(contentType)
    val id = checkNotNull(sessionId)
    val file = (playbackPlan?.effectiveMediaFileId ?: mediaFileId)?.takeIf { it > 0 }
    return IssueSubject(IssueTarget(type, contentId), title,
        playback = IssuePlayback(file?.toString(), (position.coerceAtLeast(0.0) * 1000).roundToLong(), id, delayMs))
}

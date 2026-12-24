package org.siloserver.silo.common.companion

import kotlinx.coroutines.CoroutineScope
import org.siloserver.silo.common.player.PlaybackSessionLifecycle
import org.siloserver.silo.companion.CompanionPlayback
import org.siloserver.silo.companion.CompanionPlayer
import org.siloserver.silo.companion.PlayerCompanionController
import org.siloserver.silo.companion.WatchCompanionRepository
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.playback.isTextSubtitleCodecFamily

/** The companion of one player: its position and pause come from the view model, its reports go through [lifecycle]. */
fun playerCompanion(
    repository: WatchCompanionRepository,
    lifecycle: PlaybackSessionLifecycle,
    scope: CoroutineScope,
    position: () -> Double,
    paused: () -> Boolean,
    subtitleLanguage: () -> String?,
): PlayerCompanionController = PlayerCompanionController(
    repository = repository,
    player = object : CompanionPlayer {
        override val positionSeconds: Double get() = position()
        override val isPaused: Boolean get() = paused()
        override val subtitleLanguage: String? get() = subtitleLanguage()?.takeIf { it.isNotBlank() }
        override suspend fun attemptId(sessionId: String): String? = lifecycle.attemptId(sessionId)
        override suspend fun reportProgress(sessionId: String, positionSeconds: Double): Boolean =
            lifecycle.reportAccepted(sessionId, positionSeconds, isPaused)
    },
    scope = scope,
)

/**
 * What the companion is about, or null while nothing it can help with plays: a
 * download and an extra have no recap, and neither has a title still loading.
 */
fun companionPlayback(
    contentId: String,
    contentType: String?,
    sessionId: String?,
    fileId: Int?,
    versions: List<FileVersion>,
    subtitles: List<PlayerSubtitleInfo>,
): CompanionPlayback? {
    if (sessionId == null || fileId == null || contentId.isBlank()) return null
    if (contentType != "movie" && contentType != "episode") return null
    val version = versions.firstOrNull { it.fileId == fileId }
    return CompanionPlayback(
        contentId = contentId,
        fileId = fileId,
        sessionId = sessionId,
        isEpisode = contentType == "episode",
        isPart = contentType == "movie" && version.isPartOfSeveral(),
        hasTextSubtitles = version?.subtitleTracks.orEmpty().any { isTextSubtitleCodecFamily(it.codec) } ||
            subtitles.any { isTextSubtitleCodecFamily(it.codec) },
    )
}

/** Whether this file is one part of a film split across files. */
fun FileVersion?.isPartOfSeveral(): Boolean =
    this?.presentationKind == "multipart_movie" && (presentationPartTotal ?: 0) > 1

package org.siloserver.silo.common.player.video

import android.os.SystemClock
import org.siloserver.silo.common.diagnostics.DiagnosticsPlaybackLogger

class VideoPlaybackSessionCoordinator(
    private val starter: VideoPlaybackStarter,
) {
    suspend fun start(request: VideoPlaybackStartRequest): VideoPlayerUiState {
        DiagnosticsPlaybackLogger.sessionEvent("video start requested")
        val startedAtMs = SystemClock.elapsedRealtime()
        return when (val result = starter.start(request)) {
            is VideoPlaybackStartResult.Ready -> {
                DiagnosticsPlaybackLogger.startReady(SystemClock.elapsedRealtime() - startedAtMs)
                VideoPlayerUiState.Ready(
                    contentId = result.contentId,
                    fileId = result.fileId,
                    versions = result.versions,
                    fileResolution = result.fileResolution,
                    streamUrl = result.streamUrl,
                    playMethod = result.playMethod,
                    playbackPlan = result.playbackPlan,
                    playbackPlanV3 = result.playbackPlanV3,
                    requestHeaders = result.requestHeaders,
                    authorizedMediaOriginSessionId = result.authorizedMediaOriginSessionId,
                    delivery = result.delivery,
                    container = result.container,
                    title = result.title,
                    subtitle = result.subtitle,
                    artworkUrl = result.artworkUrl,
                    startPositionSeconds = result.startPositionSeconds,
                    sourceStartPositionSeconds = result.sourceStartPositionSeconds,
                    sessionId = result.sessionId,
                    serverUrl = result.serverUrl,
                    accessToken = result.accessToken,
                    mediaFileId = result.mediaFileId,
                    audioTrackIndex = result.audioTrackIndex,
                    durationSeconds = result.durationSeconds,
                    subtitleUrls = result.subtitleUrls,
                    preferredAudioLanguage = result.preferredAudioLanguage,
                    preferredTextLanguage = result.preferredTextLanguage,
                    fallbackTextLanguage = result.fallbackTextLanguage,
                    preferredSubtitleMode = result.preferredSubtitleMode,
                    preferredSubtitleTrackSignature = result.preferredSubtitleTrackSignature,
                    showForcedSubtitles = result.showForcedSubtitles,
                    intro = result.intro,
                    credits = result.credits,
                    recap = result.recap,
                    preview = result.preview,
                    markerSegments = result.markerSegments,
                    chapters = result.chapters,
                    seriesId = result.seriesId,
                    seriesTitle = result.seriesTitle,
                    year = result.year,
                    contentType = result.contentType,
                    seasonNumber = result.seasonNumber,
                    episodeNumber = result.episodeNumber,
                    episodeLabels = result.episodeLabels,
                    airDate = result.airDate,
                    resolvedEpisodeSelection = result.resolvedEpisodeSelection,
                    watchDetail = result.watchDetail,
                )
            }
            is VideoPlaybackStartResult.Error -> {
                DiagnosticsPlaybackLogger.startFailure(result.diagnosticsCode)
                VideoPlayerUiState.Error(
                    contentId = result.contentId,
                    message = result.message,
                    diagnosticsCode = result.diagnosticsCode,
                    terminalReason = result.terminalReason,
                    messageRes = result.messageRes,
                    directUnavailable = result.directUnavailable,
                    retryable = result.retryable,
                )
            }
            is VideoPlaybackStartResult.ServerUnreachable -> {
                DiagnosticsPlaybackLogger.sessionEvent("video server unreachable")
                VideoPlayerUiState.ServerUnreachable(
                    contentId = result.contentId,
                )
            }
        }
    }
}

package org.siloserver.silo.common.player.video

import androidx.annotation.StringRes
import org.siloserver.silo.model.catalog.MarkerSegment
import org.siloserver.silo.model.catalog.TimeRange
import org.siloserver.silo.model.catalog.VersionChapter
import org.siloserver.silo.model.playback.PlayMethod
import org.siloserver.silo.model.playback.PlaybackDelivery
import org.siloserver.silo.model.playback.PlaybackExecutionPlan
import org.siloserver.silo.model.playback.PlaybackPlanV3
import org.siloserver.silo.model.playback.PlayerSubtitleInfo

sealed interface VideoPlayerUiState {
    val contentId: String
    val hasPlayableMedia: Boolean

    data class Loading(
        override val contentId: String,
    ) : VideoPlayerUiState {
        override val hasPlayableMedia: Boolean = false
    }

    data class Error(
        override val contentId: String,
        val message: String,
        /** Why the start failed, when known; a server refusal carries its terminal reason. */
        val diagnosticsCode: PlaybackDiagnosticsCode? = null,
        /** The server's terminal refusal reason, when there was one. */
        val terminalReason: String? = null,
        /**
         * When set, show this catalog string instead of [message], which keeps
         * the English (or server) text for logs and diagnostics.
         */
        @StringRes val messageRes: Int? = null,
        /** The session manager answered `direct_unavailable`: the screen shows the Direct-unavailable stop. */
        val directUnavailable: Boolean = false,
        /** False when the server said that trying again cannot help. */
        val retryable: Boolean = true,
    ) : VideoPlayerUiState {
        override val hasPlayableMedia: Boolean = false
    }

    /**
     * Server unreachable with no local copy — the player VM surfaces a distinct
     * "Can't reach server" state with Retry / Try Anyway rather than a generic
     * error (issue #33). Carried straight through from
     * [VideoPlaybackStartResult.ServerUnreachable].
     */
    data class ServerUnreachable(
        override val contentId: String,
    ) : VideoPlayerUiState {
        override val hasPlayableMedia: Boolean = false
    }

    data class Ready(
        override val contentId: String,
        val fileId: Int?,
        /** All server file versions for this item — powers in-player version
         *  switching (QA 2026-07-08 / tvOS parity). */
        val versions: List<org.siloserver.silo.model.catalog.FileVersion> = emptyList(),
        val fileResolution: String? = null,
        val streamUrl: String,
        val playMethod: PlayMethod,
        val playbackPlan: PlaybackExecutionPlan? = null,
        val playbackPlanV3: PlaybackPlanV3? = null,
        val requestHeaders: Map<String, String> = emptyMap(),
        /**
         * The plan's session when its attempt may send the account header to a
         * proxy origin ([org.siloserver.silo.model.playback.authorizedMediaOriginSessionId]).
         * Travels with [requestHeaders] to every mount of the stream.
         */
        val authorizedMediaOriginSessionId: String? = null,
        val delivery: PlaybackDelivery? = null,
        val container: String? = null,
        val title: String,
        val subtitle: String?,
        val artworkUrl: String?,
        /** Initial position in the mounted Media3 timeline. */
        val startPositionSeconds: Double,
        /** Initial position in the full source/movie timeline. */
        val sourceStartPositionSeconds: Double = startPositionSeconds,
        val sessionId: String? = null,
        val serverUrl: String = "",
        val accessToken: String = "",
        val mediaFileId: Int? = null,
        val audioTrackIndex: Int = 0,
        /** Full source duration; null when the V3 plan leaves it unknown. */
        val durationSeconds: Double? = null,
        val subtitleUrls: List<PlayerSubtitleInfo> = emptyList(),
        val preferredAudioLanguage: String? = null,
        val preferredTextLanguage: String? = null,
        /** Tried when no subtitle is in [preferredTextLanguage]. */
        val fallbackTextLanguage: String? = null,
        val preferredSubtitleMode: String? = null,
        /** The series' remembered subtitle track (WatchDetail `effective_subtitle_track_signature`). */
        val preferredSubtitleTrackSignature: org.siloserver.silo.model.playback.SubtitleTrackSignature? = null,
        val showForcedSubtitles: Boolean = true,
        val intro: TimeRange? = null,
        val credits: TimeRange? = null,
        val recap: TimeRange? = null,
        val preview: TimeRange? = null,
        /** Every marker occurrence; null from servers that send only the singular fields. */
        val markerSegments: List<MarkerSegment>? = null,
        val chapters: List<VersionChapter> = emptyList(),
        // Episode context for next-episode auto-advance (null for movies).
        val seriesId: String? = null,
        val seasonNumber: Int? = null,
        val episodeNumber: Int? = null,
        /** The series' `episode_labels` from /watch; "air_date" (sports) labels the episode by [airDate]. */
        val episodeLabels: String? = null,
        /** The episode's air date from /watch, YYYY-MM-DD. */
        val airDate: String? = null,
        /** Target-catalog decision for the one-shot episode-selection handoff. */
        val resolvedEpisodeSelection: ResolvedEpisodeSelection? = null,
        val seriesTitle: String? = null,
        /** Release year, for the player's "MOVIE · 2026" line. */
        val year: Int? = null,
        /** Catalog item type ("movie", "episode", …); the same line names a film. */
        val contentType: String? = null,
        /** Full WatchDetail already fetched during start so callers need not re-fetch /watch/{id}. */
        val watchDetail: org.siloserver.silo.model.catalog.WatchDetail? = null,
    ) : VideoPlayerUiState {
        override val hasPlayableMedia: Boolean = true

        val startPositionMs: Long
            get() {
                val seconds = if (startPositionSeconds.isFinite()) startPositionSeconds else 0.0
                return (seconds * 1000.0).toLong().coerceAtLeast(0L)
            }
    }
}

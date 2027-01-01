package org.siloserver.silo.android.ui.screens.player

import org.siloserver.silo.common.direct.SiloDirect
import org.siloserver.silo.common.i18n.EnglishText
import org.siloserver.silo.common.player.DirectGatewayRoutes
import org.siloserver.silo.common.player.SwitchToAutomaticGate
import org.siloserver.silo.common.player.directStopRestartPosition
import org.siloserver.silo.common.player.directUnavailableMessageRes
import org.siloserver.silo.common.player.directUnavailableMessages
import org.siloserver.silo.common.player.isDirectUnavailable
import org.siloserver.silo.common.player.isLoopbackMediaUrl
import org.siloserver.silo.common.player.switchConnectionPathToAutomatic
import org.siloserver.silo.common.settings.activeAccountIds
import org.siloserver.silo.common.settings.overlayPendingChoice
import org.siloserver.silo.common.diagnostics.DiagnosticsPlaybackLogger
import org.siloserver.silo.common.diagnostics.DiagnosticsSeekEvent
import org.siloserver.silo.common.player.AudioOutput
import org.siloserver.silo.common.player.AudioOutputPath
import org.siloserver.silo.common.player.failedRendererTrackType
import org.siloserver.silo.common.player.failureDiagnostics
import org.siloserver.silo.common.player.failureClassification
import org.siloserver.silo.common.player.hasDamagedVideoSample
import org.siloserver.silo.common.player.DamagedVideoRecovery
import org.siloserver.silo.common.player.renderedVideoFrames
import org.siloserver.silo.common.player.claimDamagedVideoSample
import org.siloserver.silo.common.player.damagedSampleSeconds
import org.siloserver.silo.common.player.failedDamageSkip
import org.siloserver.silo.common.player.resolveInProcessError
import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.siloserver.silo.android.BuildConfig
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.downloads.DownloadEnqueuer
import org.siloserver.silo.common.downloads.OfflineMediaResolver
import org.siloserver.silo.common.network.ServerReachabilityMonitor
import org.siloserver.silo.common.player.MissingSessionRenewal
import org.siloserver.silo.common.player.PlaybackAnalyticsListener
import org.siloserver.silo.common.player.PlaybackCapabilityDetector
import org.siloserver.silo.common.player.FinalPlaybackPosition
import org.siloserver.silo.common.player.FinalPlaybackPositionWriter
import org.siloserver.silo.common.player.serverTrackedExitTime
import org.siloserver.silo.common.player.Playability
import org.siloserver.silo.common.player.PlaybackSessionLifecycle
import org.siloserver.silo.common.player.PlaybackServerEnd
import org.siloserver.silo.common.player.playbackServerEnd
import org.siloserver.silo.common.player.PlaybackSessionManager
import org.siloserver.silo.common.player.FollowedSession
import org.siloserver.silo.common.player.NetworkQualityFollower
import org.siloserver.silo.common.player.PlaybackNetworkEvidenceProvider
import org.siloserver.silo.common.player.PickedQuality
import org.siloserver.silo.common.player.PlaybackQualityPair
import org.siloserver.silo.common.player.inPlayerQualityPair
import org.siloserver.silo.common.player.networkTier
import org.siloserver.silo.common.player.PlaybackTeardownGate
import org.siloserver.silo.common.player.VideoSessionStartV3
import org.siloserver.silo.common.player.subtitlesForVideoMediaMount
import org.siloserver.silo.common.player.canSwitchSubtitleInPlace
import org.siloserver.silo.common.player.video.placeIn
import org.siloserver.silo.common.player.withInPlaceAdoption
import org.siloserver.silo.common.player.resolveMountedSubtitle
import org.siloserver.silo.common.player.cast.CastMediaSpec
import org.siloserver.silo.common.player.cast.CastPrepareRequest
import org.siloserver.silo.common.player.EarlyEndReason
import org.siloserver.silo.common.player.hasEnded
import org.siloserver.silo.common.player.PlayerNotice
import org.siloserver.silo.common.player.PlayerStatsSnapshot
import org.siloserver.silo.common.player.SessionState
import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.player.SleepTimerController
import org.siloserver.silo.common.player.SleepTimerState
import org.siloserver.silo.common.player.StartParams
import org.siloserver.silo.common.player.backend.VideoBackendCapabilities
import org.siloserver.silo.common.player.reducePlayerStats
import org.siloserver.silo.common.player.seek.PendingSeekPresentationGuard
import org.siloserver.silo.common.player.seek.PlaybackSeekDecision
import org.siloserver.silo.common.player.seek.QuickSkipAccumulator
import org.siloserver.silo.common.player.seek.SeekBoundsMs
import org.siloserver.silo.common.player.seek.SeekPositionDecision
import org.siloserver.silo.common.player.seek.decideSeek
import org.siloserver.silo.common.player.seek.isSameRouteSeekReanchorCandidate
import org.siloserver.silo.common.player.seek.playerPositionForSource
import org.siloserver.silo.common.player.seek.replanMountPositionForSource
import org.siloserver.silo.common.player.seek.sourcePositionForPlayer
import org.siloserver.silo.common.player.video.VideoPlaybackSessionCoordinator
import org.siloserver.silo.common.player.video.VideoPlaybackStartRequest
import org.siloserver.silo.common.player.video.MarkerReconciliationFence
import org.siloserver.silo.common.player.video.NextUpTransitionGate
import org.siloserver.silo.common.player.video.VideoPlayerRouteArgs
import org.siloserver.silo.common.player.video.VideoPlayerUiState
import org.siloserver.silo.common.player.video.serverTerminalUserMessage
import org.siloserver.silo.common.player.video.terminalUserMessageRes
import org.siloserver.silo.common.settings.LetterboxExpansion
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.common.settings.dolbyVisionPolicySnapshot
import org.siloserver.silo.common.player.BufferingQualityPlayerAdapter
import org.siloserver.silo.common.player.awaitNetworkRetry
import org.siloserver.silo.common.player.asPlaybackEventSink
import org.siloserver.silo.domain.player.BufferingQualityController
import org.siloserver.silo.domain.player.BufferingQualityKey
import org.siloserver.silo.domain.player.BufferingQualityPicks
import org.siloserver.silo.domain.player.isViewerChangeTo
import org.siloserver.silo.domain.player.BufferingQualityNotice
import org.siloserver.silo.domain.player.BufferingQualityNoticeSlot
import org.siloserver.silo.domain.player.BufferingQualityPill
import org.siloserver.silo.domain.player.BufferingQualityReplan
import org.siloserver.silo.domain.player.toBufferingQualityPlan
import org.siloserver.silo.domain.player.IntroAutoSkipController
import org.siloserver.silo.domain.player.IntroAutoSkipState
import org.siloserver.silo.domain.player.IntroSkipMode
import org.siloserver.silo.domain.player.settlingFalseEdges
import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.SubtitleTrack
import org.siloserver.silo.model.catalog.VersionChapter
import org.siloserver.silo.domain.player.MarkerKind
import org.siloserver.silo.domain.player.MarkerTimeline
import org.siloserver.silo.domain.player.NextUpPrompt
import org.siloserver.silo.domain.player.PlaybackEnd
import org.siloserver.silo.domain.player.isMadeByServer
import org.siloserver.silo.model.catalog.MarkerSegment
import org.siloserver.silo.model.catalog.TimeRange
import org.siloserver.silo.model.catalog.isExtraItemType
import org.siloserver.silo.model.download.DownloadMediaType
import org.siloserver.silo.model.settings.NextEpisodeMode
import org.siloserver.silo.model.settings.SubtitleAppearance
import org.siloserver.silo.model.playback.isCommittedAt
import org.siloserver.silo.model.playback.PlayMethod
import org.siloserver.silo.model.playback.authorizedMediaOriginSessionId
import org.siloserver.silo.model.playback.SUBTITLE_HLS_RENDITION_FAILED_CLASSIFICATION
import org.siloserver.silo.model.playback.PlaybackDelivery
import org.siloserver.silo.model.playback.PlaybackExecutionPlan
import org.siloserver.silo.model.playback.PLAYBACK_QUALITY_AUTO
import org.siloserver.silo.model.playback.LEARNED_LIMIT_CLEAR
import org.siloserver.silo.model.playback.playbackQualityMenu
import org.siloserver.silo.model.playback.videoQualityPreference
import org.siloserver.silo.model.playback.executableMedia3ClientTransformations
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.model.playback.withCarriedSeriesTrackChoices
import org.siloserver.silo.model.playback.withPick
import org.siloserver.silo.model.playback.CommittedSubtitle
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.model.playback.isLocalDownloadedSubtitle
import org.siloserver.silo.model.playback.enrichAuthoritativePlaybackSubtitleChoices
import org.siloserver.silo.model.playback.mergeDownloadedSubtitles
import org.siloserver.silo.model.playback.rebaseDownloadedSubtitleUrl
import org.siloserver.silo.model.playback.resolvedSelectedSubtitleIndex
import org.siloserver.silo.model.playback.resolvePlaybackStartPosition
import org.siloserver.silo.model.playback.deliveredAs
import org.siloserver.silo.model.playback.playsAs
import org.siloserver.silo.playback.LiveSubtitleCoordinator
import org.siloserver.silo.playback.PlaybackMarkersUpdate
import org.siloserver.silo.playback.RemoteCommandNotice
import org.siloserver.silo.playback.PlaybackSubtitleReady
import org.siloserver.silo.playback.PlaybackSubtitleTimingChanged
import org.siloserver.silo.playback.PlaybackSubtitleSyncUpdated
import org.siloserver.silo.playback.PlaybackSubtitleTranslation
import org.siloserver.silo.playback.SubtitleSyncController
import org.siloserver.silo.playback.SubtitleSyncFeedbackTracker
import org.siloserver.silo.playback.SubtitleSyncNotice
import org.siloserver.silo.playback.SubtitleSyncUiState
import org.siloserver.silo.playback.feedbackInput
import org.siloserver.silo.playback.includesSyncKey
import org.siloserver.silo.playback.activeSyncKey
import org.siloserver.silo.model.subtitles.SubtitleSyncState
import org.siloserver.silo.common.player.subtitleSyncName
import org.siloserver.silo.playback.applyAuthoritativeSubtitleReadyTrack
import org.siloserver.silo.model.subtitles.SubtitleAiJob
import org.siloserver.silo.model.subtitles.SubtitleAiJobKind
import org.siloserver.silo.model.subtitles.SubtitleAiQuota
import org.siloserver.silo.model.subtitles.SubtitleAiStatus
import org.siloserver.silo.model.subtitles.SUBTITLE_PROVIDER_STATUS_TIMEOUT_MS
import org.siloserver.silo.model.subtitles.subtitleSearchAvailabilityAfter
import org.siloserver.silo.model.subtitles.SubtitleDownloadRequest
import org.siloserver.silo.model.subtitles.SubtitleResult
import org.siloserver.silo.model.subtitles.SubtitleSearchRequest
import org.siloserver.silo.model.subtitles.SubtitleTranslateRequest
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.common.player.AutoPlayGuard
import org.siloserver.silo.common.player.MountedSubtitleTrack
import org.siloserver.silo.common.player.subtitle.ClockedCueTrack
import org.siloserver.silo.common.player.subtitle.SecondarySubtitleLoader
import org.siloserver.silo.common.player.subtitle.SecondarySubtitles
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.playback.audioTrackFingerprint
import org.siloserver.silo.playback.encodeSubtitleIdentityPreference
import org.siloserver.silo.android.ui.screens.detail.SeriesPlaybackReturn
import org.siloserver.silo.android.ui.screens.detail.SeriesPlaybackReturns
import org.siloserver.silo.playback.nextEpisodeAfter
import org.siloserver.silo.playback.resolveAudioTrackOrdinal
import org.siloserver.silo.common.player.video.AudioReconcileAction
import org.siloserver.silo.common.player.video.AudioSelectionWatchdog
import org.siloserver.silo.common.player.video.AUDIO_TRACK_SELECTION_FAILED_CLASSIFICATION
import org.siloserver.silo.common.player.video.DesiredAudio
import org.siloserver.silo.common.player.video.LocalAudioSelection
import org.siloserver.silo.common.player.video.MountedAudioTrack
import org.siloserver.silo.common.player.video.mountedAudioFor
import org.siloserver.silo.common.player.video.reconcileDesiredAudioAction
import org.siloserver.silo.common.player.video.resolveAudioSelectionAcrossVersions
import org.siloserver.silo.common.player.video.shouldVerifyOriginalAudioSelection
import org.siloserver.silo.playback.selectPlaybackVersion
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.ProfileRepository
import org.siloserver.silo.repository.SubtitlesRepository
import org.siloserver.silo.repository.port.PlaybackWriteScope
import org.siloserver.silo.repository.port.TrackSelectionFingerprintUpdate
import org.siloserver.silo.watchtogether.RoomPlayerObservation
import org.siloserver.silo.watchtogether.RoomPlayerState
import org.siloserver.silo.watchtogether.WatchPartyPlaybackContext
import org.siloserver.silo.watchtogether.sameEpochAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.siloserver.silo.playback.orNullIfBlank
import java.util.concurrent.atomic.AtomicBoolean
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.network.isTimeout
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.currentNumberLocale
import org.siloserver.silo.model.catalog.EpisodeLabel

/**
 * ViewModel for the video player screen.
 *
 * Orchestrates content loading, playback session management, progress reporting,
 * and UI state for controls overlay, subtitle/audio selection, and intro/credits detection.
 *
 * Phase 1: progress reporting + 404/outage recovery is now delegated to
 * [PlaybackSessionLifecycle]. Per-profile playback preferences are read from
 * [PlayerSettingsStore]. The intro-skip prompt (never / ask / always, its
 * timer, and which intros the viewer has already decided) is owned by
 * [IntroAutoSkipController]; a second instance owns the recap and credits pill.
 */
/**
 * Text the player screen shows from its state: a catalog message, resolved in
 * composition so it follows the app language, or text that arrived already
 * written (a server's or a library's message), shown as it is.
 */
sealed interface PlayerMessage {
    data class Res(@StringRes val id: Int, val args: List<String> = emptyList()) : PlayerMessage
    data class Raw(val text: String) : PlayerMessage
    /** A catalog message after a technical code that is shown as written, such as "identity_changed: ". */
    data class Coded(val code: String, val message: Res) : PlayerMessage
    /** Text the shared module names (an app-built error's [ApiResult.Error.text]), with its [english] for logs. */
    data class Shared(val text: UiText, val english: String) : PlayerMessage
    /** The Direct-unavailable stop: [message] above a Switch to Automatic button. */
    data class DirectUnavailable(val message: Res) : PlayerMessage
}

@Composable
fun PlayerMessage.text(): String = when (this) {
    is PlayerMessage.Res -> stringResource(id, *args.toTypedArray())
    is PlayerMessage.Raw -> text
    is PlayerMessage.Coded -> code + message.text()
    is PlayerMessage.Shared -> text.text()
    is PlayerMessage.DirectUnavailable -> message.text()
}

/** [PlayerMessage.text] outside composition, for text built when an event happens. */
fun PlayerMessage.text(context: android.content.Context): String = when (this) {
    is PlayerMessage.Res -> context.getString(id, *args.toTypedArray())
    is PlayerMessage.Raw -> text
    is PlayerMessage.Coded -> code + message.text(context)
    is PlayerMessage.Shared -> text.text(context)
    is PlayerMessage.DirectUnavailable -> message.text(context)
}

/**
 * A failed subtitle-tools request: the server's message as written, the
 * shared network text for a request with no answer, else [fallback].
 */
private fun ApiResult<*>.subtitleToolsError(@StringRes fallback: Int): PlayerMessage = when (this) {
    is ApiResult.Error -> text?.let { PlayerMessage.Shared(it, message) }
        ?: message.takeIf { it.isNotBlank() }?.let(PlayerMessage::Raw) ?: PlayerMessage.Res(fallback)
    is ApiResult.NetworkError -> PlayerMessage.Res(if (isTimeout) CommonR.string.catalog_error_timeout else CommonR.string.catalog_error_network)
    is ApiResult.Success -> PlayerMessage.Res(fallback)
}

/**
 * An episode's line in the media notification, "Series - S01E02", kept in
 * parts so the season and episode tag is translated where it is shown. A
 * date-labeled series ([episodeLabels] `air_date`, sports) shows the
 * episode's [airDate] in place of the tag.
 */
data class MobileEpisodeSubtitle(
    val seriesTitle: String,
    val season: Int,
    val episode: Int,
    val episodeLabels: String? = null,
    val airDate: String? = null,
)

/** [PlayerViewModel.PlayerUiState.subtitle] for display: the episode line in the app language, else as stored. */
@Composable
internal fun PlayerViewModel.PlayerUiState.displaySubtitle(): String = subtitleEpisode?.let {
    it.seriesTitle + " - " + EpisodeLabel.text(it.season, it.episode, it.episodeLabels, it.airDate).text()
} ?: subtitleYear?.let { LocaleFormat.integer(it, currentNumberLocale()) } ?: subtitle

/** [displaySubtitle] outside composition, for a stream mounted while the phone is locked. */
internal fun PlayerViewModel.PlayerUiState.displaySubtitle(context: Context): String = subtitleEpisode?.let {
    it.seriesTitle + " - " + EpisodeLabel.text(it.season, it.episode, it.episodeLabels, it.airDate).text(context)
} ?: subtitleYear?.let { LocaleFormat.integer(it) } ?: subtitle

/** For logs and the debug test hook: the message in English, as before the catalog (the resource id without one). */
internal val PlayerMessage.debugText: String
    get() = when (this) {
        is PlayerMessage.Res -> EnglishText.string(id, *args.toTypedArray()) ?: "res:$id"
        is PlayerMessage.Raw -> text
        is PlayerMessage.Coded -> code + message.debugText
        is PlayerMessage.Shared -> english
        is PlayerMessage.DirectUnavailable -> message.debugText
    }

/** A transient remote "display_message"; [id] makes repeats re-trigger the toast. */
data class RemoteMessage(val id: Long, val notice: RemoteCommandNotice)

internal fun selectedServerSubtitleTrackIndex(
    selectedOrdinal: Int,
    subtitleTracks: List<PlayerSubtitleInfo>,
): Int? = when (selectedOrdinal) {
    -1 -> -1
    // A downloaded file's own tracks and saved sidecars carry local menu
    // indexes that name no server subtitle; let the server apply preferences.
    else -> subtitleTracks.getOrNull(selectedOrdinal)
        ?.takeUnless { it.isOfflineLocalSubtitleRow() }
        ?.index
}

data class PlaybackClock(
    val position: Double,
    val duration: Double,
    val bufferedPosition: Double,
)

internal class InitialPlayerLoadGate {
    private val claimed = AtomicBoolean(false)

    fun claim(): Boolean = claimed.compareAndSet(false, true)
}

internal class SubtitleRefreshGate {
    private var lastAppliedNonce = 0

    fun claim(nonce: Int): Boolean {
        if (nonce <= 0 || nonce == lastAppliedNonce) return false
        lastAppliedNonce = nonce
        return true
    }

    fun reset() {
        lastAppliedNonce = 0
    }
}

internal fun PlayerViewModel.PlayerUiState.withoutPlaybackClock(): PlayerViewModel.PlayerUiState =
    copy(position = 0.0, duration = 0.0, bufferedPosition = 0.0)

internal fun PlayerViewModel.PlayerUiState.toPlaybackClock(): PlaybackClock =
    PlaybackClock(
        position = position,
        duration = duration,
        bufferedPosition = bufferedPosition,
    )

internal fun PlayerViewModel.PlayerUiState.withPlaybackClock(clock: PlaybackClock): PlayerViewModel.PlayerUiState =
    copy(
        position = clock.position,
        duration = clock.duration,
        bufferedPosition = clock.bufferedPosition,
    )

/**
 * The audio ordinal to send the server, from the picker row that was chosen.
 *
 * Audio is addressed by ORDINAL into `audio_tracks`. Unlike subtitles, audio
 * tracks carry no index on the wire — a probe of the server returns
 * `{"title":"English DTS 5.1","language":"en","codec":"dts",...}` with no
 * `index`, so [AudioTrack.index] deserialises to its `0` default on every row.
 *
 * This used to read `audioTracks.getOrNull(ordinal).index`, which therefore
 * evaluated to 0 for every track: every explicit audio pick asked the server
 * for track 0, so choosing the second language played the first.
 */
/**
 * The durable fingerprint for a committed audio choice.
 *
 * [committedAudioTrackIndex] is an ORDINAL into [audioTracks]. Resolving it
 * against `AudioTrack.index` matched nothing for any ordinal above zero -- the
 * wire carries no audio index -- so the chosen track was silently never
 * persisted and reopening the item lost it.
 */
internal fun mobileAudioTrackPersistenceUpdate(
    committedAudioTrackIndex: Int?,
    audioTracks: List<AudioTrack>,
    originalDownload: Boolean = false,
): TrackSelectionFingerprintUpdate = committedAudioTrackIndex
    ?.let(audioTracks::getOrNull)
    // Offline manifests number audio rows by position. The online catalog
    // omits this field, so its source-track fingerprints use the default 0.
    ?.let { if (originalDownload) it.copy(index = 0) else it }
    ?.let(::audioTrackFingerprint)
    ?.let(TrackSelectionFingerprintUpdate::Set)
    ?: TrackSelectionFingerprintUpdate.Preserve

/** A subtitle the viewer asked for on one file, Off included. */
internal data class ChosenSubtitle(val fileId: Int?, val identity: SubtitleIdentity)

/**
 * What a commit on [fileId] writes to that file's subtitle memory: the
 * subtitle that plays when it is [chosen], in whatever form the server
 * delivers it. Anything else was decided by Auto or by the server, and saving
 * it would bring it back as the viewer's pick, ahead of a subtitle language
 * they set later.
 */
internal fun mobileSubtitlePersistenceUpdate(
    committed: SubtitleIdentity,
    fileId: Int?,
    chosen: ChosenSubtitle?,
): TrackSelectionFingerprintUpdate {
    val chosenTrack = chosen?.identity?.takeIf { chosen.fileId == fileId }
    val serverIndex = chosenTrack?.serverTrackIndex() ?: -1
    val chosenPlays = chosenTrack?.playsAs(committed) == true ||
        serverIndex >= 0 && serverIndex == committed.serverTrackIndex()
    return if (chosenPlays) {
        TrackSelectionFingerprintUpdate.Set(encodeSubtitleIdentityPreference(committed))
    } else {
        TrackSelectionFingerprintUpdate.Preserve
    }
}

internal fun selectedServerAudioTrackIndex(
    selectedOrdinal: Int,
    audioTracks: List<AudioTrack>,
): Int? = selectedOrdinal.takeIf { it in audioTracks.indices }

/** Inverse of [selectedServerAudioTrackIndex]: both are the same ordinal. */
internal fun selectedAudioTrackOrdinal(
    selectedServerIndex: Int,
    audioTracks: List<AudioTrack>,
): Int = selectedServerIndex.takeIf { it in audioTracks.indices } ?: 0

// BufferingQualityPlayerAdapter is a Media3 listener, so it carries @UnstableApi.
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlayerViewModel(
    private val videoPlaybackCoordinator: VideoPlaybackSessionCoordinator,
    private val catalogRepository: CatalogRepository,
    private val playbackSessionManager: PlaybackSessionManager,
    private val playbackAnalytics: PlaybackAnalyticsListener,
    private val profileRepository: ProfileRepository,
    private val personalDataRepository: PersonalDataRepository,
    private val capabilityDetector: PlaybackCapabilityDetector,
    private val offlineMediaResolver: OfflineMediaResolver,
    private val serverRegistry: ServerRegistry,
    // Pre-play reachability gate (issue #33): drives Retry's fresh probe.
    private val serverReachabilityMonitor: ServerReachabilityMonitor,
    // Phase 1 Phase 0-infra dependencies:
    private val playerSettingsStore: PlayerSettingsStore,
    private val introAutoSkipController: IntroAutoSkipController,
    // The recap and credits pill: a second instance, always under the `ask` table.
    private val segmentSkipController: IntroAutoSkipController,
    private val sessionLifecycle: PlaybackSessionLifecycle,
    // Phase 2 sleep timer:
    private val sleepTimer: SleepTimerController,
    // Subtitle suite (search/download + AI translate):
    private val subtitlesRepository: SubtitlesRepository,
    // Track B: durable offline-safe position (resume + outbox sync).
    private val userItemStatePort: org.siloserver.silo.repository.port.UserItemStatePort,
    private val finalPlaybackPositionWriter: FinalPlaybackPositionWriter,
    // iOS PlayerNextUpScreen On Deck carousel — home continue-watching pool.
    private val sectionRepository: org.siloserver.silo.repository.SectionRepository? = null,
    // Google Cast (Chromecast) Tier-2 session preparer. Optional so existing
    // unit tests that construct the VM directly stay source-compatible.
    private val castPlaybackPreparer: org.siloserver.silo.common.player.cast.CastPlaybackPreparer? = null,
    // Profile-wide seek intervals (settings revision 9). Optional so unit
    // tests that construct the VM directly keep the legacy fixed intervals.
    private val seekIntervalStore: org.siloserver.silo.common.settings.SeekIntervalStore? = null,
    // Cached active profile; offline playback reads subtitle preferences from
    // it instead of waiting on the server. Optional for the same reason.
    private val activeProfileStore: org.siloserver.silo.model.profile.ActiveProfileStore? = null,
    // Shuffle: the server picks what plays next. Optional for the same reason.
    private val shuffleFeatureStore: org.siloserver.silo.model.feature.ShuffleFeatureStore? = null,
    // The network, for the cellular quality pair. Optional for the same reason.
    private val networkEvidenceProvider: PlaybackNetworkEvidenceProvider = PlaybackNetworkEvidenceProvider.None,
    // When the video's requests last received a byte, so the buffering-quality
    // adapter can tell a dead link from a slow one. Optional for the same reason.
    private val throughputMeter: org.siloserver.silo.common.player.PlaybackThroughputMeter? = null,
    /** Remembers a manual audio or subtitle choice for the whole series on the server. */
    private val seriesTrackChoiceWriter: org.siloserver.silo.common.settings.SeriesTrackChoiceWriter? = null,
    /** Tells the series page which episode to land on. Optional for the same reason. */
    private val seriesPlaybackReturns: SeriesPlaybackReturns? = null,
    /** The server's seek-bar previews. Optional for the same reason as the others. */
    trickplayManifests: org.siloserver.silo.playback.trickplay.TrickplayManifestSource? = null,
    private val remoteDevices: RemoteDevices? = null,
    /** Reads the second subtitle track. Optional for the same reason as the others. */
    secondarySubtitleLoader: SecondarySubtitleLoader? = null,
) : ViewModel() {

    // Last load request, replayed by the "Can't reach server" Retry / Try Anyway.
    private var lastLoadArgs: LoadArgs? = null
    // Route semantics are separate from resolved playback state. In particular,
    // a null file/track means automatic selection and must remain null after the
    // first successful resolution; recovery reloads must not turn it explicit.
    private val routeIntentState = MobilePlayerRouteIntentState()
    private var pendingAuthoritativeSubtitleDownloadId: Int? = null
    private val authoritativeSubtitleReadyRows = mutableMapOf<Pair<String, Int>, PlayerSubtitleInfo>()

    private data class LoadArgs(
        val contentId: String,
        val preferredFileId: Int?,
        val versionChosen: Boolean,
        val preferredQuality: String?,
        val initialAudioTrackIndex: Int?,
        val initialSubtitleTrackIndex: Int?,
        val resumePositionOverride: Double?,
        val suppressResumeRewind: Boolean,
        val preservePaused: Boolean?,
        val room: WatchPartyPlaybackContext? = null,
        val remote: Boolean = false,
        val streams: Boolean = false,
    )

    internal fun currentExternalRouteTarget(): MobilePlayerRouteTarget? =
        mobilePlayerRouteTarget(routeIntentState.current, _uiState.value)

    companion object {
        private const val TAG = "PlayerViewModel"

        /** The app's ordinary network-failure classification, which a Silo Direct `replan` sends. */
        private const val DIRECT_PATH_FAILURE_CLASSIFICATION = "transport_stall"

        /** The failure's message to the server; never the action's reason, and never shown. */
        private const val DIRECT_PATH_FAILURE_NOTICE = "The media path stopped responding."
        val SERVER_UNREACHABLE_MESSAGE = PlayerMessage.Res(CommonR.string.player_error_serverUnreachable)
        /** Play Downloaded was chosen and that file is no longer on this device. */
        val DOWNLOAD_REMOVED_MESSAGE = PlayerMessage.Res(CommonR.string.downloads_offlineDetail_removed)
        // Error screens say what happened in plain words; the request URL and
        // the library's exception text go to the log only.
        val DAMAGED_VIDEO = PlayerMessage.Res(CommonR.string.player_error_damagedVideo)
        private val PLAYBACK_FAILED_MESSAGE = PlayerMessage.Res(CommonR.string.player_error_playbackFailed)
        private val SEEK_FAILED_MESSAGE = PlayerMessage.Res(CommonR.string.player_error_seekFailed)
        private val SEEK_UNSUPPORTED_MESSAGE = PlayerMessage.Res(CommonR.string.player_error_seekUnsupported)
        private const val CONTROLS_AUTO_HIDE_MS = 5_000L
        // Record a durable position roughly every 10s of content time (matches the
        // server reporter cadence) to bound DB/outbox churn.
        private const val POSITION_RECORD_INTERVAL_SEC = 10.0
        // How close to the end counts as the end when a file has no credits marker.
        private const val FINISHED_TOLERANCE_SEC = 10.0
        private const val MAX_TRANSIENT_NETWORK_RETRIES = 1
        // How long an outage's check that the server answers again may take.
        private const val SERVER_CHECK_TIMEOUT_MS = 10_000L
        private const val SEEK_SETTLE_DEADLINE_MS = 15_000L
        // How often a Restore quality checks whether the replan in flight has ended.
        private const val BUFFERING_RESTORE_POLL_MS = 250L
        // Up-next auto-play countdown length (matches TV's NEXT_UP_COUNTDOWN_SECONDS).
        const val UP_NEXT_COUNTDOWN_SECONDS = 10

        /** Credits that end this close to the end of the file run to its end. */
        private const val CREDITS_TO_END_TOLERANCE_SECONDS = 0.5
        private const val UP_NEXT_START_TIMEOUT_MS = 15_000L
        val SHUFFLE_CONTINUE_FAILED = CommonR.string.upNext_shuffleContinueFailed
        val SHUFFLE_PICK_FAILED = CommonR.string.upNext_pickAnotherFailed
        /** iOS resolveOnDeckItems: section pools feeding the On Deck carousel. */
        // Stored orientation-mode values — raw-value parity with iOS
        // `PlayerOrientationMode` so the device-scoped setting round-trips.
        private const val ORIENTATION_MODE_LANDSCAPE_LOCKED = "landscapeLocked"
        private const val ORIENTATION_MODE_ROTATE_FREELY = "rotateFreely"

        /**
         * The phone player's fixed intervals before revision 9. Kept for older
         * servers (and until discovery answers) instead of the contract default.
         */
        val LEGACY_VIDEO_SEEK_INTERVALS = org.siloserver.silo.model.settings.SeekIntervalPair(10, 10)
    }

    /**
     * Resolved next episode for the Up Next card (mirrors TV's NextEpisodeState).
     * Populated by [resolveNextEpisode]; null for movies / last episodes.
     */
    /** One On Deck carousel entry (iOS nextUpCarouselItems parity). */
    data class OnDeckItem(
        val contentId: String,
        val title: String,
        val subtitle: String?,
        val artUrl: String?,
        val artThumbhash: String?,
        val progressFraction: Float?,
        /** An episode the profile has not started (spoiler protection). */
        val isUnwatchedEpisode: Boolean = false,
        val imageIsEpisodeStill: Boolean? = null,
        /**
         * The parts of an episode's [subtitle] ("S2·E4 — Title"); the card
         * builds the line from these in the app language. [subtitle] keeps
         * the English form.
         */
        val episodeLine: OnDeckEpisodeLine? = null,
        /** The release year of a title that isn't an episode; the card formats it when drawn (D77). */
        val year: Int? = null,
    )

    /** A date-labeled series ([episodeLabels] `air_date`, sports) shows [airDate] in place of the numbers. */
    data class OnDeckEpisodeLine(
        val season: Int,
        val episode: Int,
        val title: String?,
        val episodeLabels: String? = null,
        val airDate: String? = null,
    )

    data class NextEpisodeInfo(
        val contentId: String,
        val seasonNumber: Int,
        val episodeNumber: Int,
        val title: String?,
        val stillUrl: String?,
        val stillThumbhash: String?,
        val runtimeMinutes: Int,
        val seriesTitle: String? = null,
        /** The series' `episode_labels`; "air_date" (sports) shows [airDate] in place of the numbers. */
        val episodeLabels: String? = null,
        /** The episode's air date, YYYY-MM-DD. */
        val airDate: String? = null,
        val overview: String? = null,
        /** Not started by this profile; spoiler protection may hide [overview]. */
        val isUnwatched: Boolean = true,
        /** False for a shuffled movie, which has no season or episode line. */
        val isEpisode: Boolean = true,
    ) {
        val label: String
            get() = if (!isEpisode) {
                title.orEmpty()
            } else {
                "S$seasonNumber·E$episodeNumber" + (title?.let { " — $it" } ?: "")
            }
    }

    /**
     * Set while a shuffle plays: the Up Next card announces the server's
     * random pick from the scope [scopeLabel] names, and the player offers no
     * sequential next episode.
     */
    data class ShuffleUiState(
        /** Null until the shuffle has been read. */
        val scopeLabel: org.siloserver.silo.playback.ShuffleScopeLabel? = null,
        val pickingAnother: Boolean = false,
        /** A transient failure to continue or pick another. */
        @StringRes val message: Int? = null,
    )

    /** What is known about the item after this one while [PlayerUiState.nextEpisode] is null. */
    enum class NextUpLookup {
        /** Never looked up: a movie, or a downloaded file. */
        NotRun,
        Loading,

        /** The lookup answered: nothing follows. */
        Nothing,
        Failed,
    }

    data class PlayerUiState(
        val isLoading: Boolean = true,
        val error: PlayerMessage? = null,
        /**
         * Distinct "Can't reach server" state (issue #33): when true, [error]
         * carries the reachability message and the error surface offers Retry
         * (fresh probe + reload) plus a Try Anyway escape hatch, rather than a
         * generic failure.
         */
        val serverUnreachable: Boolean = false,
        /** The [error] that trying again cannot help with: the server said so, or the server is too old. */
        val finalError: PlayerMessage? = null,
        /**
         * Transient, dismissable message for a failed quality/version switch.
         * Unlike [error] it does NOT gate the video surface — the previous
         * version keeps playing underneath, so the viewer isn't dropped to a
         * black screen for a switch that simply couldn't be honored.
         */
        val versionSwitchMessage: PlayerMessage? = null,
        val title: String = "",
        val subtitle: String = "",
        /** Set when [subtitle] is an episode line; [displaySubtitle] shows it translated. */
        val subtitleEpisode: MobileEpisodeSubtitle? = null,
        /** The playing episode's series `episode_labels` from /watch; "air_date" (sports) labels it by [episodeAirDate]. */
        val episodeLabels: String? = null,
        /** The playing episode's air date from /watch, YYYY-MM-DD. */
        val episodeAirDate: String? = null,
        /** Set when [subtitle] is a title's year; [displaySubtitle] writes it in the app's digits (D77). */
        val subtitleYear: Int? = null,
        val seriesTitle: String? = null,
        /** Catalog item type ("movie", "episode", …), for the controls' "MOVIE · 2026" line. */
        val contentType: String? = null,
        /**
         * Artwork URL used for the Now Playing lock-screen / Bluetooth /
         * notification surface. Sourced from `WatchDetail.backdropUrl` with
         * `posterUrl` fallback. Threaded into MediaItem.MediaMetadata so
         * the MediaSession publishes it to the OS. Mirrors iOS phone's
         * `NowPlayingController.setArtworkURL`.
         */
        val artworkUrl: String? = null,
        val sessionId: String? = null,
        val playMethod: PlayMethod? = null,
        val playbackPlan: PlaybackExecutionPlan? = null,
        /** The quality preference the playing plan was built for; null is Auto. */
        val committedQualityPreference: String? = null,
        /**
         * The preference the session plays at when the viewer picked none:
         * the route's, or the saved settings for the connection it started
         * on. The Quality menu lights Auto only when this is "auto".
         */
        val sessionQualityPreference: String? = null,
        val requestHeaders: Map<String, String> = emptyMap(),
        /** The plan's session when the stream may take the account header on a proxy origin; mounts with [requestHeaders]. */
        val authorizedMediaOriginSessionId: String? = null,
        val delivery: PlaybackDelivery? = null,
        val streamUrl: String? = null,
        val container: String? = null,
        val serverUrl: String = "",
        val accessToken: String = "",
        val startPosition: Double = 0.0,
        /**
         * Monotonic identity for the media currently mounted in Media3. Server
         * recovery can legitimately return an otherwise-equal URL and plan, so
         * this nonce is part of PlayerScreen's mount key to guarantee a remount.
         */
        val mediaMountGeneration: Long = 0L,
        val position: Double = 0.0,
        val duration: Double = 0.0,
        // Server-declared source runtime (0 when the server didn't provide one).
        // Authoritative ceiling for engine position/duration reports; unlike
        // [duration] it is never touched by player callbacks, so an in-progress
        // transcode's short window can't shrink it.
        val serverDuration: Double = 0.0,
        val bufferedPosition: Double = 0.0,
        val isPlaying: Boolean = false,
        val isPaused: Boolean = false,
        val subtitleTracks: List<PlayerSubtitleInfo> = emptyList(),
        val audioTracks: List<AudioTrack> = emptyList(),
        val selectedAudioIndex: Int = 0,
        val selectedSubtitleIndex: Int = -1,
        val committedSubtitleIdentity: SubtitleIdentity = SubtitleIdentity.Off,
        val pendingSubtitleIdentity: SubtitleIdentity? = null,
        val localSubtitleMountIdentity: SubtitleIdentity? = null,
        val subtitleApplying: Boolean = false,
        val intro: TimeRange? = null,
        val credits: TimeRange? = null,
        val recap: TimeRange? = null,
        val preview: TimeRange? = null,
        /** Every marker occurrence; null from servers that send only the singular fields. */
        val markerSegments: List<MarkerSegment>? = null,
        /**
         * Chapters from the selected FileVersion (server-extracted via FFprobe
         * at ingest). Empty list when the file has no embedded chapters. The
         * settings-sheet "Chapters" affordance opens a list of these and seeks
         * the player to `startSeconds` on tap. Mirrors iOS phone behavior.
         */
        val chapters: List<VersionChapter> = emptyList(),
        val showControls: Boolean = true,
        val isBuffering: Boolean = false,
        val versions: List<FileVersion> = emptyList(),
        val selectedVersionIndex: Int = 0,
        val contentId: String = "",
        val seriesId: String? = null,
        val seasonNumber: Int? = null,
        val episodeNumber: Int? = null,
        // F2 next-episode auto-advance: resolved next episode + Up Next card.
        val nextEpisode: NextEpisodeInfo? = null,
        val nextUpLookup: NextUpLookup = NextUpLookup.NotRun,
        val onDeckItems: List<OnDeckItem> = emptyList(),
        val showUpNext: Boolean = false,
        /** Keep the outgoing frame/card mounted until the successor renders. */
        val isNextUpTransitioning: Boolean = false,
        /** True once the stream has actually ended (STATE_ENDED) while the card shows. */
        val upNextVideoEnded: Boolean = false,
        /** Skip Credits opened the card over credits the viewer won't sit through. */
        val upNextOverCredits: Boolean = false,
        /** Playback stopped before the title's end; [upNextVideoEnded] stays false. */
        val upNextEarlyEnd: EarlyEndReason? = null,
        /** Remaining auto-play countdown seconds; null = no countdown (gated / auto-play off). */
        val upNextCountdownSeconds: Int? = null,
        /** Why [nextEpisode] did not start. Up Next came back to let the viewer choose. */
        val upNextStartFailure: PlayerMessage? = null,
        val shuffle: ShuffleUiState? = null,
        val preferredAudioLanguage: String? = null,
        val preferredTextLanguage: String? = null,
        /**
         * The subtitle language a download lists first. Apart from
         * [preferredTextLanguage], which also makes the player pick a track.
         */
        val offlineSubtitleLanguage: String? = null,
        /**
         * Bumped whenever refreshSubtitles merges new downloaded tracks into
         * [subtitleTracks]. PlayerScreen watches this to rebuild the MediaItem
         * (subtitle configs are baked in at build time) and re-prepare at the
         * current position.
         */
        val subtitleRefreshNonce: Int = 0,
        /**
         * Grows per sync key each time a syncable subtitle's timing changed
         * and its cues must be fetched again. The mount that carries a
         * revision reports it back, so sync feedback knows the new cues show.
         */
        val subtitleCueRevisions: Map<String, Int> = emptyMap(),
        /**
         * True when [audioTracks] come from a download's offline manifest and
         * list the local file's own audio tracks in file order, so an audio
         * choice selects the Media3 audio group at the same position.
         */
        val offlineAudioByPosition: Boolean = false,
        // Live player statistics for phone diagnostics. Populates field-by-field
        // as PlaybackAnalyticsListener emits decoder, format, bandwidth, and
        // dropped-frame events.
        val stats: PlayerStatsSnapshot = PlayerStatsSnapshot(),
        // The item whose first frame (or, for audio, first play) has shown.
        // Until it matches [contentId] the item is on its first load: no
        // controls, only the spinner. A retry, renewal, reconnect or replan
        // keeps the content id, so only a new item brings that state back.
        val startedContentId: String? = null,
    ) {
        /** The current item has not shown its first frame yet; see [startedContentId]. */
        val awaitingFirstFrame: Boolean
            get() = startedContentId != contentId

        /** The marker occurrences the skip controls read. */
        val markerTimeline: MarkerTimeline by lazy {
            MarkerTimeline.resolve(markerSegments, intro = intro, credits = credits, recap = recap, preview = preview)
        }

        /**
         * The series or movie Next Up says the viewer finished: nothing
         * follows it, and playback reached its end credits or its end. Null
         * otherwise, as for a stream that stopped early.
         */
        val finishedTitle: String?
            get() {
                if (nextEpisode != null || shuffle != null || duration <= 0.0) return null
                val end = markerTimeline.endCreditsStart(duration, isEpisode = contentType == "episode")
                    ?: (duration - FINISHED_TOLERANCE_SEC)
                if (position < end) return null
                // Another part of a title split across files is still to come.
                val fileId = versions.getOrNull(selectedVersionIndex)?.fileId
                if (org.siloserver.silo.playback.nextPlaybackPartFileId(versions, fileId) != null) return null
                // An offline download may not know what it is; say nothing then.
                val finished = when (contentType) {
                    "episode" -> seriesTitle.takeIf { nextUpLookup == NextUpLookup.Nothing }
                    "movie" -> title
                    else -> null
                }
                return finished?.takeIf { it.isNotBlank() }
            }

        /**
         * Media file id of the active version — the id the subtitle
         * search/download/AI endpoints key on. Flows from
         * WatchDetail.versions[selectedVersionIndex].fileId (set by
         * applySessionToState and onSelectVersion).
         */
        val mediaFileId: Int?
            get() = versions.getOrNull(selectedVersionIndex)?.fileId

        /**
         * Up Next stands over an item whose playback is over: the next one did
         * not start, or is being tried again. Its stream can still be mounted,
         * on a session the server has closed, and must not play. After an early
         * end Keep Watching starts the item again.
         */
        val finishedBehindUpNext: Boolean
            get() = showUpNext && streamUrl == null

        /** The active version's subtitles in the title page's order, which a start's subtitle pick is a position in. */
        val catalogSubtitleTracks: List<SubtitleTrack>
            get() = versions.getOrNull(selectedVersionIndex)?.subtitleTracks.orEmpty()
    }

    private val _uiState = MutableStateFlow(PlayerUiState())
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()
    val presentationState: StateFlow<PlayerUiState> = uiState
        .map(PlayerUiState::withoutPlaybackClock)
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = _uiState.value.withoutPlaybackClock(),
        )
    val playbackClock: StateFlow<PlaybackClock> = uiState
        .map(PlayerUiState::toPlaybackClock)
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = _uiState.value.toPlaybackClock(),
        )

    /**
     * The subtitle the viewer asked for, by content id: picked here or on the
     * title page, or added by a search or AI job they started. No entry while
     * Auto decides. Keyed because the last write of one item can run after the
     * next one has started loading.
     */
    private val chosenSubtitles = java.util.concurrent.ConcurrentHashMap<String, ChosenSubtitle>()

    /** Whether this title was opened with a subtitle the viewer picked on its page. */
    private var openedWithSubtitlePick = false

    private val mobileSubtitleTransactions = MobileSubtitleTransactionAdapter(
        scope = viewModelScope,
        // An Auto picked in the player takes the saved cap for the connection;
        // a picked rung takes its own bitrate.
        stagedPort = PlaybackSessionManagerMobileSubtitleStagedReplanPort(
            playbackSessionManager,
            inPlayerQuality = { preference ->
                playerSettingsStore.inPlayerQualityPair(
                    preference,
                    tier = networkEvidenceProvider.snapshot().networkTier,
                    available = playbackSessionManager.activeVideoAvailableQualities(),
                )
            },
            onPausedTimeout = { sessionId ->
                // A late answer about a session this player moved on from
                // must not end the playback that replaced it.
                if (_uiState.value.sessionId == sessionId) leaveServerEndedSession(PlaybackServerEnd.PAUSED_TIMEOUT)
            },
            onDirectUnavailable = { sessionId -> stopDirectUnavailable(sessionId) },
        ),
        persistencePort = object : MobileSubtitlePersistencePort {
            override suspend fun persist(
                committed: CommittedSubtitle,
                context: MobileSubtitlePlaybackContext,
            ): Boolean {
                // A channel play leaves the library title's remembered tracks alone.
                if (!writesLibraryState) return true
                sendCommittedSeriesWrites(committed)
                val writeScope = context.writeScope ?: return false
                val audioUpdate = mobileAudioTrackPersistenceUpdate(
                    committedAudioTrackIndex = committed.audioTrackIndex,
                    audioTracks = context.audioTracks,
                )
                return userItemStatePort.recordTrackSelection(
                    scope = writeScope,
                    contentId = context.contentId,
                    fileId = context.mediaFileId,
                    audioUpdate = audioUpdate,
                    subtitleUpdate = mobileSubtitlePersistenceUpdate(
                        committed = committed.identity,
                        fileId = context.mediaFileId,
                        chosen = chosenSubtitles[context.contentId],
                    ),
                )
            }
        },
        onSnapshotChanged = ::applyMobileSubtitleSnapshot,
        onCommittedPlayback = ::adoptMobileSubtitlePlayback,
        onEmbeddedSubtitleFailure = { serverIndex ->
            startProtocolV3Replan(
                classification = "subtitle_embedded_failed",
                notice = "Embedded subtitles couldn't load. Retrying with a sidecar.",
                state = _uiState.value,
                subtitleTrackIndexOverride = serverIndex,
            )
        },
        onHlsRenditionSubtitleFailure = { serverIndex ->
            startProtocolV3Replan(
                classification = SUBTITLE_HLS_RENDITION_FAILED_CLASSIFICATION,
                notice = "Embedded subtitles couldn't load. Retrying with a sidecar.",
                state = _uiState.value,
                subtitleTrackIndexOverride = serverIndex,
            )
        },
        onCommittedPlaybackFailure = ::recoverFromSubtitleAdoptionFailure,
        hasMountableTracks = ::hasMountableTextTracks,
        canSwitchInPlace = { committed, target ->
            val state = _uiState.value
            canSwitchSubtitleInPlace(state.playbackPlan, state.subtitleTracks, committed, target)
        },
        isLocallyMountable = ::isMountedTextTrack,
    )

    /**
     * Explicit user/app seek commands. PlayerScreen collects this flow and
     * calls MediaController.seekTo. Keeping it separate from uiState.position
     * prevents routine progress samples from becoming seek commands.
     */
    private val seekRequestChannel = Channel<Double>(capacity = Channel.BUFFERED)
    val seekRequests: Flow<Double> = seekRequestChannel.receiveAsFlow()

    /**
     * Unconditional seek channel for room-driven corrective seeks. The normal
     * position mirror in PlayerScreen applies a 2.0s deadband (to avoid feedback
     * loops between playback-progress updates and user scrubs), but Watch Party
     * corrective seeks can be as small as the engine's 0.35s drift threshold and
     * MUST always reach the player. PlayerScreen collects this and calls
     * `mediaController.seekTo` with no deadband. See [seekImmediate].
     */
    private val immediateSeekChannel = Channel<Double>(capacity = Channel.BUFFERED)
    val immediateSeeks: Flow<Double> = immediateSeekChannel.receiveAsFlow()

    // ---- Remote session-control surface (driven by PlaybackRealtimeController) -----
    // The control socket can stop the session and display a message; neither has a
    // VM-owned channel today (teardown is screen-local, notice is lifecycle-owned),
    // so expose thin ones here.
    private val _remoteStopRequests = kotlinx.coroutines.flow.MutableSharedFlow<UiText?>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    /**
     * PlayerScreen collects this and tears the screen down (mirrors a back press),
     * showing the notice when there is one.
     */
    val remoteStopRequests: kotlinx.coroutines.flow.SharedFlow<UiText?> = _remoteStopRequests.asSharedFlow()

    private var remoteMessageCounter = 0L
    private val _remoteMessage = MutableStateFlow<RemoteMessage?>(null)
    /** A server "display_message" to surface transiently; null = nothing. */
    val remoteMessage: StateFlow<RemoteMessage?> = _remoteMessage.asStateFlow()

    /** Intro skip pill state. UI consumes this directly. */
    val introSkipState: StateFlow<IntroAutoSkipState> = introAutoSkipController.state

    /** Bumps whenever the pill's timer (re)starts, so the fill can re-anchor. */
    val introSkipCountdownRun: StateFlow<Int> = introAutoSkipController.countdownRun

    /** False while the pill is up but its timer is frozen by a pause. */
    val introSkipTimerRunning: StateFlow<Boolean> = introAutoSkipController.timerRunning

    /** Total seconds a fresh intro prompt runs for, for the fill's arithmetic. */
    val introSkipTotalSeconds: Int = introAutoSkipController.totalCountdownSeconds

    /** The recap and credits pill, timed like the intro pill. */
    val segmentSkipState: StateFlow<IntroAutoSkipState> = segmentSkipController.state
    val segmentSkipCountdownRun: StateFlow<Int> = segmentSkipController.countdownRun
    val segmentSkipTimerRunning: StateFlow<Boolean> = segmentSkipController.timerRunning

    private val touchLockActive = MutableStateFlow(false)

    fun onTouchLockChanged(locked: Boolean) {
        touchLockActive.value = locked
    }

    /**
     * Whether the overlay shows its controls, as PlayerOverlay draws them (it
     * owns the docked-menu and tabletop conditions). A skip pill that timed out
     * returns, untimed, while this is true and no scrub is running.
     */
    private val overlayControlsShown = MutableStateFlow(false)
    private val scrubbingNow = MutableStateFlow(false)
    private val skipPillControlsVisible = combine(overlayControlsShown, scrubbingNow) { shown, scrub ->
        shown && !scrub
    }.distinctUntilChanged()

    fun onOverlayControlsShownChanged(shown: Boolean) {
        overlayControlsShown.value = shown
    }

    // ---- Buffering quality ------------------------------------------------------
    //
    // Lowers quality when playback keeps buffering. The contract is the
    // server's docs/design/2026-10-17-buffering-quality.md; the controller owns
    // the rules, this ViewModel feeds it plans and sends its replans.

    private val bufferingQualityController = BufferingQualityController(
        scope = viewModelScope,
        clock = { SystemClock.elapsedRealtime() },
        onReplan = ::requestBufferingQualityReplan,
        onNotice = ::showBufferingQualityNotice,
        onPlanSummary = { playbackSessionManager.emitPlanSummary(it) },
        planThroughputKbps = playbackSessionManager::observedPlanThroughputKbps,
        onCleanWindowReset = { throughputMeter?.resetRecovery() },
    )

    /**
     * Feeds the controller from Media3. PlayerScreen attaches it to the
     * in-process ExoPlayer as a Player.Listener and an AnalyticsListener.
     */
    val bufferingQualityAdapter = BufferingQualityPlayerAdapter(
        bufferingQualityController.asPlaybackEventSink(),
        lastMediaByteAtMs = { throughputMeter?.lastByteAtMs() },
        loadingReplacement = { bufferingQualityController.loadingReplacement },
        onMediaLoadCompleted = { bytesLoaded, loadDurationMs, completedAtMs ->
            throughputMeter?.recordCompletedMediaLoad(bytesLoaded, loadDurationMs, completedAtMs)
        },
    )

    /** The buffering pill: the prompt, the undo, or nothing. */
    val bufferingPill: StateFlow<BufferingQualityPill> = bufferingQualityController.pill

    /** Bumps whenever the pill's timer (re)starts, so the fill can re-anchor. */
    val bufferingCountdownRun: StateFlow<Int> = bufferingQualityController.countdownRun

    /** False while the pill is up but its timer is frozen by a pause. */
    val bufferingTimerRunning: StateFlow<Boolean> = bufferingQualityController.timerRunning

    /** No pill can show: the player is in picture in picture or in the background. */
    private val playerViewHidden = MutableStateFlow(false)

    /** The overlay holds an AI subtitle failure notice ([onAiFailureNoticeChanged]). */
    private val aiFailureNoticeShown = MutableStateFlow(false)

    /**
     * The buffering notice. It waits while the player is out of view or a
     * session or AI subtitle failure notice holds the slot (the overlay ranks
     * those first).
     */
    private val bufferingNoticeSlot = BufferingQualityNoticeSlot(
        scope = viewModelScope,
        slotFree = combine(sessionLifecycle.notice, playerViewHidden, aiFailureNoticeShown) { other, hidden, aiFailure ->
            other == null && !hidden && !aiFailure
        },
        clock = { SystemClock.elapsedRealtime() },
    )

    /** A display-only buffering notice; the overlay supplies the copy. */
    val bufferingNotice: StateFlow<BufferingQualityNotice?> = bufferingNoticeSlot.notice

    /**
     * True while the controller acts on stalls: not in a Watch Party, where it
     * only times them because the room's own lower-quality offer applies, and
     * not for a downloaded file, which has no server plan to replan.
     */
    val bufferingQualityEnabled: Boolean get() = !inRoom && !bufferingQualityLocalPlayback
    private var bufferingQualityLocalPlayback = false

    /** The title the controller's answer, notice and re-offer wait belong to. */
    private var bufferingQualityContentId: String? = null

    /** The mount that plays the controller's own replan, until it is adopted. */
    private var bufferingReplanMount: Long? = null

    /** The mount of a same-plan reopen ([reopenSameRoute]), until it is applied: a reload, not a new plan. */
    private var bufferingReloadMount: Long? = null

    /** What the last adopted plan played at, for spotting the viewer's quality change. */
    private var bufferingQualityKey: BufferingQualityKey? = null

    /** The viewer's picks, so only the latest one settles the controller's pending pick. */
    private val bufferingPicks = BufferingQualityPicks(bufferingQualityController)
    private var lastMenuPick: BufferingQualityPicks.Pick? = null
    private var lastVersionPick: BufferingQualityPicks.Pick? = null

    /** A Restore quality waiting for the replan in flight. */
    private var bufferingRestoreJob: Job? = null

    /** Silo Direct's plan actions for the session this screen plays (contract v1 step 8). */
    private val directRecovery = object : org.siloserver.silo.common.player.DirectRecoveryTarget {
        override suspend fun recoverForDirect(sessionId: String): Boolean = withContext(Dispatchers.Main.immediate) {
            val state = _uiState.value
            val decision = org.siloserver.silo.common.player.directRecoveryDecision(
                showsSession = state.sessionId == sessionId,
                showsError = state.error != null,
                recoveryRunning = recoveryJob?.isActive == true || outageRecoveryJob?.isActive == true,
                seekInFlight = serverSeekRecoveryInFlight,
                loadInFlight = loadJob?.isActive == true,
            )
            // Not now: the manager asks again when that work ends (directRecoveryMayStart).
            if (decision != org.siloserver.silo.common.player.DirectRecoveryDecision.START) return@withContext false
            // The ordinary network-failure recovery; the manager sends the action's transport.
            startProtocolV3Replan(
                classification = DIRECT_PATH_FAILURE_CLASSIFICATION,
                notice = DIRECT_PATH_FAILURE_NOTICE,
                state = state,
            ) != null
        }

        override suspend fun playsOnFromBuffer(sessionId: String): Boolean = withContext(Dispatchers.Main.immediate) {
            val state = _uiState.value
            state.sessionId == sessionId && state.error == null && bufferingQualityAdapter.playsOnFromBuffer(
                remainingMs = ((state.duration - state.position) * 1_000).toLong().takeIf { state.duration > 0 },
            )
        }

        override suspend fun stopForDirect(sessionId: String): Boolean = withContext(Dispatchers.Main.immediate) {
            stopDirectUnavailable(sessionId)
        }

        override suspend fun restartForDirect(sessionId: String): Boolean = withContext(Dispatchers.Main.immediate) {
            val state = _uiState.value
            val args = lastLoadArgs
            if (!org.siloserver.silo.common.player.directRestartAccepted(state.sessionId == sessionId, state.error != null, hasLoad = args != null) || args == null) {
                return@withContext false
            }
            endSessionForDirect(sessionId, restart = true) { restartAt, wasPaused ->
                // A viewer who had paused stays paused: nobody asked for playback. A refused start
                // shows the stop, whose Switch to Automatic asks for this position.
                replayLoad(args.resumingAt(restartAt), force = false, preservePaused = wasPaused)
            }
        }
    }

    /**
     * Applies the manager's route change ([PlaybackSessionManager.routeChanges])
     * for the session this screen plays, whatever caused it: the same plan on
     * its new URLs, remounted where it plays, or the recovery of a failed plan
     * when there are none.
     */
    private fun applyRouteChange(sessionId: String, change: org.siloserver.silo.common.player.VideoRouteReturn) {
        val state = _uiState.value
        if (state.sessionId != sessionId) return
        when (change) {
            is org.siloserver.silo.common.player.VideoRouteReturn.Reopened -> {
                val reopened = change.session.subtitleUrls.orEmpty().associateBy { it.index }
                _uiState.update { current ->
                    current.copy(
                        playbackPlan = change.session.playbackPlan ?: current.playbackPlan,
                        streamUrl = change.plan.stream.url,
                        requestHeaders = change.plan.stream.effectiveRequestHeaders,
                        subtitleTracks = current.subtitleTracks.map { track ->
                            reopened[track.index]?.let { track.copy(url = it.url, sidecarUrl = it.sidecarUrl) } ?: track
                        },
                    )
                }
                // A screen on an error stays there; its URLs are current for a retry.
                if (_uiState.value.error == null) reopenSameRoute(_uiState.value, "client_retry=direct_route_changed")
            }
            org.siloserver.silo.common.player.VideoRouteReturn.Unavailable -> startProtocolV3Replan(
                classification = "source_unavailable",
                notice = "The playback route could not be opened again.",
                state = state,
            )
        }
    }

    /**
     * Stops [sessionId] for a direct-only device that lost its path, or whose
     * replan or seek came back on a path it may not use, and leaves the screen
     * on the Direct-unavailable stop a start that cannot run shows.
     */
    private fun stopDirectUnavailable(sessionId: String): Boolean =
        endSessionForDirect(sessionId, restart = false) { restartAt, _ -> directStopRestartAt = restartAt }

    /**
     * Stops [sessionId] for Silo Direct, then shows [failure], the Direct-unavailable
     * stop or, for a [restart], the loading state, and runs [then] with where
     * the session had got to ([directStopRestartPosition]) and whether the
     * viewer had it paused when the stop finished: read then, not when this
     * was asked, so a play, a pause or the sleep timer during the stop counts.
     */
    private fun endSessionForDirect(
        sessionId: String,
        restart: Boolean,
        failure: PlayerMessage? = null,
        then: (restartAt: Double?, wasPaused: Boolean) -> Unit = { _, _ -> },
    ): Boolean {
        if (_uiState.value.sessionId != sessionId) return false
        recoveryJob?.cancel()
        outageRecoveryJob?.cancel()
        val generation = playbackRecoveryGeneration
        val restartAt = directStopRestartPosition(stoppedAt = _uiState.value.position, requested = lastLoadArgs?.resumePositionOverride)
        viewModelScope.launch {
            val current = sessionLifecycle.stopTerminalSessionIfCurrent(
                expectedSessionId = sessionId,
                isCurrent = { generation == playbackRecoveryGeneration && _uiState.value.sessionId == sessionId },
            )
            if (!current) return@launch
            retainedOwnedSessionId = null
            nextUpTransitionGate.cancel()
            val wasPaused = _uiState.value.isPaused
            _uiState.update {
                it.copy(
                    error = if (restart) null else failure ?: directUnavailableMessage(),
                    // Nothing is mounted any more: the stats show no path.
                    stats = it.stats.copy(connectionPath = null),
                    showUpNext = false,
                    isNextUpTransitioning = false,
                    isLoading = restart,
                    isBuffering = false,
                    isPlaying = false,
                    isPaused = true,
                    sessionId = null,
                    playMethod = null,
                    playbackPlan = null,
                    delivery = null,
                    streamUrl = null,
                )
            }
            then(restartAt, wasPaused)
        }
        return true
    }

    /** These args resumed at [position], where playback stopped: no rewind on top of it. */
    private fun LoadArgs.resumingAt(position: Double?): LoadArgs = copy(
        resumePositionOverride = position,
        suppressResumeRewind = suppressResumeRewind || position != resumePositionOverride,
    )

    /** The Direct-unavailable stop's text: the device limit when that is why, else that Direct is unavailable. */
    private fun directUnavailableMessage(): PlayerMessage =
        PlayerMessage.DirectUnavailable(PlayerMessage.Res(directUnavailableMessageRes(SiloDirect.coordinator?.state?.value)))

    /** Where Switch to Automatic plays from, recorded as the stop is shown ([directStopRestartPosition]). */
    private var directStopRestartAt: Double? = null

    private val switchToAutomaticGate = SwitchToAutomaticGate()

    /**
     * The Direct-unavailable stop's Switch to Automatic: sets the active
     * account's connection path to Automatic, then plays the last load again
     * from where the stop recorded. The screen shows its loading state
     * meanwhile, and a second tap does nothing. Back leaves as before.
     */
    fun switchToAutomatic() {
        val args = lastLoadArgs ?: return
        val stop = _uiState.value.error as? PlayerMessage.DirectUnavailable ?: return
        if (!switchToAutomaticGate.tryBegin()) return
        val position = directStopRestartAt
        _uiState.update { it.copy(error = null, isLoading = true) }
        viewModelScope.launch {
            try {
                val switched = switchConnectionPathToAutomatic(playerSettingsStore, serverRegistry.activeAccountIds(), SiloDirect.states)
                if (!currentRoomContext.sameEpochAs(args.room)) return@launch
                if (!switched) {
                    // Nothing changed: the stop stays.
                    _uiState.update { it.copy(error = stop, isLoading = false) }
                    return@launch
                }
                replayLoad(args.resumingAt(position), force = false)
            } finally {
                switchToAutomaticGate.end()
            }
        }
    }

    /** `replacement_required` starts a new attempt once per failure. */
    private val replacementRestarts = org.siloserver.silo.common.player.ReplacementRestartGate()

    /** The same rule for a session the server no longer has; see [replaceMissingSession]. */
    private val missingSessionRenewals = org.siloserver.silo.common.player.ReplacementRestartGate()

    /** A Silo Direct `replan` action waiting for this screen's recovery may get it now that its work ended. */
    private fun Job.endsDirectRecoveryWait(): Job = apply {
        invokeOnCompletion { playbackSessionManager.directRecoveryMayStart() }
    }

    init {
        playbackSessionManager.attachDirectRecoveryTarget(directRecovery)
        // The stop's text follows Silo Direct while it shows: a device-limit refusal changes it.
        viewModelScope.launch {
            directUnavailableMessages(SiloDirect.states).collect { res ->
                _uiState.update { state ->
                    if (state.error !is PlayerMessage.DirectUnavailable) state
                    else state.copy(error = PlayerMessage.DirectUnavailable(PlayerMessage.Res(res)))
                }
            }
        }
        viewModelScope.launch {
            combine(playbackSessionManager.routeChanges, _uiState.map { it.sessionId }.distinctUntilChanged()) { changes, sessionId ->
                sessionId?.takeIf { it in changes }
            }.collect { sessionId ->
                sessionId?.let { playbackSessionManager.takeRouteChange(it) }?.let { applyRouteChange(sessionId, it) }
            }
        }
        // The session manager reads the stored mode itself; the controller
        // follows it here.
        viewModelScope.launch {
            playerSettingsStore.bufferingQualityModeFlow.collect { mode ->
                bufferingQualityController.setMode(mode)
            }
        }
        // A failed plan's summary goes out when the error shows, not at Retry
        // or exit.
        viewModelScope.launch {
            _uiState.map { it.error != null }
                .distinctUntilChanged()
                .collect { failed -> if (failed) bufferingQualityController.onPlaybackStopped() }
        }
        // At most one actionable pill: intro skip, the recap/credits skip pill
        // and Next Up outrank a buffering pill, which waits (or hides with its
        // timer frozen) while one shows, timed or returned with the controls.
        // Outside a Watch Party (the only place the controller runs) each
        // shows whenever this state says so; the marker pill mirrors
        // PlayerOverlay's own condition. A player in picture in picture or in
        // the background shows no pill at all: a prompt waits there the same
        // way, and an undo pill runs on unseen.
        viewModelScope.launch {
            combine(
                introAutoSkipController.state.map { it.isVisible },
                segmentSkipController.state.map { it.isVisible },
                _uiState.map { state -> state.showUpNext to state.isLoading },
                touchLockActive,
            ) { introVisible, segmentVisible, (upNext, loading), locked ->
                // Both a prompt and Restore must wait until input is possible.
                locked || introVisible || upNext || (segmentVisible && !loading)
            }
                .distinctUntilChanged()
                .collect { blocked ->
                    Log.i(TAG, "buffering_quality pill_blocked=$blocked")
                    bufferingQualityController.setOtherPillVisible(blocked)
                }
        }
        viewModelScope.launch {
            playerViewHidden.collect { bufferingQualityController.setViewHidden(it) }
        }
        viewModelScope.launch {
            var shownKind: String? = null
            bufferingQualityController.pill.collect { pill ->
                val kind = when (pill) {
                    BufferingQualityPill.Hidden -> null
                    is BufferingQualityPill.Prompt -> "prompt"
                    is BufferingQualityPill.Undo -> "undo"
                }
                if (kind == shownKind) return@collect
                if (kind == null) {
                    Log.i(TAG, "buffering_quality pill_hidden kind=$shownKind")
                } else {
                    Log.i(TAG, "buffering_quality pill_shown kind=$kind")
                }
                shownKind = kind
            }
        }
        // Offline is an outage, which the reconnect path owns, not a stall.
        viewModelScope.launch {
            networkEvidenceProvider.updates
                .map { it.connected }
                .distinctUntilChanged()
                .collect { bufferingQualityAdapter.onNetworkAvailable(it) }
        }
    }

    /**
     * Transient player notice (server reconnecting, suspend warnings, etc.) emitted by
     * [PlaybackSessionLifecycle]. `null` means show nothing. UI consumes this directly.
     */
    val notice: StateFlow<PlayerNotice?> = sessionLifecycle.notice

    /**
     * Lifecycle session state. UI consumes this to drive the buffering spinner during
     * outage Reconnecting (which the underlying ExoPlayer can't observe).
     */
    val sessionState: StateFlow<SessionState> = sessionLifecycle.state

    // ---- Player settings flows (per-profile, DataStore-backed) -----------------
    val playbackSpeed: StateFlow<Double> = playerSettingsStore.playbackSpeedFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, 1.0)
    val videoGravity: StateFlow<String> = playerSettingsStore.videoGravityFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, "fit")
    /** Modulates "fit" only: expand past a letterbox that is encoded into the
     *  picture. Never changes what [videoGravity] itself stores or means. */
    val letterboxExpansion: StateFlow<String> =
        playerSettingsStore.letterboxExpansionFlow
            .stateIn(viewModelScope, SharingStarted.Eagerly, LetterboxExpansion.Default)
    // iOS parity (PlayerOrientationCoordinator): the phone player defaults to
    // landscape-locked; "rotateFreely" is the persisted opt-out written by the
    // HUD lock toggle. Any other stored value (including the legacy "auto"
    // default) locks, matching iOS's landscapeLocked default on new clients.
    // Null until the persisted preference has
    // actually arrived. PlayerScreen keys its requestedOrientation effect on
    // this and does NOTHING while null — the factory-scoped VM's first frame
    // would otherwise report the eager locked default and snap rotateFreely
    // users back to SENSOR_LANDSCAPE on every player entry.
    val orientationLockedResolved: StateFlow<Boolean?> = playerSettingsStore.orientationModeFlow
        .map { it != ORIENTATION_MODE_ROTATE_FREELY }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val introSkipMode: StateFlow<IntroSkipMode> = playerSettingsStore.introSkipModeFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, IntroSkipMode.Default)
    private val nextUpEnabled: StateFlow<Boolean> = playerSettingsStore.nextUpEnabledFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val autoPlayNextEnabled: StateFlow<Boolean> = combine(
        playerSettingsStore.autoPlayNextFlow, nextUpEnabled,
    ) { autoPlay, enabled -> autoPlay && enabled }.stateIn(viewModelScope, SharingStarted.Eagerly, true)
    private val _closeOnPlaybackEnd = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    val closeOnPlaybackEnd: Flow<Unit> = _closeOnPlaybackEnd.receiveAsFlow()
    // Seconds before the end of the file to surface Up Next (0 = only at end).
    private val nextUpPromptSeconds: StateFlow<Int> = playerSettingsStore.nextUpPromptSecondsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, 30)

    /**
     * Video relative-seek intervals every phone surface uses (buttons,
     * double-tap, Watch Party skips): the profile-wide values on a
     * revision-9 server, otherwise the phone's pre-revision-9 10s/10s. Read at
     * press time, so a settings change applies to the next skip mid-playback.
     */
    val seekIntervals: StateFlow<org.siloserver.silo.model.settings.SeekIntervalPair> =
        seekIntervalStore?.state
            ?.map { it.video(LEGACY_VIDEO_SEEK_INTERVALS) }
            ?.stateIn(
                viewModelScope,
                SharingStarted.Eagerly,
                seekIntervalStore.state.value.video(LEGACY_VIDEO_SEEK_INTERVALS),
            )
            ?: kotlinx.coroutines.flow.MutableStateFlow(LEGACY_VIDEO_SEEK_INTERVALS)

    init {
        // Player open is a refresh edge: Android has no settings realtime
        // consumer, so this picks up an interval changed on another device.
        seekIntervalStore?.let { store -> viewModelScope.launch { store.refresh() } }
    }

    // ---- F2 pass-out protection ----
    // Per-profile "Still watching?" threshold (default 3; 0 = off).
    val passOutThreshold: StateFlow<Int> = playerSettingsStore.passOutThresholdFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, 3)
    // The mobile player reloads in place (loadContent(nextContentId)), so the
    // same VM persists across episodes and the guard accumulates the streak.
    // The guard reads the threshold lazily so a settings change applies live.
    private val autoPlayGuard = AutoPlayGuard(threshold = { passOutThreshold.value })
    // Once-per-episode guard for the before-end/ended trigger; reset on each load.
    private var autoAdvanceHandled = false
    // Playback reached the closing credits or end of [finishTrackedContentId].
    private var reachedCreditsOrEnd = false
    private var finishTrackedContentId: String? = null
    // The item is a shuffle's pick. Stop shuffling clears the shuffle just before the player exits; this stays.
    private var isShufflePick = false
    private val openedUnderIdentity = seriesPlaybackReturns?.identityGeneration
    private var nextUpLookupRetried = false
    // End point fired before the next episode resolved — remember it (and the
    // strongest videoEnded flag seen) so resolveNextEpisode can commit the card.
    private var pendingApproachingEndVideoEnded: Boolean? = null
    private var upNextCountdownJob: Job? = null
    private val playbackEnd = PlaybackEnd()
    private val nextUpTransitionGate = NextUpTransitionGate()

    /** What playback moved on from, and whether that counts as finished; see [returnToUpNext]. */
    private class UpNextReturn(val finished: PlayerUiState, val reachedCreditsOrEnd: Boolean, val loadArgs: LoadArgs?)
    private var upNextReturn: UpNextReturn? = null
    private var upNextDeadlineJob: Job? = null
    // The running shuffle this player plays picks from; null outside a shuffle.
    private var shufflePlayback: org.siloserver.silo.playback.ShufflePlayback? = null
    // The later part of a multi-part pick that plays before the shuffle moves on.
    private var shuffleNextPartFileId: Int? = null
    // Once per item: the server re-checks the next pick when the card opens.
    private var shuffleRefreshedForPostRoll = false
    private var shuffleAdvanceJob: Job? = null
    private var shufflePickJob: Job? = null
    private var shuffleMessageJob: Job? = null
    // Auto-dismiss timer for the transient version-switch failure pill. A new
    // failure cancels the prior job so a stale one can't clear the fresh
    // message early (repeated identical failures used to be dismissed within a
    // second by an uncancelled, message-equality-gated coroutine).
    private var versionSwitchMessageJob: Job? = null

    // Runtime recovery is a single protocol-v3 replan flight. A transient
    // network failure gets one same-route reopen before server replanning.
    private var transientNetworkRetries = 0
    private var recoveryJob: Job? = null

    // An outage's wait for the network and the server; see [waitOutOutage].
    private var outageRecoveryJob: Job? = null

    // The mount [outageRecoveryJob] waits to reopen.
    private var outageMount: Long? = null

    // The same route was reopened once the outage ended and has not played
    // since: a transport failure now is the route's, so it is replanned.
    private var reopenedAfterOutage = false

    // Latest user change or embedded-subtitle failure that
    // arrived while a recovery held the replan single-flight guard. Re-driven
    // once that flight completes so the selection isn't silently dropped;
    // last-write-wins because only the newest selection matters.
    private var queuedInvalidationReplan: MobileRecoveryReplan? = null
    private val picksDuringNetworkMove = PicksDuringNetworkMove()

    private enum class ServerSeekRecoveryMode {
        REANCHOR,
        PINNED_FALLBACK,
    }

    private data class ServerSeekRecoveryRequest(
        val seekId: Long,
        val targetSourceSec: Double,
        val mode: ServerSeekRecoveryMode,
        val reason: String,
        val rollbackAllowed: Boolean = true,
        val classification: String? = null,
        val notice: String? = null,
        val diagnostics: Map<String, String> = emptyMap(),
        val failedTrackType: Int? = null,
        val allowStuckPlaybackQuarantine: Boolean = false,
    )

    private data class PinnedSeekRecoveryRequest(
        val classification: String,
        val notice: String,
        val diagnostics: Map<String, String>,
        val failedTrackType: Int? = null,
        val allowStuckPlaybackQuarantine: Boolean = false,
    )

    // Seek recovery is deliberately serialized separately from generic player
    // recovery. A second seek never cancels an in-flight HTTP request: it
    // replaces this single queued request. Only a result that already replaced
    // the playing Direct route must mount before the next seek runs.
    private var seekRecoveryJob: Job? = null
    private var serverSeekRecoveryInFlight = false
    // Its video ended behind a pending load or seek. If that fails, no new end event comes.
    private var endedWhileBlocked: androidx.media3.common.Player? = null
    private var queuedServerSeek: ServerSeekRecoveryRequest? = null
    private var playbackRecoveryGeneration = 0L
    // The service and this ViewModel survive screen recreation; applied evidence must too.
    private val _mountedSubtitleMount = MutableStateFlow<MobileSubtitleMount?>(null)
    internal val mountedSubtitleMount: StateFlow<MobileSubtitleMount?> = _mountedSubtitleMount

    internal fun onSubtitleMediaMountChanging() {
        _mountedSubtitleMount.value = null
    }

    internal fun onSubtitleMediaMountApplied(mount: MobileSubtitleMount) {
        _mountedSubtitleMount.value = mount
    }

    /** The text tracks of the last Media3 snapshot for [mount]. */
    private data class MountedTextTracks(
        val mount: MobileSubtitleMount?,
        val present: Boolean,
        val renderable: List<MountedSubtitleTrack>,
    )
    private var mountedTextTracks: MountedTextTracks? = null

    internal fun onMountedTextTracksChanged(
        mount: MobileSubtitleMount?,
        present: Boolean,
        renderable: List<MountedSubtitleTrack> = emptyList(),
    ) {
        if (!isCurrentSubtitleMount(mount)) return
        mountedTextTracks = MountedTextTracks(mount, present, renderable)
    }

    private fun currentMountedTextTracks(): MountedTextTracks? =
        mountedTextTracks?.takeIf { isCurrentSubtitleMount(it.mount) }

    /** What the subtitle mount deadline polls; a snapshot from an earlier mount does not count. */
    private fun hasMountableTextTracks(): Boolean = currentMountedTextTracks()?.present == true

    /** Whether the mounted media lists a track for [identity], so a local switch can show it. */
    private fun isMountedTextTrack(identity: SubtitleIdentity): Boolean =
        currentMountedTextTracks()?.renderable?.let { resolveMountedSubtitle(identity, it) != null } == true

    private var mediaMountSequence = 0L
    private var awaitingMediaMountGeneration: Long? = null
    private val subtitleRefreshGate = SubtitleRefreshGate()
    private var positionReportsBlockedForPendingLoad = false
    private var seekRecoveryRollbackInvalidated = false
    private var pendingNativeSeekAfterMount: Pair<Double, Boolean>? = null
    private val quickSkipAccumulator = QuickSkipAccumulator()
    private val seekPresentationGuard = PendingSeekPresentationGuard()
    private var quickSkipCommitJob: Job? = null
    private var quickSkipOriginMs: Long = 0L
    private var activeSeekTargetSec: Double? = null
    private var activeSeekStartedAtMs: Long = 0L
    internal val unsettledSeekTarget: Double?
        get() = activeSeekTargetSec?.takeIf { SystemClock.elapsedRealtime() - activeSeekStartedAtMs < SEEK_SETTLE_DEADLINE_MS }
    /** A stream the server prepares again for a seek can take longer than the deadline above. */
    internal val isSeekPending: Boolean get() = roomMediaTransitioning(_uiState.value)
    private var sameRouteSeekRecoveryAttempted = false
    private var seekSequence = 0L
    private var activeSeekId: Long? = null
    private val damageRecovery = DamagedVideoRecovery()
    private var hasRenderedFirstFrame = false

    val hdrEnabled: StateFlow<Boolean> = playerSettingsStore.hdrEnabledFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val dolbyVisionEnabled: StateFlow<Boolean> = playerSettingsStore.dolbyVisionEnabledFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)
    // Effective = custom appearance unless "Match Device Settings" is on
    // (then the OS captioning style, tvOS parity).
    val subtitleAppearance: StateFlow<SubtitleAppearance> = playerSettingsStore.effectiveSubtitleAppearanceFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, SubtitleAppearance.DEFAULT)
    /** False when the server is known to discard subtitle text opacity. */
    val subtitleTextOpacitySupported: StateFlow<Boolean> = playerSettingsStore.subtitleTextOpacitySupportedFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /**
     * Per-dynamic-range subtitle brightness: the range on screen, the
     * brightness the subtitle layer draws at, and the in-player edits. The
     * decoder's reading only counts for the mount it was taken on.
     */
    val subtitleBrightnessState = org.siloserver.silo.common.player.SubtitleBrightnessController(
        scope = viewModelScope,
        store = playerSettingsStore,
        mount = _uiState.map {
            org.siloserver.silo.common.player.SubtitleBrightnessController.Mount(
                key = it.mediaMountGeneration,
                plannedHdrFormat = it.playbackPlan?.source?.hdrFormat,
            )
        },
    )
    /** The AudioTrack's real output path, for the audio delay row's gating. */
    val audioOutputPath: StateFlow<AudioOutputPath?> get() = playbackAnalytics.audioOutputPath

    /** The live AudioTrack, so the player re-applies its speed once a new one starts. */
    val audioOutput: StateFlow<AudioOutput?> get() = playbackAnalytics.audioOutput

    /**
     * Per-device audio/subtitle delay in ms. Mirrors iOS phone's `audioSyncMs` /
     * `subtitleSyncMs` (`iosApp/Screens/Player/Sheets/PlayerSettingsSheet.swift:265-285`).
     * Applied by SiloPlaybackService via DelayAudioProcessor (audio) and
     * OffsetSubtitleParserFactory (subtitle); the settings sheet rows write
     * directly through the store and the live player picks up the change on
     * the next flush / parse.
     */
    val audioDelayMs: StateFlow<Int> = playerSettingsStore.audioSyncMsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)
    val subtitleDelayMs: StateFlow<Int> = playerSettingsStore.subtitleSyncMsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)
    /** Where a subtitle delay set now is saved: the profile (all devices) or this device. */
    val subtitleDelaySavedToProfile: StateFlow<Boolean> = playerSettingsStore.subtitleSyncSavedToProfileFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    // ---- Sleep timer ------------------------------------------------------------
    /** Live state of the sleep-timer (Idle or Active(remainingSeconds)). */
    val sleepTimerState: StateFlow<SleepTimerState> = sleepTimer.state

    /** Default duration shown in the picker — persists across sessions. */
    val sleepTimerDefaultMinutes: StateFlow<Int> = playerSettingsStore.sleepTimerDefaultMinutesFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, 30)

    /** UI state for the subtitle search + AI translate sheets. */
    data class SubtitleToolsUiState(
        /** Null until a status request succeeds. A failed lookup can retry on the next reveal. */
        val aiStatus: SubtitleAiStatus? = null,
        /**
         * Whether the server offers provider search ("Find more"); null until
         * the first provider-status answer. A failed probe offers search.
         */
        val providerSearchAvailable: Boolean? = null,
        /**
         * Media file the search fields belong to. The player changes episode
         * in place, so results for another file are cleared rather than shown
         * or downloaded onto the file now playing.
         */
        val searchFileId: Int? = null,
        val searchLoading: Boolean = false,
        val searchAttempted: Boolean = false,
        val searchResults: List<SubtitleResult> = emptyList(),
        val searchWarnings: List<String> = emptyList(),
        val searchError: PlayerMessage? = null,
        /** "{provider}:{id}" of the result currently downloading; null otherwise. */
        val downloadingKey: String? = null,
        /** One-shot: a download finished and was auto-selected — sheet dismisses on this. */
        val downloadCompleted: Boolean = false,
        /** Transcription quota; null = unlimited / not applicable / fetch failed (counter hidden). */
        val quota: SubtitleAiQuota? = null,
        val translateSubmitting: Boolean = false,
        val translateError: PlayerMessage? = null,
        /** In-flight AI job with live progress; null when idle. */
        val activeJob: SubtitleAiJob? = null,
        /**
         * Shown in place of [activeJob]'s empty progress message until the
         * first progress update: the job runs without live delivery.
         */
        val activeJobNote: PlayerMessage? = null,
        /** Counts the AI jobs that completed; an open sheet closes when it changes. */
        val completedJobs: Int = 0,
    ) {
        /** This state for [fileId]: another file's search results, error and pending download are cleared. */
        fun searchOwnedBy(fileId: Int?): SubtitleToolsUiState =
            if (searchFileId == null || searchFileId == fileId) {
                this
            } else {
                copy(
                    searchFileId = null,
                    searchLoading = false,
                    searchAttempted = false,
                    searchResults = emptyList(),
                    searchWarnings = emptyList(),
                    searchError = null,
                    downloadingKey = null,
                )
            }
    }

    private val playIntents = MutableStateFlow(0L)
    private val liveSubtitles = LiveSubtitleCoordinator(
        viewModelScope,
        object : LiveSubtitleCoordinator.Playback {
            override val isPaused: Boolean get() = _uiState.value.isPaused
            override val mayPause: Boolean get() = !inRoom &&
                remoteDevices?.state?.value?.isGroupedOn(_uiState.value.contentId) != true
            override val positionSeconds: Double get() = _uiState.value.position
            override fun setPaused(paused: Boolean) {
                if (paused) return remotePause()
                // Another screen may have joined meanwhile. Then they all play on together.
                if (!inRoom && remoteDevices?.transport(_uiState.value.sessionId, "play") != true) remoteUnpause()
            }
            override val subtitleBurnedIn: StateFlow<Boolean> = _uiState
                .map { it.committedSubtitleIdentity is SubtitleIdentity.ServerBurnIn }
                .stateIn(viewModelScope, SharingStarted.Eagerly, false)
            override val playIntent: Long get() = playIntents.value
            override suspend fun awaitPlayIntentAfter(intent: Long) {
                combine(_uiState, playIntents) { state, now -> !state.isPaused || now != intent }.first { it }
            }
        },
    )

    /** Unplugged headphones, or another app that plays now. */
    fun onSoundLost() = liveSubtitles.soundLost()

    /** An AI subtitle's lines while the server is still making it. */
    val liveSubtitleState: StateFlow<LiveSubtitleCoordinator.State> = liveSubtitles.state

    /** [liveSubtitleState] without the lines, for the controls and menus. */
    val liveSubtitleSummary: StateFlow<LiveSubtitleCoordinator.State> = liveSubtitles.state
        .map { it.withoutCues() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, LiveSubtitleCoordinator.State())

    private val secondarySubtitles = secondarySubtitleLoader?.let { loader ->
        SecondarySubtitles(
            scope = viewModelScope,
            loader = loader,
            playback = combine(_uiState, liveSubtitleSummary) { state, live ->
                // What the player shows now, which the server may not have confirmed yet.
                val mounted = state.localSubtitleMountIdentity
                val shown = mounted?.let { resolveMobileSubtitleOrdinal(it, state.subtitleTracks) } ?: state.selectedSubtitleIndex
                val liveOn = live.track != null
                SecondarySubtitles.Playback(
                    file = state.mediaFileId,
                    rows = state.subtitleTracks,
                    primaryOn = liveOn || (mounted ?: state.committedSubtitleIdentity) != SubtitleIdentity.Off,
                    primary = state.subtitleTracks.getOrNull(shown).takeUnless { liveOn },
                    primarySettled = mounted == null,
                    cueRevisions = state.subtitleCueRevisions,
                )
            },
            onLoadFailed = {
                showVersionSwitchMessage(PlayerMessage.Res(CommonR.string.player_notice_subtitlesFailedContinuing))
            },
        )
    }

    val secondarySubtitleState: StateFlow<SecondarySubtitles.State> =
        secondarySubtitles?.state ?: MutableStateFlow(SecondarySubtitles.State())

    /** The second subtitle's lines, for the video's subtitle layer. */
    val secondarySubtitleTrack: StateFlow<ClockedCueTrack?> =
        secondarySubtitles?.shownTrack ?: MutableStateFlow(null)

    /** Null turns the second subtitle off. */
    fun selectSecondarySubtitle(row: PlayerSubtitleInfo?) {
        if (row == null) secondarySubtitles?.clear() else secondarySubtitles?.select(row)
    }

    private val _subtitleTools = MutableStateFlow(SubtitleToolsUiState())
    val subtitleTools: StateFlow<SubtitleToolsUiState> = _subtitleTools.asStateFlow()

    // Timing and sync state of the playing file's syncable subtitles, and
    // the card that follows a sync this viewer started.
    private val subtitleSync = SubtitleSyncController(
        subtitlesRepository,
        viewModelScope,
        onTimingChanged = ::onSubtitleSyncTimingChanged,
    )
    val subtitleSyncState: StateFlow<SubtitleSyncUiState> = subtitleSync.state
    private val subtitleSyncFeedback = SubtitleSyncFeedbackTracker(viewModelScope)
    val subtitleSyncNotice: StateFlow<SubtitleSyncNotice?> = subtitleSyncFeedback.notice
    /** The cue revision of each sync key whose cues the player has in use. */
    private val loadedSubtitleCueRevisions = MutableStateFlow<Map<String, Int>>(emptyMap())
    /** Cue revisions of the last subtitle mount, until Media3 selects its subtitle track. */
    private var mountedSubtitleCueRevisions: Map<String, Int> = emptyMap()

    fun requestSubtitleSync(key: String) {
        if (writesLibraryState) subtitleSync.requestSync(key)
    }

    // Seek-bar thumbnails for the streamed file; the scrub bubble stays
    // text-only while this is null.
    private val trickplay = trickplayManifests?.let {
        org.siloserver.silo.common.player.trickplay.trickplayPreviews(it, viewModelScope)
    }
    val trickplayThumbnail: StateFlow<androidx.compose.ui.graphics.ImageBitmap?> =
        trickplay?.thumbnail ?: MutableStateFlow(null)

    /** The time the seek bar is being dragged to, or null when the drag ends. */
    fun showTrickplay(seconds: Double?) {
        trickplay?.show(seconds)
    }

    fun resetSubtitleTiming(key: String) {
        if (writesLibraryState) subtitleSync.resetTiming(key)
    }

    fun dismissSubtitleSyncNotice() = subtitleSyncFeedback.dismiss()

    /**
     * The player mounted subtitles built from a state carrying [revisions].
     * Media3 fetches them after the mount returns, so they count as loaded
     * only once [onMountedSubtitleSelected] reports the track in use.
     */
    internal fun onSubtitleCuesMounted(revisions: Map<String, Int>) {
        mountedSubtitleCueRevisions = revisions
    }

    /** Media3 selected the mounted subtitle track on the live player: its cues are in use. */
    internal fun onMountedSubtitleSelected() {
        val revisions = mountedSubtitleCueRevisions
        if (revisions.isEmpty()) return
        mountedSubtitleCueRevisions = emptyMap()
        loadedSubtitleCueRevisions.update { it + revisions }
    }

    private var aiStatusJob: Job? = null
    private var searchJob: Job? = null
    private var aiJobHandle: Job? = null

    private var controlsHideJob: Job? = null
    // True while the seek bar is dragged; see onScrubbingChanged.
    private var scrubbing = false
    private var menuOpen = false
    private var introObserverJob: Job? = null
    private var segmentObserverJob: Job? = null
    private var lifecycleObserverJob: Job? = null
    private var resolveNextEpisodeJob: Job? = null
    private var pendingOnDeckLoad = false
    private val exitPrepared = AtomicBoolean(false)

    /**
     * The session this view model owns, kept past the point UI state is cleared.
     *
     * Teardown happens in two stages — onExit() then onCleared() — and the first
     * clears sessionId. Reading ownership from UI state in the second therefore
     * yields null, and null means "stop whatever is playing", which after a
     * player-to-player navigation is somebody else's session.
     */
    private var retainedOwnedSessionId: String? = null

    /** The session a room title change ended. The UI state names it until the next title has its own. */
    private var endedRoomSessionId: String? = null

    /** The session this player still has to end. */
    private val ownedSessionId: String?
        get() = (retainedOwnedSessionId ?: _uiState.value.sessionId)?.takeIf { it != endedRoomSessionId }

    /**
     * Makes this screen's teardown of the process-scoped lifecycle one-shot.
     *
     * Naming the session is necessary but not sufficient. onExit() runs an
     * ordered stop and onCleared() then schedules a detached one for the same
     * id; the second passes the lifecycle's ownership guard because the first
     * already cleared the owner, and bumps `stopEpoch` on its way through. A
     * screen that acquired its start epoch between the two — but has not yet
     * adopted its session — is then rejected as superseded. TV has been behind
     * this gate since auto-advance broke on exactly that race; phone was not.
     */
    private val lifecycleTeardown = PlaybackTeardownGate(sessionLifecycle)
    private var finalPositionScope: PlaybackWriteScope? = null

    /**
     * When the current downloaded (local-file) playback started; null for
     * streaming. Only downloaded playback records a local position: it has no
     * server session, so its progress is queued for the server. Captured here
     * because exit clears the UI state before the player's last pause.
     */
    private var localPlaybackRunStartedAtMs: Long? = null

    /**
     * Where the playing download's end credits start, from its offline manifest;
     * null for streaming and for downloads that have none stored. Reaching it
     * finishes the title, as the server judges a streamed stop.
     */
    private var localEndCreditsStartSeconds: Double? = null
    /** The playing download is an episode, known even without the server's details. */
    private var localIsEpisode = false
    private val initialPlayerLoadGate = InitialPlayerLoadGate()

    fun claimInitialRouteLoad(): Boolean = initialPlayerLoadGate.claim()
    private val loadOwners = MobilePlayerLoadOwnerRegistry()
    private var loadJob: Job? = null

    /**
     * The account, server and profile the mounted playback belongs to — what a
     * series audio or subtitle pick is saved under. Null when that is not the
     * active profile (a download kept for another one), so nothing is saved.
     */
    private var trackChoiceOwner: org.siloserver.silo.network.AuthScopeSnapshot? = null

    /** A pick waiting for its change to commit; a newer pick replaces it. */
    private val stagedSubtitleWrite = java.util.concurrent.atomic.AtomicReference<StagedSubtitleWrite?>(null)
    private val stagedAudioWrite = java.util.concurrent.atomic.AtomicReference<StagedAudioWrite?>(null)

    init {
        viewModelScope.launch {
            _uiState.collect { state ->
                sendStagedSubtitleIfCommitted(
                    state.contentId, state.committedSubtitleIdentity, state.pendingSubtitleIdentity, state.subtitleTracks,
                )
            }
        }
    }

    /**
     * The audio and subtitle the viewer picked in this player, by track
     * identity. Every later start of the same series (the next episode, a
     * version switch, a restart) resolves them on its own file.
     */
    private var sessionTrackChoices: org.siloserver.silo.model.playback.CarriedSeriesTrackChoices? = null

    /** Set by the restart after a failed pick adoption: its load inherits the staged pick. */
    private var handOffStagedPicks = false

    /** What played when a version switch began, for the switch's own load. */
    private var pendingVersionSwitchCarry: org.siloserver.silo.model.playback.CarriedSeriesTrackChoices? = null

    /**
     * The tracks a downloaded file was playing when it failed. It has no
     * session to remember them, and starts from its own defaults otherwise.
     * [subtitle] is null until automatic selection has run.
     */
    private data class LocalTrackChoices(
        val contentId: String,
        val fileId: Int,
        val audioPosition: Int,
        val subtitle: SubtitleIdentity?,
    )

    /** Set by Retry for the load it makes. */
    private var pendingLocalTrackChoices: LocalTrackChoices? = null

    private fun localTrackChoices(state: PlayerUiState): LocalTrackChoices? {
        val local = localSubtitleState?.takeIf { state.isLocalFilePlayback() } ?: return null
        val fileId = state.mediaFileId ?: return null
        return LocalTrackChoices(
            contentId = state.contentId,
            fileId = fileId,
            audioPosition = desiredAudio?.takeIf { it.fileId == fileId }?.catalogOrdinal ?: state.selectedAudioIndex,
            subtitle = if (local.autoSelectionPending) {
                local.retained
            } else {
                state.pendingSubtitleIdentity ?: state.committedSubtitleIdentity
            },
        )
    }

    init {
        // Reclaim-Watched must never delete the file the player is using
        // (reachable via PiP -> Downloads). Mirror the currently-playing file
        // id — from EVERY load path, incl. offline — into the process-wide
        // marker; the previous single set() sat only in the recovery fallback
        // and left the guard inert during normal/offline playback.
        viewModelScope.launch {
            _uiState
                .map { it.mediaFileId }
                .distinctUntilChanged()
                .collect { org.siloserver.silo.common.player.ActivePlaybackFile.set(it) }
        }
        // Up Next follows Auto-play while it shows, whether the viewer changes
        // it there, in the settings sheet or on another device.
        viewModelScope.launch {
            autoPlayNextEnabled.drop(1).collect { enabled ->
                if (enabled) startUpNextCountdownOnCard() else cancelUpNextCountdown()
            }
        }
        // Provider search results belong to one file. Clear them when the
        // player moves to another (next episode, file-changing replan), even
        // with the sheet open.
        viewModelScope.launch {
            _uiState
                .map { it.mediaFileId }
                .distinctUntilChanged()
                .collect { fileId ->
                    val searchedFileId = _subtitleTools.value.searchFileId
                    if (searchedFileId != null && searchedFileId != fileId) {
                        // Results from the old file's search or download never land here.
                        searchJob?.cancel()
                        subtitleDownloadGeneration++
                    }
                    _subtitleTools.update { it.searchOwnedBy(fileId) }
                }
        }
        // The Quality menu reads the session's own preference, which comes
        // from the saved settings unless the viewer picked one.
        viewModelScope.launch {
            _uiState
                .map { it.sessionId to it.playbackPlan?.planId }
                .distinctUntilChanged()
                .collect {
                    val preference = playbackSessionManager.activeVideoQualityPair()?.qualityPreference
                    _uiState.update { it.copy(sessionQualityPreference = preference) }
                }
        }
        // Mobile data or a metered network plays at the cellular quality pair
        // (the starter picks it); moving between networks mid-playback moves
        // the session to the other pair. Restarted per session, so one that
        // started just before the network changed is still moved.
        viewModelScope.launch {
            val follower = NetworkQualityFollower(networkEvidenceProvider.updates, playerSettingsStore)
            _uiState
                .map { it.sessionId }
                .distinctUntilChanged()
                .collectLatest { sessionId ->
                    if (sessionId != null) {
                        follower.follow(playing = ::networkFollowedQuality, replan = ::replanForNetworkQuality)
                    }
                }
        }
        // Subtitle sync applies to server playback only; offline and local
        // files have no inventory sync keys.
        viewModelScope.launch {
            _uiState
                .map { state ->
                    state.mediaFileId?.takeIf { state.sessionId != null } to
                        state.subtitleTracks.mapNotNullTo(mutableSetOf()) { it.syncKey }
                }
                .distinctUntilChanged()
                .collect { (mediaFileId, syncKeys) -> subtitleSync.bind(mediaFileId, syncKeys) }
        }
        // Seek previews follow the streamed file; offline and local files
        // have none.
        trickplay?.let { previews ->
            viewModelScope.launch {
                _uiState
                    .map { state ->
                        org.siloserver.silo.common.player.trickplay.trickplayTarget(
                            contentId = state.contentId,
                            fileId = state.mediaFileId,
                            versions = state.versions,
                            streaming = !state.sessionId.isNullOrEmpty() && !state.isLocalFilePlayback(),
                        )
                    }
                    .distinctUntilChanged()
                    .collect(previews::bind)
            }
        }
        viewModelScope.launch {
            val screen = _uiState
                .map { state ->
                    val activeKey = state.sessionId?.let {
                        val selected = state.localSubtitleMountIdentity ?: state.committedSubtitleIdentity
                        state.subtitleTracks.activeSyncKey(
                            selected,
                            mounted = subtitlesForVideoMediaMount(
                                subtitles = state.subtitleTracks,
                                playbackPlan = state.playbackPlan,
                                subtitleIdentity = selected,
                            ),
                        )
                    }
                    Triple(activeKey, state.subtitleCueRevisions, state.subtitleTracks)
                }
                .distinctUntilChanged()
            combine(subtitleSync.state, screen, loadedSubtitleCueRevisions) { sync, (activeKey, revisions, tracks), loaded ->
                sync.feedbackInput(activeKey, revisions, loaded) { subtitleSyncName(tracks, it) }
            }.collect(subtitleSyncFeedback::update)
        }
        // Mirror the screen error into the adb test hook — screen-level
        // failures (terminal server plans) never reach the Media3 player, so
        // scripted tests can't see them through player state alone.
        viewModelScope.launch {
            _uiState
                .map { it.error }
                .distinctUntilChanged()
                .collect { org.siloserver.silo.common.player.debug.PlaybackDebugState.screenError = it?.debugText }
        }
        // Mirror the screen's position/duration too — the seek bar renders
        // from uiState, which can legitimately disagree with the raw player
        // (growing transcode manifests), so tests must see this view of it.
        viewModelScope.launch {
            _uiState
                .map { it.position to it.duration }
                .distinctUntilChanged()
                .collect { (position, duration) ->
                    org.siloserver.silo.common.player.debug.PlaybackDebugState.screenPositionSec = position
                    org.siloserver.silo.common.player.debug.PlaybackDebugState.screenDurationSec = duration
                }
        }
        // Mirror lifecycle Failed state into the UI error field so the user sees a
        // notice when outage recovery times out or the session fails to start. The
        // notice flow is intentionally *not* surfaced here — that's Phase 3 work.
        lifecycleObserverJob = viewModelScope.launch {
            sessionLifecycle.state.collect { state ->
                if (state is SessionState.Failed) {
                    val message = state.messageRes?.let { PlayerMessage.Res(it) } ?: PlayerMessage.Raw(state.message)
                    if (returnToUpNext(message)) return@collect
                    _uiState.update { current ->
                        if (current.error == null) {
                            current.copy(
                                error = message,
                                showUpNext = false,
                                isNextUpTransitioning = false,
                            )
                        } else {
                            current
                        }
                    }
                }
            }
        }
        viewModelScope.launch {
            sessionLifecycle.sessionEndedEvents.collect { ended ->
                if (_uiState.value.sessionId == ended.sessionId) leaveServerEndedSession(ended.end)
            }
        }
        viewModelScope.launch {
            sessionLifecycle.missingSessionEvents.collect(::replaceMissingSession)
        }
        viewModelScope.launch {
            capabilityDetector.outputRouteGeneration.drop(1).collect {
                val state = _uiState.value
                if (state.sessionId != null && state.playbackPlan != null) {
                    startProtocolV3Replan(
                        classification = "output_route_changed",
                        notice = "Audio or display output changed. Revalidating playback.",
                        state = state,
                    )
                }
            }
        }

        sleepTimer.configure {
            val group = remoteDevices?.takeIf { !inRoom && it.state.value.isGroupedOn(_uiState.value.contentId) }
            if (group == null) {
                remotePause()
                // In a Watch Party the timer pauses only this device; the room
                // keeps playing and hears nothing until the viewer resumes.
                if (inRoom) beginRoomSuspension(RoomSuspensionReason.SleepTimer)
            } else {
                // A group pauses on the scheduled command, or this player pauses alone.
                viewModelScope.launch { if (!group.pauseForSleep()) remotePause() }
            }
        }

        viewModelScope.launch {
            playbackAnalytics.events.collect { event ->
                _uiState.update { it.copy(stats = reducePlayerStats(it.stats, event)) }
            }
        }
    }

    /** The mounted stream's network path, for the stats' Connection path row. */
    fun onConnectionPath(path: org.siloserver.silo.common.player.ConnectionPathLabel?) {
        _uiState.update {
            // Nothing is mounted behind the Direct stop: a route that changes under it names no path.
            if (it.error is PlayerMessage.DirectUnavailable) it else it.copy(stats = it.stats.copy(connectionPath = path))
        }
    }

    fun onBackendCapabilities(capabilities: VideoBackendCapabilities) {
        _uiState.update { state ->
            state.copy(
                stats = state.stats.copy(
                    backendKind = capabilities.backendKind.name,
                    backendDisplayName = capabilities.displayName,
                    backendRoute = capabilities.route.displayName,
                    subtitleRendering = capabilities.subtitleRendering.name,
                ),
            )
        }
    }

    /**
     * Loads content metadata and starts a playback session.
     * This is the main entry point called when the player screen is first displayed.
     */
    private fun publishLoadingState(contentId: String) {
        val preservesNextUp = nextUpTransitionGate.isActive
        _uiState.update {
            it.copy(
                isLoading = true,
                isBuffering = false,
                error = null,
                serverUnreachable = false,
                contentId = contentId,
                nextEpisode = it.nextEpisode.takeIf { preservesNextUp },
                nextUpLookup = NextUpLookup.NotRun,
                showUpNext = it.showUpNext && preservesNextUp,
                isNextUpTransitioning = preservesNextUp,
                upNextVideoEnded = it.upNextVideoEnded && preservesNextUp,
                upNextOverCredits = false,
                upNextEarlyEnd = null,
                upNextCountdownSeconds = null,
                upNextStartFailure = null,
                stats = PlayerStatsSnapshot(),
                offlineAudioByPosition = false,
            )
        }
        localSubtitleState = null
    }

    private var browseLibraryId: Int? = null

    /**
     * The viewer's answer to "play the download or stream". It is about that title
     * only: a stream holds for its retries and version changes, a download for its
     * retries. The next title plays its own download again.
     */
    private data class SourceChoice(val source: PlaySource, val contentId: String, val fileId: Int?) {
        fun covers(contentId: String, fileId: Int?): Boolean =
            contentId == this.contentId && (source == PlaySource.Stream || fileId == this.fileId)
    }

    private var sourceChoice: SourceChoice? = null

    /** Called before the load it is about. [fileId] is the saved file for [PlaySource.Download]. */
    fun choosePlaySource(source: PlaySource, contentId: String, fileId: Int?) {
        sourceChoice = SourceChoice(source, contentId, fileId)
    }

    /** The chosen download is gone, and the viewer asked to stream the title instead. */
    fun streamRemovedDownload() {
        val args = lastLoadArgs ?: return
        if (_uiState.value.error != DOWNLOAD_REMOVED_MESSAGE) return
        choosePlaySource(PlaySource.Stream, args.contentId, args.preferredFileId)
        replayLoad(args, force = false, playIntent = true)
    }

    fun loadContent(
        contentId: String,
        preferredFileId: Int? = null,
        // The viewer picked preferredFileId's version (a picker or the version
        // switch): the start pins it, so no replan moves to another version.
        versionChosen: Boolean = false,
        preferredQuality: String? = null,
        initialAudioTrackIndex: Int? = null,
        initialSubtitleTrackIndex: Int? = null,
        resumePositionOverride: Double? = null,
        // Route provenance is separate from an operational seek/restart
        // position. Only PlayerScreen's initial route load supplies this;
        // internal auto-advance and recovery positions must not become route
        // intent.
        routeResumePositionSeconds: Double? = null,
        // True for Watch Party (the synced anchor must land exactly — no
        // skip-back nudge). The request's roomId is always null on mobile, so WT
        // can't be inferred from it the way the TV starter does.
        suppressResumeRewind: Boolean = false,
        // Try Anyway escape hatch (issue #33): bypass the pre-play reachability
        // gate and attempt the server even while it reports unreachable.
        force: Boolean = false,
        // Recovery restarts resolved media in place, but they do not change the
        // route-level auto/explicit choices used for deep-link idempotence.
        preserveRouteIntent: Boolean = false,
        libraryId: Int? = browseLibraryId,
        // What the missing session was started with, used only for a 404 renewal.
        recoveryStartParams: StartParams? = null,
        // Watch Party: the room's exact file and position. Defaults to the
        // current room context so every in-place restart keeps the room's
        // file, never plays a download, and starts paused.
        room: WatchPartyPlaybackContext? = currentRoomContext,
        // Preserves pre-load pause state (for example across 404 session
        // renewal) unless the viewer explicitly changes play/pause intent
        // while the load is in flight or a Watch Party controls playback.
        preservePaused: Boolean? = null,
        // Live TV: the tuned file and the channel's position. Defaults to this
        // player's channel so every in-place restart stays a channel play.
        channel: org.siloserver.silo.common.player.video.ChannelPlaybackContext? = currentChannel,
        remoteAttempt: String? = null,
        // Another screen sent this title here. It names the subtitle by the server's index.
        remote: Boolean = remoteAttempt != null,
        // False when [initialSubtitleTrackIndex] only names what played on that other screen.
        subtitlePicked: Boolean = true,
        // Never plays a download. A Remote group knows its screens by their server sessions.
        streams: Boolean = remote,
        // The viewer's Play or Resume, or an autoplay of the next item (Silo
        // Direct's play intent); retries, renewals and restarts leave it false.
        playIntent: Boolean = false,
        // Takes a start that failed for this file instead of the error screen.
        // An unreachable server, a Direct-only stop, another viewer and a start
        // that something newer replaced keep their own.
        onStartRefused: ((PlayerMessage) -> Unit)? = null,
    ) {
        if (channel != null && currentChannel !== channel) bindChannel(channel)
        if (room != null &&
            (contentId != room.contentId || preferredFileId != room.fileId || libraryId != room.libraryId)
        ) {
            // A room plays exactly its own content and file; no caller can override that.
            loadContent(
                contentId = room.contentId,
                preferredFileId = room.fileId,
                preferredQuality = preferredQuality,
                initialAudioTrackIndex = initialAudioTrackIndex,
                initialSubtitleTrackIndex = initialSubtitleTrackIndex,
                resumePositionOverride = resumePositionOverride,
                routeResumePositionSeconds = routeResumePositionSeconds,
                suppressResumeRewind = suppressResumeRewind,
                force = force,
                preserveRouteIntent = preserveRouteIntent,
                libraryId = room.libraryId,
                recoveryStartParams = recoveryStartParams,
                room = room,
                preservePaused = preservePaused,
            )
            return
        }
        loadAfterCast = null
        // Next Up or another title replaces a downloaded run: queue where it ended
        // before the new load resets the UI state and the run.
        submitDownloadRunPosition()
        // A restart of the same playback (a retry, a renewal, another version)
        // passes the track that was playing, which isn't a new pick.
        if (!preserveRouteIntent) {
            openedWithSubtitlePick = initialSubtitleTrackIndex != null && subtitlePicked
            chosenSubtitles.remove(contentId)
        }
        browseLibraryId = libraryId
        sourceChoice = sourceChoice?.takeIf { it.covers(contentId, preferredFileId) }
        // A Watch Party always streams the room's file, whatever was chosen before it.
        val chosenSource = sourceChoice?.source.takeIf { room == null }
        aiPlaybackGeneration++
        val keepsPaused = if (forgetAiJob()) false else preservePaused
        val streamsOnly = streams || remoteDevices?.state?.value?.isGroupedOn(_uiState.value.contentId) == true
        val normalizedPreferredQuality = VideoPlayerRouteArgs.normalizeQuality(preferredQuality)
        routeIntentState.beginLoad(
            contentId = contentId,
            fileId = preferredFileId,
            quality = normalizedPreferredQuality,
            audioTrackIndex = initialAudioTrackIndex,
            subtitleTrackIndex = initialSubtitleTrackIndex,
            resumePositionSeconds = VideoPlayerRouteArgs.parseResumePosition(
                routeResumePositionSeconds?.toString(),
            ),
            source = chosenSource,
            preserveCurrent = preserveRouteIntent,
        )
        val effectivePreferredQuality = routeIntentState.qualityForLoad(
            contentId = contentId,
            normalizedRequestedQuality = normalizedPreferredQuality,
            preserveCurrent = preserveRouteIntent,
        )
        // A quality picked during this title's playback, or this room epoch,
        // outlives reloads of it (recovery, retry, the next shuffle part), so
        // they start with it rather than the route's quality.
        val carriesPickedQuality = keepsPickedQuality(
            contentId = contentId,
            previousContentId = lastLoadArgs?.contentId,
            routeNamesQuality = !preserveRouteIntent && normalizedPreferredQuality != null,
            room = room,
            currentRoom = currentRoomContext,
        )
        if (room == null && !carriesPickedQuality) clearSessionQualityOverride()
        val loadQuality = sessionQualityOverride.takeIf { carriesPickedQuality } ?: effectivePreferredQuality
        loadJob?.cancel()
        val loadOwner = loadOwners.begin(
            contentId = contentId,
            preferredFileId = preferredFileId,
            preferredQuality = loadQuality,
        )
        // A renewal of a pinned start stays pinned, also when retried.
        val pinsVersion = versionChosen || recoveryStartParams?.allowAlternateVersions == false
        // Remember the exact request so a "Can't reach server" Retry / Try Anyway
        // can replay it faithfully (this screen has no other retry entry point).
        lastLoadArgs = LoadArgs(
            contentId = contentId,
            preferredFileId = preferredFileId,
            versionChosen = pinsVersion,
            preferredQuality = effectivePreferredQuality,
            initialAudioTrackIndex = initialAudioTrackIndex,
            initialSubtitleTrackIndex = initialSubtitleTrackIndex,
            resumePositionOverride = resumePositionOverride,
            suppressResumeRewind = suppressResumeRewind,
            preservePaused = keepsPaused,
            room = room,
            remote = remote,
            streams = streamsOnly,
        )
        // A version switch hands over what plays now; anything else starts
        // from the picks made in this player.
        val loadTrackChoices = pendingVersionSwitchCarry?.takeIf { it.contentId == contentId } ?: sessionTrackChoices
        pendingVersionSwitchCarry = null
        val localTrackChoices = pendingLocalTrackChoices?.takeIf { it.contentId == contentId }
        pendingLocalTrackChoices = null
        // A staged pick belongs to the playback it was made in. Only the
        // restart that a failed pick adoption performs hands it to the next
        // load; any other load (a retry, a renewal, Next Up) would otherwise
        // let a matching commit there save a pick that never committed.
        clearStagedSeriesWrites(keepContentId = contentId.takeIf { handOffStagedPicks })
        handOffStagedPicks = false
        if (room != null) beginRoomLoad(room)
        // A fresh load resets any in-flight intro countdown / cancellation memory.
        // The previous item's observers stop first: they would keep feeding
        // its ranges to the controllers while the load runs.
        introObserverJob?.cancel()
        segmentObserverJob?.cancel()
        introAutoSkipController.reset()
        segmentSkipController.reset()
        beginBufferingQualityLoad(contentId)
        // New item: re-arm the once-per-episode auto-advance trigger. (The
        // AutoPlayGuard streak intentionally PERSISTS across episodes.)
        autoAdvanceHandled = false
        // A renewed session or another version resumes the same episode, possibly inside its credits.
        if (contentId != finishTrackedContentId || resumePositionOverride == 0.0) reachedCreditsOrEnd = false
        finishTrackedContentId = contentId
        pendingApproachingEndVideoEnded = null
        nextUpLookupRetried = false
        shuffleNextPartFileId = null
        shuffleRefreshedForPostRoll = false
        resetPlaybackRecoveryState()
        upNextCountdownJob?.cancel()
        upNextCountdownJob = null
        // Cancel any in-flight resolve from the previous episode so its result
        // can't land on this one and overwrite the fresh next-episode pointer.
        resolveNextEpisodeJob?.cancel()

        // Clear episode-scoped UI carried over from the previous item so a
        // stale Up Next card can't flash during the reload.
        val initialized = loadOwners.runIfOwned(loadOwner) {
            publishLoadingState(contentId)
            mobileSubtitleTransactions.resetContent(
                context = mobileSubtitleContext(_uiState.value).copy(sessionId = null),
                committedIdentity = SubtitleIdentity.Off,
            )
        }
        if (!initialized) return

        finalPositionScope = null
        localPlaybackRunStartedAtMs = null
        localEndCreditsStartSeconds = null
        localIsEpisode = false
        val loadStartPlayIntentRevision = playIntentRevision
        val newLoadJob = viewModelScope.launch {
            finalPositionScope = finalPlaybackPositionWriter.captureScope()
            var unpublishedReadySessionId: String? = null
            try {
                // Offline-first fast path: if we have a completed download for
                // this contentId AND its bytes are still on disk, hand the
                // player a file:// URI without touching the server at all.
                // Title + duration are best-effort — we attempt the watch
                // detail fetch but tolerate failure. A Watch Party always
                // streams the room's file, so it never plays a download.
                // A channel plays its scheduled file from the server, too.
                // While the server is known to be down, any saved copy beats
                // an error, whatever the viewer picked before it went. A 404
                // renewal has just heard from the server, so it is not down.
                val serverDown = recoveryStartParams == null && !serverReachabilityMonitor.state.value.canUseServer
                val triesDownload = room == null && channel == null && !streamsOnly && (serverDown || chosenSource != PlaySource.Stream)
                val localPlaybackStarted = triesDownload && tryLocalPlayback(
                    contentId = contentId,
                    preferredFileId = preferredFileId,
                    allowOtherFile = chosenSource != PlaySource.Download && (serverDown || !pinsVersion),
                    resumePositionOverride = resumePositionOverride,
                    loadOwner = loadOwner,
                    preservePaused = keepsPaused,
                    loadStartPlayIntentRevision = loadStartPlayIntentRevision,
                    trackChoices = localTrackChoices,
                )
                if (!ownsLoad(loadOwner)) return@launch
                if (localPlaybackStarted) {
                    startIntroAutoSkipObserver()
                    return@launch
                }
                // The viewer asked for the saved copy. Without it, only they may
                // start a stream, which can cost them mobile data.
                if (chosenSource == PlaySource.Download) {
                    loadOwners.runIfOwned(loadOwner) {
                        _uiState.update { it.copy(isLoading = false, error = DOWNLOAD_REMOVED_MESSAGE) }
                    }
                    return@launch
                }

                try {
                    playerSettingsStore.refreshBeforePlaybackStart(viewModelScope)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Could not refresh player settings before playback", e)
                }
                if (!ownsLoad(loadOwner)) return@launch
                val readyWatchOwner = catalogRepository.captureWatchAuthority()
                if (!ownsLoad(loadOwner)) return@launch
                when (val playbackState = videoPlaybackCoordinator.start(
                    VideoPlaybackStartRequest(
                        remoteAttempt = remoteAttempt,
                        libraryId = libraryId,
                        contentId = contentId,
                        preferredFileId = preferredFileId,
                        versionChosen = versionChosen,
                        preferredQualityOverride = loadQuality,
                        pickedQuality = sessionPickedQuality.takeIf { carriesPickedQuality && sessionQualityOverride != null },
                        roomId = room?.roomId,
                        resumePositionOverride = resumePositionOverride,
                        audioTrackIndex = initialAudioTrackIndex,
                        subtitleTrackIndex = initialSubtitleTrackIndex,
                        namesServerSubtitle = remote,
                        suppressResumeRewind = suppressResumeRewind,
                        force = force,
                        recoveryStartParams = recoveryStartParams,
                        room = room,
                        carriedTrackChoices = loadTrackChoices.takeIf { channel == null },
                        channel = channel,
                        playIntent = playIntent,
                    ),
                )) {
                    is VideoPlayerUiState.Ready -> {
                        unpublishedReadySessionId = playbackState.sessionId
                        // Retained BEFORE the suspending UI application below.
                        // The starter has already installed the lifecycle owner
                        // and started its reporter by this point, so an exit
                        // during that suspension would otherwise find neither a
                        // published session nor a retained one — and skipping
                        // teardown there strands the lifecycle and its reporter
                        // running for a screen nobody is on.
                        playbackState.sessionId?.let { retainedOwnedSessionId = it }
                        if (!ownsLoad(loadOwner)) {
                            stopStaleReadySession(playbackState.sessionId)
                            unpublishedReadySessionId = null
                            return@launch
                        }
                        applyCoordinatorStateToUi(
                            playbackState = playbackState,
                            preferredFileId = preferredFileId,
                            initialAudioTrackIndex = initialAudioTrackIndex,
                            initialSubtitleTrackIndex = initialSubtitleTrackIndex,
                            isSessionRenewal = recoveryStartParams != null,
                            namesServerSubtitle = remote,
                            loadOwner = loadOwner,
                            watchOwner = readyWatchOwner,
                            room = room,
                            carriedTrackChoices = loadTrackChoices,
                            preservePaused = keepsPaused,
                            loadStartPlayIntentRevision = loadStartPlayIntentRevision,
                        )
                        unpublishedReadySessionId = null
                    }
                    is VideoPlayerUiState.Error -> {
                        channelFailureTransient = org.siloserver.silo.common.player.video.channelStartFailureIsTransient(
                            playbackState.terminalReason,
                            playbackState.retryable,
                            playbackState.diagnosticsCode,
                        )
                        channelHasNoStream = org.siloserver.silo.common.player.video.hasNoStream(playbackState.terminalReason)
                        loadOwners.runIfOwned(loadOwner) {
                            val message = if (playbackState.directUnavailable) {
                                directUnavailableMessage()
                            } else {
                                playbackState.messageRes?.let { PlayerMessage.Res(it) }
                                    ?: MobilePlayerStartErrors.message(playbackState.message)
                            }
                            if (onStartRefused != null && !playbackState.directUnavailable &&
                                !MobilePlayerStartErrors.concernsViewer(playbackState.message)
                            ) {
                                nextUpTransitionGate.cancel()
                                onStartRefused(message)
                                return@runIfOwned
                            }
                            // A refused start: Switch to Automatic asks for what it asked, never the clock.
                            if (playbackState.directUnavailable) {
                                directStopRestartAt = directStopRestartPosition(stoppedAt = null, requested = resumePositionOverride)
                            }
                            if (returnToUpNext(message)) return@runIfOwned
                            _uiState.update {
                                it.copy(
                                    isLoading = false,
                                    error = message,
                                    finalError = message.takeUnless { playbackState.retryable },
                                    showUpNext = false,
                                    isNextUpTransitioning = false,
                                )
                            }
                            // The room decides whether another file is tried;
                            // this device never picks one itself.
                            if (room != null) {
                                publishRoomRefusal(room, room.fileId, playbackState.terminalReason)
                            }
                        }
                    }
                    is VideoPlayerUiState.ServerUnreachable -> {
                        channelFailureTransient = true
                        channelHasNoStream = false
                        loadOwners.runIfOwned(loadOwner) {
                            if (returnToUpNext(SERVER_UNREACHABLE_MESSAGE)) return@runIfOwned
                            _uiState.update {
                                it.copy(
                                    isLoading = false,
                                    error = SERVER_UNREACHABLE_MESSAGE,
                                    serverUnreachable = true,
                                    showUpNext = false,
                                    isNextUpTransitioning = false,
                                )
                            }
                        }
                    }
                    is VideoPlayerUiState.Loading -> Unit
                }
            } catch (e: CancellationException) {
                unpublishedReadySessionId?.let { stopStaleReadySession(it) }
                throw e
            } catch (e: Exception) {
                unpublishedReadySessionId?.let { stopStaleReadySession(it) }
                if (!ownsLoad(loadOwner)) return@launch
                Log.e(TAG, "Error loading content", e)
                loadOwners.runIfOwned(loadOwner) {
                    if (onStartRefused != null) {
                        nextUpTransitionGate.cancel()
                        onStartRefused(PLAYBACK_FAILED_MESSAGE)
                        return@runIfOwned
                    }
                    if (returnToUpNext(PLAYBACK_FAILED_MESSAGE)) return@runIfOwned
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = PLAYBACK_FAILED_MESSAGE,
                            showUpNext = false,
                            isNextUpTransitioning = false,
                        )
                    }
                }
            }
        }
        loadJob = newLoadJob.endsDirectRecoveryWait()
        newLoadJob.invokeOnCompletion {
            if (loadJob === newLoadJob) loadJob = null
            refreshRoomObservation()
        }
    }

    /**
     * Retry after a "Can't reach server": issue one fresh health probe, then
     * replay the last load. The probe cannot land while offline (it fails fast),
     * but a recovered server flips the monitor to Reachable so the replayed load
     * passes the gate.
     */
    fun retryServerReachability() {
        val args = lastLoadArgs ?: return
        viewModelScope.launch {
            runCatching { serverReachabilityMonitor.retryNow() }
            replayLoad(args, force = false)
        }
    }

    /**
     * Retry on the error screen: plays the last load again from where it
     * failed ([retrying]). The failed session is stopped first, because a new
     * load doesn't stop it.
     */
    fun retry() {
        val args = lastLoadArgs ?: return
        val failed = _uiState.value
        if (failed.error == null) return
        autoPlayGuard.recordUserAction()
        // The failed stream still reports until the new load replaces it.
        positionReportsBlockedForPendingLoad = true
        _uiState.update { it.copy(error = null, isLoading = true) }
        viewModelScope.launch {
            // Through the lifecycle, whose stop carries the last position.
            val sessionId = retainedOwnedSessionId ?: failed.sessionId
            if (sessionId != null && !sessionLifecycle.stop(expectedSessionId = sessionId)) stopStaleReadySession(sessionId)
            // Another load (the room's too) or the exit may have come first.
            if (lastLoadArgs !== args || exitPrepared.get()) return@launch
            replayLoad(args.retrying(failed), force = false)
        }
    }

    /**
     * These args for another try after [failed]. A title that had started goes
     * on where it stopped, with the tracks picked since the launch, carried by
     * identity as a version switch carries them. One that never played starts
     * as it was asked to: [failed] still shows the previous episode's position.
     */
    private fun LoadArgs.retrying(failed: PlayerUiState): LoadArgs {
        if (failed.startedContentId != contentId) return this
        val picks = routeIntentState.current?.takeIf { it.contentId == contentId }
        // A try that failed before it played shows no tracks, which would read as
        // Off; the picks made in this player and automatic selection decide then.
        pendingVersionSwitchCarry = if (hasRenderedFirstFrame) versionSwitchTrackChoices(failed) else null
        pendingLocalTrackChoices = localTrackChoices(failed)
        return copy(
            initialAudioTrackIndex = initialAudioTrackIndex.takeIf { picks == null || it == picks.audioTrackIndex },
            initialSubtitleTrackIndex = initialSubtitleTrackIndex.takeIf { picks == null || it == picks.subtitleTrackIndex },
            // Also 0:00 after a skip back to the start, and never rewound from there.
            resumePositionOverride = failed.position,
            suppressResumeRewind = true,
        )
    }

    /** "Try Anyway" escape hatch: replay the last load bypassing the gate. */
    fun playIgnoringServerReachability() {
        val args = lastLoadArgs ?: return
        replayLoad(args, force = true)
    }

    /** Loads [args] again, unless the party has moved on from their title: its next one is on its way. */
    private fun replayLoad(
        args: LoadArgs,
        force: Boolean,
        preservePaused: Boolean? = null,
        playIntent: Boolean = false,
    ) {
        if (!currentRoomContext.sameEpochAs(args.room)) return
        loadContent(
            contentId = args.contentId,
            preferredFileId = args.preferredFileId,
            versionChosen = args.versionChosen,
            preferredQuality = args.preferredQuality,
            initialAudioTrackIndex = args.initialAudioTrackIndex,
            initialSubtitleTrackIndex = args.initialSubtitleTrackIndex,
            resumePositionOverride = args.resumePositionOverride,
            suppressResumeRewind = args.suppressResumeRewind,
            preservePaused = preservePaused ?: args.preservePaused,
            force = force,
            preserveRouteIntent = true,
            // Where this player was, like an in-place restart; before this title had a session, the room's position.
            room = args.room?.let { room ->
                val state = _uiState.value
                val played = endedRoomSessionId == null || state.sessionId != endedRoomSessionId
                roomRestartContext(state.position.takeIf { played && it > 0.0 }) ?: room
            },
            remote = args.remote,
            streams = args.streams,
            playIntent = playIntent,
        )
    }

    private fun ownsLoad(owner: MobilePlayerLoadOwner): Boolean = loadOwners.owns(owner)

    private suspend fun stopStaleReadySession(sessionId: String?) {
        sessionId ?: return
        withContext(NonCancellable) {
            try {
                playbackSessionManager.stopSession(sessionId)
            } catch (error: Exception) {
                Log.w(TAG, "Could not stop stale player load session $sessionId", error)
            }
        }
    }

    private fun resolvePausedForLoad(
        inWatchParty: Boolean,
        preservePaused: Boolean?,
        loadStartPlayIntentRevision: Long,
        currentPaused: Boolean,
    ): Boolean = when {
        inWatchParty -> true // A Watch Party prepares paused; only an accepted room command plays.
        castOwnsPlayback -> true
        playIntentRevision != loadStartPlayIntentRevision -> currentPaused
        preservePaused != null -> preservePaused
        else -> false
    }

    private suspend fun applyCoordinatorStateToUi(
        playbackState: VideoPlayerUiState.Ready,
        preferredFileId: Int?,
        initialAudioTrackIndex: Int?,
        initialSubtitleTrackIndex: Int?,
        isSessionRenewal: Boolean,
        /** [initialSubtitleTrackIndex] is the server's index, not a row of the detail screen. */
        namesServerSubtitle: Boolean,
        loadOwner: MobilePlayerLoadOwner,
        watchOwner: org.siloserver.silo.network.AuthScopeSnapshot?,
        room: WatchPartyPlaybackContext? = null,
        carriedTrackChoices: org.siloserver.silo.model.playback.CarriedSeriesTrackChoices? = null,
        preservePaused: Boolean? = null,
        loadStartPlayIntentRevision: Long = playIntentRevision,
    ) {
        val watchMetadata = ReadyWatchMetadata(
            catalogRepository, watchOwner, playbackState.contentId, playbackState.serverUrl, browseLibraryId,
        ) { ownsLoad(loadOwner) }
        // Reuse the WatchDetail already fetched by the starter when available
        // instead of blocking ExoPlayer preparation on a duplicate /watch/{id}
        // round-trip; still verify load/viewer ownership before applying.
        if (!watchMetadata.current()) {
            stopStaleReadySession(playbackState.sessionId)
            return
        }
        val watchDetail = (playbackState.watchDetail ?: watchMetadata.read())?.let { detail ->
            (seriesTrackChoiceWriter?.overlayPendingChoice(detail) ?: detail)
                .withCarriedSeriesTrackChoices(carriedTrackChoices)
        }
        if (!watchMetadata.current()) {
            stopStaleReadySession(playbackState.sessionId)
            return
        }
        val channelPlay = currentChannel != null
        val versions = watchDetail?.versions?.takeIf { it.isNotEmpty() }
            // A channel has one version: the one on air.
            ?.let { all -> if (channelPlay) all.filter { it.fileId == playbackState.fileId }.takeIf { it.isNotEmpty() } else all }
            // The versions the start chose from. A subtitle pick is a position in one of their lists.
            ?: playbackState.versions.takeIf { it.isNotEmpty() }
            ?: playbackState.fileId
                ?.let { fileId ->
                    listOf(
                        FileVersion(
                            fileId = fileId,
                            duration = playbackState.durationSeconds ?: 0.0,
                            chapters = playbackState.chapters.takeIf { it.isNotEmpty() },
                        ),
                    )
                }
            ?: emptyList()
        val versionIndex = playbackState.fileId
            ?.let { fileId -> versions.indexOfFirst { it.fileId == fileId } }
            ?.takeIf { it >= 0 }
            ?: watchDetail?.let { findPreferredVersion(it, preferredFileId, null) }
            ?: 0
        val version = versions.getOrNull(versionIndex)
        val selectedAudioOrdinal = selectedAudioTrackOrdinal(
            selectedServerIndex = playbackState.audioTrackIndex,
            audioTracks = version?.audioTracks.orEmpty(),
        )
        // Resolve the detail screen's explicit pick FIRST: the persisted/auto
        // chain below is suppressed only when the pick actually RESOLVES, so an
        // unmatchable pick falls through to persisted → auto instead of Off.
        // The pick is a position in the catalog subtitle list, so it is found
        // in the mounted list before selecting.
        // resolveInitialMobileSubtitleOrdinal returns null when a real
        // pick can't be matched to the mounted list; it maps an explicit -1
        // (deliberate Off from the detail page) to -1, a resolved pick that is
        // honored and persisted like any other explicit choice.
        val requestedSubtitleIndex = if (isSessionRenewal) {
            authoritativePlaybackSubtitleOrdinal(
                serverIndex = playbackState.playbackPlan?.selectedTracks?.subtitleIndex,
                playbackTracks = playbackState.subtitleUrls,
            )
        } else if (namesServerSubtitle) {
            initialSubtitleTrackIndex?.let { authoritativePlaybackSubtitleOrdinal(it, playbackState.subtitleUrls) }
        } else {
            initialSubtitleTrackIndex?.let { requested ->
                resolveInitialMobileSubtitleOrdinal(
                    requestedOrdinal = requested,
                    catalogTracks = version?.subtitleTracks.orEmpty(),
                    mountedSubtitles = playbackState.subtitleUrls,
                )
            }
        }
        // A RESOLVED explicit pick (including an explicit -1 Off) wins over the
        // persisted/auto chain. A pick that failed to resolve (null) does NOT
        // suppress it — otherwise one unmatchable pick would strand playback on
        // Off and (via onSubtitleSelectionApplied) persist that Off for every
        // future playback.
        val explicitSubtitlePickResolved = !isSessionRenewal && requestedSubtitleIndex != null
        val localTrackSelection = version?.fileId
            ?.takeIf { initialAudioTrackIndex == null || !explicitSubtitlePickResolved }
            ?.let { fileId -> userItemStatePort.localTrackSelection(playbackState.contentId, fileId) }
        if (!watchMetadata.current()) {
            stopStaleReadySession(playbackState.sessionId)
            return
        }
        // Online the per-file memory only restores the track the server's
        // series choice already names; another one is an older pick it replaced.
        val audioResetToAuto = watchDetail
            ?.let { org.siloserver.silo.model.playback.seriesTrackChoiceKey(it.seriesId, it.contentId) }
            ?.let { seriesTrackChoiceWriter?.pendingAudio(it) }
            ?.let { it.choice == null } == true
        val persistedAudioIndex = if (initialAudioTrackIndex == null) {
            version?.audioTracks
                ?.let { tracks ->
                    resolveAudioTrackOrdinal(
                        tracks,
                        org.siloserver.silo.model.playback.localAudioMemoryForSeriesChoice(
                            localFingerprint = localTrackSelection?.audioFingerprint,
                            tracks = tracks,
                            // The plan's audio: the starter already weighed the
                            // memory against the series choice and any Auto reset.
                            serverOrdinal = playbackState.playbackPlan?.selectedTracks?.audioIndex
                                ?: version.effectiveAudioTrackIndex,
                            resetToAuto = audioResetToAuto,
                        ),
                    )
                }
        } else {
            null
        }
        // The series choice saved on the server is the truth while online;
        // this device's per-file memory only fills in for it offline, or to
        // re-find that same choice where the signature alone cannot.
        val seriesSubtitleSignature = watchDetail?.effectiveSubtitleTrackSignature
        val freshSubtitleRestore = prepareMobileFreshSubtitleRestore(
            mediaFileId = version?.fileId ?: playbackState.fileId,
            mountedSubtitles = playbackState.subtitleUrls,
            sessionId = playbackState.sessionId.orEmpty(),
            persistedPreference = org.siloserver.silo.model.playback.localSubtitleMemoryForSeriesChoice(
                localPreference = localTrackSelection?.subtitleFingerprint,
                serverChoiceKnown = watchDetail != null,
                signature = seriesSubtitleSignature,
                // Where the server's rows hold the chosen track, Auto finds it
                // by its signature and an older local pick must not win.
                candidates = playbackState.subtitleUrls.map { it.toMobileAutoSubtitleCandidate() },
                effectiveMode = watchDetail?.effectiveSubtitleMode,
                resetToAuto = watchDetail
                    ?.let { org.siloserver.silo.model.playback.seriesTrackChoiceKey(it.seriesId, it.contentId) }
                    ?.let { seriesTrackChoiceWriter?.subtitleResetToAuto(it) } == true,
            )
                ?.takeUnless { explicitSubtitlePickResolved || isSessionRenewal },
            authoritativeInventory = playbackState.playbackPlan != null,
            loadDownloadedSubtitles = subtitlesRepository::list,
        )
        if (!watchMetadata.current()) {
            stopStaleReadySession(playbackState.sessionId)
            return
        }
        val mountedSubtitles = freshSubtitleRestore.subtitleTracks
        val persistedSubtitleIndex = freshSubtitleRestore.persistedSelectionOrdinal
        val autoSubtitleSelection = if (
            !isSessionRenewal &&
            !explicitSubtitlePickResolved &&
            !freshSubtitleRestore.persistedPreferencePresent &&
            persistedSubtitleIndex == null
        ) {
            resolveMobileAutoSubtitleSelection(
                audioTracks = version?.audioTracks ?: emptyList(),
                selectedAudioIndex = playbackState.audioTrackIndex,
                subtitles = mountedSubtitles,
                preferredLanguage = playbackState.preferredTextLanguage,
                subtitleMode = playbackState.preferredSubtitleMode,
                showForcedSubtitles = playbackState.showForcedSubtitles,
                trackSignature = seriesSubtitleSignature,
                fallbackLanguage = playbackState.fallbackTextLanguage,
            )
        } else {
            MobileSubtitleAutoSelection.NoChange
        }
        val requestedCommittedSubtitleIndex = requestedSubtitleIndex
            ?.takeIf { it == -1 || it in mountedSubtitles.indices }
        val serverCommittedSubtitleIndex = playbackState.playbackPlan
            ?.selectedTracks
            ?.subtitleIndex
            ?.let { selectedIndex ->
                mountedSubtitles.indexOfFirst { it.index == selectedIndex }
                    .takeIf { it >= 0 }
            }
            ?: -1
        val resolvedSubtitleIndex = requestedCommittedSubtitleIndex ?: serverCommittedSubtitleIndex
        val deferredSubtitleIdentity = if (!isSessionRenewal && requestedCommittedSubtitleIndex == null) {
            freshSubtitleRestore.persistedSelectionIdentity
                ?: when (autoSubtitleSelection) {
                    is MobileSubtitleAutoSelection.Select ->
                        mountedSubtitles
                            .getOrNull(autoSubtitleSelection.ordinal)
                            ?.let(::mobileSubtitleIdentity)
                            ?: SubtitleIdentity.Off
                    MobileSubtitleAutoSelection.Disable -> SubtitleIdentity.Off
                    MobileSubtitleAutoSelection.NoChange -> null
                }
        } else {
            null
        }

        if (!watchMetadata.current()) {
            stopStaleReadySession(playbackState.sessionId)
            return
        }
        val published = loadOwners.runIfOwned(loadOwner) {
            // Adopted only by the load that publishes: a superseded one must
            // not replace the owner of the playback on screen.
            trackChoiceOwner = watchOwner
            val mountGeneration = expectNextMediaMount()
            val preservesNextUp = nextUpTransitionGate.expectMount(
                contentId = playbackState.contentId,
                mountToken = mountGeneration,
            )
            _uiState.update {
                val resolvedPaused = resolvePausedForLoad(
                    inWatchParty = room != null,
                    preservePaused = preservePaused,
                    loadStartPlayIntentRevision = loadStartPlayIntentRevision,
                    currentPaused = it.isPaused,
                )
                it.copy(
                isLoading = false,
                error = null,
                title = watchDetail?.title ?: playbackState.title,
                seriesTitle = watchDetail?.seriesTitle,
                contentType = watchDetail?.type ?: playbackState.contentType,
                subtitle = watchDetail?.let { detail -> buildSubtitle(detail) } ?: playbackState.subtitle.orEmpty(),
                subtitleEpisode = watchDetail?.let(::episodeSubtitle),
                episodeLabels = watchDetail?.episodeLabels,
                episodeAirDate = watchDetail?.airDate,
                subtitleYear = watchDetail?.let(::subtitleYear),
                artworkUrl = playbackState.artworkUrl,
                sessionId = playbackState.sessionId
                    ?.also { retainedOwnedSessionId = it },
                playMethod = playbackState.playMethod,
                playbackPlan = playbackState.playbackPlan,
                requestHeaders = playbackState.requestHeaders,
                authorizedMediaOriginSessionId = playbackState.authorizedMediaOriginSessionId,
                delivery = playbackState.delivery,
                streamUrl = playbackState.streamUrl,
                container = playbackState.container,
                serverUrl = playbackState.serverUrl,
                accessToken = playbackState.accessToken,
                startPosition = playbackState.startPositionSeconds,
                mediaMountGeneration = mountGeneration,
                position = playbackState.sourceStartPositionSeconds,
                // V3 source duration is authoritative. Zero means the plan did
                // not declare one; neither catalog nor Media3 may substitute it.
                duration = playbackState.durationSeconds?.takeIf { it > 0.0 } ?: 0.0,
                serverDuration = playbackState.durationSeconds?.takeIf { it > 0.0 } ?: 0.0,
                // A Watch Party prepares paused; only an accepted room command plays.
                // Session renewals preserve pre-load pause intent unless the viewer
                // changed play/pause state while the renewal was in flight.
                isPlaying = !resolvedPaused,
                isPaused = resolvedPaused,
                subtitleTracks = mountedSubtitles,
                audioTracks = version?.audioTracks ?: emptyList(),
                selectedAudioIndex = selectedAudioOrdinal,
                selectedSubtitleIndex = resolvedSubtitleIndex,
                intro = playbackState.intro,
                credits = playbackState.credits,
                recap = playbackState.recap,
                preview = playbackState.preview,
                markerSegments = playbackState.markerSegments,
                // Chapters and the next episode belong to a library title.
                chapters = if (channelPlay) emptyList() else playbackState.chapters.ifEmpty { version?.chapters.orEmpty() },
                versions = versions,
                selectedVersionIndex = versionIndex,
                seriesId = watchDetail?.seriesId.takeIf { !channelPlay },
                seasonNumber = watchDetail?.seasonNumber.takeIf { !channelPlay },
                episodeNumber = watchDetail?.episodeNumber.takeIf { !channelPlay },
                nextEpisode = it.nextEpisode.takeIf { preservesNextUp },
                showUpNext = it.showUpNext && preservesNextUp,
                isNextUpTransitioning = preservesNextUp,
                upNextVideoEnded = it.upNextVideoEnded && preservesNextUp,
                upNextOverCredits = false,
                upNextEarlyEnd = null,
                upNextCountdownSeconds = null,
                // T11: clear the subtitle-refresh nonce on every fresh mount.
                // It is bumped once per post-download refresh; without this
                // reset a later backend recreation (version switch / recovery
                // fallback) would see a stale nonce>0 and re-fire a spurious
                // second refresh racing the primary mount effect.
                subtitleRefreshNonce = 0,
                preferredAudioLanguage = playbackState.preferredAudioLanguage,
                preferredTextLanguage = playbackState.preferredTextLanguage,
                offlineSubtitleLanguage = null,
                offlineAudioByPosition = false,
                )
            }

            val mountedState = _uiState.value
            // The row says how the track can be fetched; the plan says how it
            // plays. An ASS row on an HLS transcode stays a sidecar row while
            // the plan burns it in. The mode belongs to the plan's own track
            // only: an explicit pick resolved to another row keeps its row's
            // identity.
            val planSubtitleMode = playbackState.playbackPlanV3?.subtitle?.mode
            val planSubtitleIndex = playbackState.playbackPlan?.selectedTracks?.subtitleIndex
            val committedRow = mountedState.subtitleTracks.getOrNull(mountedState.selectedSubtitleIndex)
            val committedIdentity = committedRow
                ?.let(::mobileSubtitleIdentity)
                ?.let { identity ->
                    planSubtitleMode
                        ?.takeIf { committedRow.index == planSubtitleIndex }
                        ?.let(identity::deliveredAs)
                        ?: identity
                }
                ?: SubtitleIdentity.Off
            mobileSubtitleTransactions.resetContent(
                context = mobileSubtitleContext(mountedState),
                committedIdentity = committedIdentity,
            )
            if (explicitSubtitlePickResolved && openedWithSubtitlePick) {
                chosenSubtitles[playbackState.contentId] = ChosenSubtitle(mountedState.mediaFileId, committedIdentity)
            }
            if (
                explicitSubtitlePickResolved ||
                initialAudioTrackIndex != null &&
                initialAudioTrackIndex in mountedState.audioTracks.indices
            ) {
                mobileSubtitleTransactions.persistCommittedSelection()
            }
            deferredSubtitleIdentity
                ?.takeIf { !it.playsAs(committedIdentity) }
                ?.let(mobileSubtitleTransactions::select)

            // Seeded whether or not it differs from what the server reported.
            // Equality with the plan is not evidence the RENDERER is on that
            // track: a direct-play file mounts every track and Media3 picks its
            // own default, which is precisely the case this exists for.
            val restoreOrdinal = persistedAudioIndex
                ?: initialAudioTrackIndex
                ?: selectedAudioOrdinal
            if (restoreOrdinal in _uiState.value.audioTracks.indices) {
                setDesiredAudio(restoreOrdinal, explicit = false)
                if (restoreOrdinal != selectedAudioOrdinal) {
                    selectAudio(restoreOrdinal, userInitiated = false)
                }
            }
        }
        if (!published) {
            stopStaleReadySession(playbackState.sessionId)
            return
        }

        // Begin observing intro auto-skip inputs for this session.
        startIntroAutoSkipObserver()
        // During an in-place Next Up handoff the old card remains authoritative
        // until the successor's own first frame. Fetching its following episode
        // earlier could replace that card while it is still masking the mount.
        if (!nextUpTransitionGate.isActive && !channelPlay) {
            resolveNextEpisode()
            // Defer fetching the 100KB+ Home/On-Deck carousel until after the
            // first video frame renders so it never competes with player startup.
            pendingOnDeckLoad = true
        }

        // Schedule controls auto-hide
        scheduleControlsHide()
    }

    /** Starts the skip pills for the playback just published, streamed or downloaded. */
    private fun startIntroAutoSkipObserver() {
        // In a Watch Party an intro never skips on its own: the mode is pinned
        // to Ask, so the controller only offers the pill and the screen sends
        // its Skip as a room seek (or hides it from members who cannot seek).
        val introMode = if (inRoom) flowOf(IntroSkipMode.ASK) else playerSettingsStore.introSkipModeFlow
        // Group membership can change while these observers are running.
        val allowAutoSkip = { remoteDevices?.allowsAutomaticSkip(_uiState.value.sessionId) != false }
        // An episode may have several intros: the prompt follows the one that
        // last started, so an `always` undo survives the seek past its end.
        val introOccurrence = _uiState
            .map { it.markerTimeline.occurrenceAt(MarkerKind.Intro, it.position) }
            .distinctUntilChanged()
        val position = _uiState
            .map { it.position }
            .distinctUntilChanged()
        val playbackKey = _uiState
            .map { state ->
                val fileId = state.versions.getOrNull(state.selectedVersionIndex)?.fileId
                "${state.sessionId}:${fileId}"
            }
            .distinctUntilChanged()
        // Filtered, not raw: isPlaying dips for a rebuffer exactly as it
        // does for a deliberate pause, and a pause that reaches the
        // controller freezes the timer. isPaused is the viewer's own press
        // and needs no filtering, so it freezes on the frame of the press.
        val playbackActive = _uiState
            .map { it.isPlaying && !it.isLoading }
            .settlingFalseEdges(
                graceMillis = PLAYBACK_PAUSE_GRACE_MS,
                deliberatelyInactive = _uiState.map { it.isPaused },
            )
        introObserverJob?.cancel()
        introObserverJob = introAutoSkipController.observe(
            position = position,
            introRange = introOccurrence,
            mode = introMode,
            introKey = playbackKey,
            allowAutoSkip = allowAutoSkip,
            onSeek = { seekToSec -> seekWithoutViewerAction(seekToSec) },
            // Let automatic skips run while locked. Once the controller
            // offers Undo, hold its timer until the viewer can act.
            playbackActive = combine(playbackActive, touchLockActive, introSkipState) { active, locked, pill ->
                active && !(locked && pill is IntroAutoSkipState.Skipped)
            }.distinctUntilChanged(),
            controlsVisible = skipPillControlsVisible,
        )
        // The recap and credits pill freezes, or waits to start, while the
        // intro pill or Up Next covers it, so it shows with the time it had.
        val autoSkipRecap = if (inRoom) flowOf(false) else playerSettingsStore.autoSkipRecapFlow
        val autoSkipCredits = if (inRoom) flowOf(false) else playerSettingsStore.autoSkipCreditsFlow
        // Keyed by the file, not the session, so a replan can't skip a range
        // again that the viewer went back to watch.
        val segmentKey = _uiState
            .map { state -> "${state.contentId}:${state.versions.getOrNull(state.selectedVersionIndex)?.fileId}" }
            .distinctUntilChanged()
        segmentObserverJob?.cancel()
        segmentObserverJob = segmentSkipController.observeSegmentPill(
            // A quick skip burst previews several targets before committing one.
            position = position.filter { quickSkipAccumulator.pending == null },
            markers = _uiState.map { it.markerTimeline }.distinctUntilChanged(),
            playbackKey = segmentKey,
            playbackActive = combine(
                playbackActive,
                introAutoSkipController.state,
                _uiState.map { it.showUpNext },
            ) { active, intro, upNext -> active && !intro.isVisible && !upNext },
            controlsVisible = skipPillControlsVisible,
            autoSkipRecap = autoSkipRecap,
            autoSkipCredits = autoSkipCredits,
            allowAutoSkip = allowAutoSkip,
            onSeek = { seekToSec -> if (!showUpNextOverCredits(seekToSec)) seekWithoutViewerAction(seekToSec) },
        )
    }

    /**
     * Preflight signaled the selected track combo can't be direct-played on
     * this device. Fall back to a transcoded stream at the current position.
     * The user-facing notice explains *why* — "Lossless audio not supported"
     * reads differently than "DV Profile 7 not supported", and a single
     * "not supported" banner would hide both.
     */
    fun onUnsupportedPlayback(
        reason: Playability,
        mediaMountGeneration: Long,
        servicePlayer: androidx.media3.common.Player? = null,
    ) {
        val state = _uiState.value
        if (mediaMountGeneration != state.mediaMountGeneration) return
        if (state.error == DAMAGED_VIDEO) return
        if (state.isNextUpTransitioning && state.isLoading) return
        state.sessionId ?: return

        if (reason is org.siloserver.silo.common.player.Playability.StartupStalled &&
            damageRecovery.pending(mediaMountGeneration)
        ) {
            recoverDamagedVideo(state, servicePlayer, null)
            return
        }

        val notice = when (reason) {
            is Playability.UnsupportedDvProfile ->
                "This device cannot play Dolby Vision Profile ${reason.profile}. Falling back to transcoded stream."
            is Playability.DvBaseLayerMetadataMismatch,
            is Playability.DvBaseLayerOutputMismatch,
            is Playability.DvBaseLayerDecoderUnavailable,
            ->
                "The Dolby Vision base-layer route could not be verified on this output. Requesting another route."
            is Playability.UnsupportedAudioCodec ->
                "Lossless audio not supported on this output. Falling back to transcoded stream."
            is Playability.UnsupportedChannelCount ->
                "Audio channel count not supported. Falling back to transcoded stream."
            is Playability.StartupStalled ->
                "Playback did not start cleanly on this device. Falling back to transcoded stream."
            Playability.Supported -> return
        }
        Log.i(TAG, "Preflight fallback: $notice")

        // A plan, first or replacement, whose transport stalled past the
        // start deadline on a link measurably slower than its bitrate lowers
        // on Auto, as a long stall would, instead of replanning the same
        // quality. A decoder or renderer failure keeps its failure path, and
        // so does a stall with no such evidence; the controller keeps it for
        // a renderer wait and for an outage, which the reconnect path owns.
        if (reason is Playability.StartupStalled &&
            reason.classification == "transport_stall" &&
            bufferingQualityEnabled
        ) {
            val mount = state.mediaMountGeneration
            val generation = playbackRecoveryGeneration
            val lowering = bufferingQualityController.onStartDeadlineMissed {
                // The lowering came to nothing: fail this load as before, if it is still the one mounted.
                val current = _uiState.value
                if (generation == playbackRecoveryGeneration && current.mediaMountGeneration == mount) {
                    Log.i(TAG, "buffering_quality start_deadline_lowering_failed action=failure_path")
                    runStartFailurePath(reason, notice, current)
                }
            }
            if (lowering) {
                Log.i(
                    TAG,
                    "buffering_quality start_deadline_missed action=lower " +
                        "observed_kbps=${playbackSessionManager.observedPlanThroughputKbps()} " +
                        "classification=${reason.classification} buffered_ahead_ms=${reason.bufferedAheadMs}",
                )
                return
            }
        }
        runStartFailurePath(reason, notice, state)
    }

    /**
     * The failure path of a plan that cannot play here: one same-route reopen
     * of a stalled transport, else a replan that reports the failure.
     */
    private fun runStartFailurePath(reason: Playability, notice: String, state: PlayerUiState) {
        state.sessionId ?: return
        if (reason is Playability.StartupStalled &&
            reason.classification == "transport_stall" &&
            state.playbackPlan != null &&
            transientNetworkRetries < MAX_TRANSIENT_NETWORK_RETRIES &&
            playbackSessionManager.recordTransportReopen()
        ) {
            transientNetworkRetries++
            reopenSameRoute(state, "client_retry=transport_reopen", endLoading = false)
            return
        }

        startProtocolV3Replan(
            classification = reason.failureClassification(),
            notice = notice,
            state = state,
            diagnostics = reason.failureDiagnostics(),
        )
    }

    /**
     * Player runtime error (decoder init, source, network after prepare).
     * Mirrors TvPlayerViewModel.onPlayerError: a transient network blip retries
     * the SAME route a bounded number of times (budget restored once playback
     * progresses), everything else walks the recovery ladder — alternate
     * direct engine first, then the plan's server remux/transcode candidates.
     * Previously the mobile player had no error handling at all: a decoder or
     * IO failure left the screen on a stale frame/spinner forever.
     */
    /**
     * @param servicePlayer the in-process player the error came from, when the
     * screen has it. The controller-side [error] has lost its renderer
     * attribution; the service player still knows which renderer failed.
     */
    fun onPlayerError(
        error: androidx.media3.common.PlaybackException,
        servicePlayer: androidx.media3.common.Player? = null,
        mediaMountGeneration: Long? = null,
        videoTransformStuckAtStartup: Boolean = false,
    ) {
        val state = _uiState.value
        if (mediaMountGeneration != null && mediaMountGeneration != state.mediaMountGeneration) {
            return
        }
        if (state.isNextUpTransitioning && (state.isLoading || mediaMountGeneration == null)) {
            return
        }
        // The room moved on and this session has been stopped: the error is
        // the outgoing media's, and recovering it would load over the room's.
        if (currentRoomContext != null && state.isLoading && loadJob?.isActive == true) return
        // Up Next is back and its stream was stopped: what is still mounted has nothing to report.
        if (state.upNextStartFailure != null) return
        // The player is still reading a Silo Direct route that a newer open of
        // its session replaced (a local 404); the plan that replaced it is on its
        // way to the player, so this is no playback failure.
        if (org.siloserver.silo.common.player.isRetiredDirectRouteError(error, state.streamUrl)) {
            Log.i(TAG, "player_error ignored: retired Direct route error=${error.errorCodeName}")
            return
        }
        // The recovery request reports this to the server; it is never shown.
        val message = error.localizedMessage?.takeIf { msg -> msg.isNotBlank() }
            ?: "Playback failed. Please try again."
        val pendingSeekTarget = activeSeekTargetSec
        if (pendingSeekTarget != null &&
            (serverSeekRecoveryInFlight ||
                recoveryJob?.isActive == true ||
                positionReportsBlockedForPendingLoad ||
                awaitingMediaMountGeneration != null)
        ) {
            // The listener belongs to the currently mounted Media3 item, which
            // is still the old transport while a server response/remount is in
            // flight. Do not let that stale callback demote the replacement
            // route before it has even been mounted and acknowledged.
            Log.i(
                TAG,
                "seek_recovery seek_id=$activeSeekId action=ignore_stale_player_error " +
                    "error=${error.errorCodeName}",
            )
            DiagnosticsPlaybackLogger.seek(DiagnosticsSeekEvent.PlayerErrorIgnored, reason = error.errorCodeName)
            seekRecoveryRollbackInvalidated = true
            return
        }
        if (state.error == DAMAGED_VIDEO) return
        val resolved = error.resolveInProcessError(servicePlayer)
        if (resolved.hasDamagedVideoSample() ||
            (damageRecovery.pending(state.mediaMountGeneration) && resolved.failedDamageSkip())
        ) {
            // An unattributed callback cannot authorize a jump. Only surface
            // a fatal error still held by the player before any replacement.
            if (mediaMountGeneration == null) {
                if (servicePlayer?.playerError === resolved && !damageRecovery.attempted(state.sessionId)) {
                    stopDamagedVideo(servicePlayer)
                }
                return
            }
            if (resolved.hasDamagedVideoSample() && !resolved.claimDamagedVideoSample()) return
            recoverDamagedVideo(state, servicePlayer, resolved.damagedSampleSeconds())
            return
        }
        val isAudioSinkFailure = error.errorCode in setOf(
            androidx.media3.common.PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            androidx.media3.common.PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
            androidx.media3.common.PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED,
            androidx.media3.common.PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED,
        )
        if (isAudioSinkFailure) {
            val track = state.audioTracks.getOrNull(state.selectedAudioIndex)
            val mime = track?.codec.toAudioMimeType()
            val plan = state.playbackPlan
            if (mime != null && plan != null &&
                playbackSessionManager.trySingleLocalPcmRetry(mime, track?.channels ?: 0)
            ) {
                reopenSameRoute(state, "client_retry=pcm_decode:$mime:${track?.channels ?: 0}", endLoading = false) {
                    it.copy(
                        claims = it.claims.copy(
                            audio = it.claims.audio.copy(passthrough = false, reason = "client_pcm_retry"),
                        ),
                    )
                }
                return
            }
        }
        // A seek can expose a broken byte-range/container boundary even when
        // startup decoding was healthy. Only those seek-scoped transport and
        // parser failures get the same-recipe reanchor; decoder, DV transform,
        // and audio failures must keep their specialized recovery paths.
        if (state.sessionId != null && pendingSeekTarget != null &&
            hasRenderedFirstFrame &&
            !sameRouteSeekRecoveryAttempted && error.isSameRouteSeekReanchorCandidate()
        ) {
            sameRouteSeekRecoveryAttempted = true
            Log.w(
                TAG,
                "seek_recovery seek_id=$activeSeekId action=same_route_reanchor " +
                    "target_source_seconds=$pendingSeekTarget error=${error.errorCodeName}",
                error,
            )
            DiagnosticsPlaybackLogger.seek(DiagnosticsSeekEvent.PlayerErrorReanchor, reason = error.errorCodeName)
            startSeekReanchor(
                targetSourceSec = pendingSeekTarget,
                reason = "player_error_same_route",
                rollbackAllowed = false,
                diagnostics = mapOf(
                    "error_code" to error.errorCode.toString(),
                    "error_code_name" to error.errorCodeName,
                    "error_cause" to (error.cause?.javaClass?.simpleName ?: "unknown"),
                ),
            )
            return
        }
        val isTransientNetwork =
            error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        val plan = state.playbackPlan
        if (isTransientNetwork &&
            state.sessionId != null &&
            plan != null &&
            transientNetworkRetries < MAX_TRANSIENT_NETWORK_RETRIES &&
            playbackSessionManager.recordTransportReopen()
        ) {
            transientNetworkRetries++
            Log.i(TAG, "Transient network error; retrying same route ($transientNetworkRetries/$MAX_TRANSIENT_NETWORK_RETRIES)")
            reopenSameRoute(state, "client_retry=transient_network:$transientNetworkRetries")
            return
        }
        if (state.sessionId != null) {
            val resolvedError = error.resolveInProcessError(servicePlayer)
            val classification = error.failureClassification(servicePlayer)
            val diagnostics = mapOf(
                "error_code" to error.errorCode.toString(),
                "error_code_name" to error.errorCodeName,
                "error_cause" to (resolvedError.cause?.javaClass?.simpleName ?: "unknown"),
            )
            val failedTrackType = error.failedRendererTrackType(servicePlayer)
            fun recover() {
                if (pendingSeekTarget != null) {
                    startSeekFailureRecovery(
                        targetSourceSec = pendingSeekTarget,
                        classification = classification,
                        notice = message,
                        diagnostics = diagnostics,
                        failedTrackType = failedTrackType,
                        allowStuckPlaybackQuarantine = videoTransformStuckAtStartup,
                    )
                } else {
                    startProtocolV3Replan(
                        classification = classification,
                        notice = message,
                        state = _uiState.value,
                        diagnostics = diagnostics,
                        failedTrackType = failedTrackType,
                        allowStuckPlaybackQuarantine = videoTransformStuckAtStartup,
                    )
                }
            }
            if (isTransientNetwork && plan != null) {
                waitOutOutage(routeFailed = if (reopenedAfterOutage) ::recover else null)
            } else {
                recover()
            }
            return
        }
        if (returnToUpNext(PLAYBACK_FAILED_MESSAGE)) return
        _uiState.update {
            it.copy(
                isLoading = false,
                error = PLAYBACK_FAILED_MESSAGE,
                isPlaying = false,
                isBuffering = false,
            )
        }
    }

    private fun recoverDamagedVideo(
        state: PlayerUiState,
        servicePlayer: androidx.media3.common.Player?,
        sampleSeconds: Double?,
    ) {
        val start = damageRecovery.nextStart(
            sessionId = state.sessionId,
            plan = state.playbackPlan,
            inRoom = inRoom,
            playerSeconds = servicePlayer?.currentPosition?.div(1000.0) ?: state.startPosition,
            sampleSeconds = sampleSeconds,
            durationSeconds = state.serverDuration,
            channelLiveSeconds = channelLiveSeconds(),
        )
        if (start != null) {
            pendingApproachingEndVideoEnded = null
            outageRecoveryJob?.cancel()
            cancelPendingQuickSkip()
            seekPresentationGuard.cancel()
            activeSeekTargetSec = null
            activeSeekId = null
            pendingNativeSeekAfterMount = null
            // The loader can fail just before the playback thread goes idle.
            // Stop first so prepare on the replacement cannot be a no-op.
            servicePlayer?.stop()
            reopenSameRoute(state, "client_retry=damaged_video", endLoading = false, startOverride = start)
            damageRecovery.expectMount(_uiState.value.mediaMountGeneration)
            return
        }
        stopDamagedVideo(servicePlayer)
    }

    private fun stopDamagedVideo(servicePlayer: androidx.media3.common.Player?) {
        resetPlaybackRecoveryState()
        resetBufferingQuality()
        nextUpTransitionGate.cancel()
        _uiState.update {
            it.copy(
                error = DAMAGED_VIDEO,
                isLoading = false,
                isPlaying = false,
                isBuffering = false,
                showUpNext = false,
                isNextUpTransitioning = false,
            )
        }
        mobileSubtitleTransactions.invalidate()
        servicePlayer?.stop()
    }

    /**
     * Reopens the playing plan at the current position, [edit]ed, with
     * [trace] appended to its decision trace: a same-route remount on a new
     * mount generation, without a server round-trip. The buffering controller
     * reads it as a reload of the plan it already has.
     */
    private fun reopenSameRoute(
        state: PlayerUiState,
        trace: String,
        endLoading: Boolean = true,
        startOverride: Double? = null,
        edit: (PlaybackExecutionPlan) -> PlaybackExecutionPlan = { it },
    ) {
        val plan = state.playbackPlan?.let(edit) ?: return
        val start = startOverride ?: plan.timeline.playerPositionForSource(state.position) ?: plan.timeline.playerStartSeconds
        val mountGeneration = expectNextMediaMount()
        bufferingReloadMount = mountGeneration
        _uiState.update {
            it.copy(
                isLoading = it.isLoading && !endLoading,
                error = null,
                playbackPlan = plan.copy(
                    timeline = plan.timeline.copy(playerStartSeconds = start),
                    decisionTrace = plan.decisionTrace + trace,
                ),
                startPosition = start,
                mediaMountGeneration = mountGeneration,
            )
        }
    }

    /**
     * Media requests failed, or went silent, and the player gave up: an
     * outage. It never ends playback by itself, and a failure replan sent
     * into it would tell the server the route failed (the server then has
     * nothing left to plan). So nothing is sent: once the device is online
     * and the server answers again, the same route reopens.
     *
     * [routeFailed] is the failure recovery of an error after that reopen,
     * before playing. It runs only while no outage is in progress: the
     * device is online and the server answers, so the route itself fails.
     * The media loads' own trouble cannot tell, because the failed request
     * that raised the error is one. Otherwise the wait goes on.
     */
    private fun waitOutOutage(routeFailed: (() -> Unit)? = null) {
        // The wait belongs to the mount that failed: a newer mount's error
        // replaces it, and it never acts on a mount that replaced its own.
        val mount = _uiState.value.mediaMountGeneration
        if (outageRecoveryJob?.isActive == true && outageMount == mount) return
        outageRecoveryJob?.cancel()
        outageMount = mount
        Log.i(TAG, "outage: waiting for the network and the server before reopening the same route")
        _uiState.update { it.copy(isLoading = false, isBuffering = true, error = null) }
        outageRecoveryJob = viewModelScope.launch {
            if (routeFailed != null && networkEvidenceProvider.snapshot().connected && serverAnswers()) {
                if (_uiState.value.mediaMountGeneration != mount) return@launch
                Log.i(TAG, "outage: the reopened route failed while the server answers; recovering")
                routeFailed()
                return@launch
            }
            var attempt = 0
            do {
                awaitNetworkRetry(networkEvidenceProvider.updates, attempt++)
            } while (!serverAnswers())
            if (_uiState.value.mediaMountGeneration != mount) {
                Log.i(TAG, "outage: over, but another mount replaced the failed one; not reopening")
                return@launch
            }
            Log.i(TAG, "outage: over after $attempt checks; reopening the same route")
            reopenedAfterOutage = true
            reopenSameRoute(_uiState.value, "client_retry=outage_end")
        }.endsDirectRecoveryWait()
    }

    private suspend fun serverAnswers(): Boolean =
        withTimeoutOrNull(SERVER_CHECK_TIMEOUT_MS) {
            runCatching { serverReachabilityMonitor.retryNow() }.getOrNull()?.status ==
                org.siloserver.silo.common.network.ServerReachabilityStatus.Reachable
        } == true

    private fun startProtocolV3Replan(
        classification: String,
        notice: String,
        state: PlayerUiState,
        diagnostics: Map<String, String> = emptyMap(),
        failedTrackType: Int? = null,
        allowStuckPlaybackQuarantine: Boolean = false,
        audioTrackIndexOverride: Int? = null,
        subtitleTrackIndexOverride: Int? = null,
        /** A new quality pair for the network; see [replanForNetworkQuality]. */
        qualityPair: PlaybackQualityPair? = null,
        /** The buffering-quality controller's replan; see [requestBufferingQualityReplan]. */
        bufferingQuality: BufferingQualityReplan? = null,
    ): Job? {
        if (_uiState.value.error == DAMAGED_VIDEO) return null
        val queuedRequest = MobileRecoveryReplan(classification, notice, subtitleTrackIndexOverride)
        if (recoveryJob?.isActive == true || serverSeekRecoveryInFlight) {
            // Never silently drop a user selection: queue it (newest wins) and
            // re-drive it when the in-flight recovery completes. Failure-driven
            // replans stay dropped — onPlayerError re-raises those. Native
            // subtitle failures have no player-error retry, so retain them.
            if (queuedRequest.shouldQueue) {
                queuedInvalidationReplan = queuedRequest
            }
            return null
        }
        if (mobileSubtitleTransactions.hasActiveTransaction) {
            if (classification in PlaybackSessionManager.USER_INVALIDATION_CLASSIFICATIONS) {
                queuedInvalidationReplan = queuedRequest
                return null
            }
            mobileSubtitleTransactions.invalidate()
        }
        val fileId = state.versions.getOrNull(state.selectedVersionIndex)?.fileId ?: return null
        val recoveryGeneration = playbackRecoveryGeneration
        // A rung the controller lowered to applies to this playback only, as
        // the session's override; the saved preference never changes.
        val bufferingPickedQuality = bufferingQuality?.qualityPreference
            ?.takeIf { videoQualityPreference(it) != PLAYBACK_QUALITY_AUTO }
        var bufferingPlanPublished = false
        recoveryJob = viewModelScope.launch {
            val selectedSubtitleTrackIndex = subtitleTrackIndexOverride ?: selectedServerSubtitleTrackIndex(
                selectedOrdinal = state.selectedSubtitleIndex,
                subtitleTracks = state.subtitleTracks,
            )
            val selectedAudioTrackIndex = audioTrackIndexOverride
                ?: selectedServerAudioTrackIndex(
                    selectedOrdinal = state.selectedAudioIndex,
                    audioTracks = state.versions.getOrNull(state.selectedVersionIndex)?.audioTracks.orEmpty(),
                )
            val dolbyVision = playerSettingsStore.dolbyVisionPolicySnapshot()
            // A local Dolby Vision recipe that failed on this hardware is
            // withdrawn before the replan context is built, so the server
            // plans from what this device can still execute rather than
            // handing back the route that just failed.
            capabilityDetector.transformQuarantine.noteFailure(
                classification = classification,
                activeTransformations = state.playbackPlan
                    ?.executableMedia3ClientTransformations()
                    .orEmpty(),
                failedTrackType = failedTrackType,
                allowStuckPlaybackQuarantine = allowStuckPlaybackQuarantine,
            )
            val capabilities = capabilityDetector.detect(dolbyVision = dolbyVision)
            val playbackContext = capabilityDetector.detectPlaybackContext(
                formFactor = "mobile",
                appVersion = BuildConfig.VERSION_NAME,
                dolbyVision = dolbyVision,
                capabilities = capabilities,
            )
            if (classification == "output_route_changed" &&
                playbackSessionManager.activeVideoAttemptMatchesOutputRoute(
                    output = playbackContext.output,
                    sessionId = state.sessionId,
                )
            ) {
                return@launch
            }
            val result = playbackSessionManager.replanActiveVideoSession(
                classification = classification,
                message = notice,
                positionSeconds = state.position,
                audioTrackIndex = selectedAudioTrackIndex,
                subtitleTrackIndex = selectedSubtitleTrackIndex,
                diagnostics = diagnostics,
                capabilities = capabilities,
                clientPlaybackContext = playbackContext,
                qualityPair = qualityPair,
                bufferingQuality = bufferingQuality,
                // A network move of the quality pair is not the user's change: it
                // sends the playing plan's transport instead of asking Silo Direct.
                userIntent = qualityPair == null &&
                    PlaybackSessionManager.isUserIntentReplan(classification, bufferingQuality),
            )
            // Returning on a stale generation is not enough on its own. By the
            // time this call returns, the manager has already committed and
            // taken ownership of the replacement session — so dropping the
            // result quietly leaves a transcode running on the server that
            // nothing will ever stop. The viewer sees playback exit; the server
            // holds the stream slot until it times out. Release it when the
            // generation moved on, the way TV already does; the adoption below
            // owns the cancellation windows past this point.
            val abandonedSessionId = (result as? ApiResult.Success)
                ?.data
                ?.let { it as? VideoSessionStartV3.Ready }
                ?.session
                ?.sessionId
            if (!isActive || recoveryGeneration != playbackRecoveryGeneration) {
                // Released on the manager's own scope, which outlives this
                // screen: the whole point is to run after the reason for
                // abandoning, and this ViewModel's scope may already be gone.
                abandonedSessionId?.let(playbackSessionManager::abandonActiveVideoSessionAsync)
            }
            currentCoroutineContext().ensureActive()
            if (recoveryGeneration != playbackRecoveryGeneration) return@launch
            if (queuedRequest.isNonfatalFailure(result)) {
                showVersionSwitchMessage(PlayerMessage.Res(CommonR.string.player_notice_subtitlesFailedContinuing))
                _uiState.update { it.copy(isLoading = false, isBuffering = false) }
                return@launch
            }
            when (result) {
                is ApiResult.Success -> when (val decision = result.data) {
                    is VideoSessionStartV3.Ready -> {
                        val effectiveFileId = decision.session.mediaFileId.takeIf { it > 0 }
                            ?: decision.plan.effectiveMediaFileId
                            ?: fileId
                        val remountPosition = decision.plan.timeline
                            .replanMountPositionForSource(currentChannel.placeIn(effectiveFileId, state.position))
                        val roomFileId = currentRoomContext?.fileId
                        if (roomFileId != null && effectiveFileId != roomFileId) {
                            // The room pins its file through every replan; a plan
                            // for another file is refused, never played.
                            playbackSessionManager.abandonActiveVideoSessionAsync(decision.session.sessionId)
                            nextUpTransitionGate.cancel()
                            _uiState.update {
                                it.copy(
                                    error = PlayerMessage.Res(CommonR.string.player_watchParty_versionMismatch),
                                    isLoading = false,
                                    isBuffering = false,
                                )
                            }
                            return@launch
                        }
                        val catalogVersionIndex = state.versions
                            .indexOfFirst { it.fileId == effectiveFileId }
                        val effectiveVersions = if (catalogVersionIndex >= 0) {
                            state.versions
                        } else {
                            state.versions + (currentChannel?.version(effectiveFileId) ?: FileVersion(fileId = effectiveFileId))
                        }
                        val effectiveVersionIndex = catalogVersionIndex
                            .takeIf { it >= 0 }
                            ?: effectiveVersions.lastIndex
                        val effectiveVersion = effectiveVersions[effectiveVersionIndex]
                        val returnedSubtitleIndex = decision.plan.resolvedSelectedSubtitleIndex()
                        val authoritativeSubtitles = enrichAuthoritativePlaybackSubtitleChoices(
                            catalogTracks = effectiveVersion?.subtitleTracks.orEmpty(),
                            plannedTracks = decision.session.subtitleUrls.orEmpty(),
                        )
                        val downloaded = if (effectiveFileId == fileId) {
                            state.subtitleTracks
                                .filter(PlayerSubtitleInfo::isLocalDownloadedSubtitle)
                                .filterNot { local ->
                                    authoritativeSubtitles.any { it.index == local.index }
                                }
                                .map { track ->
                                    track.copy(
                                        url = rebaseDownloadedSubtitleUrl(
                                            track.url,
                                            decision.session.sessionId,
                                        ),
                                    )
                                }
                        } else {
                            emptyList()
                        }
                        val recoveredSubtitles = authoritativeSubtitles + downloaded.filter { it.url.isNotBlank() }
                        val returnedSubtitleOrdinal = returnedSubtitleIndex?.let { serverIndex ->
                            recoveredSubtitles.indexOfFirst { it.index == serverIndex }.takeIf { it >= 0 }
                        } ?: -1
                        val returnedSubtitleIdentity = recoveredSubtitles
                            .getOrNull(returnedSubtitleOrdinal)
                            ?.let(::mobileSubtitleIdentity)
                            ?.deliveredAs(decision.plan.subtitle.mode)
                            ?: SubtitleIdentity.Off
                        val returnedAudioIndex = decision.plan.selectedTracks.audio?.index
                            ?: decision.session.audioTrackIndex
                        // Conditional adoption, evaluated inside the lifecycle
                        // lock: an unconditional adopt can hand the lifecycle a
                        // session this screen has already stopped owning, and
                        // then the manager owns the replacement while the
                        // lifecycle still owns its predecessor and the UI owns
                        // neither.
                        var adopted = false
                        try {
                            adopted = sessionLifecycle.adoptActiveSessionIfCurrent(
                                replanOf = retainedOwnedSessionId ?: state.sessionId,
                                params = StartParams(
                                    contentId = state.contentId,
                                    fileId = effectiveFileId,
                                    capabilities = decision.capabilities,
                                    audioTrackIndex = returnedAudioIndex,
                                    subtitleTrackIndex = returnedSubtitleIndex ?: -1,
                                    qualityPreference = bufferingPickedQuality ?: currentMobileQualityPreference(),
                                    startPosition = decision.session.position,
                                    clientPlaybackContext = decision.clientPlaybackContext,
                                    writesProgress = writesLibraryState,
                                ),
                                session = decision.session,
                                isCurrent = {
                                    recoveryGeneration == playbackRecoveryGeneration && isActive
                                },
                            )
                        } finally {
                            // Covers refusal AND cancellation while waiting for
                            // the lifecycle mutex, which throws before isCurrent
                            // ever runs. NonCancellable because the usual reason
                            // for being here is that this coroutine was
                            // cancelled, and a cancelled coroutine cannot make
                            // the call that releases the server's stream slot —
                            // runCatching would only swallow the failure.
                            if (!adopted) {
                                withContext(NonCancellable) {
                                    runCatching {
                                        playbackSessionManager.stopSession(
                                            decision.session.sessionId,
                                        )
                                    }
                                }
                            }
                        }
                        if (!adopted) return@launch
                        // Ownership moved at adoption, so the exit token moves
                        // with it — and both exit routes read this token ahead
                        // of UI state precisely so this write wins. Publishing
                        // it only in the UI update below leaves a cancellation
                        // in between with the lifecycle owning the replacement
                        // while exit still names the predecessor, and the
                        // lifecycle then correctly refuses to stop it.
                        retainedOwnedSessionId = decision.session.sessionId
                        // Before the publication below, so the subtitle
                        // context and the Quality menu carry the lowered rung.
                        bufferingPickedQuality?.let { noteQualityCommitted(it, fromMenu = false) }
                        currentCoroutineContext().ensureActive()
                        if (recoveryGeneration != playbackRecoveryGeneration) return@launch
                        val before = _uiState.value
                        val mountedPlan = before.playbackPlan
                        val adoptedPlan = decision.session.playbackPlan
                        val subtitleUnchanged = returnedSubtitleIdentity == before.committedSubtitleIdentity || (
                            returnedSubtitleIdentity == SubtitleIdentity.Off && (
                                before.committedSubtitleIdentity is SubtitleIdentity.Downloaded ||
                                    before.committedSubtitleIdentity is SubtitleIdentity.LocalMedia3
                            )
                        )
                        if (decision.inPlace &&
                            effectiveFileId == before.mediaFileId &&
                            decision.session.sessionId == before.sessionId &&
                            subtitleUnchanged &&
                            mountedPlan != null &&
                            adoptedPlan != null
                        ) {
                            _uiState.update { current ->
                                current.copy(
                                    error = null,
                                    playbackPlan = (current.playbackPlan ?: mountedPlan)
                                        .withInPlaceAdoption(adoptedPlan),
                                    delivery = decision.plan.delivery,
                                    versions = effectiveVersions,
                                    selectedVersionIndex = effectiveVersionIndex,
                                    subtitleTracks = recoveredSubtitles,
                                )
                            }
                            bufferingPlanPublished = true
                            Log.i(TAG, "replan_in_place plan_id=${decision.plan.planId}")
                            return@launch
                        }
                        val mountGeneration = expectNextMediaMount()
                        nextUpTransitionGate.expectMount(
                            contentId = _uiState.value.contentId,
                            mountToken = mountGeneration,
                        )
                        val previousFileId = _uiState.value.mediaFileId
                        _uiState.update { current ->
                            current.copy(
                                error = null,
                                sessionId = decision.session.sessionId
                                    .also { retainedOwnedSessionId = it },
                                playMethod = decision.session.playMethod,
                                playbackPlan = decision.session.playbackPlan,
                                delivery = decision.plan.delivery,
                                streamUrl = decision.plan.stream.url,
                                requestHeaders = decision.plan.stream.effectiveRequestHeaders,
                                authorizedMediaOriginSessionId = decision.plan.authorizedMediaOriginSessionId,
                                container = decision.plan.stream.container
                                    ?: effectiveVersion?.container
                                    ?: current.container.takeIf { effectiveFileId == fileId },
                                startPosition = remountPosition.playerPositionSeconds,
                                mediaMountGeneration = mountGeneration,
                                versions = effectiveVersions,
                                selectedVersionIndex = effectiveVersionIndex,
                                subtitleTracks = recoveredSubtitles,
                                selectedSubtitleIndex = returnedSubtitleOrdinal,
                                committedSubtitleIdentity = returnedSubtitleIdentity,
                                audioTracks = effectiveVersion?.audioTracks.orEmpty(),
                                selectedAudioIndex = selectedAudioTrackOrdinal(
                                    returnedAudioIndex,
                                    effectiveVersion?.audioTracks.orEmpty(),
                                ),
                                duration = decision.session.durationSeconds ?: 0.0,
                                serverDuration = decision.session.durationSeconds ?: 0.0,
                                chapters = if (isChannelPlayback) emptyList() else effectiveVersion?.chapters.orEmpty(),
                                position = remountPosition.sourcePositionSeconds,
                            )
                        }
                        bufferingPlanPublished = true
                        if (bufferingQuality != null) bufferingReplanMount = mountGeneration
                        adoptFileMarkersAfterReplan(previousFileId, effectiveVersion)
                        Log.i(
                            TAG,
                            "replan_mount restored_source_seconds=${remountPosition.sourcePositionSeconds} " +
                                "player_seconds=${remountPosition.playerPositionSeconds}",
                        )
                        val recoveredState = _uiState.value
                        mobileSubtitleTransactions.resetContent(
                            context = mobileSubtitleContext(recoveredState),
                            committedIdentity = returnedSubtitleIdentity,
                        )
                        mobileSubtitleTransactions.restoreCommittedLocalMount()
                    }
                    is VideoSessionStartV3.Terminal -> {
                        noteChannelTerminal(decision)
                        val failedSessionId = state.sessionId ?: return@launch
                        val replacementArgs = lastLoadArgs?.takeIf {
                            decision.reason == PlaybackSessionManager.REPLACEMENT_REQUIRED_REASON &&
                                decision.retryable && replacementRestarts.take(it.contentId)
                        }
                        if (replacementArgs != null) {
                            // A replayed replan the device may no longer use: the session
                            // stops and a new attempt starts where it was, with no error.
                            sessionLifecycle.stopTerminalSessionIfCurrent(
                                expectedSessionId = failedSessionId,
                                isCurrent = { recoveryGeneration == playbackRecoveryGeneration },
                            )
                            if (recoveryGeneration != playbackRecoveryGeneration) return@launch
                            replayLoad(
                                // The old stream played on while the replan was out.
                                replacementArgs.resumingAt(_uiState.value.position),
                                force = false,
                                preservePaused = _uiState.value.isPaused,
                            )
                            return@launch
                        }
                        val terminalMessage = terminalUserMessageRes(decision)?.let { PlayerMessage.Res(it) }
                            ?: PlayerMessage.Raw(serverTerminalUserMessage(decision.message))
                        val terminalStillCurrent = sessionLifecycle.stopTerminalSessionIfCurrent(
                            expectedSessionId = failedSessionId,
                            isCurrent = {
                                recoveryGeneration == playbackRecoveryGeneration &&
                                    _uiState.value.sessionId == failedSessionId
                            },
                        )
                        if (!terminalStillCurrent) {
                            return@launch
                        }
                        retainedOwnedSessionId = null
                        if (returnToUpNext(terminalMessage)) return@launch
                        endPlaybackWithError(terminalMessage, retryable = decision.retryable)
                        currentRoomContext?.let { room -> publishRoomRefusal(room, fileId, decision.reason) }
                    }
                    VideoSessionStartV3.ServerUpgradeRequired -> {
                        val message = PlayerMessage.Res(CommonR.string.player_error_recoveryUnsupported)
                        if (returnToUpNext(message)) return@launch
                        _uiState.update {
                            it.copy(
                                error = message,
                                finalError = message,
                                isLoading = false,
                                isBuffering = false,
                                showUpNext = false,
                                isNextUpTransitioning = false,
                            )
                        }
                    }
                }
                is ApiResult.Error -> {
                    val serverEnd = result.playbackServerEnd()
                    if (result.isDirectUnavailable()) {
                        state.sessionId?.let(::stopDirectUnavailable)
                    } else if (serverEnd != null) {
                        leaveServerEndedSession(serverEnd)
                    } else if (
                        classification in PlaybackSessionManager.USER_INVALIDATION_CLASSIFICATIONS ||
                        !renewIfSessionMissing(result)
                    ) {
                        onReplanRequestFailed(
                            classification,
                            notice,
                            result.message,
                            quiet = qualityPair != null || bufferingQuality != null,
                        )
                    }
                }
                is ApiResult.NetworkError ->
                    onReplanRequestFailed(
                        classification,
                        notice,
                        result.exception.message,
                        quiet = qualityPair != null || bufferingQuality != null,
                        unreachable = true,
                    )
            }
        }.endsDirectRecoveryWait().also { job ->
            // Cancellation means a content change / reset already cleared the
            // queue; only a completed flight re-drives a queued user selection.
            job.invokeOnCompletion { cause ->
                // The controller's replan failed, was refused, or was
                // superseded before its plan was published: it will never be
                // adopted, so the controller stops waiting for it.
                if (bufferingQuality != null && !bufferingPlanPublished) {
                    Log.i(TAG, "buffering_quality replan_not_adopted cancelled=${cause != null}")
                    bufferingQualityController.onReplanFailed()
                }
                if (cause == null) redriveQueuedInvalidationReplan()
                refreshRoomObservation()
            }
        }
        return recoveryJob
    }

    private fun redriveQueuedInvalidationReplan() {
        val queued = queuedInvalidationReplan ?: return
        queuedInvalidationReplan = null
        // Current state, not the queuing-time state, so the replan carries the
        // latest committed track/quality selection.
        startProtocolV3Replan(
            queued.classification,
            queued.notice,
            _uiState.value,
            subtitleTrackIndexOverride = queued.subtitleTrackIndexOverride,
        )
    }

    /** See [settingsFollowedQuality]. */
    private fun networkFollowedQuality(): FollowedSession? {
        val state = _uiState.value
        return settingsFollowedQuality(
            sessionId = state.sessionId,
            playsDownload = state.isLocalFilePlayback(),
            inRoom = inRoom,
            pickedQuality = currentMobileQualityPreference(),
            active = playbackSessionManager.activeVideoQualityPair(),
        )
    }

    /**
     * Moves [session] to the quality pair of the network it is now on and
     * returns once the move has finished. It does nothing when playback is
     * no longer [session] as the follower read it, or while another replan
     * or a track or quality change is in flight; the follower tries again
     * from what it finds then. Picks made during the move wait for it.
     */
    private suspend fun replanForNetworkQuality(session: FollowedSession, pair: PlaybackQualityPair) {
        if (networkFollowedQuality() != session) return
        if (recoveryJob?.isActive == true || serverSeekRecoveryInFlight ||
            mobileSubtitleTransactions.hasActiveTransaction
        ) {
            return
        }
        val move = startProtocolV3Replan(
            classification = "quality_changed",
            notice = "Changing quality for this network.",
            state = _uiState.value,
            qualityPair = pair,
        ) ?: return
        // The move is a pick: it replaces a waiting Restore, hides any pill and
        // holds the controller until its plan plays (a quality change) or it fails.
        cancelBufferingRestore()
        val wanted = videoQualityPreference(pair.qualityPreference) ?: PLAYBACK_QUALITY_AUTO
        val pick = bufferingPicks.sent(
            matches = { it.quality == wanted && it.bandwidthCapKbps == pair.bandwidthCapKbps },
            outstanding = { move.isActive },
        )
        picksDuringNetworkMove.holdUntilDone(move)
        move.join()
        if (playbackSessionManager.activeVideoQualityPair() != pair) bufferingPicks.refused(pick)
    }

    /**
     * Recovery found the server no longer has this session, after a restart or
     * a long pause: it is replaced as when the progress report finds that
     * first ([replaceMissingSession]).
     */
    private fun renewIfSessionMissing(result: ApiResult.Error): Boolean {
        val sessionId = _uiState.value.sessionId ?: return false
        if (nextUpTransitionGate.isActive || !sessionLifecycle.isSessionMissing(sessionId, result)) return false
        Log.i(TAG, "recovery found the session missing; renewing it")
        sessionLifecycle.renewMissingSession(sessionId)
        return true
    }

    /**
     * Starts a new session for the one on screen, which the server no longer
     * has, at the viewer's latest seek or where playback is, with the audio
     * they confirmed. Once until something plays, so a title whose sessions
     * keep vanishing ends in the error. Nothing stops the old one
     * ([PlaybackSessionManager.dropLostSession]).
     */
    private fun replaceMissingSession(renewal: MissingSessionRenewal) {
        val state = _uiState.value
        val params = renewal.startParams
        if (nextUpTransitionGate.isActive || state.error == DAMAGED_VIDEO ||
            state.sessionId != renewal.staleSessionId || state.contentId != params.contentId
        ) {
            return
        }
        // The party's next title is on its way: the outgoing one is not renewed.
        val room = currentRoomContext
        if (room != null && (room.contentId != params.contentId || room.fileId != params.fileId)) return
        if (!missingSessionRenewals.take(params.contentId)) {
            Log.w(TAG, "the new session is missing too, before it played")
            endPlaybackWithError(PLAYBACK_FAILED_MESSAGE)
            // Only this app's own state is left to clear.
            sessionLifecycle.stopAsync(expectedSessionId = renewal.staleSessionId)
            return
        }
        val position = activeSeekTargetSec ?: state.position
        // Audio switched on the player itself never reached the session's own parameters.
        val confirmedAudio = selectedServerAudioTrackIndex(state.selectedAudioIndex, state.audioTracks)
            ?.takeIf { state.mediaFileId == params.fileId }
        loadContent(
            contentId = params.contentId,
            preferredFileId = params.fileId,
            preferredQuality = params.qualityPreference,
            initialAudioTrackIndex = confirmedAudio ?: params.audioTrackIndex,
            initialSubtitleTrackIndex = params.subtitleTrackIndex
                ?.let { state.catalogSubtitleTracks.catalogSubtitlePosition(it) },
            resumePositionOverride = position,
            suppressResumeRewind = true,
            // The server has just answered; the reachability check may still call it away after an outage.
            force = true,
            preserveRouteIntent = true,
            recoveryStartParams = params,
            room = roomRestartContext(position),
            preservePaused = state.isPaused,
        )
    }

    /** Shows [message] in place of the playback on screen, whose session is already over. */
    private fun endPlaybackWithError(message: PlayerMessage, retryable: Boolean = true) {
        retainedOwnedSessionId = null
        nextUpTransitionGate.cancel()
        _uiState.update {
            it.copy(
                error = message,
                finalError = message.takeUnless { retryable },
                showUpNext = false,
                isNextUpTransitioning = false,
                isLoading = false,
                isBuffering = false,
                isPlaying = false,
                isPaused = true,
                sessionId = null,
                playMethod = null,
                playbackPlan = null,
                delivery = null,
                streamUrl = null,
            )
        }
    }

    /**
     * A replan HTTP failure is only fatal when the replan was recovering a
     * broken route. For a user track/quality/route change the old route is
     * still mounted and healthy, so a benign 409 or a network blip must not
     * tear playback down with a fatal error banner.
     */
    private fun onReplanRequestFailed(
        classification: String,
        notice: String,
        detail: String?,
        /** The viewer made no change (a network move), so nothing is shown. */
        quiet: Boolean = false,
        /** The request got no response. */
        unreachable: Boolean = false,
    ) {
        if (classification in PlaybackSessionManager.USER_INVALIDATION_CLASSIFICATIONS) {
            Log.w(TAG, "Invalidation replan failed ($classification): $detail")
            if (!quiet) showVersionSwitchMessage(PlayerMessage.Res(CommonR.string.player_notice_changeFailed))
            _uiState.update { it.copy(isLoading = false, isBuffering = false) }
        } else {
            Log.w(TAG, "Recovery replan failed ($classification): $notice ($detail)")
            val message = if (unreachable) SERVER_UNREACHABLE_MESSAGE else PLAYBACK_FAILED_MESSAGE
            if (returnToUpNext(message)) return
            _uiState.update {
                it.copy(
                    error = message,
                    isLoading = false,
                    isBuffering = false,
                    showUpNext = false,
                    isNextUpTransitioning = false,
                )
            }
        }
    }

    private fun String?.toAudioMimeType(): String? = when (this?.trim()?.lowercase()) {
        "aac" -> androidx.media3.common.MimeTypes.AUDIO_AAC
        "ac3", "ac-3" -> androidx.media3.common.MimeTypes.AUDIO_AC3
        "eac3", "e-ac-3", "eac3_joc" -> androidx.media3.common.MimeTypes.AUDIO_E_AC3
        "truehd", "mlp" -> androidx.media3.common.MimeTypes.AUDIO_TRUEHD
        "dts" -> androidx.media3.common.MimeTypes.AUDIO_DTS
        "dts_hd", "dts-hd", "dtshd" -> androidx.media3.common.MimeTypes.AUDIO_DTS_HD
        "ac4", "ac-4" -> androidx.media3.common.MimeTypes.AUDIO_AC4
        "flac" -> androidx.media3.common.MimeTypes.AUDIO_FLAC
        "opus" -> androidx.media3.common.MimeTypes.AUDIO_OPUS
        else -> this?.takeIf { it.startsWith("audio/") }
    }
    /**
     * Legacy implementation retained temporarily until Release B source removal.
     * Updating the plan's engine + startPosition re-runs the screen's mount
     * Returns false when the action isn't an engine switch so the caller
     * proceeds to the server ladder.
    */

    private fun resetPlaybackRecoveryState() {
        damageRecovery.cancelPending()
        // Invalidate callbacks before cancelling jobs. Some HTTP stacks can
        // still return a response while cancellation propagates; generation
        // checks prevent that response from adopting into the new content.
        playbackRecoveryGeneration++
        cancelRecoveryJob()
        queuedInvalidationReplan = null
        picksDuringNetworkMove.clear()
        seekRecoveryJob?.cancel()
        seekRecoveryJob = null
        serverSeekRecoveryInFlight = false
        queuedServerSeek = null
        awaitingMediaMountGeneration = null
        positionReportsBlockedForPendingLoad = true
        onSubtitleMediaMountChanging()
        seekRecoveryRollbackInvalidated = false
        clearBufferedSeekCommands()
        pendingNativeSeekAfterMount = null
        cancelPendingQuickSkip()
        seekPresentationGuard.cancel()
        activeSeekTargetSec = null
        activeSeekId = null
        sameRouteSeekRecoveryAttempted = false
        hasRenderedFirstFrame = false
        transientNetworkRetries = 0
        reopenedAfterOutage = false
        playbackEnd.reset()
    }

    private fun cancelRecoveryJob() {
        recoveryJob?.cancel()
        recoveryJob = null
        outageRecoveryJob?.cancel()
        outageRecoveryJob = null
    }

    private fun clearBufferedSeekCommands() {
        while (seekRequestChannel.tryReceive().isSuccess) Unit
        while (immediateSeekChannel.tryReceive().isSuccess) Unit
    }

    private fun expectNextMediaMount(): Long {
        damageRecovery.cancelPending()
        mediaMountSequence = if (mediaMountSequence == Long.MAX_VALUE) 1L else mediaMountSequence + 1L
        awaitingMediaMountGeneration = mediaMountSequence
        positionReportsBlockedForPendingLoad = false
        // Intro skips and subtitle replans can remount the successor before its
        // first frame. Complete Next Up only from the replacement mount.
        nextUpTransitionGate.expectMount(_uiState.value.contentId, mediaMountSequence)
        return mediaMountSequence
    }

    /** Called synchronously after PlayerScreen has applied this mount to Media3. */
    fun shouldApplyMediaMount(generation: Long): Boolean =
        awaitingMediaMountGeneration == generation

    fun claimSubtitleRefresh(nonce: Int): Boolean =
        _uiState.value.error != DAMAGED_VIDEO && subtitleRefreshGate.claim(nonce)

    fun onMediaMountApplied(generation: Long) {
        if (awaitingMediaMountGeneration == generation) {
            awaitingMediaMountGeneration = null
            subtitleRefreshGate.reset()
            positionReportsBlockedForPendingLoad = false
            if (inRoom) resetRoomEngineToMount()
            adoptBufferingQualityPlan(generation)
            pendingNativeSeekAfterMount?.let { (targetSeconds, immediate) ->
                pendingNativeSeekAfterMount = null
                // The load may have resolved to an online V3 plan after the
                // command was queued. Decide again against the newly mounted
                // timeline so source time is mapped or re-anchored correctly.
                executeSeekTarget(targetSeconds, immediate)
            }
        }
    }

    /** Called by the player when the current position changes. */
    fun onPositionChanged(
        positionMs: Long,
        durationMs: Long,
        bufferedPositionMs: Long = 0L,
        renderedFrames: Int? = null,
        atEnd: Boolean = false,
        /** The position jumped here: also true for a skip from Picture in Picture or a notification. */
        fromSeek: Boolean = false,
    ) {
        if (positionMs < 0) return
        // A recovery state update precedes the actual Media3 remount. Ignore
        // callbacks from the old media item during that gap so they cannot
        // overwrite the requested source position or settle the new seek.
        if (positionReportsBlockedForPendingLoad || awaitingMediaMountGeneration != null) return

        val currentState = _uiState.value
        // The error screen keeps the place it failed at. The failed stream still
        // reports, and once its plan is gone those are seconds into the stream.
        if (currentState.error != null) return
        val timeline = currentState.playbackPlan?.timeline
        // Clamp reports against the server-declared runtime, never against
        // state.duration: while a server transcode/remux is still running the
        // engine reports the short in-progress window (a few seconds of HLS
        // playlist), and using a value the engine itself wrote as the ceiling
        // turns that first short sample into a permanent downward ratchet
        // (few-second seek bar, forward seeks snapping back).
        val serverDuration = currentState.serverDuration.takeIf { it > 0.0 }
        val rawPositionSec = positionMs / 1000.0
        val rawDurationSec = durationMs / 1000.0
        val rawBufferedSec = bufferedPositionMs / 1000.0
        val mappedPositionSec = currentState.titlePosition(rawPositionSec)
        val mappedDurationSec = if (currentState.playbackPlan != null) {
            // V3 forbids substituting a stream-local engine duration when the
            // plan omitted source.duration_seconds.
            serverDuration ?: 0.0
        } else if (durationMs > 0) {
            timeline?.sourcePositionForPlayer(rawDurationSec) ?: rawDurationSec
        } else {
            0.0
        }
        val mappedBufferedSec = currentState.titlePosition(rawBufferedSec)
        val nowMs = SystemClock.elapsedRealtime()
        // Until a burst of skips is over, a report can be from before its first tap or from between two.
        val positionDecision = if (quickSkipAccumulator.pending != null) {
            null
        } else {
            seekPresentationGuard.onPositionReport(
                positionMs = (mappedPositionSec * 1_000.0).toLong().coerceAtLeast(0L),
                nowElapsedRealtimeMs = nowMs,
            )
        }
        if (positionDecision == null || positionDecision is SeekPositionDecision.Suppress) {
            _uiState.update { state ->
                state.copy(
                    duration = maxOf(state.duration, mappedDurationSec),
                    bufferedPosition = mappedBufferedSec,
                )
            }
            return
        }
        val positionSec = (positionDecision as SeekPositionDecision.Publish).positionMs / 1000.0
        val skippingDamage = damageRecovery.pending(currentState.mediaMountGeneration)
        if (skippingDamage) {
            // A requested start is not a resume point until video actually advances.
            if ((!currentState.isPlaying && !atEnd) ||
                !damageRecovery.resumed(currentState.mediaMountGeneration, rawPositionSec, renderedFrames)
            ) return
            if (!atEnd) {
                showVersionSwitchMessage(PlayerMessage.Res(CommonR.string.player_notice_skippedDamage))
            }
        }
        val durationSec = mappedDurationSec
        val bufferedSec = mappedBufferedSec
        val seekWasActive = skippingDamage || activeSeekTargetSec != null
        activeSeekTargetSec?.let { target ->
            val landed = kotlin.math.abs(positionSec - target) <= 2.0
            if (!serverSeekRecoveryInFlight &&
                (landed || nowMs - activeSeekStartedAtMs >= SEEK_SETTLE_DEADLINE_MS)
            ) {
                Log.i(TAG, "seek_settled seek_id=$activeSeekId target_source_seconds=$target actual_source_seconds=$positionSec")
                DiagnosticsPlaybackLogger.seek(
                    if (landed) DiagnosticsSeekEvent.Settled else DiagnosticsSeekEvent.SettleDeadlineReached,
                )
                activeSeekTargetSec = null
                activeSeekId = null
                sameRouteSeekRecoveryAttempted = false
            }
        }
        val previousPosition = _uiState.value.position

        // Playback is progressing — restore the transient-network retry budget so
        // a later, unrelated blip gets a fresh retry instead of demoting at once.
        if (positionSec > 0 && transientNetworkRetries > 0) {
            transientNetworkRetries = 0
        }

        _uiState.update { state ->
            state.copy(
                position = positionSec,
                // Offline playback may learn a runtime from Media3. V3's value
                // above is always the server-declared duration or unknown (0).
                duration = maxOf(state.duration, durationSec),
                bufferedPosition = bufferedSec,
            )
        }

        // Surface Up Next when playback crosses the chosen point before the end
        // of the file. Only the crossing counts, so resuming or seeking past it
        // doesn't open the card; the stream ending still does.
        if (
            !seekWasActive &&
            NextUpPrompt.crossesPromptPoint(
                previousPosition, positionSec, _uiState.value.duration, nextUpPromptSeconds.value,
            )
        ) {
            onApproachingEnd()
        }

        // Playing into the closing credits finishes the episode for the series
        // page, though Up Next waits for its own point. Once Play Now has
        // started the handoff, the outgoing episode no longer decides.
        if (!fromSeek && !seekWasActive && !nextUpTransitionGate.isActive) {
            _uiState.value.markerTimeline.finalCreditsStart()?.let { creditsStart ->
                if (previousPosition < creditsStart && positionSec >= creditsStart) reachedCreditsOrEnd = true
            }
        }

        // Forward to the lifecycle so its 10s reporter has a fresh sample.
        // Recovery (404/outage) is fully owned by the lifecycle.
        sessionLifecycle.reportPosition(
            positionSec = positionSec,
            durationSec = _uiState.value.duration,
            isPaused = _uiState.value.isPaused,
            expectedSessionId = _uiState.value.sessionId,
        )

        // Downloaded playback has no session, so the lifecycle's reporter does
        // nothing for it: queue its position for the server instead. Throttled by
        // content-time delta so it fires ~every 10s of playback, not per tick.
        maybeRecordPosition(positionSec, _uiState.value.duration)
        refreshRoomObservation()
    }

    /** The title's time at the mounted player's [playerSeconds], never past the length the server gave. */
    private fun PlayerUiState.titlePosition(playerSeconds: Double): Double {
        val position = playbackPlan?.timeline?.sourcePositionForPlayer(playerSeconds) ?: playerSeconds
        return if (serverDuration > 0.0) position.coerceAtMost(serverDuration) else position
    }

    private var lastRecordedKey: String? = null
    private var lastRecordedPositionSec: Double = -1.0

    private fun submitDownloadRunPosition() {
        val runStartedAtMs = localPlaybackRunStartedAtMs ?: return
        val scope = finalPositionScope ?: return
        val state = _uiState.value
        val contentId = state.contentId.takeIf { it.isNotBlank() } ?: return
        val fileId = currentFileId() ?: return
        finalPlaybackPositionWriter.submit(
            FinalPlaybackPosition(
                scope = scope,
                contentId = contentId,
                fileId = fileId,
                positionSeconds = state.position,
                durationSeconds = state.duration.takeIf { it > 0.0 },
                runStartedAtMs = runStartedAtMs,
                reachedEndCredits = reachedEndCredits(state.position),
            ),
        )
    }

    /** Whether a downloaded run's [positionSec] is in its end credits. */
    private fun reachedEndCredits(positionSec: Double): Boolean =
        localEndCreditsStartSeconds?.let { positionSec >= it } == true

    private fun currentFileId(): Int? =
        _uiState.value.versions.getOrNull(_uiState.value.selectedVersionIndex)?.fileId

    /** [force] bypasses the time-throttle (used on pause/stop to capture the exact spot). */
    private fun maybeRecordPosition(positionSec: Double, durationSec: Double, force: Boolean = false) {
        // Streaming never writes one: its session reports progress to the server.
        val runStartedAtMs = localPlaybackRunStartedAtMs ?: return
        val scope = finalPositionScope ?: return
        if (positionSec < 0.0) return
        val contentId = _uiState.value.contentId.takeIf { it.isNotBlank() } ?: return
        val fileId = currentFileId() ?: return
        val key = "$contentId|$fileId"
        // Always record the first sample for a new item/version; otherwise throttle
        // by content-time delta so the per-item first write is never suppressed by
        // the previous item's position.
        if (!force && key == lastRecordedKey && lastRecordedPositionSec >= 0.0 &&
            kotlin.math.abs(positionSec - lastRecordedPositionSec) < POSITION_RECORD_INTERVAL_SEC
        ) {
            return
        }
        lastRecordedKey = key
        lastRecordedPositionSec = positionSec
        val eventTimeMs = System.currentTimeMillis()
        val reachedEndCredits = reachedEndCredits(positionSec)
        viewModelScope.launch {
            userItemStatePort.recordPosition(
                scope, contentId, fileId, positionSec, durationSec.takeIf { it > 0.0 },
                eventTimeMs = eventTimeMs,
                runStartedAtMs = runStartedAtMs,
                reachedEndCredits = reachedEndCredits,
            )
        }
    }

    /**
     * Called when the player's actual playing state changes.
     *
     * `isPlaying` reflects the player — it drops during buffering or stalls even when the
     * user intends to play. `isPaused` is the user's intent and must not be overwritten here,
     * otherwise a buffering glitch flips the pause icon and defeats scheduleControlsHide.
     */
    fun onPlayingChanged(isPlaying: Boolean) {
        if (isPlaying) {
            reopenedAfterOutage = false
            // Audio alone, or behind a locked screen, plays without drawing a frame.
            missingSessionRenewals.played()
        }
        if (inRoom) roomEngineIsPlaying = isPlaying
        _uiState.update { it.copy(isPlaying = isPlaying) }
        if (isPlaying && !_uiState.value.isPaused && _uiState.value.showControls) {
            scheduleControlsHide()
        }
        if (!isPlaying) {
            maybeRecordPosition(_uiState.value.position, _uiState.value.duration, force = true)
        }
    }

    /**
     * A mount with audio and no video started playing. It renders no frame, so
     * playing ends its first load instead; a callback from an earlier mount is
     * ignored, as for [onFirstVideoFrameRendered].
     */
    fun onAudioOnlyPlaybackStarted(mediaMountGeneration: Long) {
        if (mediaMountGeneration != _uiState.value.mediaMountGeneration) return
        _uiState.update { it.copy(startedContentId = it.contentId) }
        if (pendingOnDeckLoad) {
            pendingOnDeckLoad = false
            loadOnDeckItems()
        }
    }

    fun onFirstVideoFrameRendered(mediaMountGeneration: Long?, renderedFrames: Int? = null) {
        if (mediaMountGeneration != _uiState.value.mediaMountGeneration) return
        damageRecovery.onFrame(_uiState.value.mediaMountGeneration, renderedFrames)
        hasRenderedFirstFrame = true
        replacementRestarts.played()
        missingSessionRenewals.played()
        _uiState.update { it.copy(startedContentId = it.contentId) }
        playbackSessionManager.reportFirstVideoFrame(_uiState.value.stats)
        if (nextUpTransitionGate.completeOnFirstFrame(mediaMountGeneration)) {
            _uiState.update {
                it.copy(
                    nextEpisode = null,
                    showUpNext = false,
                    isNextUpTransitioning = false,
                    upNextVideoEnded = false,
                    upNextOverCredits = false,
                    upNextCountdownSeconds = null,
                )
            }
            pendingOnDeckLoad = false
            resolveNextEpisode()
            loadOnDeckItems()
        } else if (pendingOnDeckLoad) {
            pendingOnDeckLoad = false
            loadOnDeckItems()
        }
    }

    fun onRuntimeCorrection(event: String, correctionId: String, stage: String, details: Map<String, String> = emptyMap()) {
        playbackSessionManager.reportActiveVideoEvent(
            event = event,
            diagnostics = details + mapOf("correction_id" to correctionId, "correction_stage" to stage),
        )
    }

    /** Called when buffering state changes. */
    fun onBufferingChanged(isBuffering: Boolean) {
        // Media3 reports a player error before it goes idle, so the idle state
        // would hide what [waitOutOutage] just showed: the viewer still waits.
        _uiState.update { it.copy(isBuffering = isBuffering || outageRecoveryJob?.isActive == true) }
    }

    /** Toggle play/pause — tracks user intent; PlayerScreen mirrors this to playWhenReady. */
    fun onPlayPause() {
        if (_uiState.value.finishedBehindUpNext) return playUpNextNow()
        autoPlayGuard.recordUserAction() // deliberate interaction resets the pass-out streak
        // A deliberate pause while the Up Next countdown is running opts out of
        // auto-advance: stop the countdown but keep the card so Play Now /
        // dismiss remain available (the card is non-modal, so transport input
        // reaches the player underneath it).
        if (!_uiState.value.isPaused) cancelUpNextCountdown()
        playIntentRevision++
        _uiState.update { it.copy(isPaused = !it.isPaused) }
        // Re-arm the auto-hide timer so controls don't linger after resuming playback.
        if (_uiState.value.showControls) {
            scheduleControlsHide()
        }
    }

    /**
     * Playback was paused or resumed outside this screen: the notification, a
     * headset, picture-in-picture, lost audio focus, unplugged headphones.
     * [byViewer] is a deliberate press, which counts as one here too. Over an
     * item that is over for good, Play is Up Next's own button.
     */
    fun onOutsidePlayPause(paused: Boolean, byViewer: Boolean) {
        if (_uiState.value.finishedBehindUpNext) {
            if (!paused && byViewer) playUpNextNow()
            return
        }
        if (_uiState.value.isPaused == paused) return
        if (byViewer) {
            autoPlayGuard.recordUserAction()
            if (paused) cancelUpNextCountdown()
        }
        playIntentRevision++
        _uiState.update { it.copy(isPaused = paused) }
        if (!paused && _uiState.value.showControls) scheduleControlsHide()
    }

    /** Seek to a specific position (in seconds). */
    /**
     * Settings-sheet "Chapters" row picked a chapter. Returns the seek target
     * in seconds; the overlay drives the MediaController seek via [onSeek].
     */
    fun onSeekToChapter(chapterIndex: Int): Double? =
        _uiState.value.chapters.getOrNull(chapterIndex)?.startSeconds

    fun onSeek(position: Double) {
        if (staysAtLive) return
        autoPlayGuard.recordUserAction() // deliberate interaction resets the pass-out streak
        pendingApproachingEndVideoEnded = null
        // A deliberate scrub while the Up Next card is showing is the user
        // taking back control (e.g. rewinding to rewatch) — dismiss the card
        // and its countdown, same once-per-episode semantics as an explicit
        // dismiss. Room-driven corrective seeks go through seekImmediate and
        // are unaffected.
        if (_uiState.value.showUpNext) dismissUpNext()
        cancelPendingQuickSkip()
        beginAndExecuteSeek(position)
    }

    /** Automatic intro/recap skip seeks without resetting the pass-out streak. */
    private fun seekWithoutViewerAction(position: Double) {
        pendingApproachingEndVideoEnded = null
        cancelPendingQuickSkip()
        beginAndExecuteSeek(position)
    }

    /**
     * Sends the first skip to the player at once, and rapid taps after it as one
     * seek 200 ms after the last. Every tap is previewed and builds on the one
     * before. For a remux or transcode the server would start again at every
     * target, so those wait for the last tap.
     */
    fun onSkipBy(deltaSeconds: Double) {
        if (staysAtLive) return
        damageRecovery.cancelPending()
        autoPlayGuard.recordUserAction()
        pendingApproachingEndVideoEnded = null
        if (_uiState.value.showUpNext) dismissUpNext()
        val state = _uiState.value
        val nowMs = SystemClock.elapsedRealtime()
        val startsBurst = quickSkipAccumulator.pending == null
        if (startsBurst) {
            quickSkipOriginMs = (state.position * 1_000.0).toLong().coerceAtLeast(0L)
            activeSeekId = ++seekSequence
            sameRouteSeekRecoveryAttempted = false
        }
        val pending = quickSkipAccumulator.addSkip(
            deltaMs = (deltaSeconds * 1_000.0).toLong(),
            enginePositionMs = (state.position * 1_000.0).toLong().coerceAtLeast(0L),
            bounds = SeekBoundsMs(
                // A channel's skips stop at the channel's position.
                endPositionMs = listOfNotNull(state.duration.takeIf { it > 0.0 }, channelLiveSeconds())
                    .minOrNull()
                    ?.let { (it * 1_000.0).toLong() },
            ),
            nowElapsedRealtimeMs = nowMs,
        )
        val targetSec = pending.targetPositionMs / 1_000.0
        armSeekPresentation(
            originSourceMs = pending.committedPositionMs ?: quickSkipOriginMs,
            targetSourceMs = pending.targetPositionMs,
            nowMs = nowMs,
        )
        _uiState.update { it.copy(position = targetSec) }
        if (startsBurst && canSeekAtOnce(targetSec)) {
            quickSkipAccumulator.commitNow()?.let { commit -> executeSeekTarget(commit.targetPositionMs / 1_000.0) }
        }
        quickSkipCommitJob?.cancel()
        quickSkipCommitJob = viewModelScope.launch {
            delay((pending.commitAtElapsedRealtimeMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            quickSkipAccumulator.commitIfDue(
                expectedGeneration = pending.generation,
                nowElapsedRealtimeMs = SystemClock.elapsedRealtime(),
            )?.let { commit ->
                executeSeekTarget(commit.targetPositionMs / 1_000.0)
            }
        }
    }

    /** Whether the player has the original file, and [executeSeekTarget] would seek in it right away. */
    private fun canSeekAtOnce(targetSourceSec: Double): Boolean {
        if (serverSeekRecoveryInFlight || recoveryJob?.isActive == true ||
            positionReportsBlockedForPendingLoad || awaitingMediaMountGeneration != null
        ) {
            return false
        }
        val plan = _uiState.value.playbackPlan ?: return true
        return plan.delivery == PlaybackDelivery.ORIGINAL_HTTP &&
            plan.timeline.decideSeek(targetSourceSec) is PlaybackSeekDecision.NativeSeek
    }

    /**
     * Immediate, deadband-free seek for remote and Watch Party seeks
     * ([applyRoomSeek]). Updates `uiState.position` like [onSeek] AND emits on
     * [immediateSeeks] so PlayerScreen drives the MediaController
     * unconditionally, without counting as the viewer's own interaction.
     */
    fun seekImmediate(position: Double) {
        if (!staysAtLive) moveImmediately(position)
    }

    /** Rooms play this channel together, and none of them rewinds or skips. */
    private val staysAtLive: Boolean get() = currentChannel?.maySeek?.invoke() == false

    private fun moveImmediately(position: Double) {
        cancelPendingQuickSkip()
        beginAndExecuteSeek(position, immediate = true)
    }

    private fun cancelPendingQuickSkip() {
        quickSkipCommitJob?.cancel()
        quickSkipCommitJob = null
        quickSkipAccumulator.cancel()
    }

    private fun beginAndExecuteSeek(
        position: Double,
        immediate: Boolean = false,
        mountedSeekableSourceRange: ClosedRange<Double>? = null,
    ) {
        damageRecovery.cancelPending()
        val state = _uiState.value
        val target = position
            .takeIf { it.isFinite() }
            ?.coerceAtLeast(0.0)
            ?.let { value -> if (state.duration > 0.0) value.coerceAtMost(state.duration) else value }
            // Every seek comes through here or through a quick skip: scrub,
            // remote and session-control seeks, a chapter jump, Go to live.
            ?.let(::clampToChannel)
            ?: return
        val nowMs = SystemClock.elapsedRealtime()
        activeSeekId = ++seekSequence
        sameRouteSeekRecoveryAttempted = false
        armSeekPresentation(
            originSourceMs = (state.position * 1_000.0).toLong().coerceAtLeast(0L),
            targetSourceMs = (target * 1_000.0).toLong().coerceAtLeast(0L),
            nowMs = nowMs,
        )
        _uiState.update { it.copy(position = target) }
        executeSeekTarget(target, immediate, mountedSeekableSourceRange)
    }

    private fun armSeekPresentation(originSourceMs: Long, targetSourceMs: Long, nowMs: Long) {
        seekPresentationGuard.begin(
            originPositionMs = originSourceMs,
            targetPositionMs = targetSourceMs,
            nowElapsedRealtimeMs = nowMs,
        )
        activeSeekTargetSec = targetSourceMs / 1_000.0
        activeSeekStartedAtMs = nowMs
        if (activeSeekId == null) activeSeekId = ++seekSequence
    }

    private fun executeSeekTarget(
        requestedSourceSec: Double,
        immediate: Boolean = false,
        mountedSeekableSourceRange: ClosedRange<Double>? = null,
    ) {
        // The channel moved on while a quick skip waited to commit: clamp again.
        val targetSourceSec = clampToChannel(requestedSourceSec)
        // A room moves its members itself once a new stream is mounted.
        if (!inRoom) mobileSubtitleTransactions.moveTo(targetSourceSec)
        val state = _uiState.value
        val mountPending = positionReportsBlockedForPendingLoad || awaitingMediaMountGeneration != null
        if (mountPending && (state.sessionId == null || state.playbackPlan == null)) {
            // Local/offline playback has no V3 attempt to re-anchor. Retain the
            // newest absolute target until the matching Media3 mount is applied.
            pendingNativeSeekAfterMount = targetSourceSec to immediate
            Log.i(
                TAG,
                "seek_commit seek_id=$activeSeekId action=queue_native_after_mount " +
                    "target_source_seconds=$targetSourceSec",
            )
            DiagnosticsPlaybackLogger.seek(DiagnosticsSeekEvent.QueuedUntilMount)
            return
        }
        // The mounted player still represents the old server origin until the
        // active re-anchor returns. Even if that old timeline calls this seek
        // "native", executing it there would race the replacement mount. Queue
        // the latest source target as another server re-anchor instead.
        if (
            serverSeekRecoveryInFlight ||
            recoveryJob?.isActive == true ||
            positionReportsBlockedForPendingLoad ||
            awaitingMediaMountGeneration != null
        ) {
            Log.i(
                TAG,
                "seek_commit seek_id=$activeSeekId action=queue_server_reanchor " +
                    "target_source_seconds=$targetSourceSec reason=reanchor_in_flight",
            )
            DiagnosticsPlaybackLogger.seek(DiagnosticsSeekEvent.QueuedBehindRecovery)
            startSeekReanchor(targetSourceSec, "reanchor_in_flight")
            return
        }
        val timeline = state.playbackPlan?.timeline
        val decision = timeline?.decideSeek(targetSourceSec, mountedSeekableSourceRange)
        when (decision) {
            is PlaybackSeekDecision.ServerReanchor -> {
                Log.i(
                    TAG,
                    "seek_commit seek_id=$activeSeekId action=server_reanchor " +
                        "target_source_seconds=$targetSourceSec reason=${decision.reason}",
                )
                DiagnosticsPlaybackLogger.seek(
                    DiagnosticsSeekEvent.CommittedServerReanchor,
                    reason = decision.reason.name,
                )
                startSeekReanchor(targetSourceSec, "${decision.reason}")
            }
            is PlaybackSeekDecision.NativeSeek -> {
                Log.i(
                    TAG,
                    "seek_commit seek_id=$activeSeekId action=native " +
                        "target_source_seconds=$targetSourceSec " +
                        "target_player_seconds=${decision.targetPlayerPositionSeconds}",
                )
                DiagnosticsPlaybackLogger.seek(DiagnosticsSeekEvent.CommittedNative)
                if (immediate) {
                    immediateSeekChannel.trySend(decision.targetPlayerPositionSeconds)
                } else {
                    seekRequestChannel.trySend(decision.targetPlayerPositionSeconds)
                }
            }
            null -> {
                // Offline/local playback has no V3 plan; source and player
                // coordinates are the same.
                DiagnosticsPlaybackLogger.seek(DiagnosticsSeekEvent.CommittedWithoutPlan)
                if (immediate) immediateSeekChannel.trySend(targetSourceSec)
                else seekRequestChannel.trySend(targetSourceSec)
            }
        }
    }

    private fun startSeekReanchor(
        targetSourceSec: Double,
        reason: String,
        rollbackAllowed: Boolean = true,
        diagnostics: Map<String, String> = emptyMap(),
    ) {
        val seekId = activeSeekId ?: return
        enqueueServerSeekRecovery(
            ServerSeekRecoveryRequest(
                seekId = seekId,
                targetSourceSec = targetSourceSec,
                mode = ServerSeekRecoveryMode.REANCHOR,
                reason = reason,
                rollbackAllowed = rollbackAllowed,
                diagnostics = diagnostics,
            ),
        )
    }

    private fun startSeekFailureRecovery(
        targetSourceSec: Double,
        classification: String,
        notice: String,
        diagnostics: Map<String, String> = emptyMap(),
        failedTrackType: Int? = null,
        allowStuckPlaybackQuarantine: Boolean = false,
    ) {
        val seekId = activeSeekId ?: return
        enqueueServerSeekRecovery(
            ServerSeekRecoveryRequest(
                seekId = seekId,
                targetSourceSec = targetSourceSec,
                mode = ServerSeekRecoveryMode.PINNED_FALLBACK,
                reason = "player_error",
                classification = classification,
                notice = notice,
                diagnostics = diagnostics,
                failedTrackType = failedTrackType,
                allowStuckPlaybackQuarantine = allowStuckPlaybackQuarantine,
            ),
        )
    }

    private fun enqueueServerSeekRecovery(request: ServerSeekRecoveryRequest) {
        val state = _uiState.value
        state.versions.getOrNull(state.selectedVersionIndex)?.fileId ?: return
        // A server-origin replacement supersedes any native command that has
        // not reached Media3 yet; replaying that old command on the new mount
        // would violate latest-target-wins ordering.
        clearBufferedSeekCommands()
        sameRouteSeekRecoveryAttempted = true
        _uiState.update { it.copy(isBuffering = true, error = null) }

        if (serverSeekRecoveryInFlight) {
            // One slot is intentional: seeks are absolute source positions, so
            // only the newest target remains useful. Let the running HTTP
            // request complete so we can keep any route it already opened.
            val queued = queuedServerSeek
            if (request.mode == ServerSeekRecoveryMode.PINNED_FALLBACK &&
                queued != null && queued.seekId >= request.seekId
            ) {
                // An error callback from the old mount can arrive after the
                // user has already queued a newer exact target. It must not
                // replace that deliberate seek with a fallback for stale media.
                return
            }
            queuedServerSeek = request
            Log.i(
                TAG,
                "seek_recovery seek_id=${request.seekId} action=queued_latest " +
                    "target_source_seconds=${request.targetSourceSec}",
            )
            DiagnosticsPlaybackLogger.seek(DiagnosticsSeekEvent.RecoveryQueued)
            return
        }

        serverSeekRecoveryInFlight = true
        seekRecoveryRollbackInvalidated = !request.rollbackAllowed
        queuedServerSeek = null
        val recoveryGeneration = playbackRecoveryGeneration
        seekRecoveryJob = viewModelScope.launch {
            runServerSeekRecovery(request, recoveryGeneration)
        }
    }

    private suspend fun runServerSeekRecovery(
        initialRequest: ServerSeekRecoveryRequest,
        recoveryGeneration: Long,
    ) {
        var request = initialRequest
        try {
            // A generic V3 recovery may already own the manager operation
            // mutex. Let it finish without cancellation, then apply the newest
            // user target after it so the generic recovery cannot remount an
            // older position last.
            recoveryJob?.takeIf { it.isActive }?.join()
            if (recoveryGeneration != playbackRecoveryGeneration) return
            while (recoveryGeneration == playbackRecoveryGeneration) {
                // A newer target may have arrived before this coroutine got its
                // first turn, or while the preceding lifecycle adoption waited.
                queuedServerSeek?.let { latest ->
                    request = latest
                    queuedServerSeek = null
                }
                if (activeSeekId != request.seekId) return

                val before = _uiState.value
                val operationDiagnostics = request.diagnostics + mapOf(
                    "seek_id" to request.seekId.toString(),
                    "seek_reason" to request.reason,
                )
                var pinnedRequest = if (request.mode == ServerSeekRecoveryMode.PINNED_FALLBACK) {
                    PinnedSeekRecoveryRequest(
                        classification = request.classification ?: "seek_failure",
                        notice = request.notice ?: "Playback failed while seeking.",
                        diagnostics = operationDiagnostics,
                        failedTrackType = request.failedTrackType,
                        allowStuckPlaybackQuarantine = request.allowStuckPlaybackQuarantine,
                    )
                } else {
                    null
                }
                var failureMessage: PlayerMessage? = null

                val seekRequest = request
                if (request.mode == ServerSeekRecoveryMode.REANCHOR) {
                    val result = playbackSessionManager.reanchorActiveVideoSession(
                        positionSeconds = request.targetSourceSec,
                        diagnostics = operationDiagnostics,
                        isCurrent = { isCurrentServerSeek(seekRequest, recoveryGeneration) },
                    )
                    if (recoveryGeneration != playbackRecoveryGeneration) return
                    adoptSeekResultIfReady(result, before, request, recoveryGeneration)
                    if (recoveryGeneration != playbackRecoveryGeneration) return
                    val latestAfterReanchor = queuedServerSeek
                    if (latestAfterReanchor != null) {
                        queuedServerSeek = null
                        request = latestAfterReanchor
                        continue
                    }
                    if (activeSeekId != request.seekId) return

                    when (result) {
                        is ApiResult.Success -> when (val decision = result.data) {
                            is VideoSessionStartV3.Ready -> return
                            is VideoSessionStartV3.Terminal -> {
                                noteChannelTerminal(decision)
                                pinnedRequest = PinnedSeekRecoveryRequest(
                                    classification = "seek_reanchor_terminal",
                                    notice = decision.message,
                                    diagnostics = operationDiagnostics + mapOf(
                                        "reanchor_terminal_reason" to decision.reason,
                                    ),
                                )
                            }
                            VideoSessionStartV3.ServerUpgradeRequired -> {
                                failureMessage = SEEK_UNSUPPORTED_MESSAGE
                            }
                        }
                        is ApiResult.Error -> if (result.playbackServerEnd() == PlaybackServerEnd.PAUSED_TIMEOUT) {
                            // The session is over; a fallback replan would get the same answer.
                            leaveServerEndedSession(PlaybackServerEnd.PAUSED_TIMEOUT)
                            return
                        } else if (result.isDirectUnavailable()) {
                            // A Direct-only device: no fallback over the regular path.
                            _uiState.value.sessionId?.let(::stopDirectUnavailable)
                            return
                        } else if (renewIfSessionMissing(result)) {
                            return
                        } else if (result.error == "seek_reanchor_not_supported") {
                            failureMessage = SEEK_UNSUPPORTED_MESSAGE
                        } else {
                            pinnedRequest = PinnedSeekRecoveryRequest(
                                classification = "seek_reanchor_failed",
                                notice = result.message,
                                diagnostics = operationDiagnostics + mapOf("reanchor_error" to result.error),
                            )
                        }
                        is ApiResult.NetworkError -> {
                            pinnedRequest = PinnedSeekRecoveryRequest(
                                classification = "seek_reanchor_network_failure",
                                notice = result.exception.message ?: "Seek re-anchor request failed.",
                                diagnostics = operationDiagnostics,
                            )
                        }
                    }
                }

                if (failureMessage != null) {
                    publishSeekFailure(request, recoveryGeneration, failureMessage)
                    return
                }

                val fallback = pinnedRequest ?: return
                val withdrawn = capabilityDetector.transformQuarantine.noteFailure(
                    classification = fallback.classification,
                    activeTransformations = before.playbackPlan
                        ?.executableMedia3ClientTransformations()
                        .orEmpty(),
                    failedTrackType = fallback.failedTrackType,
                    allowStuckPlaybackQuarantine = fallback.allowStuckPlaybackQuarantine,
                )
                var refreshedCapabilities: org.siloserver.silo.model.playback.ClientCodecCapabilities? = null
                var refreshedContext: org.siloserver.silo.model.playback.ClientPlaybackContext? = null
                if (withdrawn.isNotEmpty()) {
                    val dolbyVision = playerSettingsStore.dolbyVisionPolicySnapshot()
                    if (recoveryGeneration != playbackRecoveryGeneration) return
                    val capabilities = capabilityDetector.detect(dolbyVision = dolbyVision)
                    refreshedCapabilities = capabilities
                    refreshedContext = capabilityDetector.detectPlaybackContext(
                        formFactor = "mobile",
                        appVersion = BuildConfig.VERSION_NAME,
                        dolbyVision = dolbyVision,
                        capabilities = capabilities,
                    )
                }
                val fallbackResult = playbackSessionManager.recoverActiveVideoSessionAfterSeek(
                    positionSeconds = request.targetSourceSec,
                    classification = fallback.classification,
                    message = fallback.notice,
                    diagnostics = fallback.diagnostics,
                    capabilities = refreshedCapabilities,
                    clientPlaybackContext = refreshedContext,
                    isCurrent = { isCurrentServerSeek(seekRequest, recoveryGeneration) },
                )
                if (recoveryGeneration != playbackRecoveryGeneration) return
                adoptSeekResultIfReady(fallbackResult, before, request, recoveryGeneration)
                if (recoveryGeneration != playbackRecoveryGeneration) return
                val latestAfterFallback = queuedServerSeek
                if (latestAfterFallback != null) {
                    queuedServerSeek = null
                    request = latestAfterFallback
                    continue
                }
                if (activeSeekId != request.seekId) return

                when (fallbackResult) {
                    is ApiResult.Success -> when (val decision = fallbackResult.data) {
                        is VideoSessionStartV3.Ready -> return
                        is VideoSessionStartV3.Terminal -> {
                            noteChannelTerminal(decision)
                            publishSeekFailure(
                                request,
                                recoveryGeneration,
                                SEEK_FAILED_MESSAGE.also {
                                    Log.w(TAG, "Seek recovery ended: ${decision.reason}: ${decision.message}")
                                },
                                retryable = decision.retryable,
                            )
                            currentRoomContext?.let { room ->
                                publishRoomRefusal(room, room.fileId, decision.reason)
                            }
                        }
                        VideoSessionStartV3.ServerUpgradeRequired -> publishSeekFailure(
                            request,
                            recoveryGeneration,
                            SEEK_UNSUPPORTED_MESSAGE,
                        )
                    }
                    is ApiResult.Error -> {
                        if (fallbackResult.playbackServerEnd() == PlaybackServerEnd.PAUSED_TIMEOUT) {
                            leaveServerEndedSession(PlaybackServerEnd.PAUSED_TIMEOUT)
                            return
                        }
                        if (fallbackResult.isDirectUnavailable()) {
                            _uiState.value.sessionId?.let(::stopDirectUnavailable)
                            return
                        }
                        if (renewIfSessionMissing(fallbackResult)) return
                        publishSeekFailure(
                            request,
                            recoveryGeneration,
                            if (fallbackResult.error == "seek_reanchor_not_supported") {
                                SEEK_UNSUPPORTED_MESSAGE
                            } else {
                                SEEK_FAILED_MESSAGE.also { Log.w(TAG, "Seek recovery failed: ${fallbackResult.message}") }
                            },
                        )
                    }
                    is ApiResult.NetworkError -> publishSeekFailure(
                        request,
                        recoveryGeneration,
                        SEEK_FAILED_MESSAGE.also {
                            Log.w(TAG, "Seek recovery failed: ${fallbackResult.exception.message}")
                        },
                    )
                }

                return
            }
        } finally {
            if (recoveryGeneration == playbackRecoveryGeneration) {
                serverSeekRecoveryInFlight = false
                seekRecoveryJob = null
                // A user track/quality change queued behind this seek recovery
                // can run now that the in-flight guard is released.
                redriveQueuedInvalidationReplan()
                playbackSessionManager.directRecoveryMayStart()
            }
            refreshRoomObservation()
        }
    }

    private fun publishSeekFailure(
        request: ServerSeekRecoveryRequest,
        recoveryGeneration: Long,
        message: PlayerMessage,
        retryable: Boolean = true,
    ) {
        if (!isCurrentServerSeek(request, recoveryGeneration)) return
        val state = _uiState.value
        val url = state.streamUrl
        val sessionId = state.sessionId
        fun gatewayLost(url: String) = isLoopbackMediaUrl(url) && DirectGatewayRoutes.routeFor(url) == null
        if (sessionId != null && url != null && gatewayLost(url)) {
            // A failed open can itself close the route it was replacing.
            // Take any replacement already on its way, or stop the lost
            // session. Never roll back to a gateway that has gone away.
            awaitingMediaMountGeneration = null
            val replacement = playbackSessionManager.takeRouteChange(sessionId)
            if (replacement is org.siloserver.silo.common.player.VideoRouteReturn.Reopened &&
                !gatewayLost(replacement.plan.stream.url)
            ) {
                applyRouteChange(sessionId, replacement)
            } else if (playbackSessionManager.isDirectOnly) {
                stopDirectUnavailable(sessionId)
            } else {
                endSessionForDirect(sessionId, restart = false, failure = message)
            }
            return
        }
        if (request.mode == ServerSeekRecoveryMode.REANCHOR &&
            request.rollbackAllowed &&
            !seekRecoveryRollbackInvalidated
        ) {
            // Undo only this seek's preview. An earlier Direct result may
            // still be waiting for PlayerScreen to apply its mount. Clearing
            // that generation here would strand Media3 on the retired URLs.
            val rollback = seekPresentationGuard.cancel()?.originPositionMs
                ?.div(1_000.0)
                ?: _uiState.value.position
            activeSeekTargetSec = null
            activeSeekId = null
            sameRouteSeekRecoveryAttempted = false
            seekRecoveryRollbackInvalidated = false
            positionReportsBlockedForPendingLoad = false
            // A change still being made starts where the viewer is again.
            if (!inRoom) mobileSubtitleTransactions.moveTo(rollback)
            Log.w(TAG, "seek_recovery action=rollback message=${message.debugText}")
            DiagnosticsPlaybackLogger.seek(DiagnosticsSeekEvent.RolledBack)
            _uiState.update {
                it.copy(
                    position = rollback,
                    isBuffering = false,
                    error = null,
                )
            }
            // The seek is over, so an end the video reached behind it counts now.
            serverSeekRecoveryInFlight = false
            endedWhileBlocked?.let { onApproachingEnd(videoEnded = true, servicePlayer = it) }
            return
        }
        DiagnosticsPlaybackLogger.seek(DiagnosticsSeekEvent.Failed)
        _uiState.update {
            it.copy(isBuffering = false, error = message, finalError = message.takeUnless { retryable })
        }
    }

    private fun isCurrentServerSeek(
        request: ServerSeekRecoveryRequest,
        recoveryGeneration: Long,
    ): Boolean = recoveryGeneration == playbackRecoveryGeneration &&
        activeSeekId == request.seekId &&
        queuedServerSeek == null

    /** Settle a ready result before dequeuing the next seek, including one queued during adoption. */
    private suspend fun adoptSeekResultIfReady(
        result: ApiResult<VideoSessionStartV3>,
        before: PlayerUiState,
        request: ServerSeekRecoveryRequest,
        recoveryGeneration: Long,
    ) {
        val decision = (result as? ApiResult.Success)?.data as? VideoSessionStartV3.Ready ?: return
        fun ownsSession() = recoveryGeneration == playbackRecoveryGeneration &&
            _uiState.value.sessionId == decision.session.sessionId
        if (!ownsSession()) return
        val fileId = before.versions.getOrNull(before.selectedVersionIndex)?.fileId ?: return
        val expectedFileId = before.playbackPlan?.effectiveMediaFileId ?: fileId
        val actualFileId = decision.plan.effectiveMediaFileId ?: expectedFileId
        if (actualFileId != expectedFileId) {
            publishSeekFailure(
                request,
                recoveryGeneration,
                PlayerMessage.Res(CommonR.string.player_error_seekChangedVersion),
            )
            return
        }
        val plannedPosition = decision.plan.timeline.sourceStartSeconds
            .takeIf { it.isFinite() && it >= 0.0 }
            ?: request.targetSourceSec
        val catalogVersion = before.versions.getOrNull(before.selectedVersionIndex)
        val authoritativeSubtitles = enrichAuthoritativePlaybackSubtitleChoices(
            catalogTracks = catalogVersion?.subtitleTracks.orEmpty(),
            plannedTracks = decision.session.subtitleUrls.orEmpty(),
        )
        val returnedSubtitleIndex = decision.plan.resolvedSelectedSubtitleIndex()
        val returnedSubtitleOrdinal = returnedSubtitleIndex?.let { serverIndex ->
            authoritativeSubtitles.indexOfFirst { it.index == serverIndex }.takeIf { it >= 0 }
        } ?: -1
        val returnedSubtitleIdentity = authoritativeSubtitles
            .getOrNull(returnedSubtitleOrdinal)
            ?.let(::mobileSubtitleIdentity)
            ?.deliveredAs(decision.plan.subtitle.mode)
            ?: SubtitleIdentity.Off
        val returnedAudioIndex = decision.plan.selectedTracks.audio?.index
            ?: decision.session.audioTrackIndex
        // Seek responses reuse the session. A refused result has no separate
        // candidate to stop, and a queued seek still needs this session.
        val mountAt = decision.plan.timeline.adoptMobileSeekMount(
            plannedSourceSeconds = plannedPosition,
            openedDirect = decision.plan.directSource != null,
            ownsSession = ::ownsSession,
            isCurrentSeek = { isCurrentServerSeek(request, recoveryGeneration) },
            latestTarget = { queuedServerSeek?.takeIf { it.seekId == activeSeekId }?.targetSourceSec ?: activeSeekTargetSec },
        ) { sourcePosition, isCurrent ->
            sessionLifecycle.adoptActiveSessionIfCurrent(
                replanOf = retainedOwnedSessionId ?: before.sessionId,
                params = StartParams(
                    contentId = before.contentId,
                    fileId = actualFileId,
                    capabilities = decision.capabilities,
                    audioTrackIndex = returnedAudioIndex,
                    subtitleTrackIndex = returnedSubtitleIndex ?: -1,
                    qualityPreference = currentMobileQualityPreference(),
                    startPosition = sourcePosition,
                    clientPlaybackContext = decision.clientPlaybackContext,
                    writesProgress = writesLibraryState,
                ),
                session = decision.session.copy(subtitleUrls = authoritativeSubtitles),
                isCurrent = { sessionLifecycle.ownsSession(decision.session.sessionId) && isCurrent() },
            )
        } ?: return
        retainedOwnedSessionId = decision.session.sessionId
        if (!ownsSession()) return
        currentCoroutineContext().ensureActive()
        val sourcePosition = mountAt.sourcePositionSeconds
        // A newer seek's preview started on the retired item. Its rollback
        // must land on this mount's position, even before Media3 applies it.
        if (!isCurrentServerSeek(request, recoveryGeneration)) seekPresentationGuard.cancel()
        seekRecoveryRollbackInvalidated = false
        val mountGeneration = expectNextMediaMount()
        _uiState.update { current ->
            current.copy(
                error = null,
                isBuffering = false,
                sessionId = decision.session.sessionId
                    .also { retainedOwnedSessionId = it },
                playMethod = decision.session.playMethod,
                playbackPlan = decision.session.playbackPlan,
                delivery = decision.plan.delivery,
                streamUrl = decision.plan.stream.url,
                requestHeaders = decision.plan.stream.effectiveRequestHeaders,
                authorizedMediaOriginSessionId = decision.plan.authorizedMediaOriginSessionId,
                container = decision.plan.stream.container ?: current.container,
                startPosition = mountAt.playerPositionSeconds,
                mediaMountGeneration = mountGeneration,
                position = sourcePosition,
                bufferedPosition = sourcePosition,
                subtitleTracks = authoritativeSubtitles,
                selectedSubtitleIndex = returnedSubtitleOrdinal,
                committedSubtitleIdentity = returnedSubtitleIdentity,
                selectedAudioIndex = selectedAudioTrackOrdinal(
                    returnedAudioIndex,
                    current.audioTracks,
                ),
            )
        }
        val recoveredState = _uiState.value
        mobileSubtitleTransactions.resetContent(
            context = mobileSubtitleContext(recoveredState),
            committedIdentity = returnedSubtitleIdentity,
        )
        mobileSubtitleTransactions.restoreCommittedLocalMount()
    }

    // ---- Remote-control adapters (PlaybackRealtimeController calls these) ----
    // Thin wrappers over existing transport; no new playback logic.
    // The screen marks Watch Party membership from its route, so the room
    // gates hold before the room's playback context has arrived.
    private var inWatchTogetherRoom = false
    fun setInWatchTogetherRoom(value: Boolean) {
        inWatchTogetherRoom = value
        syncBufferingQualityEnabled()
    }
    /** True in a Watch Party: the room, not this device, decides transport. */
    val remoteTransportSuppressed: Boolean get() = inRoom

    // ---- Watch Party ------------------------------------------------------------
    //
    // The room binding (WatchPartyPlayback / RoomPlaybackBinding) decides
    // attach, reports, readiness, corrections and pacing. This ViewModel only
    // observes the player truthfully and applies what the binding asks,
    // through paths that never count as the viewer's own intent.

    /** A server refusal of the room's file, for the room to decide on a fallback. */
    data class RoomRefusal(
        val context: WatchPartyPlaybackContext,
        val fileId: Int,
        val reason: String,
    )

    /** A local reason playback is held. Nothing is reported to the room while any lasts. */
    enum class RoomSuspensionReason { AudioFocus, TransientAudioFocus, SleepTimer, Background }

    private var currentRoomContext: WatchPartyPlaybackContext? = null

    // ---- Live TV channel playback ---------------------------------------------
    // Set by the first load of a channel's player and kept for its life: each
    // program of a channel gets its own player and view model.
    private var currentChannel: org.siloserver.silo.common.player.video.ChannelPlaybackContext? = null

    /** This player plays a Live TV channel: no library affordance applies and nothing is written. */
    val isChannelPlayback: Boolean get() = currentChannel != null

    private val _channelEnded = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )

    /** The channel's file played to its end; the channel decides what follows. */
    val channelEnded: kotlinx.coroutines.flow.SharedFlow<Unit> = _channelEnded.asSharedFlow()

    private val _channelBroke = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )

    /**
     * The channel's stream ended short of its file. The channel treats it as
     * a play that failed and starts again from where the channel is by then.
     */
    val channelBroke: kotlinx.coroutines.flow.SharedFlow<Unit> = _channelBroke

    /** False on a channel: nothing this player does may change the library ([playbackWritesLibraryState]). */
    private val writesLibraryState: Boolean
        get() = org.siloserver.silo.common.player.video.playbackWritesLibraryState(currentChannel)

    /**
     * Whether the start that just failed may work if tried again in a moment
     * (a server error, an unreachable server). False for a refusal, which
     * fails the same way until the schedule moves on.
     */
    @Volatile
    var channelFailureTransient: Boolean = true
        private set

    /** The start that just failed was refused because every stream is taken. */
    @Volatile
    var channelHasNoStream: Boolean = false
        private set

    /** A replan the server refused: whether the channel may try the same start again. */
    private fun noteChannelTerminal(terminal: VideoSessionStartV3.Terminal) {
        channelFailureTransient = org.siloserver.silo.common.player.video.channelStartFailureIsTransient(
            terminal.reason,
            terminal.retryable,
            diagnosticsCode = null,
        )
        channelHasNoStream = org.siloserver.silo.common.player.video.hasNoStream(terminal.reason)
    }

    /** The channel's position in the file, the furthest any seek may go; null for library playback. */
    private fun channelLiveSeconds(): Double? = currentChannel?.livePositionSeconds()

    /** [targetSeconds] kept at or before the channel's position; unchanged for library playback. */
    private fun clampToChannel(targetSeconds: Double): Double {
        val live = channelLiveSeconds() ?: return targetSeconds
        return org.siloserver.silo.livetv.clampSeekToLive(targetSeconds, live) ?: targetSeconds
    }

    /** Back to where the channel is now, playing. */
    fun goToLive() {
        val live = channelLiveSeconds() ?: return
        moveImmediately(live)
        if (_uiState.value.isPaused) onPlayPause()
    }

    private fun bindChannel(channel: org.siloserver.silo.common.player.video.ChannelPlaybackContext) {
        currentChannel = channel
        // Seeks that never pass through this view model (a media session, the
        // picture-in-picture action) are held to the same point.
        org.siloserver.silo.common.player.LiveSeekLimit.claim(this) {
            val live = channel.livePositionSeconds()
            val timeline = _uiState.value.playbackPlan?.timeline
            val player = if (timeline != null) timeline.playerPositionForSource(live) else live
            player?.takeIf { it.isFinite() }?.let { (it * 1_000.0).toLong() }
        }
        // Whatever changes the version, a replan or going back from one, the channel's position goes with it.
        viewModelScope.launch {
            _uiState.map { it.mediaFileId }.distinctUntilChanged().collect { id -> id?.let(channel::play) }
        }
    }

    suspend fun confirmPartyPlayback(sessionId: String): Boolean {
        if (_uiState.value.sessionId != sessionId) return false
        val prepared = currentRoomContext ?: return false
        val mount = _uiState.value.mediaMountGeneration
        fun stillMounted() = currentRoomContext === prepared &&
            _uiState.value.sessionId == sessionId && _uiState.value.mediaMountGeneration == mount
        if (!sessionLifecycle.confirmPartyPlayback(sessionId, ::stillMounted) || !stillMounted()) return false
        currentRoomContext = prepared.copy(preparation = null)
        return true
    }
    private val inRoom: Boolean get() = inWatchTogetherRoom || currentRoomContext != null
    private val roomSuspensions = mutableSetOf<RoomSuspensionReason>()
    private val _roomSuspended = MutableStateFlow(false)

    /** Playback is held for a local reason; tapping play resumes this device only. */
    val roomSuspended: StateFlow<Boolean> = _roomSuspended.asStateFlow()
    private val _roomCorrectionRate = MutableStateFlow<Double?>(null)

    /** The binding's temporary catch-up rate; null is exactly 1x. Never a user speed. */
    val roomCorrectionRate: StateFlow<Double?> = _roomCorrectionRate.asStateFlow()
    private val _roomRefusal = MutableStateFlow<RoomRefusal?>(null)

    /** The latest server refusal of the room's file, until the screen takes it to the room. */
    val roomRefusal: StateFlow<RoomRefusal?> = _roomRefusal.asStateFlow()
    private val _aiJobFailure = MutableStateFlow<AiJobFailure?>(null)
    private var aiJobFailureCounter = 0L

    /**
     * The latest failed AI subtitle job, held until the overlay takes it, so a
     * failure during picture-in-picture or casting (no overlay) is not lost.
     */
    val aiJobFailure: StateFlow<AiJobFailure?> = _aiJobFailure.asStateFlow()

    /** The overlay took [failure]; a newer failure stays pending. */
    fun consumeAiJobFailure(failure: AiJobFailure) {
        _aiJobFailure.compareAndSet(failure, null)
    }
    private val _roomQualityChanges = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Emits when this viewer's quality changed, so the binding restarts its reload pacing. */
    val roomQualityChanges: SharedFlow<Unit> = _roomQualityChanges.asSharedFlow()
    private val _roomAudioTrackChanges = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * Emits when this viewer switched audio track within the mounted stream,
     * so the binding measures rate support again (a replan mounts new media,
     * which already does).
     */
    val roomAudioTrackChanges: SharedFlow<Unit> = _roomAudioTrackChanges.asSharedFlow()
    private val _roomObservation = MutableStateFlow(RoomPlayerObservation())

    /** What the player is actually doing, for the room binding. */
    val roomObservation: StateFlow<RoomPlayerObservation> = _roomObservation.asStateFlow()
    private var roomObservationJob: Job? = null

    // Media3 facts. Player-timeline seconds unless the name says source.
    private var roomEnginePlayerSec = 0.0
    private var roomEngineBufferedPlayerSec = 0.0
    private var roomEngineSourceSec = 0.0
    private var roomEnginePlayWhenReady = false
    private var roomEngineIsPlaying = false
    private var roomEngineState = RoomPlayerState.Idle
    private var roomEngineSampledAtMs: Long? = null
    private var roomEngineSeekable = false
    private var roomEngineSpeed: Double? = null

    // The session the current room epoch committed. Cleared at every room
    // load so the binding never attaches the outgoing session under the new
    // selection revision; set again when a session is published.
    private var roomObservedSessionId: String? = null
    private var roomLastUiSessionId: String? = null

    // Quality chosen during this title's playback, or this room epoch's (the
    // Quality menu or the lower-quality offer).
    private var sessionQualityOverride: String? = null

    /** Last committed menu pick, retained while a reload has no active attempt. */
    private var sessionPickedQuality: PickedQuality? = null

    private fun clearSessionQualityOverride() {
        sessionQualityOverride = null
        sessionPickedQuality = null
    }

    /** The [loadJob] that is ending one of the room's titles before it loads another. */
    private var roomTitleChange: Job? = null

    /**
     * Prepares the room's playback epoch. A context for the epoch already
     * loading or playing (the screen collecting again after recreation) is a
     * no-op; a new selection revision or file restarts playback.
     */
    fun startRoomPlayback(context: WatchPartyPlaybackContext) {
        val current = currentRoomContext
        if (current.sameEpochAs(context)) return
        if (roomTitleChange?.isActive == true || (current != null && _uiState.value.contentId != context.contentId)) {
            changeRoomTitle(context)
        } else {
            loadRoom(context)
        }
    }

    private fun loadRoom(context: WatchPartyPlaybackContext) {
        loadContent(
            contentId = context.contentId,
            preferredFileId = context.fileId,
            libraryId = context.libraryId,
            room = context,
        )
    }

    /**
     * Ends the outgoing title, with its last position, before the room's next
     * one loads: a profile limited to one stream would otherwise be refused.
     * This is the [loadJob] meanwhile, so an exit or a newer load ends it. The
     * stop still finishes then, and a newer title waits for it.
     */
    private fun changeRoomTitle(context: WatchPartyPlaybackContext) {
        submitFinalPosition()
        val outgoingLoad = loadJob
        loadOwners.invalidate()
        outgoingLoad?.cancel()
        resetPlaybackRecoveryState()
        mobileSubtitleTransactions.invalidate()
        beginRoomLoad(context)
        _uiState.update { it.copy(isLoading = true, error = null, serverUnreachable = false) }
        val change = viewModelScope.launch {
            withContext(NonCancellable) {
                outgoingLoad?.join()
                mobileSubtitleTransactions.persistCommittedSelectionAndFlush()
                ownedSessionId?.let {
                    sessionLifecycle.stop(expectedSessionId = it)
                    endedRoomSessionId = it
                    retainedOwnedSessionId = null
                }
            }
            // An exit during the stop leaves the room context in place.
            ensureActive()
            if (currentRoomContext === context) loadRoom(context)
        }
        roomTitleChange = change
        loadJob = change.endsDirectRecoveryWait()
    }

    private fun beginRoomLoad(room: WatchPartyPlaybackContext) {
        val previous = currentRoomContext
        if (previous == null ||
            previous.roomId != room.roomId ||
            previous.selectionRevision != room.selectionRevision
        ) {
            clearSessionQualityOverride()
        }
        currentRoomContext = room
        syncBufferingQualityEnabled()
        _roomRefusal.value = null
        roomObservedSessionId = null
        roomLastUiSessionId = _uiState.value.sessionId
        // Room playback always prepares paused, and the outgoing media stops
        // now rather than playing on while the new file loads.
        _uiState.update { it.copy(isPaused = true) }
        if (roomObservationJob == null) {
            roomObservationJob = viewModelScope.launch {
                _uiState.collect { refreshRoomObservation() }
            }
        }
        refreshRoomObservation()
    }

    /** The room context for an in-place restart at [sourcePositionSeconds]: same epoch and file, paused. */
    private fun roomRestartContext(sourcePositionSeconds: Double?): WatchPartyPlaybackContext? {
        val room = currentRoomContext ?: return null
        val position = sourcePositionSeconds?.takeIf { it.isFinite() && it >= 0.0 } ?: return room
        return room.copy(positionSeconds = position, paused = true)
    }

    private fun publishRoomRefusal(room: WatchPartyPlaybackContext, fileId: Int, reason: String?) {
        val normalized = reason?.trim()?.takeIf { it.isNotEmpty() } ?: return
        _roomRefusal.value = RoomRefusal(room, fileId, normalized)
    }

    /** The screen has taken [refusal] to the room. */
    fun consumeRoomRefusal(refusal: RoomRefusal) {
        _roomRefusal.compareAndSet(refusal, null)
    }

    /** Applies a room seek. Never user intent: no pass-out reset, no Up Next dismissal. */
    fun applyRoomSeek(sourceSeconds: Double) {
        if (!inRoom || !sourceSeconds.isFinite() || sourceSeconds < 0.0) return
        // A restart in flight starts at the room position and re-attaches,
        // which brings a fresh command. Seeking the outgoing session now would
        // only re-anchor media that is being replaced.
        if (loadJob?.isActive == true) {
            Log.i(TAG, "room_seek action=ignore_during_load target_source_seconds=$sourceSeconds")
            return
        }
        // A target the binding saw as buffered stays a plain Media3 seek even
        // when the published seek window is open-ended, as on TV.
        cancelPendingQuickSkip()
        beginAndExecuteSeek(
            sourceSeconds,
            immediate = true,
            mountedSeekableSourceRange = roomBufferedSourceRange(_uiState.value),
        )
    }

    /** Applies the room's play or pause. A local suspension holds a Play until the viewer resumes. */
    fun applyRoomPlaying(playing: Boolean) {
        if (!inRoom) return
        if (playing && roomSuspensions.any { it != RoomSuspensionReason.TransientAudioFocus }) return
        _uiState.update { it.copy(isPaused = !playing) }
        if (playing && _uiState.value.showControls) scheduleControlsHide()
    }

    fun setRoomCorrectionRate(rate: Double?) {
        _roomCorrectionRate.value = rate?.takeIf { it.isFinite() && it > 0.0 }
    }

    /** Whether reaching [sourceSeconds] needs no new media. False whenever that is uncertain. */
    fun isRoomPositionBuffered(sourceSeconds: Double): Boolean {
        if (!inRoom) return false
        val state = _uiState.value
        if (roomMediaTransitioning(state) || roomEngineState == RoomPlayerState.Idle) return false
        return roomTargetBufferedLocally(
            timeline = state.playbackPlan?.timeline,
            targetSourceSeconds = sourceSeconds,
            playerPositionSeconds = roomEnginePlayerSec,
            bufferedPlayerSeconds = roomEngineBufferedPlayerSec,
            mountedSeekableSourceRange = roomBufferedSourceRange(state),
            seekableBehindPlayhead = roomEngineSeekable,
        )
    }

    /**
     * The source-time extent the mounted, seekable item provably holds: from
     * its start to the buffered position. Room seeks and
     * [isRoomPositionBuffered] pass it to `decideSeek` so a target inside it
     * is a plain seek even when the published window is open-ended. Null
     * while media is changing or nothing is known.
     */
    private fun roomBufferedSourceRange(state: PlayerUiState): ClosedRange<Double>? {
        if (roomMediaTransitioning(state) || roomEngineState == RoomPlayerState.Idle) return null
        // A growing progressive copy-remux is not seekable as a whole; its
        // buffer says nothing about where a native seek may land (TV guards
        // the same way through the window's seekability).
        if (!roomEngineSeekable) return null
        val timeline = state.playbackPlan?.timeline ?: return null
        if (roomEngineBufferedPlayerSec < roomEnginePlayerSec) return null
        val start = timeline.sourcePositionForPlayer(0.0) ?: return null
        val end = timeline.sourcePositionForPlayer(roomEngineBufferedPlayerSec) ?: return null
        return if (end >= start) start..end else null
    }

    /**
     * A Media3 sample while in a room: position, buffer, play state,
     * seekability, and actual speed as the engine reports them.
     */
    fun onRoomEngineSample(
        positionMs: Long,
        bufferedPositionMs: Long,
        playWhenReady: Boolean,
        isPlaying: Boolean,
        playbackState: Int,
        currentItemSeekable: Boolean = false,
        playbackSpeed: Double? = null,
    ) {
        if (!inRoom) return
        roomEngineSeekable = currentItemSeekable
        roomEnginePlayWhenReady = playWhenReady
        roomEngineIsPlaying = isPlaying
        roomEngineState = roomPlayerState(playbackState)
        // Samples from media that is being replaced say nothing about the
        // stream the room will see, and a failed one is off the player.
        val state = _uiState.value
        if (positionMs >= 0L && state.error == null &&
            !positionReportsBlockedForPendingLoad && awaitingMediaMountGeneration == null
        ) {
            val playerSec = positionMs / 1000.0
            val serverDuration = state.serverDuration.takeIf { it > 0.0 }
            roomEnginePlayerSec = playerSec
            roomEngineSampledAtMs = SystemClock.elapsedRealtime()
            // Speed of the media the room sees, not of media being replaced.
            roomEngineSpeed = playbackSpeed?.takeIf { it.isFinite() && it > 0.0 }
            roomEngineBufferedPlayerSec = bufferedPositionMs.coerceAtLeast(0L) / 1000.0
            // onPositionChanged's source mapping, without the presentation
            // guard that holds the scrubber on a pending seek target.
            roomEngineSourceSec = (state.playbackPlan?.timeline?.sourcePositionForPlayer(playerSec) ?: playerSec)
                .let { position -> serverDuration?.let { position.coerceAtMost(it) } ?: position }
        }
        refreshRoomObservation()
    }

    private fun resetRoomEngineToMount() {
        val state = _uiState.value
        roomEnginePlayerSec = state.startPosition
        roomEngineBufferedPlayerSec = state.startPosition
        roomEngineSourceSec = state.position
        roomEngineSampledAtMs = null
        roomEngineSeekable = false
        roomEngineSpeed = null
        refreshRoomObservation()
    }

    /** Source seconds for a position on the mounted player's timeline. */
    fun sourceSecondsForPlayerMs(positionMs: Long): Double {
        val playerSec = positionMs.coerceAtLeast(0L) / 1000.0
        return _uiState.value.playbackPlan?.timeline?.sourcePositionForPlayer(playerSec) ?: playerSec
    }

    /** [sourceSecondsForPlayerMs], or null while the position still belongs to outgoing media. */
    fun groupSourcePosition(positionMs: Long): Double? = if (isRoomMediaMounting()) null else sourceSecondsForPlayerMs(positionMs)

    /** True while media is loading or mounting, when Media3 callbacks describe outgoing media. */
    fun isRoomMediaMounting(): Boolean =
        loadJob?.isActive == true || awaitingMediaMountGeneration != null || positionReportsBlockedForPendingLoad

    fun beginRoomSuspension(reason: RoomSuspensionReason) {
        if (!inRoom) return
        roomSuspensions += reason
        // Media3 lifts a transient focus loss by itself, so only the other
        // reasons hold the local play state.
        if (reason != RoomSuspensionReason.TransientAudioFocus) {
            _uiState.update { it.copy(isPaused = true) }
        }
        refreshRoomObservation()
    }

    fun endRoomSuspension(reason: RoomSuspensionReason) {
        if (!roomSuspensions.remove(reason)) return
        refreshRoomObservation()
    }

    /**
     * The viewer asked to play while playback was held locally. The held
     * reasons clear. With [resumeLocally] this device plays again at once and
     * the binding re-syncs it to the room; no room request is sent.
     */
    fun endRoomSuspensions(resumeLocally: Boolean) {
        roomSuspensions.removeAll { it != RoomSuspensionReason.TransientAudioFocus }
        if (resumeLocally) _uiState.update { it.copy(isPaused = false) }
        refreshRoomObservation()
    }

    /** One rung down the current file's quality ladder, or null when there is none. */
    fun lowerRoomQualityLabel(): String? {
        if (!inRoom) return null
        val plan = _uiState.value.playbackPlan
        return lowerQualityRung(
            available = plan?.availableQualities.orEmpty(),
            selectedLabel = currentMobileQualityPreference(),
            sourceHeight = plan?.sourceFile?.height ?: 0,
        )?.label
    }

    /** Accepts the lower-quality offer: replans the same file one rung down. */
    fun lowerRoomQuality(): Boolean {
        val label = lowerRoomQualityLabel() ?: return false
        mobileSubtitleTransactions.updatePlaybackContext(mobileSubtitleContext(_uiState.value))
        mobileSubtitleTransactions.selectQuality(label, fromMenu = false)
        return true
    }

    /**
     * Quality menu pick: replans at [id], a plan entry's label sent verbatim,
     * or auto to hand the choice back to the server. The active row is a no-op.
     */
    fun onSelectQuality(id: String) = picksDuringNetworkMove.applyAfterMove {
        // Checked when applied, against the plan playing then.
        val state = _uiState.value
        val menu = playbackQualityMenu(state.playbackPlan?.availableQualities.orEmpty())
        if (menu.none { it.id == id }) return@applyAfterMove
        if (id == state.activeQualityId(menu)) return@applyAfterMove
        // The viewer's own pick replaces a waiting Restore. Once its plan plays
        // it is a quality change (adoptBufferingQualityPlan); a refused pick is none.
        cancelBufferingRestore()
        // Any buffering pill hides as the pick is sent.
        val wanted = videoQualityPreference(id) ?: PLAYBACK_QUALITY_AUTO
        lastMenuPick = bufferingPicks.sent(
            matches = { it.quality == wanted },
            outstanding = { mobileSubtitleTransactions.hasActiveTransaction },
        )
        mobileSubtitleTransactions.updatePlaybackContext(mobileSubtitleContext(state))
        // The replan carries the audio the viewer chose on this file, also
        // when it was switched on the player and no replan has told the
        // server yet: otherwise the server keeps its own earlier choice.
        mobileSubtitleTransactions.selectQuality(
            id,
            chosenAudioTrackIndex = desiredAudio
                ?.takeIf { it.explicit && it.fileId == state.mediaFileId }
                ?.catalogOrdinal,
        )
    }

    /**
     * Keeps a committed quality for later replans, seek recoveries and
     * restarts of this title, which otherwise fall back to the route's.
     */
    private fun noteQualityCommitted(committed: String?, fromMenu: Boolean) {
        if (committed == null || committed == currentMobileQualityPreference()) return
        sessionQualityOverride = committed
        // Only a menu pick carries its cap: a rung an offer or the buffering
        // controller moved to keeps the saved one on a later start.
        sessionPickedQuality = if (fromMenu) playbackSessionManager.activeVideoPickedQuality(committed) else null
        if (inRoom) _roomQualityChanges.tryEmit(Unit)
    }

    /** "Lower quality" on the buffering prompt. */
    fun onBufferingLower() {
        bufferingQualityController.selectLower()
    }

    /** "Keep quality" on the buffering prompt. */
    fun onBufferingKeep() {
        bufferingQualityController.selectKeep()
    }

    /** "Restore quality" on the buffering undo pill. */
    fun onBufferingRestore() {
        bufferingQualityController.selectRestore()
    }

    /** Back while a buffering pill shows. True when the pill consumed it. */
    fun onBufferingBack(): Boolean = bufferingQualityController.back()

    /** The screen reports whether the full player is out of view: picture in picture, or in the background. */
    fun onPlayerViewHiddenChanged(hidden: Boolean) {
        if (playerViewHidden.value != hidden) Log.i(TAG, "buffering_quality player_view_hidden=$hidden")
        playerViewHidden.value = hidden
    }

    /** The overlay reports whether it holds an AI subtitle failure notice, which outranks the buffering notice. */
    fun onAiFailureNoticeChanged(shown: Boolean) {
        aiFailureNoticeShown.value = shown
    }

    /**
     * The app left the foreground with this player open, and its process may
     * die there. Saves the position now, and the playing plan's summary so far;
     * the next launch sends that unless the plan ends here first and sends its
     * own. While [casting], the player here is paused where the receiver took
     * over, and saving that again would put it over the receiver's position.
     */
    fun onAppLeftForeground(casting: Boolean) {
        if (!casting) {
            sessionLifecycle.reportNow()
            // A paused download saved its place when it paused. Saved again it would count as
            // newer than what another device has played since.
            val position = _uiState.value.position
            if (kotlin.math.abs(position - lastRecordedPositionSec) >= 1.0) {
                maybeRecordPosition(position, _uiState.value.duration, force = true)
            }
        }
        bufferingQualityController.runningSummary()?.let(playbackSessionManager::savePlanSummary)
    }

    /**
     * Sends the controller's replan as a `quality_change` of its own. A
     * lowering is never queued: a queued replan is re-driven without the
     * controller's fields, so while another replan, a seek recovery or a track
     * change is in flight it is refused, and the controller watches the plan
     * again later. A Restore quality waits for that replan instead: the kept
     * estimate goes at once, and the session manager owes its `clear` to the
     * next request, so whatever replaces it (a pick, a version, Retry, the
     * next title) carries it, once.
     */
    private fun requestBufferingQualityReplan(replan: BufferingQualityReplan) {
        Log.i(
            TAG,
            "buffering_quality replan_requested quality_preference=${replan.qualityPreference} " +
                "estimate_kbps=${replan.bandwidthEstimateKbps} " +
                "estimate_source=${replan.bandwidthEstimateSource} " +
                "learned_limit=${replan.learnedLimit}",
        )
        val state = _uiState.value
        val busy = bufferingReplanBlocked()
        if (busy && replan.learnedLimit == LEARNED_LIMIT_CLEAR && state.sessionId != null) {
            Log.i(TAG, "buffering_quality restore_waits_for_replan")
            playbackSessionManager.discardStepDownEstimate()
            playbackSessionManager.oweLearnedLimitClear()
            bufferingRestoreJob?.cancel()
            bufferingRestoreJob = viewModelScope.launch {
                while (bufferingReplanBlocked()) delay(BUFFERING_RESTORE_POLL_MS)
                bufferingRestoreJob = null
                if (playbackSessionManager.learnedLimitClearOwed) {
                    requestBufferingQualityReplan(replan)
                } else {
                    // A replan sent meanwhile carried the clear, and no estimate.
                    Log.i(TAG, "buffering_quality restore_rode_on_replan")
                    bufferingQualityController.onReplanFailed()
                }
            }
            return
        }
        val sent = !busy && state.sessionId != null && state.playbackPlan != null &&
            startProtocolV3Replan(
                classification = "quality_changed",
                notice = "Changing quality to stop buffering.",
                state = state,
                bufferingQuality = replan,
            ) != null
        if (!sent) {
            Log.i(TAG, "buffering_quality replan_not_sent busy=$busy")
            bufferingQualityController.onReplanFailed()
        }
    }

    private fun bufferingReplanBlocked(): Boolean =
        recoveryJob?.isActive == true || serverSeekRecoveryInFlight ||
            mobileSubtitleTransactions.hasActiveTransaction

    /**
     * A quality change or other content supersedes a waiting Restore quality;
     * its owed `clear` rides on the request that replaces it.
     */
    private fun cancelBufferingRestore() {
        bufferingRestoreJob?.cancel()
        bufferingRestoreJob = null
    }

    private fun showBufferingQualityNotice(notice: BufferingQualityNotice) {
        Log.i(TAG, "buffering_quality notice key=${notice.key}")
        bufferingNoticeSlot.show(notice)
    }

    /**
     * The plan mounted as [generation] became the playing plan. The server
     * `plan_id` can repeat across replans, so the adoption identity carries
     * the mount generation.
     */
    private fun adoptBufferingQualityPlan(generation: Long) {
        val state = _uiState.value
        bufferingQualityLocalPlayback = state.isLocalFilePlayback()
        syncBufferingQualityEnabled()
        val controllerInitiated = bufferingReplanMount == generation
        bufferingReplanMount = null
        val reload = bufferingReloadMount == generation
        bufferingReloadMount = null
        if (bufferingQualityLocalPlayback) return
        val plan = state.playbackPlan ?: return
        if (reload && bufferingQualityController.hasPlan) {
            bufferingQualityAdapter.reload(plan.delivery)
            return
        }
        // Any other applied mount is a new adoption, even of a repeated plan_id.
        val adopted = plan.toBufferingQualityPlan(
            bufferingQualityPreference(),
            adoptionId = "${plan.planId}#$generation",
        )
        val key = BufferingQualityKey(
            adopted.quality,
            playbackSessionManager.activeVideoQualityPair()?.bandwidthCapKbps,
            state.mediaFileId,
        )
        val pickStillPending = bufferingPicks.stillPendingAfter(key)
        if (bufferingQualityKey.isViewerChangeTo(key, controllerInitiated)) {
            bufferingQualityController.onViewerQualityChange()
        }
        bufferingQualityKey = key
        if (!bufferingQualityController.hasPlan) playbackSessionManager.restartPlanThroughput()
        bufferingQualityController.onPlanAdopted(adopted, controllerInitiated, pickStillPending)
        // After the adoption: it re-announces the player's phase to the new plan.
        bufferingQualityAdapter.reset(plan.delivery)
        Log.i(
            TAG,
            "buffering_quality plan_adopted plan_id=${adopted.serverPlanId} adoption=${adopted.planId} " +
                "delivered_kbps=${adopted.deliveredKbps} quality=${adopted.quality} " +
                "bandwidth_limit_kbps=${plan.bandwidthLimit?.kbps}",
        )
    }

    /**
     * The preference this playback's plan was requested with: the session's
     * own (a pick in the player, the route's, or the saved settings for the
     * connection), so a quality the viewer chose is never treated as Auto.
     */
    private fun bufferingQualityPreference(): String =
        videoQualityPreference(
            playbackSessionManager.activeVideoQualityPair()?.qualityPreference
                ?: currentMobileQualityPreference(),
        ) ?: PLAYBACK_QUALITY_AUTO

    private fun syncBufferingQualityEnabled() {
        bufferingQualityController.setEnabled(!bufferingQualityLocalPlayback)
        bufferingQualityController.setSuspended(inRoom)
        if (inRoom) cancelBufferingRestore()
    }

    /**
     * A load of [contentId] starts. Another attempt at the same title keeps
     * the controller's answer, notice and re-offer wait, which belong to the
     * title; other content starts fresh.
     */
    private fun beginBufferingQualityLoad(contentId: String) {
        if (contentId != bufferingQualityContentId) {
            resetBufferingQuality()
            bufferingQualityContentId = contentId
            return
        }
        bufferingQualityController.onNewAttempt()
        bufferingReplanMount = null
        cancelBufferingRestore()
    }

    /** Playback moved to other content, or ended. */
    private fun resetBufferingQuality() {
        bufferingQualityController.reset()
        bufferingQualityContentId = null
        bufferingQualityKey = null
        bufferingPicks.clear()
        bufferingReplanMount = null
        cancelBufferingRestore()
        bufferingNoticeSlot.clear()
    }

    private fun roomMediaTransitioning(state: PlayerUiState): Boolean =
        state.isLoading ||
            loadJob?.isActive == true ||
            recoveryJob?.isActive == true ||
            serverSeekRecoveryInFlight ||
            activeSeekTargetSec != null ||
            awaitingMediaMountGeneration != null ||
            positionReportsBlockedForPendingLoad

    private fun refreshRoomObservation() {
        if (!inRoom) return
        _roomSuspended.value = roomSuspensions.isNotEmpty()
        val room = currentRoomContext ?: return
        val state = _uiState.value
        if (state.sessionId != roomLastUiSessionId) {
            roomLastUiSessionId = state.sessionId
            roomObservedSessionId = state.sessionId
        }
        _roomObservation.value = RoomPlayerObservation(
            sessionId = roomObservedSessionId,
            selectionRevision = room.selectionRevision,
            sourcePositionSeconds = roomEngineSourceSec,
            durationSeconds = state.duration,
            playWhenReady = roomEnginePlayWhenReady,
            isPlaying = roomEngineIsPlaying,
            state = roomEngineState,
            seekPending = roomMediaTransitioning(state),
            suspended = roomSuspensions.isNotEmpty(),
            sampledAtMs = roomEngineSampledAtMs,
            playbackSpeed = roomEngineSpeed,
            mountGeneration = state.mediaMountGeneration,
            preparingParty = room.preparation != null,
            bufferedAheadSeconds = (roomEngineBufferedPlayerSec - roomEnginePlayerSec).coerceAtLeast(0.0),
        )
    }

    fun remotePause() {
        playIntentRevision++
        _uiState.update { it.copy(isPaused = true) }
    }
    fun remoteUnpause() {
        if (_uiState.value.finishedBehindUpNext) {
            // One that stopped early isn't over: resuming it is Keep Watching.
            if (_uiState.value.upNextEarlyEnd != null) dismissUpNext()
            return
        }
        playIntentRevision++
        _uiState.update { it.copy(isPaused = false) }
    }

    /** Play or Pause in a Remote group. Not [byViewer] when this player only catches up with the others. */
    fun applyGroupPlaying(playing: Boolean, byViewer: Boolean) {
        if (byViewer) {
            autoPlayGuard.recordUserAction()
            if (!playing) cancelUpNextCountdown()
        }
        if (playing) remoteUnpause() else remotePause()
    }

    /** A seek in a Remote group: a person's, or an automatic correction toward the leader. */
    fun applyGroupSeek(position: Double, byViewer: Boolean) {
        if (byViewer) {
            autoPlayGuard.recordUserAction()
            pendingApproachingEndVideoEnded = null
            if (_uiState.value.showUpNext) dismissUpNext()
        }
        seekImmediate(position)
    }

    internal val autoAdvances: Int get() = autoPlayGuard.consecutiveAutoAdvances

    /** The Up Next card waits for a viewer, because nobody has touched this player for a while. */
    internal val asksIfWatching: Boolean get() = _uiState.value.showUpNext && autoPlayGuard.shouldGate()

    /** This player continues what the group played here. Called once, before the route's first load. */
    fun continueUnattended(autoAdvances: Int) = autoPlayGuard.carryOver(autoAdvances)

    fun remoteTogglePlayPause() { onPlayPause() }
    fun remoteSeek(positionSeconds: Double) {
        // The fixed countdown over skipped credits would cut off what they went back to.
        if (_uiState.value.showUpNext && _uiState.value.upNextOverCredits) dismissUpNext()
        seekImmediate(positionSeconds)
    }
    fun remoteStop(notice: UiText? = null) { _remoteStopRequests.tryEmit(notice) }

    /**
     * The server ended this session for good: an administrator stopped it
     * while the control socket could not reach this player, or it stayed
     * paused too long. Leave the way a remote stop does, with [end]'s notice,
     * rather than renewing into a fresh session.
     */
    private fun leaveServerEndedSession(end: PlaybackServerEnd) {
        Log.i(TAG, "The server ended this playback session ($end); leaving playback")
        _remoteStopRequests.tryEmit(end.exitNotice)
    }
    // Carry a monotonic id so an identical message repeated within the toast
    // window still re-triggers (StateFlow would dedup equal values otherwise).
    fun showRemoteNotice(notice: RemoteCommandNotice) {
        _remoteMessage.value = RemoteMessage(++remoteMessageCounter, notice)
    }
    fun clearRemoteMessage() { _remoteMessage.value = null }

    /**
     * Google Cast (Chromecast) Tier-2 session start. Opens a SEPARATE
     * cast-capability playback session (H.264/AAC/MP4) off the live player state
     * so the dongle gets a stream it can actually fetch and decode — never the
     * phone's current (possibly MKV/HEVC, header-authenticated) stream. Returns
     * the self-contained cast media spec, or null when unavailable.
     */
    private val castPrepareLock = Any()
    private var castPrepareShared: Pair<Int, kotlinx.coroutines.Deferred<CastMediaSpec?>>? = null

    /**
     * Single-flight per file: the cast button and the connect-time auto-stage
     * effect both land here, and each server prepare burns a playback/start
     * (tight rate limit) plus a session. Concurrent and back-to-back callers
     * share one Deferred; running it in [viewModelScope] also survives the
     * caller's cancellation (a LaunchedEffect restart used to abort the
     * prepare mid-flight and orphan its server session).
     */
    suspend fun prepareGoogleCastMedia(): CastMediaSpec? {
        val fileId = _uiState.value.mediaFileId ?: return null
        val shared = synchronized(castPrepareLock) {
            val existing = castPrepareShared
            if (existing != null && existing.first == fileId && existing.second.isActive) {
                existing.second
            } else {
                viewModelScope.async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                    doPrepareGoogleCastMedia(fileId)
                }.also { castPrepareShared = fileId to it }
            }
        }
        return shared.await()
    }

    private suspend fun doPrepareGoogleCastMedia(fileId: Int): CastMediaSpec? {
        val preparer = castPlaybackPreparer ?: return null
        val state = _uiState.value
        val profileId = profileRepository.getActiveProfileId() ?: return null
        val audioTrackIndex = selectedServerAudioTrackIndex(
            selectedOrdinal = state.selectedAudioIndex,
            audioTracks = state.versions.getOrNull(state.selectedVersionIndex)?.audioTracks.orEmpty(),
        )
        val subtitleTrackIndex = selectedServerSubtitleTrackIndex(
            selectedOrdinal = state.selectedSubtitleIndex,
            subtitleTracks = state.subtitleTracks,
        )
        return preparer.prepareCastMedia(
            CastPrepareRequest(
                fileId = fileId,
                profileId = profileId,
                startPositionSeconds = state.position,
                audioTrackIndex = audioTrackIndex,
                subtitleTrackIndex = subtitleTrackIndex,
                title = state.title,
                posterUrl = state.artworkUrl,
                appVersion = BuildConfig.VERSION_NAME,
                buildIdentity = capabilityDetector.buildIdentity,
            ),
        )
    }

    /**
     * Remote `set_audio_track` / `set_subtitle_track`. Validate the index against
     * the live track list so a bogus remote index is a no-op rather than (for
     * subtitles) silently turning captions off — only an explicit -1 disables.
     */
    fun remoteSelectAudio(index: Int) {
        if (index in _uiState.value.audioTracks.indices) onSelectAudio(index)
    }
    fun remoteSelectSubtitle(index: Int) {
        if (index == -1 || index in _uiState.value.subtitleTracks.indices) onSelectSubtitle(index)
    }

    private val markerReconciliationFence = MarkerReconciliationFence()
    private var markerReconcileJob: Job? = null

    /**
     * Read the playing file's markers again: after every control connection,
     * including on-demand mode, and after a replan lands on another file.
     * Naming the file makes the server fill that version's on-demand markers.
     */
    fun reconcileMarkers(expectedSessionId: String) {
        if (isChannelPlayback) return
        val state = _uiState.value
        val fileId = state.mediaFileId ?: return
        if (state.sessionId != expectedSessionId) return
        val ticket = markerReconciliationFence.begin()
        markerReconcileJob?.cancel()
        markerReconcileJob = viewModelScope.launch {
            val owner = catalogRepository.captureWatchAuthority() ?: return@launch
            val detail = (catalogRepository.getWatchDetail(state.contentId, owner, browseLibraryId, fileId) as? ApiResult.Success)
                ?.data ?: return@launch
            if (!catalogRepository.isWatchAuthorityCurrent(owner)) return@launch
            val current = _uiState.value
            if (!markerReconciliationFence.isCurrent(ticket) || current.sessionId != expectedSessionId ||
                current.contentId != state.contentId || current.mediaFileId != fileId) return@launch
            val version = detail.versions.firstOrNull { it.fileId == fileId } ?: return@launch
            applyUpdatedMarkers(version.intro, version.credits,
                version.recap, version.preview, version.markerSegments)
        }
    }

    /**
     * A `markers_updated` event. The server also sends a file's update to
     * sessions that requested that file but play another, so check the file.
     */
    fun applyMarkersUpdate(update: PlaybackMarkersUpdate) {
        if (update.fileId != null && update.fileId != _uiState.value.mediaFileId) return
        applyUpdatedMarkers(update.intro, update.credits, update.recap, update.preview, update.markerSegments)
    }

    /** A replan that lands on another file takes that file's markers, then reads them again. */
    private fun adoptFileMarkersAfterReplan(previousFileId: Int?, version: FileVersion?) {
        val state = _uiState.value
        if (state.mediaFileId == previousFileId) return
        applyUpdatedMarkers(version?.intro, version?.credits, version?.recap, version?.preview, version?.markerSegments)
        state.sessionId?.let(::reconcileMarkers)
    }

    /**
     * Adopt the playing file's marker ranges (a `markers_updated` event or a
     * reconcile read). The intro auto-skip observer and the skip controls
     * read these from UiState, so updating them takes effect
     * immediately. Passing `null` clears a marker the server says no longer
     * applies.
     */
    private fun applyUpdatedMarkers(
        intro: TimeRange?,
        credits: TimeRange?,
        recap: TimeRange?,
        preview: TimeRange?,
        markerSegments: List<MarkerSegment>?,
    ) {
        if (isChannelPlayback) return
        markerReconciliationFence.invalidate()
        _uiState.update {
            it.copy(intro = intro, credits = credits, recap = recap, preview = preview, markerSegments = markerSegments)
        }
    }

    private fun mobileSubtitleContext(state: PlayerUiState): MobileSubtitlePlaybackContext =
        MobileSubtitlePlaybackContext(
            contentId = state.contentId,
            mediaFileId = state.mediaFileId ?: -1,
            versionId = "${state.selectedVersionIndex}:${state.mediaFileId ?: -1}",
            sessionId = state.sessionId,
            positionSeconds = state.position,
            audioTrackIndex = selectedServerAudioTrackIndex(
                selectedOrdinal = state.selectedAudioIndex,
                audioTracks = state.versions
                    .getOrNull(state.selectedVersionIndex)
                    ?.audioTracks
                    .orEmpty(),
            ),
            qualityPreference = currentMobileQualityPreference(),
            subtitleTracks = state.subtitleTracks,
            audioTracks = state.audioTracks,
            // A download's subtitle rows describe the local file, not the
            // server's inventory. Saved as the item's preference they would not
            // resolve online and would suppress auto-selection there.
            writeScope = finalPositionScope.takeUnless { state.isLocalFilePlayback() },
        )

    private fun currentMobileQualityPreference(): String? =
        sessionQualityOverride ?: routeIntentState.current?.quality ?: lastLoadArgs?.preferredQuality

    private fun applyMobileSubtitleSnapshot(snapshot: MobileSubtitleTransactionSnapshot) {
        _uiState.update { state ->
            state.copy(
                selectedAudioIndex = snapshot.transition.committed.audioTrackIndex
                    ?.let { selectedAudioTrackOrdinal(it, state.audioTracks) }
                    ?: state.selectedAudioIndex,
                selectedSubtitleIndex = resolveMobileSubtitleOrdinal(
                    snapshot.committedIdentity,
                    state.subtitleTracks,
                ) ?: state.selectedSubtitleIndex,
                committedSubtitleIdentity = snapshot.committedIdentity,
                pendingSubtitleIdentity = snapshot.pendingIdentity,
                localSubtitleMountIdentity = snapshot.localMountIdentity,
                subtitleApplying = snapshot.subtitleApplying,
                committedQualityPreference = snapshot.transition.committed.qualityPreference,
            )
        }
        val state = _uiState.value
        routeIntentState.applyCommittedTracks(
            contentId = state.contentId,
            committedAudioServerIndex = snapshot.transition.committed.audioTrackIndex,
            committedSubtitleIdentity = snapshot.committedIdentity,
            transactionFailed = snapshot.failureMessage != null,
            transactionActive = mobileSubtitleTransactions.hasActiveTransaction,
        )
        snapshot.failureMessage?.let {
            showVersionSwitchMessage(
                PlayerMessage.Res(
                    if (snapshot.qualityChangeFailed) {
                        CommonR.string.player_notice_qualityChangeFailed
                    } else {
                        CommonR.string.player_notice_subtitlesApplyFailed
                    },
                ),
            )
        }
        val committed = snapshot.transition.committed
        noteQualityCommitted(committed.qualityPreference, committed.qualityFromMenu)
        // A failure while a newer pick is queued is the older pick's, which settles nothing.
        // Any failure counts, as on TV: a pick of the committed preference changes no quality.
        if (snapshot.failureMessage != null && !mobileSubtitleTransactions.hasActiveTransaction) {
            bufferingPicks.refused(lastMenuPick)
        }
        if (!mobileSubtitleTransactions.hasActiveTransaction) {
            redriveQueuedInvalidationReplan()
        }
    }

    private suspend fun adoptMobileSubtitlePlayback(
        adoption: MobileSubtitlePlaybackAdoption,
    ): MobileSubtitleAdoptionResult {
        val playback = adoption.playback
        val committed = adoption.committed
        val ready = playback.ready ?: return MobileSubtitleAdoptionResult.Adopted
        val before = _uiState.value
        if (before.error == DAMAGED_VIDEO) return MobileSubtitleAdoptionResult.Superseded
        val predecessorFileId = before.mediaFileId
            ?: return MobileSubtitleAdoptionResult.Superseded
        val effectiveFileId = ready.session.mediaFileId.takeIf { it > 0 }
            ?: ready.plan.effectiveMediaFileId
            ?: predecessorFileId
        // A Watch Party pins its file; a replan onto another one is abandoned.
        if (currentRoomContext?.fileId?.let { it != effectiveFileId } == true) {
            return MobileSubtitleAdoptionResult.Superseded
        }
        val catalogVersionIndex = before.versions.indexOfFirst { it.fileId == effectiveFileId }
        val effectiveVersions = if (catalogVersionIndex >= 0) {
            before.versions
        } else {
            before.versions + (currentChannel?.version(effectiveFileId) ?: FileVersion(fileId = effectiveFileId))
        }
        val effectiveVersionIndex = catalogVersionIndex.takeIf { it >= 0 }
            ?: effectiveVersions.lastIndex
        val effectiveVersion = effectiveVersions[effectiveVersionIndex]
        val authoritativeSubtitles = enrichAuthoritativePlaybackSubtitleChoices(
            catalogTracks = effectiveVersion.subtitleTracks.orEmpty(),
            plannedTracks = playback.subtitleTracks.filterNot(
                PlayerSubtitleInfo::isLocalDownloadedSubtitle,
            ),
        )
        val downloaded = if (effectiveFileId == predecessorFileId) {
            playback.subtitleTracks
                .filter(PlayerSubtitleInfo::isLocalDownloadedSubtitle)
                .filterNot { local ->
                    authoritativeSubtitles.any { it.index == local.index }
                }
        } else {
            emptyList()
        }
        val effectiveSubtitles = authoritativeSubtitles + downloaded
        val returnedAudioIndex = ready.plan.selectedTracks.audio?.index
            ?: ready.session.audioTrackIndex
        val returnedSubtitleIndex = ready.plan.resolvedSelectedSubtitleIndex()
        val remountPosition = ready.plan.timeline.replanMountPositionForSource(
            currentChannel.placeIn(effectiveFileId, adoption.requestedSourcePositionSeconds),
        )
        val sourcePosition = remountPosition.sourcePositionSeconds
        if (!adoption.isCurrent()) return MobileSubtitleAdoptionResult.Superseded
        val lifecycleAdopted = sessionLifecycle.adoptActiveSessionIfCurrent(
            replanOf = retainedOwnedSessionId ?: before.sessionId,
            params = StartParams(
                contentId = before.contentId,
                fileId = effectiveFileId,
                capabilities = ready.capabilities,
                audioTrackIndex = returnedAudioIndex,
                subtitleTrackIndex = returnedSubtitleIndex ?: -1,
                qualityPreference = committed.qualityPreference,
                startPosition = sourcePosition,
                clientPlaybackContext = ready.clientPlaybackContext,
                writesProgress = writesLibraryState,
            ),
            session = ready.session.copy(subtitleUrls = effectiveSubtitles),
            isCurrent = adoption::isCurrent,
        )
        // The lifecycle owns this session from here, so the exit token has to
        // name it from here — not from the UI publication below. Supersession
        // between the two abandons the manager's session without rolling the
        // lifecycle back, and exit would otherwise name the predecessor, be
        // rightly refused by the ownership guard, and leave the replacement
        // running with the teardown gate stopping onCleared from retrying.
        if (lifecycleAdopted) {
            playback.sessionId?.let { retainedOwnedSessionId = it }
        }
        if (!lifecycleAdopted || !adoption.isCurrent()) {
            return MobileSubtitleAdoptionResult.Superseded
        }

        val pendingIdentity = adoption.pendingIdentity()
        val mountedPlan = before.playbackPlan
        val adoptedPlan = ready.session.playbackPlan
        if (ready.inPlace &&
            effectiveFileId == predecessorFileId &&
            playback.sessionId == before.sessionId &&
            mountedPlan != null &&
            adoptedPlan != null
        ) {
            // The server kept the transport and changed only a subtitle the
            // mounted media already carries, which the adapter has selected
            // (or turned off) on the player. Remounting would rebuffer the
            // same stream for nothing, so the mount generation, position and
            // MediaItem stay; the adapter confirms the selection against the
            // current mount.
            _uiState.update { current ->
                current.copy(
                    error = null,
                    playbackPlan = (current.playbackPlan ?: mountedPlan).withInPlaceAdoption(adoptedPlan),
                    delivery = ready.plan.delivery,
                    versions = effectiveVersions,
                    selectedVersionIndex = effectiveVersionIndex,
                    subtitleTracks = effectiveSubtitles,
                    selectedSubtitleIndex = resolveMobileSubtitleOrdinal(
                        committed.identity,
                        effectiveSubtitles,
                    ) ?: current.selectedSubtitleIndex,
                    committedSubtitleIdentity = committed.identity,
                    pendingSubtitleIdentity = pendingIdentity,
                    localSubtitleMountIdentity = null,
                    subtitleApplying = pendingIdentity != null,
                )
            }
            Log.i(TAG, "subtitle_replan_in_place plan_id=${ready.plan.planId}")
            return MobileSubtitleAdoptionResult.Adopted
        }

        val mountGeneration = expectNextMediaMount()
        _uiState.update { current ->
            current.copy(
                error = null,
                sessionId = playback.sessionId
                    ?.also { retainedOwnedSessionId = it },
                playMethod = ready.session.playMethod,
                playbackPlan = ready.session.playbackPlan,
                delivery = ready.plan.delivery,
                streamUrl = ready.plan.stream.url,
                requestHeaders = ready.plan.stream.effectiveRequestHeaders,
                authorizedMediaOriginSessionId = ready.plan.authorizedMediaOriginSessionId,
                container = ready.plan.stream.container
                    ?: effectiveVersion.container
                    ?: current.container.takeIf { effectiveFileId == predecessorFileId },
                startPosition = remountPosition.playerPositionSeconds,
                mediaMountGeneration = mountGeneration,
                versions = effectiveVersions,
                selectedVersionIndex = effectiveVersionIndex,
                position = sourcePosition,
                duration = ready.session.durationSeconds ?: 0.0,
                serverDuration = ready.session.durationSeconds ?: 0.0,
                subtitleTracks = effectiveSubtitles,
                audioTracks = effectiveVersion.audioTracks.orEmpty(),
                selectedAudioIndex = selectedAudioTrackOrdinal(
                    returnedAudioIndex,
                    effectiveVersion.audioTracks.orEmpty(),
                ),
                selectedSubtitleIndex = resolveMobileSubtitleOrdinal(
                    committed.identity,
                    effectiveSubtitles,
                ) ?: current.selectedSubtitleIndex,
                committedSubtitleIdentity = committed.identity,
                chapters = if (isChannelPlayback) emptyList() else effectiveVersion.chapters.orEmpty(),
                pendingSubtitleIdentity = pendingIdentity,
                localSubtitleMountIdentity = null,
                subtitleApplying = pendingIdentity != null,
                subtitleRefreshNonce = 0,
            )
        }
        adoptFileMarkersAfterReplan(predecessorFileId, effectiveVersion)
        // The plan's audio is what plays now. A direct-play file mounts every
        // track and Media3 picks its own default, so seed it as the desired
        // audio, as a fresh load does; an explicit choice of the same track on
        // the same file stays explicit.
        val adoptedAudio = selectedAudioTrackOrdinal(returnedAudioIndex, effectiveVersion.audioTracks.orEmpty())
        if (adoptedAudio in effectiveVersion.audioTracks.orEmpty().indices) {
            val stillExplicit = desiredAudio?.let {
                it.explicit && it.catalogOrdinal == adoptedAudio && it.fileId == effectiveFileId
            } == true
            setDesiredAudio(adoptedAudio, explicit = stillExplicit)
        }
        Log.i(
            TAG,
            "subtitle_replan_mount restored_source_seconds=$sourcePosition " +
                "player_seconds=${remountPosition.playerPositionSeconds}",
        )
        return MobileSubtitleAdoptionResult.Adopted
    }

    private suspend fun recoverFromSubtitleAdoptionFailure(detail: String) {
        val state = _uiState.value
        showVersionSwitchMessage(PlayerMessage.Res(CommonR.string.player_notice_subtitleChangeRestarting))
        // The restart ends this plan now, as any same-title restart does: the
        // undo pill goes before the session stops, so a Restore can't replan
        // the plan the stop is ending and lose its clear.
        bufferingQualityController.onNewAttempt()
        val outgoingSession = retainedOwnedSessionId ?: state.sessionId
        if (!sessionLifecycle.stop(expectedSessionId = outgoingSession)) return
        // This restart finishes the pick whose adoption failed.
        handOffStagedPicks = true
        loadContent(
            contentId = state.contentId,
            preferredFileId = state.mediaFileId,
            versionChosen = lastLoadArgs?.versionChosen == true,
            // The audio the viewer chose on this file, also when it was
            // switched on the player and the UI has not confirmed it yet.
            initialAudioTrackIndex = desiredAudio
                ?.takeIf { it.explicit && it.fileId == state.mediaFileId }
                ?.catalogOrdinal
                ?: state.selectedAudioIndex,
            initialSubtitleTrackIndex = state.catalogSubtitleTracks.catalogSubtitlePosition(
                state.subtitleTracks.getOrNull(state.selectedSubtitleIndex)?.index ?: -1,
            ),
            resumePositionOverride = state.position,
            suppressResumeRewind = true,
            preserveRouteIntent = true,
            room = roomRestartContext(state.position),
        )
        Log.w(TAG, "Subtitle committed-playback adoption failed: $detail")
    }

    /** Select a subtitle track (-1 to disable). */
    fun onSelectSubtitle(index: Int) {
        val state = _uiState.value
        if (index != -1 && index !in state.subtitleTracks.indices) return
        liveSubtitles.dismiss()
        pendingAuthoritativeSubtitleDownloadId = null
        // The viewer chose: a later local track discovery must not auto-select over it.
        localSubtitleState = localSubtitleState?.copy(autoSelectionPending = false)
        val identity = state.subtitleTracks
            .getOrNull(index)
            ?.let(::mobileSubtitleIdentity)
            ?: SubtitleIdentity.Off
        // Staged before the change starts, so its commit finds it.
        chosenSubtitles[state.contentId] = ChosenSubtitle(state.mediaFileId, identity)
        rememberSeriesSubtitleChoice(state, index, identity)
        // The route intent is begun as the pick is staged: a network move in
        // flight publishes its own tracks when it lands, which would clear an
        // intent begun before it.
        picksDuringNetworkMove.applyAfterMove {
            val current = _uiState.value
            routeIntentState.beginSubtitleSelection(
                contentId = current.contentId,
                routeOrdinal = catalogSubtitleRouteOrdinal(current, identity),
                identity = identity,
            )
            mobileSubtitleTransactions.updatePlaybackContext(mobileSubtitleContext(current))
            mobileSubtitleTransactions.select(identity)
        }
    }

    /**
     * A manual pick (a track or Off) applies to the whole series — or the
     * movie — and to the profile's other devices: it is saved on the server,
     * which hands it back as `effective_subtitle_*` on every later load.
     *
     * Saved only once the change commits, so a pick whose request fails or
     * rolls back never becomes a preference; a pick of what already plays has
     * nothing to commit and is saved at once. A download's subtitle rows are
     * its own sidecars, not the server's combined index space, so a pick
     * there is carried within this player but not saved.
     */
    private fun rememberSeriesSubtitleChoice(state: PlayerUiState, index: Int, identity: SubtitleIdentity) {
        // A pick made on a channel is for that play, not for the title in the library.
        if (!writesLibraryState) return
        val key = trackChoiceKey(state) ?: return
        val choice = if (index == -1) {
            org.siloserver.silo.model.playback.SeriesSubtitleChoice.Off
        } else {
            state.subtitleTracks.getOrNull(index)
                ?.let { org.siloserver.silo.model.playback.SeriesSubtitleChoice.of(it) }
                ?: return
        }
        // Carried and saved only once the change commits: a pick that fails
        // to replan or mount is undone, and must not ride the next episode.
        val write = StagedSubtitleWrite(
            contentId = state.contentId,
            key = key,
            choice = choice,
            owner = trackChoiceOwner,
            identity = identity,
            save = !state.isLocalFilePlayback(),
        )
        if (state.pendingSubtitleIdentity == null && identity.playsAs(state.committedSubtitleIdentity)) {
            stagedSubtitleWrite.set(null)
            saveSeriesSubtitle(write)
        } else {
            stagedSubtitleWrite.set(write)
        }
    }

    /**
     * The id a pick in this player is remembered under. Null for an episode
     * whose series is unknown (a download played without metadata): keying it
     * by the episode would save a choice no other episode reads.
     */
    private fun trackChoiceKey(state: PlayerUiState): String? {
        if (state.contentType == "episode" && state.seriesId.isNullOrBlank()) return null
        return org.siloserver.silo.model.playback.seriesTrackChoiceKey(state.seriesId, state.contentId)
    }

    /**
     * A manual audio pick applies to the whole series (or the movie) and the
     * profile's other devices, like a subtitle pick. It is staged here and
     * saved when the track actually plays: confirmed on the player
     * ([commitLocalAudio]) or committed by its replan
     * ([sendCommittedSeriesWrites]), so a switch that never takes is never
     * saved. Only the viewer's own pick: restores and fallbacks go through
     * [selectAudio] without it.
     */
    private fun rememberSeriesAudioChoice(state: PlayerUiState, catalogOrdinal: Int) {
        if (!writesLibraryState) return
        val key = trackChoiceKey(state) ?: return
        // A download that lists the file's own tracks by position describes
        // them differently from the catalog the server matches against.
        if (state.offlineAudioByPosition) return
        val choice = org.siloserver.silo.model.playback.SeriesAudioChoice.of(state.audioTracks, catalogOrdinal) ?: return
        // A pick on a download (at any quality) is carried within this player
        // and kept in its per-file memory, but never becomes the profile's
        // series choice: that would change every device's playback of the
        // series from an offline copy.
        val write = StagedAudioWrite(
            contentId = state.contentId,
            key = key,
            choice = choice,
            owner = trackChoiceOwner,
            catalogOrdinal = catalogOrdinal,
            fileId = state.mediaFileId,
            save = !state.isLocalFilePlayback(),
        )
        stagedAudioWrite.set(write)
    }

    /**
     * What a version switch carries to the target file, by identity: the
     * picks made in this player, else the subtitle that plays now — restored
     * from this device's memory, chosen by Auto, or a pick that could not be
     * described as a series choice. A forced track the viewer didn't pick
     * stays behind: carried, its language would count as wanted, and a file
     * without that forced track would start a full one. Null when there is
     * nothing to carry.
     */
    private fun versionSwitchTrackChoices(state: PlayerUiState): org.siloserver.silo.model.playback.CarriedSeriesTrackChoices? {
        val picks = sessionTrackChoices?.takeIf { it.seriesKey == trackChoiceKey(state) }
        val picked = chosenSubtitles[state.contentId]?.identity?.playsAs(state.committedSubtitleIdentity) == true
        val playingSubtitle = if (state.pendingSubtitleIdentity == null) {
            org.siloserver.silo.model.playback.SeriesSubtitleChoice.of(state.committedSubtitleIdentity, state.subtitleTracks)
                ?.takeUnless { it.trackSignature?.forced == true && !picked }
        } else {
            null
        }
        return org.siloserver.silo.model.playback.CarriedSeriesTrackChoices(
            seriesKey = picks?.seriesKey ?: state.contentId,
            audio = picks?.audio,
            subtitle = picks?.subtitle ?: playingSubtitle,
            contentId = state.contentId,
        ).takeIf { it.audio != null || it.subtitle != null }
    }

    /**
     * A pick waiting for its change to commit. On commit it joins
     * [sessionTrackChoices] and, when [owner] is known and [save] holds, is
     * saved as the series choice.
     */
    private data class StagedSubtitleWrite(
        val contentId: String,
        val key: String,
        val choice: org.siloserver.silo.model.playback.SeriesSubtitleChoice,
        val owner: org.siloserver.silo.network.AuthScopeSnapshot?,
        val identity: SubtitleIdentity,
        val save: Boolean = true,
    )

    private data class StagedAudioWrite(
        val contentId: String,
        val key: String,
        val choice: org.siloserver.silo.model.playback.SeriesAudioChoice,
        val owner: org.siloserver.silo.network.AuthScopeSnapshot?,
        val catalogOrdinal: Int,
        /** The file it was picked on; a replan can commit it on another. */
        val fileId: Int?,
        val save: Boolean = true,
    )

    /**
     * Whether [identity], committed over [rows], is the pick [write] staged:
     * the same identity, or the same track described again — a change that
     * restarted playback (a delivery change, such as a subtitle added to a
     * plan that had none) commits it from the new plan's rows.
     */
    private fun stagedSubtitleCommitted(
        write: StagedSubtitleWrite,
        identity: SubtitleIdentity,
        rows: List<org.siloserver.silo.model.playback.PlayerSubtitleInfo>,
    ): Boolean {
        if (write.identity.playsAs(identity)) return true
        val described = org.siloserver.silo.model.playback.SeriesSubtitleChoice.of(identity, rows) ?: return false
        return described.subtitleMode == write.choice.subtitleMode &&
            described.trackSignature == write.choice.trackSignature
    }

    /**
     * Sends a staged subtitle pick once the item on screen has committed it,
     * whichever path got it there (a local mount, a replan, a restart).
     */
    private fun sendStagedSubtitleIfCommitted(contentId: String, committed: SubtitleIdentity, pending: SubtitleIdentity?, rows: List<org.siloserver.silo.model.playback.PlayerSubtitleInfo>) {
        val write = stagedSubtitleWrite.get() ?: return
        if (pending != null || write.contentId != contentId) return
        if (!stagedSubtitleCommitted(write, committed, rows)) return
        if (stagedSubtitleWrite.compareAndSet(write, null)) saveSeriesSubtitle(write)
    }

    /** Sends the staged picks [committed] made final; each goes out once. */
    private fun sendCommittedSeriesWrites(committed: CommittedSubtitle) {
        stagedSubtitleWrite.get()
            ?.takeIf { it.identity.playsAs(committed.identity) && stagedSubtitleWrite.compareAndSet(it, null) }
            ?.let(::saveSeriesSubtitle)
        if (committed.audioPreferenceSpecified) {
            val state = _uiState.value
            stagedAudioWrite.get()
                ?.takeIf {
                    it.choice.isCommittedAt(
                        committedOrdinal = committed.audioTrackIndex,
                        committedTracks = state.audioTracks,
                        pickedOrdinal = it.catalogOrdinal,
                        sameFile = it.fileId == state.mediaFileId,
                    ) && stagedAudioWrite.compareAndSet(it, null)
                }
                ?.let(::saveSeriesAudio)
        }
    }

    /**
     * Drops staged picks when a new load replaces the playback they were
     * made in, except those for [keepContentId] (null drops all): the restart
     * that finishes a pick whose adoption failed inherits it.
     */
    private fun clearStagedSeriesWrites(keepContentId: String?) {
        stagedSubtitleWrite.updateAndGet { it?.takeIf { write -> write.contentId == keepContentId } }
        stagedAudioWrite.updateAndGet { it?.takeIf { write -> write.contentId == keepContentId } }
    }

    private fun saveSeriesSubtitle(write: StagedSubtitleWrite) {
        sessionTrackChoices = sessionTrackChoices.withPick(write.key, subtitle = write.choice)
        if (!write.save) return
        val owner = write.owner ?: return
        val writer = seriesTrackChoiceWriter ?: return
        viewModelScope.launch { writer.saveSubtitle(write.key, write.choice, owner) }
    }

    private fun saveSeriesAudio(write: StagedAudioWrite) {
        sessionTrackChoices = sessionTrackChoices.withPick(write.key, audio = write.choice)
        if (!write.save) return
        val owner = write.owner ?: return
        val writer = seriesTrackChoiceWriter ?: return
        viewModelScope.launch { writer.saveAudio(write.key, write.choice, owner) }
    }

    internal fun isCurrentSubtitleMount(mount: MobileSubtitleMount?): Boolean =
        mount == _mountedSubtitleMount.value && isCurrentMobileSubtitleMount(
            applied = mount,
            expected = MobileSubtitleMount(_uiState.value.mediaMountGeneration, _uiState.value.subtitleRefreshNonce),
            awaitingGeneration = awaitingMediaMountGeneration,
            loading = positionReportsBlockedForPendingLoad,
        )

    internal fun onPendingSubtitleMountResult(
        mount: MobileSubtitleMount?,
        identity: SubtitleIdentity,
        selected: Boolean,
        snapshotKey: String?,
        settled: Boolean,
    ) {
        if (!isCurrentSubtitleMount(mount)) return
        mobileSubtitleTransactions.reportMountedSelection(
            identity = identity,
            selected = selected,
            snapshotKey = snapshotKey,
            settled = settled,
        )
    }

    /** Select an audio track (may require server-side switch). */
    fun onSelectAudio(index: Int) = selectAudio(index, userInitiated = true)

    private fun selectAudio(index: Int, userInitiated: Boolean) {
        val state = _uiState.value
        val serverIndex = selectedServerAudioTrackIndex(index, state.audioTracks) ?: return
        if (userInitiated) {
            routeIntentState.beginAudioSelection(
                contentId = state.contentId,
                routeOrdinal = index,
                serverIndex = serverIndex,
            )
        }
        // Staged before the switch starts: a track already mounted can be
        // confirmed during setDesiredAudio itself.
        if (userInitiated) rememberSeriesAudioChoice(state, serverIndex)
        setDesiredAudio(serverIndex, explicit = userInitiated)
        // A downloaded file is switched on the player only: there is no
        // server session to replan, and the desired-audio reconcile above
        // already applies the track when the file carries it. Already in the
        // mounted stream: switch it on the player instead of rebuilding the
        // session to deliver audio already being received. A replan is only
        // needed when the track is genuinely absent.
        val switchesLocally = state.isLocalFilePlayback() || mountedAudioFor(
            catalog = state.audioTracks,
            catalogOrdinal = serverIndex,
            mounted = mountedAudio,
            delivery = state.playbackPlan?.delivery,
            planAudioOrdinal = state.playbackPlan?.selectedTracks?.audioIndex,
        ) != null
        if (switchesLocally) return
        picksDuringNetworkMove.applyAfterMove {
            // The intent begun above serves the local paths. Begin it again as
            // the pick is staged: a network move it waited for published its
            // own tracks when it landed, which cleared that one.
            if (userInitiated) {
                routeIntentState.beginAudioSelection(
                    contentId = state.contentId,
                    routeOrdinal = index,
                    serverIndex = serverIndex,
                )
            }
            mobileSubtitleTransactions.updatePlaybackContext(mobileSubtitleContext(_uiState.value))
            mobileSubtitleTransactions.selectAudio(serverIndex)
        }
    }

    // ---- Desired audio ------------------------------------------------------
    //
    // Mirrors TV: one generation-owned intent that every entry point writes,
    // reconciled against each track snapshot by the shared decision.

    private var desiredAudioGeneration = 0L
    private var desiredAudio: DesiredAudio? = null
    private var localAudioAttempt = 0L
    private var mountedAudio: List<MountedAudioTrack> = emptyList()

    private val audioSelectionWatchdog = AudioSelectionWatchdog(
        scope = viewModelScope,
        onExpired = ::onAudioSelectionVerificationExpired,
    )

    private val _pendingLocalAudioSelection = MutableStateFlow<LocalAudioSelection?>(null)

    /** A mounted track PlayerScreen should select directly on the player. */
    val pendingLocalAudioSelection: StateFlow<LocalAudioSelection?> =
        _pendingLocalAudioSelection.asStateFlow()

    private fun setDesiredAudio(catalogOrdinal: Int, explicit: Boolean) {
        audioSelectionWatchdog.reset()
        desiredAudioGeneration += 1
        localAudioAttemptCount = 0
        val state = _uiState.value
        desiredAudio = DesiredAudio(
            generation = desiredAudioGeneration,
            catalogOrdinal = catalogOrdinal,
            explicit = explicit,
            fileId = state.mediaFileId,
        )
        _pendingLocalAudioSelection.value = null
        reconcileDesiredAudio(mountedAudio, selectedMountedAudioOrdinal)
    }

    private var selectedMountedAudioOrdinal: Int? = null

    /** Called by PlayerScreen on every Media3 track snapshot. */
    fun onMountedAudioChanged(mounted: List<MountedAudioTrack>, selectedOrdinal: Int?) {
        mountedAudio = mounted
        selectedMountedAudioOrdinal = selectedOrdinal
        reconcileDesiredAudio(mounted, selectedOrdinal)
    }

    private fun reconcileDesiredAudio(mounted: List<MountedAudioTrack>, selectedOrdinal: Int?) {
        val desired = desiredAudio ?: return
        val state = _uiState.value
        val requiresMountedIdentity = state.playbackPlan?.delivery == PlaybackDelivery.ORIGINAL_HTTP
        when (
            val action = reconcileDesiredAudioAction(
                desired = desired,
                activeFileId = state.mediaFileId,
                catalog = state.audioTracks,
                mounted = mounted,
                selectedOrdinal = selectedOrdinal,
                planAudioOrdinal = state.playbackPlan?.selectedTracks?.audioIndex,
                requiresMountedIdentity = requiresMountedIdentity,
                positionalCatalog = state.offlineAudioByPosition,
                delivery = state.playbackPlan?.delivery,
            )
        ) {
            AudioReconcileAction.None -> armOriginalAudioSelectionVerification(
                desired = desired,
                state = state,
                mounted = mounted,
                action = action,
            )

            AudioReconcileAction.DropForeignFile -> {
                audioSelectionWatchdog.reset()
                desiredAudio = null
                _pendingLocalAudioSelection.value = null
            }

            AudioReconcileAction.Confirm -> {
                audioSelectionWatchdog.resolve(desired.generation)
                _pendingLocalAudioSelection.value = null
                if (!desired.confirmed) {
                    desiredAudio = desired.copy(confirmed = true)
                    commitLocalAudio(desired)
                    // The new track is mounted and selected: only now can its
                    // output path (PCM or passthrough) be measured for rate support.
                    if (inRoom) _roomAudioTrackChanges.tryEmit(Unit)
                }
            }

            is AudioReconcileAction.Apply -> {
                val verificationArmed = armOriginalAudioSelectionVerification(
                    desired = desired,
                    state = state,
                    mounted = mounted,
                    action = action,
                )
                // The original-file watchdog covers a plan that promised this
                // exact source row. Other deliveries, and a newly requested row
                // that differs from the current plan, still need the bounded
                // fallback: AudioTrackManager can silently ignore an override
                // after its group disappears.
                if (
                    !verificationArmed &&
                    localAudioAttemptsFor(desired.generation) >= MAX_LOCAL_AUDIO_ATTEMPTS
                ) {
                    _pendingLocalAudioSelection.value = null
                    // A downloaded file has no server plan to change; the
                    // player's own tracks are all there is.
                    if (!state.isLocalFilePlayback()) replanForDesiredAudio(desired)
                    return
                }
                localAudioAttempt += 1
                localAudioAttemptGeneration = desired.generation
                localAudioAttemptCount += 1
                if (desired.confirmed) desiredAudio = desired.copy(confirmed = false)
                _pendingLocalAudioSelection.value = LocalAudioSelection(
                    generation = desired.generation,
                    catalogOrdinal = desired.catalogOrdinal,
                    targetOrdinal = action.targetOrdinal,
                    attempt = localAudioAttempt,
                )
            }
        }
    }

    private fun armOriginalAudioSelectionVerification(
        desired: DesiredAudio,
        state: PlayerUiState,
        mounted: List<MountedAudioTrack>,
        action: AudioReconcileAction,
    ): Boolean {
        val shouldVerify = shouldVerifyOriginalAudioSelection(
            desired = desired,
            delivery = state.playbackPlan?.delivery,
            planAudioOrdinal = state.playbackPlan?.selectedTracks?.audioIndex,
            mounted = mounted,
            action = action,
        )
        if (shouldVerify) {
            audioSelectionWatchdog.arm(desired.generation)
        } else {
            audioSelectionWatchdog.resolve(desired.generation)
        }
        return shouldVerify
    }

    private fun onAudioSelectionVerificationExpired(generation: Long) {
        val desired = desiredAudio?.takeIf { it.generation == generation } ?: return
        val state = _uiState.value
        val action = reconcileDesiredAudioAction(
            desired = desired,
            activeFileId = state.mediaFileId,
            catalog = state.audioTracks,
            mounted = mountedAudio,
            selectedOrdinal = selectedMountedAudioOrdinal,
            planAudioOrdinal = state.playbackPlan?.selectedTracks?.audioIndex,
            requiresMountedIdentity = true,
        )
        if (
            !shouldVerifyOriginalAudioSelection(
                desired = desired,
                delivery = state.playbackPlan?.delivery,
                planAudioOrdinal = state.playbackPlan?.selectedTracks?.audioIndex,
                mounted = mountedAudio,
                action = action,
            )
        ) {
            audioSelectionWatchdog.resolve(generation)
            if (action == AudioReconcileAction.Confirm) {
                reconcileDesiredAudio(mountedAudio, selectedMountedAudioOrdinal)
            }
            return
        }

        _pendingLocalAudioSelection.value = null
        startProtocolV3Replan(
            classification = AUDIO_TRACK_SELECTION_FAILED_CLASSIFICATION,
            notice = "The requested source audio track could not be mounted and selected.",
            state = state,
            audioTrackIndexOverride = desired.catalogOrdinal,
        )
    }

    /**
     * Publishes a locally-applied switch as committed state.
     *
     * A replan commit reaches all of this through
     * [applyMobileSubtitleSnapshot]; the local path bypasses the transaction
     * entirely, so without this the picker keeps the old checkmark, route
     * redelivery reports the old ordinal, and a later recovery, Cast handoff or
     * subtitle transaction starts from stale audio.
     */
    private fun commitLocalAudio(desired: DesiredAudio) {
        _uiState.update { it.copy(selectedAudioIndex = desired.catalogOrdinal) }
        val state = _uiState.value
        routeIntentState.applyCommittedTracks(
            contentId = state.contentId,
            committedAudioServerIndex = desired.catalogOrdinal,
            committedSubtitleIdentity = state.committedSubtitleIdentity,
            transactionFailed = false,
            transactionActive = mobileSubtitleTransactions.hasActiveTransaction,
        )
        // The reducer's committed audio is what the next subtitle transaction
        // stages and what teardown persists, so it has to move too -- updating
        // the context alone left it stale and the choice got undone.
        mobileSubtitleTransactions.commitLocallyAppliedAudio(desired.catalogOrdinal)
        if (desired.explicit) persistDesiredAudio(desired.catalogOrdinal)
        // The viewer's pick is playing on the player: now it is saved.
        if (desired.explicit) {
            stagedAudioWrite.get()
                ?.takeIf {
                    it.catalogOrdinal == desired.catalogOrdinal && it.contentId == state.contentId &&
                        stagedAudioWrite.compareAndSet(it, null)
                }
                ?.let(::saveSeriesAudio)
        }
    }

    private var localAudioAttemptGeneration = 0L
    private var localAudioAttemptCount = 0

    private fun localAudioAttemptsFor(generation: Long): Int =
        if (localAudioAttemptGeneration == generation) localAudioAttemptCount else 0

    /** The local switch is not taking; let the server materialize the track. */
    private fun replanForDesiredAudio(desired: DesiredAudio) {
        val state = _uiState.value
        mobileSubtitleTransactions.updatePlaybackContext(mobileSubtitleContext(state))
        mobileSubtitleTransactions.selectAudio(desired.catalogOrdinal)
    }

    private fun persistDesiredAudio(catalogOrdinal: Int) {
        // An audio pick on a channel is for that play; the file's remembered
        // tracks stay as the library left them.
        if (!writesLibraryState) return
        val state = _uiState.value
        // A prepared download's rows describe its own re-encoded tracks, whose
        // fingerprints would not match the source's tracks online.
        if (state.offlineAudioByPosition) return
        val context = mobileSubtitleContext(state)
        val scope = finalPositionScope ?: return
        viewModelScope.launch {
            runCatching {
                userItemStatePort.recordTrackSelection(
                    scope = scope,
                    contentId = context.contentId,
                    fileId = context.mediaFileId,
                    audioUpdate = mobileAudioTrackPersistenceUpdate(
                        committedAudioTrackIndex = catalogOrdinal,
                        audioTracks = context.audioTracks,
                        originalDownload = state.isLocalFilePlayback(),
                    ),
                    // Untouched: this path changed audio only.
                    subtitleUpdate = TrackSelectionFingerprintUpdate.Preserve,
                )
            }
        }
    }

    // ---- Subtitle suite: search / download / AI translate -----------------------

    fun onTracksSheetOpened() {
        // Opening re-reads sync state so a job that finished meanwhile shows.
        subtitleSync.reload()
        refreshSubtitleTools()
    }

    fun refreshSubtitleTools() {
        // Search needs a live session; downloaded playback never shows it.
        if (_uiState.value.sessionId != null && _uiState.value.mediaFileId != null) refreshSubtitleProviderStatus()
        if (_subtitleTools.value.aiStatus != null || aiStatusJob?.isActive == true) return
        aiStatusJob = viewModelScope.launch {
            val result = withTimeoutOrNull(SUBTITLE_PROVIDER_STATUS_TIMEOUT_MS) { subtitlesRepository.aiStatus() }
            if (result is ApiResult.Success) _subtitleTools.update { it.copy(aiStatus = result.data) }
        }
    }

    private var subtitleProviderStatusGeneration = 0L

    /**
     * Re-reads whether the server has a subtitle provider on every panel open,
     * so a provider an administrator added or removed shows or hides
     * "Find more" without restarting playback.
     */
    private fun refreshSubtitleProviderStatus() {
        // Reopening the panel can start a probe while an older one is still
        // pending; only the newest answer is applied.
        val generation = ++subtitleProviderStatusGeneration
        viewModelScope.launch {
            val result = withTimeoutOrNull(SUBTITLE_PROVIDER_STATUS_TIMEOUT_MS) { subtitlesRepository.providerStatus() }
            if (generation != subtitleProviderStatusGeneration) return@launch
            _subtitleTools.update {
                it.copy(providerSearchAvailable = subtitleSearchAvailabilityAfter(result, it.providerSearchAvailable))
            }
        }
    }

    /** Provider search for the active version's media file. */
    fun searchSubtitles(language: String) {
        // A downloaded subtitle is added to the library file for every later play.
        if (!writesLibraryState) return
        val mediaFileId = _uiState.value.mediaFileId ?: return
        searchJob?.cancel()
        _subtitleTools.update {
            it.searchOwnedBy(mediaFileId).copy(
                searchFileId = mediaFileId,
                searchLoading = true,
                searchAttempted = true,
                searchError = null,
                searchResults = emptyList(),
                searchWarnings = emptyList(),
            )
        }
        searchJob = viewModelScope.launch {
            val request = SubtitleSearchRequest(mediaFileId = mediaFileId, languages = listOf(language))
            when (val r = subtitlesRepository.search(request)) {
                is ApiResult.Success -> _subtitleTools.update {
                    it.copy(
                        searchLoading = false,
                        searchResults = r.data.results,
                        searchWarnings = r.data.warnings,
                    )
                }
                // A provider removed after the panel opened arrives as a plain
                // server error — surface its text verbatim.
                is ApiResult.Error, is ApiResult.NetworkError -> _subtitleTools.update {
                    it.copy(searchLoading = false, searchError = r.subtitleToolsError(CommonR.string.player_subtitleTools_searchFailed))
                }
            }
        }
    }

    /** Download a search result; on success merge + auto-select the new track. */
    private var subtitleDownloadGeneration = 0L

    fun downloadSubtitle(result: SubtitleResult) {
        if (!writesLibraryState) return
        val mediaFileId = _uiState.value.mediaFileId ?: return
        val sessionId = _uiState.value.sessionId
        // A result found for another file must never be stored on this one,
        // including a row still on screen after a new search cleared it.
        val tools = _subtitleTools.value
        if (tools.searchFileId != mediaFileId || result !in tools.searchResults) return
        if (_subtitleTools.value.downloadingKey != null) return
        val key = "${result.provider}:${result.id}"
        _subtitleTools.update { it.copy(downloadingKey = key, searchError = null) }
        val generation = ++subtitleDownloadGeneration
        viewModelScope.launch {
            val request = SubtitleDownloadRequest(
                mediaFileId = mediaFileId,
                provider = result.provider,
                subtitleId = result.id,
                language = result.language,
                releaseName = result.releaseName,
                format = result.format,
                score = result.score,
                hearingImpaired = result.hearingImpaired,
            )
            val r = subtitlesRepository.download(request)
            if (generation != subtitleDownloadGeneration || _uiState.value.mediaFileId != mediaFileId || _uiState.value.sessionId != sessionId) return@launch
            when (r) {
                is ApiResult.Success -> {
                    // Follows the automatic sync the server starts for a new download.
                    subtitleSync.remember(r.data.subtitle)
                    liveSubtitles.dismiss()
                    doRefreshSubtitles(autoSelectSubtitleId = r.data.subtitle.id)
                    if (generation != subtitleDownloadGeneration || _uiState.value.mediaFileId != mediaFileId || _uiState.value.sessionId != sessionId) return@launch
                    _subtitleTools.update { it.copy(downloadingKey = null, downloadCompleted = true) }
                }
                is ApiResult.Error, is ApiResult.NetworkError -> _subtitleTools.update {
                    it.copy(downloadingKey = null, searchError = r.subtitleToolsError(CommonR.string.player_subtitleTools_downloadFailed))
                }
            }
        }
    }

    /**
     * Web-parity track refresh (usePlaybackSession.ts refreshSubtitles): the
     * playback session is NOT restarted. We refetch the downloaded-subtitles
     * list, merge it into subtitleTracks via the shared pure helper, bump
     * subtitleRefreshNonce so PlayerScreen rebuilds the MediaItem in place,
     * and select the new track when [autoSelectSubtitleId] matches.
     */
    fun refreshSubtitles(autoSelectSubtitleId: Int? = null) {
        viewModelScope.launch { doRefreshSubtitles(autoSelectSubtitleId) }
    }

    /** Applies the exact inventory row minted by the V3 server. */
    fun applySubtitleReady(update: PlaybackSubtitleReady) {
        val state = _uiState.value
        val sessionId = state.sessionId ?: return
        if (update.sessionId != null && update.sessionId != sessionId) return
        if (update.mediaFileId != null && update.mediaFileId != state.mediaFileId) return
        val merged = applyAuthoritativeSubtitleReadyTrack(state.subtitleTracks, update)
        if (merged == null) {
            startProtocolV3Replan(
                classification = "subtitle_inventory_changed",
                notice = "Subtitle inventory changed. Refreshing playback metadata.",
                state = state,
            )
            return
        }
        mobileSubtitleTransactions.updatePlaybackContext(mobileSubtitleContext(state))
        val owner = mobileSubtitleTransactions.beginRefresh()
        if (!mobileSubtitleTransactions.ownsRefresh(owner)) return
        _uiState.update {
            it.copy(
                subtitleTracks = merged,
                subtitleRefreshNonce = it.subtitleRefreshNonce + 1,
            )
        }
        mobileSubtitleTransactions.updatePlaybackContext(mobileSubtitleContext(_uiState.value))
        val subtitleId = update.subtitleId
        val added = update.track?.trackId?.let { trackId ->
            merged.singleOrNull { it.serverTrackId == trackId }
        }
        if (subtitleId != null && added != null) {
            authoritativeSubtitleReadyRows[sessionId to subtitleId] = added
        }
        if (subtitleId != null && pendingAuthoritativeSubtitleDownloadId == subtitleId) {
            val selected = added
                ?.let(::mobileSubtitleIdentity)
                ?.let { selectAddedSubtitle(owner, it) }
                ?: false
            if (selected) pendingAuthoritativeSubtitleDownloadId = null
        }
    }

    /**
     * The server retimed a subtitle of the file, stored or a sidecar (a sync,
     * or a timing set or reset). The sync controller re-reads it and reports
     * the change through [onSubtitleSyncTimingChanged].
     */
    fun applySubtitleTimingChanged(update: PlaybackSubtitleTimingChanged) {
        val state = _uiState.value
        val sessionId = state.sessionId ?: return
        if (update.sessionId != null && update.sessionId != sessionId) return
        if (update.mediaFileId != null && update.mediaFileId != state.mediaFileId) return
        val key = update.syncKey ?: update.subtitleId?.let(SubtitleSyncState::storedKey) ?: return
        subtitleSync.timingChanged(key)
    }

    /** A step of a sync job of the file (realtime): progress, then the outcome. */
    fun applySubtitleSyncUpdated(update: PlaybackSubtitleSyncUpdated?) {
        update ?: return
        val state = _uiState.value
        val sessionId = state.sessionId ?: return
        if (update.sessionId != null && update.sessionId != sessionId) return
        if (update.mediaFileId != null && update.mediaFileId != state.mediaFileId) return
        subtitleSync.syncUpdated(update)
    }

    /**
     * A syncable subtitle's timing changed. Media3 keeps the cues it already
     * parsed, so when that subtitle is the mounted sidecar, remount the same
     * item at the same position to fetch it again. Its cue revision tells the
     * sync feedback when the new cues show.
     */
    private fun onSubtitleSyncTimingChanged(key: String) {
        _uiState.update { state ->
            val mounted = state.sessionId != null && subtitlesForVideoMediaMount(
                subtitles = state.subtitleTracks,
                playbackPlan = state.playbackPlan,
                subtitleIdentity = state.localSubtitleMountIdentity ?: state.committedSubtitleIdentity,
            ).includesSyncKey(key)
            state.copy(
                subtitleCueRevisions = state.subtitleCueRevisions + (key to (state.subtitleCueRevisions[key] ?: 0) + 1),
                subtitleRefreshNonce = if (mounted) state.subtitleRefreshNonce + 1 else state.subtitleRefreshNonce,
            )
        }
    }

    private suspend fun doRefreshSubtitles(autoSelectSubtitleId: Int?) {
        val state = _uiState.value
        val mediaFileId = state.mediaFileId ?: return
        // Inert without a remote session (offline/local playback has no
        // session-scoped subtitle URLs to merge into).
        val sessionId = state.sessionId ?: return
        if (state.playbackPlan != null) {
            if (autoSelectSubtitleId != null) pendingAuthoritativeSubtitleDownloadId = autoSelectSubtitleId
            val readyRow = autoSelectSubtitleId?.let { id ->
                authoritativeSubtitleReadyRows[sessionId to id]
            }
            if (readyRow != null) {
                mobileSubtitleTransactions.updatePlaybackContext(mobileSubtitleContext(state))
                val owner = mobileSubtitleTransactions.beginRefresh()
                if (selectAddedSubtitle(owner, mobileSubtitleIdentity(readyRow))) {
                    pendingAuthoritativeSubtitleDownloadId = null
                }
            }
            return
        }
        mobileSubtitleTransactions.updatePlaybackContext(mobileSubtitleContext(state))
        val owner = mobileSubtitleTransactions.beginRefresh()
        val downloaded = when (val r = subtitlesRepository.list(mediaFileId)) {
            is ApiResult.Success -> r.data.subtitles
            else -> return // best effort — refresh failure must not disrupt playback (web parity)
        }
        if (downloaded.isEmpty()) return
        mobileSubtitleTransactions.updatePlaybackContext(mobileSubtitleContext(_uiState.value))
        if (!mobileSubtitleTransactions.ownsRefresh(owner)) return
        val current = _uiState.value
        val merged = mergeDownloadedSubtitles(
            existing = current.subtitleTracks,
            downloaded = downloaded,
            sessionId = sessionId,
        )
        val autoIndex = autoSelectSubtitleId?.let { id -> downloadedTrackIndex(merged, downloaded, id) }
        _uiState.update {
            it.copy(
                subtitleTracks = merged,
                subtitleRefreshNonce = it.subtitleRefreshNonce + 1,
            )
        }
        mobileSubtitleTransactions.updatePlaybackContext(mobileSubtitleContext(_uiState.value))
        autoIndex
            ?.let(merged::getOrNull)
            ?.let(::mobileSubtitleIdentity)
            ?.let { identity -> selectAddedSubtitle(owner, identity) }
    }

    /** Turns on a subtitle the viewer just added, which counts as their pick. */
    private fun selectAddedSubtitle(owner: MobileSubtitleRefreshOwner, identity: SubtitleIdentity): Boolean {
        val state = _uiState.value
        chosenSubtitles[state.contentId] = ChosenSubtitle(state.mediaFileId, identity)
        return mobileSubtitleTransactions.selectFromRefresh(owner, identity)
    }

    private var aiQuotaRevision = 0L

    /** Refresh the transcription quota; non-limited / failed lookups hide the counter (web parity). */
    fun refreshAiQuota() {
        val revision = ++aiQuotaRevision
        viewModelScope.launch {
            val owner = subtitlesRepository.captureJobAuthority() ?: return@launch
            val quota = when (val r = subtitlesRepository.aiQuota()) {
                is ApiResult.Success -> r.data.takeIf { it.limited }
                else -> null
            }
            val now = subtitlesRepository.captureJobAuthority()
            if (revision != aiQuotaRevision) return@launch
            if (owner.isSameIdentityAs(now) && owner.profileId == now?.profileId && owner.profileToken == now?.profileToken)
                _subtitleTools.update { it.copy(quota = quota) }
        }
    }

    /**
     * Start an AI job and poll it to a terminal state. Android passes the
     * current playhead as start_position and the playback session as
     * session_id, so the server streams the lines as it makes them
     * ([liveSubtitles]); polling decides how the job ends. The job belongs to
     * the media file, so a replan that changes the session keeps it.
     */
    private var aiPlaybackGeneration = 0L
    private var playIntentRevision: Long
        get() = playIntents.value
        set(value) { playIntents.value = value }

    /** Chromecast is playing instead of this phone, whose own player then stays paused whatever it loads. */
    internal var castOwnsPlayback = false

    /** Starts this phone's playback again after [handOffToCast] ended it. */
    private var loadAfterCast: LoadArgs? = null

    /**
     * Whether [state] plays [fileId] from a session of this phone's own that
     * [handOffToCast] can end. A Live TV channel plays on this phone only, also
     * while a receiver has the same file.
     */
    internal fun canHandOffToCast(state: PlayerUiState, fileId: Int): Boolean =
        !inRoom && !isChannelPlayback && state.sessionId != null && state.mediaFileId == fileId && !state.isLoading &&
            state.error == null && !state.showUpNext && !state.isNextUpTransitioning

    /**
     * The receiver has loaded [fileId], so this phone's own session for it
     * ends: left open, it stays paused on the server beside the receiver's.
     * The title and its tracks stay on screen for [resumeAfterCast]. Returns
     * whether the stream here is over.
     */
    internal fun handOffToCast(fileId: Int): Boolean {
        val state = _uiState.value
        val args = lastLoadArgs ?: return false
        val sessionId = ownedSessionId
        if (sessionId == null || exitPrepared.get() || !canHandOffToCast(state, fileId)) return false
        // Reads what is playing, so before anything below is reset.
        val again = args.retrying(state)
        // A replan can have left the file first asked for. The track numbers
        // asked for belong to that file: take the audio that plays now, and
        // leave the subtitle to the choice [retrying] carries by identity.
        loadAfterCast = if (fileId == args.preferredFileId) {
            again
        } else {
            again.copy(
                preferredFileId = fileId,
                initialAudioTrackIndex = desiredAudio?.takeIf { it.explicit && it.fileId == fileId }?.catalogOrdinal
                    ?: state.selectedAudioIndex.takeIf { it in state.audioTracks.indices },
                initialSubtitleTrackIndex = null,
            )
        }
        submitFinalPosition()
        bufferingQualityController.onNewAttempt()
        loadOwners.invalidate()
        loadJob?.cancel()
        loadJob = null
        mobileSubtitleTransactions.invalidate()
        resetPlaybackRecoveryState()
        retainedOwnedSessionId = null
        _uiState.update {
            it.copy(
                sessionId = null,
                playMethod = null,
                playbackPlan = null,
                delivery = null,
                streamUrl = null,
                isBuffering = false,
                isPlaying = false,
                isPaused = true,
            )
        }
        // Outlives this screen, which the viewer may close while casting.
        sessionLifecycle.stopAsync(expectedSessionId = sessionId)
        return true
    }

    /**
     * Casting ended: plays on here from [positionSeconds], where the receiver
     * was, in a new session. False when this phone still has its own.
     */
    internal fun resumeAfterCast(positionSeconds: Double): Boolean {
        val args = loadAfterCast ?: return false
        if (exitPrepared.get()) return false
        playIntentRevision++
        // Retry goes on from the position on screen, should this start be refused.
        if (positionSeconds > 0.0) _uiState.update { it.copy(position = positionSeconds) }
        replayLoad(
            args.copy(
                resumePositionOverride = positionSeconds.takeIf { it > 0.0 } ?: args.resumePositionOverride,
                suppressResumeRewind = true,
            ),
            force = false,
            preservePaused = false,
        )
        return true
    }
    private var aiCreationInFlight = false
    private var aiCancelOwner: Pair<Long, org.siloserver.silo.network.AuthScopeSnapshot>? = null

    fun startAiJob(kind: String, sourceIndex: Int, sourceLanguage: String, targetLanguage: String) {
        // A generated subtitle is added to the library file as well.
        if (!writesLibraryState) return
        val state = _uiState.value
        val mediaFileId = state.mediaFileId ?: return
        if (aiCreationInFlight || _subtitleTools.value.activeJob != null || _subtitleTools.value.translateSubmitting) return
        aiCreationInFlight = true
        _subtitleTools.update { it.copy(translateSubmitting = true, translateError = null) }
        aiJobHandle?.cancel()
        aiJobHandle = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            val owner = subtitlesRepository.captureJobAuthority() ?: run {
                _subtitleTools.update { it.copy(translateSubmitting = false, translateError = PlayerMessage.Res(CommonR.string.player_subtitleTools_signInRequired)) }
                return@launch
            }
            fun samePlayback() = _uiState.value.mediaFileId == mediaFileId
            suspend fun ownsRequest(): Boolean {
                val now = subtitlesRepository.captureJobAuthority()
                return samePlayback() && owner.isSameIdentityAs(now) && owner.profileId == now?.profileId && owner.profileToken == now?.profileToken
            }
            if (!ownsRequest()) return@launch
            liveSubtitles.begin(mediaFileId)
            val result = subtitlesRepository.translate(
                SubtitleTranslateRequest(
                    mediaFileId = mediaFileId,
                    kind = kind,
                    sourceIndex = sourceIndex,
                    sourceLanguage = sourceLanguage.ifBlank { null },
                    targetLanguage = targetLanguage.ifBlank { null },
                    startPosition = state.position,
                    sessionId = state.sessionId,
                ),
                owner,
            )
            if (!ownsRequest()) return@launch liveSubtitles.ended()
            when (result) {
                is ApiResult.Success -> {
                    val job = result.data.job
                    val note = PlayerMessage.Res(CommonR.string.player_subtitleTools_processingInBackground)
                        .takeIf { !result.data.liveDeliveryAttached && job.progressMessage.isBlank() }
                    aiCancelOwner = job.id to owner
                    liveSubtitles.accepted(job.id, live = result.data.liveDeliveryAttached)
                    _subtitleTools.update { it.copy(translateSubmitting = false, activeJob = job, activeJobNote = note) }
                    val outcome = subtitlesRepository.pollJob(job.id, expectedScope = owner) { update ->
                        if (samePlayback()) _subtitleTools.update { it.copy(activeJob = update, activeJobNote = null) }
                    }
                    if (!ownsRequest()) return@launch liveSubtitles.ended()
                    // The server may give this job's allowance back while the sheet is open.
                    val transcribes = kind == SubtitleAiJobKind.Transcribe || kind == SubtitleAiJobKind.TranscribeTranslate
                    if (transcribes && outcome !is SubtitlesRepository.SubtitleJobOutcome.Completed) refreshAiQuota()
                    when (outcome) {
                        is SubtitlesRepository.SubtitleJobOutcome.Completed -> {
                            selectFinishedAiSubtitle(outcome.resultSubtitleId)
                            if (ownsRequest()) _subtitleTools.update { it.copy(activeJob = null, activeJobNote = null, completedJobs = it.completedJobs + 1) }
                        }
                        is SubtitlesRepository.SubtitleJobOutcome.Failed -> {
                            val interrupted = liveSubtitles.state.value.track != null
                            liveSubtitles.ended()
                            val message = outcome.message?.let(PlayerMessage::Raw) ?: PlayerMessage.Res(
                                if (interrupted) CommonR.string.player_liveSubtitles_interrupted
                                else CommonR.string.player_subtitleTools_jobFailed,
                            )
                            _subtitleTools.update { it.copy(activeJob = null, activeJobNote = null, translateError = message) }
                            _aiJobFailure.value = AiJobFailure(++aiJobFailureCounter, message)
                        }
                        SubtitlesRepository.SubtitleJobOutcome.Cancelled -> {
                            liveSubtitles.ended()
                            _subtitleTools.update { it.copy(activeJob = null, activeJobNote = null) }
                        }
                    }
                }
                is ApiResult.Error -> {
                    liveSubtitles.ended()
                    // 429 = quota exhausted while our counter was stale — refresh
                    // so the banner and disabled button match the error shown.
                    if (result.code == 429) refreshAiQuota()
                    _subtitleTools.update {
                        it.copy(translateSubmitting = false, translateError = result.subtitleToolsError(CommonR.string.player_subtitleTools_startFailed))
                    }
                }
                is ApiResult.NetworkError -> {
                    liveSubtitles.ended()
                    _subtitleTools.update {
                        it.copy(translateSubmitting = false, translateError = result.subtitleToolsError(CommonR.string.player_subtitleTools_startFailed))
                    }
                }
            }
        }.also { job -> job.invokeOnCompletion { aiCreationInFlight = false } }
    }

    /** Selects the stored subtitle unless the viewer chose another meanwhile; its live lines stay until it is on. */
    private suspend fun selectFinishedAiSubtitle(subtitleId: Int?) {
        val before = _uiState.value.committedSubtitleIdentity
        val select = liveSubtitles.finished()
        doRefreshSubtitles(autoSelectSubtitleId = subtitleId.takeIf { select })
        if (!select) return
        viewModelScope.launch {
            withTimeoutOrNull(LiveSubtitleCoordinator.HANDOVER_TIMEOUT_MS) {
                _uiState.first { it.committedSubtitleIdentity != before }
                liveSubtitles.handedOver()
            }
        }
    }

    /**
     * A new load leaves the job to the server, which lists the subtitle once it
     * is stored. Returns whether the player was paused only for its first lines.
     */
    private fun forgetAiJob(): Boolean {
        aiJobHandle?.cancel()
        val pausedForLines = liveSubtitles.reset()
        _subtitleTools.update {
            it.copy(translateSubmitting = false, translateError = null, activeJob = null, activeJobNote = null)
        }
        return pausedForLines
    }

    fun applySubtitleTranslation(event: PlaybackSubtitleTranslation) = liveSubtitles.onEvent(event)

    /** Cancel the in-flight AI job server-side; the poll loop then sees the terminal cancelled status. */
    fun cancelAiJob() {
        val job = _subtitleTools.value.activeJob ?: return
        val owner = aiCancelOwner?.takeIf { it.first == job.id }?.second ?: return
        liveSubtitles.ended()
        viewModelScope.launch { subtitlesRepository.cancelJob(job.id, owner) }
    }

    /** Search sheet dismissed — clear transient search state (results survive reopen). */
    fun onSearchSheetClosed() {
        subtitleDownloadGeneration++
        searchJob?.cancel()
        _subtitleTools.update {
            it.copy(searchLoading = false, downloadingKey = null, downloadCompleted = false, searchError = null)
        }
    }

    /** Translate sheet dismissed — clear transient state. A running job keeps polling in the background. */
    fun onTranslateSheetClosed() {
        _subtitleTools.update {
            it.copy(translateSubmitting = false, translateError = null)
        }
    }

    /** Resolve Skip or Undo. The screen routes the target to the active player, group or room. */
    fun selectIntroPromptTarget(): Double? = introAutoSkipController.select()

    /**
     * System back while the intro pill is showing: take it down and resolve the
     * intro without moving playback. True when a pill was actually dismissed,
     * so the caller consumes the press only then.
     */
    fun onDismissIntroPrompt(): Boolean = introAutoSkipController.dismiss()

    /**
     * The recap or credits pill's Select: resolves the range and returns where
     * to go (its end), or null when no pill is showing. The screen performs
     * the seek, as a room seek in a Watch Party.
     */
    fun selectSegmentPromptTarget(): Double? = segmentSkipController.select()

    /** Back while the timed recap or credits pill shows; true when it was taken. */
    fun onDismissSegmentPrompt(): Boolean = segmentSkipController.dismiss()

    // ---- F2 next-episode auto-advance + pass-out protection ----

    /**
     * Resolve the next episode for this item (no-op for movies). Pools the
     * current season's episodes plus the next REGULAR season's (specials
     * excluded) and finds the immediate next via [nextEpisodeAfter]. The current
     * season must load (a partial failure must not skip the rest of it).
     */
    /**
     * Populates the Next-Up screen's On Deck carousel (iOS
     * `loadNextUpOnDeckItems` parity): home continue-watching pools, minus
     * the current item and anything from the same series, deduped, capped at
     * 12, and dropped when no 16:9 art exists.
     */
    private var onDeckGeneration = 0L

    private fun loadOnDeckItems() {
        val run = ++onDeckGeneration
        val repository = sectionRepository ?: return
        val forContentId = _uiState.value.contentId
        val currentSeriesId = _uiState.value.seriesId
        val sessionId = _uiState.value.sessionId
        _uiState.update { it.copy(onDeckItems = emptyList()) }
        fun stillCurrent() = run == onDeckGeneration && _uiState.value.contentId == forContentId && _uiState.value.sessionId == sessionId
        viewModelScope.launch {
            val owner = repository.captureHomeAuthority() ?: return@launch
            repository.loadScopedHomeSections(owner, ::stillCurrent) { sections ->
                val pool = sections.toOnDeckItems(forContentId, currentSeriesId)
                _uiState.update {
                    if (!stillCurrent()) it else it.copy(onDeckItems = pool)
                }
            }
        }
    }

    /** On Deck tap — an explicit choice: reset the pass-out streak and load
     *  the picked item in place (resuming its saved position, iOS parity). */
    fun playOnDeckItemNow(contentId: String) {
        // Only the room chooses what a Watch Party plays.
        if (inRoom) return
        autoPlayGuard.recordUserAction()
        upNextCountdownJob?.cancel()
        upNextCountdownJob = null
        // An On Deck item is outside the shuffle: playback leaves it, but the
        // shuffle stays on the server for another device to continue. An
        // advance, part change, or Pick Another still running must not move
        // the shuffle or load over the On Deck item.
        shuffleAdvanceJob?.cancel()
        shufflePickJob?.cancel()
        shufflePlayback = null
        // Nor may a next item that is still starting, or its time limit.
        nextUpTransitionGate.cancel()
        upNextReturn = null
        upNextDeadlineJob?.cancel()
        _uiState.update {
            it.copy(showUpNext = false, isNextUpTransitioning = false, upNextCountdownSeconds = null, shuffle = null)
        }
        viewModelScope.launch {
            val outgoingSession = retainedOwnedSessionId ?: _uiState.value.sessionId
            if (!sessionLifecycle.stop(expectedSessionId = outgoingSession)) return@launch
            isShufflePick = false
            loadContent(contentId = contentId, libraryId = null, playIntent = true)
        }
    }

    private fun resolveNextEpisode() {
        if (shufflePlayback != null) {
            resolveShuffleNext()
            return
        }
        val state = _uiState.value
        val seriesId = state.seriesId ?: return
        val curSeason = state.seasonNumber ?: return
        val curEpisode = state.episodeNumber ?: return
        // The episode this resolve is for — guards against a stale result from a
        // previous episode landing after an in-place reload swapped the content.
        val forContentId = state.contentId
        resolveNextEpisodeJob?.cancel()
        _uiState.update { it.copy(nextUpLookup = NextUpLookup.Loading) }
        resolveNextEpisodeJob = viewModelScope.launch {
            val answer = lookUpEpisodeAfter(seriesId, curSeason, curEpisode)
            val next = (answer as? ApiResult.Success)?.data
            if (next == null) {
                val lookup = if (answer is ApiResult.Success) NextUpLookup.Nothing else NextUpLookup.Failed
                _uiState.update { if (it.contentId != forContentId) it else it.copy(nextUpLookup = lookup) }
                return@launch
            }
            val info = NextEpisodeInfo(
                contentId = next.contentId,
                seasonNumber = next.seasonNumber,
                episodeNumber = next.episodeNumber,
                title = next.title,
                stillUrl = next.stillUrl,
                stillThumbhash = next.stillThumbhash,
                runtimeMinutes = next.runtime,
                seriesTitle = state.seriesTitle,
                episodeLabels = state.episodeLabels,
                airDate = next.airDate,
                overview = next.overview,
                isUnwatched = org.siloserver.silo.model.settings.EpisodeSpoilers.isUnwatched(next.userData),
            )
            _uiState.update {
                // Drop the result if the player has since moved to another item.
                if (it.contentId != forContentId) return@update it
                it.copy(nextEpisode = info)
            }
            if (_uiState.value.contentId != forContentId) return@launch
            // If the before-end/end point already fired while we were still
            // resolving, the card couldn't arm — commit it now with the
            // strongest video-ended flag observed.
            if (!autoAdvanceHandled) {
                pendingApproachingEndVideoEnded?.let { videoEnded ->
                    commitApproachingEnd(info, videoEnded)
                }
            }
        }
    }

    /**
     * The episode after [episode], or null at the end of the series. A list
     * that couldn't be read is an error, since it may hold the next episode.
     */
    private suspend fun lookUpEpisodeAfter(
        seriesId: String,
        season: Int,
        episode: Int,
    ): ApiResult<org.siloserver.silo.model.catalog.EpisodeListItem?> {
        val current = when (val result = catalogRepository.getEpisodes(seriesId, season, libraryId = browseLibraryId)) {
            is ApiResult.Success -> result.data.episodes
            is ApiResult.Error -> return result
            is ApiResult.NetworkError -> return result
        }
        nextEpisodeAfter(current, season, episode)?.let { return ApiResult.Success(it) }
        val seasons = when (val result = catalogRepository.getSeasons(seriesId, libraryId = browseLibraryId)) {
            is ApiResult.Success -> result.data.seasons
            is ApiResult.Error -> return result
            is ApiResult.NetworkError -> return result
        }
        val following = seasons
            .filter { !it.isSpecials && it.seasonNumber > season }
            .minByOrNull { it.seasonNumber }
            ?: return ApiResult.Success(null)
        return when (val result = catalogRepository.getEpisodes(seriesId, following.seasonNumber, libraryId = browseLibraryId)) {
            is ApiResult.Success -> ApiResult.Success(nextEpisodeAfter(result.data.episodes, season, episode))
            is ApiResult.Error -> result
            is ApiResult.NetworkError -> result
        }
    }

    /**
     * The Next Up point before the end was crossed, or the stream ended —
     * surface the Up Next card. When auto-play is on and the consecutive-auto-advance streak is
     * below the pass-out threshold, the card runs a countdown that plays the
     * next episode at zero. Once the streak hits the threshold (or auto-play is
     * off), the card shows WITHOUT a countdown so the user must explicitly
     * choose (the pass-out gate). The before-end prompt is once per episode;
     * a dismissed card reopens when playback ends.
     *
     * [videoEnded] is true on STATE_ENDED — the card reads "Playing Next"; a
     * repeat call while the card is showing only upgrades that flag.
     */
    fun onApproachingEnd(videoEnded: Boolean = false, servicePlayer: androidx.media3.common.Player? = null) {
        if (_uiState.value.error == DAMAGED_VIDEO) return
        if (damageRecovery.pending(_uiState.value.mediaMountGeneration)) {
            if (!videoEnded || servicePlayer == null || !damageRecovery.replacementEnded(servicePlayer)) return
            // ENDED clears isPlaying before the last position tick. Reconcile
            // the verified replacement before deciding whether Up Next applies.
            onPositionChanged(
                servicePlayer.currentPosition,
                servicePlayer.duration,
                renderedFrames = servicePlayer.renderedVideoFrames(),
                atEnd = true,
            )
            if (damageRecovery.pending(_uiState.value.mediaMountGeneration)) {
                stopDamagedVideo(servicePlayer)
                return
            }
        }
        if (currentChannel != null) {
            // A channel has no Up Next: its schedule brings the next program.
            val state = _uiState.value
            when (
                org.siloserver.silo.common.player.video.channelStop(
                    videoEnded = videoEnded,
                    awaitingFirstFrame = state.awaitingFirstFrame,
                    hasError = state.error != null,
                    positionSeconds = state.position,
                    durationSeconds = state.duration,
                )
            ) {
                org.siloserver.silo.common.player.video.ChannelStop.Ended -> _channelEnded.tryEmit(Unit)
                org.siloserver.silo.common.player.video.ChannelStop.Broke -> _channelBroke.tryEmit(Unit)
                org.siloserver.silo.common.player.video.ChannelStop.Ignored -> Unit
            }
            return
        }
        if (nextUpTransitionGate.isActive) return
        if (videoEnded) {
            if (servicePlayer != null && !settleAtEnd(servicePlayer)) return
            if (handleEarlyEnd()) return
        }
        // Watch Party is authoritative — never auto-advance a room member.
        if (remoteTransportSuppressed) return
        if (videoEnded) reachedCreditsOrEnd = true
        if (shufflePlayback != null) {
            // A multi-part pick plays its later parts before the shuffle moves on.
            shuffleNextPartFileId?.let { fileId ->
                if (videoEnded) playNextShufflePart(fileId)
                return
            }
            if (!shuffleRefreshedForPostRoll) {
                shuffleRefreshedForPostRoll = true
                refreshShuffleNext()
            }
        }
        // When `playback.next_up_enabled` is false (Next episode = Off), a
        // regular episode plays to the end without a Next Up card or
        // auto-advance and closes cleanly on stream end. Shuffle keeps its own
        // queue and still advances.
        if (skipAutomaticNextUp(videoEnded)) return
        if (autoAdvanceHandled) {
            if (videoEnded) {
                // Keep Watching dismisses the before-end prompt, but finishing the
                // episode must still offer Play Now without restarting its timer.
                _uiState.update { it.copy(showUpNext = true, upNextVideoEnded = true) }
            }
            return
        }
        val next = _uiState.value.nextEpisode
        if (next == null) {
            // Next episode hasn't resolved yet (or never will — last episode /
            // movie). Record that the end point fired so resolveNextEpisode can
            // commit the card if a next episode lands moments later. On a true
            // end with nothing to advance to, show the Next-Up screen in its
            // finished state (iOS shows the screen with On Deck only).
            pendingApproachingEndVideoEnded = videoEnded || (pendingApproachingEndVideoEnded == true)
            if (videoEnded) {
                // Show the finished state now, but keep the pending flag
                // latched and autoAdvanceHandled clear: a next episode that
                // resolves moments later (slow network/server) must still
                // upgrade this screen to the countdown/auto-advance commit.
                _uiState.update {
                    it.copy(showUpNext = true, upNextVideoEnded = true, upNextCountdownSeconds = null)
                }
                // One more try: the lookup ran when the episode started, and
                // the fault may have passed since.
                if (_uiState.value.nextUpLookup == NextUpLookup.Failed && !nextUpLookupRetried) {
                    nextUpLookupRetried = true
                    resolveNextEpisode()
                }
            }
            return
        }
        commitApproachingEnd(next, videoEnded)
    }

    /**
     * Skip Credits is about to jump to [skipToSeconds]. Credits that run to
     * the end of the file leave nothing to seek to: with a next episode, Up
     * Next opens now over the credits instead. False when the caller should
     * seek, which at the end finishes the item.
     */
    private fun showUpNextOverCredits(skipToSeconds: Double): Boolean {
        val state = _uiState.value
        if (state.duration <= 0.0 || skipToSeconds < state.duration - CREDITS_TO_END_TOLERANCE_SECONDS) return false
        // A shuffle picks its next title when the file ends, and a card the
        // viewer already dismissed comes back only then.
        if (shufflePlayback != null || nextUpTransitionGate.isActive || autoAdvanceHandled) return false
        val next = state.nextEpisode ?: return false
        if (skipAutomaticNextUp(videoEnded = false)) return false
        commitApproachingEnd(next, videoEnded = false, overCredits = true)
        return true
    }

    /**
     * Takes the place where the player itself stopped. The last report is a
     * little older, and a skip shows its target before the player gets there.
     * False when the end is not the playing video's: another one has replaced
     * it, or a load or skip on its way decides what plays next.
     */
    private fun settleAtEnd(player: androidx.media3.common.Player): Boolean {
        if (!player.hasEnded(_uiState.value.mediaMountGeneration)) return false
        if (serverSeekRecoveryInFlight || positionReportsBlockedForPendingLoad || awaitingMediaMountGeneration != null) {
            endedWhileBlocked = player
            return false
        }
        seekPresentationGuard.cancel()
        activeSeekTargetSec = null
        _uiState.update { it.copy(position = it.titlePosition(player.currentPosition / 1000.0)) }
        val state = _uiState.value
        sessionLifecycle.reportPosition(
            positionSec = state.position,
            durationSec = state.duration,
            isPaused = state.isPaused,
            expectedSessionId = state.sessionId,
        )
        maybeRecordPosition(state.position, state.duration, force = true)
        return true
    }

    /**
     * The player ended before the title did: true once that is taken care of. A
     * stream the server makes opens again where it stopped, and so does any
     * stream in a Watch Party, which plays on. Anything else has nothing left
     * to play, so Up Next opens with the reason, also when it is turned off,
     * and waits. The title does not count as finished.
     */
    private fun handleEarlyEnd(): Boolean {
        val state = _uiState.value
        val plan = state.playbackPlan
        val outcome = playbackEnd.outcome(
            position = state.position,
            duration = state.serverDuration,
            // An older download may not have stored its own.
            endCreditsStart = localEndCreditsStartSeconds
                ?: state.markerTimeline.endCreditsStart(state.serverDuration, isEpisode = state.contentType == "episode"),
            canReopen = plan?.delivery.isMadeByServer() || inRoom,
        )
        when (outcome) {
            PlaybackEnd.Outcome.FINISHED -> return false
            PlaybackEnd.Outcome.REOPEN -> {
                Log.w(TAG, "the stream ended at ${state.position} of ${state.serverDuration}; reopening it there")
                reopenSameRoute(state, "client_retry=early_end")
            }
            PlaybackEnd.Outcome.STOPPED_EARLY -> {
                Log.w(TAG, "playback ended at ${state.position} of ${state.serverDuration}")
                // The room decides what follows for a member.
                if (remoteTransportSuppressed) return true
                cancelUpNextCountdown()
                // A next episode found from now on only fills the card.
                pendingApproachingEndVideoEnded = null
                _uiState.update {
                    it.copy(
                        showUpNext = true,
                        upNextEarlyEnd = if (plan != null) EarlyEndReason.CONNECTION_LOST else EarlyEndReason.DOWNLOAD_INCOMPLETE,
                    )
                }
            }
        }
        return true
    }

    private fun skipAutomaticNextUp(videoEnded: Boolean): Boolean {
        if (shufflePlayback != null) return false
        val contentType = _uiState.value.contentType
        // Nothing follows a trailer or other extra, so it closes whatever the setting.
        if (!isExtraItemType(contentType)) {
            if (nextUpEnabled.value) return false
            if (contentType != "episode" && !localIsEpisode) return false
        }
        pendingApproachingEndVideoEnded = null
        if (videoEnded) _closeOnPlaybackEnd.trySend(Unit)
        return true
    }

    private fun commitApproachingEnd(next: NextEpisodeInfo, videoEnded: Boolean, overCredits: Boolean = false) {
        // The next episode may have resolved after the end event.
        if (skipAutomaticNextUp(videoEnded)) return
        autoAdvanceHandled = true
        pendingApproachingEndVideoEnded = null
        // Gate check happens at commit; recordAutoAdvance only on the unattended
        // countdown-expiry path (AutoPlayGuard's documented call sequence) — so
        // after N unattended advances the (N+1)th card appears without a countdown.
        val gated = autoPlayGuard.shouldGate()
        val autoCountdown = autoPlayNextEnabled.value && !gated
        _uiState.update {
            it.copy(
                showUpNext = true,
                upNextVideoEnded = videoEnded,
                upNextOverCredits = overCredits,
            ).withUpNextCountdown(running = autoCountdown)
        }
        if (autoCountdown) startUpNextCountdown()
    }

    /** The countdown is a fixed wait at the end or over skipped credits, else the playback time left. */
    private val PlayerUiState.upNextOnWallClock: Boolean get() = upNextVideoEnded || upNextOverCredits

    /** The state a countdown starts from (see [startUpNextCountdown]). */
    private fun PlayerUiState.withUpNextCountdown(running: Boolean): PlayerUiState = copy(
        upNextCountdownSeconds = when {
            !running -> null
            upNextOnWallClock -> UP_NEXT_COUNTDOWN_SECONDS
            else -> kotlin.math.ceil((duration - position).coerceAtLeast(0.0)).toInt()
        },
    )

    /** Auto-play was turned on: start the countdown if Up Next is showing something to play. */
    private fun startUpNextCountdownOnCard() {
        val state = _uiState.value
        if (!state.showUpNext || state.nextEpisode == null || upNextCountdownJob?.isActive == true) return
        if (state.upNextStartFailure != null || state.upNextEarlyEnd != null) return
        if (remoteTransportSuppressed || nextUpTransitionGate.isActive || shuffleAdvanceJob?.isActive == true) return
        if (autoPlayGuard.shouldGate()) return
        _uiState.update { it.withUpNextCountdown(running = true) }
        startUpNextCountdown()
    }

    private fun startUpNextCountdown() {
        upNextCountdownJob?.cancel()
        upNextCountdownJob = viewModelScope.launch {
            // Two anchors (iOS parity — silo-apple's PlayerViewModel derives the
            // countdown from movieTime and only auto-plays once playback truly
            // ends):
            //  - Card committed BEFORE the end (before-end crossing): the
            //    countdown mirrors the remaining playback time, so it freezes on
            //    pause, grows on a backward seek, and the advance fires only when
            //    the player reports STATE_ENDED — never truncating the tail of an
            //    episode that lacks a credits marker.
            //  - Card committed AT the end (STATE_ENDED with no earlier crossing):
            //    there is no playback left to anchor to, so a short wall-clock
            //    countdown gives the user a window to cancel before auto-play.
            //    Credits the viewer skips count the same way: waiting out the
            //    playback time left would play them after all.
            var onWallClock = _uiState.value.upNextOnWallClock
            var wallRemaining = UP_NEXT_COUNTDOWN_SECONDS
            var lastPosition = _uiState.value.position
            while (true) {
                delay(1_000)
                val state = _uiState.value
                // Bail if something dismissed the card underneath us.
                if (!state.showUpNext) return@launch
                // Another screen joined: a group skips nothing on its own, and moving
                // on early here would take every screen along. Count the playback left.
                if (state.upNextOverCredits && !state.upNextVideoEnded &&
                    remoteDevices?.allowsAutomaticSkip(state.sessionId) == false
                ) {
                    onWallClock = false
                    lastPosition = state.position
                    _uiState.update { it.copy(upNextOverCredits = false).withUpNextCountdown(running = true) }
                    continue
                }
                // The notification, lock screen and headset rewind the player itself,
                // so only the position tells. A seek may settle a little early.
                if (state.upNextOverCredits && state.position < lastPosition - 1.0) {
                    dismissUpNext()
                    continue
                }
                lastPosition = state.position
                // Over credits that still have time left, a pause holds the clock.
                if (state.upNextOverCredits && !state.upNextVideoEnded && !state.isPlaying) continue
                val remaining = if (onWallClock) {
                    wallRemaining -= 1
                    wallRemaining.coerceAtLeast(0)
                } else {
                    kotlin.math.ceil((state.duration - state.position).coerceAtLeast(0.0)).toInt()
                }
                _uiState.update {
                    if (!it.showUpNext) it else it.copy(upNextCountdownSeconds = remaining)
                }
                if (!_uiState.value.showUpNext) return@launch
                val playbackEnded =
                    if (onWallClock) wallRemaining <= 0 else _uiState.value.upNextVideoEnded
                if (!playbackEnded) continue
                // Unattended countdown-expiry advance: increment the pass-out streak
                // so a long unattended binge eventually trips the gate. An explicit
                // Play Now (below) resets the streak instead.
                autoPlayGuard.recordAutoAdvance()
                advanceToNextEpisode()
                return@launch
            }
        }
    }

    /** Up Next "Play Now" — an explicit choice, so it resets the pass-out streak. */
    fun playUpNextNow() {
        autoPlayGuard.recordUserAction()
        advanceToNextEpisode()
    }

    /**
     * Up Next dismiss — cancel the countdown and stay on the current playback.
     * Suppress further before-end prompts; playback end still reopens the card.
     * After an early end the stream opens again where it stopped, and Up Next
     * still has its turn. A download has no more to play there, so it waits.
     */
    fun dismissUpNext() {
        if (nextUpTransitionGate.isActive) return
        val state = _uiState.value
        val earlyEnd = state.upNextEarlyEnd
        // After a failed start nothing plays behind the card, but an early end leaves more to watch.
        if (state.upNextStartFailure != null && earlyEnd == null) return
        if (earlyEnd == null) autoAdvanceHandled = true
        segmentSkipController.keepCurrentRange()
        upNextCountdownJob?.cancel()
        upNextCountdownJob = null
        _uiState.update {
            it.copy(
                showUpNext = false,
                upNextCountdownSeconds = null,
                upNextEarlyEnd = null,
                isPaused = it.isPaused || earlyEnd == EarlyEndReason.DOWNLOAD_INCOMPLETE,
            )
        }
        when {
            earlyEnd == null -> Unit
            // Moving on had ended this item's playback, so it starts again where it stopped.
            state.upNextStartFailure != null -> lastLoadArgs?.let { args ->
                replayLoad(
                    args.resumingAt(state.position),
                    force = false,
                    preservePaused = earlyEnd == EarlyEndReason.DOWNLOAD_INCOMPLETE,
                )
            }
            earlyEnd == EarlyEndReason.CONNECTION_LOST -> reopenSameRoute(state, "client_retry=early_end")
        }
    }

    /**
     * Stops the auto-advance countdown but keeps the card visible — used when a
     * deliberate transport action (pause) signals the user doesn't want to be
     * yanked to the next episode. The card degrades to the no-countdown form.
     */
    private fun cancelUpNextCountdown() {
        if (upNextCountdownJob == null) return
        upNextCountdownJob?.cancel()
        upNextCountdownJob = null
        _uiState.update { it.copy(upNextCountdownSeconds = null) }
    }

    /**
     * The item Up Next moved on to did not start. Up Next comes back over the
     * item that finished, with [reason], and nothing starts by itself: the
     * viewer tries again, picks something from On Deck or leaves. False when
     * no such start is under way, or when only the error screen can help: it
     * holds the switch to Automatic for a device set to Direct only.
     */
    private fun returnToUpNext(reason: PlayerMessage): Boolean {
        val moving = nextUpTransitionGate.isActive
        nextUpTransitionGate.cancel()
        val left = upNextReturn.also { upNextReturn = null }
        if (!moving || left == null || left.finished.nextEpisode == null || reason is PlayerMessage.DirectUnavailable) return false
        val finished = left.finished
        Log.w(TAG, "next item did not start: ${reason.debugText}")
        resetPlaybackRecoveryState()
        resetBufferingQuality()
        // The one that failed may still hold a stream on the server.
        retainedOwnedSessionId?.takeIf(sessionLifecycle::ownsSession)?.let { failed ->
            viewModelScope.launch { withContext(NonCancellable) { sessionLifecycle.stop(expectedSessionId = failed) } }
        }
        retainedOwnedSessionId = null
        // A download that failed must not write its run as the finished item's.
        localPlaybackRunStartedAtMs = null
        localEndCreditsStartSeconds = null
        autoAdvanceHandled = true
        reachedCreditsOrEnd = left.reachedCreditsOrEnd
        finishTrackedContentId = finished.contentId
        lastLoadArgs = left.loadArgs
        _uiState.update { current ->
            finished.copy(
                isLoading = false,
                isBuffering = false,
                isPlaying = false,
                // The finished item's stream may still be mounted.
                isPaused = true,
                error = null,
                showUpNext = true,
                isNextUpTransitioning = false,
                upNextCountdownSeconds = null,
                upNextStartFailure = reason,
                shuffle = current.shuffle,
                onDeckItems = current.onDeckItems,
                sessionId = null,
                playMethod = null,
                playbackPlan = null,
                delivery = null,
                streamUrl = null,
                mediaMountGeneration = current.mediaMountGeneration,
            )
        }
        return true
    }

    /** Plays the resolved next episode, or a running shuffle's next pick. */
    private fun advanceToNextEpisode() {
        upNextCountdownJob?.cancel()
        upNextCountdownJob = null
        if (remoteTransportSuppressed) {
            _uiState.update { it.copy(showUpNext = false, upNextCountdownSeconds = null) }
            return
        }
        if (shufflePlayback != null) {
            advanceShuffle()
            return
        }
        playInPlace(_uiState.value.nextEpisode?.contentId ?: return)
    }

    /**
     * Loads [nextContentId] in place, starting from the beginning.
     *
     * The finished episode's session/player are torn down FIRST: this player
     * reloads in place (the same ViewModel persists), so without an explicit
     * stop the old server session is orphaned and a late STATE_ENDED from the
     * old media could fire [onApproachingEnd] again on the next episode (which
     * has already re-armed [autoAdvanceHandled]) and double-count the streak.
     * Starting at 0.0 with rewind suppressed gives a true fresh start rather
     * than inheriting the next episode's saved resume position.
     *
     * From here on the next item has [UP_NEXT_START_TIMEOUT_MS] to get
     * something to play, as on Apple, so a silent server ends in a choice
     * wherever it stops answering.
     */
    private fun playInPlace(nextContentId: String) {
        if (!nextUpTransitionGate.begin(nextContentId)) return
        val left = UpNextReturn(_uiState.value, reachedCreditsOrEnd, lastLoadArgs)
        upNextReturn = left
        _uiState.update {
            it.copy(
                showUpNext = true,
                isNextUpTransitioning = true,
                upNextCountdownSeconds = null,
                upNextStartFailure = null,
            )
        }
        upNextDeadlineJob?.cancel()
        upNextDeadlineJob = viewModelScope.launch {
            // Real time, like the load it limits: tests run the main dispatcher ahead of the clock.
            withContext(Dispatchers.Default) { delay(UP_NEXT_START_TIMEOUT_MS) }
            if (!nextUpTransitionGate.awaitsMount) return@launch
            // The load stops a session that arrives from now on.
            loadJob?.cancel()
            loadOwners.invalidate()
            returnToUpNext(PlayerMessage.Res(CommonR.string.player_error_serverNoResponse))
        }
        viewModelScope.launch {
            val outgoingSession = retainedOwnedSessionId ?: _uiState.value.sessionId
            val stopped = sessionLifecycle.stop(expectedSessionId = outgoingSession)
            // The time ran out meanwhile, and the viewer may be trying again.
            if (upNextReturn !== left) return@launch
            if (!stopped) {
                nextUpTransitionGate.cancel()
                _uiState.update { it.copy(showUpNext = false, isNextUpTransitioning = false) }
                return@launch
            }
            if (!nextUpTransitionGate.isActive) return@launch
            loadContent(
                contentId = nextContentId,
                resumePositionOverride = 0.0,
                suppressResumeRewind = true,
                playIntent = true,
            )
        }
    }

    // ---- Shuffle ----------------------------------------------------------------

    /**
     * Plays this player's items as picks of the running shuffle [shuffleId]:
     * the Up Next card announces the server's next pick, and no sequential
     * next episode is offered. Called once, before the route's first load.
     */
    fun attachShuffle(shuffleId: String?) {
        if (shuffleId.isNullOrBlank() || shufflePlayback?.shuffleId == shuffleId) return
        val store = shuffleFeatureStore ?: return
        shufflePlayback = store.playback(shuffleId)
        isShufflePick = true
        _uiState.update { it.copy(shuffle = ShuffleUiState()) }
    }

    private fun resolveShuffleNext() {
        val shuffle = shufflePlayback ?: return
        val state = _uiState.value
        val forContentId = state.contentId
        // The post-roll waits for the last part of a multi-part pick.
        shuffleNextPartFileId = org.siloserver.silo.playback.nextPlaybackPartFileId(
            versions = state.versions,
            currentFileId = state.versions.getOrNull(state.selectedVersionIndex)?.fileId,
        )
        if (shuffleNextPartFileId != null) return
        resolveNextEpisodeJob?.cancel()
        // The advance that started this item already returned its next pick.
        if (shuffle.latest?.current?.contentId == forContentId) {
            publishShuffleNext(forContentId)
            return
        }
        _uiState.update { it.copy(nextUpLookup = NextUpLookup.Loading) }
        resolveNextEpisodeJob = viewModelScope.launch {
            shuffle.refresh()
            publishShuffleNext(forContentId)
        }
    }

    /** Re-reads the shuffle as the card opens: the server replaces a next pick that can no longer play. */
    private fun refreshShuffleNext() {
        val shuffle = shufflePlayback ?: return
        val forContentId = _uiState.value.contentId
        viewModelScope.launch {
            shuffle.refresh()
            publishShuffleNext(forContentId)
        }
    }

    /** Shows the shuffle's pick after [forContentId], or the finished state when there is none. */
    private fun publishShuffleNext(forContentId: String) {
        val shuffle = shufflePlayback ?: return
        if (_uiState.value.contentId != forContentId || nextUpTransitionGate.isActive) return
        // Play tries the pick that failed again, so it stays the offer.
        if (_uiState.value.upNextStartFailure != null && !shuffle.exhausted) return
        val info = shuffle.nextPickAfter(forContentId)?.let { pick ->
            NextEpisodeInfo(
                contentId = pick.contentId,
                seasonNumber = pick.seasonNumber,
                episodeNumber = pick.episodeNumber,
                title = pick.title,
                stillUrl = pick.stillUrl,
                stillThumbhash = pick.stillThumbhash,
                runtimeMinutes = pick.runtimeMinutes,
                seriesTitle = pick.seriesTitle,
                episodeLabels = pick.episodeLabels,
                airDate = pick.airDate,
                overview = pick.overview,
                isUnwatched = pick.isUnwatched,
                isEpisode = pick.isEpisode,
            )
        }
        val previous = _uiState.value.nextEpisode
        _uiState.update {
            it.copy(
                nextEpisode = info,
                // Never read: something may still be left to play.
                nextUpLookup = if (shuffle.latest == null && !shuffle.exhausted) NextUpLookup.Failed else NextUpLookup.Nothing,
                shuffle = it.shuffle?.copy(scopeLabel = shuffle.scopeLabel ?: it.shuffle.scopeLabel),
            )
        }
        val countingDownOnClock = upNextCountdownJob?.isActive == true && _uiState.value.upNextOnWallClock
        when {
            info == null -> cancelUpNextCountdown()
            // A different pick, such as Pick Another, gets the full countdown
            // rather than whatever was left of the previous one.
            previous != null && previous.contentId != info.contentId && countingDownOnClock -> {
                _uiState.update { it.copy(upNextCountdownSeconds = UP_NEXT_COUNTDOWN_SECONDS) }
                startUpNextCountdown()
            }
            previous == null && !autoAdvanceHandled ->
                pendingApproachingEndVideoEnded?.let { videoEnded -> commitApproachingEnd(info, videoEnded) }
        }
    }

    /** Plays the next part of a multi-part pick from its start. */
    private fun playNextShufflePart(fileId: Int) {
        if (shuffleAdvanceJob?.isActive == true) return
        shuffleNextPartFileId = null
        val contentId = _uiState.value.contentId
        val shuffle = shufflePlayback
        // Every load moves this counter, so a reload of the same item during the stop also ends the part change.
        val loadGeneration = aiPlaybackGeneration
        fun stillCurrent() = loadGeneration == aiPlaybackGeneration &&
            shufflePlayback === shuffle && _uiState.value.contentId == contentId
        shuffleAdvanceJob = viewModelScope.launch {
            val outgoingSession = retainedOwnedSessionId ?: _uiState.value.sessionId
            if (!sessionLifecycle.stop(expectedSessionId = outgoingSession)) {
                // Nothing played, so the part is still next when playback ends.
                if (stillCurrent() && shuffleNextPartFileId == null) shuffleNextPartFileId = fileId
                return@launch
            }
            if (!stillCurrent()) return@launch
            loadContent(
                contentId = contentId,
                preferredFileId = fileId,
                resumePositionOverride = 0.0,
                suppressResumeRewind = true,
                preserveRouteIntent = true,
                playIntent = true,
            )
        }
    }

    /**
     * Moves the shuffle past the item that played and plays the returned
     * pick from the beginning. The server moves on only while that item is
     * still current, so a repeated press or a retry plays the same pick.
     */
    private fun advanceShuffle() {
        val shuffle = shufflePlayback ?: return
        if (_uiState.value.nextEpisode == null) return
        if (shuffleAdvanceJob?.isActive == true || nextUpTransitionGate.isActive) return
        val fromContentId = _uiState.value.contentId
        _uiState.update { it.copy(upNextCountdownSeconds = null) }
        val pendingPick = shufflePickJob
        shuffleAdvanceJob = viewModelScope.launch {
            // A Pick Another still in flight decides what plays; wait for it.
            pendingPick?.join()
            if (shufflePlayback !== shuffle) return@launch
            val result = shuffle.advance(fromContentId)
            if (_uiState.value.contentId != fromContentId || shufflePlayback !== shuffle) return@launch
            val target = (result as? ApiResult.Success)?.data?.current?.contentId
            if (target == null) {
                if (shuffle.exhausted) publishShuffleNext(fromContentId) else showShuffleMessage(SHUFFLE_CONTINUE_FAILED)
                return@launch
            }
            playInPlace(target)
        }
    }

    /** Up Next "Pick Another": the server replaces the announced pick. */
    fun pickAnotherShuffle() {
        val shuffle = shufflePlayback ?: return
        if (shufflePickJob?.isActive == true || shuffleAdvanceJob?.isActive == true || nextUpTransitionGate.isActive) return
        val forContentId = _uiState.value.contentId
        _uiState.update { it.copy(shuffle = it.shuffle?.copy(pickingAnother = true)) }
        shufflePickJob = viewModelScope.launch {
            val result = shuffle.pickAnother()
            _uiState.update { it.copy(shuffle = it.shuffle?.copy(pickingAnother = false)) }
            if (_uiState.value.contentId != forContentId || shufflePlayback !== shuffle) return@launch
            if (result !is ApiResult.Success && !shuffle.exhausted) {
                showShuffleMessage(SHUFFLE_PICK_FAILED)
                return@launch
            }
            publishShuffleNext(forContentId)
        }
    }

    /**
     * Up Next "Stop shuffling": ends the shuffle on the server. The screen
     * leaves the player right after, back to where the shuffle started.
     */
    fun stopShuffling() {
        val shuffle = shufflePlayback ?: return
        shufflePlayback = null
        shuffleAdvanceJob?.cancel()
        shufflePickJob?.cancel()
        upNextCountdownJob?.cancel()
        upNextCountdownJob = null
        shuffle.stopInBackground()
        _uiState.update { it.copy(shuffle = null, nextEpisode = null, upNextCountdownSeconds = null) }
    }

    private fun showShuffleMessage(@StringRes message: Int) {
        shuffleMessageJob?.cancel()
        _uiState.update { it.copy(shuffle = it.shuffle?.copy(message = message)) }
        shuffleMessageJob = viewModelScope.launch {
            delay(4_000)
            _uiState.update { it.copy(shuffle = it.shuffle?.copy(message = null)) }
        }
    }

    // ---- Settings setters (forward to per-profile DataStore) -------------------
    fun onSetPlaybackSpeed(value: Double) {
        viewModelScope.launch { playerSettingsStore.setPlaybackSpeed(value) }
    }

    /**
     * The mounted stream bitstreams audio that the chosen speed needs decoded
     * (see [org.siloserver.silo.common.player.PlaybackSpeedAudioPolicy]): mount
     * the same route again where it is, so the sink decodes it this time.
     * Returns false, mounting nothing, while a load, a recovery, a seek
     * recovery, a subtitle switch, or another mount is under way; the screen
     * tries again.
     */
    fun remountForDecodedAudio(): Boolean {
        val state = _uiState.value
        if (inRoom || state.playbackPlan == null || state.isLoading || state.error != null ||
            state.isNextUpTransitioning || awaitingMediaMountGeneration != null ||
            bufferingReplanBlocked()
        ) {
            return false
        }
        reopenSameRoute(state, "client_speed=pcm_decode", endLoading = false) {
            it.copy(
                claims = it.claims.copy(
                    audio = it.claims.audio.copy(passthrough = false, reason = "client_speed_pcm"),
                ),
            )
        }
        return true
    }

    fun onSetVideoGravity(value: String) {
        viewModelScope.launch { playerSettingsStore.setVideoGravity(value) }
    }

    fun onSetLetterboxExpansion(value: String) {
        viewModelScope.launch { playerSettingsStore.setLetterboxExpansion(value) }
    }

    /** HUD lock toggle — persisted like iOS's `setPlayerOrientationMode`. */
    fun onSetOrientationLocked(locked: Boolean) {
        viewModelScope.launch {
            playerSettingsStore.setOrientationMode(
                if (locked) ORIENTATION_MODE_LANDSCAPE_LOCKED else ORIENTATION_MODE_ROTATE_FREELY,
            )
        }
    }

    fun onSetIntroSkipMode(value: IntroSkipMode) {
        viewModelScope.launch { playerSettingsStore.setIntroSkipMode(value) }
    }

    fun onSetAutoPlayNext(value: Boolean) {
        autoPlayGuard.recordUserAction() // deliberate interaction resets the pass-out streak
        // Stop at once: the countdown must not run out while the setting saves.
        if (!value) cancelUpNextCountdown()
        viewModelScope.launch {
            playerSettingsStore.setNextEpisodeMode(if (value) NextEpisodeMode.AutoPlay else NextEpisodeMode.Ask)
        }
    }

    fun onSetHdrEnabled(value: Boolean) {
        viewModelScope.launch { playerSettingsStore.setHdrEnabled(value) }
    }

    /** Applies from the next playback start (capability payload is built per
     *  session); DV off plays base-layer HDR10, profile 5 stays DV. */
    fun onSetDolbyVisionEnabled(value: Boolean) {
        viewModelScope.launch { playerSettingsStore.setDolbyVisionEnabled(value) }
    }

    /**
     * Commits a subtitle-appearance change via a transform rather than a
     * precomputed value (replaced the former `onSetSubtitleAppearance`).
     * [PlayerSettingsStore.updateSubtitleAppearance] applies it atomically
     * inside the store's own write transaction, so two edits committing
     * around the same time (e.g. two opacity fields as the sheet is
     * dismissed) can't race on a snapshot read before either writes.
     */
    fun onEditSubtitleAppearance(transform: (SubtitleAppearance) -> SubtitleAppearance) {
        viewModelScope.launch { playerSettingsStore.updateSubtitleAppearance(transform) }
    }

    /**
     * Audio delay setter (ms). Store clamps to ±5000ms — matches iOS phone's
     * `audioSyncMs` range. SiloPlaybackService mirrors the change into
     * DelayAudioProcessor and forces a seekTo(currentPosition) so the new
     * value takes effect mid-playback.
     */
    fun onSetAudioDelay(value: Int) {
        viewModelScope.launch { playerSettingsStore.setAudioSyncMs(value) }
    }

    /**
     * Subtitle delay setter (ms). Store clamps to ±10000ms — matches iOS
     * phone's `subtitleSyncMs` range. SiloPlaybackService mirrors the
     * change into SubtitleOffsetHolder; OffsetSubtitleParserFactory reads
     * the new offset at every cue parse.
     */
    fun onSetSubtitleDelay(value: Int) {
        viewModelScope.launch { playerSettingsStore.setSubtitleSyncMs(value) }
    }

    // ---- Sleep timer setters ---------------------------------------------------
    /**
     * Start (or restart) the sleep timer for [minutes]. Also persists the
     * choice as the new default duration so the picker remembers it next time.
     */
    fun onStartSleepTimer(minutes: Int) {
        sleepTimer.start(minutes)
        if (minutes > 0) {
            viewModelScope.launch { playerSettingsStore.setSleepTimerDefaultMinutes(minutes) }
        }
    }

    /** Cancel an active sleep timer. No-op when idle. */
    fun onCancelSleepTimer() {
        sleepTimer.cancel()
    }

    /**
     * Select a different file version for playback.
     * Stops the current session and starts a new one with the selected version.
     */
    fun onSelectVersion(index: Int) = startVersionPlayback(index)

    /** What played before a version switch, to go back to when the picked version can't start. */
    private class PlayingVersion(
        val state: PlayerUiState,
        val fileId: Int,
        val pinned: Boolean,
        val qualityOverride: String?,
        val pickedQuality: PickedQuality?,
        val playIntentRevision: Long,
    )

    private fun startVersionPlayback(index: Int) {
        // A Watch Party plays exactly the room's file; switching versions is refused.
        if (inRoom) return
        if (index == _uiState.value.selectedVersionIndex || index !in _uiState.value.versions.indices) return
        // The wait for an AI subtitle's first lines ends here. Its pause must not come
        // back with the version that plays now when the picked one can't start.
        if (forgetAiJob()) remoteUnpause()
        val state = _uiState.value
        val version = state.versions[index]
        val playing = state.versions.getOrNull(state.selectedVersionIndex)?.let { current ->
            PlayingVersion(
                state = state,
                fileId = current.fileId,
                pinned = sessionLifecycle.sessionPinsVersion,
                qualityOverride = sessionQualityOverride,
                pickedQuality = sessionPickedQuality,
                playIntentRevision = playIntentRevision,
            )
        }
        routeIntentState.beginVersionSelection(state.contentId, version.fileId)
        // Choosing a file drops a picked quality: a quality served by
        // another version would move playback straight off this one.
        clearSessionQualityOverride()
        // A pick: once its plan plays, it is a quality change (adoptBufferingQualityPlan).
        cancelBufferingRestore()
        lastVersionPick = bufferingPicks.sent(
            matches = { it.fileId == version.fileId },
            outstanding = { loadJob?.isActive == true || _uiState.value.isLoading },
        )
        pendingVersionSwitchCarry = versionSwitchTrackChoices(state)
        val currentVersion = state.versions.getOrNull(state.selectedVersionIndex)
        val carriedAudioIndex = desiredAudio
            ?.takeIf { desired ->
                desired.explicit && desired.fileId == currentVersion?.fileId
            }
            ?.let { desired ->
                resolveAudioSelectionAcrossVersions(
                    sourceTracks = currentVersion?.audioTracks.orEmpty(),
                    selectedSourceOrdinal = desired.catalogOrdinal,
                    targetTracks = version.audioTracks.orEmpty(),
                )
            }
        viewModelScope.launch {
            val outgoingSession = retainedOwnedSessionId ?: _uiState.value.sessionId
            if (!sessionLifecycle.stop(expectedSessionId = outgoingSession)) return@launch
            loadContent(
                contentId = state.contentId,
                preferredFileId = version.fileId,
                versionChosen = true,
                // A catalog ordinal belongs to one file. Carry only an
                // explicit choice that semantically resolves on the target;
                // otherwise let that file's persisted/language/default chain
                // decide.
                initialAudioTrackIndex = carriedAudioIndex,
                // The playing file's subtitle position names another track
                // (or none) on the target, so no position is sent: the
                // subtitle that plays now is carried by identity instead
                // (versionSwitchTrackChoices) and resolved on the target.
                initialSubtitleTrackIndex = null,
                resumePositionOverride = state.position,
                suppressResumeRewind = true,
                preserveRouteIntent = true,
                onStartRefused = playing?.let { { reason: PlayerMessage -> restorePlayingVersion(it, reason) } },
            )
        }
    }

    /**
     * The picked version could not start, and [playing] has already been stopped
     * for it: say why and start that one again as it was. If it can't start
     * either, its load shows the error screen as any other does.
     */
    private fun restorePlayingVersion(playing: PlayingVersion, reason: PlayerMessage) {
        val state = playing.state
        showVersionSwitchMessage(reason)
        bufferingPicks.refused(lastVersionPick)
        routeIntentState.recoverVersionSelection(state.contentId)
        sessionQualityOverride = playing.qualityOverride
        sessionPickedQuality = playing.pickedQuality
        pendingVersionSwitchCarry = versionSwitchTrackChoices(state)
        loadContent(
            contentId = state.contentId,
            preferredFileId = playing.fileId,
            versionChosen = playing.pinned,
            // The same file, so the track that played is named by its own index.
            initialAudioTrackIndex = selectedServerAudioTrackIndex(state.selectedAudioIndex, state.audioTracks),
            resumePositionOverride = state.position,
            suppressResumeRewind = true,
            preserveRouteIntent = true,
            preservePaused = if (playIntentRevision == playing.playIntentRevision) state.isPaused else _uiState.value.isPaused,
        )
    }

    /**
     * Shows the transient version-switch pill and (re)arms its 4s auto-dismiss.
     * A single [versionSwitchMessageJob] is held and cancelled before each new
     * timer so a stale coroutine can never dismiss the current message early;
     * once armed the timer clears the message unconditionally.
     */
    private fun showVersionSwitchMessage(message: PlayerMessage) {
        versionSwitchMessageJob?.cancel()
        _uiState.update { it.copy(versionSwitchMessage = message) }
        versionSwitchMessageJob = viewModelScope.launch {
            kotlinx.coroutines.delay(4000)
            _uiState.update { it.copy(versionSwitchMessage = null) }
        }
    }

    /** Dismisses the transient version-switch message. */
    fun dismissVersionSwitchMessage() {
        versionSwitchMessageJob?.cancel()
        _uiState.update { it.copy(versionSwitchMessage = null) }
    }

    /** Toggle controls visibility. */
    fun onToggleControls() {
        _uiState.update { it.copy(showControls = !it.showControls) }
        if (_uiState.value.showControls) {
            scheduleControlsHide()
        }
    }

    fun showControls() {
        _uiState.update { it.copy(showControls = true) }
        scheduleControlsHide()
    }

    /**
     * Holds the controls on screen while the seek bar is dragged: an auto-hide
     * mid-drag would remove the bar and drop the seek. The timer restarts when
     * the drag ends.
     */
    fun onScrubbingChanged(active: Boolean) {
        scrubbing = active
        scrubbingNow.value = active
        scheduleControlsHide()
    }

    /**
     * Holds the controls while a menu is open, so closing it returns to them
     * with their full time instead of to a bare picture. Moving from one menu
     * to another counts as one open menu.
     */
    fun onMenuOpenChanged(open: Boolean) {
        if (menuOpen == open) return
        menuOpen = open
        if (open) controlsHideJob?.cancel() else showControls()
    }

    /** Queues where the title on screen ended. A room title change does it once, before the state names the next title. */
    private fun submitFinalPosition() {
        // A channel play never touches where the title resumes.
        if (!writesLibraryState) return
        if (roomTitleChange?.isCompleted == false) return
        val state = _uiState.value
        val cid = state.contentId.takeIf { it.isNotBlank() }
        val fid = currentFileId()
        val scope = finalPositionScope
        val runStartedAtMs = localPlaybackRunStartedAtMs
        // A sequenced stream is the server's to track: clear older local samples,
        // such as a download position still queued, so they stop overriding it.
        val serverTrackedAtMs = if (runStartedAtMs == null) {
            playbackSessionManager.serverTrackedExitTime(ownedSessionId, currentRoomContext)
        } else null
        if ((runStartedAtMs != null || serverTrackedAtMs != null) && scope != null && cid != null && fid != null) {
            finalPlaybackPositionWriter.submit(
                FinalPlaybackPosition(
                    scope = scope,
                    contentId = cid,
                    fileId = fid,
                    positionSeconds = state.position,
                    durationSeconds = state.duration.takeIf { it > 0.0 },
                    serverTrackedAtMs = serverTrackedAtMs,
                    runStartedAtMs = runStartedAtMs,
                    reachedEndCredits = reachedEndCredits(state.position),
                )
            )
        }
    }

    /** Called when the user exits the player. */
    fun onExit() {
        if (!exitPrepared.compareAndSet(false, true)) return
        recordSeriesPlaybackReturn()
        nextUpTransitionGate.cancel()
        routeIntentState.clear()
        resetPlaybackRecoveryState()
        loadOwners.invalidate()
        loadJob?.cancel()
        loadJob = null
        mobileSubtitleTransactions.invalidate()
        mobileSubtitleTransactions.requestDurableFinalPersistence()
        // Qualified by the session this view model actually owns. The lifecycle
        // is process-scoped, and phone navigation REPLACES the player back-stack
        // entry — so a new view model can adopt its session before the outgoing
        // one finishes tearing down, and an unqualified stop then kills the
        // playback the viewer is currently watching. TV already qualifies both
        // of its exits; phone did not.
        // Retained first, UI second. Every path that publishes a session id into
        // UI state writes this token no later, and the three adoption paths
        // (protocol-V3 replan, seek recovery, subtitle replan) write it earlier —
        // at the moment the lifecycle takes ownership. That gap is the whole
        // point: reading UI first inside it names the predecessor, the lifecycle
        // rightly refuses to stop a session it no longer owns, and the one-shot
        // gate stops onCleared from trying again. The replacement runs on.
        val ownedSessionId = ownedSessionId
        retainedOwnedSessionId = ownedSessionId
        if (ownedSessionId != null) lifecycleTeardown.announceStop()
        viewModelScope.launch {
            mobileSubtitleTransactions.persistCommittedSelectionAndFlush()
            // Never unqualified. A null expectedSessionId disables the ownership
            // guard entirely, which is the opposite of what a missing token
            // should mean — if we cannot say which session was ours, we have no
            // business stopping anyone's.
            ownedSessionId?.let { lifecycleTeardown.stopOrdered(expectedSessionId = it) }
        }
        submitFinalPosition()
        controlsHideJob?.cancel()
        introObserverJob?.cancel()
        segmentObserverJob?.cancel()
        searchJob?.cancel()
        aiJobHandle?.cancel()
        introAutoSkipController.reset()
        segmentSkipController.reset()
        resetBufferingQuality()
        _uiState.update {
            it.copy(
                isLoading = false,
                sessionId = null,
                playMethod = null,
                playbackPlan = null,
                delivery = null,
                streamUrl = null,
                container = null,
                subtitleTracks = emptyList(),
                isPaused = true,
                isPlaying = false,
            )
        }
    }

    /** Hands the series page the episode to land on. Runs before [onExit] clears the state it reads. */
    private fun recordSeriesPlaybackReturn() {
        val openedUnder = openedUnderIdentity ?: return
        val state = _uiState.value
        val seriesId = state.seriesId?.takeIf { it.isNotBlank() && state.contentId.isNotBlank() }
        val next = state.nextEpisode?.let { SeriesPlaybackReturn.Episode(it.contentId, it.seasonNumber) }
        // While the next episode loads, the state already names it but still
        // has the season of the one before.
        val current = next?.takeIf { it.contentId == state.contentId }
            ?: SeriesPlaybackReturn.Episode(state.contentId, state.seasonNumber)
        seriesPlaybackReturns?.record(
            seriesId?.let {
                SeriesPlaybackReturn(
                    seriesId = it,
                    episode = current,
                    // A shuffle's or a Watch Party's next pick is not the series' next episode.
                    finished = reachedCreditsOrEnd && !isShufflePick && !inRoom,
                    next = next.takeIf { episode -> episode != current },
                )
            },
            openedUnder,
        )
    }

    private fun scheduleControlsHide() {
        controlsHideJob?.cancel()
        if (scrubbing || menuOpen) return
        controlsHideJob = viewModelScope.launch {
            delay(CONTROLS_AUTO_HIDE_MS)
            val state = _uiState.value
            // Only auto-hide if playing (not paused and not buffering)
            if (state.isPlaying && !state.isPaused && !state.isBuffering) {
                _uiState.update { it.copy(showControls = false) }
            }
        }
    }

    /** The year [buildSubtitle] shows when the title isn't an episode. */
    private fun subtitleYear(watchDetail: org.siloserver.silo.model.catalog.WatchDetail): Int? =
        watchDetail.year.takeIf { episodeSubtitle(watchDetail) == null }

    private fun episodeSubtitle(watchDetail: org.siloserver.silo.model.catalog.WatchDetail): MobileEpisodeSubtitle? {
        val series = watchDetail.seriesTitle ?: return null
        val season = watchDetail.seasonNumber ?: return null
        val episode = watchDetail.episodeNumber ?: return null
        return MobileEpisodeSubtitle(series, season, episode, watchDetail.episodeLabels, watchDetail.airDate)
    }

    /** English, for state and logs; [displaySubtitle] shows the episode line translated. */
    private fun buildSubtitle(watchDetail: org.siloserver.silo.model.catalog.WatchDetail): String {
        return if (watchDetail.seriesTitle != null && watchDetail.seasonNumber != null && watchDetail.episodeNumber != null) {
            val seasonEp = "S${watchDetail.seasonNumber.toString().padStart(2, '0')}E${watchDetail.episodeNumber.toString().padStart(2, '0')}"
            "${watchDetail.seriesTitle} - $seasonEp"
        } else {
            watchDetail.year?.toString() ?: ""
        }
    }

    private fun findPreferredVersion(
        watchDetail: org.siloserver.silo.model.catalog.WatchDetail,
        preferredFileId: Int?,
        preferredQuality: String?,
    ): Int {
        if (watchDetail.versions.isEmpty()) return 0
        if (preferredFileId != null) {
            val index = watchDetail.versions.indexOfFirst { it.fileId == preferredFileId }
            if (index >= 0) return index
        }
        val selected = selectPlaybackVersion(
            versions = watchDetail.versions,
            lastFileId = watchDetail.userData?.lastFileId,
            preferredQuality = preferredQuality,
            variants = watchDetail.playbackVariants,
        )
        return watchDetail.versions.indexOfFirst { it.fileId == selected.fileId }.takeIf { it >= 0 } ?: 0
    }

    /**
     * Offline-first playback path. Returns true (and populates UiState with a
     * file:// stream URL) when the requested content has a completed local
     * download whose bytes are still on disk. Returning false means the
     * caller should run the normal server-backed flow.
     *
     * Best-effort metadata: we try to fetch [org.siloserver.silo.repository.CatalogRepository.getWatchDetail]
     * for the title / subtitle, but tolerate failure (true offline). The
     * server-side session start, lifecycle reporter, and intro-skip observer
     * are skipped — none of them work without network and none are required
     * to actually play the local bytes.
     */
    private suspend fun tryLocalPlayback(
        contentId: String,
        preferredFileId: Int?,
        /** False when the viewer picked [preferredFileId]: a saved copy of another version is not it. */
        allowOtherFile: Boolean,
        resumePositionOverride: Double?,
        loadOwner: MobilePlayerLoadOwner,
        preservePaused: Boolean? = null,
        loadStartPlayIntentRevision: Long = playIntentRevision,
        trackChoices: LocalTrackChoices? = null,
    ): Boolean {
        val watchOwner = catalogRepository.captureWatchAuthority()
        if (!ownsLoad(loadOwner)) return false
        // Server and account read together, before the profile read and the
        // lookup suspend; a switch meanwhile drops the result.
        val lookupServerId = serverRegistry.activeServerId.value
        val lookupAccountId = serverRegistry.activeAccountId.value
        val media = withContext(Dispatchers.IO) {
            val (serverId, profileId) = resolveDownloadScope()
            offlineMediaResolver.findLocalMedia(
                serverId = serverId,
                accountId = lookupAccountId.orEmpty(),
                profileId = profileId,
                contentId = contentId,
                requestedFileId = preferredFileId,
                allowFallback = allowOtherFile,
            )
        }
        if (!ownsLoad(loadOwner)) return false
        if (serverRegistry.activeServerId.value != lookupServerId || serverRegistry.activeAccountId.value != lookupAccountId) return false
        media ?: return false
        if ((profileRepository.getActiveProfileId() ?: DownloadEnqueuer.DEFAULT_PROFILE_ID) != media.profileId) return false
        val localTrackChoiceOwner = watchOwner?.takeIf { it.serverId == media.serverId && it.profileId == media.profileId }
        val sidecar = media.sidecar
        val fileId = media.fileId

        // Best-effort online metadata (richer fields: intro/credits/chapters).
        // Network failure is fine; the sidecar already has title + poster
        // so airplane-mode playback still has something to render.
        val unsentBefore = userItemStatePort.localPosition(contentId, fileId)
        if (!ownsLoad(loadOwner)) return false
        val watchDetail = loadLocalWatchMetadata(
            catalogRepository, watchOwner, media.serverId, media.profileId, contentId,
            libraryId = browseLibraryId,
            fileId = fileId,
        ) { ownsLoad(loadOwner) }
        if (!ownsLoad(loadOwner)) return false
        val localPos = if (watchDetail == null) {
            // No live server answer: a position sent without a reply is still the
            // newest this device knows.
            userItemStatePort.localPosition(contentId, fileId, includeSent = true)
        } else {
            userItemStatePort.localPosition(contentId, fileId) ?: unsentBefore?.let { before ->
                // The server took it while the detail was loading, so that answer can
                // predate it: read the server's position again, unless a newer local
                // one was queued meanwhile.
                val reread = loadLocalWatchMetadata(
                    catalogRepository, watchOwner, media.serverId, media.profileId, contentId,
                    libraryId = browseLibraryId,
                    fileId = fileId,
                ) { ownsLoad(loadOwner) }?.userData?.positionSeconds
                userItemStatePort.localPosition(contentId, fileId) ?: reread ?: before
            }
        }
        if (!ownsLoad(loadOwner)) return false
        val title = watchDetail?.title ?: sidecar.title
        val subtitle = watchDetail?.let { buildSubtitle(it) } ?: sidecar.subtitle.orEmpty()
        val versions = watchDetail?.versions?.takeIf { it.isNotEmpty() }
            ?: listOf(
                org.siloserver.silo.model.catalog.FileVersion(fileId = fileId),
            )
        val selectedIndex = versions.indexOfFirst { it.fileId == fileId }
            .coerceAtLeast(0)
        // Markers belong to one file; never borrow another version's. Without the
        // server's row for this file, the ones saved with the download stand in.
        val serverVersion = watchDetail?.versions?.firstOrNull { it.fileId == fileId }
        // A local position exists only while it is still waiting to reach the
        // server, so it is the newest this device knows; otherwise the server's,
        // and offline the server's last answer this device saved.
        val detailPos = localPos ?: watchDetail?.userData?.positionSeconds
            ?: catalogRepository.takeIf { watchDetail == null }?.getCachedItemDetail(contentId)?.userData?.positionSeconds
        val startPos = resolvePlaybackStartPosition(
            overridePosition = resumePositionOverride,
            sessionPosition = 0.0,
            detailPosition = detailPos,
        )
        val artworkUrl = watchDetail?.backdropUrl?.takeIf { url -> url.isNotBlank() }
            ?: watchDetail?.posterUrl?.takeIf { url -> url.isNotBlank() }
            ?: sidecar.posterUrl?.takeIf { url -> url.isNotBlank() }

        // Downloads that captured their offline manifest describe the local
        // file's own audio tracks (positions in the file) and carry saved
        // subtitle sidecars. Older downloads keep the catalog audio rows and
        // have no sidecars.
        val offlineTracks = sidecar.offlineTracks
        val offlineAudioTracks = offlineTracks?.audioTracks.orEmpty()
        val offlineAudioByPosition = offlineTracks?.audioByPosition == true && offlineAudioTracks.isNotEmpty()
        val localAudioTracks = offlineAudioTracks.ifEmpty { versions[selectedIndex].audioTracks.orEmpty() }
        // The selected version carries the same rows: cast, replans and the
        // subtitle context read audio indexes from it.
        val localVersions = if (offlineAudioTracks.isNotEmpty()) {
            versions.mapIndexed { index, version ->
                if (index == selectedIndex) version.copy(audioTracks = offlineAudioTracks) else version
            }
        } else {
            versions
        }
        // Another try at the same file goes on with the tracks it failed with.
        val retained = trackChoices?.takeIf { it.fileId == fileId }
        val localSelectedAudio = retained?.audioPosition?.takeIf { it in localAudioTracks.indices }
            ?: offlineTracks?.defaultAudioPosition()
            ?: 0
        val sidecarSubtitles = withContext(Dispatchers.IO) {
            offlineSidecarSubtitleRows(offlineTracks?.subtitles.orEmpty())
        }
        val subtitlePreferences = offlineSubtitlePreferences(watchDetail)
        if (!ownsLoad(loadOwner)) return false

        val published = loadOwners.runIfOwned(loadOwner) {
            trackChoiceOwner = localTrackChoiceOwner
            localPlaybackRunStartedAtMs = System.currentTimeMillis()
            localEndCreditsStartSeconds = offlineTracks?.endCreditsStartSeconds
            localIsEpisode = sidecar.mediaType == DownloadMediaType.TvShow.wire
            val mountGeneration = expectNextMediaMount()
            val preservesNextUp = nextUpTransitionGate.expectMount(
                contentId = contentId,
                mountToken = mountGeneration,
            )
            _uiState.update {
                val resolvedPaused = resolvePausedForLoad(
                    inWatchParty = false,
                    preservePaused = preservePaused,
                    loadStartPlayIntentRevision = loadStartPlayIntentRevision,
                    currentPaused = it.isPaused,
                )
                it.copy(
                isLoading = false,
                error = null,
                title = title,
                subtitle = subtitle,
                subtitleEpisode = watchDetail?.let(::episodeSubtitle),
                episodeLabels = watchDetail?.episodeLabels,
                episodeAirDate = watchDetail?.airDate,
                // A movie's stored download subtitle is its year as digits.
                subtitleYear = if (watchDetail != null) subtitleYear(watchDetail) else sidecar.year?.takeIf { subtitle == it.toString() },
                contentType = watchDetail?.type,
                artworkUrl = artworkUrl,
                // Playback fields — file:// is read directly by Media3, no
                // server session needed.
                sessionId = null,
                streamUrl = media.uriString,
                playMethod = org.siloserver.silo.model.playback.PlayMethod.DIRECT,
                playbackPlan = null,
                requestHeaders = emptyMap(),
                authorizedMediaOriginSessionId = null,
                delivery = null,
                container = sidecar.container,
                serverUrl = "",   // unused for local files
                accessToken = "",
                startPosition = startPos,
                mediaMountGeneration = mountGeneration,
                position = startPos,
                bufferedPosition = 0.0,
                duration = serverVersion?.duration
                    ?: sidecar.durationSeconds
                    ?: 0.0,
                serverDuration = serverVersion?.duration
                    ?: sidecar.durationSeconds
                    ?: 0.0,
                isPlaying = !resolvedPaused,
                isPaused = resolvedPaused,
                isBuffering = false,
                versions = localVersions,
                selectedVersionIndex = selectedIndex,
                audioTracks = localAudioTracks,
                // Saved sidecars mount with the file. Text tracks inside the
                // file join the list once Media3 reports them
                // (onLocalMediaTracksChanged).
                subtitleTracks = sidecarSubtitles,
                selectedAudioIndex = localSelectedAudio,
                selectedSubtitleIndex = -1,
                committedSubtitleIdentity = SubtitleIdentity.Off,
                pendingSubtitleIdentity = null,
                localSubtitleMountIdentity = null,
                subtitleApplying = false,
                offlineAudioByPosition = offlineAudioByPosition,
                intro = serverVersion?.intro,
                credits = serverVersion?.credits,
                recap = serverVersion?.recap,
                preview = serverVersion?.preview,
                markerSegments = if (serverVersion != null) serverVersion.markerSegments else offlineTracks?.markers,
                chapters = versions[selectedIndex].chapters.orEmpty().ifEmpty { sidecar.chapters.orEmpty() },
                seriesId = watchDetail?.seriesId,
                seasonNumber = watchDetail?.seasonNumber,
                episodeNumber = watchDetail?.episodeNumber,
                nextEpisode = it.nextEpisode.takeIf { preservesNextUp },
                showUpNext = it.showUpNext && preservesNextUp,
                isNextUpTransitioning = preservesNextUp,
                upNextVideoEnded = it.upNextVideoEnded && preservesNextUp,
                upNextOverCredits = false,
                upNextEarlyEnd = null,
                upNextCountdownSeconds = null,
                preferredAudioLanguage = null,
                preferredTextLanguage = null,
                offlineSubtitleLanguage = subtitlePreferences.preferredLanguage,
                subtitleRefreshNonce = 0,
                )
            }
            localSubtitleState = LocalSubtitleState(
                contentId = contentId,
                mountGeneration = mountGeneration,
                preferences = subtitlePreferences,
                retained = retained?.subtitle,
            )
            mobileSubtitleTransactions.resetContent(
                context = mobileSubtitleContext(_uiState.value),
                committedIdentity = SubtitleIdentity.Off,
            )
            Log.i(
                TAG,
                "tryLocalPlayback: serving ${media.displayName} (${media.sizeBytes}B) for content=$contentId " +
                    "(sidecar id=${sidecar.record.id}) offlineAudio=${offlineAudioTracks.size} " +
                    "sidecarSubtitles=${sidecarSubtitles.size}",
            )
        }

        // Media3 picks its own default from the file's tracks, so the intent
        // has to exist here too or a multi-audio download cannot be corrected.
        // With manifest data the default is the manifest's pick (the viewer's
        // preferred language when the file has it); legacy downloads keep 0.
        if (_uiState.value.audioTracks.isNotEmpty()) setDesiredAudio(localSelectedAudio, explicit = false)
        return published
    }

    override fun onCleared() {
        // The RETAINED token first, for the reason onExit gives. An explicit
        // back/remote exit
        // calls onExit() before navigation, which clears sessionId — so by the
        // time onCleared runs, a "snapshot" of UI state is already null, and a
        // null token disables the ownership guard and stops whatever session is
        // current. That is precisely the session a replacement screen may have
        // just adopted.
        val clearedSessionId = retainedOwnedSessionId ?: _uiState.value.sessionId
        org.siloserver.silo.common.player.LiveSeekLimit.release(this)
        playbackSessionManager.detachDirectRecoveryTarget(directRecovery)
        org.siloserver.silo.common.player.debug.PlaybackDebugState.screenError = null
        org.siloserver.silo.common.player.ActivePlaybackFile.clear(_uiState.value.mediaFileId)
        loadOwners.invalidate()
        loadJob?.cancel()
        loadJob = null
        mobileSubtitleTransactions.requestDurableFinalPersistence()
        mobileSubtitleTransactions.invalidate()
        onExit()
        // viewModelScope is cancelling here, so onExit's ordered stop may not run.
        // The gate is what decides: if that stop already claimed teardown this
        // is a no-op, and otherwise the app-scoped async stop takes ownership.
        // Qualified for the same reason as the ordered stop above: by the time
        // onCleared runs, a replacement screen may already own playback.
        clearedSessionId?.let { lifecycleTeardown.stopDetached(expectedSessionId = it) }
        controlsHideJob?.cancel()
        introObserverJob?.cancel()
        segmentObserverJob?.cancel()
        lifecycleObserverJob?.cancel()
        searchJob?.cancel()
        aiJobHandle?.cancel()
        upNextCountdownJob?.cancel()
        introAutoSkipController.reset()
        segmentSkipController.reset()
        resetBufferingQuality()
        super.onCleared()
    }

    // ---- Local (downloaded) subtitle discovery ---------------------------------

    /**
     * Subtitle state of the downloaded file being played: the preferences to
     * auto-select with, the file's own text tracks last listed, and whether auto-selection still
     * has to run. Text tracks inside the file are only known once Media3 has
     * parsed it, so the menu is completed, and auto-selection runs, from the
     * first track snapshot of this mount.
     */
    private data class LocalSubtitleState(
        val contentId: String,
        val mountGeneration: Long,
        val preferences: OfflineSubtitlePreferences,
        /** What this file showed before a retry, Off included; it replaces the auto-selection. */
        val retained: SubtitleIdentity? = null,
        val embeddedTracks: List<MountedSubtitleTrack>? = null,
        val autoSelectionPending: Boolean = true,
    )

    private var localSubtitleState: LocalSubtitleState? = null

    /**
     * Called by PlayerScreen with every Media3 track snapshot of the current
     * mount. Only acts for a downloaded file this ViewModel mounted: adds the
     * file's own text tracks to the subtitle menu and runs the one-time
     * preference-based subtitle auto-selection.
     */
    internal fun onLocalMediaTracksChanged(
        mediaId: String?,
        textTracks: List<MountedSubtitleTrack>,
        hasTracks: Boolean,
    ) {
        val local = localSubtitleState ?: return
        val state = _uiState.value
        if (!state.isLocalFilePlayback()) return
        if (state.contentId != local.contentId || state.mediaMountGeneration != local.mountGeneration) return
        if (mediaId != null && mediaId != local.contentId) return
        // An empty snapshot is the gap between mounts, not a file without tracks.
        if (!hasTracks) return

        var current = local
        if (current.embeddedTracks != textTracks) {
            val embedded = localEmbeddedSubtitleRows(textTracks)
            _uiState.update {
                // Replace only the rows for the file's own tracks; the saved
                // sidecars (and anything else already listed) stay as they are.
                val rows = embedded + it.subtitleTracks.filterNot(PlayerSubtitleInfo::isLocalEmbeddedSubtitleRow)
                it.copy(
                    subtitleTracks = rows,
                    selectedSubtitleIndex = resolveMobileSubtitleOrdinal(it.committedSubtitleIdentity, rows) ?: -1,
                )
            }
            current = current.copy(embeddedTracks = textTracks)
            localSubtitleState = current
            mobileSubtitleTransactions.updatePlaybackContext(mobileSubtitleContext(_uiState.value))
        }
        if (!current.autoSelectionPending) return
        localSubtitleState = current.copy(autoSelectionPending = false)

        val published = _uiState.value
        val identity = current.retained
            ?.takeIf { resolveMobileSubtitleOrdinal(it, published.subtitleTracks) != null }
            ?: autoSelectedLocalSubtitle(published, current.preferences)
            ?: return
        if (identity == published.committedSubtitleIdentity) return
        Log.i(TAG, "local subtitle selection applied")
        mobileSubtitleTransactions.updatePlaybackContext(mobileSubtitleContext(published))
        mobileSubtitleTransactions.select(identity)
    }

    private fun autoSelectedLocalSubtitle(
        published: PlayerUiState,
        preferences: OfflineSubtitlePreferences,
    ): SubtitleIdentity? {
        val selection = resolveMobileAutoSubtitleSelection(
            audioTracks = published.audioTracks,
            selectedAudioIndex = published.selectedAudioIndex,
            subtitles = published.subtitleTracks,
            preferredLanguage = preferences.preferredLanguage,
            subtitleMode = preferences.mode,
            showForcedSubtitles = preferences.showForced,
            fallbackLanguage = preferences.fallbackLanguage,
        )
        return when (selection) {
            is MobileSubtitleAutoSelection.Select ->
                published.subtitleTracks.getOrNull(selection.ordinal)?.let(::mobileSubtitleIdentity)
            MobileSubtitleAutoSelection.Disable,
            MobileSubtitleAutoSelection.NoChange,
            -> null
        }
    }

    /**
     * Subtitle preferences for offline playback, resolved the way the online
     * starter does: the server's effective values for this item when the
     * detail could be read, then the cached active profile, then the
     * defaults. Nothing here waits on the server, so an unreachable one cannot
     * delay the local file.
     */
    private suspend fun offlineSubtitlePreferences(
        watchDetail: org.siloserver.silo.model.catalog.WatchDetail?,
    ): OfflineSubtitlePreferences {
        // Empty is the viewer's own None, which the profile's language must not replace.
        val language = watchDetail?.effectiveSubtitleLanguage
        val mode = watchDetail?.effectiveSubtitleMode.orNullIfBlank()
        val forced = watchDetail?.effectiveShowForcedSubtitles
        val profile = if (language == null || mode == null || forced == null) {
            val activeId = profileRepository.getActiveProfileId()
            activeProfileStore?.activeProfile?.value?.takeIf { it.id == activeId }
        } else {
            null
        }
        return OfflineSubtitlePreferences(
            preferredLanguage = (language ?: profile?.subtitleLanguage).orNullIfBlank(),
            mode = mode ?: profile?.subtitleMode.orNullIfBlank(),
            showForced = forced ?: profile?.showForcedSubtitles ?: true,
            fallbackLanguage = if (watchDetail != null) {
                watchDetail.effectiveSubtitleFallbackLanguage
            } else {
                profile?.subtitleFallbackLanguage
            }.orNullIfBlank(),
        )
    }

    private suspend fun resolveDownloadScope(): Pair<String, String> {
        val serverId = serverRegistry.activeServerId.value ?: DownloadEnqueuer.DEFAULT_SERVER_ID
        val profileId = profileRepository.getActiveProfileId() ?: DownloadEnqueuer.DEFAULT_PROFILE_ID
        return serverId to profileId
    }
}

/**
 * How long `isPlaying == false` must hold before it counts as a pause rather
 * than a rebuffer, for the intro prompt's timer. The spec's
 * PLAYBACK_PAUSE_GRACE_MS; TV carries the same constant.
 */
private const val PLAYBACK_PAUSE_GRACE_MS = 1_500L

/** Snapshots to let a local audio switch take before asking the server. */
private const val MAX_LOCAL_AUDIO_ATTEMPTS = 3

/**
 * A downloaded file mounted by the offline-first path: a local URI with no
 * server session or playback plan behind it.
 */
/**
 * The session the network follower moves, playing at [active]; null when
 * there is no server session, it plays a download, it is in a Watch Party, or
 * the viewer picked a fixed rung in the player (or the route named one), which
 * a network change must not override. Auto picked in the player is not a
 * fixed pick: the session keeps following, with only its cap moving.
 */
internal fun settingsFollowedQuality(
    sessionId: String?,
    playsDownload: Boolean,
    inRoom: Boolean,
    pickedQuality: String?,
    active: PlaybackQualityPair?,
): FollowedSession? {
    if (sessionId == null || playsDownload || inRoom || active == null) return null
    return when (videoQualityPreference(pickedQuality)) {
        null -> FollowedSession(sessionId, active)
        PLAYBACK_QUALITY_AUTO -> FollowedSession(sessionId, active, autoPicked = true)
        else -> null
    }
}

internal fun PlayerViewModel.PlayerUiState.isLocalFilePlayback(): Boolean {
    val url = streamUrl ?: return false
    return sessionId == null && playbackPlan == null &&
        (url.startsWith("file://") || url.startsWith("content://"))
}

internal fun authoritativePlaybackSubtitleOrdinal(
    serverIndex: Int?,
    playbackTracks: List<PlayerSubtitleInfo>,
): Int? = when (serverIndex) {
    null -> -1
    -1 -> -1
    else -> playbackTracks.indexOfFirst { it.index == serverIndex }
        .takeIf { it >= 0 }
}

/**
 * Whether a quality picked earlier carries into this load. It does for a
 * reload of the same title outside a room, unless the route itself names a
 * quality, and for a reload inside the same room epoch. Any other title or
 * room epoch starts from the route's quality.
 */
internal fun keepsPickedQuality(
    contentId: String,
    previousContentId: String?,
    routeNamesQuality: Boolean,
    room: WatchPartyPlaybackContext?,
    currentRoom: WatchPartyPlaybackContext?,
): Boolean = if (room == null) {
    contentId == previousContentId && !routeNamesQuality
} else {
    currentRoom != null &&
        currentRoom.roomId == room.roomId &&
        currentRoom.selectionRevision == room.selectionRevision
}

/** A failed AI subtitle job's reason; [id] keeps repeated identical reasons distinct. */
data class AiJobFailure(val id: Long, val message: PlayerMessage)

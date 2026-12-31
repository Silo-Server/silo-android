package org.siloserver.silo.tv.ui.screens.player

import androidx.annotation.StringRes
import org.siloserver.silo.common.player.isDirectUnavailable
import org.siloserver.silo.common.settings.reconcileStart
import org.siloserver.silo.common.settings.audioResetToAutoPending
import android.util.Log
import androidx.media3.common.util.UnstableApi
import org.siloserver.silo.common.network.ServerReachabilityMonitor
import org.siloserver.silo.common.player.startBandwidthCapKbps
import org.siloserver.silo.common.player.PlaybackCapabilityDetector
import org.siloserver.silo.common.player.PlaybackSessionLifecycle
import org.siloserver.silo.common.player.PlaybackSessionManager
import org.siloserver.silo.common.player.StartParams
import org.siloserver.silo.common.player.TrackSelectionPresets
import org.siloserver.silo.common.player.VideoSessionStartV3
import org.siloserver.silo.common.player.video.VideoPlaybackStartRequest
import org.siloserver.silo.common.player.video.VideoPlaybackStartResult
import org.siloserver.silo.common.player.video.VideoPlaybackStarter
import org.siloserver.silo.common.player.video.forVideoSource
import org.siloserver.silo.common.player.video.PlaybackDiagnosticsCode
import org.siloserver.silo.common.player.video.EpisodeSelectionHandoff
import org.siloserver.silo.common.player.video.EpisodeSubtitleIntent
import org.siloserver.silo.common.player.video.ResolvedEpisodeSelection
import org.siloserver.silo.common.player.video.resolveEpisodeSourceIntent
import org.siloserver.silo.common.player.video.EpisodeAudioCandidate
import org.siloserver.silo.common.player.video.EpisodeAudioIntent
import org.siloserver.silo.common.player.video.EpisodeAudioMode
import org.siloserver.silo.common.player.video.resolveEpisodeAudioIntent
import org.siloserver.silo.common.player.video.resolveEpisodeSubtitleIntent
import org.siloserver.silo.common.player.video.resolvedPlaybackDelivery
import org.siloserver.silo.common.player.video.serverTerminalUserMessage
import org.siloserver.silo.common.player.video.channelRefusalMessageRes
import org.siloserver.silo.common.player.video.terminalUserMessageRes
import org.siloserver.silo.common.player.video.shouldReachServerForPlayback
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.common.settings.dolbyVisionPolicySnapshot
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.playback.ClientCodecCapabilities
import org.siloserver.silo.model.playback.applyResumeRewind
import org.siloserver.silo.model.playback.authorizedMediaOriginSessionId
import org.siloserver.silo.model.playback.buildPlaybackSubtitleChoices
import org.siloserver.silo.model.playback.effectiveSubtitleFallback
import org.siloserver.silo.model.playback.enrichAuthoritativePlaybackSubtitleChoices
import org.siloserver.silo.model.playback.isExplicitStartOver
import org.siloserver.silo.playback.firstPlaybackPart
import org.siloserver.silo.model.playback.resolvePlaybackStartRequestPosition
import org.siloserver.silo.model.playback.resolvePlaybackStartPosition
import org.siloserver.silo.model.playback.videoQualityPreference
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.playback.orNullIfBlank
import org.siloserver.silo.playback.selectPlaybackVersion
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.ProfileRepository
import org.siloserver.silo.repository.port.UserItemStatePort
import org.siloserver.silo.tv.BuildConfig
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import org.siloserver.silo.model.profile.ActiveProfileStore
import org.siloserver.silo.common.player.launchMediaPrewarm
import org.siloserver.silo.common.player.video.SERVER_TERMINAL_FALLBACK_MESSAGE

@UnstableApi
class TvVideoPlaybackStarter(
    private val catalogRepository: CatalogRepository,
    private val playbackSessionManager: PlaybackSessionManager,
    private val profileRepository: ProfileRepository,
    private val capabilityDetector: PlaybackCapabilityDetector,
    private val playerSettingsStore: PlayerSettingsStore,
    private val sessionLifecycle: PlaybackSessionLifecycle,
    private val reachabilityMonitor: ServerReachabilityMonitor,
    private val userItemStatePort: UserItemStatePort,
    /** Lays a series subtitle choice that has not landed yet over the server's answer. */
    private val seriesTrackChoiceWriter: org.siloserver.silo.common.settings.SeriesTrackChoiceWriter? = null,
    /** Optional in-memory active profile, used when the live `/profiles` read fails. */
    private val activeProfileStore: ActiveProfileStore? = null,
    /** Optional media OkHttp client to pre-warm idle TCP/TLS sockets in parallel with start. */
    private val mediaTransportClient: okhttp3.OkHttpClient? = null,
) : VideoPlaybackStarter {

    private suspend fun cachedOriginalLanguage(contentId: String, seriesId: String?): String? = try {
        catalogRepository.getCachedItemDetail(contentId)?.originalLanguage.orNullIfBlank()
            ?: seriesId?.let { catalogRepository.getCachedItemDetail(it)?.originalLanguage.orNullIfBlank() }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    override suspend fun start(request: VideoPlaybackStartRequest): VideoPlaybackStartResult {
        // Pre-play gate: don't launch a doomed server session when the origin is
        // unreachable (issue #33). TV is streaming-only (no local downloads), so
        // an Unreachable status here always means playback can't proceed.
        if (!shouldReachServerForPlayback(reachabilityMonitor, request.force)) {
            return VideoPlaybackStartResult.ServerUnreachable(request.contentId)
        }
        // A committed play from the server: Silo Direct starts its engine.
        if (request.sendsPlayIntent()) org.siloserver.silo.common.direct.SiloDirect.playCommitted()
        val expectedMetadataOwner = catalogRepository.captureWatchAuthority()
            ?: return failure(request.contentId, TvPlayerErrors.METADATA_NEEDS_PROFILE, diagnosticsCode = PlaybackDiagnosticsCode.NOT_AUTHENTICATED)
        suspend fun ownerCurrent(): Boolean {
            val valid = catalogRepository.isWatchAuthorityCurrent(expectedMetadataOwner)
            currentCoroutineContext().ensureActive()
            return valid
        }
        var unpublishedSessionId: String? = null
        var lifecycleAdopted = false
        return try {
            // Beside /watch and admission: the player pool keeps its own
            // sockets, which age out while the user browses.
            mediaTransportClient?.let { client ->
                launchMediaPrewarm(client = client, originUrl = expectedMetadataOwner.serverUrl)
            }
            var audioResetToAuto = false
            val landedBefore = seriesTrackChoiceWriter?.landedWrites ?: 0L
            val activeProfileIdHint = profileRepository.getActiveProfileId()
            val cachedProfile = activeProfileIdHint?.let { id ->
                activeProfileStore?.activeProfile?.value?.takeIf { it.id == id }
            }
            // A different title can load its metadata while the old session saves progress.
            // Admission still waits for teardown. A restart needs the freshly saved position.
            val (ownershipEpoch, inputs) = coroutineScope {
                val restarting = sessionLifecycle.isCurrentTitle(request.contentId)
                val ownership = async { sessionLifecycle.acquireOwnershipEpoch() }
                val watchDeferred = async {
                    if (restarting) ownership.await()
                    catalogRepository.getWatchDetail(request.contentId, expectedMetadataOwner, request.libraryId)
                }
                // Fresh every start: the profile's language and subtitle
                // preferences may have been edited on another client. It runs
                // beside /watch, so the cached copy is only a fallback.
                val profileDeferred = async {
                    profileRepository.getActiveProfile() ?: cachedProfile
                }
                val capsDeferred = async {
                    val dv = playerSettingsStore.dolbyVisionPolicySnapshot()
                    val forceHdr = playerSettingsStore.forceHdrPassthroughFlow.first()
                    dv to capabilityDetector.detect(dolbyVision = dv, forceHdrPassthrough = forceHdr)
                }
                val (dv, caps) = capsDeferred.await()
                ownership.await() to TvStartQuad(watchDeferred.await(), profileDeferred.await(), dv, caps)
            }
            val (watchResult, activeProfile, dolbyVision, precomputedCapabilities) = inputs
            val watchDetail = when (val r = watchResult) {
                is ApiResult.Success -> {
                    // An Auto set here and not landed: checked before and after
                    // the flush, which can land it after its overlay is taken.
                    val key = org.siloserver.silo.model.playback.seriesTrackChoiceKey(r.data.seriesId, r.data.contentId)
                    suspend fun resetPending() = key?.let { seriesTrackChoiceWriter?.audioResetToAutoPending(it) } == true
                    audioResetToAuto = resetPending()
                    val reconciled = seriesTrackChoiceWriter?.reconcileStart(landedBefore, r.data) {
                        (catalogRepository.getWatchDetail(request.contentId, expectedMetadataOwner, request.libraryId) as? ApiResult.Success)?.data
                    } ?: r.data
                    audioResetToAuto = audioResetToAuto || resetPending()
                    reconciled
                }
                is ApiResult.Error -> return failure(
                    request.contentId,
                    TvPlayerErrors.LOAD_FAILED_PREFIX + r.message,
                    diagnosticsCode = PlaybackDiagnosticsCode.CATALOG,
                )
                is ApiResult.NetworkError -> return failure(
                    request.contentId,
                    TvPlayerErrors.NETWORK_PREFIX + r.exception.message,
                    r.exception,
                    PlaybackDiagnosticsCode.NETWORK,
                )
            }
            if (watchDetail.versions.isEmpty()) {
                return failure(
                    request.contentId,
                    TvPlayerErrors.NO_VERSIONS,
                    diagnosticsCode = PlaybackDiagnosticsCode.NO_VERSIONS,
                )
            }

            val serverUrl = playbackSessionManager.getServerUrl()
            // Never "original" for video: older servers read it as never convert.
            val preferredQuality = videoQualityPreference(
                request.preferredQualityOverride ?: playerSettingsStore.preferredQualityFlow.first(),
            )
            val playbackQualityIntent = videoQualityPreference(request.playbackQualityIntent) ?: preferredQuality
            // What a renewal may carry over: a quality picked in the player or
            // named by the route, never one that came from the saved settings.
            val carriedQuality = videoQualityPreference(request.playbackQualityIntent)
                ?: videoQualityPreference(request.preferredQualityOverride)
            val room = request.room
            if (room != null && watchDetail.versions.none { it.fileId == room.fileId }) {
                return failure(
                    request.contentId,
                    TvPlayerErrors.WATCH_PARTY_VERSION_UNAVAILABLE,
                    diagnosticsCode = PlaybackDiagnosticsCode.NO_VERSIONS,
                )
            }
            val channel = request.channel
            val channelResume = request.channelResume()
            val channelVersion = channel?.choose(watchDetail.versions, watchDetail.playbackVariants, preferredQuality)
            if (channel != null && channelVersion == null) {
                return failure(
                    request.contentId,
                    TvPlayerErrors.NO_VERSIONS,
                    diagnosticsCode = PlaybackDiagnosticsCode.NO_VERSIONS,
                )
            }
            // A file selected on the phone can disappear while the TV picker is open.
            // Its resume point and track indices cannot be applied to a substitute.
            if (room == null && request.versionChosen && request.preferredFileId != null &&
                watchDetail.versions.none { it.fileId == request.preferredFileId }
            ) {
                return failure(
                    request.contentId,
                    TvPlayerErrors.NO_VERSIONS,
                    diagnosticsCode = PlaybackDiagnosticsCode.NO_VERSIONS,
                )
            }
            val allowAlternateVersions = request.allowAlternateVersions()
            val resolvedEpisodeSelection = resolveTvPlaybackStartSelection(
                // A room plays exactly its file; never a preferred or remembered one.
                preferredFileId = room?.fileId ?: channelVersion?.fileId ?: request.preferredFileId,
                episodeSelectionHandoff = request.episodeSelectionHandoff,
                targetVersions = watchDetail.versions,
                targetLastFileId = watchDetail.userData?.lastFileId,
                preferredQuality = preferredQuality,
                fromBeginning = isExplicitStartOver(request.resumePositionOverride),
                targetVariants = watchDetail.playbackVariants,
                preferredSubtitleLanguage = watchDetail.effectiveSubtitleLanguage,
                subtitleMode = watchDetail.effectiveSubtitleMode,
                fallbackSubtitleLanguage = watchDetail.effectiveSubtitleFallbackLanguage,
            )
            val version = watchDetail.versions.first { it.fileId == resolvedEpisodeSelection.fileId }
            // The server rejects -1, while the Ready result retains it for the
            // client-side Media3 selection that represents explicit Off.
            val serverSubtitleTrackIndex = resolveTvServerSubtitleTrackIndex(
                episodeSelectionHandoff = request.episodeSelectionHandoff,
                resolvedEpisodeSelection = resolvedEpisodeSelection,
                requestedSubtitleTrackIndex = request.subtitleTrackIndex,
            )
            val profileId = activeProfile?.id ?: activeProfileIdHint ?: profileRepository.getActiveProfileId()
                ?: return failure(
                    request.contentId,
                    TvPlayerErrors.NO_PROFILE,
                    diagnosticsCode = PlaybackDiagnosticsCode.NO_ACTIVE_PROFILE,
                )
            val configuredAudioLanguage = playerSettingsStore.audioLanguageFlow
                .first().ifBlank { null }
            val preferredAudioLanguage = configuredAudioLanguage
                ?: activeProfile?.language.orNullIfBlank()
            val carriedAudioIndex = resolvedEpisodeSelection.audioTrackIndex
            val unresolvedCarriedChoice = request.episodeSelectionHandoff
                ?.audio
                ?.mode == EpisodeAudioMode.TRACK && carriedAudioIndex == null
            val durableAudioFingerprint = if (
                request.audioTrackIndex == null &&
                carriedAudioIndex == null &&
                !unresolvedCarriedChoice
            ) {
                userItemStatePort.localTrackSelection(request.contentId, version.fileId)
                    ?.audioFingerprint
            } else {
                null
            }
            val accessToken = playbackSessionManager.getAccessToken()
                ?: return failure(
                    request.contentId,
                    TvPlayerErrors.NOT_AUTHENTICATED,
                    diagnosticsCode = PlaybackDiagnosticsCode.NOT_AUTHENTICATED,
                )

            val playbackContext = capabilityDetector.detectPlaybackContext(
                formFactor = "tv",
                appVersion = BuildConfig.VERSION_NAME,
                dolbyVision = dolbyVision,
                capabilities = precomputedCapabilities,
            )
            val capabilities = precomputedCapabilities.forVideoSource(version)
            // With no language set, or Original language, look for the item's
            // original language (a series' for an episode) before the default
            // track. Read from the detail cache only; unknown leaves the
            // file's default-flagged track to decide.
            val effectivePreferredAudioLanguage = TrackSelectionPresets.effectivePreferredAudioLanguage(
                settingsLanguage = preferredAudioLanguage,
                profileLanguage = activeProfile?.language,
                originalLanguage = cachedOriginalLanguage(watchDetail.contentId, watchDetail.seriesId),
            )
            // Explicit and carried choices win, then the server's effective
            // track (the profile's series choice). Otherwise resolve the
            // automatic language + quality policy against the detected device
            // capabilities before asking the server for a plan.
            val startAudioTrackIndex = resolveTvInitialAudioTrackIndex(
                requestedAudioIndex = request.audioTrackIndex,
                carriedAudioIndex = carriedAudioIndex,
                unresolvedCarriedChoice = unresolvedCarriedChoice,
                tracks = version.audioTracks.orEmpty(),
                durableAudioFingerprint = durableAudioFingerprint,
                preferredAudioLanguage = effectivePreferredAudioLanguage,
                capabilities = capabilities,
                serverAudioTrackIndex = version.effectiveAudioTrackIndex,
                audioResetToAuto = audioResetToAuto,
            )
            // Skip-back-on-resume — see MobileVideoPlaybackStarter for the rationale.
            // Suppressed for Start Over / retry (request flag) and Watch Together
            // (roomId); the one rewound value drives both the server seek and the
            // player start so a transcode cut and the player position never disagree.
            val suppressRewind = request.suppressResumeRewind || request.roomId != null || room != null || channel != null ||
                org.siloserver.silo.model.playback.isExplicitStartOver(request.resumePositionOverride)
            // Per-profile setting (default 7; 0 = off). Read once per start.
            val rewindSeconds = playerSettingsStore.resumeRewindSecondsFlow.first().toDouble()
            fun rewound(position: Double?): Double? = position?.let {
                applyResumeRewind(
                    resolvedStartPosition = it,
                    isExplicitOverride = suppressRewind,
                    rewindSeconds = rewindSeconds,
                )
            }
            // A room starts at the room position, including an explicit zero;
            // personal resume never applies.
            // A channel starts where the channel is when this request is built.
            val startRequestPosition = room?.positionSeconds
                ?: request.channelStartPosition(channelResume)
                ?: request.resumePositionOverride?.takeIf { request.remoteAttempt != null }
                ?: rewound(
                resolvePlaybackStartRequestPosition(
                    overridePosition = request.resumePositionOverride,
                    detailPosition = watchDetail.userData?.positionSeconds,
                ),
            )

            // A rung picked in the player on this file keeps the cap that pick played at.
            val maxBitrateKbps = startBandwidthCapKbps(
                quality = playbackQualityIntent,
                fileId = version.fileId,
                picked = request.pickedQuality,
                saved = playerSettingsStore.maxBitrateKbpsFlow.first(),
            )
            if (!ownerCurrent() || profileId != expectedMetadataOwner.profileId || serverUrl != expectedMetadataOwner.serverUrl) {
                return failure(request.contentId, TvPlayerErrors.VIEWER_CHANGED_BEFORE_ADMISSION, diagnosticsCode = PlaybackDiagnosticsCode.START_REQUEST)
            }
            val v3Start = when (
                val r = playbackSessionManager.startVideoSessionV3(
                    fileId = version.fileId,
                    profileId = profileId,
                    capabilities = capabilities,
                    clientPlaybackContext = playbackContext,
                    // An explicit request wins; otherwise the audio the viewer
                    // chose in the previous episode travels here. Without this
                    // the carry-over resolved a track and then threw it away,
                    // and a dubbed household was returned to the server default
                    // at every automatic transition.
                    audioTrackIndex = startAudioTrackIndex,
                    subtitleTrackIndex = serverSubtitleTrackIndex,
                    qualityPreference = playbackQualityIntent,
                    startPosition = startRequestPosition,
                    // The bandwidth half of the quality choice. The server
                    // applies the cap only from what the request carries, so
                    // sending the resolution alone lets a capped preset stream
                    // at the bandwidth the user explicitly declined.
                    maxBitrateKbps = maxBitrateKbps,
                    deferPublication = true,
                    expectedMetadataOwner = expectedMetadataOwner,
                    allowAlternateVersions = allowAlternateVersions,
                    // Watch Party playback stays on the saved address, admission included, unless its attempt
                    // asks Silo Direct: the shared start decides that, for the request as for the stream.
                    allowsLocalRoute = request.roomId.isNullOrBlank() && room == null,
                    pausedTimeout = true,
                    // A channel play owns its progress, so the server writes no
                    // resume point, history or watched state for it.
                    progressPersistence = if (channel != null) {
                        org.siloserver.silo.model.playback.ProgressPersistenceV3.CLIENT
                    } else {
                        org.siloserver.silo.model.playback.ProgressPersistenceV3.SERVER
                    },
                    origin = org.siloserver.silo.model.playback.PLAYBACK_ORIGIN_TV.takeIf { channel != null },
                    headerAuthenticatedMedia = true,
                    watchPartyPreparation = room?.preparation,
                    remoteAttempt = request.remoteAttempt,
                    // A room member's start has no preparation without an up-next
                    // transition; it is a Watch Party start all the same.
                    watchParty = org.siloserver.silo.common.player.video.isWatchPartyStart(room != null, request.roomId),
                )
            ) {
                is ApiResult.Success -> r.data
                is ApiResult.Error -> if (r.code == 404 && channel?.fallBackToSchedule() == true) return start(request.onScheduledFile(channelResume)) else return failure(
                    request.contentId,
                    // direct_unavailable keeps the English it was answered with for the logs;
                    // the screen shows the Direct-unavailable stop.
                    if (r.isDirectUnavailable()) r.message else TvPlayerErrors.START_FAILED_PREFIX + r.message,
                    diagnosticsCode = PlaybackDiagnosticsCode.START_REQUEST,
                    directUnavailable = r.isDirectUnavailable(),
                )
                is ApiResult.NetworkError -> return failure(
                    request.contentId,
                    // A Direct plan that could not be opened carries no message: the catalog's
                    // "Playback is unavailable right now." stands in, translated, never "null".
                    if (r.exception is org.siloserver.silo.common.player.DirectPlanNotOpenedException) {
                        SERVER_TERMINAL_FALLBACK_MESSAGE
                    } else {
                        TvPlayerErrors.NETWORK_PREFIX + r.exception.message
                    },
                    r.exception,
                    PlaybackDiagnosticsCode.NETWORK,
                )
            }
            val readyV3 = when (v3Start) {
                is VideoSessionStartV3.Ready -> v3Start
                is VideoSessionStartV3.Terminal -> return failure(
                    request.contentId,
                    serverTerminalUserMessage(v3Start.message),
                    diagnosticsCode = PlaybackDiagnosticsCode.serverTerminal(v3Start.reason),
                    terminalReason = v3Start.reason,
                    messageRes = channelRefusalMessageRes(channel, v3Start.reason, watchDetail.versions)
                        ?: terminalUserMessageRes(v3Start),
                    retryable = v3Start.retryable,
                )
                VideoSessionStartV3.ServerUpgradeRequired -> return failure(
                    request.contentId,
                    TvPlayerErrors.SERVER_UPGRADE_MEDIA3,
                    diagnosticsCode = PlaybackDiagnosticsCode.SERVER_UPGRADE_REQUIRED,
                    retryable = false,
                )
            }
            val resolved = readyV3.session
            unpublishedSessionId = resolved.sessionId
            if (!ownerCurrent()) {
                discardUnpublishedSession(unpublishedSessionId, lifecycleAdopted)
                unpublishedSessionId = null
                return failure(request.contentId, TvPlayerErrors.VIEWER_CHANGED_AFTER_ADMISSION, diagnosticsCode = PlaybackDiagnosticsCode.START_REQUEST)
            }
            val effectiveFileId = resolved.mediaFileId.takeIf { it > 0 }
                ?: readyV3.plan.effectiveMediaFileId
                ?: version.fileId
            channel?.play(effectiveFileId)
            if ((room != null && effectiveFileId != room.fileId) ||
                (request.remoteAttempt != null && effectiveFileId != request.preferredFileId)
            ) {
                discardUnpublishedSession(unpublishedSessionId, lifecycleAdopted)
                unpublishedSessionId = null
                return failure(
                    request.contentId,
                    if (room != null) TvPlayerErrors.WATCH_PARTY_VERSION_MISMATCH else TvPlayerErrors.REMOTE_VERSION_MISMATCH,
                    diagnosticsCode = PlaybackDiagnosticsCode.START_REQUEST,
                )
            }
            val effectiveVersion = watchDetail.versions.firstOrNull { it.fileId == effectiveFileId }
            val resolvedDelivery = resolved.resolvedPlaybackDelivery()
            val resolvedStreamUrl = resolved.playbackPlan?.stream?.url
                ?.takeIf { it.isNotBlank() }
                ?: resolved.streamUrl
            mediaTransportClient?.let { client ->
                if ((resolvedStreamUrl.startsWith("http://") || resolvedStreamUrl.startsWith("https://")) &&
                    !org.siloserver.silo.network.isSameHttpOrigin(serverUrl, resolvedStreamUrl)
                ) {
                    launchMediaPrewarm(client = client, originUrl = resolvedStreamUrl, path = "/", useHead = true)
                }
            }

            // The server may reanchor an HLS stream at a non-zero movie time
            // while exposing a player timeline that begins at zero. Preserve
            // both coordinates so Media3 and the UI each receive the right one.
            val serverPlayerStartPos = readyV3.plan.timeline.playerStartSeconds
                .takeIf { it.isFinite() && it >= 0.0 }
                ?: resolved.position.coerceAtLeast(0.0)
            val playerStartPos = resolvePlaybackStartPosition(
                // A reanchored stream may legitimately expose player time 0
                // for a non-zero source time. Only Start Over's explicit zero
                // may override that server-defined player coordinate. A
                // channel's zero is a place in it, not a Start Over.
                overridePosition = request.resumePositionOverride
                    .takeIf { channel == null && isExplicitStartOver(it) },
                sessionPosition = serverPlayerStartPos,
                detailPosition = null,
            )
            val serverSourceStartPos = readyV3.plan.timeline.sourceStartSeconds
                .takeIf { it.isFinite() && it >= 0.0 }
                ?: resolved.position.coerceAtLeast(0.0)
            // A channel asked for a moment of the version it chose; the server's answer is in the one that plays.
            val sourceStartPos = if (channel != null) serverSourceStartPos else resolveTvSourceStartPosition(
                startRequestPosition = startRequestPosition,
                serverSourceStartPosition = serverSourceStartPos,
                playerStartPosition = playerStartPos,
            )

            val adopted = try {
                sessionLifecycle.adoptActiveSessionIfCurrent(
                    params = StartParams(
                        contentId = request.contentId,
                        fileId = effectiveFileId,
                        capabilities = readyV3.capabilities,
                        audioTrackIndex = resolved.audioTrackIndex,
                        subtitleTrackIndex = if (request.episodeSelectionHandoff != null) {
                            serverSubtitleTrackIndex
                        } else {
                            request.subtitleTrackIndex
                        },
                        qualityPreference = carriedQuality,
                        startPosition = sourceStartPos,
                        preparingParty = room?.preparation != null,
                        clientPlaybackContext = readyV3.clientPlaybackContext,
                        allowAlternateVersions = allowAlternateVersions,
                        writesProgress = request.channel == null,
                    ),
                    session = resolved,
                    deferPublication = true,
                    expectedOwnershipEpoch = ownershipEpoch,
                    expectedMetadataOwnerCurrent = ::ownerCurrent,
                )
            } catch (cancellation: CancellationException) {
                // The lifecycle owns acknowledged cleanup once adoption begins.
                unpublishedSessionId = null
                throw cancellation
            }
            if (!adopted) {
                unpublishedSessionId = null
                return failure(
                    request.contentId,
                    TvPlayerErrors.SUPERSEDED,
                    diagnosticsCode = PlaybackDiagnosticsCode.START_REQUEST,
                )
            }

            lifecycleAdopted = true
            if (!ownerCurrent()) {
                discardUnpublishedSession(unpublishedSessionId, lifecycleAdopted)
                unpublishedSessionId = null
                return failure(request.contentId, TvPlayerErrors.VIEWER_CHANGED_DURING_ADOPTION, diagnosticsCode = PlaybackDiagnosticsCode.START_REQUEST)
            }
            val result = VideoPlaybackStartResult.Ready(
                contentId = request.contentId,
                fileId = effectiveFileId,
                // A channel has one version: the one on air.
                versions = if (channel != null) listOfNotNull(effectiveVersion) else watchDetail.versions,
                fileResolution = effectiveVersion?.resolution
                    ?: readyV3.plan.effectiveRecipe.height?.let { "${it}p" },
                sessionId = resolved.sessionId,
                streamUrl = resolvedStreamUrl,
                playMethod = resolved.playMethod,
                playbackPlan = resolved.playbackPlan,
                playbackPlanV3 = readyV3.plan,
                requestHeaders = readyV3.plan.stream.effectiveRequestHeaders,
                authorizedMediaOriginSessionId = readyV3.plan.authorizedMediaOriginSessionId,
                delivery = resolvedDelivery,
                container = readyV3.plan.stream.container ?: effectiveVersion?.container,
                title = watchDetail.title,
                subtitle = null,
                artworkUrl = watchDetail.backdropUrl?.takeIf { it.isNotBlank() }
                    ?: watchDetail.posterUrl?.takeIf { it.isNotBlank() },
                startPositionSeconds = playerStartPos,
                sourceStartPositionSeconds = sourceStartPos,
                serverUrl = serverUrl,
                accessToken = accessToken,
                mediaFileId = effectiveFileId,
                audioTrackIndex = resolved.audioTrackIndex,
                // Protocol v3 source duration is authoritative. Unknown stays
                // unknown; catalog/player runtimes must not fill this field.
                durationSeconds = resolved.durationSeconds,
                subtitleUrls = enrichAuthoritativePlaybackSubtitleChoices(
                    catalogTracks = effectiveVersion?.subtitleTracks.orEmpty(),
                    plannedTracks = resolved.subtitleUrls.orEmpty(),
                ),
                preferredAudioLanguage = effectivePreferredAudioLanguage,
                // Blank normalizes to null on every rung: a canonical row
                // holding JSON null ("no preference") arrives here as a
                // present-but-empty string, and TV auto-selection reads a
                // non-null blank language as an explicit "subtitles off".
                preferredTextLanguage = watchDetail.effectiveSubtitleLanguage.orNullIfBlank()
                    ?: activeProfile?.subtitleLanguage.orNullIfBlank(),
                fallbackTextLanguage = effectiveSubtitleFallback(
                    watchDetail.effectiveSubtitleLanguage,
                    watchDetail.effectiveSubtitleFallbackLanguage,
                ),
                preferredSubtitleMode = watchDetail.effectiveSubtitleMode.orNullIfBlank()
                    ?: activeProfile?.subtitleMode.orNullIfBlank(),
                showForcedSubtitles = watchDetail.effectiveShowForcedSubtitles
                    ?: activeProfile?.showForcedSubtitles
                    ?: true,
                preferredSubtitleTrackSignature = watchDetail.effectiveSubtitleTrackSignature,
                // Skip prompts and the next episode belong to a library
                // title; a channel moves on by its schedule.
                intro = effectiveVersion?.intro.takeIf { channel == null },
                credits = effectiveVersion?.credits.takeIf { channel == null },
                recap = effectiveVersion?.recap.takeIf { channel == null },
                preview = effectiveVersion?.preview.takeIf { channel == null },
                markerSegments = effectiveVersion?.markerSegments.takeIf { channel == null },
                chapters = effectiveVersion?.chapters.orEmpty(),
                seriesId = watchDetail.seriesId.takeIf { channel == null },
                seriesTitle = watchDetail.seriesTitle,
                year = watchDetail.year,
                contentType = watchDetail.type,
                seasonNumber = watchDetail.seasonNumber.takeIf { channel == null },
                episodeNumber = watchDetail.episodeNumber.takeIf { channel == null },
                episodeLabels = watchDetail.episodeLabels,
                airDate = watchDetail.airDate,
                watchDetail = watchDetail,
                resolvedEpisodeSelection = resolvedEpisodeSelection,
            )
            unpublishedSessionId = null
            result
        } catch (e: CancellationException) {
            discardUnpublishedSession(unpublishedSessionId, lifecycleAdopted)
            throw e
        } catch (e: Exception) {
            discardUnpublishedSession(unpublishedSessionId, lifecycleAdopted)
            Log.e(TAG, "Error loading content", e)
            failure(request.contentId, TvPlayerErrors.UNEXPECTED_PREFIX + e.message, e, PlaybackDiagnosticsCode.UNEXPECTED)
        }
    }

    private suspend fun discardUnpublishedSession(sessionId: String?, lifecycleAdopted: Boolean) {
        val id = sessionId ?: return
        withContext(NonCancellable) {
            try {
                if (lifecycleAdopted) {
                    val rolledBack = sessionLifecycle.settlePendingPublicationIfCurrent(id, confirm = false) {
                        playbackSessionManager.rollbackUnpublishedVideoSession(id)
                    }
                    if (rolledBack || sessionLifecycle.retireUnpublishedSession(id)) return@withContext
                }
                if (!playbackSessionManager.rollbackUnpublishedVideoSession(id)) {
                    playbackSessionManager.stopSession(id)
                }
            } catch (error: Exception) {
                Log.w(TAG, "Could not stop unpublished playback session $id", error)
            }
        }
    }

    private fun failure(
        contentId: String,
        message: String,
        cause: Throwable? = null,
        diagnosticsCode: PlaybackDiagnosticsCode? = null,
        terminalReason: String? = null,
        @StringRes messageRes: Int? = null,
        directUnavailable: Boolean = false,
        retryable: Boolean = true,
    ): VideoPlaybackStartResult.Error {
        // Log the throwable here instead of stashing it on the (unread) result —
        // the message already carries the human-facing detail.
        if (cause != null) Log.w(TAG, "Playback start failed: $message", cause)
        return VideoPlaybackStartResult.Error(
            contentId = contentId,
            message = message,
            diagnosticsCode = diagnosticsCode,
            terminalReason = terminalReason,
            messageRes = messageRes,
            directUnavailable = directUnavailable,
            retryable = retryable,
        )
    }

    private companion object {
        const val TAG = "TvVideoPlaybackStarter"
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun resolveTvInitialAudioTrackIndex(
    requestedAudioIndex: Int?,
    carriedAudioIndex: Int?,
    unresolvedCarriedChoice: Boolean,
    tracks: List<org.siloserver.silo.model.catalog.AudioTrack>,
    durableAudioFingerprint: String?,
    preferredAudioLanguage: String?,
    capabilities: ClientCodecCapabilities,
    serverAudioTrackIndex: Int? = null,
    audioResetToAuto: Boolean = false,
): Int? {
    if (requestedAudioIndex == null && carriedAudioIndex == null && unresolvedCarriedChoice) return null
    return org.siloserver.silo.common.player.resolveStartAudioTrackOrdinal(
        explicitOrdinal = requestedAudioIndex ?: carriedAudioIndex,
        tracks = tracks,
        serverOrdinal = serverAudioTrackIndex,
        localFingerprint = durableAudioFingerprint,
        resetToAuto = audioResetToAuto,
    ) {
        TrackSelectionPresets.selectBestCompatibleAudioTrackOrdinal(
            tracks = tracks,
            preferredAudioLanguage = preferredAudioLanguage,
            capabilities = capabilities,
        )
    }
}

internal fun resolveTvSourceStartPosition(
    startRequestPosition: Double?,
    serverSourceStartPosition: Double,
    playerStartPosition: Double,
): Double = resolvePlaybackStartPosition(
    overridePosition = startRequestPosition,
    sessionPosition = serverSourceStartPosition,
    detailPosition = playerStartPosition,
)

/**
 * Resolves session-only episode intent after the target detail is available.
 *
 * The target subtitle list depends on the chosen version, so source precedence
 * is decided first; the existing shared source/subtitle resolvers then provide
 * the semantic matching without duplicating their policy here.
 */
fun resolveTvPlaybackStartSelection(
    preferredFileId: Int?,
    episodeSelectionHandoff: EpisodeSelectionHandoff?,
    targetVersions: List<FileVersion>,
    targetLastFileId: Int?,
    preferredQuality: String?,
    /** A start from the beginning opens a multi-part item at its first part. */
    fromBeginning: Boolean = false,
    targetVariants: List<org.siloserver.silo.model.catalog.PlaybackVariant> = emptyList(),
    preferredSubtitleLanguage: String? = null,
    subtitleMode: String? = null,
    fallbackSubtitleLanguage: String? = null,
): ResolvedEpisodeSelection {
    require(targetVersions.isNotEmpty()) { "targetVersions must not be empty" }

    val semanticFileId = resolveEpisodeSourceIntent(
        intent = episodeSelectionHandoff?.source,
        targetVersions = targetVersions,
    )
    val selectedVersion = preferredFileId
        ?.let { preferredId -> targetVersions.firstOrNull { it.fileId == preferredId } }
        ?: semanticFileId
            ?.let { handoffFileId -> targetVersions.firstOrNull { it.fileId == handoffFileId } }
        ?: selectPlaybackVersion(targetVersions, targetLastFileId, preferredQuality, targetVariants).let { selected ->
            if (fromBeginning) firstPlaybackPart(targetVersions, selected) else selected
        }
    val resolvedSubtitle = resolveEpisodeSubtitleIntent(
        intent = episodeSelectionHandoff?.subtitle ?: EpisodeSubtitleIntent.auto(),
        targetSubtitles = buildPlaybackSubtitleChoices(
            catalogTracks = selectedVersion.subtitleTracks.orEmpty(),
            plannedTracks = emptyList(),
        ),
        preferredLanguage = preferredSubtitleLanguage,
        subtitleMode = subtitleMode,
        fallbackLanguage = fallbackSubtitleLanguage,
    )
    // Audio travels the same way subtitles do — by what the track IS, not where
    // it sat. The next episode's list is a different list, so a remembered
    // position would land on whatever happens to occupy it.
    val resolvedAudioIndex = resolveEpisodeAudioIntent(
        intent = episodeSelectionHandoff?.audio ?: EpisodeAudioIntent.auto(),
        // The list position IS the address. Audio tracks carry no index on the
        // wire (subtitles do), so AudioTrack.index is its 0 default on every
        // row: building candidates from it collapsed every one of them to 0.
        candidates = selectedVersion.audioTracks.orEmpty().mapIndexed { ordinal, track ->
            EpisodeAudioCandidate(
                index = ordinal,
                language = track.language,
                codecFamily = track.codec,
                channelCount = track.channels?.takeIf { it > 0 },
                title = track.title,
            )
        },
    )
    return ResolvedEpisodeSelection(
        fileId = selectedVersion.fileId,
        subtitleTrackIndex = resolvedSubtitle.trackIndex,
        subtitleIntentSpecified = resolvedSubtitle.intentSpecified,
        audioTrackIndex = resolvedAudioIndex,
    )
}

/** Converts the client-side selection to the server's non-negative index contract. */
fun resolveTvServerSubtitleTrackIndex(
    episodeSelectionHandoff: EpisodeSelectionHandoff?,
    resolvedEpisodeSelection: ResolvedEpisodeSelection,
    requestedSubtitleTrackIndex: Int?,
): Int? = if (episodeSelectionHandoff != null) {
    resolvedEpisodeSelection.subtitleTrackIndex?.takeIf { it >= 0 }
} else {
    requestedSubtitleTrackIndex?.takeIf { it >= 0 }
}

private data class TvStartQuad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

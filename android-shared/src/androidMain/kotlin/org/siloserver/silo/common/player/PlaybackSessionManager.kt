package org.siloserver.silo.common.player

import org.siloserver.silo.model.playback.WatchPartyPreparation
import org.siloserver.silo.common.diagnostics.DiagnosticsPlaybackLogger
import android.os.SystemClock
import android.util.Log
import org.siloserver.silo.common.R
import org.siloserver.silo.domain.player.BufferingPlanSummary
import org.siloserver.silo.domain.player.BufferingQualityMode
import org.siloserver.silo.domain.player.BufferingQualityReplan
import org.siloserver.silo.domain.player.KeptStepDownEstimate
import org.siloserver.silo.domain.player.withKeptStepDownEstimate
import org.siloserver.silo.common.player.probe.PlaybackBandwidthEstimates
import org.siloserver.silo.common.player.video.forVideoSource
import org.siloserver.silo.model.playback.BANDWIDTH_ESTIMATE_SOURCE_OBSERVED_REBUFFER
import org.siloserver.silo.model.playback.BANDWIDTH_ESTIMATE_SOURCE_PROBE
import org.siloserver.silo.model.playback.BUFFERING_QUALITY_V1_FEATURE
import org.siloserver.silo.model.playback.CONNECTION_RECOVERY_V1_FEATURE
import org.siloserver.silo.model.playback.LEARNED_LIMIT_CLEAR
import org.siloserver.silo.model.playback.LEARNED_LIMIT_IGNORE
import org.siloserver.silo.model.playback.PLAYBACK_PLAN_SUMMARY_V1_FEATURE
import org.siloserver.silo.model.playback.PlaybackAvailableQualityV3
import org.siloserver.silo.model.playback.PlaybackDecisionResponseV3
import org.siloserver.silo.model.playback.gatedForBufferingQuality
import org.siloserver.silo.model.playback.inPlaceMismatch
import org.siloserver.silo.model.playback.withPlayerSwitchedAudio
import org.siloserver.silo.model.playback.carriesHlsSubtitleRendition
import org.siloserver.silo.model.playback.ClientCodecCapabilities
import org.siloserver.silo.model.playback.ClientPlaybackContext
import org.siloserver.silo.model.playback.PlaybackStartRequestV3
import org.siloserver.silo.model.playback.PlaybackV3Validation
import org.siloserver.silo.model.playback.SubtitleFidelityPreference
import org.siloserver.silo.model.playback.validateForMedia3
import org.siloserver.silo.model.playback.MEDIA_TRANSPORT_DIRECT
import org.siloserver.silo.model.playback.withMediaTransport
import org.siloserver.silo.model.playback.MEDIA_TRANSPORT_REGULAR
import org.siloserver.silo.model.playback.DirectPlanSource
import org.siloserver.silo.model.playback.PlaybackFailureV3
import org.siloserver.silo.model.playback.PlaybackPlanV3
import org.siloserver.silo.model.playback.PlaybackOutputContext
import org.siloserver.silo.model.playback.PlaybackReplanRequestV3
import org.siloserver.silo.model.playback.ProgressPersistenceV3
import org.siloserver.silo.model.playback.PlaybackRouteEventV3
import org.siloserver.silo.model.playback.SelectedPlaybackTracksV3
import org.siloserver.silo.model.playback.PlaybackTrackIdentityV3
import org.siloserver.silo.model.playback.PlaybackSubtitleModeV3
import org.siloserver.silo.model.playback.FAILURE_RECOVERY_V3_OPERATION
import org.siloserver.silo.model.playback.INTENT_V3_OPERATIONS
import org.siloserver.silo.model.playback.QUALITY_CHANGE_V3_OPERATION
import org.siloserver.silo.model.playback.SEEK_FAILURE_RECOVERY_V3_OPERATION
import org.siloserver.silo.model.playback.PAUSED_TIMEOUT_V1_FEATURE
import org.siloserver.silo.model.playback.SEEK_REANCHOR_V3_FEATURE
import org.siloserver.silo.model.playback.SEEK_REANCHOR_V3_OPERATION
import org.siloserver.silo.model.playback.TRACK_CHANGE_V3_OPERATION
import org.siloserver.silo.model.playback.playbackClientFeaturesV3
import org.siloserver.silo.model.playback.SUBTITLE_SELECTION_FAILURE_CLASSIFICATIONS
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.acceptsMetadataOwner
import org.siloserver.silo.network.localroute.LocalRoute
import org.siloserver.silo.network.localroute.LocalRoutes
import org.siloserver.silo.repository.PlaybackRepository
import org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR
import org.siloserver.silo.repository.PLAYBACK_UNAVAILABLE_MESSAGE
import org.siloserver.silo.repository.ReplanTransportContext
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.withIndex
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.siloserver.silo.common.player.audio.PassthroughSuppressionRegistry
import org.siloserver.silo.common.player.audio.PassthroughSuppressionScope

data class StagedVideoReplan(
    val basePlaybackAttemptId: String,
    val baseSessionId: String,
    val basePlanAttemptId: String,
    val candidate: VideoSessionStartV3.Ready,
    val candidateSessionId: String,
    /**
     * The opaque output context the candidate was planned against. Route events
     * emitted while the stage is in flight carry it so server-side diagnostics
     * can tell a stale route apart from a current one.
     */
    val outputContextId: String?,
)

/**
 * Whether two output snapshots can produce different playback recipes.
 *
 * The opaque context id is provenance, not a capability. Spatializer state is
 * also excluded because the server does not route on it and Android may toggle
 * it as a consequence of remounting the player. A callback that changes only
 * those fields must not erase the failed-plan history and reopen a fallback
 * route that just failed.
 *
 * Nor is a move between outputs that only play decoded audio, such as
 * headphones and the speaker: the server reads the sink type only to recognize
 * a cast, so the plan stays the same and the video must not reload. A sink that
 * takes passthrough can fail where another works, so changing it still counts.
 */
internal fun PlaybackOutputContext.hasSamePlanningRouteAs(other: PlaybackOutputContext): Boolean =
    copy(
        sinkType = if (playsOnlyDecodedAudio() && other.playsOnlyDecodedAudio()) other.sinkType else sinkType,
        outputContextId = null,
        audioPassthrough = audioPassthrough?.copy(spatializerEnabled = false),
    ) == other.copy(
        outputContextId = null,
        audioPassthrough = other.audioPassthrough?.copy(spatializerEnabled = false),
    )

private fun PlaybackOutputContext.playsOnlyDecodedAudio(): Boolean =
    audioPassthrough?.let { it.passthroughCodecs.isEmpty() && it.entries.isEmpty() } == true

/**
 * Manages the playback session lifecycle: creation, progress reporting,
 * audio track switching, transcoding, and teardown.
 *
 * Wraps [PlaybackRepository] and adds token/server-URL resolution via [TokenManager].
 */
open class PlaybackSessionManager(
    private val playbackRepository: PlaybackRepository,
    private val tokenManager: TokenManager,
    private val networkEvidenceProvider: PlaybackNetworkEvidenceProvider = PlaybackNetworkEvidenceProvider.None,
    /**
     * Owns asynchronous predecessor cleanup after a committed publication.
     * Production uses the manager's long-lived IO scope. Tests may inject their
     * structured scope so cleanup is observable and cannot outlive the test.
     */
    private val committedSessionCleanupScope: CoroutineScope? = null,
    /**
     * How long a content reset waits for a deferred publication before rolling
     * it back itself. Injectable because it is a wall-clock safety net, and
     * `runTest` advances virtual time whenever the scheduler idles — a fixed
     * value would fire inside tests that are legitimately waiting for a
     * settlement, making them order-dependent. Tests asserting the wait pass
     * [NEVER_SELF_HEAL]; the test that asserts self-healing passes a real value.
     */
    private val pendingPublicationSettleTimeoutMs: Long? = PENDING_PUBLICATION_SETTLE_TIMEOUT_MS,
    /**
     * Where this manager scopes passthrough suppression. The registry is
     * process-global by necessity — the audio sink that reads it is constructed
     * deep inside Media3 with no route back to a session — so a manager whose
     * audio never reaches a local sink must pass
     * [PassthroughSuppressionScope.None] rather than reset the suppression set
     * belonging to whatever is actually playing. Cast preparation is the case
     * that matters: its plans are for a receiver across the room.
     */
    private val passthroughSuppression: PassthroughSuppressionScope = PassthroughSuppressionRegistry,
    /**
     * The bandwidth probe. A video start sends its fresh estimate as
     * `bandwidth_estimate_kbps` with source `probe`, and tells it playback is
     * starting so a running probe stops. Replans never carry it: a probe
     * estimate is a hint for the start only. A manager whose plans play
     * elsewhere (Cast) keeps [PlaybackBandwidthEstimates.None]: this device's
     * link is not the receiver's.
     */
    private val bandwidthEstimates: PlaybackBandwidthEstimates = PlaybackBandwidthEstimates.None,
    /**
     * Where [emitPlanSummary] and [savePlanSummary] queue their writes, and
     * what a video start waits for first. The process's one, shared with the
     * connection reads, for the manager whose plans play in this process's
     * player.
     */
    private val planSummaryWrites: PlanSummaryWrites = PlanSummaryWrites(),
    /**
     * The video's receive rate since the last call, which [emitPlanSummary]
     * sends as `throughput_kbps`: [PlaybackThroughputMeter.takeKbps] for the
     * manager whose plans play in this process's player, else none.
     */
    private val throughputKbps: () -> Int? = { null },
    /**
     * Takes both sustained `throughput_kbps` and conservative post-stall
     * `headroom_kbps` for an ending plan. Defaults to [throughputKbps] with no
     * headroom for callers that pass only [throughputKbps].
     */
    private val takePlanMeasurements: (cleanPlayedMs: Long) -> PlanThroughputMeasurement = {
        PlanThroughputMeasurement(throughputKbps = throughputKbps(), headroomKbps = null)
    },
    /**
     * The playing plan's throughput so far without ending its count, which a
     * lowering sends as `observed_throughput_kbps`:
     * [PlaybackThroughputMeter.peekKbps], under the same rule as [throughputKbps].
     */
    private val playingPlanThroughputKbps: () -> Int? = { null },
    /**
     * The effective `playback.buffering_quality_mode`, read on every start and
     * replan. In [BufferingQualityMode.NEVER] each request carries
     * `learned_limit: ignore` (unless it names its own), so a limit learned by
     * another profile on this device does not reach this one. Servers without
     * `buffering_quality_v1` never see the field. Dependency injection passes
     * the last mode this device saw for the active profile, so a start never
     * goes out on the default while that mode is still loading. A manager
     * whose plans play on another device (Cast) answers NEVER: the limits this
     * device learned describe its own link, not the receiver's.
     */
    private val bufferingQualityMode: suspend () -> BufferingQualityMode = { BufferingQualityMode.Default },
    private val nowEpochMillis: () -> Long = System::currentTimeMillis,
    /**
     * Opens each plan the player adopts through Silo Direct and closes it when
     * its session ends (contract v1 step 7). Only the manager whose plans play
     * in this process's player has one; Cast and audiobook managers keep
     * [PlaybackRouteOpener.None], and their attempts never ask Silo Direct.
     */
    private val routes: PlaybackRouteOpener = PlaybackRouteOpener.None,
    /**
     * The app's active Local route, read as each plan is adopted: on a
     * Direct-only device a plan that is not Direct plays only on a URL it
     * covers (contract v1 step 7 item 5).
     */
    private val localRoute: () -> LocalRoute? = { LocalRoutes.state.active.value },
    /** Each change of the app's active Local route, which [localRoute] then reads; see [watchLocalRoute]. */
    private val localRouteUpdates: Flow<LocalRoute?> = LocalRoutes.state.active,
    /**
     * Whether the device's connection path is Direct only ([PlaybackRouteOpener.isDirectOnly]),
     * at each change: the playing plan is judged again then ([watchLocalRoute]).
     */
    private val directOnlyUpdates: Flow<Boolean> = emptyFlow(),
) : DirectSessionControl {
    private data class ActiveVideoAttempt(
        val fileId: Int,
        val profileId: String,
        val capabilities: ClientCodecCapabilities,
        val context: ClientPlaybackContext,
        val playbackAttemptId: String,
        val qualityPreference: String,
        /**
         * The bandwidth cap this attempt started under. Carried on the attempt
         * so every replan re-sends it: the cap is a delivery ceiling the server
         * applies per request, so omitting it on recovery would silently lift
         * the limit for the rest of the session.
         */
        val bandwidthCapKbps: Int?,
        val sessionId: String,
        val plan: PlaybackPlanV3,
        /**
         * The stream URL and expiry currently mounted in the player. An
         * in-place subtitle replan updates [plan] without remounting, so a
         * rotated `st` token on a legacy server must continue checking the
         * actually mounted transport's URL and expiry until a real remount
         * replaces it.
         */
        val mountedStreamUrl: String = plan.stream.url,
        val mountedExpiresAt: String? = plan.expiresAt,
        val serverFeatures: Set<String>,
        val planAttemptId: String,
        val planAttemptKey: String,
        val localMutations: List<String>,
        val attemptedPlans: Set<PlanAttempt>,
        val attemptCount: Int,
        val startedAtElapsedRealtimeMs: Long,
        val firstFrameReported: Boolean,
        /**
         * The plan the SERVER currently holds for this session.
         *
         * POST /replan is a commit: once it returns 200 the server has moved on,
         * and for an in-place replan (same session id) there is nothing to undo.
         * `plan` describes what is actually rendering and must still revert on
         * rollback, but the cursor must not — reverting it retires a planId the
         * server has already superseded, after which every later replan is
         * rejected 409 "The failed plan is no longer current" for the rest of
         * the session. Null until this attempt has replanned at least once.
         */
        val serverPlanCursor: ServerPlanCursor? = null,
        /**
         * Whether the start advertised [PAUSED_TIMEOUT_V1_FEATURE]. The server
         * holds the feature for the whole attempt, so every replan repeats it.
         */
        val pausedTimeout: Boolean = false,
        /**
         * The last `replan_request_id` whose server acknowledgment this manager
         * has already applied to `plan` or [serverPlanCursor]. Used to detect a
         * journal-saved acknowledgment whose coroutine was cancelled before the
         * manager received its return value.
         */
        val lastAcknowledgedReplanRequestId: String? = null,
        /**
         * The attempt's media goes over HTTP/1.1 only, for the rest of it: a
         * Silo Direct route or `replan` action said `require_http11`
         * ([requiresHttp11]). Carried by every copy.
         */
        val http11Only: Boolean = false,
    )

    /** Atomic identity tuple used by control requests after a local rollback. */
    private val ActiveVideoAttempt.serverControlIdentity: Triple<String, String, String>
        get() = serverPlanCursor?.let { cursor ->
            Triple(cursor.planId, cursor.planAttemptId, cursor.planAttemptKey)
        } ?: Triple(plan.planId, planAttemptId, planAttemptKey)

    /** Identity of the plan the server last acknowledged for a session. */
    private data class ServerPlanCursor(
        val planId: String,
        val planAttemptId: String,
        val planAttemptKey: String,
        val attemptedPlans: Set<PlanAttempt>,
        val attemptCount: Int,
    )

    private data class PreparedStagedVideoReplan(
        val nextAttempt: ActiveVideoAttempt,
        val fallbackReason: String,
        /** The estimate the staging request carried, for `plan_summary`. */
        val bandwidthEstimateKbps: Int?,
        /** Reused the active plan without issuing a server replan request. */
        val noOpRouteAdoption: Boolean = false,
        val replanRequestId: String? = null,
        /**
         * The same replan prepared again with `media_transport: regular`, for
         * a commit whose Direct plan the bundle could not open on an
         * `automatic` device. Null where nothing is retried.
         */
        val regularRetry: (suspend () -> ApiResult<PreparedVideoReplan>)? = null,
    )

    private data class PendingVideoPublication(
        val replacement: ActiveVideoAttempt,
        val predecessor: ActiveVideoAttempt?,
        val settled: CompletableDeferred<Unit> = CompletableDeferred(),
        /** Applied in place: the audio sink never left the predecessor's attempt. */
        val inPlace: Boolean = false,
    )

    private data class PendingPublicationRollback(
        val replacementSessionId: String,
        val predecessorSessionId: String?,
        val candidateSessionIds: List<String>,
        val settled: CompletableDeferred<Unit>,
    )

    private sealed interface PreparedVideoReplan {
        data class ReadyToCommit(
            val staged: StagedVideoReplan,
            val prepared: PreparedStagedVideoReplan,
        ) : PreparedVideoReplan
        data class ImmediateOutcome(val value: VideoSessionStartV3) : PreparedVideoReplan
    }

    private sealed interface PendingReplanReconciliation {
        data class Ready(val active: ActiveVideoAttempt) : PendingReplanReconciliation
        data class Failed(val error: ApiResult<Nothing>) : PendingReplanReconciliation
    }

    private class ReplanStopInterruptCancellation :
        CancellationException("Playback replan interrupted by stop")

    private class ReplanFlight(
        val sessionId: String,
        val renderedPlanId: String,
        val retryInterrupted: CompletableDeferred<Unit> = CompletableDeferred(),
        var httpJob: Job? = null,
    )

    // Suspendable plan operations stay serialized, while synchronous Media3
    // reporter callbacks use CAS below so they never block the playback thread
    // or overwrite a newer plan published by one of those operations.
    private val videoAttemptMutex = Mutex()
    private val contentStartMutex = Mutex()
    private val flightFenceLock = Any()
    private var contentResetFenceActive = false
    private val stoppingSessions = mutableMapOf<String, Int>()
    private val stoppingPlans = mutableMapOf<Pair<String, String>, Int>()
    private var activeReplanFlight: ReplanFlight? = null
    private val telemetryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionCleanupScope = committedSessionCleanupScope ?: telemetryScope
    private val activeVideoAttempt = AtomicReference<ActiveVideoAttempt?>()
    private val stagedVideoReplans =
        IdentityHashMap<StagedVideoReplan, PreparedStagedVideoReplan>()
    // Sessions whose last replan exited without a server reply (interrupted
    // retry or caller cancellation) and must settle their journaled body
    // verbatim before issuing a fresh replan_request_id. Server errors (5xx,
    // invalid_decision) are intentionally excluded so they preserve the
    // journal's replan_pending barrier until stop. Guarded by [videoAttemptMutex].
    private val sessionsRequiringReplanReconciliation = mutableSetOf<String>()
    // Insertion-ordered so the bound in [rememberOrphanedSessionLocked] evicts
    // the oldest unconfirmed session rather than an arbitrary one.
    private val orphanedSessionIds = LinkedHashSet<String>()

    /**
     * Sessions registered as orphans under [videoAttemptMutex] whose stop still
     * has to be issued, each tagged with the release claim of the lock holder
     * that queued it. Guarded by that same mutex; drained immediately after it
     * is released. See [stopRetainingFailureLocked].
     */
    private val pendingOwnershipReleases = mutableListOf<Pair<Long, String>>()

    /**
     * Sessions whose stop is in flight via the queued-release or orphan-drain
     * paths, counted rather than flagged.
     *
     * Two callers can legitimately be releasing the same id — a queued release
     * and an orphan drain that selected it before the queue existed. The count
     * keeps the marker honest for that overlap, so the first to finish cannot
     * clear protection while the second is still running. It does NOT prevent
     * the duplicate request itself: the second stop still goes out, which is
     * tolerable only because stopping an already-stopped session is harmless.
     *
     * Not a register of every stop in the manager: committed-session cleanup and
     * the direct retaining-stop helpers issue their own unmarked stops, so this
     * excludes duplicates between the two paths that consult it, not globally.
     * Guarded by [videoAttemptMutex].
     */
    private val releasesInFlight = mutableMapOf<String, Int>()

    private val releaseClaims = AtomicLong()

    /**
     * The claim of whoever currently holds [videoAttemptMutex]. Only read and
     * written under that lock, which is what makes a plain field safe here —
     * exactly one coroutine can be inside the lock at a time.
     */
    private var currentReleaseClaim = 0L
    @Volatile
    private var pendingVideoPublication: PendingVideoPublication? = null
    private var contentResetInProgress = false

    /**
     * While a replacement is installed whose publication is deferred: its
     * playback attempt, and the attempt the screen still shows ([shown],
     * null when none of this manager's). Read with no lock ([onScreen]), so
     * it is written before the replacement is installed, and cleared once
     * the attempt the screen shows is back as the active one (a rollback; a
     * deferred start that ends without its publication, which puts it back
     * only when no attempt or the held one is active), once nothing is on
     * screen (a stop of that attempt, which sets the active attempt to null),
     * or when the replacement itself is on screen from then on (its
     * confirmation, a later install that is not deferred, the settle
     * timeout's rollback): every state a reader can see between the two
     * writes names the attempt on screen, or none. Unlike
     * [pendingVideoPublication], it is also set for a start whose first plan
     * is replanned before its publication is deferred.
     */
    private class DeferredScreen(val replacementAttemptId: String, val shown: ActiveVideoAttempt?)

    @Volatile
    private var deferredScreen: DeferredScreen? = null

    /** Test-only: runs between the two writes of the pair [onScreen] reads. */
    @Volatile
    internal var betweenScreenWritesForTest: (() -> Unit)? = null

    /** Holds [shown] on screen, then installs the replacement of [replacementAttemptId] ([install]). */
    private inline fun <T> deferScreen(replacementAttemptId: String, shown: ActiveVideoAttempt?, install: () -> T): T {
        deferredScreen = DeferredScreen(replacementAttemptId, shown)
        betweenScreenWritesForTest?.invoke()
        return install()
    }

    /** Puts back the attempt the screen shows again ([restore]), then ends the hold. */
    private inline fun <T> endDeferredScreen(restore: () -> T): T {
        val restored = restore()
        betweenScreenWritesForTest?.invoke()
        deferredScreen = null
        return restored
    }

    /** The plan identity a `plan_summary` names, kept after the plan stops being active. */
    private data class PlanSummaryIdentity(
        val playbackAttemptId: String,
        val sessionId: String,
        val planAttemptId: String,
        val planAttemptKey: String,
        val outputContextId: String?,
        /** The estimate on the request that produced the plan. */
        val bandwidthEstimateKbps: Int?,
    )

    /**
     * Recent plans by plan id, oldest evicted first, each with its identities
     * in the order they were made. Guarded by itself. A plan id can repeat: a
     * replan can return the plan already playing, before that plan's summary
     * is sent.
     */
    private val recentPlans = object : LinkedHashMap<String, ArrayDeque<PlanSummaryIdentity>>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ArrayDeque<PlanSummaryIdentity>>?): Boolean =
            size > RECENT_PLAN_LIMIT
    }

    /** A session's open route, and the server plan it was opened from. */
    private class SessionRoute(val route: PlaybackRoute, private val source: DirectPlanSource, private val streamUrl: String) {
        // Each open of the same source can issue a different gateway URL.
        fun serves(plan: PlaybackPlanV3): Boolean =
            source === plan.directSource && streamUrl == plan.stream.url && source.binding.isLive
    }

    /**
     * The open Silo Direct route of each session, by session ID. A session has
     * at most one: opening a newer plan for it closes the route it replaces in
     * the bundle at once (its URLs answer a local `404` from then on), and
     * every open gives new URLs. Each is closed once, when its session's
     * playback ends ([stopPlaybackClosingRoute]), on every path that ends one.
     */
    private val sessionRoutes = ConcurrentHashMap<String, SessionRoute>()

    /**
     * Opens [plan] for [sessionId] where the player adopts it, never where the
     * response arrives: a staged replan that is discarded is never opened, and
     * the route playing now stays live until its successor is committed.
     *
     * Awaited under the video-attempt lock (and, at a start, the content start
     * lock), as the network calls beside it already are: the open is part of
     * adopting the plan. Every open gives new URLs, so every Direct replan
     * remounts; nothing is adopted in place across an open.
     *
     * Nothing suspends between the route's return and its registration here,
     * so a route that went live is registered for its session or, when the
     * caller was cancelled as it returned, already closed by the coordinator.
     */
    private suspend fun openAdoptedPlan(sessionId: String, plan: PlaybackPlanV3): RouteOpening {
        val source = plan.directSource
        // Already the session's route (a route adoption with no server call): it plays on as mounted.
        if (source != null && sessionRoutes[sessionId]?.serves(plan) == true) return RouteOpening.NotOpened
        // Contract v1 step 7 item 5: the bundle raises nothing for a regular plan, so the app stops it
        // here, before it is opened, and the route playing now stays as it is. A Local-only plan,
        // which has nothing to open, is judged here too.
        if (directOnlyRefuses(routes.isDirectOnly, plan, localRoute())) {
            Log.w(TAG, "direct_only_refused transport=${plan.mediaTransport}")
            return RouteOpening.Failed(notRunnable = false, reason = "regular_on_direct_only", refused = true)
        }
        source ?: return RouteOpening.NotOpened
        // Marked before the open, which closes it inside the bundle once its successor is live.
        val replaced = sessionRoutes[sessionId]?.also { routes.replacing(it.route) }
        val opening = try {
            routes.open(plan, sessionId)
        } catch (e: CancellationException) {
            replaced?.let {
                // Gone live and closed again: the bundle closed the route it replaced as it went
                // live, so the session has none. Cancelled before that, the playing route serves on.
                if (e is LiveRouteCancellation) dropRoute(sessionId, it) else routes.notReplacing(it.route)
            }
            throw e
        }
        when (opening) {
            // The bundle closed the replaced route when this one opened; this only retires it here.
            is RouteOpening.Opened -> sessionRoutes.put(sessionId, SessionRoute(opening.route, source, opening.plan.stream.url))?.let {
                routes.close(it.route, replaced = true)
                directReplanAnswered(sessionId, it.route)
            }
            is RouteOpening.Failed -> {
                Log.w(TAG, "direct_open_failed reason=${opening.reason} transport=${plan.mediaTransport}")
                replaced?.let { if (opening.routeLost) dropRoute(sessionId, it) else routes.notReplacing(it.route) }
            }
            RouteOpening.NotOpened -> replaced?.let { routes.notReplacing(it.route) }
        }
        return opening
    }

    /**
     * [route] is no longer [sessionId]'s: its client closed it with no
     * successor. Closed here unreplaced, so its errors go to recovery and a
     * later return to its plan opens it again.
     */
    private fun dropRoute(sessionId: String, route: SessionRoute) {
        if (sessionRoutes.remove(sessionId, route)) routes.close(route.route)
        directSessionRouteGone(sessionId)
    }

    /** What follows a Direct plan the bundle could not open: decided here, and only here. */
    private enum class UnopenedDirectPlan {
        /** An `automatic` device: once more over the regular path. */
        RETRY_REGULAR,

        /** A `direct_only` device: `direct_unavailable`, never regular. */
        DIRECT_UNAVAILABLE,
    }

    /**
     * Answers the recovery action the bundle raised for [plan], which the app
     * recovers itself, and decides from the device's connection path what
     * follows, for every kind of open failure.
     */
    private suspend fun unopenedDirectPlan(plan: PlaybackPlanV3, opening: RouteOpening? = null): UnopenedDirectPlan {
        // A plan with no Direct source has no client to ask.
        if (plan.directSource != null) routes.dismissPlanActions(plan)
        // A refused plan was judged on a Direct-only device: never regular, even if the setting moved since.
        val refused = (opening as? RouteOpening.Failed)?.refused == true
        return if (refused || routes.isDirectOnly) UnopenedDirectPlan.DIRECT_UNAVAILABLE else UnopenedDirectPlan.RETRY_REGULAR
    }

    /**
     * The route [attempt] plays on, live, after the manager went back to it
     * (a rollback): its own route when that is still the session's, else its
     * server plan opened again, which gives new URLs. Caller holds
     * [videoAttemptMutex].
     */
    private suspend fun returnToPlanLocked(attempt: ActiveVideoAttempt): VideoRouteReturn? {
        if (attempt.plan.directSource == null || sessionRoutes[attempt.sessionId]?.serves(attempt.plan) == true) return null
        val opening = openAdoptedPlan(attempt.sessionId, attempt.plan) as? RouteOpening.Opened
            ?: return VideoRouteReturn.Unavailable
        val reopened = opening.plan
        // Checked by session and plan, never by reference: the playback thread
        // copies the attempt without the lock, and the new URLs must not be lost.
        activeVideoAttempt.updateAndGet { live ->
            if (live?.sessionId == attempt.sessionId && live.plan.planId == attempt.plan.planId) {
                live.copy(
                    plan = reopened,
                    mountedStreamUrl = reopened.stream.url,
                    http11Only = live.http11Only || opening.route.requireHttp11,
                )
            } else {
                live
            }
        }
        return VideoRouteReturn.Reopened(reopened.toSessionResponse(attempt.sessionId, attempt.profileId, attempt.fileId), reopened)
    }

    private val _routeChanges = MutableStateFlow<Map<String, VideoRouteReturn>>(emptyMap())

    /**
     * The one signal from this manager to the player, by session: a route
     * changed where no call's result carries it (a rollback's return to a
     * plan, `reopen_plans`). [VideoRouteReturn.Reopened]: mount its URLs.
     * [VideoRouteReturn.Unavailable]: no route could be opened, so recover as
     * a failed plan would. The player of that session takes it
     * ([takeRouteChange]), whatever else it is doing; one for a session that
     * stops is dropped with it.
     */
    val routeChanges: StateFlow<Map<String, VideoRouteReturn>> = _routeChanges.asStateFlow()

    /** Takes [sessionId]'s route change, once. */
    fun takeRouteChange(sessionId: String): VideoRouteReturn? {
        var taken: VideoRouteReturn? = null
        _routeChanges.update { changes ->
            taken = changes[sessionId]
            changes - sessionId
        }
        return taken
    }

    private fun publishRouteChange(sessionId: String, change: VideoRouteReturn) {
        _routeChanges.update { it + (sessionId to change) }
    }

    // Silo Direct plan actions (contract v1 step 8)

    /** The screen playing this manager's session; see [attachDirectRecoveryTarget]. */
    @Volatile
    private var directRecoveryTarget: DirectRecoveryTarget? = null

    /** [target] plays this manager's sessions from now on: Silo Direct's recoveries go to it. */
    fun attachDirectRecoveryTarget(target: DirectRecoveryTarget) {
        directRecoveryTarget = target
        directRecoveryMayStart()
    }

    /** [target] is gone; a newer screen's registration stays. */
    fun detachDirectRecoveryTarget(target: DirectRecoveryTarget) {
        if (directRecoveryTarget === target) directRecoveryTarget = null
    }

    /**
     * A `replan` action's order (contract v1 step 8): [route] failed, and
     * [sessionId]'s next failure-recovery replan sends [transport], pinning
     * its media to HTTP/1.1 when [requireHttp11]. The engine raises the
     * action once for a route and never again, so the order is kept until
     * one of: a successor plan opened in the route's place, which answers
     * the action whichever replan brought the plan
     * ([DirectReplanOutcome.OPENED]); the session ended or lost its route,
     * whose close answered the action ([DirectReplanOutcome.ENDED]); a
     * recovery that carried it failed for good ([DirectReplanOutcome.FAILED]);
     * or its caller, the action's client, went away. No timeout ends it. A
     * newer action for another route of the session replaces it.
     */
    private class DirectReplanOrder(
        val sessionId: String,
        val route: PlaybackRoute,
        val transport: String,
        val requireHttp11: Boolean,
        /** The route still serves the plan: the screen's recovery waits for its buffer to run low. */
        @Volatile var whenBufferLow: Boolean,
    ) {
        /** A failure-recovery replan is sending it now. */
        val carried = AtomicBoolean(false)

        /** The manager owes it one start of the screen's recovery, which the screen could not start when asked. */
        val startOwed = AtomicBoolean(true)
        // A readiness signal can arrive while the screen is still deciding
        // whether to accept an offer. Keep one signal for the next offer.
        val ready = Channel<Unit>(Channel.CONFLATED)
        val outcome = CompletableDeferred<DirectReplanOutcome>()
    }

    private val directReplanOrders = ConcurrentHashMap<String, DirectReplanOrder>()

    /** Watches Local route changes and restarts playback when needed. */
    private val directRecoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun sessionOf(route: PlaybackRoute): String? =
        sessionRoutes.entries.firstOrNull { it.value.route === route }?.key

    override fun isPlaying(route: PlaybackRoute): Boolean = sessionOf(route) != null

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // select's onTimeout
    override suspend fun replanForDirect(
        route: PlaybackRoute,
        mediaTransport: String,
        requireHttp11: Boolean,
        whenBufferLow: Boolean,
    ): DirectReplanOutcome {
        val sessionId = sessionOf(route) ?: return DirectReplanOutcome.NOT_PLAYING
        val order = DirectReplanOrder(sessionId, route, mediaTransport, requireHttp11, whenBufferLow)
        var superseded: DirectReplanOrder? = null
        val placed = directReplanOrders.compute(sessionId) { _, existing ->
            if (existing != null && existing.route === route) existing else order.also { superseded = existing }
        }
        if (placed !== order) {
            // The path that was only slow is gone now: the order kept for it waits no longer.
            if (!whenBufferLow && placed != null) {
                placed.whenBufferLow = false
                placed.ready.trySend(Unit)
            }
            return DirectReplanOutcome.BUSY
        }
        // An order for a route the session no longer plays: closing that route answered its action.
        superseded?.outcome?.complete(DirectReplanOutcome.ENDED)
        try {
            // The session may have ended between the lookup and the registration.
            directSessionRouteGone(sessionId)
            order.ready.trySend(Unit)
            while (!order.outcome.isCompleted) {
                select<Unit> {
                    order.outcome.onAwait { }
                    order.ready.onReceive { offerDirectRecovery(order) }
                    if (order.whenBufferLow && order.startOwed.get()) {
                        onTimeout(SLOW_PATH_BUFFER_CHECK_MS) { offerDirectRecovery(order) }
                    }
                }
            }
            return order.outcome.await()
        } finally {
            directReplanOrders.remove(sessionId, order)
        }
    }

    /**
     * Starts the screen's recovery for [order] when the manager owes one and
     * no failure recovery carries it: once, when the screen starts it. A
     * screen that cannot start one now (a recovery or seek in flight, an
     * error shown, none attached) leaves it owed until [directRecoveryMayStart].
     */
    private suspend fun offerDirectRecovery(order: DirectReplanOrder) {
        if (!order.startOwed.compareAndSet(true, false)) return
        var started = false
        try {
            started = try {
                val target = directRecoveryTarget
                if (order.whenBufferLow && target?.playsOnFromBuffer(order.sessionId) == true) return
                // Checked after the screen's answer: another replan may have carried the order meanwhile.
                if (order.outcome.isCompleted || order.carried.get()) return
                if (order.whenBufferLow && isDirectOnly) return // No other path to leave for.
                target?.recoverForDirect(order.sessionId) == true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A screen that fails here has started nothing: the order waits, as for one that is busy.
                Log.w(TAG, "direct_recovery_offer_failed error=${e::class.simpleName}")
                false
            }
        } finally {
            if (!started && !order.outcome.isCompleted && !order.carried.get()) order.startOwed.set(true)
        }
    }

    /**
     * The screen's recovery or seek work ended, or a screen attached: a
     * `replan` action still waiting for a recovery start gets it now.
     */
    fun directRecoveryMayStart() {
        directReplanOrders.values.forEach { it.ready.trySend(Unit) }
    }

    /**
     * A successor plan opened in place of [replaced], [sessionId]'s route:
     * that open answered the `replan` action raised for it (contract v1 step
     * 8), whether a failure recovery carrying the order brought the plan or a
     * track or quality change did. The session plays a route the bundle
     * opened, so the manager owes it no recovery of its own.
     */
    private fun directReplanAnswered(sessionId: String, replaced: PlaybackRoute) {
        directReplanOrders[sessionId]?.takeIf { it.route === replaced }?.outcome?.complete(DirectReplanOutcome.OPENED)
    }

    /**
     * [sessionId] may have lost its route: its playback ended, or its client
     * closed it. Its waiting order ends then, the close having answered the
     * action.
     */
    private fun directSessionRouteGone(sessionId: String) {
        val order = directReplanOrders[sessionId] ?: return
        if (order.carried.get() || sessionRoutes[sessionId]?.route === order.route) return
        order.outcome.complete(DirectReplanOutcome.ENDED)
    }

    /**
     * The order a replan of [sessionId] carries, or none: only a failure
     * recovery the app starts itself (contract v1 step 8: the action's
     * replan is `operation: failure_recovery`).
     * A user-intent replan, a track or quality change the app starts and a
     * seek leave it waiting and send the transport of the plan on screen.
     */
    private fun takeDirectReplanOrder(sessionId: String?, operation: String, userIntent: Boolean): DirectReplanOrder? {
        if (sessionId == null || !carriesDirectReplanOrder(operation, userIntent)) return null
        val order = directReplanOrders[sessionId] ?: return null
        if (order.outcome.isCompleted) return null
        // Direct only, chosen while a slow path's order waits, leaves no path to name.
        if (order.whenBufferLow && isDirectOnly) return null
        return order.takeIf { it.carried.compareAndSet(false, true) }
    }

    /**
     * Settles [order] after the replan that carried it ended with [outcome]:
     * adopted, or failed for good (a terminal answer, which ends the
     * session's attempt), or else waiting again, unless the session ended
     * meanwhile. Waiting again, it is owed the screen's recovery once more:
     * the replan that carried it may be one whose failure the screen only
     * notes (a subtitle retry). After a replan that ended with no decision
     * the journal holds its outcome as uncertain and refuses another
     * (`replan_pending`), so that recovery is not sent and the screen shows
     * its ordinary playback error; a screen on that error already starts
     * none. Either way the viewer is never left on a dead route with nothing
     * to act on, and the screen's error path, which stops the session, ends
     * the order.
     */
    private fun settleCarriedOrder(order: DirectReplanOrder, outcome: ApiResult<VideoSessionStartV3>?) {
        val decision = (outcome as? ApiResult.Success)?.data
        when {
            decision is VideoSessionStartV3.Ready -> order.outcome.complete(DirectReplanOutcome.OPENED)
            decision != null -> order.outcome.complete(DirectReplanOutcome.FAILED)
            else -> {
                order.carried.set(false)
                directSessionRouteGone(order.sessionId)
                if (!order.outcome.isCompleted) {
                    order.startOwed.set(true)
                    order.ready.trySend(Unit)
                }
            }
        }
    }

    override suspend fun stopForDirect(route: PlaybackRoute): Boolean {
        val sessionId = sessionOf(route) ?: return false
        stopDirectOnly(sessionId)
        return true
    }

    /** Stops [sessionId] as `stop_direct_only` asks: through its screen, else here. */
    private suspend fun stopDirectOnly(sessionId: String) {
        if (directRecoveryTarget?.stopForDirect(sessionId) == true) return
        // No screen plays it: the session still stops, and its route closes.
        stopSession(sessionId)
    }

    /** This device's connection path is `direct_only`, as Silo Direct last took it. */
    val isDirectOnly: Boolean get() = routes.isDirectOnly

    private val localRouteWatched = AtomicBoolean(false)

    /** The last session [restartIfOffLocalRoute] acted on, so it is acted on once. */
    private val leftLocalRoute = AtomicReference<String?>()

    /** When [restartIfOffLocalRoute] last asked for a restart a failing route caused ([nowEpochMillis]), or null. */
    @Volatile
    private var lastOffLocalRouteRestartAtMs: Long? = null

    /** The stream the player mounted last, and the Local route generation it started on (null: none). */
    private class StreamMount(val streamUrl: String, val routeGeneration: Long?)

    @Volatile
    private var lastMount: StreamMount? = null

    /**
     * Contract v1 step 7 item 5 after adoption: from the first start on, the
     * plan on screen is checked again at each change of the active Local
     * route or of the connection path, at each mount, when a deferred
     * publication is confirmed, and when a rollback puts an earlier plan
     * back. The bundle raises nothing for a regular plan, and the player by
     * itself sends its stream on to the saved address once the route fails,
     * so a Direct-only device's session is restarted here.
     */
    private fun watchLocalRoute() {
        if (routes === PlaybackRouteOpener.None || !localRouteWatched.compareAndSet(false, true)) return
        directRecoveryScope.launch {
            // The setting's first value is where the watch starts, not a change.
            merge(localRouteUpdates.map { false }, directOnlyUpdates.withIndex().map { it.index > 0 })
                .collect { settingChanged -> restartIfOffLocalRoute(settingChanged) }
        }
    }

    /** [restartIfOffLocalRoute] off the caller's path, once the route is watched. */
    private fun checkLocalRoute() {
        if (localRouteWatched.get()) directRecoveryScope.launch { restartIfOffLocalRoute() }
    }

    private fun screenOffLocalRoute(): OnScreen? {
        val screen = onScreen() ?: return null
        val active = screen.attempt
        val route = localRoute()
        val directOnly = routes.isDirectOnly
        val mount = lastMount?.takeIf { active.mounts(it.streamUrl) }
        val off = directOnlyRefuses(directOnly, active.plan, route) ||
            // Before the first mount only the plan's URL can be judged.
            (mount != null && directOnlyStreamLeftLocalRoute(directOnly, active.plan, mount.routeGeneration, route))
        return screen.takeIf { off }
    }

    /**
     * Has the screen start the active attempt's session again, once, when its
     * plan may no longer play on a Direct-only device: its URL is off the
     * active Local route, or its mounted stream has left it
     * ([directOnlyStreamLeftLocalRoute]). A stream that left a route stays
     * off it for the rest of its mount, so only a new start can use the route
     * again; that start waits for it ([org.siloserver.silo.common.direct.SiloDirectCoordinator.mediaTransport]).
     * Within [OFF_LOCAL_ROUTE_RESTART_INTERVAL_MS] of the last restart a
     * failing route caused, a route that keeps failing gets the
     * Direct-unavailable stop instead. A restart the viewer's change of the
     * connection path caused is always a restart, and does not start that
     * interval: one asked as the setting changes ([settingChanged]), and any
     * for a plan whose attempt an Automatic device sent
     * ([PlaybackPlanV3.unansweredScope], [org.siloserver.silo.model.playback.DirectPlanSource.sentAutomatic]),
     * which only a change of the setting brings under rule 5, whichever check
     * (the setting's, a mount's, a route change's) gets to it first. A plan a
     * Direct-only device sent with no answer from Silo Direct
     * ([PlaybackPlanV3.localOnlyScope]) is not one of those: its restart
     * follows the interval. With no
     * screen, or one that does not take the restart, the session stops.
     *
     * Takes no lock: a start or a replan holds them across its network calls,
     * and the session playing meanwhile must not go on over the regular path
     * until those end. A plan adopted after a check is checked again when the
     * player mounts it. The plan judged is the one on screen ([onScreen]):
     * while a replacement's publication is deferred (a next episode staged),
     * its predecessor, restarted or stopped through the screen that shows it
     * ([stopOnScreen]); the replacement is judged once its publication is
     * confirmed and it mounts.
     */
    private suspend fun restartIfOffLocalRoute(settingChanged: Boolean = false) {
        val screen = screenOffLocalRoute() ?: return
        val active = screen.attempt
        val sessionId = active.sessionId
        if (leftLocalRoute.getAndSet(sessionId) == sessionId) return
        val now = nowEpochMillis()
        // A plan whose attempt an Automatic device sent: only a change of the setting brings it under rule 5.
        val becameDirectOnly = settingChanged || active.plan.unansweredScope != null || active.plan.directSource?.sentAutomatic == true
        val restart = becameDirectOnly ||
            lastOffLocalRouteRestartAtMs.let { it == null || now - it >= OFF_LOCAL_ROUTE_RESTART_INTERVAL_MS }
        Log.w(TAG, "direct_only_local_route_lost restart=$restart setting_changed=$becameDirectOnly")
        if (restart) {
            if (!becameDirectOnly) lastOffLocalRouteRestartAtMs = now
            if (directRecoveryTarget?.handleLocalRouteLoss(sessionId, restart = true) == true) return
        }
        // The screen can change session or regain a usable route while the restart suspends.
        val current = if (restart) screenOffLocalRoute() else screen
        if (current == null || current.attempt.sessionId != sessionId) {
            leftLocalRoute.compareAndSet(sessionId, null)
            return
        }
        try {
            stopOnScreen(sessionId, current.staged)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            leftLocalRoute.compareAndSet(sessionId, null)
            Log.w(TAG, "direct_only_stop_failed error=${e::class.simpleName}")
        }
    }

    /** A screen that failed before accepting the work leaves it to the same fallback as a refusal. */
    private suspend fun DirectRecoveryTarget.handleLocalRouteLoss(sessionId: String, restart: Boolean): Boolean = try {
        if (restart) restartForDirect(sessionId) else stopForDirect(sessionId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "direct_only_screen_failed restart=$restart error=${e::class.simpleName}")
        false
    }

    /**
     * [stopDirectOnly] for the plan on screen. A screen attached that refuses
     * the predecessor of a replacement still [staged] has moved on to that
     * replacement (or shows neither): the replacement is judged on its own
     * plan when its publication is confirmed, and the predecessor ends with
     * that confirmation, or is the plan on screen again after a rollback and
     * is judged then. So it is not stopped here, and the replacement with it.
     */
    private suspend fun stopOnScreen(sessionId: String, staged: Boolean) {
        val target = directRecoveryTarget
        if (target?.handleLocalRouteLoss(sessionId, restart = false) == true) return
        if (staged && target != null) {
            leftLocalRoute.compareAndSet(sessionId, null)
            return
        }
        stopSession(sessionId)
    }

    /** The attempt whose plan the screen shows, and whether a replacement is staged over it ([DeferredScreen]). */
    private class OnScreen(val attempt: ActiveVideoAttempt, val staged: Boolean)

    /**
     * The attempt whose plan the screen shows: the active one, or, while the
     * active one is a replacement whose publication is deferred, the attempt
     * the screen still shows (null when none of this manager's). The hold and
     * the attempt are read as one pair: a hold that changed meanwhile is read
     * again.
     */
    private fun onScreen(): OnScreen? {
        while (true) {
            val held = deferredScreen
            val active = activeVideoAttempt.get()
            if (deferredScreen !== held) continue
            if (active == null) return null
            if (held == null || held.replacementAttemptId != active.playbackAttemptId) return OnScreen(active, staged = false)
            return held.shown?.let { OnScreen(it, staged = true) }
        }
    }

    internal fun onScreenPlanIdForTest(): String? = onScreen()?.attempt?.plan?.planId

    override suspend fun reopenForDirect(route: PlaybackRoute): Boolean {
        val sessionId = sessionOf(route) ?: return false
        // Runs to the end, as a rollback's return does: the route leaves the table before its plan
        // opens again, so a re-open stopped half way would leave the session's live route
        // unregistered and the player on it with no route change.
        return withContext(NonCancellable) {
            val returned = withSettledVideoAttempt {
                val active = activeVideoAttempt.get()?.takeIf { it.sessionId == sessionId } ?: return@withSettledVideoAttempt null
                val current = sessionRoutes[sessionId]?.takeIf { it.route === route } ?: return@withSettledVideoAttempt null
                // Its URLs are dead: the plan is opened again as on a return to it.
                sessionRoutes.remove(sessionId, current)
                val reopened = returnToPlanLocked(active)
                // Retired only for a successor whose mount is on its way; with none its errors count.
                routes.close(current.route, replaced = reopened is VideoRouteReturn.Reopened)
                // The new open replaced the route: it answered a `replan` raised for it, as any
                // successor's does. With none, the route's close answered it.
                if (reopened is VideoRouteReturn.Reopened) directReplanAnswered(sessionId, current.route)
                directSessionRouteGone(sessionId)
                reopened
            } ?: return@withContext false
            // The player mounts the new URLs, or recovers when there are none.
            publishRouteChange(sessionId, returned)
            returned is VideoRouteReturn.Reopened
        }
    }

    /**
     * Whether the stream at [streamUrl] is the active attempt's and must go
     * over HTTP/1.1 only ([ActiveVideoAttempt.http11Only]). The player asks
     * as it mounts each stream; its playlists, segments and sidecar subtitles
     * follow the stream's answer.
     */
    fun requiresHttp11(streamUrl: String): Boolean {
        val active = activeVideoAttempt.get() ?: return false
        return active.http11Only && active.mounts(streamUrl)
    }

    /**
     * The identity that negotiated this stream, including the predecessor still
     * on screen during a deferred start. Never infer it from the current login.
     */
    fun mediaOwnerFor(streamUrl: String, sessionId: String): AuthScopeSnapshot? {
        val matches: (ActiveVideoAttempt) -> Boolean = { it.sessionId == sessionId && it.mounts(streamUrl) }
        val attempt = activeVideoAttempt.get()?.takeIf(matches) ?: onScreen()?.attempt?.takeIf(matches)
        return attempt?.plan?.stream?.authorizedMediaOwner
    }

    private fun ActiveVideoAttempt.mounts(streamUrl: String) = streamUrl == mountedStreamUrl || streamUrl == plan.stream.url

    /**
     * The player mounts [streamUrl]: when it is the active attempt's, the
     * routes its session's newer opens replaced have their successor's mount
     * now, and their errors count again ([DirectGatewayRoutes.mounted]).
     * Another session's replaced routes keep their grace.
     * [localRouteGeneration] is the Local route the mount started on, or
     * null: a Direct-only device's plan is checked against it
     * ([restartIfOffLocalRoute]), now and at every later route change.
     */
    fun streamMounted(streamUrl: String, localRouteGeneration: Long? = null) {
        lastMount = StreamMount(streamUrl, localRouteGeneration)
        val active = activeVideoAttempt.get()?.takeIf { it.mounts(streamUrl) } ?: return
        DirectGatewayRoutes.mounted(active.sessionId)
        checkLocalRoute()
    }

    /**
     * The plan the player mounts after [opening]: the route's, or this one when
     * nothing opened. Null for a Direct plan the bundle could not open, and
     * for a plan a Direct-only device refused ([directOnlyRefuses]): neither
     * may play.
     */
    private fun PlaybackPlanV3.mountedAfter(opening: RouteOpening): PlaybackPlanV3? = when (opening) {
        is RouteOpening.Opened -> opening.plan
        is RouteOpening.Failed -> takeUnless { mediaTransport == MEDIA_TRANSPORT_DIRECT || opening.refused }
        RouteOpening.NotOpened -> this
    }

    private val RouteOpening.requiresHttp11: Boolean
        get() = this is RouteOpening.Opened && route.requireHttp11

    // A network failure as any other: the exception carries no message, so
    // the screens show what they show for one, and no new text.
    private fun directPlanNotOpened(): ApiResult.NetworkError = ApiResult.NetworkError(DirectPlanNotOpenedException())

    /** [unopenedAnswer]'s answer on an `automatic` device: the operation goes once more over regular. */
    private fun ApiResult<*>.isDirectPlanNotOpened(): Boolean =
        (this as? ApiResult.NetworkError)?.exception is DirectPlanNotOpenedException

    /** The answer to a call whose Direct [plan] could not open, by [unopenedDirectPlan]'s rule. */
    private suspend fun unopenedAnswer(plan: PlaybackPlanV3, opening: RouteOpening? = null): ApiResult<Nothing> = when (unopenedDirectPlan(plan, opening)) {
        UnopenedDirectPlan.DIRECT_UNAVAILABLE -> directUnavailable()
        // As a lost network: the screen's recovery goes on, and a start retries over regular.
        UnopenedDirectPlan.RETRY_REGULAR -> directPlanNotOpened()
    }

    /** A seek's Direct result whose caller moved on before it was opened: nothing opened, nothing adopted. */
    private fun directResultSuperseded(): ApiResult.Error =
        ApiResult.Error(409, "playback_attempt_changed", "A newer seek superseded this result before its plan was opened.")

    /** A start a Direct-only device cannot run: answered with no new text (see [DIRECT_UNAVAILABLE_ERROR]). */
    private fun directUnavailable(): ApiResult.Error = ApiResult.Error(0, DIRECT_UNAVAILABLE_ERROR, PLAYBACK_UNAVAILABLE_MESSAGE)

    /** Stops [sessionId], first closing its Silo Direct route: every session's playback ends here. */
    private suspend fun stopPlaybackClosingRoute(
        sessionId: String,
        finalPosition: Double? = null,
        finalIsPaused: Boolean? = null,
    ): ApiResult<Unit> {
        sessionRoutes.remove(sessionId)?.let { routes.close(it.route) }
        directSessionRouteGone(sessionId)
        _routeChanges.update { it - sessionId }
        return playbackRepository.stopPlayback(sessionId, finalPosition, finalIsPaused)
    }

    /**
     * What a replan sends as `media_transport` (contract v1 step 6): a fresh
     * answer when [userIntent], else the transport of the plan the player is
     * on, [active]'s, never that of a staged plan that was discarded.
     *
     * So nothing moves a session that went regular back to Direct but a
     * user-intent replan or a new start; this is left as it is on purpose.
     *
     * A replan the app starts while a slow path's order waits for the buffer
     * rebuilds the source anyway, so it leaves that path: it sends the
     * order's transport and holds the attempt to the order's HTTP/1.1.
     */
    private fun replanTransport(active: ActiveVideoAttempt, userIntent: Boolean, actionTransport: String? = null): ReplanTransportContext {
        val slowPath = directReplanOrders[active.sessionId]
            ?.takeIf { !userIntent && it.whenBufferLow && !it.outcome.isCompleted && !isDirectOnly }
            // An order can be placed just after its route was replaced, before it is found to have ended.
            ?.takeIf { sessionRoutes[active.sessionId]?.route === it.route }
        if (slowPath?.requireHttp11 == true) pinHttp11(active.sessionId)
        return ReplanTransportContext(
            userIntent,
            active.plan.mediaTransport ?: MEDIA_TRANSPORT_REGULAR,
            actionTransport ?: slowPath?.transport,
        )
    }

    /** Holds the rest of [sessionId]'s attempt to HTTP/1.1, as a `replan` action asks. */
    private fun pinHttp11(sessionId: String) {
        activeVideoAttempt.updateAndGet { live -> if (live?.sessionId == sessionId) live.copy(http11Only = true) else live }
    }

    private fun rememberPlan(attempt: ActiveVideoAttempt, bandwidthEstimateKbps: Int?) {
        if (attempt.plan.bandwidthLimit != null) {
            bandwidthEstimates.noteConstrainedPlayback()
        }
        val identity = PlanSummaryIdentity(
            playbackAttemptId = attempt.playbackAttemptId,
            sessionId = attempt.sessionId,
            planAttemptId = attempt.planAttemptId,
            planAttemptKey = attempt.planAttemptKey,
            outputContextId = attempt.context.output.outputContextId,
            bandwidthEstimateKbps = bandwidthEstimateKbps,
        )
        synchronized(recentPlans) {
            val identities = recentPlans.getOrPut(attempt.plan.planId) { ArrayDeque() }
            if (identities.lastOrNull() != identity) identities.addLast(identity)
        }
    }

    /**
     * The oldest identity remembered for [planId]. The last one stays, for a
     * later summary of the same plan, such as after a same-plan remount.
     */
    private fun takePlanIdentity(planId: String): PlanSummaryIdentity? = synchronized(recentPlans) {
        val identities = recentPlans[planId] ?: return null
        if (identities.size > 1) identities.removeFirst() else identities.firstOrNull()
    }

    /** The identity [takePlanIdentity] would return for [planId], left in place. */
    private fun peekPlanIdentity(planId: String): PlanSummaryIdentity? = synchronized(recentPlans) {
        recentPlans[planId]?.firstOrNull()
    }

    /**
     * Drops the identity a commit remembered for a plan the player never
     * adopted, such as a TV replacement rolled back before it mounted. No
     * summary names that plan, and a later adoption that repeats [planId]
     * would otherwise send its summary under this one's ids.
     */
    fun forgetPlanIdentity(planId: String, planAttemptId: String) {
        if (activeVideoAttempt.get()?.let { it.plan.planId == planId && it.planAttemptId == planAttemptId } == true) {
            return
        }
        synchronized(recentPlans) {
            val identities = recentPlans[planId] ?: return
            identities.removeAll { it.planAttemptId == planAttemptId }
            if (identities.isEmpty()) recentPlans.remove(planId)
        }
    }

    /**
     * The profile a Restore quality's `learned_limit: "clear"` is still owed
     * for: the viewer undid a lowering, but its replan could not go out yet.
     * The next start or replan of that profile carries it, once.
     */
    private val owedClearProfileId = AtomicReference<String?>()

    /**
     * Owes the playing profile a `learned_limit: "clear"`, for a Restore
     * quality that must wait. The next start or replan carries it, and a
     * Restore sent later settles it, so it goes out once whatever replaces it.
     */
    fun oweLearnedLimitClear() {
        owedClearProfileId.set(activeVideoAttempt.get()?.profileId)
    }

    /** A `clear` is still owed: no request has carried it yet. */
    val learnedLimitClearOwed: Boolean get() = owedClearProfileId.get() != null

    /** The owed `clear`, taken: for a request of [profileId], else dropped. */
    private fun takeOwedClear(profileId: String): String? =
        LEARNED_LIMIT_CLEAR.takeIf { owedClearProfileId.getAndSet(null) == profileId }

    /**
     * A request that took the owed `clear` for [profileId] did not succeed:
     * it is owed again, unless a newer Restore already owes one. A second
     * `clear` is harmless.
     */
    private fun reoweClear(profileId: String) {
        owedClearProfileId.compareAndSet(null, profileId)
    }

    private suspend fun modeLearnedLimit(): String? =
        LEARNED_LIMIT_IGNORE.takeIf { bufferingQualityMode() == BufferingQualityMode.NEVER }

    /**
     * The step-down estimate the buffering-quality controller last lowered
     * Auto with, for the playback attempt it names. Without it a later Auto
     * replan undoes the lowering whenever no learned limit applies (a server
     * without `buffering_quality_v1`, or `never` mode): the server plans the
     * source again, playback stalls, and the controller lowers once more. See
     * [KeptStepDownEstimate] and [withStepDownEstimate].
     */
    private val stepDownEstimate = AtomicReference<KeptStepDownEstimate?>()

    /**
     * Returns this request as it should be sent under the kept-estimate rule
     * ([withKeptStepDownEstimate]) and records what it does to
     * [stepDownEstimate]. Call it where the request is built, right before it
     * is sent.
     */
    private fun PlaybackReplanRequestV3.withStepDownEstimate(
        bufferingQuality: BufferingQualityReplan?,
    ): PlaybackReplanRequestV3 {
        var sent = this
        stepDownEstimate.updateAndGet { kept ->
            withKeptStepDownEstimate(kept, bufferingQuality).also { sent = it.request }.kept
        }
        return sent
    }

    /**
     * Forgets the kept step-down estimate now, for a Restore quality whose
     * replan must wait for the one in flight: no replan sent meanwhile may
     * carry the lowering the viewer undid.
     */
    fun discardStepDownEstimate() {
        stepDownEstimate.set(null)
    }

    /**
     * The playing plan's throughput so far, which a lowering sends as
     * `observed_throughput_kbps`; null when it has not measured one or the
     * network changed. A missed start deadline lowers only below the plan's
     * delivered bitrate.
     */
    fun observedPlanThroughputKbps(): Int? = playingPlanThroughputKbps()

    /**
     * Starts the next plan's `throughput_kbps` count now, when the controller
     * adopts a plan with no plan before it: whatever the meter counted since
     * the last summary was not this plan's.
     */
    fun restartPlanThroughput() {
        takePlanMeasurements(0L)
    }

    private fun isContentResetFenced(): Boolean = synchronized(flightFenceLock) {
        contentResetFenceActive
    }

    private fun isDefinitiveStopFencedLocked(sessionId: String, renderedPlanId: String): Boolean =
        (stoppingSessions[sessionId] ?: 0) > 0 ||
            (stoppingPlans[sessionId to renderedPlanId] ?: 0) > 0

    private fun isRetryFenced(flight: ReplanFlight): Boolean = synchronized(flightFenceLock) {
        contentResetFenceActive ||
            flight.retryInterrupted.isCompleted ||
            isDefinitiveStopFencedLocked(flight.sessionId, flight.renderedPlanId)
    }

    internal fun beginDefinitiveStopFence(sessionId: String, planId: String? = null) {
        val jobToCancel = synchronized(flightFenceLock) {
            if (planId == null) {
                stoppingSessions[sessionId] = (stoppingSessions[sessionId] ?: 0) + 1
            } else {
                val key = sessionId to planId
                stoppingPlans[key] = (stoppingPlans[key] ?: 0) + 1
            }
            val flight = activeReplanFlight
            if (flight != null &&
                flight.sessionId == sessionId &&
                (planId == null || flight.renderedPlanId == planId)
            ) {
                flight.retryInterrupted.complete(Unit)
                flight.httpJob
            } else {
                null
            }
        }
        jobToCancel?.cancel(ReplanStopInterruptCancellation())
    }

    internal fun endDefinitiveStopFence(sessionId: String, planId: String? = null) {
        synchronized(flightFenceLock) {
            if (planId == null) {
                val remaining = (stoppingSessions[sessionId] ?: 0) - 1
                if (remaining > 0) stoppingSessions[sessionId] = remaining else stoppingSessions -= sessionId
            } else {
                val key = sessionId to planId
                val remaining = (stoppingPlans[key] ?: 0) - 1
                if (remaining > 0) stoppingPlans[key] = remaining else stoppingPlans -= key
            }
        }
    }

    /**
     * Wakes an offline replan retry loop for [sessionId] without cancelling a
     * live HTTP exchange, so callers awaiting transaction settlement cannot
     * deadlock behind unbounded backoff.
     */
    open fun interruptReplanRetriesForSession(sessionId: String) {
        synchronized(flightFenceLock) {
            val flight = activeReplanFlight
            if (flight != null && flight.sessionId == sessionId) {
                flight.retryInterrupted.complete(Unit)
            }
        }
    }

    private fun Throwable.hasStopInterruptCause(): Boolean =
        generateSequence(this) { it.cause?.takeIf { next -> next !== it } }
            .any { it is ReplanStopInterruptCancellation }

    private fun advanceServerPlanCursorLocked(
        expectedSessionId: String,
        committedPlan: PlaybackPlanV3,
        nextAttemptId: String,
        attemptedPlans: Set<PlanAttempt>,
        candidateAttemptCount: Int,
        replanRequestId: String? = null,
    ) {
        val committedKey = committedPlan.planAttemptKey
        val cursor = ServerPlanCursor(
            planId = committedPlan.planId,
            planAttemptId = nextAttemptId,
            planAttemptKey = committedKey,
            attemptedPlans = attemptedPlans + committedPlan.transportAttempt,
            attemptCount = candidateAttemptCount,
        )
        activeVideoAttempt.updateAndGet { live ->
            if (live?.sessionId == expectedSessionId) {
                live.copy(
                    serverPlanCursor = cursor,
                    lastAcknowledgedReplanRequestId = replanRequestId ?: live.lastAcknowledgedReplanRequestId,
                )
            } else {
                live
            }
        }
    }

    /**
     * Brings [activeVideoAttempt]'s server-facing cursor into step with any
     * replan acknowledgment the journal already saved when a previous caller was
     * cancelled between journal persistence and cursor publication.
     */
    private fun syncAcknowledgedReplanCursorLocked(active: ActiveVideoAttempt): ActiveVideoAttempt {
        val ack = playbackRepository.latestAcknowledgedReplan(active.sessionId) ?: return active
        if (ack.replanRequestId == active.lastAcknowledgedReplanRequestId) return active
        val updated = activeVideoAttempt.updateAndGet { live ->
            if (live?.sessionId != active.sessionId) {
                live
            } else if (ack.replanRequestId == live.lastAcknowledgedReplanRequestId) {
                live
            } else {
                val committedPlan = ack.plan
                val nextCursor = if (committedPlan != null) {
                    val baseCursor = live.serverPlanCursor
                    val priorPlans = baseCursor?.attemptedPlans ?: live.attemptedPlans
                    ServerPlanCursor(
                        planId = committedPlan.planId,
                        planAttemptId = UUID.randomUUID().toString(),
                        planAttemptKey = committedPlan.planAttemptKey,
                        attemptedPlans = priorPlans + committedPlan.transportAttempt,
                        attemptCount = (baseCursor?.attemptCount ?: live.attemptCount) + 1,
                    )
                } else {
                    live.serverPlanCursor
                }
                live.copy(
                    serverPlanCursor = nextCursor,
                    lastAcknowledgedReplanRequestId = ack.replanRequestId,
                )
            }
        }
        return updated?.takeIf { it.sessionId == active.sessionId } ?: active
    }

    private suspend fun runInterruptibleReplanCall(
        flight: ReplanFlight,
        forbidOnContentReset: Boolean,
        fallbackError: ApiResult.NetworkError? = null,
        onSuccessCommitted: (PlaybackDecisionResponseV3) -> Unit = {},
        call: suspend () -> ApiResult<PlaybackDecisionResponseV3>,
    ): ApiResult<PlaybackDecisionResponseV3> {
        val callerContext = currentCoroutineContext()
        synchronized(flightFenceLock) {
            if (isDefinitiveStopFencedLocked(flight.sessionId, flight.renderedPlanId)) {
                flight.retryInterrupted.complete(Unit)
                return fallbackError ?: ApiResult.NetworkError(CancellationException("Playback session stopped"))
            }
            if (forbidOnContentReset && (contentResetFenceActive || flight.retryInterrupted.isCompleted)) {
                flight.retryInterrupted.complete(Unit)
                return fallbackError ?: ApiResult.NetworkError(CancellationException("Playback replan interrupted"))
            }
        }
        return try {
            coroutineScope {
                val deferred = async(start = CoroutineStart.LAZY) {
                    val result = call()
                    if (result is ApiResult.Success) {
                        onSuccessCommitted(result.data)
                    }
                    result
                }
                val cancelReason = synchronized(flightFenceLock) {
                    when {
                        isDefinitiveStopFencedLocked(flight.sessionId, flight.renderedPlanId) -> {
                            flight.retryInterrupted.complete(Unit)
                            "Playback session stopped"
                        }
                        forbidOnContentReset && (contentResetFenceActive || flight.retryInterrupted.isCompleted) -> {
                            flight.retryInterrupted.complete(Unit)
                            "Playback replan interrupted"
                        }
                        else -> {
                            flight.httpJob = deferred
                            null
                        }
                    }
                }
                if (cancelReason != null) {
                    deferred.cancel(ReplanStopInterruptCancellation())
                }
                try {
                    deferred.await()
                } finally {
                    synchronized(flightFenceLock) {
                        if (flight.httpJob === deferred) flight.httpJob = null
                    }
                }
            }
        } catch (cancel: CancellationException) {
            if (!callerContext.isActive) throw cancel
            val interruptedInternally = cancel.hasStopInterruptCause() || synchronized(flightFenceLock) {
                isDefinitiveStopFencedLocked(flight.sessionId, flight.renderedPlanId) ||
                    (forbidOnContentReset && (contentResetFenceActive || flight.retryInterrupted.isCompleted))
            }
            if (interruptedInternally) {
                fallbackError ?: ApiResult.NetworkError(CancellationException("Playback session stopped"))
            } else {
                throw cancel
            }
        }
    }

    /**
     * Settles an interrupted/cancelled journaled replan for [active] verbatim
     * (without rebuilding its request body) and reconciles any journal-saved
     * acknowledgment before issuing a fresh `replan_request_id`. Caller must
     * hold [videoAttemptMutex].
     */
    private suspend fun reconcilePendingReplanLocked(
        active: ActiveVideoAttempt,
    ): PendingReplanReconciliation {
        val current = syncAcknowledgedReplanCursorLocked(active)
        if (!playbackRepository.hasPendingReplan(current.sessionId)) {
            sessionsRequiringReplanReconciliation -= current.sessionId
            return PendingReplanReconciliation.Ready(current)
        }
        if (current.sessionId !in sessionsRequiringReplanReconciliation) {
            return PendingReplanReconciliation.Ready(current)
        }
        val flight = ReplanFlight(
            sessionId = current.sessionId,
            renderedPlanId = current.plan.planId,
        )
        synchronized(flightFenceLock) {
            activeReplanFlight = flight
        }
        val settled = try {
            runInterruptibleReplanCall(
                flight = flight,
                forbidOnContentReset = true,
                onSuccessCommitted = { decision ->
                    val ack = playbackRepository.latestAcknowledgedReplan(current.sessionId)
                    decision.playbackPlan?.let { committedPlan ->
                        val baseCursor = current.serverPlanCursor
                        val priorPlans = baseCursor?.attemptedPlans ?: current.attemptedPlans
                        val nextAttemptCount = (baseCursor?.attemptCount ?: current.attemptCount) + 1
                        advanceServerPlanCursorLocked(
                            expectedSessionId = current.sessionId,
                            committedPlan = committedPlan,
                            nextAttemptId = UUID.randomUUID().toString(),
                            attemptedPlans = priorPlans,
                            candidateAttemptCount = nextAttemptCount,
                            replanRequestId = ack?.replanRequestId,
                        )
                    } ?: ack?.let { acknowledged ->
                        activeVideoAttempt.updateAndGet { live ->
                            if (live?.sessionId == current.sessionId) {
                                live.copy(lastAcknowledgedReplanRequestId = acknowledged.replanRequestId)
                            } else {
                                live
                            }
                        }
                    }
                },
            ) {
                playbackRepository.settlePendingReplanV3(current.sessionId)
                    ?: ApiResult.Error(0, "replan_not_pending", "No pending replan remained to settle.")
            }
        } finally {
            synchronized(flightFenceLock) {
                if (activeReplanFlight === flight) activeReplanFlight = null
            }
        }
        return when (settled) {
            is ApiResult.Success -> {
                sessionsRequiringReplanReconciliation -= current.sessionId
                val refreshed = activeVideoAttempt.get()
                    ?.takeIf { it.sessionId == current.sessionId }
                    ?.let(::syncAcknowledgedReplanCursorLocked)
                    ?: current
                PendingReplanReconciliation.Ready(refreshed)
            }
            is ApiResult.Error -> {
                // Server answered with an HTTP/validation error (e.g. 5xx, 501,
                // invalid_decision): reconciliation completed its resend, so
                // clear the flag. If the intent settled (501/not_pending), let
                // the caller proceed; otherwise return the error and let the
                // journal's replan_pending barrier hold.
                sessionsRequiringReplanReconciliation -= current.sessionId
                if (!playbackRepository.hasPendingReplan(current.sessionId)) {
                    val refreshed = activeVideoAttempt.get()
                        ?.takeIf { it.sessionId == current.sessionId }
                        ?.let(::syncAcknowledgedReplanCursorLocked)
                        ?: current
                    PendingReplanReconciliation.Ready(refreshed)
                } else {
                    PendingReplanReconciliation.Failed(settled)
                }
            }
            is ApiResult.NetworkError -> PendingReplanReconciliation.Failed(settled)
        }
    }

    private suspend fun <T> withSettledVideoAttempt(
        block: suspend () -> T,
    ): T {
        while (true) {
            videoAttemptMutex.lock()
            val pending = pendingVideoPublication
            if (pending == null) {
                val claim = releaseClaims.incrementAndGet()
                currentReleaseClaim = claim
                try {
                    return block()
                } finally {
                    videoAttemptMutex.unlock()
                    // After the unlock, deliberately: the block may have queued
                    // stops for sessions it discarded, and issuing them under
                    // the lock would hold every other caller behind network I/O.
                    drainPendingOwnershipReleases(claim)
                }
            }
            videoAttemptMutex.unlock()
            pending.settled.await()
        }
    }

    /**
     * Runs [start] while no other start does. The lock has a function of its own
     * because the start is so long: in a debug build with the lock in it, it grew
     * past 65,535 code units, and Android skipped the unlock when a start was
     * cancelled there. Every later start then waited until the app was restarted.
     */
    private suspend fun <T> startAlone(start: suspend () -> T): T = contentStartMutex.withLock { start() }

    suspend fun startVideoSessionV3(
        fileId: Int,
        profileId: String,
        capabilities: ClientCodecCapabilities,
        clientPlaybackContext: ClientPlaybackContext,
        audioTrackIndex: Int?,
        subtitleTrackIndex: Int?,
        qualityPreference: String?,
        startPosition: Double?,
        /**
         * The bandwidth half of the user's quality choice
         * (`playback.max_bitrate_kbps`); null is uncapped.
         *
         * Quality is two axes, and the server applies the cap only from what
         * the client sends — nothing on the playback path reads the stored
         * setting. Sending the resolution alone means a capped preset like
         * "1080p Low" delivers 1080p at whatever bitrate the ladder picks,
         * which is the bandwidth the user explicitly declined.
         */
        maxBitrateKbps: Int? = null,
        subtitleFidelityPreference: SubtitleFidelityPreference = SubtitleFidelityPreference.PRESERVE,
        progressPersistence: ProgressPersistenceV3 = ProgressPersistenceV3.SERVER,
        deferPublication: Boolean = false,
        expectedMetadataOwner: AuthScopeSnapshot? = null,
        /** False pins [fileId] through every replan (Watch Party). Null keeps the server default. */
        allowAlternateVersions: Boolean? = null,
        /**
         * Whether admission may take the local route: pass what the stream's
         * media gets, since the server caps the session for the network it
         * was admitted through. Replans keep that cap. False for a Watch
         * Party start: the shared start lets it take the route when its
         * attempt asks Silo Direct, as its stream then may
         * ([streamMayTakeLocalRoute]); it carries no reading taken over the
         * route.
         */
        allowsLocalRoute: Boolean = false,
        /**
         * Advertise [PAUSED_TIMEOUT_V1_FEATURE]: the caller leaves the player
         * when the server ends a session that stayed paused too long. Only the
         * phone and TV video players do; Cast and audiobook starts keep false.
         */
        pausedTimeout: Boolean = false,
        /** `tv` for a Live TV channel play, which also needs client-owned progress; null is a library play. */
        origin: String? = null,
        /**
         * Ask for credential-free media URLs
         * ([org.siloserver.silo.model.playback.HEADER_AUTHENTICATED_MEDIA_V1_FEATURE]
         * and [org.siloserver.silo.model.playback.AUTHORIZED_MEDIA_ORIGINS_V1_FEATURE]):
         * the caller mounts the plan through [SiloPlayerFactory.buildMediaItem],
         * which sends the account header with every media request. Only the
         * phone and TV video players do. Cast and audiobook starts keep false
         * and stay on signed URLs. The start's choice holds for the attempt;
         * replans repeat it without being told.
         */
        headerAuthenticatedMedia: Boolean = false,
        watchPartyPreparation: WatchPartyPreparation? = null,
        /**
         * The attempt a Remote command assigned. The server counts only a session of this attempt
         * as the command's answer, so this start never moves to another one: a Direct plan that
         * cannot open is replanned over regular on the same attempt, and a start that would need a
         * new attempt fails.
         */
        remoteAttempt: String? = null,
        /**
         * A Watch Party start, room member or host, with or without
         * [watchPartyPreparation]. On an Automatic device it never asks Silo
         * Direct, so it and its replans go out exactly as before Silo Direct;
         * on a Direct-only device it asks as any start does (Silo rule 5).
         */
        watchParty: Boolean = watchPartyPreparation != null,
    ): ApiResult<VideoSessionStartV3> = startAlone withLock@{
        watchLocalRoute()
        if (!tokenManager.acceptsMetadataOwner(expectedMetadataOwner, profileId))
            return@withLock ApiResult.Error(0, "identity_changed", "The metadata viewer changed before playback admission.")
        /**
         * The session this call is currently answerable for.
         *
         * Once the server responds it has allocated a session, but every branch
         * below still suspends — acquiring [videoAttemptMutex], emitting a route
         * event, issuing its own stop — before that id is either published into
         * [activeVideoAttempt] or stopped. A cancellation in that window leaves
         * the id owned by nobody: the manager never published it, and the
         * callers never learn it, because they only see an id when this function
         * returns. The transcode then runs on until the server's own expiry,
         * holding a stream slot; a retry can produce a second session for the
         * same screen, or fail outright as "too many streams".
         *
         * So: arm this the moment the response decodes, and clear it only where
         * responsibility genuinely moves — to the manager on publication, or to
         * a stop the *server acknowledged*. A branch that takes ownership back
         * (the replan error path) re-arms it. The finally releases whatever is
         * still held, uncancellably.
         *
         * Scope: this covers ids allocated by *this* call. The internal replan
         * reached from the ReplanRequired branch allocates its own candidates
         * and clears `activeVideoAttempt` before its own suspending cleanup;
         * those windows are held by [stopRetainingFailureLocked] instead, which
         * is the same register-before-stop discipline expressed against the
         * manager's orphan set because those paths already hold
         * [videoAttemptMutex].
         */
        var leasedSessionId: String? = null
        // The attempt this start holds the screen for ([deferredScreen]) before its publication is deferred.
        var heldForAttemptId: String? = null
        try {
            if (progressPersistence == ProgressPersistenceV3.CLIENT && startPosition == null) {
                return@withLock ApiResult.Error(
                    code = 400,
                    error = "client_progress_requires_start_position",
                    message = "Client-owned progress requires an explicit file-local start position.",
                )
            }
            beginContentReset()
            if (!tokenManager.acceptsMetadataOwner(expectedMetadataOwner, profileId))
                return@withLock ApiResult.Error(0, "identity_changed", "The metadata viewer changed before playback admission.")
            val predecessorForPublication = videoAttemptMutex.withLock {
                activeVideoAttempt.get()
            }
            if (!tokenManager.acceptsMetadataOwner(expectedMetadataOwner, profileId))
                return@withLock ApiResult.Error(0, "identity_changed", "The metadata viewer changed before playback admission.")
            val network = networkEvidenceProvider.snapshot()
            // The ending plan's summary goes first: the server plans this start
            // from the headroom it carries, as the probe's estimate does.
            planSummaryWrites.awaitWrites()
            // A replacement attempt or a fallback from Direct can start after
            // the original probe expired or the network changed.
            suspend fun currentEstimate() = bandwidthEstimates.freshEstimateKbps(
                tokenManager.snapshotCurrentScope()?.serverId, allowsLocalRoute,
            )
            val initialEstimate = currentEstimate()
            bandwidthEstimates.playbackStarting()
            if (!tokenManager.acceptsMetadataOwner(expectedMetadataOwner, profileId))
                return@withLock ApiResult.Error(0, "identity_changed", "The metadata viewer changed before playback admission.")
            val owedClear = takeOwedClear(profileId)
            suspend fun newRequest(probeEstimateKbps: Int?) = PlaybackStartRequestV3(
                fileId = fileId,
                profileId = profileId,
                playbackAttemptId = remoteAttempt ?: UUID.randomUUID().toString(),
                qualityPreference = qualityPreference?.lowercase() ?: "auto",
                subtitleFidelityPreference = subtitleFidelityPreference,
                startPosition = startPosition,
                progressPersistence = progressPersistence,
                audioTrackId = audioTrackIndex?.let { stableTrackId(fileId, "audio", it) },
                audioTrackIndex = audioTrackIndex,
                subtitleTrackId = subtitleTrackIndex?.takeIf { it >= 0 }
                    ?.let { stableTrackId(fileId, "subtitle", it) },
                // -1 is the client's "subtitles off" marker, but the server
                // validates subtitle_track_index as 0..10_000 and rejects the
                // whole start with 400 "subtitle_track_index is invalid"
                // (validateTrackPairV3). Omitting the field is how V3 expresses
                // off: ResolveSubtitlePolicyV3 defaults the index to -1 when it
                // is absent and maps index < 0 to SubtitleOffV3, so the plan is
                // identical without tripping the validator. The replan path and
                // the track id above already filter negatives the same way.
                subtitleTrackIndex = subtitleTrackIndex?.takeIf { it >= 0 },
                clientFeatures = playbackClientFeaturesV3(clientPlaybackContext, pausedTimeout, headerAuthenticatedMedia),
                bandwidthCapKbps = maxBitrateKbps?.takeIf { it > 0 },
                bandwidthEstimateKbps = probeEstimateKbps,
                // SequencedPlayback strips the source and learned_limit for a
                // server without buffering_quality_v1; the estimate stays.
                bandwidthEstimateSource = probeEstimateKbps?.let { BANDWIDTH_ESTIMATE_SOURCE_PROBE },
                learnedLimit = owedClear ?: modeLearnedLimit(),
                capabilities = capabilities,
                clientPlaybackContext = clientPlaybackContext,
                allowAlternateVersions = allowAlternateVersions,
                origin = origin,
                watchPartyPreparation = watchPartyPreparation,
                watchParty = watchParty,
            )
            if (!tokenManager.acceptsMetadataOwner(expectedMetadataOwner, profileId))
                return@withLock ApiResult.Error(0, "identity_changed", "The metadata viewer changed before playback admission.")
            var request = newRequest(initialEstimate)
            var result = playbackRepository.startPlaybackV3(request, expectedMetadataOwner, allowsLocalRoute)
            // A replayed start the device may no longer use: a new attempt, once, with no error shown.
            if (remoteAttempt == null && result.isReplacementRequired()) {
                Log.i(TAG, "start answered replacement_required; starting a new attempt")
                val decision = (result as? ApiResult.Success)?.data
                (decision?.playbackPlan?.sessionId ?: decision?.sessionId)?.let { replaced ->
                    withContext(NonCancellable) { stopSessionsRetainingFailures(listOf(replaced)) }
                }
                if (!tokenManager.acceptsMetadataOwner(expectedMetadataOwner, profileId))
                    return@withLock ApiResult.Error(0, "identity_changed", "The metadata viewer changed before playback admission.")
                request = newRequest(currentEstimate())
                result = playbackRepository.startPlaybackV3(request, expectedMetadataOwner, allowsLocalRoute)
            }
            // Contract v1 step 7: the start's plan is opened as the player adopts it. A Direct plan the
            // bundle cannot run stops its session; on an `automatic` device the start goes once more
            // over the regular path, and a `direct_only` one answers direct_unavailable instead.
            var opening: RouteOpening = RouteOpening.NotOpened
            var replanOverRegular = false
            for (regularRetry in listOf(false, true)) {
                val playable = ((result as? ApiResult.Success)?.data?.validateForMedia3() as? PlaybackV3Validation.Playable)
                    ?: break
                // Leased before anything suspends: a cancellation from here on stops it in the finally.
                leasedSessionId = playable.sessionId
                opening = openAdoptedPlan(playable.sessionId, playable.plan)
                if (playable.plan.mountedAfter(opening) != null) break
                val next = unopenedDirectPlan(playable.plan, opening)
                if (remoteAttempt != null && next == UnopenedDirectPlan.RETRY_REGULAR) {
                    // Still leased: the replan below keeps this session and its attempt.
                    replanOverRegular = true
                    break
                }
                // Kept as an orphan until the server confirms the stop, as a content reset's are.
                withContext(NonCancellable) { stopSessionsRetainingFailures(listOf(playable.sessionId)) }
                leasedSessionId = null
                if (regularRetry || next == UnopenedDirectPlan.DIRECT_UNAVAILABLE) {
                    result = directUnavailable()
                    break
                }
                if (!tokenManager.acceptsMetadataOwner(expectedMetadataOwner, profileId))
                    return@withLock ApiResult.Error(0, "identity_changed", "The metadata viewer changed before playback admission.")
                request = newRequest(currentEstimate())
                result = playbackRepository.startPlaybackV3(request, expectedMetadataOwner, allowsLocalRoute, regularTransport = true)
            }
            val playbackAttemptId = request.playbackAttemptId
            if (owedClear != null && result !is ApiResult.Success) reoweClear(profileId)
            return@withLock when (result) {
                is ApiResult.Success -> when (val validated = result.data.validateForMedia3().let {
                    if (replanOverRegular && it is PlaybackV3Validation.Playable) {
                        PlaybackV3Validation.ReplanRequired(DIRECT_PATH_FAILURE_CLASSIFICATION, it.plan, it.sessionId)
                    } else {
                        it
                    }
                }) {
                    is PlaybackV3Validation.Playable -> {
                        leasedSessionId = validated.sessionId
                        if (!tokenManager.acceptsMetadataOwner(expectedMetadataOwner, profileId))
                            return@withLock ApiResult.Error(0, "identity_changed", "The metadata viewer changed after playback admission.")
                        val planAttemptId = UUID.randomUUID().toString()
                        val mounted = (opening as? RouteOpening.Opened)?.plan ?: validated.plan
                        val active = newActiveAttempt(
                            request = request,
                            sessionId = validated.sessionId,
                            plan = mounted,
                            serverFeatures = result.data.serverFeatures.toSet(),
                            planAttemptId = planAttemptId,
                        ).copy(http11Only = opening.requiresHttp11)
                        videoAttemptMutex.withLock {
                            if (!tokenManager.acceptsMetadataOwner(expectedMetadataOwner, profileId))
                                throw CancellationException("The metadata viewer changed before playback publication.")
                            installActiveVideoAttemptLocked(
                                replacement = active,
                                predecessor = predecessorForPublication,
                                deferPublication = deferPublication,
                            )
                        }
                        // Published: the manager owns this id now, so teardown
                        // is its problem rather than this call's.
                        leasedSessionId = null
                        passthroughSuppression.beginAttempt(active.planAttemptKey)
                        reportActiveVideoEvent("plan_selected", network.asRouteDiagnostics())
                        ApiResult.Success(
                            VideoSessionStartV3.Ready(
                                session = mounted.toSessionResponse(validated.sessionId, profileId, fileId),
                                plan = mounted,
                                playbackAttemptId = playbackAttemptId,
                                planAttemptId = planAttemptId,
                                planAttemptKey = active.planAttemptKey,
                                capabilities = request.capabilities,
                                clientPlaybackContext = request.clientPlaybackContext,
                            ),
                        )
                    }
                    is PlaybackV3Validation.Terminal -> {
                        leasedSessionId =
                            result.data.playbackPlan?.sessionId ?: result.data.sessionId
                        if (!deferPublication) {
                            videoAttemptMutex.withLock {
                                activeVideoAttempt.set(null)
                            }
                        }
                        emitRouteEvent(
                            PlaybackRouteEventV3(
                                playbackAttemptId = playbackAttemptId,
                                sessionId = result.data.sessionId,
                                event = "terminal",
                                fallbackReason = validated.reason,
                                outputContextId = request.clientPlaybackContext.output.outputContextId,
                            ),
                        )
                        // Only a stop the server acknowledged discharges the
                        // lease. An Error/NetworkError does not throw, so
                        // clearing on the call alone would drop the session on
                        // exactly the failure the lease exists to survive.
                        val stopped = (result.data.playbackPlan?.sessionId ?: result.data.sessionId)
                            ?.let { stopPlaybackClosingRoute(it) }
                        if (stopped.isStopDischarged()) leasedSessionId = null
                        ApiResult.Success(
                            VideoSessionStartV3.Terminal(validated.reason, validated.message, validated.retryable),
                        )
                    }
                    is PlaybackV3Validation.Incompatible -> {
                        leasedSessionId = validated.allocatedSessionId
                        if (!deferPublication) {
                            videoAttemptMutex.withLock {
                                activeVideoAttempt.set(null)
                            }
                        }
                        val stopped = validated.allocatedSessionId
                            ?.let { stopPlaybackClosingRoute(it) }
                        if (stopped.isStopDischarged()) leasedSessionId = null
                        ApiResult.Success(VideoSessionStartV3.ServerUpgradeRequired)
                    }
                    is PlaybackV3Validation.ReplanRequired -> {
                        leasedSessionId = validated.sessionId
                        // The plan is well-formed but names a client-side
                        // correction or transformation this build cannot
                        // execute. Preserve the allocated session and give the
                        // planner exactly one chance to route around it.
                        val planAttemptId = UUID.randomUUID().toString()
                        val active = newActiveAttempt(
                            request = request,
                            sessionId = validated.sessionId,
                            plan = validated.plan,
                            serverFeatures = result.data.serverFeatures.toSet(),
                            planAttemptId = planAttemptId,
                        )
                        videoAttemptMutex.withLock {
                            // Deferred: the screen keeps the predecessor through the replan below,
                            // whose network calls come before the publication is.
                            if (deferPublication) {
                                heldForAttemptId = active.playbackAttemptId
                                deferScreen(active.playbackAttemptId, predecessorForPublication) { activeVideoAttempt.set(active) }
                            } else {
                                activeVideoAttempt.set(active)
                            }
                        }
                        // The lease STAYS ARMED across the nested replan. Being
                        // installed as the active attempt is not the same as
                        // being findable: nothing outside this call has the id
                        // yet, and the replan below suspends — on
                        // finishContentReset, then on its own mutex — before it
                        // reaches any cancellation-safe cleanup of its own. A
                        // cancellation in that window used to leave the session
                        // installed, unknown to every caller, and running until
                        // the server expired it. The branches after the replan
                        // clear or re-arm it once its fate is decided.
                        passthroughSuppression.beginAttempt(active.planAttemptKey)
                        finishContentReset()
                        // A Direct plan that cannot open goes once more over regular inside the replan,
                        // as at a start (a direct_only device answers direct_unavailable).
                        val replanResult = replanActiveVideoSession(
                            classification = validated.reason,
                            message = if (replanOverRegular) DIRECT_PATH_FAILURE_MESSAGE else UNEXECUTABLE_ROUTE_MESSAGE,
                            positionSeconds = startPosition ?: 0.0,
                            audioTrackIndex = audioTrackIndex,
                            subtitleTrackIndex = subtitleTrackIndex,
                            transport = MEDIA_TRANSPORT_REGULAR.takeIf { replanOverRegular },
                        )
                        if (deferPublication) {
                            var abandonedSessionId: String? = null
                            var reverted = false
                            videoAttemptMutex.withLock {
                                val replacement = activeVideoAttempt.get()
                                val ready = replanResult is ApiResult.Success &&
                                    replanResult.data is VideoSessionStartV3.Ready
                                if (ready && replacement != null) {
                                    // The hold from the install above, named for the attempt the replan left active.
                                    deferredScreen = DeferredScreen(replacement.playbackAttemptId, predecessorForPublication)
                                    pendingVideoPublication = PendingVideoPublication(
                                        replacement = replacement,
                                        predecessor = predecessorForPublication,
                                    )
                                } else {
                                    if (replacement?.sessionId == active.sessionId) {
                                        abandonedSessionId = active.sessionId
                                    }
                                    endDeferredScreen { revertRenderedPlanKeepingCursor(predecessorForPublication) }
                                    reverted = true
                                    predecessorForPublication?.let {
                                        passthroughSuppression.beginAttempt(it.planAttemptKey)
                                    }
                                }
                            }
                            // The predecessor is on screen again with no adoption of its own: a replan that
                            // failed at once left no attempt active meanwhile, so a change of the Local route
                            // or the setting then judged nothing. It is judged now, as after a rollback.
                            if (reverted) checkLocalRoute()
                            // The lock above decided this id's fate. Either it
                            // was abandoned — in which case the lease names it
                            // until the stop is acknowledged — or it is the
                            // published replacement and the manager owns it.
                            leasedSessionId = abandonedSessionId
                            val stopped = abandonedSessionId
                                ?.let { stopPlaybackClosingRoute(it) }
                            if (stopped.isStopDischarged()) leasedSessionId = null
                        } else if (
                            replanResult is ApiResult.Error ||
                            replanResult is ApiResult.NetworkError
                        ) {
                            val cleared = videoAttemptMutex.withLock {
                                activeVideoAttempt.compareAndSet(active, null)
                            }
                            if (cleared) {
                                // Same reasoning as the deferred branch: the CAS
                                // above removed the manager's only reference.
                                leasedSessionId = validated.sessionId
                                val stopped =
                                    stopPlaybackClosingRoute(validated.sessionId)
                                if (stopped.isStopDischarged()) leasedSessionId = null
                            }
                        } else {
                            // Replan succeeded and published through the manager.
                            // The base id is either the committed attempt or was
                            // stopped by the replan itself; either way this call
                            // is no longer answerable for it, and leaving the
                            // lease armed would have the finally stop a session
                            // that is playing.
                            leasedSessionId = null
                        }
                        replanResult
                    }
                }
                is ApiResult.Error -> result
                is ApiResult.NetworkError -> result
            }
        } finally {
            finishContentReset()
            // However the start ended (a failure, a cancellation at any suspension point), the
            // hold it took does not outlive it unless its publication is pending.
            heldForAttemptId?.let { withContext(NonCancellable) { endHoldWithoutPublication(it) } }
            // NonCancellable because this runs precisely when the surrounding
            // work was cancelled. Failures stay queued in orphanedSessionIds so
            // the next content reset drains them.
            leasedSessionId?.let { orphan ->
                withContext(NonCancellable) {
                    stopSessionsRetainingFailures(listOf(orphan))
                }
            }
        }
    }

    /**
     * Ends the hold a deferred start took for [attemptId] when no publication
     * of that attempt is pending: when no attempt or the held one is active,
     * the attempt the screen shows is put back as the active one first (any
     * other active attempt is left as it is), then the hold ends
     * ([endDeferredScreen]), and the plan on screen is judged again. Nothing
     * when the hold names another attempt.
     */
    private suspend fun endHoldWithoutPublication(attemptId: String) {
        val ended = videoAttemptMutex.withLock {
            val held = deferredScreen?.takeIf { it.replacementAttemptId == attemptId } ?: return@withLock false
            if (pendingVideoPublication?.replacement?.playbackAttemptId == attemptId) return@withLock false
            endDeferredScreen {
                val active = activeVideoAttempt.get()
                if (active == null || active.playbackAttemptId == attemptId) revertRenderedPlanKeepingCursor(held.shown)
            }
            held.shown?.let { passthroughSuppression.beginAttempt(it.planAttemptKey) }
            true
        }
        if (ended) checkLocalRoute()
    }

    private fun newActiveAttempt(
        request: PlaybackStartRequestV3,
        sessionId: String,
        plan: PlaybackPlanV3,
        serverFeatures: Set<String>,
        planAttemptId: String,
    ): ActiveVideoAttempt {
        // Server-minted and opaque: the client stores it and echoes it back, it
        // never derives one.
        val planAttemptKey = plan.planAttemptKey
        return ActiveVideoAttempt(
            fileId = request.fileId,
            profileId = request.profileId,
            capabilities = request.capabilities,
            context = request.clientPlaybackContext,
            playbackAttemptId = request.playbackAttemptId,
            qualityPreference = request.qualityPreference,
            bandwidthCapKbps = request.bandwidthCapKbps,
            sessionId = sessionId,
            plan = plan,
            serverFeatures = serverFeatures,
            planAttemptId = planAttemptId,
            planAttemptKey = planAttemptKey,
            localMutations = emptyList(),
            attemptedPlans = setOf(plan.transportAttempt),
            attemptCount = 1,
            startedAtElapsedRealtimeMs = SystemClock.elapsedRealtime(),
            firstFrameReported = false,
            pausedTimeout = PAUSED_TIMEOUT_V1_FEATURE in request.clientFeatures,
        ).also { rememberPlan(it, request.estimateSentFor(plan)) }
    }

    /**
     * The estimate the `plan_summary` of [plan] reports: the one the request
     * that produced it carried. That is decided by the `media_transport` the
     * request sent, not by the plan's: a `direct` request never carries the
     * stored regular probe reading (contract v1 step 6), even when the
     * server answers it with a regular plan. Real measurements stay.
     */
    private fun PlaybackStartRequestV3.estimateSentFor(plan: PlaybackPlanV3): Int? {
        val sent = plan.directSource?.sentTransport ?: return bandwidthEstimateKbps
        return withMediaTransport(sent).bandwidthEstimateKbps
    }

    /** See the start's [estimateSentFor]. */
    private fun PlaybackReplanRequestV3.estimateSentFor(plan: PlaybackPlanV3): Int? {
        val sent = plan.directSource?.sentTransport ?: return bandwidthEstimateKbps
        return withMediaTransport(sent).bandwidthEstimateKbps
    }

    private fun installActiveVideoAttemptLocked(
        replacement: ActiveVideoAttempt,
        predecessor: ActiveVideoAttempt?,
        deferPublication: Boolean,
    ) {
        if (!deferPublication) {
            activeVideoAttempt.set(replacement)
            pendingVideoPublication = null
            deferredScreen = null
            return
        }
        val shown = predecessor?.takeIf { it.sessionId != replacement.sessionId }
        // The publication and the hold first, then the attempt: a check between them reads the
        // hold with the attempt still on screen ([onScreen] reads the hold, not the publication).
        pendingVideoPublication = PendingVideoPublication(replacement = replacement, predecessor = shown)
        deferScreen(replacement.playbackAttemptId, shown) { activeVideoAttempt.set(replacement) }
    }

    private suspend fun beginContentReset() {
        val callerContext = currentCoroutineContext()
        synchronized(flightFenceLock) {
            contentResetFenceActive = true
            activeReplanFlight?.retryInterrupted?.complete(Unit)
        }
        var resetState: Pair<List<String>, String?>? = null
        while (resetState == null) {
            videoAttemptMutex.lock()
            val pending = pendingVideoPublication
            if (pending != null) {
                videoAttemptMutex.unlock()
                // Bounded, because settlement is owned by a *different* object.
                // The manager's pending publication is created inside
                // startVideoSessionV3, while the lifecycle's counterpart is
                // installed by the caller afterwards; a cancellation between the
                // two leaves this one with nobody to settle it. Waiting forever
                // then wedged every future start — an unrecoverable spinner —
                // because the lifecycle-side recovery hatch reports success when
                // its own pending is absent and never consults this one.
                val settled = if (pendingPublicationSettleTimeoutMs == null) {
                    pending.settled.await()
                } else {
                    withTimeoutOrNull(pendingPublicationSettleTimeoutMs) {
                        pending.settled.await()
                    }
                }
                if (settled == null) {
                    Log.w(
                        TAG,
                        "pending publication ${pending.replacement.sessionId} never settled; rolling it back",
                    )
                    rollbackUnpublishedVideoSession(pending.replacement.sessionId)
                    // Guarantees progress even if the rollback found nothing to
                    // do: an unsettled deferred publication must not outlive the
                    // start that is waiting on it.
                    pending.settled.complete(Unit)
                    videoAttemptMutex.withLock {
                        if (pendingVideoPublication === pending) pendingVideoPublication = null
                        if (deferredScreen?.replacementAttemptId == pending.replacement.playbackAttemptId) deferredScreen = null
                    }
                }
                continue
            }
            try {
                // Publication settlement was observed while holding the same
                // mutex used to fence replans. Marking the reset in progress
                // here prevents a new pending publication from appearing
                // between the check above and staged-candidate drainage.
                contentResetInProgress = true
                val activeSessionId = activeVideoAttempt.get()?.sessionId
                resetState = (
                    drainStagedCandidateSessionsLocked(
                        protectedSessionIds = setOfNotNull(activeSessionId),
                    )
                ).distinct().filterNot { it == activeSessionId } to activeSessionId
            } finally {
                videoAttemptMutex.unlock()
            }
        }
        val (candidateSessionIds, protectedSessionId) = checkNotNull(resetState)
        withContext(NonCancellable) {
            try {
                stopSessionsRetainingFailures(candidateSessionIds)
            } finally {
                drainOrphanedSessions(protectedSessionIds = setOfNotNull(protectedSessionId))
            }
        }
        callerContext.ensureActive()
    }

    private suspend fun finishContentReset() {
        withContext(NonCancellable) {
            synchronized(flightFenceLock) {
                contentResetFenceActive = false
            }
            videoAttemptMutex.withLock {
                contentResetInProgress = false
            }
        }
    }

    private fun drainStagedCandidateSessionsLocked(
        protectedSessionIds: Set<String>,
    ): List<String> = stagedVideoReplans.keys
        .map { it.candidateSessionId }
        .distinct()
        .filter { it !in protectedSessionIds }
        .also { stagedVideoReplans.clear() }

    private fun drainStagedCandidateSessionsForBaseLocked(
        baseSessionId: String,
        protectedSessionIds: Set<String>,
    ): List<String> {
        val matchingHandles = stagedVideoReplans.keys
            .filter { it.baseSessionId == baseSessionId }
        matchingHandles.forEach { stagedVideoReplans.remove(it) }
        val remainingCandidateSessionIds = stagedVideoReplans.keys
            .mapTo(mutableSetOf()) { it.candidateSessionId }
        return matchingHandles
            .map { it.candidateSessionId }
            .distinct()
            .filter { it !in protectedSessionIds && it !in remainingCandidateSessionIds }
    }

    internal fun activeSessionIdForTest(): String? = activeVideoAttempt.get()?.sessionId

    internal fun activePlanForTest(): PlaybackPlanV3? = activeVideoAttempt.get()?.plan

    /** The quality pair the active video attempt plays at, or null with none active. */
    fun activeVideoQualityPair(): PlaybackQualityPair? = activeVideoAttempt.get()?.let {
        PlaybackQualityPair(it.qualityPreference, it.bandwidthCapKbps)
    }

    /** Read the file and cap from the same attempt. A replan can select another version. */
    fun activeVideoPickedQuality(quality: String): PickedQuality? = activeVideoAttempt.get()?.let {
        pickedQuality(
            picked = quality,
            fileId = it.plan.effectiveMediaFileId ?: it.fileId,
            active = PlaybackQualityPair(it.qualityPreference, it.bandwidthCapKbps),
        )?.copy(requestedFileId = it.plan.requestedMediaFileId ?: it.fileId)
    }

    /** The Quality menu entries of the active video attempt's plan; empty with none active. */
    fun activeVideoAvailableQualities(): List<PlaybackAvailableQualityV3> =
        activeVideoAttempt.get()?.plan?.availableQualities.orEmpty()

    /**
     * Whether the settled active video attempt for [sessionId] (or any active
     * attempt when [sessionId] is null) already matches [output]'s
     * planning-relevant capabilities. Returns false while a deferred
     * publication is unsettled so callers never suppress a route change based
     * on a replacement that may still roll back.
     */
    open fun activeVideoAttemptMatchesOutputRoute(
        output: PlaybackOutputContext,
        sessionId: String? = null,
    ): Boolean {
        if (pendingVideoPublication != null) return false
        val active = activeVideoAttempt.get() ?: return false
        if (sessionId != null && active.sessionId != sessionId) return false
        return active.context.output.hasSamePlanningRouteAs(output)
    }

    internal suspend fun orphanedSessionIdsForTest(): Set<String> =
        videoAttemptMutex.withLock { orphanedSessionIds.toSet() }

    suspend fun replanActiveVideoSession(
        classification: String,
        message: String? = null,
        positionSeconds: Double,
        audioTrackIndex: Int?,
        subtitleTrackIndex: Int?,
        decoderName: String? = null,
        diagnostics: Map<String, String> = emptyMap(),
        qualityPreference: String? = null,
        capabilities: ClientCodecCapabilities? = null,
        clientPlaybackContext: ClientPlaybackContext? = null,
        /**
         * Replaces both the quality preference and the bandwidth cap, for this
         * request and every later one in the session: the phone moving between
         * its main and cellular pair, or a quality picked in the player (Auto
         * takes the saved cap for the connection, a rung its own bitrate).
         * Null keeps the session's.
         */
        qualityPair: PlaybackQualityPair? = null,
        /** See [prepareActiveVideoSessionReplanLocked]. */
        bufferingQuality: BufferingQualityReplan? = null,
        /** See [isUserIntentReplan]; a network move of the quality pair passes false. */
        userIntent: Boolean = isUserIntentReplan(classification, bufferingQuality),
        /** The `media_transport` to send, whatever the active plan carries; a waiting Silo Direct action's goes first. */
        transport: String? = null,
    ): ApiResult<VideoSessionStartV3> = withSettledVideoAttempt {
        val operation = replanOperation(classification, bufferingQuality)
        // A Silo Direct `replan` action waiting on this session's failure recovery: this
        // replan sends the action's transport and answers it.
        val order = takeDirectReplanOrder(activeVideoAttempt.get()?.sessionId, operation, userIntent)
        if (order?.requireHttp11 == true) pinHttp11(order.sessionId)
        suspend fun send(transport: String?): ApiResult<VideoSessionStartV3> = when (
            val prepared = prepareActiveVideoSessionReplanLocked(
                classification = classification,
                message = message,
                positionSeconds = positionSeconds,
                audioTrackIndex = audioTrackIndex,
                subtitleTrackIndex = subtitleTrackIndex,
                decoderName = decoderName,
                diagnostics = diagnostics,
                qualityPreference = qualityPreference,
                capabilities = capabilities,
                clientPlaybackContext = clientPlaybackContext,
                qualityPair = qualityPair,
                operation = operation,
                bufferingQuality = bufferingQuality,
                // A rejected subtitle retry must not tear down healthy video.
                // Reuse staged rejection cleanup while successful retries still commit.
                preserveImmediateOutcomes = classification !in SUBTITLE_SELECTION_FAILURE_CLASSIFICATIONS,
                registerStaged = false,
                userIntent = userIntent,
                actionTransport = transport,
            )
        ) {
            is ApiResult.Success -> when (val value = prepared.data) {
                is PreparedVideoReplan.ReadyToCommit -> commitPreparedVideoReplanLocked(
                    staged = value.staged,
                    prepared = value.prepared,
                    deferPublication = false,
                )
                is PreparedVideoReplan.ImmediateOutcome -> ApiResult.Success(value.value)
            }
            is ApiResult.Error -> prepared
            is ApiResult.NetworkError -> prepared
        }
        var outcome: ApiResult<VideoSessionStartV3>? = null
        try {
            // The start's rule for every replan: on an `automatic` device a Direct plan that cannot
            // open is asked for once more over regular, and only then fails. A `direct_only` one
            // answered direct_unavailable and never goes regular.
            outcome = send(order?.transport ?: transport).let { first ->
                if (first.isDirectPlanNotOpened()) send(MEDIA_TRANSPORT_REGULAR) else first
            }
            outcome
        } finally {
            order?.let { settleCarriedOrder(it, outcome) }
        }
    }

    suspend fun stageActiveVideoSessionReplan(
        classification: String,
        message: String? = null,
        positionSeconds: Double,
        audioTrackIndex: Int?,
        subtitleTrackIndex: Int?,
        decoderName: String? = null,
        diagnostics: Map<String, String> = emptyMap(),
        qualityPreference: String? = null,
        capabilities: ClientCodecCapabilities? = null,
        clientPlaybackContext: ClientPlaybackContext? = null,
        /** Replaces quality and cap as on [replanActiveVideoSession]: a quality picked in the player. */
        qualityPair: PlaybackQualityPair? = null,
        /** See [prepareActiveVideoSessionReplanLocked]. */
        bufferingQuality: BufferingQualityReplan? = null,
        /** See [isUserIntentReplan]. */
        userIntent: Boolean = isUserIntentReplan(classification, bufferingQuality),
    ): ApiResult<StagedVideoReplan> = withSettledVideoAttempt {
        suspend fun prepare(transport: String?, register: Boolean): ApiResult<PreparedVideoReplan> =
            prepareActiveVideoSessionReplanLocked(
                classification = classification,
                message = message,
                positionSeconds = positionSeconds,
                audioTrackIndex = audioTrackIndex,
                subtitleTrackIndex = subtitleTrackIndex,
                decoderName = decoderName,
                diagnostics = diagnostics,
                qualityPreference = qualityPreference,
                capabilities = capabilities,
                clientPlaybackContext = clientPlaybackContext,
                operation = replanOperation(classification, bufferingQuality),
                preserveImmediateOutcomes = false,
                qualityPair = qualityPair,
                bufferingQuality = bufferingQuality,
                registerStaged = register,
                userIntent = userIntent,
                actionTransport = transport,
                // Run by the commit, under the lock it holds.
                regularRetry = if (register) ({ prepare(MEDIA_TRANSPORT_REGULAR, register = false) }) else null,
            )
        when (
            val prepared = prepare(transport = null, register = true)
        ) {
            is ApiResult.Success -> when (val value = prepared.data) {
                is PreparedVideoReplan.ReadyToCommit -> ApiResult.Success(value.staged)
                is PreparedVideoReplan.ImmediateOutcome -> ApiResult.Error(
                    code = 500,
                    error = "invalid_staged_replan_state",
                    message = "A staged replan unexpectedly produced an immediate playback outcome.",
                )
            }
            is ApiResult.Error -> prepared
            is ApiResult.NetworkError -> prepared
        }
    }

    private suspend fun prepareActiveVideoSessionReplanLocked(
        classification: String,
        message: String? = null,
        positionSeconds: Double,
        audioTrackIndex: Int?,
        subtitleTrackIndex: Int?,
        decoderName: String? = null,
        diagnostics: Map<String, String> = emptyMap(),
        qualityPreference: String? = null,
        capabilities: ClientCodecCapabilities? = null,
        clientPlaybackContext: ClientPlaybackContext? = null,
        operation: String,
        preserveImmediateOutcomes: Boolean,
        qualityPair: PlaybackQualityPair? = null,
        /**
         * A replan the buffering-quality controller asked for. The callers
         * send it as `quality_change` (see [replanOperation]); its quality
         * preference replaces any other, and its estimate, estimate source
         * and `learned_limit` go on the request. [sendReplan] then drops the
         * source and `learned_limit` for a server without
         * `buffering_quality_v1`. The session's bandwidth cap still applies.
         * Null leaves the request unchanged, apart from the remembered
         * step-down estimate (see [stepDownEstimate]).
         */
        bufferingQuality: BufferingQualityReplan? = null,
        registerStaged: Boolean,
        /** A track, quality or output change the user made: it asks Silo Direct for a transport again. */
        userIntent: Boolean,
        /** A Silo Direct `replan` action's `media_transport`, or `regular` for a retry, which this replan sends whatever the plan on screen carries. */
        actionTransport: String? = null,
        /** See [PreparedStagedVideoReplan.regularRetry]. */
        regularRetry: (suspend () -> ApiResult<PreparedVideoReplan>)? = null,
    ): ApiResult<PreparedVideoReplan> {
        if (contentResetInProgress || isContentResetFenced()) {
            return ApiResult.Error(
                code = 409,
                error = "content_reset_in_progress",
                message = "A replacement playback content session is still being installed.",
            )
        }
        val initialActive = activeVideoAttempt.get() ?: return ApiResult.Error(
            code = 409,
            error = "playback_attempt_not_active",
            message = "No protocol-v3 playback attempt is active.",
        )
        if (operation == SEEK_REANCHOR_V3_OPERATION || operation == SEEK_FAILURE_RECOVERY_V3_OPERATION) {
            return ApiResult.Error(
                code = 400,
                error = "reserved_playback_operation",
                message = "Seek operations must use the dedicated playback session methods.",
            )
        }
        val intent = operation in INTENT_V3_OPERATIONS
        val effectiveQuality = (bufferingQuality?.qualityPreference ?: qualityPair?.qualityPreference ?: qualityPreference)
            ?.lowercase()
            ?: initialActive.qualityPreference
        // Mirror the server's own validator so a malformed operation is caught
        // before it costs a round trip: failure recovery must name what failed,
        // and a quality change must name the rung it wants — an empty
        // preference would silently mean "auto", a different user intent than
        // the menu selection this operation models.
        if (!intent && classification.isBlank()) {
            return ApiResult.Error(
                code = 400,
                error = "invalid_replan_operation",
                message = "Failure recovery requires a failure classification.",
            )
        }
        if (operation == QUALITY_CHANGE_V3_OPERATION && effectiveQuality.isBlank()) {
            return ApiResult.Error(
                code = 400,
                error = "invalid_replan_operation",
                message = "A quality change requires a quality preference.",
            )
        }
        val active = when (val reconciled = reconcilePendingReplanLocked(initialActive)) {
            is PendingReplanReconciliation.Ready -> reconciled.active
            is PendingReplanReconciliation.Failed -> return reconciled.error
        }
        val currentCapabilities = capabilities?.forVideoSource(active.plan.source) ?: active.capabilities
        val currentContext = clientPlaybackContext ?: active.context
        val effectiveBandwidthCapKbps = if (qualityPair != null) {
            qualityPair.bandwidthCapKbps?.takeIf { it > 0 }
        } else {
            active.bandwidthCapKbps
        }
        val requestedAudio = selectedTrackIdentity(active, "audio", audioTrackIndex, active.plan.selectedTracks.audio)
        val requestedSubtitle = subtitleTrackIndex?.takeIf { it >= 0 }
            ?.let { selectedTrackIdentity(active, "subtitle", it, active.plan.selectedTracks.subtitle) }
        val network = networkEvidenceProvider.snapshot()
        // A rollback can leave the player rendering its predecessor after the
        // server has committed the candidate. In that state the cursor is one
        // atomic server-facing identity tuple; mixing its plan id with the
        // rendered plan's key/history produces a request that never existed.
        val cursor = active.serverPlanCursor
        val (serverPlanId, serverPlanAttemptId, failedKey) = active.serverControlIdentity
        // An intent operation is a user's choice, not a failure: the previous
        // route stays eligible, so no attempt history is sent and the attempt
        // counter restarts. `output_route_changed` is still failure-shaped —
        // the route the client was using genuinely stopped working — but its
        // history restarts only when planning-relevant output capabilities
        // changed. Android may advance an opaque context generation during a
        // player remount; reopening failed plans for that callback creates an
        // endless direct/remux/transcode cycle.
        val materiallyChangedOutputRoute = classification == "output_route_changed" &&
            !active.context.output.hasSamePlanningRouteAs(currentContext.output)
        // A pure route-only callback on an identical planning route cannot
        // produce a different server recipe, and sending it as failure_recovery
        // would add the healthy plan key to attempted_plan_keys (forcing a
        // downgrade or replan_loop_detected) and reset PassthroughSuppressionRegistry.
        // Adopt the active plan in place with the updated context instead.
        val audioUnchangedForRouteNoOp = audioTrackIndex == null || requestedAudio == active.plan.selectedTracks.audio
        val pureNonMaterialOutputRouteChange = classification == "output_route_changed" &&
            !materiallyChangedOutputRoute &&
            bufferingQuality == null &&
            cursor == null &&
            effectiveQuality == active.qualityPreference &&
            effectiveBandwidthCapKbps == active.bandwidthCapKbps &&
            audioUnchangedForRouteNoOp &&
            requestedSubtitle == active.plan.selectedTracks.subtitle
        if (pureNonMaterialOutputRouteChange) {
            val ready = VideoSessionStartV3.Ready(
                session = active.plan.toSessionResponse(
                    active.sessionId,
                    active.profileId,
                    active.fileId,
                ),
                plan = active.plan,
                playbackAttemptId = active.playbackAttemptId,
                planAttemptId = active.planAttemptId,
                planAttemptKey = active.planAttemptKey,
                capabilities = currentCapabilities,
                clientPlaybackContext = currentContext,
                inPlace = true,
            )
            val next = active.copy(
                capabilities = currentCapabilities,
                context = currentContext,
            )
            val staged = StagedVideoReplan(
                basePlaybackAttemptId = active.playbackAttemptId,
                baseSessionId = active.sessionId,
                basePlanAttemptId = active.planAttemptId,
                candidate = ready,
                candidateSessionId = active.sessionId,
                outputContextId = next.context.output.outputContextId,
            )
            val preparedCandidate = PreparedStagedVideoReplan(
                nextAttempt = next,
                fallbackReason = classification,
                bandwidthEstimateKbps = null,
                noOpRouteAdoption = true,
                replanRequestId = null,
            )
            if (registerStaged) {
                stagedVideoReplans[staged] = preparedCandidate
            }
            return ApiResult.Success(
                PreparedVideoReplan.ReadyToCommit(staged, preparedCandidate),
            )
        }
        val invalidation = intent || (
            classification in USER_INVALIDATION_CLASSIFICATIONS &&
                (classification != "output_route_changed" || materiallyChangedOutputRoute)
        )
        val attemptedPlans = if (invalidation) {
            emptySet()
        } else {
            cursor?.attemptedPlans ?: active.attemptedPlans
        }
        val requestAttemptCount = if (invalidation) {
            1
        } else {
            cursor?.attemptCount ?: active.attemptCount
        }
        val candidateAttemptCount = if (invalidation) 1 else requestAttemptCount + 1
        emitRouteEvent(
            PlaybackRouteEventV3(
                playbackAttemptId = active.playbackAttemptId,
                sessionId = active.sessionId,
                planId = active.plan.planId,
                planAttemptId = active.planAttemptId,
                planAttemptKey = active.planAttemptKey,
                event = if (invalidation) "plan_invalidated" else "plan_failed",
                failureClassification = classification.takeIf { it.isNotBlank() },
                appliedQuirkIds = active.plan.appliedQuirks.map { it.id },
                quirkRegistryRevision = active.plan.appliedQuirks.firstOrNull()?.registryRevision,
                outputContextId = currentContext.output.outputContextId,
                diagnostics = diagnostics + mapOfNotNull("decoder_name" to decoderName) +
                    network.asRouteDiagnostics(),
            ),
        )
        // The controller claimed a slow link on a reading of this plan. The
        // meter has none once the network changed, and the server would learn
        // that reading against the new connection, so the claim goes with the
        // reading or not at all; the estimate still lowers.
        val observedThroughput = playingPlanThroughputKbps()
            .takeIf { bufferingQuality?.bandwidthEstimateSource == BANDWIDTH_ESTIMATE_SOURCE_OBSERVED_REBUFFER }
        val estimateSource = bufferingQuality?.bandwidthEstimateSource
            ?.takeUnless { it == BANDWIDTH_ESTIMATE_SOURCE_OBSERVED_REBUFFER && observedThroughput == null }
        // Address the server by the plan IT holds, not the one we are rendering.
        // After a rollback those differ, and using the rendered plan sends a
        // retired failedPlanId that the server rejects with 409.
        val request = PlaybackReplanRequestV3(
            clientFeatures = playbackClientFeaturesV3(currentContext, active.pausedTimeout),
            operation = operation,
            playbackAttemptId = active.playbackAttemptId,
            replanRequestId = UUID.randomUUID().toString(),
            failedPlanId = serverPlanId,
            planAttemptId = serverPlanAttemptId,
            planAttemptKey = failedKey,
            attemptedPlanKeys = attemptedPlans.keysForServer(),
            // Route changes the client made to the server's recipe on its own.
            // The server folds them into the keys it excludes; the client never
            // hashes anything itself.
            localMutations = active.localMutations,
            attemptCount = requestAttemptCount,
            qualityPreference = effectiveQuality,
            positionSeconds = positionSeconds,
            // The cap is a per-request delivery ceiling: omitting it on a
            // replan would silently lift the user's bandwidth limit for the
            // rest of the session. A new pair replaces it from here on.
            bandwidthCapKbps = effectiveBandwidthCapKbps,
            bandwidthEstimateKbps = bufferingQuality?.bandwidthEstimateKbps,
            bandwidthEstimateSource = estimateSource,
            // A lowering also reports what the plan it leaves actually received.
            observedThroughputKbps = observedThroughput,
            learnedLimit = bufferingQuality?.learnedLimit,
            selectedTracks = SelectedPlaybackTracksV3(
                audio = requestedAudio,
                subtitle = requestedSubtitle,
            ),
            // Intent operations describe a user's choice, so they carry no
            // failure block at all.
            failure = if (intent) null else PlaybackFailureV3(classification, message, decoderName),
            capabilities = currentCapabilities,
            clientPlaybackContext = currentContext,
        ).withStepDownEstimate(bufferingQuality)
        var committedPlanAttemptId: String? = null
        val result = sendReplan(
            sessionId = active.sessionId,
            renderedPlanId = active.plan.planId,
            request = request,
            transport = replanTransport(active, userIntent, actionTransport),
            onSuccessCommitted = { decision ->
                // The server has committed this plan. Record it before any
                // validation branch or post-response cancellation: several
                // branches return early (loop detected, invalid candidate,
                // discard) and every one of them would otherwise leave the
                // cursor addressing a plan the server has already retired.
                decision.playbackPlan?.let { committedPlan ->
                    val nextAttemptId = UUID.randomUUID().toString()
                    committedPlanAttemptId = nextAttemptId
                    advanceServerPlanCursorLocked(
                        expectedSessionId = active.sessionId,
                        committedPlan = committedPlan,
                        nextAttemptId = nextAttemptId,
                        attemptedPlans = attemptedPlans,
                        candidateAttemptCount = candidateAttemptCount,
                        replanRequestId = request.replanRequestId,
                    )
                } ?: activeVideoAttempt.updateAndGet { live ->
                    if (live?.sessionId == active.sessionId) {
                        live.copy(lastAcknowledgedReplanRequestId = request.replanRequestId)
                    } else {
                        live
                    }
                }
            },
        )
        return when (result) {
            is ApiResult.Success -> when (val validated = result.data.validateForMedia3()) {
                is PlaybackV3Validation.Playable -> {
                    val nextKey = validated.plan.planAttemptKey
                    if (validated.plan.transportAttempt in attemptedPlans) {
                        stopCandidateSessionIfUnowned(active.sessionId, validated.sessionId)
                        if (preserveImmediateOutcomes) {
                            activeVideoAttempt.set(null)
                            return ApiResult.Success(
                                PreparedVideoReplan.ImmediateOutcome(
                                    VideoSessionStartV3.Terminal(
                                        "replan_loop_detected",
                                        "The server returned a playback plan that already failed on this output route.",
                                        // The failed plans belong to this attempt: a new one starts without them.
                                        retryable = true,
                                        messageRes = R.string.player_error_planAlreadyFailed,
                                    ),
                                ),
                            )
                        }
                        return ApiResult.Error(
                            code = 409,
                            error = "replan_loop_detected",
                            message = "The server returned a playback plan that already failed on this output route.",
                        )
                    }
                    val subtitleMismatch = subtitleCandidateMismatch(
                        requested = request.selectedTracks.subtitle,
                        candidate = validated.plan,
                        currentEffectiveFileId = active.plan.effectiveMediaFileId ?: active.fileId,
                        subtitlePicked = classification == "subtitle_track_changed",
                    )
                    if (subtitleMismatch != null) {
                        stopCandidateSessionIfUnowned(active.sessionId, validated.sessionId)
                        return ApiResult.Error(
                            code = 502,
                            error = "invalid_subtitle_replan_candidate",
                            message = subtitleMismatch,
                        )
                    }
                    val nextAttemptId = checkNotNull(committedPlanAttemptId)
                    val subtitlePickOnly = classification == "subtitle_track_changed" && bufferingQuality == null
                    val nonMaterialRouteSubtitleOnly = classification == "output_route_changed" &&
                        !materiallyChangedOutputRoute &&
                        bufferingQuality == null &&
                        effectiveQuality == active.qualityPreference &&
                        effectiveBandwidthCapKbps == active.bandwidthCapKbps &&
                        audioUnchangedForRouteNoOp
                    val mountedCurrentPlan = active.plan
                        .copy(
                            expiresAt = active.mountedExpiresAt,
                            stream = active.plan.stream.copy(url = active.mountedStreamUrl),
                        )
                        .withPlayerSwitchedAudio(request.selectedTracks.audio, validated.plan)
                    val inPlaceMismatch = validated.plan.inPlaceMismatch(
                        current = mountedCurrentPlan,
                        sessionId = validated.sessionId,
                        currentSessionId = active.sessionId,
                        nowEpochMillis = nowEpochMillis(),
                    )
                    // Why a subtitle pick's answer is adopted with a remount.
                    if (subtitlePickOnly && inPlaceMismatch != null) {
                        Log.i(TAG, "subtitle_replan_not_in_place reason=$inPlaceMismatch delivery=${validated.plan.delivery}")
                    }
                    // Only a subtitle pick (or one merged with a non-material
                    // route callback whose planning route did not change): a
                    // quality or material output change the server happens to
                    // answer on the same transport still goes through the
                    // adoption its own bookkeeping expects. Compared against
                    // the plan the player renders: that is the media a
                    // same-transport answer must match, including audio the
                    // player switched on its own.
                    val inPlace = (subtitlePickOnly || nonMaterialRouteSubtitleOnly) && inPlaceMismatch == null
                    val next = active.copy(
                        sessionId = validated.sessionId,
                        plan = validated.plan,
                        mountedStreamUrl = if (inPlace) active.mountedStreamUrl else validated.plan.stream.url,
                        mountedExpiresAt = if (inPlace) active.mountedExpiresAt else validated.plan.expiresAt,
                        // A committed replan makes the rendered plan the server
                        // plan, so no cursor is needed — `cursor ?: plan.planId`
                        // then addresses correctly. Clearing it also matters:
                        // this copy is taken from the PRE-request snapshot, so
                        // carrying `active`'s cursor forward would reinstate a
                        // retired planId, and hoisting the CAS-written one is
                        // wrong too because its planAttemptId belongs to the
                        // previous attempt, not to nextAttemptId below.
                        serverPlanCursor = null,
                        serverFeatures = result.data.serverFeatures.toSet(),
                        planAttemptId = nextAttemptId,
                        planAttemptKey = nextKey,
                        localMutations = emptyList(),
                        attemptedPlans = attemptedPlans + validated.plan.transportAttempt,
                        attemptCount = candidateAttemptCount,
                        qualityPreference = request.qualityPreference,
                        bandwidthCapKbps = request.bandwidthCapKbps,
                        capabilities = currentCapabilities,
                        context = currentContext,
                        startedAtElapsedRealtimeMs = SystemClock.elapsedRealtime(),
                        firstFrameReported = false,
                        lastAcknowledgedReplanRequestId = request.replanRequestId,
                    )
                    val ready = VideoSessionStartV3.Ready(
                        session = validated.plan.toSessionResponse(
                            validated.sessionId,
                            active.profileId,
                            active.fileId,
                        ),
                        plan = validated.plan,
                        playbackAttemptId = active.playbackAttemptId,
                        planAttemptId = nextAttemptId,
                        planAttemptKey = nextKey,
                        capabilities = currentCapabilities,
                        clientPlaybackContext = currentContext,
                        inPlace = inPlace,
                    )
                    val staged = StagedVideoReplan(
                        basePlaybackAttemptId = active.playbackAttemptId,
                        baseSessionId = active.sessionId,
                        basePlanAttemptId = active.planAttemptId,
                        candidate = ready,
                        candidateSessionId = validated.sessionId,
                        outputContextId = next.context.output.outputContextId,
                    )
                    val preparedCandidate = PreparedStagedVideoReplan(
                        nextAttempt = next,
                        fallbackReason = classification,
                        bandwidthEstimateKbps = request.estimateSentFor(validated.plan),
                        replanRequestId = request.replanRequestId,
                        regularRetry = regularRetry,
                    )
                    if (registerStaged) {
                        // Remembered for its summary only once committed: a
                        // discarded candidate never plays.
                        stagedVideoReplans[staged] = preparedCandidate
                    }
                    ApiResult.Success(PreparedVideoReplan.ReadyToCommit(staged, preparedCandidate))
                }
                is PlaybackV3Validation.Terminal -> {
                    if (preserveImmediateOutcomes) {
                        reportActiveVideoEvent(
                            event = "terminal",
                            diagnostics = mapOf("reason" to validated.reason),
                        )
                        activeVideoAttempt.set(null)
                        stopImmediateFailureSessions(
                            activeSessionId = active.sessionId,
                            candidateSessionIds = listOf(result.data.sessionId),
                            stopActiveSession = true,
                        )
                        ApiResult.Success(
                            PreparedVideoReplan.ImmediateOutcome(
                                VideoSessionStartV3.Terminal(
                                    validated.reason,
                                    validated.message,
                                    validated.retryable,
                                ),
                            ),
                        )
                    } else {
                        stopCandidateSessionsIfUnowned(
                            active.sessionId,
                            result.data.sessionId,
                            result.data.playbackPlan?.sessionId,
                        )
                        ApiResult.Error(
                            code = 409,
                            error = validated.reason,
                            message = validated.message,
                        )
                    }
                }
                is PlaybackV3Validation.Incompatible -> {
                    if (preserveImmediateOutcomes) {
                        activeVideoAttempt.set(null)
                        stopCandidateSessionIfUnowned(
                            activeSessionId = null,
                            candidateSessionId = validated.allocatedSessionId,
                        )
                        ApiResult.Success(
                            PreparedVideoReplan.ImmediateOutcome(
                                VideoSessionStartV3.ServerUpgradeRequired,
                            ),
                        )
                    } else {
                        stopCandidateSessionIfUnowned(active.sessionId, validated.allocatedSessionId)
                        ApiResult.Error(
                            code = 502,
                            error = "playback_server_upgrade_required",
                            message = "The server returned an incompatible playback replan.",
                        )
                    }
                }
                is PlaybackV3Validation.ReplanRequired -> {
                    if (preserveImmediateOutcomes) {
                        activeVideoAttempt.set(null)
                        stopImmediateFailureSessions(
                            activeSessionId = active.sessionId,
                            candidateSessionIds = listOf(validated.sessionId),
                            stopActiveSession = true,
                        )
                        ApiResult.Success(
                            PreparedVideoReplan.ImmediateOutcome(
                                VideoSessionStartV3.Terminal(
                                    UNEXECUTABLE_ROUTE_REASON,
                                    UNEXECUTABLE_ROUTE_MESSAGE,
                                    retryable = true,
                                    messageRes = R.string.player_error_unexecutableRoute,
                                ),
                            ),
                        )
                    } else {
                        stopCandidateSessionIfUnowned(active.sessionId, validated.sessionId)
                        ApiResult.Error(
                            code = 502,
                            error = UNEXECUTABLE_ROUTE_REASON,
                            message = UNEXECUTABLE_ROUTE_MESSAGE,
                        )
                    }
                }
            }
            is ApiResult.Error -> result
            is ApiResult.NetworkError -> result
        }
    }

    suspend fun commitStagedVideoReplan(
        staged: StagedVideoReplan,
        deferPublication: Boolean = false,
    ): ApiResult<VideoSessionStartV3.Ready> {
        val claim = releaseClaims.incrementAndGet()
        return try {
            commitStagedVideoReplanLocked(staged, deferPublication, claim)
        } finally {
            // Same contract as withSettledVideoAttempt: stops queued while the
            // lock was held are issued once it is released, and this awaits only
            // the ones this call queued.
            drainPendingOwnershipReleases(claim)
        }
    }

    private suspend fun commitStagedVideoReplanLocked(
        staged: StagedVideoReplan,
        deferPublication: Boolean,
        claim: Long,
    ): ApiResult<VideoSessionStartV3.Ready> = videoAttemptMutex.withLock {
        currentReleaseClaim = claim
        val prepared = stagedVideoReplans.remove(staged)
            ?: return@withLock stagedVideoReplanUnavailable()
        val committed = commitPreparedVideoReplanLocked(
            staged = staged,
            prepared = prepared,
            deferPublication = deferPublication,
        )
        val retry = prepared.regularRetry
        if (retry == null || !committed.isDirectPlanNotOpened()) return@withLock committed
        // The start's rule: once more over regular on an `automatic` device, and only then fail.
        when (val again = retry()) {
            is ApiResult.Success -> when (val value = again.data) {
                is PreparedVideoReplan.ReadyToCommit -> commitPreparedVideoReplanLocked(value.staged, value.prepared, deferPublication)
                is PreparedVideoReplan.ImmediateOutcome -> ApiResult.Error(
                    code = 500,
                    error = "invalid_staged_replan_state",
                    message = "A staged replan unexpectedly produced an immediate playback outcome.",
                )
            }
            is ApiResult.Error -> again
            is ApiResult.NetworkError -> again
        }
    }

    /**
     * Commits a prepared replan candidate. Caller must already hold
     * [videoAttemptMutex] with [currentReleaseClaim] set.
     */
    private suspend fun commitPreparedVideoReplanLocked(
        staged: StagedVideoReplan,
        prepared: PreparedStagedVideoReplan,
        deferPublication: Boolean,
    ): ApiResult<VideoSessionStartV3.Ready> {
        val active = activeVideoAttempt.get()?.let(::syncAcknowledgedReplanCursorLocked)
        val sameSessionSuperseded = active != null && staged.candidateSessionId == active.sessionId && (
            playbackRepository.hasPendingReplan(active.sessionId) ||
                if (prepared.noOpRouteAdoption) {
                    active.serverPlanCursor != null
                } else {
                    playbackRepository.latestAcknowledgedReplan(active.sessionId)
                        ?.let { it.replanRequestId != prepared.replanRequestId } == true ||
                        active.serverPlanCursor?.planAttemptId != staged.candidate.planAttemptId
                }
            )
        if (active == null ||
            active.playbackAttemptId != staged.basePlaybackAttemptId ||
            active.sessionId != staged.baseSessionId ||
            active.planAttemptId != staged.basePlanAttemptId ||
            sameSessionSuperseded
        ) {
            stopCandidateSessionIfUnowned(active?.sessionId, staged.candidateSessionId)
            return stagedVideoReplanUnavailable()
        }

        // Contract v1 step 7: opened here, where the player adopts it. A Direct
        // plan the bundle cannot open fails this replan as a lost network would.
        val serverPlan = prepared.nextAttempt.plan
        val opening = openAdoptedPlan(staged.candidateSessionId, serverPlan)
        val mountedPlan = serverPlan.mountedAfter(opening) ?: run {
            stopCandidateSessionIfUnowned(active.sessionId, staged.candidateSessionId)
            return unopenedAnswer(serverPlan, opening)
        }
        // A gateway plan is never adopted in place: the open gave it new URLs,
        // and the bundle closed the route the player is reading.
        val inPlace = staged.candidate.inPlace && mountedPlan === serverPlan
        val adoptedAttempt = (
            if (mountedPlan === serverPlan) prepared.nextAttempt else prepared.nextAttempt.copy(
                plan = mountedPlan,
                mountedStreamUrl = mountedPlan.stream.url,
            )
            ).let { if (active.http11Only || opening.requiresHttp11) it.copy(http11Only = true) else it }
        val candidate = if (mountedPlan === serverPlan) staged.candidate else staged.candidate.copy(
            plan = mountedPlan,
            session = mountedPlan.toSessionResponse(staged.candidateSessionId, adoptedAttempt.profileId, adoptedAttempt.fileId),
            inPlace = false,
        )
        if (!inPlace) {
            passthroughSuppression.beginAttempt(prepared.nextAttempt.planAttemptKey)
        }
        // A plan applied in place keeps the playing transport: its first
        // frame has been shown and reported, its audio sink and the local
        // fixes made to it carry on, so none of that starts over. Update via
        // updateAndGet so concurrent playback-thread updates to
        // firstFrameReported / localMutations are preserved rather than lost.
        var committed: ActiveVideoAttempt? = null
        var predecessorAtCommit: ActiveVideoAttempt? = null
        val install = {
            activeVideoAttempt.updateAndGet { current ->
                if (current == null ||
                    current.playbackAttemptId != staged.basePlaybackAttemptId ||
                    current.sessionId != staged.baseSessionId ||
                    current.planAttemptId != staged.basePlanAttemptId
                ) {
                    committed = null
                    current
                } else {
                    predecessorAtCommit = current
                    val candidateNext = if (inPlace) {
                        adoptedAttempt.copy(
                            firstFrameReported = current.firstFrameReported,
                            startedAtElapsedRealtimeMs = current.startedAtElapsedRealtimeMs,
                            localMutations = current.localMutations,
                        )
                    } else {
                        adoptedAttempt
                    }
                    committed = candidateNext
                    candidateNext
                }
            }
        }
        // Deferred: the screen keeps the plan it showed before the commit until the publication is confirmed.
        val heldBefore = deferredScreen
        if (deferPublication) deferScreen(active.playbackAttemptId, active, install) else install()
        val next = committed ?: run {
            // Not committed: nothing changed on screen.
            deferredScreen = heldBefore
            stopCandidateSessionIfUnowned(activeVideoAttempt.get()?.sessionId, staged.candidateSessionId)
            return stagedVideoReplanUnavailable()
        }
        val predecessor = checkNotNull(predecessorAtCommit)
        val routeEvent = PlaybackRouteEventV3(
            playbackAttemptId = next.playbackAttemptId,
            sessionId = next.sessionId,
            planId = next.plan.planId,
            planAttemptId = next.planAttemptId,
            planAttemptKey = next.planAttemptKey,
            event = "plan_selected",
            fallbackReason = prepared.fallbackReason,
            appliedQuirkIds = next.plan.appliedQuirks.map { it.id },
            quirkRegistryRevision = next.plan.appliedQuirks.firstOrNull()?.registryRevision,
            outputContextId = next.context.output.outputContextId,
        )

        // This is the commit point. Everything after it is best-effort,
        // non-blocking bookkeeping: callers must always receive the committed
        // candidate once manager ownership has moved to [next]. A commit that
        // reaches here has queued no release, so the caller's drain finds
        // nothing of its own and returns without waiting.
        if (!prepared.noOpRouteAdoption) {
            rememberPlan(next, prepared.bandwidthEstimateKbps)
        }
        if (deferPublication) {
            pendingVideoPublication = PendingVideoPublication(
                replacement = next,
                predecessor = predecessor,
                inPlace = inPlace,
            )
        }
        if (!prepared.noOpRouteAdoption) {
            runCatching { emitRouteEvent(routeEvent) }
        }
        if (!deferPublication) {
            scheduleCommittedSessionCleanup(
                oldSessionId = predecessor.sessionId,
                activeSessionId = next.sessionId,
            )
        }
        return ApiResult.Success(candidate)
    }

    suspend fun confirmVideoSessionPublication(sessionId: String): Boolean {
        val confirmation = videoAttemptMutex.withLock {
            val pending = pendingVideoPublication
                ?.takeIf { it.replacement.sessionId == sessionId }
                ?: return@withLock null
            if (activeVideoAttempt.get()?.sessionId != sessionId) return@withLock null
            pendingVideoPublication = null
            // The replacement, already the active attempt, is on screen from now on.
            deferredScreen = null
            val predecessorSessionId = pending.predecessor?.sessionId
                ?.takeIf { it != sessionId }
            predecessorSessionId?.let {
                sessionsRequiringReplanReconciliation -= it
                rememberOrphanedSessionLocked(it)
            }
            pending.settled.complete(Unit)
            true to predecessorSessionId
        } ?: return false

        // The replacement is on screen from now on: judged now, and again where the player mounts it.
        checkLocalRoute()
        val predecessorSessionId = confirmation.second
        if (predecessorSessionId != null) {
            scheduleRegisteredCommittedSessionCleanup(
                oldSessionId = predecessorSessionId,
                activeSessionId = sessionId,
            )
        }
        return true
    }

    /**
     * Drops manager ownership of [sessionId] and stops it.
     *
     * For a non-deferred commit there is no publication to roll back: ownership
     * has already moved to the new attempt and the predecessor's session is
     * being cleaned up, so a caller that must abandon the result cannot revert
     * to anything. Stopping the session while leaving it installed as the active
     * attempt left every later replan and progress report aimed at a session the
     * server had already torn down.
     */
    suspend fun abandonActiveVideoSession(sessionId: String): Boolean {
        beginDefinitiveStopFence(sessionId)
        val disowned = try {
            videoAttemptMutex.withLock {
                var cleared = false
                activeVideoAttempt.updateAndGet { active ->
                    if (active?.sessionId == sessionId) {
                        cleared = true
                        null
                    } else {
                        cleared = false
                        active
                    }
                }
                cleared
            }
        } finally {
            endDefinitiveStopFence(sessionId)
        }
        stopSession(sessionId)
        return disowned
    }

    /**
     * Fire-and-forget [abandonActiveVideoSession] on the manager's own scope.
     *
     * Callers reach this exactly when their own scope is being torn down, which
     * rules out doing the work inline. `viewModelScope.launch(NonCancellable)`
     * looks like the answer and does run, but it severs the parent link to
     * produce an untracked coroutine nothing can await or observe failures from
     * — the pattern the coroutines documentation warns against. The manager's
     * cleanup scope already outlives any screen and is what the committed-session
     * cleanup path uses, so ownership of a release belongs there rather than in
     * a ViewModel that is on its way out.
     */
    fun abandonActiveVideoSessionAsync(sessionId: String) {
        sessionCleanupScope.launch {
            runCatching { abandonActiveVideoSessionIfCurrent(sessionId) }
        }
    }

    /**
     * [abandonActiveVideoSession], but only while this session is still the one
     * the manager holds.
     *
     * The unconditional variant stops the session even when it failed to disown
     * it, and [stopSession]'s predecessor branch then clears a *newer* pending
     * publication and stops its replacement. Running abandonment on a dispatched
     * scope widens that window enough to matter: a stale result scheduled for
     * release can land after a newer deferred publication has installed itself
     * with this id as its predecessor, and tear the new one down.
     *
     * When ownership has already moved on, the id is recorded as an orphan
     * instead. The drain stops it with a plain repository call that cannot
     * disturb whoever owns playback now.
     */
    suspend fun abandonActiveVideoSessionIfCurrent(sessionId: String): Boolean {
        beginDefinitiveStopFence(sessionId)
        val disowned = try {
            videoAttemptMutex.withLock {
                var cleared = false
                activeVideoAttempt.updateAndGet { active ->
                    if (active?.sessionId == sessionId) {
                        cleared = true
                        null
                    } else {
                        cleared = false
                        active
                    }
                }
                if (!cleared) rememberOrphanedSessionLocked(sessionId)
                cleared
            }
        } finally {
            endDefinitiveStopFence(sessionId)
        }
        if (!disowned) return false
        stopSession(sessionId)
        return true
    }

    /**
     * Drops an unpublished candidate only while the manager still owns that
     * exact server plan. This is stricter than session-id ownership because an
     * in-place replan legitimately reuses the same session id; a late UI
     * transaction must never tear down the newer plan that superseded it.
     */
    suspend fun abandonActiveVideoPlanIfCurrent(sessionId: String, planId: String): Boolean {
        beginDefinitiveStopFence(sessionId, planId)
        val disowned = try {
            videoAttemptMutex.withLock {
                var cleared = false
                activeVideoAttempt.updateAndGet { active ->
                    if (active?.sessionId == sessionId && active.plan.planId == planId) {
                        cleared = true
                        null
                    } else {
                        cleared = false
                        active
                    }
                }
                cleared
            }
        } finally {
            endDefinitiveStopFence(sessionId, planId)
        }
        if (!disowned) return false
        stopSession(sessionId)
        return true
    }

    /**
     * Whether [sessionId] is still the active attempt, or either side of an
     * unsettled publication. False once a stop or a settlement let it go.
     */
    suspend fun holdsVideoSession(sessionId: String): Boolean = videoAttemptMutex.withLock {
        val pending = pendingVideoPublication
        activeVideoAttempt.get()?.sessionId == sessionId ||
            pending?.replacement?.sessionId == sessionId ||
            pending?.predecessor?.sessionId == sessionId
    }

    enum class VideoRollbackResult { NOT_PENDING, ROLLED_BACK, COMMIT_RETAINED }

    /** Whether the pending publication was settled, for callers that only need ownership. */
    suspend fun rollbackUnpublishedVideoSession(sessionId: String): Boolean =
        rollbackUnpublishedVideoSessionResult(sessionId) != VideoRollbackResult.NOT_PENDING

    /** Returns the settlement directly so it cannot race the player's consumption of [routeChanges]. */
    suspend fun rollbackUnpublishedVideoSessionResult(sessionId: String): VideoRollbackResult {
        val (rollback, result) = videoAttemptMutex.withLock {
            val replacement = pendingVideoPublication?.replacement ?: return VideoRollbackResult.NOT_PENDING
            val pending = rollbackPendingPublicationLocked(sessionId) ?: return VideoRollbackResult.NOT_PENDING
            val restored = activeVideoAttempt.get() ?: return@withLock pending to VideoRollbackResult.ROLLED_BACK
            val change = withContext(NonCancellable) { returnToPlanLocked(restored) }
            // A failed open can close the very route we would fall back to. Only
            // retain the commit when its exact mounted URLs are still served.
            if (change == VideoRouteReturn.Unavailable && replacement.sessionId == restored.sessionId &&
                sessionRoutes[sessionId]?.serves(replacement.plan) == true
            ) {
                activeVideoAttempt.set(replacement)
                passthroughSuppression.beginAttempt(replacement.planAttemptKey)
                publishRouteChange(
                    sessionId,
                    VideoRouteReturn.Reopened(
                        replacement.plan.toSessionResponse(sessionId, replacement.profileId, replacement.fileId),
                        replacement.plan,
                        commitStood = true,
                    ),
                )
                pending to VideoRollbackResult.COMMIT_RETAINED
            } else {
                // Includes a predecessor on another session whose route has also gone away.
                if (change != null) publishRouteChange(restored.sessionId, change)
                pending to VideoRollbackResult.ROLLED_BACK
            }
        }
        // Judge the plan that remains, including any newly opened URLs.
        checkLocalRoute()
        return try {
            try {
                if (rollback.replacementSessionId == rollback.predecessorSessionId) {
                    // In-place replan: the server reused the session id, so the
                    // "replacement" we would stop is the session still playing.
                    // Only candidates need cleanup.
                    stopSessionAfterOwnershipCleared(
                        sessionId = null,
                        candidateSessionIds = rollback.candidateSessionIds,
                    )
                } else {
                    stopSessionAfterOwnershipCleared(
                        sessionId = rollback.replacementSessionId,
                        candidateSessionIds = rollback.candidateSessionIds,
                    )
                }
            } catch (_: Throwable) {
                // Ownership already converged under
                // videoAttemptMutex. The replacement is orphan-tracked before
                // its best-effort stop, so cleanup failure or caller
                // cancellation must not veto the lifecycle half of rollback.
                // A cancelled caller remains cancelled and will observe that
                // at its next cancellation check after joint convergence.
            }
            result
        } finally {
            rollback.settled.complete(Unit)
        }
    }


    /**
     * Reverts what is rendering while KEEPING the server-side plan cursor.
     *
     * A replan the server has acknowledged cannot be un-acknowledged — for an
     * in-place replan there is not even a second session to discard. Restoring
     * the predecessor wholesale also restores its plan identity, which the
     * server has already retired, so every subsequent replan is rejected 409
     * "The failed plan is no longer current" until playback restarts.
     */
    private fun revertRenderedPlanKeepingCursor(predecessor: ActiveVideoAttempt?) {
        if (predecessor == null) {
            activeVideoAttempt.set(null)
            return
        }
        // Only carry forward server state from `live` when it belongs to the
        // SAME session — otherwise a failed start of a different item would
        // graft its cursor onto the item still playing, permanently retiring a
        // plan the server never issued for it. For the same session, `live` is
        // at or ahead of `predecessor`, so derive both `serverPlanCursor` and
        // `lastAcknowledgedReplanRequestId` from the same latest server plan
        // rather than pairing `predecessor`'s older cursor with `live`'s newer
        // acknowledgment id.
        val sameSessionLive = activeVideoAttempt.get()
            ?.takeIf { it.sessionId == predecessor.sessionId }
        val resolvedCursor = when {
            sameSessionLive == null -> predecessor.serverPlanCursor
            sameSessionLive.serverPlanCursor != null -> sameSessionLive.serverPlanCursor
            sameSessionLive.plan.planId != predecessor.plan.planId ||
                sameSessionLive.planAttemptId != predecessor.planAttemptId -> ServerPlanCursor(
                planId = sameSessionLive.plan.planId,
                planAttemptId = sameSessionLive.planAttemptId,
                planAttemptKey = sameSessionLive.planAttemptKey,
                attemptedPlans = sameSessionLive.attemptedPlans,
                attemptCount = sameSessionLive.attemptCount,
            )
            sameSessionLive.lastAcknowledgedReplanRequestId != null &&
                sameSessionLive.lastAcknowledgedReplanRequestId != predecessor.lastAcknowledgedReplanRequestId -> null
            else -> predecessor.serverPlanCursor
        }
        activeVideoAttempt.set(
            predecessor.copy(
                serverPlanCursor = resolvedCursor,
                http11Only = predecessor.http11Only || (sameSessionLive?.http11Only == true &&
                    sameSessionLive.playbackAttemptId == predecessor.playbackAttemptId),
                lastAcknowledgedReplanRequestId =
                    sameSessionLive?.lastAcknowledgedReplanRequestId
                        ?: predecessor.lastAcknowledgedReplanRequestId,
            ),
        )
    }

    private fun rollbackPendingPublicationLocked(
        sessionId: String,
    ): PendingPublicationRollback? {
        val pending = pendingVideoPublication
            ?.takeIf { it.replacement.sessionId == sessionId }
            ?: return null
        if (activeVideoAttempt.get()?.sessionId != sessionId) return null

        // The predecessor back first, then the publication and the hold: a check between them sees it.
        endDeferredScreen {
            revertRenderedPlanKeepingCursor(pending.predecessor)
            pendingVideoPublication = null
        }
        pending.predecessor?.takeUnless { pending.inPlace }?.let {
            passthroughSuppression.beginAttempt(it.planAttemptKey)
        }
        val protectedSessionIds = setOfNotNull(
            sessionId,
            pending.predecessor?.sessionId,
        )
        val candidates = drainStagedCandidateSessionsForBaseLocked(
            baseSessionId = sessionId,
            protectedSessionIds = protectedSessionIds,
        )
        return PendingPublicationRollback(
            replacementSessionId = sessionId,
            predecessorSessionId = pending.predecessor?.sessionId,
            candidateSessionIds = candidates,
            settled = pending.settled,
        )
    }

    private fun scheduleCommittedSessionCleanup(
        oldSessionId: String,
        activeSessionId: String,
    ) {
        if (oldSessionId == activeSessionId) return
        rememberOrphanedSessionLocked(oldSessionId)
        scheduleRegisteredCommittedSessionCleanup(
            oldSessionId = oldSessionId,
            activeSessionId = activeSessionId,
        )
    }

    private fun scheduleRegisteredCommittedSessionCleanup(
        oldSessionId: String,
        activeSessionId: String,
    ) {
        if (oldSessionId == activeSessionId) return
        runCatching {
            sessionCleanupScope.launch(start = CoroutineStart.UNDISPATCHED) {
                var stopped = false
                for (attempt in 0 until COMMITTED_SESSION_CLEANUP_ATTEMPTS) {
                    val result = try {
                        stopPlaybackClosingRoute(oldSessionId)
                    } catch (_: CancellationException) {
                        return@launch
                    } catch (_: Throwable) {
                        null
                    }
                    if (result.isStopDischarged()) {
                        stopped = true
                        break
                    }
                }
                if (stopped) {
                    videoAttemptMutex.withLock {
                        orphanedSessionIds -= oldSessionId
                    }
                }
            }
        }
    }

    private suspend fun drainOrphanedSessions(protectedSessionIds: Set<String>) {
        // Claim the ids under the lock, marking them in flight in the same
        // critical section. Filtering alone only holds for the instant of the
        // snapshot — the stops below run unlocked, and without a marker another
        // drain could select the same session and stop it concurrently.
        val orphanIds = videoAttemptMutex.withLock {
            val live = setOfNotNull(activeVideoAttempt.get()?.sessionId)
            orphanedSessionIds.filterNot {
                it in protectedSessionIds ||
                    it in live ||
                    // A queued release already owns this one, and its own drain
                    // will remove it on discharge.
                    it in releasesInFlight ||
                    pendingOwnershipReleases.any { pending -> pending.second == it }
            }.onEach { markReleaseInFlightLocked(it) }
        }
        orphanIds.forEach { sessionId ->
            try {
                val result = try {
                    stopPlaybackClosingRoute(sessionId)
                } catch (_: CancellationException) {
                    return@forEach
                } catch (_: Throwable) {
                    null
                }
                if (result.isStopDischarged()) {
                    videoAttemptMutex.withLock {
                        orphanedSessionIds -= sessionId
                    }
                }
            } finally {
                // Including the cancellation return above: a marker left behind
                // would hide this session from every future drain.
                withContext(NonCancellable) {
                    videoAttemptMutex.withLock {
                        clearReleaseInFlightLocked(sessionId)
                        // Re-trim here too. Trimming skips in-flight ids, so
                        // whichever release path clears the last marker has to
                        // re-apply the cap — otherwise a burst drained from here
                        // leaves the ledger over its bound until some unrelated
                        // future orphan happens to trigger a trim.
                        trimOrphanedSessionsLocked()
                    }
                }
            }
        }
    }

    private suspend fun stopSessionsRetainingFailures(sessionIds: Collection<String>) {
        val uniqueSessionIds = sessionIds.distinct()
        if (uniqueSessionIds.isEmpty()) return
        videoAttemptMutex.withLock {
            uniqueSessionIds.forEach { rememberOrphanedSessionLocked(it) }
        }
        uniqueSessionIds.forEach { sessionId ->
            val result = try {
                stopPlaybackClosingRoute(sessionId)
            } catch (_: Throwable) {
                null
            }
            if (result.isStopDischarged()) {
                videoAttemptMutex.withLock {
                    orphanedSessionIds -= sessionId
                }
            }
        }
    }

    suspend fun discardStagedVideoReplan(staged: StagedVideoReplan) {
        val candidateSessionId = videoAttemptMutex.withLock {
            if (stagedVideoReplans.remove(staged) == null) return
            staged.candidateSessionId?.takeIf { candidateSessionId ->
                // The server may replan in place and hand back the SAME session
                // id it was given. Such a candidate is not a disposable session:
                // stopping it kills the playback the user is still watching.
                candidateSessionId != staged.baseSessionId &&
                    candidateSessionId != activeVideoAttempt.get()?.sessionId &&
                    stagedVideoReplans.keys.none {
                        it.candidateSessionId == candidateSessionId
                    }
            }?.also { rememberOrphanedSessionLocked(it) }
        }
        if (candidateSessionId == null) return

        withContext(NonCancellable) {
            val result = try {
                stopPlaybackClosingRoute(candidateSessionId)
            } catch (_: Throwable) {
                null
            }
            if (result.isStopDischarged()) {
                videoAttemptMutex.withLock {
                    orphanedSessionIds -= candidateSessionId
                }
            }
        }
    }

    private fun stagedVideoReplanUnavailable(): ApiResult.Error = ApiResult.Error(
        code = 409,
        error = "staged_video_replan_unavailable",
        message = "The staged playback replan was already consumed or no longer matches the active content.",
    )

    /**
     * Stops a session this caller is discarding, keeping a record of it until
     * the server confirms it is gone. Caller must hold [videoAttemptMutex].
     *
     * Some callers reach here having already cleared `activeVideoAttempt` or
     * removed the staged handle, and for those the id exists nowhere else in the
     * process from that moment until the server replies. A bare suspending stop
     * there is cancellable — and these run from ViewModel recovery jobs that
     * exit, content replacement and teardown all cancel — so the id would simply
     * be lost and the transcode would hold its stream slot until the server's
     * own expiry. Registering first makes the worst case a retry on the next
     * content reset rather than an orphan nobody remembers. Callers that have
     * not given up ownership (a rejected validation candidate, say) are
     * registered on the same path because it costs nothing.
     */
    private fun stopRetainingFailureLocked(sessionId: String) {
        // The stop is queued rather than issued. Requests time out at 60s, and
        // awaiting one while holding videoAttemptMutex would serialise every
        // start, replan, content reset and staged commit behind a dying
        // session's teardown. [drainPendingOwnershipReleases] runs it once the
        // lock is released, still awaited by the caller that queued it.
        //
        // Tagged with the claim of the lock holder that queued it. Without that
        // tag one shared queue lets any concurrent drain take another caller's
        // work: the queuing caller then returns before its own stop ran, while
        // an unrelated caller — which queued nothing — blocks for a full network
        // timeout on someone else's teardown.
        //
        // Queued BEFORE registering, because rememberOrphanedSessionLocked
        // trims and trimming protects only ids already queued or in flight —
        // so with a full ledger of protected entries this session could be the
        // one evictable entry and get dropped before its stop had even started.
        pendingOwnershipReleases += currentReleaseClaim to sessionId
        // Registration is what makes the id survivable: if the queued stop
        // fails, this is the record the next content reset retries from.
        rememberOrphanedSessionLocked(sessionId)
    }

    /**
     * Issues the stops [stopRetainingFailureLocked] queued under [claim]. Must
     * be called with [videoAttemptMutex] NOT held.
     *
     * NonCancellable throughout: these sessions are already registered as
     * orphans and unreferenced anywhere else, and the callers reaching here are
     * frequently being cancelled. Anything that fails stays registered for the
     * next content reset to drain — unless the ledger is at its cap and the
     * entry has already been evicted, in which case that session falls back to
     * the server's own expiry.
     */
    private suspend fun drainPendingOwnershipReleases(claim: Long) {
        withContext(NonCancellable) {
            while (true) {
                val sessionId = videoAttemptMutex.withLock {
                    val index = pendingOwnershipReleases.indexOfFirst { it.first == claim }
                    if (index < 0) {
                        null
                    } else {
                        pendingOwnershipReleases.removeAt(index).second.also {
                            // Visible to drainOrphanedSessions for as long as the
                            // stop is in flight, so a concurrent content reset
                            // does not issue a second stop for the same session.
                            markReleaseInFlightLocked(it)
                        }
                    }
                } ?: return@withContext
                val result = try {
                    stopPlaybackClosingRoute(sessionId)
                } catch (_: Throwable) {
                    null
                }
                videoAttemptMutex.withLock {
                    clearReleaseInFlightLocked(sessionId)
                    if (result.isStopDischarged()) {
                        orphanedSessionIds -= sessionId
                    }
                    // The cap can only skip entries that were mid-release, so
                    // re-apply it once one finishes; otherwise a burst of
                    // concurrent releases leaves the ledger permanently over
                    // its bound with nothing to bring it back down.
                    trimOrphanedSessionsLocked()
                }
            }
        }
    }

    /**
     * Records a session whose stop has not been confirmed, oldest evicted first.
     *
     * The ledger has to be bounded. Only a discharged stop removes an entry, so
     * a server that keeps failing this call — while playback keeps producing new
     * sessions — would otherwise grow it without limit and make every later
     * content reset retry an ever-larger collection. Dropping the oldest entry
     * costs that session its explicit stop and falls back to the server's own
     * expiry, which is exactly what happens today when a stop never succeeds.
     */
    private fun markReleaseInFlightLocked(sessionId: String) {
        releasesInFlight[sessionId] = (releasesInFlight[sessionId] ?: 0) + 1
    }

    private fun clearReleaseInFlightLocked(sessionId: String) {
        val remaining = (releasesInFlight[sessionId] ?: 0) - 1
        if (remaining > 0) releasesInFlight[sessionId] = remaining else releasesInFlight -= sessionId
    }

    private fun rememberOrphanedSessionLocked(sessionId: String) {
        orphanedSessionIds += sessionId
        trimOrphanedSessionsLocked()
    }

    private fun trimOrphanedSessionsLocked() {
        while (orphanedSessionIds.size > MAX_RETAINED_ORPHANED_SESSIONS) {
            // Never evict an id whose release this manager is tracking — the
            // queued and in-flight sets. Committed-session cleanup and the
            // direct retaining-stop helpers issue unmarked stops, so this is not
            // protection against every release in flight, only the ones the
            // queue knows about.
            // When everything over the cap is mid-release there is nothing
            // safe to drop, so the set stays over its bound until one of those
            // releases completes and re-runs this.
            val oldest = orphanedSessionIds.firstOrNull {
                it !in releasesInFlight &&
                    pendingOwnershipReleases.none { pending -> pending.second == it }
            } ?: break
            orphanedSessionIds -= oldest
        }
    }

    /**
     * True once the server owes us nothing more for this session.
     *
     * A typed session-missing 404 counts: the session is already gone, and
     * treating that as a failure would keep the id in [orphanedSessionIds]
     * forever and retry it on every single drain. A bare 404 does not — routing,
     * proxy and compatibility 404s prove nothing about the session, so this uses
     * the same predicate the rest of the manager uses for absence.
     */
    private fun ApiResult<Unit>?.isStopDischarged(): Boolean =
        this is ApiResult.Success || this?.isPlaybackSessionMissingError() == true

    private suspend fun stopCandidateSessionIfUnowned(
        activeSessionId: String?,
        candidateSessionId: String?,
    ) {
        if (candidateSessionId == null ||
            candidateSessionId == activeSessionId ||
            candidateSessionId == activeVideoAttempt.get()?.sessionId ||
            stagedVideoReplans.keys.any { it.candidateSessionId == candidateSessionId }
        ) {
            return
        }
        stopRetainingFailureLocked(candidateSessionId)
    }

    private suspend fun stopCandidateSessionsIfUnowned(
        activeSessionId: String?,
        vararg candidateSessionIds: String?,
    ) {
        candidateSessionIds.filterNotNull().distinct()
            .forEach { stopCandidateSessionIfUnowned(activeSessionId, it) }
    }

    private suspend fun stopImmediateFailureSessions(
        activeSessionId: String,
        candidateSessionIds: List<String?>,
        stopActiveSession: Boolean,
    ) {
        if (stopActiveSession) {
            // Ownership was cleared immediately above, so this is the same
            // register-before-stop case as the candidates below.
            stopRetainingFailureLocked(activeSessionId)
        }
        candidateSessionIds.filterNotNull().distinct()
            .filter { it != activeSessionId }
            .forEach { stopCandidateSessionIfUnowned(activeSessionId = null, it) }
    }

    private fun subtitleCandidateMismatch(
        requested: PlaybackTrackIdentityV3?,
        candidate: PlaybackPlanV3,
        currentEffectiveFileId: Int,
        /** The request is the viewer's subtitle pick, which an Off candidate would ignore. */
        subtitlePicked: Boolean,
    ): String? {
        val selected = candidate.selectedTracks.subtitle
        val subtitle = candidate.subtitle
        val subtitlesOff = selected == null &&
            subtitle.mode == PlaybackSubtitleModeV3.OFF &&
            subtitle.trackId == null &&
            subtitle.artifact == null &&
            subtitle.hlsRendition == null
        if (requested == null) {
            return if (subtitlesOff) null else "The candidate did not keep subtitles off."
        }
        val candidateEffectiveFileId = candidate.effectiveMediaFileId
            ?: candidate.requestedMediaFileId
            ?: currentEffectiveFileId
        if (candidateEffectiveFileId != currentEffectiveFileId && subtitlesOff && !subtitlePicked) {
            // The other edition may not carry the requested track, so the server
            // can turn subtitles off there, as when a quality change moves to it.
            // It has already committed this plan; refusing it would leave the
            // player on the old file. A subtitle pick it turned off is refused.
            return null
        }
        if (candidateEffectiveFileId == currentEffectiveFileId) {
            if (selected?.id != requested.id ||
                (selected.index != null && selected.index != requested.index) ||
                subtitle.trackId != requested.id
            ) {
                return "The candidate did not select the exact requested subtitle track."
            }
        } else if (selected == null || subtitle.trackId != selected.id) {
            // Edition adaptation may remap both the stable id and ordinal. The
            // candidate inventory has already been validated, so require only
            // that its own selected identity and subtitle decision agree.
            return "The adapted candidate did not preserve a selected subtitle identity."
        }
        return when (subtitle.mode) {
            PlaybackSubtitleModeV3.BURN_IN -> null
            PlaybackSubtitleModeV3.CONVERT,
            PlaybackSubtitleModeV3.RENDER,
            -> {
                if (subtitle.embedded != null && candidate.delivery == org.siloserver.silo.model.playback.PlaybackDelivery.ORIGINAL_HTTP &&
                    subtitle.embedded?.containerTrackId != null && subtitle.artifact == null
                ) return null
                // The transcode or copy remux carries the track in its own
                // playlist; there is no artifact to check, and
                // validateForMedia3 vetted the shape.
                if (subtitle.hlsRendition != null && candidate.delivery.carriesHlsSubtitleRendition() &&
                    subtitle.artifact == null
                ) return null
                val artifact = subtitle.artifact
                if (artifact == null ||
                    artifact.url.isBlank() ||
                    artifact.mimeType.isBlank() ||
                    artifact.format.isBlank()
                ) {
                    "The candidate omitted the exact requested subtitle artifact."
                } else {
                    null
                }
            }
            PlaybackSubtitleModeV3.OFF ->
                "The candidate disabled the requested subtitle track."
        }
    }

    /** Reopens the active V3 transport at a new source-time origin. */
    open suspend fun reanchorActiveVideoSession(
        positionSeconds: Double,
        diagnostics: Map<String, String> = emptyMap(),
        /**
         * Whether the caller will still mount the result, read just before a
         * Silo Direct plan is opened: an open retires the route the player is
         * reading, so a result its caller would drop is not opened at all.
         */
        isCurrent: () -> Boolean = { true },
    ): ApiResult<VideoSessionStartV3> = withSettledVideoAttempt {
        if (contentResetInProgress || isContentResetFenced()) {
            return@withSettledVideoAttempt ApiResult.Error(
                code = 409,
                error = "content_reset_in_progress",
                message = "A replacement playback content session is still being installed.",
            )
        }
        val initialActive = activeVideoAttempt.get() ?: return@withSettledVideoAttempt ApiResult.Error(
            code = 409,
            error = "playback_attempt_not_active",
            message = "No protocol-v3 playback attempt is active.",
        )
        if (SEEK_REANCHOR_V3_FEATURE !in initialActive.serverFeatures) {
            return@withSettledVideoAttempt ApiResult.Error(
                code = 409,
                error = "seek_reanchor_not_supported",
                message = "The active playback server did not negotiate seek re-anchoring.",
            )
        }
        if (!positionSeconds.isFinite() || positionSeconds < 0.0) {
            return@withSettledVideoAttempt ApiResult.Error(
                code = 400,
                error = "invalid_seek_position",
                message = "Seek position must be a finite, non-negative source timestamp.",
            )
        }
        val active = when (val reconciled = reconcilePendingReplanLocked(initialActive)) {
            is PendingReplanReconciliation.Ready -> reconciled.active
            is PendingReplanReconciliation.Failed -> return@withSettledVideoAttempt reconciled.error
        }

        // Re-anchor deliberately addresses the RENDERED plan below, because
        // seekReanchorMismatch requires the response to come back on it. Once a
        // rollback has left the rendered plan behind the server's, that request
        // can only 409 — decline so the caller falls through to seek recovery,
        // which addresses the server's plan.
        if (active.serverPlanCursor?.planId?.let { it != active.plan.planId } == true) {
            return@withSettledVideoAttempt ApiResult.Error(
                code = 409,
                error = "seek_reanchor_plan_superseded",
                message = "The rendered plan is behind the server's; recover instead.",
            )
        }

        val network = networkEvidenceProvider.snapshot()
        val request = PlaybackReplanRequestV3(
            clientFeatures = playbackClientFeaturesV3(active.context, active.pausedTimeout),
            operation = SEEK_REANCHOR_V3_OPERATION,
            playbackAttemptId = active.playbackAttemptId,
            replanRequestId = UUID.randomUUID().toString(),
            failedPlanId = active.plan.planId,
            planAttemptId = active.planAttemptId,
            planAttemptKey = active.planAttemptKey,
            attemptedPlanKeys = active.attemptedPlans.keysForServer(),
            localMutations = active.localMutations,
            attemptCount = active.attemptCount,
            qualityPreference = active.qualityPreference,
            positionSeconds = positionSeconds,
            bandwidthCapKbps = active.bandwidthCapKbps,
            selectedTracks = active.plan.selectedTracks,
            capabilities = active.capabilities,
            clientPlaybackContext = active.context,
        ).withStepDownEstimate(bufferingQuality = null)
        emitRouteEvent(
            PlaybackRouteEventV3(
                playbackAttemptId = active.playbackAttemptId,
                sessionId = active.sessionId,
                planId = active.plan.planId,
                planAttemptId = active.planAttemptId,
                planAttemptKey = active.planAttemptKey,
                event = "seek_reanchor_requested",
                appliedQuirkIds = active.plan.appliedQuirks.map { it.id },
                quirkRegistryRevision = active.plan.appliedQuirks.firstOrNull()?.registryRevision,
                outputContextId = active.context.output.outputContextId,
                diagnostics = diagnostics + network.asRouteDiagnostics() +
                    ("target_source_position_seconds" to positionSeconds.toString()),
            ),
        )

        when (
            val result = sendReplan(
                sessionId = active.sessionId,
                renderedPlanId = active.plan.planId,
                request = request,
                transport = replanTransport(active, userIntent = false),
                onSuccessCommitted = {
                    activeVideoAttempt.updateAndGet { live ->
                        if (live?.sessionId == active.sessionId) {
                            live.copy(lastAcknowledgedReplanRequestId = request.replanRequestId)
                        } else {
                            live
                        }
                    }
                },
            )
        ) {
            is ApiResult.Success -> {
                if (SEEK_REANCHOR_V3_FEATURE !in result.data.serverFeatures) {
                    return@withSettledVideoAttempt invalidSeekReanchorResponse(
                        "The server omitted the negotiated seek re-anchor feature from its response.",
                    )
                }
                when (val validated = result.data.validateForMedia3()) {
                    is PlaybackV3Validation.Playable -> {
                        val mismatch = seekReanchorMismatch(
                            active = active,
                            responseSessionId = result.data.sessionId,
                            resolvedSessionId = validated.sessionId,
                            candidate = validated.plan,
                        )
                        if (mismatch != null) {
                            return@withSettledVideoAttempt invalidSeekReanchorResponse(mismatch)
                        }
                        // Synchronous local recovery mutations do not acquire the
                        // suspend operation mutex. Re-read the active record at
                        // commit time so any such mutation is retained rather
                        // than overwritten by the pre-request snapshot.
                        if (validated.plan.directSource != null && !isCurrent()) {
                            return@withSettledVideoAttempt directResultSuperseded()
                        }
                        val opening = openAdoptedPlan(active.sessionId, validated.plan)
                        val reanchored = validated.plan.mountedAfter(opening)
                            ?: return@withSettledVideoAttempt unopenedAnswer(validated.plan, opening).let { unopened ->
                                if (!unopened.isDirectPlanNotOpened()) return@let unopened
                                // A re-anchor keeps its route, so the fallback is the seek's failure
                                // recovery over regular, landing where the viewer asked.
                                recoverAfterSeekLocked(
                                    positionSeconds = positionSeconds,
                                    classification = SEEK_REANCHOR_NETWORK_FAILURE_CLASSIFICATION,
                                    message = null,
                                    decoderName = null,
                                    diagnostics = diagnostics,
                                    capabilities = null,
                                    clientPlaybackContext = null,
                                    isCurrent = isCurrent,
                                    transport = MEDIA_TRANSPORT_REGULAR,
                                )
                            }
                        val next = adoptSeekReanchoredPlan(
                            expected = active,
                            plan = reanchored,
                            requireHttp11 = opening.requiresHttp11,
                            serverFeatures = result.data.serverFeatures,
                            replanRequestId = request.replanRequestId,
                        )
                        if (next == null) {
                            // Its plan opened, so its session's route is the new one: a session the
                            // manager no longer holds is stopped, which closes that route too.
                            if (reanchored !== validated.plan) stopCandidateSessionIfUnowned(null, active.sessionId)
                            return@withSettledVideoAttempt ApiResult.Error(
                                code = 409,
                                error = "playback_attempt_changed",
                                message = "The active playback attempt changed while seek re-anchoring.",
                            )
                        }
                        rememberPlan(next, request.estimateSentFor(validated.plan))
                        emitRouteEvent(
                            PlaybackRouteEventV3(
                                playbackAttemptId = next.playbackAttemptId,
                                sessionId = next.sessionId,
                                planId = next.plan.planId,
                                planAttemptId = next.planAttemptId,
                                planAttemptKey = next.planAttemptKey,
                                event = "seek_reanchored",
                                appliedQuirkIds = next.plan.appliedQuirks.map { it.id },
                                quirkRegistryRevision = next.plan.appliedQuirks.firstOrNull()?.registryRevision,
                                outputContextId = next.context.output.outputContextId,
                                diagnostics = diagnostics +
                                    ("target_source_position_seconds" to positionSeconds.toString()),
                            ),
                        )
                        val effectivePlan = next.plan.applyLocalPlaybackMutations(next.localMutations)
                        ApiResult.Success(
                            VideoSessionStartV3.Ready(
                                session = effectivePlan.toSessionResponse(next.sessionId, next.profileId, next.fileId),
                                plan = effectivePlan,
                                playbackAttemptId = next.playbackAttemptId,
                                planAttemptId = next.planAttemptId,
                                planAttemptKey = next.planAttemptKey,
                                capabilities = next.capabilities,
                                clientPlaybackContext = next.context,
                            ),
                        )
                    }
                    is PlaybackV3Validation.Terminal -> invalidSeekReanchorResponse(
                        "The server rejected seek re-anchoring: ${validated.reason}.",
                    )
                    is PlaybackV3Validation.Incompatible -> invalidSeekReanchorResponse(
                        "The server returned an incompatible seek re-anchor response.",
                    )
                    is PlaybackV3Validation.ReplanRequired -> invalidSeekReanchorResponse(
                        // Re-anchoring is not allowed to change the route, so a
                        // plan this client cannot execute means the server moved
                        // it off the route already playing.
                        "$UNEXECUTABLE_ROUTE_MESSAGE Re-anchoring may not change the playback route.",
                    )
                }
            }
            is ApiResult.Error -> result
            is ApiResult.NetworkError -> result
        }
    }

    private fun seekReanchorMismatch(
        active: ActiveVideoAttempt,
        responseSessionId: String?,
        resolvedSessionId: String,
        candidate: PlaybackPlanV3,
    ): String? {
        if (resolvedSessionId != active.sessionId ||
            responseSessionId?.let { it != active.sessionId } == true ||
            candidate.sessionId?.let { it != active.sessionId } == true
        ) {
            return "The server changed the playback session during seek re-anchoring."
        }
        if (candidate.planId != active.plan.planId) {
            return "The server changed the playback plan during seek re-anchoring."
        }
        val requestedFileId = active.plan.requestedMediaFileId ?: active.fileId
        val effectiveFileId = active.plan.effectiveMediaFileId ?: requestedFileId
        val candidateRequestedFileId = candidate.requestedMediaFileId ?: requestedFileId
        val candidateEffectiveFileId = candidate.effectiveMediaFileId ?: candidateRequestedFileId
        if (candidateRequestedFileId != requestedFileId ||
            candidateEffectiveFileId != effectiveFileId
        ) {
            return "The server changed the media file during seek re-anchoring."
        }
        if (candidate.selectedTracks != active.plan.selectedTracks) {
            return "The server changed the selected tracks during seek re-anchoring."
        }
        if (!candidate.hasSameSeekReanchorBaseRoute(active.plan)) {
            return "The server changed the playback route during seek re-anchoring."
        }
        return null
    }

    /**
     * Mirrors the server's own re-anchor validator: a re-anchored plan may move
     * the timeline, rotate signed URLs, and refresh the transport, but it may
     * not change the route it describes.
     *
     * The attempt keys compared here are server-minted, so an unchanged pair is
     * the server's own assertion that the recipe survived. The field comparison
     * that follows is the client's independent check of what it actually
     * renders, and the delivery class is what the two sides negotiate over —
     * there is no engine name in the neutral contract to compare.
     */
    private fun PlaybackPlanV3.hasSameSeekReanchorBaseRoute(current: PlaybackPlanV3): Boolean =
        planAttemptKey == current.planAttemptKey &&
            delivery == current.delivery &&
            stream.mimeType == current.stream.mimeType &&
            stream.headerRefresh == current.stream.headerRefresh &&
            effectiveRecipe == current.effectiveRecipe &&
            claims == current.claims &&
            subtitle.mode == current.subtitle.mode &&
            subtitle.trackId == current.subtitle.trackId &&
            subtitle.artifact?.mimeType == current.subtitle.artifact?.mimeType &&
            subtitle.artifact?.format == current.subtitle.artifact?.format &&
            subtitle.hlsRendition == current.subtitle.hlsRendition &&
            subtitleFidelityPolicy == current.subtitleFidelityPolicy &&
            transformations.toSet() == current.transformations.toSet() &&
            appliedQuirks.toSet() == current.appliedQuirks.toSet() &&
            runtimeCorrections.toSet() == current.runtimeCorrections.toSet()

    private fun invalidSeekReanchorResponse(message: String): ApiResult.Error = ApiResult.Error(
        code = 502,
        error = "invalid_seek_reanchor_response",
        message = message,
    )

    /** Reapply device-local fixes that are intentionally invisible to the server recipe. */
    private fun PlaybackPlanV3.applyLocalPlaybackMutations(
        localMutations: List<String>,
    ): PlaybackPlanV3 {
        if (localMutations.none { it.startsWith("pcm:") }) return this
        return copy(
            claims = claims.copy(
                audio = claims.audio.copy(
                    passthrough = false,
                    reason = "client_pcm_retry",
                ),
            ),
        )
    }

    private fun adoptSeekReanchoredPlan(
        expected: ActiveVideoAttempt,
        plan: PlaybackPlanV3,
        requireHttp11: Boolean,
        serverFeatures: List<String>,
        replanRequestId: String,
    ): ActiveVideoAttempt? {
        var adopted: ActiveVideoAttempt? = null
        activeVideoAttempt.updateAndGet { current ->
            if (current == null ||
                current.playbackAttemptId != expected.playbackAttemptId ||
                current.sessionId != expected.sessionId ||
                current.plan.planId != expected.plan.planId
            ) {
                adopted = null
                current
            } else {
                val next = current.copy(
                    plan = plan,
                    mountedStreamUrl = plan.stream.url,
                    mountedExpiresAt = plan.expiresAt,
                    http11Only = current.http11Only || requireHttp11,
                    attemptedPlans = current.attemptedPlans + plan.transportAttempt,
                    // The server accepted and now holds this plan, so rendered and
                    // server plans are back in step and the cursor is spent. Leaving a
                    // stale one here re-opens the 409-forever bug via the seek path.
                    serverPlanCursor = null,
                    serverFeatures = serverFeatures.toSet(),
                    startedAtElapsedRealtimeMs = SystemClock.elapsedRealtime(),
                    firstFrameReported = false,
                    lastAcknowledgedReplanRequestId = replanRequestId,
                )
                adopted = next
                next
            }
        }
        return adopted
    }

    /**
     * Falls back to another route after a seek-scoped playback failure without
     * allowing the planner to change editions, quality intent, or tracks.
     */
    suspend fun recoverActiveVideoSessionAfterSeek(
        positionSeconds: Double,
        classification: String,
        message: String? = null,
        decoderName: String? = null,
        diagnostics: Map<String, String> = emptyMap(),
        capabilities: ClientCodecCapabilities? = null,
        clientPlaybackContext: ClientPlaybackContext? = null,
        /** See [reanchorActiveVideoSession]. */
        isCurrent: () -> Boolean = { true },
    ): ApiResult<VideoSessionStartV3> = withSettledVideoAttempt {
        suspend fun recover(transport: String?) = recoverAfterSeekLocked(
            positionSeconds, classification, message, decoderName, diagnostics, capabilities, clientPlaybackContext, isCurrent, transport,
        )
        // The start's rule: once more over regular on an `automatic` device, and only then fail.
        recover(transport = null).let { first -> if (first.isDirectPlanNotOpened()) recover(MEDIA_TRANSPORT_REGULAR) else first }
    }

    /**
     * [recoverActiveVideoSessionAfterSeek]'s replan, under the lock its
     * caller holds; [transport] is the `media_transport` it sends whatever
     * the plan on screen carries (`regular` for a Direct plan that could not
     * open), or null for the plan on screen's.
     */
    private suspend fun recoverAfterSeekLocked(
        positionSeconds: Double,
        classification: String,
        message: String?,
        decoderName: String?,
        diagnostics: Map<String, String>,
        capabilities: ClientCodecCapabilities?,
        clientPlaybackContext: ClientPlaybackContext?,
        isCurrent: () -> Boolean,
        transport: String?,
    ): ApiResult<VideoSessionStartV3> {
        if (contentResetInProgress || isContentResetFenced()) {
            return ApiResult.Error(
                code = 409,
                error = "content_reset_in_progress",
                message = "A replacement playback content session is still being installed.",
            )
        }
        val initialActive = activeVideoAttempt.get() ?: return ApiResult.Error(
            code = 409,
            error = "playback_attempt_not_active",
            message = "No protocol-v3 playback attempt is active.",
        )
        if (SEEK_REANCHOR_V3_FEATURE !in initialActive.serverFeatures) {
            return ApiResult.Error(
                code = 409,
                error = "seek_reanchor_not_supported",
                message = "The active playback server did not negotiate seek recovery.",
            )
        }
        if (!positionSeconds.isFinite() || positionSeconds < 0.0) {
            return ApiResult.Error(
                code = 400,
                error = "invalid_seek_position",
                message = "Seek position must be a finite, non-negative source timestamp.",
            )
        }
        if (classification.isBlank()) {
            return ApiResult.Error(
                code = 400,
                error = "invalid_failure_classification",
                message = "Seek recovery requires a failure classification.",
            )
        }
        val active = when (val reconciled = reconcilePendingReplanLocked(initialActive)) {
            is PendingReplanReconciliation.Ready -> reconciled.active
            is PendingReplanReconciliation.Failed -> return reconciled.error
        }

        val network = networkEvidenceProvider.snapshot()
        val cursor = active.serverPlanCursor
        val (serverPlanId, serverPlanAttemptId, failedKey) = active.serverControlIdentity
        val requestAttemptCount = cursor?.attemptCount ?: active.attemptCount
        val attemptedPlans = cursor?.attemptedPlans ?: active.attemptedPlans
        val nextAttemptCount = requestAttemptCount + 1
        val nextAttemptId = UUID.randomUUID().toString()
        val effectiveCapabilities = capabilities?.forVideoSource(active.plan.source) ?: active.capabilities
        val effectiveContext = clientPlaybackContext ?: active.context
        val request = PlaybackReplanRequestV3(
            clientFeatures = playbackClientFeaturesV3(effectiveContext, active.pausedTimeout),
            operation = SEEK_FAILURE_RECOVERY_V3_OPERATION,
            playbackAttemptId = active.playbackAttemptId,
            replanRequestId = UUID.randomUUID().toString(),
            failedPlanId = serverPlanId,
            planAttemptId = serverPlanAttemptId,
            planAttemptKey = failedKey,
            attemptedPlanKeys = attemptedPlans.keysForServer(),
            localMutations = active.localMutations,
            attemptCount = requestAttemptCount,
            qualityPreference = active.qualityPreference,
            positionSeconds = positionSeconds,
            bandwidthCapKbps = active.bandwidthCapKbps,
            selectedTracks = active.plan.selectedTracks,
            failure = PlaybackFailureV3(
                classification = classification,
                message = message,
                decoderName = decoderName,
            ),
            capabilities = effectiveCapabilities,
            clientPlaybackContext = effectiveContext,
        ).withStepDownEstimate(bufferingQuality = null)
        emitRouteEvent(
            PlaybackRouteEventV3(
                playbackAttemptId = active.playbackAttemptId,
                sessionId = active.sessionId,
                planId = active.plan.planId,
                planAttemptId = active.planAttemptId,
                planAttemptKey = active.planAttemptKey,
                event = "plan_failed",
                failureClassification = classification,
                appliedQuirkIds = active.plan.appliedQuirks.map { it.id },
                quirkRegistryRevision = active.plan.appliedQuirks.firstOrNull()?.registryRevision,
                outputContextId = effectiveContext.output.outputContextId,
                diagnostics = diagnostics + mapOfNotNull("decoder_name" to decoderName) +
                    network.asRouteDiagnostics() +
                    ("seek_recovery_position_seconds" to positionSeconds.toString()),
            ),
        )

        return when (
            val result = sendReplan(
                sessionId = active.sessionId,
                renderedPlanId = active.plan.planId,
                request = request,
                transport = replanTransport(active, userIntent = false, actionTransport = transport),
                onSuccessCommitted = { decision ->
                    decision.playbackPlan?.let { committedPlan ->
                        advanceServerPlanCursorLocked(
                            expectedSessionId = active.sessionId,
                            committedPlan = committedPlan,
                            nextAttemptId = nextAttemptId,
                            attemptedPlans = attemptedPlans,
                            candidateAttemptCount = nextAttemptCount,
                            replanRequestId = request.replanRequestId,
                        )
                    } ?: activeVideoAttempt.updateAndGet { live ->
                        if (live?.sessionId == active.sessionId) {
                            live.copy(lastAcknowledgedReplanRequestId = request.replanRequestId)
                        } else {
                            live
                        }
                    }
                },
            )
        ) {
            is ApiResult.Success -> {
                if (SEEK_REANCHOR_V3_FEATURE !in result.data.serverFeatures) {
                    return invalidSeekRecoveryResponse(
                        "The server omitted the negotiated seek recovery feature from its response.",
                    )
                }
                when (val validated = result.data.validateForMedia3()) {
                    is PlaybackV3Validation.Playable -> {
                        val mismatch = seekRecoveryIdentityMismatch(
                            active = active,
                            responseSessionId = result.data.sessionId,
                            resolvedSessionId = validated.sessionId,
                            candidate = validated.plan,
                        )
                        if (mismatch != null) {
                            return invalidSeekRecoveryResponse(mismatch)
                        }
                        val nextKey = validated.plan.planAttemptKey
                        if (validated.plan.transportAttempt in attemptedPlans) {
                            return ApiResult.Success(
                                VideoSessionStartV3.Terminal(
                                    reason = "replan_loop_detected",
                                    message = "The server returned a seek-recovery route that already failed.",
                                    retryable = true,
                                    messageRes = R.string.player_error_seekRecoveryRouteFailed,
                                ),
                            )
                        }
                        if (validated.plan.directSource != null && !isCurrent()) {
                            return directResultSuperseded()
                        }
                        val opening = openAdoptedPlan(validated.sessionId, validated.plan)
                        val recovered = validated.plan.mountedAfter(opening)
                            ?: return unopenedAnswer(validated.plan, opening)
                        val next = adoptSeekRecoveryPlan(
                            expected = active,
                            plan = recovered,
                            requireHttp11 = opening.requiresHttp11,
                            serverFeatures = result.data.serverFeatures,
                            planAttemptId = nextAttemptId,
                            planAttemptKey = nextKey,
                            attemptedPlans = attemptedPlans,
                            attemptCount = nextAttemptCount,
                            capabilities = effectiveCapabilities,
                            context = effectiveContext,
                            replanRequestId = request.replanRequestId,
                        )
                        if (next == null) {
                            if (recovered !== validated.plan) stopCandidateSessionIfUnowned(null, validated.sessionId)
                            return ApiResult.Error(
                                code = 409,
                                error = "playback_attempt_changed",
                                message = "The active playback attempt changed during seek recovery.",
                            )
                        }
                        rememberPlan(next, request.estimateSentFor(validated.plan))
                        passthroughSuppression.beginAttempt(nextKey)
                        emitRouteEvent(
                            PlaybackRouteEventV3(
                                playbackAttemptId = next.playbackAttemptId,
                                sessionId = next.sessionId,
                                planId = next.plan.planId,
                                planAttemptId = next.planAttemptId,
                                planAttemptKey = next.planAttemptKey,
                                event = "plan_selected",
                                fallbackReason = classification,
                                appliedQuirkIds = next.plan.appliedQuirks.map { it.id },
                                quirkRegistryRevision = next.plan.appliedQuirks.firstOrNull()?.registryRevision,
                                outputContextId = next.context.output.outputContextId,
                            ),
                        )
                        ApiResult.Success(
                            VideoSessionStartV3.Ready(
                                session = next.plan.toSessionResponse(next.sessionId, next.profileId, next.fileId),
                                plan = next.plan,
                                playbackAttemptId = next.playbackAttemptId,
                                planAttemptId = next.planAttemptId,
                                planAttemptKey = next.planAttemptKey,
                                capabilities = next.capabilities,
                                clientPlaybackContext = next.context,
                            ),
                        )
                    }
                    is PlaybackV3Validation.Terminal -> ApiResult.Success(
                        VideoSessionStartV3.Terminal(
                            validated.reason,
                            validated.message,
                            validated.retryable,
                        ),
                    )
                    is PlaybackV3Validation.Incompatible -> invalidSeekRecoveryResponse(
                        "The server returned an incompatible seek recovery response.",
                    )
                    is PlaybackV3Validation.ReplanRequired -> invalidSeekRecoveryResponse(
                        UNEXECUTABLE_ROUTE_MESSAGE,
                    )
                }
            }
            is ApiResult.Error -> result
            is ApiResult.NetworkError -> result
        }
    }

    private fun seekRecoveryIdentityMismatch(
        active: ActiveVideoAttempt,
        responseSessionId: String?,
        resolvedSessionId: String,
        candidate: PlaybackPlanV3,
    ): String? {
        if (resolvedSessionId != active.sessionId ||
            responseSessionId?.let { it != active.sessionId } == true ||
            candidate.sessionId?.let { it != active.sessionId } == true
        ) {
            return "The server changed the playback session during seek recovery."
        }
        val requestedFileId = active.plan.requestedMediaFileId ?: active.fileId
        val effectiveFileId = active.plan.effectiveMediaFileId ?: requestedFileId
        val candidateRequestedFileId = candidate.requestedMediaFileId ?: requestedFileId
        val candidateEffectiveFileId = candidate.effectiveMediaFileId ?: candidateRequestedFileId
        if (candidateRequestedFileId != requestedFileId ||
            candidateEffectiveFileId != effectiveFileId
        ) {
            return "The server changed the media file during seek recovery."
        }
        if (candidate.selectedTracks != active.plan.selectedTracks) {
            return "The server changed the selected tracks during seek recovery."
        }
        return null
    }

    private fun invalidSeekRecoveryResponse(message: String): ApiResult.Error = ApiResult.Error(
        code = 502,
        error = "invalid_seek_recovery_response",
        message = message,
    )

    private fun adoptSeekRecoveryPlan(
        expected: ActiveVideoAttempt,
        plan: PlaybackPlanV3,
        requireHttp11: Boolean,
        serverFeatures: List<String>,
        planAttemptId: String,
        planAttemptKey: String,
        attemptedPlans: Set<PlanAttempt>,
        attemptCount: Int,
        capabilities: ClientCodecCapabilities = expected.capabilities,
        context: ClientPlaybackContext = expected.context,
        replanRequestId: String,
    ): ActiveVideoAttempt? {
        var adopted: ActiveVideoAttempt? = null
        activeVideoAttempt.updateAndGet { current ->
            if (current == null ||
                current.playbackAttemptId != expected.playbackAttemptId ||
                current.sessionId != expected.sessionId ||
                current.plan.planId != expected.plan.planId
            ) {
                adopted = null
                current
            } else {
                val next = current.copy(
                    plan = plan,
                    mountedStreamUrl = plan.stream.url,
                    mountedExpiresAt = plan.expiresAt,
                    http11Only = current.http11Only || requireHttp11,
                    capabilities = capabilities,
                    context = context,
                    // The server accepted and now holds this plan, so rendered and
                    // server plans are back in step and the cursor is spent. Leaving a
                    // stale one here re-opens the 409-forever bug via the seek path.
                    serverPlanCursor = null,
                    serverFeatures = serverFeatures.toSet(),
                    planAttemptId = planAttemptId,
                    planAttemptKey = planAttemptKey,
                    localMutations = emptyList(),
                    attemptedPlans = attemptedPlans + plan.transportAttempt,
                    attemptCount = attemptCount,
                    startedAtElapsedRealtimeMs = SystemClock.elapsedRealtime(),
                    firstFrameReported = false,
                    lastAcknowledgedReplanRequestId = replanRequestId,
                )
                adopted = next
                next
            }
        }
        return adopted
    }

    private fun mapOfNotNull(vararg values: Pair<String, String?>): Map<String, String> =
        values.mapNotNull { (key, value) -> value?.let { key to it } }.toMap()

    private fun PlaybackNetworkSnapshot.asRouteDiagnostics(): Map<String, String> = buildMap {
        put("network_transport", transport)
        put("network_metered", metered.toString())
        put("network_validated", validated.toString())
        bandwidthEstimateKbps?.let { put("bandwidth_estimate_kbps", it.toString()) }
        linkDownstreamKbps?.let { put("link_downstream_kbps", it.toString()) }
    }

    private fun emitRouteEvent(event: PlaybackRouteEventV3) {
        telemetryScope.launch {
            playbackRepository.reportRouteEventV3(event)
        }
    }

    /**
     * Every replan leaves through here. `never` mode adds `learned_limit:
     * ignore` unless the request names its own, then the buffering-quality
     * feature gate applies. SequencedPlayback applies the same gate at the
     * wire from the same feature record, so gating here only makes the log
     * line match the body sent.
     */
    private suspend fun sendReplan(
        sessionId: String,
        renderedPlanId: String,
        request: PlaybackReplanRequestV3,
        transport: ReplanTransportContext,
        onSuccessCommitted: (PlaybackDecisionResponseV3) -> Unit = {},
    ): ApiResult<PlaybackDecisionResponseV3> {
        val profileId = activeVideoAttempt.get()?.profileId
        var tookOwedClear = false
        val learnedLimit = when (request.learnedLimit) {
            // A Restore sent itself: nothing is owed any more.
            LEARNED_LIMIT_CLEAR -> LEARNED_LIMIT_CLEAR.also { owedClearProfileId.set(null) }
            null -> profileId?.let(::takeOwedClear)?.also { tookOwedClear = true } ?: modeLearnedLimit()
            else -> request.learnedLimit
        }
        val outgoing = request
            .copy(learnedLimit = learnedLimit)
            .gatedForBufferingQuality(playbackRepository.playbackServerFeatures(request.playbackAttemptId))
        Log.i(
            TAG,
            "replan_request operation=${outgoing.operation ?: FAILURE_RECOVERY_V3_OPERATION} " +
                "quality_preference=${outgoing.qualityPreference} " +
                "bandwidth_estimate_kbps=${outgoing.bandwidthEstimateKbps} " +
                "bandwidth_estimate_source=${outgoing.bandwidthEstimateSource} " +
                "observed_throughput_kbps=${outgoing.observedThroughputKbps} " +
                "learned_limit=${outgoing.learnedLimit} " +
                "bandwidth_cap_kbps=${outgoing.bandwidthCapKbps} " +
                "failure=${outgoing.failure?.classification} " +
                "client_features_has_bq=${BUFFERING_QUALITY_V1_FEATURE in outgoing.clientFeatures}",
        )
        val flight = ReplanFlight(
            sessionId = sessionId,
            renderedPlanId = renderedPlanId,
        )
        synchronized(flightFenceLock) {
            activeReplanFlight = flight
        }
        var succeeded = false
        return try {
            var attemptResult = runInterruptibleReplanCall(
                flight = flight,
                forbidOnContentReset = false,
                onSuccessCommitted = onSuccessCommitted,
            ) {
                playbackRepository.replanPlaybackV3(sessionId, outgoing, transport)
            }
            // A replan that got no response goes again with its original body once
            // the device is back online, for as long as this session plays and no
            // stop or content reset has interrupted it: the server answers it or
            // replays its decision, and an outage never leaves the session waiting
            // on an answer it lost.
            var resends = 0
            while (
                attemptResult is ApiResult.NetworkError &&
                !isRetryFenced(flight) &&
                activeVideoAttempt.get()?.sessionId == sessionId
            ) {
                val interrupted = awaitNetworkRetryOrInterrupt(
                    network = networkEvidenceProvider.updates,
                    attempt = resends,
                    interrupt = flight.retryInterrupted,
                )
                if (interrupted || isRetryFenced(flight) || activeVideoAttempt.get()?.sessionId != sessionId) {
                    break
                }
                resends += 1
                Log.i(TAG, "replan_resend attempt=$resends replan_request_id=${outgoing.replanRequestId}")
                attemptResult = runInterruptibleReplanCall(
                    flight = flight,
                    forbidOnContentReset = true,
                    fallbackError = attemptResult,
                    onSuccessCommitted = onSuccessCommitted,
                ) {
                    playbackRepository.replanPlaybackV3(sessionId, outgoing, transport)
                }
            }
            if (attemptResult is ApiResult.NetworkError && playbackRepository.hasPendingReplan(sessionId)) {
                sessionsRequiringReplanReconciliation += sessionId
            } else if (attemptResult !is ApiResult.NetworkError) {
                sessionsRequiringReplanReconciliation -= sessionId
            }
            succeeded = attemptResult is ApiResult.Success
            attemptResult
        } catch (cancel: CancellationException) {
            if (playbackRepository.hasPendingReplan(sessionId)) {
                sessionsRequiringReplanReconciliation += sessionId
            }
            throw cancel
        } finally {
            synchronized(flightFenceLock) {
                if (activeReplanFlight === flight) activeReplanFlight = null
            }
            if (tookOwedClear && !succeeded) profileId?.let(::reoweClear)
        }
    }

    /**
     * Sends the `plan_summary` route event for a plan that stopped being the
     * playing plan: what [org.siloserver.silo.domain.player.BufferingQualityController]
     * hands its `onPlanSummary` callback. It names the summarized plan even
     * when the active attempt has already moved to its successor or stopped.
     *
     * Sent only while the server advertises `playback_plan_summary_v1` for the
     * attempt; otherwise, or for a plan this manager no longer remembers, it
     * is dropped. It replaces any summary [savePlanSummary] saved for the same
     * adoption.
     */
    fun emitPlanSummary(summary: BufferingPlanSummary) {
        // Taken first, so the next plan's count starts here even when this summary is dropped.
        val measurements = takePlanMeasurements(summary.cleanPlayedMs)
        val identity = takePlanIdentity(summary.planId) ?: run {
            Log.w(TAG, "plan_summary dropped: the plan is no longer known")
            return
        }
        val features = playbackRepository.playbackServerFeatures(identity.playbackAttemptId)
        if (PLAYBACK_PLAN_SUMMARY_V1_FEATURE !in features) {
            return
        }
        val recoverySupported = CONNECTION_RECOVERY_V1_FEATURE in features
        val headroom = measurements.headroomKbps.takeIf { recoverySupported }
        val cleanPlayedMs = summary.cleanPlayedMs.takeIf { recoverySupported }
        if (headroom != null && cleanPlayedMs != null) {
            bandwidthEstimates.notePlaybackRecovery(headroom, cleanPlayedMs)
        }
        val event = planSummaryEvent(
            summary = summary,
            identity = identity,
            throughputKbps = measurements.throughputKbps,
            headroomKbps = headroom,
            cleanPlayedMs = cleanPlayedMs,
        )
        val eventId = planSummaryEventId(summary, identity)
        planSummaryWrites.queue(telemetryScope) { playbackRepository.reportRouteEventV3(event, eventId) }
    }

    /**
     * Saves the playing plan's summary so far to the playback journal without
     * sending it, for when the app leaves the foreground and its process may
     * die there. If the plan later ends in this process, [emitPlanSummary]
     * sends the real summary under the same `event_id`, replacing this one;
     * otherwise the next launch sends this one.
     *
     * It leaves the plan's identity and throughput count to the real summary,
     * and so carries no `throughput_kbps`.
     */
    fun savePlanSummary(summary: BufferingPlanSummary) {
        val identity = peekPlanIdentity(summary.planId) ?: return
        if (PLAYBACK_PLAN_SUMMARY_V1_FEATURE !in playbackRepository.playbackServerFeatures(identity.playbackAttemptId)) {
            return
        }
        val event = planSummaryEvent(summary, identity, throughputKbps = null, headroomKbps = null, cleanPlayedMs = null)
        val eventId = planSummaryEventId(summary, identity)
        planSummaryWrites.queue(telemetryScope) { playbackRepository.saveRouteEventV3(event, eventId) }
    }

    private fun planSummaryEvent(
        summary: BufferingPlanSummary,
        identity: PlanSummaryIdentity,
        throughputKbps: Int?,
        headroomKbps: Int? = null,
        cleanPlayedMs: Long? = null,
    ) = PlaybackRouteEventV3(
        playbackAttemptId = identity.playbackAttemptId,
        sessionId = identity.sessionId,
        planId = summary.planId,
        planAttemptId = identity.planAttemptId,
        planAttemptKey = identity.planAttemptKey,
        event = "plan_summary",
        outputContextId = identity.outputContextId,
        diagnostics = buildMap {
            put("played_ms", summary.playedMs.toString())
            put("stall_count", summary.stallCount.toString())
            put("stall_total_ms", summary.stallTotalMs.toString())
            put("stall_longest_ms", summary.stallLongestMs.toString())
            summary.deliveredKbps?.takeIf { it > 0 }?.let { put("delivered_kbps", it.toString()) }
            throughputKbps?.let { put("throughput_kbps", it.toString()) }
            headroomKbps?.let { put("headroom_kbps", it.toString()) }
            cleanPlayedMs?.let { put("clean_played_ms", it.toString()) }
            put("buffering_mode", summary.mode.wireValue)
            put("buffering_action", summary.action.wireValue)
            identity.bandwidthEstimateKbps?.let { put("bandwidth_estimate_kbps", it.toString()) }
        },
    )

    /**
     * One `event_id` per adoption, the same for its saved and real summaries,
     * so the journal keeps one of them and the server records one. A name-based
     * UUID, because the server takes only a canonical UUID.
     */
    private fun planSummaryEventId(summary: BufferingPlanSummary, identity: PlanSummaryIdentity): String =
        UUID.nameUUIDFromBytes(
            "plan_summary\n${identity.playbackAttemptId}\n${identity.planAttemptId}\n${summary.adoptionId}"
                .encodeToByteArray(),
        ).toString()

    fun reportActiveVideoEvent(
        event: String,
        diagnostics: Map<String, String> = emptyMap(),
    ) {
        val active = activeVideoAttempt.get() ?: return
        emitActiveVideoEvent(active, event, diagnostics)
    }

    private fun emitActiveVideoEvent(
        active: ActiveVideoAttempt,
        event: String,
        diagnostics: Map<String, String> = emptyMap(),
    ) {
        emitRouteEvent(
            PlaybackRouteEventV3(
                playbackAttemptId = active.playbackAttemptId,
                sessionId = active.sessionId,
                planId = active.plan.planId,
                planAttemptId = active.planAttemptId,
                planAttemptKey = active.planAttemptKey,
                event = event,
                appliedQuirkIds = active.plan.appliedQuirks.map { it.id },
                quirkRegistryRevision = active.plan.appliedQuirks.firstOrNull()?.registryRevision,
                outputContextId = active.context.output.outputContextId,
                diagnostics = diagnostics,
            ),
        )
    }

    fun reportFirstVideoFrame(stats: PlayerStatsSnapshot) {
        val active = activeVideoAttempt.get() ?: return
        if (active.firstFrameReported) return
        val reported = active.copy(firstFrameReported = true)
        if (!activeVideoAttempt.compareAndSet(active, reported)) return
        val firstFrameMs = SystemClock.elapsedRealtime() - active.startedAtElapsedRealtimeMs
        DiagnosticsPlaybackLogger.firstFrame(firstFrameMs)
        // For timing a tap to its first frame against the Silo Direct lines; counted from admission.
        Log.i(TAG, "first video frame first_frame_ms=$firstFrameMs media_transport=${active.plan.mediaTransport ?: "none"}")
        emitRouteEvent(
            PlaybackRouteEventV3(
                playbackAttemptId = active.playbackAttemptId,
                sessionId = active.sessionId,
                planId = active.plan.planId,
                planAttemptId = active.planAttemptId,
                planAttemptKey = active.planAttemptKey,
                event = "first_frame",
                appliedQuirkIds = active.plan.appliedQuirks.map { it.id },
                quirkRegistryRevision = active.plan.appliedQuirks.firstOrNull()?.registryRevision,
                outputContextId = active.context.output.outputContextId,
                diagnostics = stats.firstFrameDiagnostics(firstFrameMs),
            ),
        )
    }

    private fun stableTrackId(fileId: Int, kind: String, index: Int): String =
        "file:$fileId:$kind:$index"

    private fun selectedTrackIdentity(
        active: ActiveVideoAttempt,
        kind: String,
        index: Int?,
        selected: PlaybackTrackIdentityV3?,
    ): PlaybackTrackIdentityV3? {
        if (index == null) return null
        val effectiveFileId = active.plan.effectiveMediaFileId ?: active.fileId
        return selected?.takeIf { it.index == index }
            ?: active.plan.subtitle.inventory
                .takeIf { kind == "subtitle" }
                ?.singleOrNull { it.combinedIndex == index }
                ?.let { PlaybackTrackIdentityV3(it.trackId, index) }
            ?: PlaybackTrackIdentityV3(stableTrackId(effectiveFileId, kind, index), index)
    }

    /**
     * Records a client-applied route mutation on the active attempt.
     *
     * The mutation is NOT hashed here. Attempt keys are server-minted under the
     * neutral v3 contract, so the client records what it changed locally and
     * echoes it in `local_mutations` on the next replan; the server folds it
     * into the keys it excludes. Returns the new attempt, or null when there is
     * no active attempt, the mutation is already recorded, or another thread
     * won the CAS.
     */
    private fun recordLocalMutation(
        mutation: String,
        refreshPassthroughSuppression: Boolean,
        alreadyRecorded: (List<String>) -> Boolean,
    ): ActiveVideoAttempt? {
        val active = activeVideoAttempt.get() ?: return null
        if (alreadyRecorded(active.localMutations)) return null
        val next = active.copy(localMutations = active.localMutations + mutation)
        if (!activeVideoAttempt.compareAndSet(active, next)) return null
        // The suppression registry only equality-compares an opaque scope token,
        // so a locally-derived one is sufficient — and necessary, because the
        // server-minted key does not change when the client mutates its own
        // route.
        if (refreshPassthroughSuppression) {
            passthroughSuppression.beginAttempt(
                "${next.planAttemptKey}#${next.localMutations.joinToString("|")}",
            )
        }
        return next
    }

    fun trySingleLocalPcmRetry(mime: String, channels: Int): Boolean {
        val mutation = "pcm:${mime.lowercase()}:${channels.coerceAtLeast(0)}"
        recordLocalMutation(mutation, refreshPassthroughSuppression = true) { mutations ->
            mutations.any { it.startsWith("pcm:") }
        }
            ?: return false
        return passthroughSuppression.suppressForSinglePcmRetry(mime, channels)
    }

    fun recordTransportReopen(): Boolean =
        recordLocalMutation("transport_reopen", refreshPassthroughSuppression = false) { mutations ->
            "transport_reopen" in mutations
        } != null

    companion object {
        private const val TAG = "PlaybackSessionMgr"

        /** How often a play on a slow direct path is asked whether its buffer still lasts. */
        private const val SLOW_PATH_BUFFER_CHECK_MS = 1_000L
        private const val COMMITTED_SESSION_CLEANUP_ATTEMPTS = 2

        /**
         * Ceiling on unconfirmed orphaned sessions kept for retry.
         *
         * Generous relative to how many sessions one viewing session produces,
         * so it only bites when stops are persistently failing — the case where
         * retrying an unbounded backlog on every content reset is pure cost.
         */
        private const val MAX_RETAINED_ORPHANED_SESSIONS = 64

        /**
         * How long a content reset waits for a deferred publication to settle
         * before rolling it back itself. Comfortably above the 30s local-mount
         * wait a legitimate subtitle commit can take, so this only fires for a
         * publication whose owner is gone.
         */
        internal const val PENDING_PUBLICATION_SETTLE_TIMEOUT_MS = 45_000L

        /** A Direct-only session that leaves its Local route this soon after the last restart for that gets the stop instead. */
        internal const val OFF_LOCAL_ROUTE_RESTART_INTERVAL_MS = 30_000L

        /**
         * Pass `null` as the timeout to wait forever.
         *
         * NOT `Long.MAX_VALUE`: `runTest`'s virtual scheduler fires such a
         * timeout immediately, which silently turned the self-heal on inside
         * every test that meant to assert the wait.
         */
        internal val NEVER_SELF_HEAL: Long? = null

        /** The retryable terminal that sends a client to a new attempt (Silo rule 5). */
        const val REPLACEMENT_REQUIRED_REASON = "replacement_required"

        /** What a seek re-anchor's fallback reports: the classification the apps send for a lost network. */
        private const val SEEK_REANCHOR_NETWORK_FAILURE_CLASSIFICATION = "seek_reanchor_network_failure"

        /**
         * Whether a replan of [operation] carries a waiting Silo Direct
         * `replan` order: only a failure recovery the app starts itself.
         */
        internal fun carriesDirectReplanOrder(operation: String, userIntent: Boolean): Boolean =
            !userIntent && operation == FAILURE_RECOVERY_V3_OPERATION

        /**
         * Replan classifications that mean a user-initiated track/quality/route
         * change rather than a playback failure. For these the previous route
         * stays mounted and valid while the replan is negotiated, so callers
         * must not treat a failed replan request as fatal to playback.
         */
        val USER_INVALIDATION_CLASSIFICATIONS = setOf(
            "audio_track_changed",
            "subtitle_track_changed",
            "quality_changed",
            "output_route_changed",
            "subtitle_inventory_changed",
        )

        /**
         * The v3 replan operation a classification means.
         *
         * Track and quality changes are user intents, not failures, and the
         * contract now has operations that say so — so the classification the
         * player already computes selects the operation instead of every call
         * site having to name both. `output_route_changed` deliberately stays
         * failure recovery: the route the client was using genuinely stopped
         * working, and the server should exclude it.
         */
        private fun replanOperationForClassification(classification: String): String = when (classification) {
            "audio_track_changed", "subtitle_track_changed", "subtitle_inventory_changed" ->
                TRACK_CHANGE_V3_OPERATION
            "quality_changed" -> QUALITY_CHANGE_V3_OPERATION
            else -> FAILURE_RECOVERY_V3_OPERATION
        }

        /**
         * Whether a replan is user intent in contract v1 step 6's sense, so it
         * asks Silo Direct for a transport again: a track, quality or output
         * change the user made. A buffering-quality replan is the controller's
         * own, sent as a `quality_change` but not the user's choice; it sends
         * the transport of the plan the player is on, as every failure
         * recovery does.
         */
        fun isUserIntentReplan(classification: String, bufferingQuality: BufferingQualityReplan?): Boolean =
            bufferingQuality == null && classification in USER_INVALIDATION_CLASSIFICATIONS &&
                // The server's subtitle inventory changed: nothing the user did.
                classification != "subtitle_inventory_changed"

        /** A buffering-quality replan is always a `quality_change`, whatever the classification. */
        private fun replanOperation(classification: String, bufferingQuality: BufferingQualityReplan?): String =
            if (bufferingQuality != null) QUALITY_CHANGE_V3_OPERATION else replanOperationForClassification(classification)

        /** Plans remembered for `plan_summary`: the playing one and its predecessors. */
        private const val RECENT_PLAN_LIMIT = 8

        /**
         * The server returned a structurally valid plan that names a client-side
         * runtime correction or transformation this build cannot execute.
         *
         * Not a protocol mismatch: the neutral v3 contract has no engine field
         * for the server to get wrong, so the only way a plan is unexecutable
         * here is a capability this client does not have.
         */
        internal const val UNEXECUTABLE_ROUTE_REASON = "unexecutable_client_route"
        internal const val UNEXECUTABLE_ROUTE_MESSAGE =
            "The server returned a playback route this client cannot execute."

        /** The network-failure classification and message the players send when a Direct path fails. */
        private const val DIRECT_PATH_FAILURE_CLASSIFICATION = "transport_stall"
        private const val DIRECT_PATH_FAILURE_MESSAGE = "The media path stopped responding."
    }

    open fun isSequenced(sessionId: String): Boolean = playbackRepository.isSequenced(sessionId)

    /**
     * Reports the current playback position to the server.
     * Called periodically (every ~10 seconds) during active playback.
     */
    open suspend fun reportProgress(
        sessionId: String,
        position: Double,
        isPaused: Boolean,
    ): ApiResult<Unit> =
        playbackRepository.updateProgress(sessionId, position, isPaused)

    /** The server no longer has [sessionId]: nothing sends a stop for it from here on. */
    suspend fun dropLostSession(sessionId: String): ApiResult<Unit> = playbackRepository.dropLostPlayback(sessionId)

    /**
     * Stops an active playback session.
     * Must be called when exiting the player or when playback completes.
     * When [finalPosition] and [finalIsPaused] are supplied for a sequenced
     * session, that final sample is journaled into `PlaybackStopV2` before any
     * candidate cleanup or stop network I/O.
     */
    open suspend fun stopSession(
        sessionId: String,
        finalPosition: Double? = null,
        finalIsPaused: Boolean? = null,
    ): ApiResult<Unit> {
        beginDefinitiveStopFence(sessionId)
        val pendingPublicationStop: Triple<String, List<String>, CompletableDeferred<Unit>>?
        val candidateSessionIds: List<String>
        try {
            pendingPublicationStop = videoAttemptMutex.withLock {
                val pending = pendingVideoPublication
                when {
                    // Only a different session can survive the stop. A same-ID
                    // replan must release both plans in the predecessor branch.
                    pending?.replacement?.sessionId == sessionId && pending.predecessor?.sessionId != sessionId -> {
                        rollbackPendingPublicationLocked(sessionId)?.let {
                            Triple(
                                it.replacementSessionId,
                                it.candidateSessionIds,
                                it.settled,
                            )
                        }
                    }
                    pending?.predecessor?.sessionId == sessionId -> {
                        sessionsRequiringReplanReconciliation -= sessionId
                        // Nothing on screen first, then the publication and the hold.
                        endDeferredScreen {
                            activeVideoAttempt.set(null)
                            pendingVideoPublication = null
                        }
                        val candidates = (
                            drainStagedCandidateSessionsLocked(
                                protectedSessionIds = setOf(sessionId),
                            ) + pending.replacement.sessionId
                        ).distinct().filterNot { it == sessionId }
                        Triple(sessionId, candidates, pending.settled)
                    }
                    else -> null
                }
            }
            candidateSessionIds = if (pendingPublicationStop != null) {
                emptyList()
            } else {
                videoAttemptMutex.withLock {
                    sessionsRequiringReplanReconciliation -= sessionId
                    var stoppedActiveSession = false
                    while (true) {
                        val active = activeVideoAttempt.get()
                        if (active?.sessionId != sessionId) break
                        if (activeVideoAttempt.compareAndSet(active, null)) {
                            emitActiveVideoEvent(active, "stopped")
                            stoppedActiveSession = true
                            break
                        }
                    }
                    if (stoppedActiveSession) {
                        drainStagedCandidateSessionsLocked(protectedSessionIds = setOf(sessionId))
                    } else {
                        drainStagedCandidateSessionsForBaseLocked(
                            baseSessionId = sessionId,
                            protectedSessionIds = setOfNotNull(
                                sessionId,
                                activeVideoAttempt.get()?.sessionId,
                            ),
                        )
                    }
                }
            }
        } finally {
            endDefinitiveStopFence(sessionId)
        }
        if (pendingPublicationStop != null) {
            return try {
                stopSessionAfterOwnershipCleared(
                    sessionId = pendingPublicationStop.first,
                    candidateSessionIds = pendingPublicationStop.second,
                    finalPosition = finalPosition,
                    finalIsPaused = finalIsPaused,
                )
            } finally {
                pendingPublicationStop.third.complete(Unit)
            }
        }
        return stopSessionAfterOwnershipCleared(
            sessionId = sessionId,
            candidateSessionIds = candidateSessionIds,
            finalPosition = finalPosition,
            finalIsPaused = finalIsPaused,
        )
    }

    /**
     * Stops [sessionId] once ownership no longer points at it. A null
     * [sessionId] cleans up only the candidates — used when the server replanned
     * in place and the "replacement" is the session still playing.
     */
    private suspend fun stopSessionAfterOwnershipCleared(
        sessionId: String?,
        candidateSessionIds: List<String>,
        finalPosition: Double? = null,
        finalIsPaused: Boolean? = null,
    ): ApiResult<Unit> {
        val callerContext = currentCoroutineContext()
        var result: ApiResult<Unit>? = null
        var requestedFailure: Throwable? = null
        withContext(NonCancellable) {
            try {
                // Persist the retiring session's final stop sample BEFORE any
                // candidate cleanup network I/O so process death during
                // candidate teardown never drops the viewer's exit position.
                if (sessionId != null &&
                    finalPosition != null &&
                    finalIsPaused != null &&
                    playbackRepository.isSequenced(sessionId)
                ) {
                    runCatching {
                        playbackRepository.journalStopPlayback(
                            sessionId = sessionId,
                            finalPosition = finalPosition,
                            finalIsPaused = finalIsPaused,
                        )
                    }
                }
                stopSessionsRetainingFailures(candidateSessionIds)
                if (sessionId != null) {
                    videoAttemptMutex.withLock {
                        rememberOrphanedSessionLocked(sessionId)
                    }
                    try {
                        result = stopPlaybackClosingRoute(
                            sessionId = sessionId,
                            finalPosition = finalPosition,
                            finalIsPaused = finalIsPaused,
                        )
                        if (result.isStopDischarged()) {
                            videoAttemptMutex.withLock {
                                orphanedSessionIds -= sessionId
                            }
                        }
                    } catch (failure: Throwable) {
                        requestedFailure = failure
                    }
                } else {
                    result = ApiResult.Success(Unit)
                }
            } finally {
                drainOrphanedSessions(
                    protectedSessionIds = setOfNotNull(activeVideoAttempt.get()?.sessionId),
                )
            }
        }
        callerContext.ensureActive()
        requestedFailure?.let { throw it }
        return requireNotNull(result)
    }

    /** Returns the current access token for stream authentication. */
    suspend fun getAccessToken(): String? = tokenManager.getAccessToken()

    /** Returns the server base URL for resolving relative stream URLs. */
    suspend fun getServerUrl(): String = tokenManager.getServerUrl()

}

/**
 * A start or replan answered with the retryable terminal
 * `replacement_required`: a replay of a decision a direct-only device may no
 * longer use. The app starts a new attempt and shows no error.
 */
internal fun ApiResult<PlaybackDecisionResponseV3>.isReplacementRequired(): Boolean {
    val terminal = (this as? ApiResult.Success)?.data?.validateForMedia3() as? PlaybackV3Validation.Terminal ?: return false
    return terminal.reason == PlaybackSessionManager.REPLACEMENT_REQUIRED_REASON && terminal.retryable
}

internal fun ApiResult<*>.isPlaybackSessionMissingError(): Boolean {
    val error = this as? ApiResult.Error ?: return false
    return error.code == 404 &&
        (error.error == "playback_session_not_found" || error.detail == "Playback session not found")
}

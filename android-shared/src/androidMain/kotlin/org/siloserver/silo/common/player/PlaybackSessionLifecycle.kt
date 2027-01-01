package org.siloserver.silo.common.player

import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R
import org.siloserver.silo.common.diagnostics.DiagnosticsPlaybackLogger
import org.siloserver.silo.common.diagnostics.DiagnosticsPlaybackSessionRecording
import org.siloserver.silo.common.diagnostics.DiagnosticsPlaybackSessionRecorder
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.player.PlaybackSessionManager.VideoRollbackResult
import org.siloserver.silo.model.personal.SyncProgressItem
import org.siloserver.silo.model.playback.ClientCodecCapabilities
import org.siloserver.silo.model.playback.ClientPlaybackContext
import org.siloserver.silo.model.playback.PlaybackSessionResponse
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.api.HealthApi
import org.siloserver.silo.repository.PersonalDataRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference

/**
 * Wraps [PlaybackSessionManager] with a unified state machine that handles
 * both 404-session-missing recovery (consolidated from duplicate VM code)
 * and server-outage recovery via `/health` probes with exponential
 * backoff (1s -> 8s, 90s timeout — mirrors iOS `PlayerViewModel`).
 *
 * Phone and TV ViewModels were each open-coding the same 404 recovery flow
 * in `recoverMissingPlaybackSession` / `syncProgressSnapshot`. Both now
 * collapse to a single observer of [state] and [notice].
 *
 * Lifecycle:
 *   adoptActiveSession(params, session) -> Active(session)
 *   reportPosition(...) -> debounced 10s flush via `sessionManager`
 *     - 404 session_not_found  -> sync snapshot, emit [missingSessionEvents]
 *     - NetworkError           -> Reconnecting + health-probe loop
 *   stop() -> Idle (also flushes one final progress snapshot)
 *
 * This class does not start sessions. Under protocol v3 a session is planned
 * by [PlaybackSessionManager.startVideoSessionV3] — which owns the attempt key,
 * the staged-replan machinery, and the publication handshake — and handed here
 * already started, so a second start entry point could only produce a session
 * the manager does not know it owns.
 */
class PlaybackSessionLifecycle(
    private val sessionManager: PlaybackSessionManager,
    private val healthApi: HealthApi,
    private val personalDataRepository: PersonalDataRepository,
    private val scope: CoroutineScope,
    private val playbackSessions: DiagnosticsPlaybackSessionRecorder = DiagnosticsPlaybackSessionRecorder.None,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {

    private val _state = MutableStateFlow<SessionState>(SessionState.Idle)
    val state: StateFlow<SessionState> = _state.asStateFlow()

    private val _notice = MutableStateFlow<PlayerNotice?>(null)
    val notice: StateFlow<PlayerNotice?> = _notice.asStateFlow()

    private val _missingSessionEvents = MutableSharedFlow<MissingSessionRenewal>(extraBufferCapacity = 1)
    val missingSessionEvents: SharedFlow<MissingSessionRenewal> = _missingSessionEvents.asSharedFlow()

    /**
     * Sessions the server ended for good, with why ([PlaybackServerEnd]): an
     * administrator stopped the session while this player could not be told
     * over its control socket, or it stayed paused past the server's limit.
     * The owner leaves playback instead of renewing.
     */
    private val _sessionEndedEvents = MutableSharedFlow<PlaybackSessionEnded>(extraBufferCapacity = 1)
    val sessionEndedEvents: SharedFlow<PlaybackSessionEnded> = _sessionEndedEvents.asSharedFlow()

    /**
     * Mutex protects the small set of mutable transitions we make from
     * different coroutine paths (start, recovery, outage). State transitions
     * still publish through StateFlow which is itself thread-safe — the lock
     * keeps adoptions, outage transitions, rollbacks and stops in order.
     */
    private val mutex = Mutex()

    @Volatile private var lastStartParams: StartParams? = null

    /** A restart must read resume data after this title's final progress flush. */
    fun isCurrentTitle(contentId: String): Boolean = lastStartParams?.contentId == contentId

    /** The playing session's start pinned its file (`allow_alternate_versions: false`). */
    val sessionPinsVersion: Boolean get() = lastStartParams?.allowAlternateVersions == false
    @Volatile private var recoveringFromMissingSession: String? = null
    @Volatile private var flushProgressOnStop: Boolean = true
    @Volatile private var stopActiveSessionOnStop: Boolean = true
    @Volatile private var diagnosticsRecording: DiagnosticsPlaybackSessionRecording =
        DiagnosticsPlaybackSessionRecording.None

    private var reporterJob: Job? = null

    /** Cuts the reporter's wait short; see [reportNow]. */
    private val reportNowRequests = Channel<Unit>(Channel.CONFLATED)
    private val recoveryJobLock = Any()
    private var recoveryJob: Job? = null
    private var outageJob: Job? = null
    private val pendingStopLock = Any()
    private var pendingStopJob: Job? = null

    /** Session [pendingStopJob] is stopping; guarded by `pendingStopLock`. */
    private var pendingStopSessionId: String? = null

    /** The stops of the players that closed, until they end; see [PlaybackTeardownGate.announceStop]. */
    @Volatile
    private var playerStops = emptyList<Job>()

    /**
     * [reportPosition] runs outside the lifecycle mutex. Keep each sample and
     * its owner together so a rollback takes position and pause from the same
     * callback. The full session also lets a restored outage resume its probe.
     */
    private data class SessionProgress(
        val session: PlaybackSessionResponse? = null,
        val position: Double? = null,
        val duration: Double = 0.0,
        /** Content time differs from session time for multipart audio. */
        val persistencePosition: Double? = position,
        val persistenceDuration: Double = duration,
        val isPaused: Boolean = false,
        val sampled: Boolean = false,
    ) {
        fun sharesTimelineWith(other: SessionProgress): Boolean {
            val prior = other.session ?: return false
            val current = session ?: return false
            val before = prior.playbackPlan?.timeline
            val after = current.playbackPlan?.timeline
            // As in PlaybackPlanV3.inPlaceMismatch, a different start point
            // can still describe the same source timeline.
            return prior.sessionId == current.sessionId &&
                prior.mediaFileId == current.mediaFileId &&
                before?.streamOriginSeconds == after?.streamOriginSeconds &&
                before?.timelineOffsetSeconds == after?.timelineOffsetSeconds
        }
    }

    private data class ActiveSessionSnapshot(
        val state: SessionState,
        val progress: SessionProgress,
        val notice: PlayerNotice?,
        val lastStartParams: StartParams?,
        val recoveringFromMissingSession: String?,
        val flushProgressOnStop: Boolean,
        val stopActiveSessionOnStop: Boolean,
        val diagnosticsRecording: DiagnosticsPlaybackSessionRecording,
        val reporterWasActive: Boolean,
    )

    private data class PendingActiveSessionPublication(
        val replacementSessionId: String,
        val predecessor: ActiveSessionSnapshot,
    )

    private var pendingActiveSessionPublication: PendingActiveSessionPublication? = null

    /**
     * The session this lifecycle owns, independent of what it is presenting.
     *
     * [SessionState] carries a session id only while Active, so any guard that
     * reads state alone is blind exactly when it matters. During Reconnecting or
     * Failed a stale deferred stop finds no id, falls through, and cancels the
     * reconnect for a session it has no business touching — the banner vanishes
     * with nothing replacing it and progress reporting for that episode is dead
     * for the rest of playback.
     */
    private val progress = AtomicReference(SessionProgress())
    private val lastAdoptedSessionId: String? get() = progress.get().session?.sessionId

    /**
     * Bumped by every [stop] that actually tears down.
     *
     * The owner plans a session before handing it here, and that planning runs
     * outside this mutex — so between [acquireOwnershipEpoch] and adoption
     * there is a window where [lastAdoptedSessionId] is still null and the
     * ownership guard in [stop] has no id to compare. Compare this instead: an
     * epoch unchanged at adoption time proves no stop ran while the plan was in
     * flight.
     */
    @Volatile
    private var stopEpoch: Long = 0L

    // ---- Public API ---------------------------------------------------------

    /**
     * Hands the lifecycle a session the caller already started. The lifecycle
     * then owns progress reporting, recovery, the final progress flush, and
     * stop.
     */
    suspend fun adoptActiveSession(
        params: StartParams,
        session: PlaybackSessionResponse,
        manageProgress: Boolean = true,
        stopSessionOnStop: Boolean = true,
        deferPublication: Boolean = false,
    ) {
        awaitPendingStop()
        adoptActiveSessionIfCurrent(
            params = params,
            session = session,
            manageProgress = manageProgress,
            stopSessionOnStop = stopSessionOnStop,
            deferPublication = deferPublication,
            isCurrent = { true },
        )
    }

    /**
     * Waits for an older screen's queued teardown before granting ownership to
     * a new external start, then snapshots the epoch under the lifecycle lock.
     */
    suspend fun acquireOwnershipEpoch(): Long {
        awaitPendingStop()
        return mutex.withLock { stopEpoch }
    }

    /**
     * Atomically adopts an already-started session only while its caller still
     * owns the surrounding transaction. The predicate is evaluated inside the
     * lifecycle mutex immediately before any lifecycle state is changed.
     */
    suspend fun adoptActiveSessionIfCurrent(
        params: StartParams,
        session: PlaybackSessionResponse,
        manageProgress: Boolean = true,
        stopSessionOnStop: Boolean = true,
        deferPublication: Boolean = false,
        replanOf: String? = null,
        isCurrent: () -> Boolean,
        expectedMetadataOwnerCurrent: suspend () -> Boolean = { true },
    ): Boolean {
        val diagnosticsRecording = playbackSessions.recording()
        return mutex.withLock {
            val metadataCurrent = expectedMetadataOwnerCurrent()
            currentCoroutineContext().ensureActive()
            if (!metadataCurrent || !isCurrent()) return@withLock false
            val predecessor = if (deferPublication) {
                pendingActiveSessionPublication?.predecessor
                    ?: captureActiveSessionSnapshot()
            } else {
                null
            }
            // When a protocol-v3 replan keeps the server session id, keep its
            // reporter alive as well: cancelling an in-flight Ktor POST can
            // leave the server with a truncated JSON body, and the network
            // wrapper turns that local cancellation into a NetworkError. That
            // briefly pushed a healthy subtitle replan through outage recovery.
            val reuseProgressReporter =
                manageProgress &&
                    lastAdoptedSessionId == session.sessionId &&
                    reporterJob?.isActive == true
            cancelRecoveryJobs()
            if (!reuseProgressReporter) {
                reporterJob?.cancel()
                reporterJob = null
            }
            _notice.value = null
            // Replans can replace the session id. Read preparation under the
            // same lock as confirmation so an earlier confirmation also wins.
            // A fresh start of the same file must not inherit another start.
            val sameSourceReplan = replanOf != null && replanOf == lastAdoptedSessionId &&
                lastStartParams?.contentId == params.contentId && lastStartParams?.fileId == params.fileId
            lastStartParams = if (lastAdoptedSessionId == session.sessionId || sameSourceReplan) {
                params.copy(
                    allowAlternateVersions = params.allowAlternateVersions ?: lastStartParams?.allowAlternateVersions,
                    preparingParty = lastStartParams?.preparingParty == true,
                )
            } else {
                params
            }
            recoveringFromMissingSession = null
            flushProgressOnStop = manageProgress
            stopActiveSessionOnStop = stopSessionOnStop
            this.diagnosticsRecording = diagnosticsRecording
            diagnosticsRecording.record(session.sessionId)
            progress.set(
                SessionProgress(
                    session = session,
                    position = params.startPosition ?: session.position,
                    duration = session.durationSeconds ?: 0.0,
                    isPaused = session.isPaused,
                ),
            )
            _state.value = SessionState.Active(session)
            if (manageProgress && !reuseProgressReporter) {
                startProgressReporter()
            }
            pendingActiveSessionPublication = predecessor?.let {
                PendingActiveSessionPublication(
                    replacementSessionId = session.sessionId,
                    predecessor = it,
                )
            }
            true
        }
    }

    /**
     * Adopts an externally-started session only if no teardown has happened
     * since [expectedOwnershipEpoch] was captured. Rejected or canceled
     * candidates are closed here so the server stream cannot be orphaned.
     */
    suspend fun adoptActiveSessionIfCurrent(
        params: StartParams,
        session: PlaybackSessionResponse,
        manageProgress: Boolean = true,
        stopSessionOnStop: Boolean = true,
        deferPublication: Boolean = false,
        expectedOwnershipEpoch: Long,
        expectedMetadataOwnerCurrent: suspend () -> Boolean = { true },
    ): Boolean = try {
        currentCoroutineContext().ensureActive()
        val adopted = adoptActiveSessionIfCurrent(
            params = params,
            session = session,
            manageProgress = manageProgress,
            stopSessionOnStop = stopSessionOnStop,
            deferPublication = deferPublication,
            isCurrent = { stopEpoch == expectedOwnershipEpoch },
            expectedMetadataOwnerCurrent = expectedMetadataOwnerCurrent,
        )
        if (!adopted) {
            sessionManager.stopSession(session.sessionId)
        }
        adopted
    } catch (cancellation: CancellationException) {
        withContext(NonCancellable) {
            sessionManager.stopSession(session.sessionId)
        }
        throw cancellation
    }

    /**
     * Settles manager and lifecycle publication as one lifecycle-locked
     * transition. The manager callback runs only after exact replacement
     * ownership has been verified, and no lifecycle reset/stop/adoption can
     * enter between manager settlement and the matching lifecycle transition.
     *
     * A false callback result leaves the pending lifecycle publication intact
     * so the caller can retry or choose the opposite settlement.
     */
    suspend fun settlePendingPublicationIfCurrent(
        sessionId: String,
        confirm: Boolean,
        settleManager: suspend () -> Boolean,
    ): Boolean = mutex.withLock {
        val pending = pendingActiveSessionPublication
            ?.takeIf { it.replacementSessionId == sessionId }
            ?: return@withLock false
        if ((_state.value as? SessionState.Active)?.session?.sessionId != sessionId) {
            return@withLock false
        }
        if (!settleManager()) return@withLock false

        if (confirm) {
            pendingActiveSessionPublication = null
        } else {
            restorePredecessor(pending)
        }
        true
    }

    /**
     * A same-session rollback can leave the replacement playing if only its
     * route is live. Keep its session and reporter in that case. A refusal
     * leaves the pending publication intact for a retry.
     */
    suspend fun settlePendingRollbackIfCurrent(
        sessionId: String,
        settleManager: suspend () -> VideoRollbackResult,
    ): VideoRollbackResult = mutex.withLock {
        val pending = pendingActiveSessionPublication
            ?.takeIf { it.replacementSessionId == sessionId && ownsSession(sessionId) }
            ?: return@withLock VideoRollbackResult.NOT_PENDING
        val result = settleManager()
        when (result) {
            VideoRollbackResult.NOT_PENDING -> Unit
            VideoRollbackResult.ROLLED_BACK -> restorePredecessor(pending)
            VideoRollbackResult.COMMIT_RETAINED -> pendingActiveSessionPublication = null
        }
        result
    }

    /**
     * Rolls back whichever deferred replacement is currently pending without
     * requiring the caller to first observe its session id. Exact ownership is
     * resolved under the lifecycle mutex and supplied to [settleManager], so a
     * fresh content load cannot race a stale, caller-cached replacement id.
     *
     * No pending publication is already settled and therefore succeeds. A
     * manager failure leaves the replacement and its predecessor snapshot
     * intact for an exact retry.
     */
    suspend fun rollbackCurrentPendingPublication(
        settleManager: suspend (sessionId: String) -> Boolean,
    ): Boolean = mutex.withLock {
        val pending = pendingActiveSessionPublication ?: return@withLock true
        val sessionId = pending.replacementSessionId
        if ((_state.value as? SessionState.Active)?.session?.sessionId != sessionId) {
            return@withLock false
        }
        if (!settleManager(sessionId)) return@withLock false

        restorePredecessor(pending)
        true
    }

    private fun restorePredecessor(
        pending: PendingActiveSessionPublication,
        restartJobs: Boolean = true,
    ) {
        pendingActiveSessionPublication = null
        cancelRecoveryJobs()
        reporterJob?.cancel()
        reporterJob = null
        restoreActiveSessionSnapshot(pending.predecessor, restartJobs)
    }

    /** May be read by the adoption predicate while it already holds the lifecycle mutex. */
    fun ownsSession(sessionId: String): Boolean = lastAdoptedSessionId == sessionId

    /**
     * Whether this lifecycle still owns [sessionId]: presents it, holds its
     * ownership token, or has it as an unsettled replacement. False after a
     * [stop] that tore it down.
     */
    suspend fun holdsSession(sessionId: String): Boolean = mutex.withLock {
        ownsSession(sessionId) ||
            (_state.value as? SessionState.Active)?.session?.sessionId == sessionId ||
            pendingActiveSessionPublication?.replacementSessionId == sessionId
    }

    /**
     * Restore [sessionId] for the terminal stop while holding [mutex]. The
     * replacement remains ours during an outage. If the manager already
     * settled it, stop a distinct replacement here. An in-place replacement
     * shares the visible session's one stop and final progress sample.
     */
    private suspend fun rollbackStagedOverLocked(sessionId: String) {
        val pending = pendingActiveSessionPublication
            ?.takeIf { it.predecessor.progress.session?.sessionId == sessionId && ownsSession(it.replacementSessionId) }
            ?: return
        val replacement = pending.replacementSessionId
        if (!prepareStagedStop(pending) && replacement != sessionId) {
            withContext(NonCancellable) { sessionManager.stopSession(replacement) }
        }
        restorePredecessor(pending, restartJobs = false)
    }

    private suspend fun prepareStagedStop(pending: PendingActiveSessionPublication): Boolean {
        // stopSession retires both plans for a shared ID. Rolling back in the
        // manager first could reopen a route just as playback ends.
        val prior = pending.predecessor
        if (prior.stopActiveSessionOnStop && prior.progress.session?.sessionId == pending.replacementSessionId) {
            return true
        }
        return sessionManager.rollbackUnpublishedVideoSession(pending.replacementSessionId)
    }

    private fun captureActiveSessionSnapshot(): ActiveSessionSnapshot =
        ActiveSessionSnapshot(
            state = _state.value,
            progress = progress.get(),
            notice = _notice.value,
            lastStartParams = lastStartParams,
            recoveringFromMissingSession = recoveringFromMissingSession,
            flushProgressOnStop = flushProgressOnStop,
            stopActiveSessionOnStop = stopActiveSessionOnStop,
            diagnosticsRecording = diagnosticsRecording,
            reporterWasActive = reporterJob?.isActive == true,
        )

    private fun restoreActiveSessionSnapshot(
        snapshot: ActiveSessionSnapshot,
        restartJobs: Boolean,
    ) {
        // Only a real player callback may supersede the predecessor's sample.
        // Staging seeds progress from the start request, which can be older.
        progress.updateAndGet { staged ->
            if (staged.sampled && staged.sharesTimelineWith(snapshot.progress) &&
                lastStartParams?.contentId == snapshot.lastStartParams?.contentId
            ) {
                staged.copy(session = snapshot.progress.session)
            } else {
                snapshot.progress
            }
        }
        lastStartParams = snapshot.lastStartParams
        recoveringFromMissingSession = snapshot.recoveringFromMissingSession
        flushProgressOnStop = snapshot.flushProgressOnStop
        stopActiveSessionOnStop = snapshot.stopActiveSessionOnStop
        diagnosticsRecording = snapshot.diagnosticsRecording
        _notice.value = snapshot.notice
        _state.value = snapshot.state
        if (!restartJobs) return
        if (snapshot.state is SessionState.Reconnecting) {
            startOutageProbeLocked(snapshot.state)
        }
        if (snapshot.reporterWasActive &&
            (snapshot.state is SessionState.Active || snapshot.state is SessionState.Reconnecting)
        ) {
            startProgressReporter()
        }
    }

    /**
     * Push a position update from the player. Non-suspend — the actual server
     * report happens on the internal 10s debounce loop (see [PROGRESS_REPORT_INTERVAL_MS]).
     */
    fun reportPosition(
        positionSec: Double,
        durationSec: Double,
        isPaused: Boolean,
        /**
         * The session the caller believes produced this sample; null when the
         * caller owns none, as downloaded and local playback do not.
         *
         * These fields are process-global and the reporter loop pairs them with
         * whichever session is current when it next fires — so a final callback
         * from an outgoing player, arriving after the next screen has adopted,
         * would otherwise flush the previous episode's position under the new
         * episode's id. That is the "resume jumped to the last episode's time"
         * shape.
         *
         * Note that null is NOT "skip the check": both exit paths clear the UI
         * session id while player callbacks are still draining, so treating null
         * as permission is exactly the hole this closes. A caller with no
         * session may only write these fields while the lifecycle owns none
         * either.
         */
        expectedSessionId: String?,
        /** Content-level coordinate used by durable resume persistence. */
        persistencePositionSec: Double = positionSec,
        /** Content-level duration paired with [persistencePositionSec]. */
        persistenceDurationSec: Double = durationSec,
    ) {
        progress.updateAndGet { current ->
            if (expectedSessionId != current.session?.sessionId) return@updateAndGet current
            val position = positionSec.takeIf { it.isFinite() && it >= 0 }
            current.copy(
                position = position ?: current.position,
                duration = durationSec.takeIf { it.isFinite() && it > 0 } ?: current.duration,
                persistencePosition = persistencePositionSec.takeIf { it.isFinite() && it >= 0 }
                    ?: current.persistencePosition,
                persistenceDuration = persistenceDurationSec.takeIf { it.isFinite() && it > 0 }
                    ?: current.persistenceDuration,
                isPaused = isPaused,
                sampled = current.sampled || position != null,
            )
        }
    }

    /**
     * Sends the latest [reportPosition] sample now instead of at the next
     * tick, for an app that may not get to run then. The reporter itself sends
     * it, so progress samples stay in order.
     */
    fun reportNow() {
        reportNowRequests.trySend(Unit)
    }

    /**
     * Stops the session this caller believes is playing.
     *
     * This lifecycle is a process-scoped singleton, and teardown is deferred
     * behind settlement work, so a dying screen's stop can land after the next
     * screen has already started and adopted its own session — killing the
     * episode the user just started. Passing the id the caller was playing makes
     * the stop a no-op once ownership has moved on.
     */
    suspend fun stop(expectedSessionId: String? = null): Boolean =
        stopOwnedSession(expectedSessionId, unpublished = false)

    /** Retire a rejected startup adoption without inventing a played progress sample. */
    suspend fun retireUnpublishedSession(sessionId: String): Boolean =
        stopOwnedSession(sessionId, unpublished = true)

    /**
     * A transfer can yield the source only after the native stop reached the server. [sessionId] is the
     * session on screen: a replacement staged over it but not shown yet is rolled back first.
     */
    suspend fun stopForRemote(sessionId: String): Boolean =
        stopOwnedSession(sessionId, unpublished = false, endStaged = true, requireReceipt = true)

    private suspend fun stopOwnedSession(
        expectedSessionId: String?,
        unpublished: Boolean,
        endStaged: Boolean = false,
        requireReceipt: Boolean = false,
    ): Boolean {
        DiagnosticsPlaybackLogger.sessionEvent("session stop requested")
        return mutex.withLock {
            if (expectedSessionId != null) {
                // Keep the lock through the epoch change so no queued start
                // can adopt over the restored session before we stop it.
                if (endStaged) rollbackStagedOverLocked(expectedSessionId)
                // Read the ownership token, not the presented state: a session
                // being reconnected or restarted is still owned, and answering
                // "no id" there let a stale stop cancel a live recovery.
                val activeSessionId =
                    (_state.value as? SessionState.Active)?.session?.sessionId ?: lastAdoptedSessionId
                if ((requireReceipt || unpublished || activeSessionId != null) && activeSessionId != expectedSessionId) {
                    DiagnosticsPlaybackLogger.sessionEvent("session stop skipped, ownership moved")
                    return@withLock false
                }
            }
            // Remote targets the session already on screen. Settle its publication
            // under the same lock, or rollback would discard its stop result and
            // report the predecessor's receipt instead.
            if (requireReceipt) {
                val replacement = pendingActiveSessionPublication?.replacementSessionId
                if (replacement != null) {
                    if (replacement != expectedSessionId || !sessionManager.confirmVideoSessionPublication(replacement)) {
                        return@withLock false
                    }
                    pendingActiveSessionPublication = null
                }
            }
            // Past the ownership guard: this stop is going to tear down, so any
            // start currently in flight must not publish over it.
            stopEpoch++
            cancelRecoveryJobs()
            reporterJob?.cancel()
            reporterJob = null

            val pending = pendingActiveSessionPublication
            if (
                !unpublished && pending != null &&
                ownsSession(pending.replacementSessionId) &&
                prepareStagedStop(pending)
            ) {
                pendingActiveSessionPublication = null
                restoreActiveSessionSnapshot(
                    snapshot = pending.predecessor,
                    restartJobs = false,
                )
            }

            // The adopted id, not the published state's. Reconnecting and
            // Failed carry no session id, so reading it from Active alone meant
            // leaving during an outage — or after the outage timeout gave up —
            // never told the server to stop. The transcode then ran on until it
            // timed out, holding a stream slot the viewer had already walked
            // away from.
            val finalSample = progress.get()
            val sessionId = finalSample.session?.sessionId
            val flushPosition = flushProgressOnStop && lastStartParams?.preparingParty != true
            val sequencedStopWithFinalSample =
                sessionId != null &&
                    stopActiveSessionOnStop &&
                    !unpublished &&
                    flushPosition &&
                    sessionManager.isSequenced(sessionId)
            // Sequenced exits journal the final (position, isPaused) directly
            // into PlaybackStopV2 before any network I/O instead of sending a
            // separate POST /progress that can fail behind an older pending
            // sample during a transient outage. Non-sequenced sessions (and
            // flush-only stops that leave the server session open) keep
            // flushFinalProgress().
            if (!unpublished && flushPosition && !sequencedStopWithFinalSample) {
                flushFinalProgress(finalSample)
            }

            // A failed stop stays in the playback journal, which retries it before the next
            // start; the server expires the session if that never comes.
            var confirmed = false
            if (sessionId != null && stopActiveSessionOnStop) {
                val stopResult = if (sequencedStopWithFinalSample) {
                    sessionManager.stopSession(
                        sessionId = sessionId,
                        finalPosition = finalSample.position,
                        finalIsPaused = finalSample.isPaused,
                    )
                } else {
                    sessionManager.stopSession(sessionId)
                }
                confirmed = sessionId == expectedSessionId && stopResult is ApiResult.Success
                stopUnanswered = stopResult is ApiResult.NetworkError || stopResult is ApiResult.Error && stopResult.code >= 500
                when (stopResult) {
                    is ApiResult.Error -> Log.w(TAG, "stopSession error: ${stopResult.code} ${stopResult.message}")
                    is ApiResult.NetworkError ->
                        Log.w(TAG, "stopSession network error: ${stopResult.exception}")
                    else -> {}
                }
            }
            lastStartParams = null
            progress.set(SessionProgress())
            recoveringFromMissingSession = null
            flushProgressOnStop = true
            stopActiveSessionOnStop = true
            pendingActiveSessionPublication = null
            _notice.value = null
            _state.value = SessionState.Idle
            DiagnosticsPlaybackLogger.sessionEvent("session stopped")
            !requireReceipt || confirmed
        }
    }

    /**
     * Retires a terminal playback attempt, then rechecks screen ownership.
     *
     * [stop] cancels the reporter without joining it, so a report may still be
     * in flight here. It clears `lastAdoptedSessionId` under [mutex] first, and
     * [ownsProgressReply] then discards any late reply. Phone and TV must share
     * this terminal-first ordering so a stale progress tick cannot renew the
     * retired server session.
     */
    suspend fun stopTerminalSessionIfCurrent(
        expectedSessionId: String,
        isCurrent: () -> Boolean,
        /**
         * For a screen's own Direct stop or restart, roll back any replacement
         * staged over [expectedSessionId] and stop the visible session under
         * the same lock.
         */
        endStaged: Boolean = false,
    ): Boolean {
        stopOwnedSession(expectedSessionId, unpublished = false, endStaged = endStaged)
        currentCoroutineContext().ensureActive()
        return isCurrent()
    }

    /**
     * Fire-and-forget [stop] for teardown paths that must not block. [stop]
     * performs up to two HTTP round-trips (final progress sync + stopSession),
     * so awaiting it with `runBlocking` from `ViewModel.onCleared` freezes the
     * main thread for the full network timeout — an ANR on a slow link. The
     * lifecycle's own singleton scope outlives any ViewModel, and
     * [NonCancellable] keeps the stop running even if that scope is torn down.
     * Returns the job that runs it.
     */
    fun stopAsync(expectedSessionId: String? = null): Job {
        val job = synchronized(pendingStopLock) {
            // Coalesce onto an in-flight stop only when it targets the same
            // session. Across different sessions the older job carries the older
            // id and no-ops once ownership has moved, so reusing it would
            // silently drop the newer stop and leave that session running.
            pendingStopJob
                ?.takeUnless { it.isCompleted }
                ?.takeIf { pendingStopSessionId == expectedSessionId }
                ?: scope.launch(
                    context = NonCancellable + Dispatchers.IO,
                    start = CoroutineStart.LAZY,
                ) {
                    // This scope has a SupervisorJob but no
                    // CoroutineExceptionHandler, and nothing joins this job for
                    // its result, so an unexpected throw from stop() would
                    // escape as an uncaught coroutine exception and take the
                    // process down. Teardown failing is not worth a crash: the
                    // server session expires on its own timeout.
                    try {
                        stop(expectedSessionId)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (t: Throwable) {
                        Log.w(TAG, "async stop failed for $expectedSessionId", t)
                    }
                }.also {
                    pendingStopJob = it
                    pendingStopSessionId = expectedSessionId
                }
        }
        job.invokeOnCompletion {
            synchronized(pendingStopLock) {
                if (pendingStopJob === job) {
                    pendingStopJob = null
                    pendingStopSessionId = null
                }
            }
        }
        job.start()
        return job
    }

    /**
     * Waits for a queued [stopAsync] teardown (final progress + stopSession)
     * to finish. Callers that revoke the credentials those requests ride on
     * must await this first, or the teardown lands as a 401.
     */
    suspend fun awaitPendingStop() {
        val job = synchronized(pendingStopLock) { pendingStopJob } ?: return
        job.join()
    }

    /** The last stop never got to the server, which may go on counting the session's stream until it expires. */
    @Volatile
    var stopUnanswered = false
        private set

    @Synchronized
    internal fun expectPlayerStop(stop: Job) {
        playerStops = playerStops.filter { it.isActive } + stop
    }

    /**
     * Waits until every closing player's stop has reached the server or failed.
     * False when none was under way, so a read made before this call already
     * had it.
     */
    suspend fun awaitPlayerExit(): Boolean {
        val stops = playerStops.filter { it.isActive }.ifEmpty { return false }
        stops.joinAll()
        return true
    }

    /** As [awaitPendingStop], also for a player that closed and has yet to ask for its stop. */
    suspend fun awaitStops() {
        awaitPlayerExit()
        awaitPendingStop()
    }

    // ---- Internal: progress reporter ----------------------------------------

    /** A canceled preparation never writes progress, including the stop payload. */
    suspend fun confirmPartyPlayback(sessionId: String, stillMounted: () -> Boolean = { true }): Boolean = mutex.withLock {
        if (lastAdoptedSessionId != sessionId || !stillMounted()) return@withLock false
        lastStartParams = lastStartParams?.copy(preparingParty = false)
        // A subtitle replan can roll back the tracks, but the same session
        // has already started. Preserve that fact in its rollback snapshot.
        val pending = pendingActiveSessionPublication
        val prior = pending?.predecessor
        if (prior?.progress?.session?.sessionId == sessionId && prior.lastStartParams?.preparingParty == true) {
            pendingActiveSessionPublication = pending.copy(
                predecessor = prior.copy(lastStartParams = prior.lastStartParams.copy(preparingParty = false)),
            )
        }
        true
    }

    private fun startProgressReporter() {
        reporterJob?.cancel()
        // One left from a session that is gone has nothing to send.
        reportNowRequests.tryReceive()
        reporterJob = scope.launch {
            var sequencedFailures = 0
            while (isActive) {
                withTimeoutOrNull(PROGRESS_REPORT_INTERVAL_MS) { reportNowRequests.receive() }
                val sess = (_state.value as? SessionState.Active)?.session ?: continue
                // The server lost it, and its replacement is on the way.
                if (recoveringFromMissingSession == sess.sessionId) continue
                if (lastStartParams?.preparingParty == true) continue
                val sample = progress.get().takeIf { it.session?.sessionId == sess.sessionId } ?: continue
                val pos = sample.position ?: continue
                val result = sessionManager.reportProgress(
                    sessionId = sess.sessionId,
                    position = pos,
                    isPaused = sample.isPaused,
                )
                // The API wrapper represents CancellationException as a
                // NetworkError. Never interpret cancellation of this reporter
                // itself as evidence that the server is offline.
                if (!currentCoroutineContext().isActive) continue
                // Re-check ownership AFTER the call. Cancelling this job is not
                // enough to stop what follows: the network wrapper catches
                // cancellation and hands back a NetworkError, so a reporter
                // belonging to the previous episode carries on and acts on a
                // reply about a session nobody is watching any more.
                //
                // Everything below reacts to that reply by rewriting shared
                // state — publishing Reconnecting, restoring Active, or
                // starting a replacement session from the CURRENT start
                // params. Left unguarded, a late answer about episode A does
                // all of that to episode B.
                if (!ownsProgressReply(sess.sessionId)) continue
                // Before the sequenced branch: an ended session must leave,
                // never turn into "progress pending" or a renewal.
                val serverEnd = result.playbackServerEnd()
                if (serverEnd != null) {
                    Log.i(TAG, "reportProgress: the server ended this session ($serverEnd); leaving playback")
                    // Worded to survive the hosted scanner, which withholds a
                    // message where "server" precedes a host-like token.
                    DiagnosticsPlaybackLogger.sessionEvent("session ended remotely (http 410 ${serverEnd.problemCode})")
                    _sessionEndedEvents.tryEmit(PlaybackSessionEnded(sess.sessionId, serverEnd))
                    continue
                }
                val isSequenced = sessionManager.isSequenced(sess.sessionId)
                // Before the sequenced branch: a 404 session-missing response means
                // the server evicted the session (e.g. restart or expiry) and must
                // renew rather than warn "progress pending" forever.
                if (isPlaybackSessionMissing(result, sequenced = isSequenced)) {
                    sequencedFailures = 0
                    handleSessionMissing(sess.sessionId)
                    continue
                }
                if (isSequenced) {
                    // The journal resends the pending sample on the next tick,
                    // so one failed tick loses nothing. Warn only once failures
                    // persist, not on a single transient one.
                    if (result !is ApiResult.Success) {
                        sequencedFailures++
                        Log.w(TAG, "sequenced reportProgress failed ($sequencedFailures): $result")
                        if (sequencedFailures >= SEQUENCED_PROGRESS_WARNING_FAILURES) {
                            _notice.value = PlayerNotice(
                                PROGRESS_PENDING_MESSAGE,
                                NoticeTone.Warning,
                                messageRes = R.string.player_notice_progressPending,
                            )
                        }
                    } else {
                        sequencedFailures = 0
                        _notice.value = null
                    }
                    continue
                }
                when {
                    result is ApiResult.NetworkError -> {
                        Log.w(TAG, "reportProgress network error: ${result.exception}")
                        beginOutageRecovery(sess)
                    }
                    result is ApiResult.Error -> {
                        Log.w(TAG, "reportProgress error: ${result.code} ${result.message}")
                        if (result.code.isGatewayOrTunnelFailureStatus()) {
                            beginOutageRecovery(sess)
                        }
                    }
                    else -> {}
                }
            }
        }
    }

    /**
     * Whether a progress reply still concerns the session on screen.
     *
     * Compared against the adopted id rather than the published state, because
     * the states this guards against — Reconnecting and Failed — carry no
     * session id of their own, and a reply arriving during one of them is
     * exactly the case that must not act.
     */
    private fun ownsProgressReply(sessionId: String): Boolean =
        lastAdoptedSessionId == sessionId

    // ---- Internal: 404 session-missing recovery -----------------------------

    /**
     * The session vanished server-side (404). Renewal is the owner's job: only
     * the ViewModel that planned this session can replan it through
     * [PlaybackSessionManager.startVideoSessionV3] and re-adopt the result, so
     * the lifecycle hands it over, and the old session is never stopped: see
     * [PlaybackSessionManager.dropLostSession].
     *
     * A sequenced session needs no write of its own here. The server saved the
     * place with every report it accepted. Any other one gets its snapshot
     * before the event, because the owner's replan can fail — and if it does,
     * that write is all that stands between the user and losing their place.
     */
    private fun handleSessionMissing(staleSessionId: String) {
        // Debounce: a flurry of 404s should only trigger one renewal.
        val params = lastStartParams ?: return
        val sample = progress.get().takeIf { it.session?.sessionId == staleSessionId } ?: return
        val resumePosition = sample.position ?: params.startPosition ?: 0.0
        val persistencePosition = sample.persistencePosition ?: resumePosition
        val persistenceDuration = sample.persistenceDuration.takeIf { it > 0.0 }
            ?: sample.duration
        val job = synchronized(recoveryJobLock) {
            if (recoveringFromMissingSession == staleSessionId) return
            recoveringFromMissingSession = staleSessionId
            recoveryJob?.cancel()
            scope.launch(start = CoroutineStart.LAZY) {
                if (!ownsProgressReply(staleSessionId)) return@launch
                if (sessionManager.isSequenced(staleSessionId)) {
                    val dropped = sessionManager.dropLostSession(staleSessionId)
                    if (dropped !is ApiResult.Success) Log.w(TAG, "the lost session stays in the journal: $dropped")
                } else if (params.writesProgress) {
                    syncProgressSnapshot(
                        contentId = params.contentId,
                        position = persistencePosition,
                        duration = persistenceDuration,
                    )
                }
                if (!ownsProgressReply(staleSessionId)) return@launch
                _missingSessionEvents.emit(
                    MissingSessionRenewal(
                        staleSessionId = staleSessionId,
                        positionSeconds = resumePosition,
                        startParams = params,
                    ),
                )
            }.also { recoveryJob = it }
        }
        DiagnosticsPlaybackLogger.sessionEvent("session missing")
        job.invokeOnCompletion {
            synchronized(recoveryJobLock) {
                if (recoveryJob === job) recoveryJob = null
            }
        }
        job.start()
    }

    /**
     * Whether [result] failed because the server no longer has [sessionId],
     * the session this lifecycle owns. Once that is known, every request for
     * it fails for this reason, whatever its own answer says.
     */
    fun isSessionMissing(sessionId: String, result: ApiResult<*>): Boolean =
        ownsSession(sessionId) && (
            recoveringFromMissingSession == sessionId ||
                isPlaybackSessionMissing(result, sequenced = sessionManager.isSequenced(sessionId))
            )

    /**
     * Renews [sessionId], which a recovery request found missing before the
     * progress report did ([isSessionMissing]), through the same
     * [missingSessionEvents].
     */
    fun renewMissingSession(sessionId: String) = handleSessionMissing(sessionId)

    // ---- Internal: server-outage recovery -----------------------------------

    private suspend fun beginOutageRecovery(currentSession: PlaybackSessionResponse) {
        mutex.withLock {
            // The progress reply may have waited behind a stop or replan.
            if (_state.value !is SessionState.Active || !ownsSession(currentSession.sessionId)) return
            val reconnecting = SessionState.Reconnecting(deadlineEpochMs = nowMs() + OUTAGE_TIMEOUT_MS)
            _state.value = reconnecting
            DiagnosticsPlaybackLogger.sessionEvent("session reconnecting")
            _notice.value = PlayerNotice(
                message = OUTAGE_RECONNECT_MESSAGE,
                tone = NoticeTone.Warning,
                expiresAtEpochMs = reconnecting.deadlineEpochMs,
                messageRes = R.string.player_notice_reconnecting,
            )
            startOutageProbeLocked(reconnecting)
        }
    }

    /** A rollback resumes the interrupted outage within its original deadline. */
    private fun startOutageProbeLocked(reconnecting: SessionState.Reconnecting) {
        val session = checkNotNull(progress.get().session)
        outageJob = scope.launch {
            val remaining = (reconnecting.deadlineEpochMs - nowMs()).coerceIn(0L, OUTAGE_TIMEOUT_MS)
            val recovered = withTimeoutOrNull(remaining) {
                var delayMs = OUTAGE_INITIAL_DELAY_MS
                while (isActive) {
                    delay(delayMs)
                    // Only a decoded health payload is authoritative. A proxy
                    // can return an HTML 200 while the origin is down.
                    if (healthApi.checkHealth() is ApiResult.Success) return@withTimeoutOrNull true
                    delayMs = (delayMs * 2).coerceAtMost(OUTAGE_MAX_DELAY_MS)
                }
                false
            } == true
            // A late reply must not revive a stopped or superseded session,
            // including an earlier probe for this very same restored session.
            mutex.withLock {
                currentCoroutineContext().ensureActive()
                if (_state.value != reconnecting || !ownsSession(session.sessionId)) return@withLock
                outageJob = null
                if (recovered) {
                    Log.i(TAG, "Health probe succeeded; resuming playback session")
                    DiagnosticsPlaybackLogger.sessionEvent("session reconnected")
                    diagnosticsRecording.record(session.sessionId)
                    _state.value = SessionState.Active(session)
                    _notice.value = null
                } else {
                    Log.w(TAG, "Outage recovery exhausted for playback session")
                    DiagnosticsPlaybackLogger.sessionEvent("session reconnect failed")
                    _state.value = SessionState.Failed(OUTAGE_TIMEOUT_MESSAGE, R.string.player_error_serverTimedOut)
                    _notice.value = PlayerNotice(
                        message = OUTAGE_TIMEOUT_MESSAGE,
                        tone = NoticeTone.Warning,
                        expiresAtEpochMs = null,
                        messageRes = R.string.player_error_serverTimedOut,
                    )
                }
            }
        }
    }

    // ---- Internal: snapshot & helpers ---------------------------------------

    private suspend fun syncProgressSnapshot(
        contentId: String,
        position: Double?,
        duration: Double,
    ) {
        if (contentId.isBlank() || position == null || !position.isFinite() || position < 0) return
        val safeDuration = if (duration.isFinite() && duration > 0) duration else 0.0
        val result = personalDataRepository.syncProgress(
            listOf(
                SyncProgressItem(
                    mediaItemId = contentId,
                    position = position,
                    duration = safeDuration,
                    forceOverwrite = true,
                ),
            ),
        )
        when (result) {
            is ApiResult.Success -> Unit
            is ApiResult.Error -> Log.w(TAG, "syncProgress failed: ${result.code} ${result.message}")
            is ApiResult.NetworkError -> Log.w(TAG, "syncProgress network error: ${result.exception}")
        }
    }

    private suspend fun flushFinalProgress(sample: SessionProgress) {
        val sessionId = sample.session?.sessionId
        if (sessionId != null && sessionManager.isSequenced(sessionId)) {
            val position = sample.position ?: return
            sessionManager.reportProgress(sessionId, position, sample.isPaused)
            return
        }
        val params = lastStartParams ?: return
        if (!params.writesProgress) return
        syncProgressSnapshot(
            contentId = params.contentId,
            position = sample.persistencePosition ?: sample.position,
            duration = sample.persistenceDuration.takeIf { it > 0.0 } ?: sample.duration,
        )
    }

    private fun cancelRecoveryJobs() {
        synchronized(recoveryJobLock) {
            recoveryJob?.cancel()
            recoveryJob = null
        }
        outageJob?.cancel()
        outageJob = null
    }

    private fun isPlaybackSessionMissing(
        result: ApiResult<*>,
        sequenced: Boolean = false,
    ): Boolean {
        val error = result as? ApiResult.Error ?: return false
        return error.code == 404 && (
            error.error == "playback_session_not_found" ||
                error.detail == "Playback session not found" ||
                (sequenced && error.error == "not_found")
            )
    }

    companion object {
        private const val TAG = "PlaybackSessionLifecycle"

        // Mirrors PROGRESS_REPORT_INTERVAL_MS in PlayerViewModel / TvPlayerViewModel.
        const val PROGRESS_REPORT_INTERVAL_MS: Long = 10_000L

        /** Consecutive failed sequenced progress ticks (~30 s) before warning. */
        const val SEQUENCED_PROGRESS_WARNING_FAILURES: Int = 3

        // Mirrors iOS `serverOutageRecovery*` constants in PlayerViewModel.swift.
        const val OUTAGE_INITIAL_DELAY_MS: Long = 1_000L
        const val OUTAGE_MAX_DELAY_MS: Long = 8_000L
        const val OUTAGE_TIMEOUT_MS: Long = 90_000L

        /** English of [R.string.player_notice_progressPending], kept for logs and tests. */
        const val PROGRESS_PENDING_MESSAGE: String =
            "Playback progress is pending. The current session will not be replaced."

        /** English of [R.string.player_notice_reconnecting], kept for logs and tests. */
        const val OUTAGE_RECONNECT_MESSAGE: String =
            "Reconnecting. Playback will resume automatically."
        /** English of [R.string.player_error_serverTimedOut], kept for logs and tests. */
        const val OUTAGE_TIMEOUT_MESSAGE: String =
            "The server did not come back online in time."
    }
}

internal fun Int.isGatewayOrTunnelFailureStatus(): Boolean =
    this == 502 || this == 503 || this == 504 || this in 520..527 || this == 530

// ---- Public types ----------------------------------------------------------

/**
 * State of the playback session lifecycle.
 *
 * There is no Loading state: this lifecycle is handed sessions that are already
 * planned and started, so it is never the thing waiting on the server.
 */
sealed interface SessionState {
    data object Idle : SessionState
    data class Active(val session: PlaybackSessionResponse) : SessionState
    data class Reconnecting(
        val deadlineEpochMs: Long,
        val tone: NoticeTone = NoticeTone.Warning,
    ) : SessionState
    /**
     * [message] is the English (or server) text, kept for logs and comparisons;
     * when [messageRes] is set, the UI shows that catalog string instead.
     */
    data class Failed(
        val message: String,
        @StringRes val messageRes: Int? = null,
    ) : SessionState
}

/** Severity / styling tone for a [PlayerNotice]. */
enum class NoticeTone { Info, Warning }

/**
 * UI surface for transient player banners. `null` from the [PlaybackSessionLifecycle.notice]
 * StateFlow means "show nothing".
 *
 * [message] is the text as built (already translated when a composable built
 * it, English when this lifecycle did). When [messageRes] is set, show that
 * catalog string instead: read the text through [text], not [message].
 */
data class PlayerNotice(
    val message: String,
    val tone: NoticeTone,
    val expiresAtEpochMs: Long? = null,
    @StringRes val messageRes: Int? = null,
)

/** The text to show for this notice: the catalog string when there is one, else [PlayerNotice.message]. */
@Composable
fun PlayerNotice.text(): String = messageRes?.let { stringResource(it) } ?: message

/** The text to show for a failed session: the catalog string when there is one, else the message. */
@Composable
fun SessionState.Failed.text(): String = messageRes?.let { stringResource(it) } ?: message

/**
 * Durable inputs for renewing a server-side session that disappeared.
 *
 * Media3 may publish an empty track snapshot while it is failing, so renewal
 * must not reconstruct the viewer's audio/subtitle choices from live player
 * tracks. [PlaybackSessionLifecycle] captures these parameters at adoption and
 * returns the exact snapshot with the last reported source position.
 */
data class MissingSessionRenewal(
    val staleSessionId: String,
    val positionSeconds: Double,
    val startParams: StartParams,
)

/**
 * The shape of the session [PlaybackSessionLifecycle] is presenting. Captured
 * on adoption so a 404-session-missing event can hand its owner back the exact
 * content, version, route and track intent to renew.
 */
data class StartParams(
    val contentId: String,
    val fileId: Int,
    val capabilities: ClientCodecCapabilities,
    val audioTrackIndex: Int? = null,
    val subtitleTrackIndex: Int? = null,
    val qualityPreference: String? = null,
    val startPosition: Double? = null,
    val clientPlaybackContext: ClientPlaybackContext,
    /**
     * False pins the file: a Watch Party start or a version the viewer chose.
     * Renewals must keep it; a same-session adoption without it keeps the
     * session's.
     */
    val allowAlternateVersions: Boolean? = null,
    /**
     * False for a Live TV channel play, which never writes where a title
     * resumes. The session's own progress reports are not affected.
     */
    val writesProgress: Boolean = true,
    val preparingParty: Boolean = false,
)

/**
 * Why the server ended a playback session for good. Each is a 410 problem
 * [problemCode] that progress and replans answer once the session is over;
 * renewing would undo the stop.
 */
enum class PlaybackServerEnd(val problemCode: String) {
    /** An administrator stopped a player that could not be told directly. */
    ADMIN("playback_session_ended"),

    /**
     * The session stayed paused past the server's limit. Only an attempt that
     * advertised `paused_timeout_v1` gets this answer; others get [ADMIN]'s.
     */
    PAUSED_TIMEOUT("playback_session_paused_timeout"),
    ;

    /** The notice the player shows as it leaves. */
    val exitNotice: UiText
        get() = when (this) {
            ADMIN -> UiText.Res(R.string.player_notice_adminEnded)
            PAUSED_TIMEOUT -> UiText.Res(R.string.player_notice_pausedTimeout)
        }
}

/** A session [PlaybackSessionLifecycle] learned the server ended, and why. */
data class PlaybackSessionEnded(val sessionId: String, val end: PlaybackServerEnd)

/** Why the server ended the playback session for good, or null when this answer does not say it did. */
fun ApiResult<*>.playbackServerEnd(): PlaybackServerEnd? =
    (this as? ApiResult.Error)?.takeIf { it.code == 410 }
        ?.let { error -> PlaybackServerEnd.entries.firstOrNull { it.problemCode == error.error } }

/** Whether the server ended the playback session for good ([playbackServerEnd]). */
fun ApiResult<*>.isPlaybackSessionEnded(): Boolean = playbackServerEnd() != null

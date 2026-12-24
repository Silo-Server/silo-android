package org.siloserver.silo.common.data.sync

import android.util.Log
import androidx.room.withTransaction
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.common.data.db.entity.DirtyOperationEntity
import org.siloserver.silo.model.ebook.SaveEbookProgressRequest
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.model.request.RequestMutationFailure
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.CleartextOriginNotApprovedException
import org.siloserver.silo.network.SiloAuthUnavailableException
import org.siloserver.silo.network.api.DownloadProgressReceipt
import org.siloserver.silo.network.api.EbookReaderApi
import org.siloserver.silo.network.api.MAX_CLOCK_SKEW_MS
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.network.api.ProgressSince
import org.siloserver.silo.repository.port.WriteOutcome
import org.siloserver.silo.repository.port.toWriteOutcome
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Drains typed membership writes, ebook progress, and download playback
 * progress (v2 `SET_POSITION`). Legacy personal-data rows remain unchanged and unsent.
 */
class SyncEngine(
    private val db: SiloDatabase,
    private val personalDataApi: PersonalDataApi,
    private val ebookReaderApi: EbookReaderApi,
    private val snapshotProvider: suspend () -> AuthScopeSnapshot?,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val batchLimit: Int = 50,
    private val memberships: org.siloserver.silo.repository.port.MembershipPort? = null,
    private val ebookAuthorities: org.siloserver.silo.network.DurableLoginAuthorityProvider? = null,
) {
    private val dao = db.dirtyOperationDao()
    private val contentDao = db.contentItemStateDao()
    private val userStateDao = db.userItemStateDao()

    /** The server this device's clock was last found to agree with. */
    @Volatile
    private var clockAgreesWithServerId: String? = null

    /** When the last place the server took from here was played, by title. What it holds from up to then is no news. */
    private val lastTakenAtMs = ConcurrentHashMap<String, Long>()

    data class DrainResult(
        val synced: Int = 0,
        val dropped: Int = 0,
        val retriable: Int = 0,
        val remaining: Int = 0,
    ) {
        /**
         * True while any op for the drained scope is still queued (failed-and-
         * backing-off or not-yet-processed). The worker reschedules on this so a
         * clean partial batch or a backoff row can never strand the outbox.
         */
        val hasPendingWork: Boolean get() = remaining > 0
    }

    /**
     * Drain all currently-due ops for the active scope, pinning every send to the
     * captured snapshot. Loops over batches so a backlog larger than [batchLimit]
     * fully drains in one run.
     *
     * Only the snapshot's own account's rows are drained, and the snapshot names
     * that account ([AuthScopeSnapshot.accountId]), so every replay is sent with
     * the credentials of the account that recorded it. Two accounts on one
     * server can share a profile id, so server + profile alone would replay one
     * account's writes as the other.
     */
    suspend fun drainOnce(): DrainResult {
        memberships?.dispatch(batchLimit.coerceAtMost(100))
        val scope = snapshotProvider() ?: return DrainResult()
        val serverId = scope.serverId
        // Ops are always enqueued with a profile; no profile → nothing to drain.
        val profileId = scope.profileId ?: return DrainResult()
        // A scope with no saved account (a temporary overlay) recorded under ''.
        val accountId = scope.accountId.orEmpty()

        // Reclaim crash-stranded in-flight rows before claiming new work. A download
        // position goes back to pending too: resending its event is safe.
        dao.deleteSupersededInFlight(serverId, accountId, profileId)
        dao.resetInFlightToPending(serverId, accountId, profileId)

        var synced = 0
        var dropped = 0
        var retriable = 0

        var batches = 0
        while (batches++ < MAX_BATCHES) {
            val nowMs = now()
            // The DAO selects only due target heads and applies its older-sibling
            // anti-join before LIMIT. This preserves per-item FIFO even when the
            // backing-off predecessor lies outside the current SQL page.
            val batch = dao.dueTargetHeads(serverId, accountId, profileId, nowMs, batchLimit)
            if (batch.isEmpty()) break

            for (op in batch) {
                if (ebookAuthorities != null && op.opKind == OutboxOperation.SET_EBOOK_PROGRESS) {
                    val payload = runCatching { OutboxOperation.decodeEbookProgressPayload(op.payloadJson) }.getOrNull()
                    val authority = ebookAuthorities.snapshotDurableLoginAuthority()
                    if (authority == null || !authority.scope.isSameIdentityAs(scope))
                        return DrainResult(synced, dropped, retriable + 1,
                            dao.runnableLegacyCountForScope(serverId, accountId, profileId) + (memberships?.readyCount() ?: 0))
                    if (op.opVersion < 2 || payload?.updatedAt == null || payload.loginId != authority.loginId ||
                        payload.origin != scope.serverUrl) {
                        dao.quarantineEbookProgress(op.id)
                        continue
                    }
                }
                if (dao.claim(op.id) != 1) continue // lost the claim; skip

                val outcome = try {
                    dispatch(op, scope)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    // A malformed payload (rows predating input validation, or
                    // written by another code path) must not rethrow: the
                    // worker would retry forever and every other op for the
                    // scope would never drain again. Treat it as a terminal
                    // rejection — drop the op and revert its projection.
                    android.util.Log.w("SyncEngine", "op ${op.id} (${op.opKind}) failed to dispatch; dropping", t)
                    WriteOutcome.TERMINAL
                }
                when (outcome) {
                    WriteOutcome.SYNCED -> {
                        if (op.opKind == OutboxOperation.SET_POSITION) settleDownloadProgress(op, accepted = true) else dao.deleteById(op.id)
                        synced++
                    }
                    WriteOutcome.TERMINAL -> if (op.opKind == OutboxOperation.SET_POSITION) {
                        settleDownloadProgress(op, accepted = false)
                        dropped++
                    } else {
                        // A stale in-flight op must not roll back a newer pending
                        // intent with the same key. Otherwise revert both its
                        // optimistic content field and any resume rows it cleared.
                        if (dao.countNewerPending(op.coalesceKey, op.id) == 0) {
                            contentDao.revertForTerminalOp(op)
                            userStateDao.restorePlaybackProgressForTerminalOp(op)
                        }
                        dao.deleteById(op.id)
                        dropped++
                    }
                    WriteOutcome.RETRIABLE -> {
                        val superseded = dao.supersedeOrRecordFailure(
                            id = op.id,
                            coalesceKey = op.coalesceKey,
                            nowMs = now(),
                            nextAttemptAtMs = now() + backoffMs(op.attemptCount),
                            error = WriteOutcome.RETRIABLE.name,
                        )
                        if (superseded) {
                            dropped++
                        } else {
                            retriable++
                        }
                    }
                }
            }
        }

        // Count remaining for the scope we just drained AND, if the user switched
        // mid-drain, for whatever scope is active NOW (re-snapshot). Counting only
        // the end scope stranded the drained scope's queued work on a switch: the
        // worker saw remaining=0, reported success and ended the retry chain.
        // OutboxSyncStarter now also triggers on a profile change, so a switch is
        // no longer silent, but this stays the in-drain defence — the switch can
        // land between the drain and the count. Including the end scope covers an
        // activation enqueue dropped by ExistingWorkPolicy.KEEP while this worker
        // was running.
        var remaining = dao.runnableLegacyCountForScope(serverId, accountId, profileId)
        val endScope = snapshotProvider()
        val endProfileId = endScope?.profileId
        val endAccountId = endScope?.accountId.orEmpty()
        if (endScope != null && endProfileId != null &&
            (endScope.serverId != serverId || endAccountId != accountId || endProfileId != profileId)
        ) {
            remaining += dao.runnableLegacyCountForScope(endScope.serverId, endAccountId, endProfileId)
        }

        remaining += memberships?.readyCount() ?: 0
        return DrainResult(
            synced = synced,
            dropped = dropped,
            retriable = retriable,
            remaining = remaining,
        )
    }

    private suspend fun dispatch(op: DirtyOperationEntity, scope: AuthScopeSnapshot): WriteOutcome {
        if (op.opKind == OutboxOperation.SET_POSITION && op.opVersion >= 2) return dispatchDownloadProgress(op, scope)
        check(op.opKind == OutboxOperation.SET_EBOOK_PROGRESS) { "Legacy personal-data intents must remain held" }
        return dispatchEbookProgress(op, op.targetContentId, scope)
    }

    /** One queued download position, sent with the time it was played. */
    private suspend fun dispatchDownloadProgress(op: DirtyOperationEntity, scope: AuthScopeSnapshot): WriteOutcome {
        val (position, duration) = OutboxOperation.decodePositionPayload(op.payloadJson)
        val title = "${op.serverId}|${op.accountId}|${op.profileId}|${op.targetContentId}"
        val unseen = OutboxOperation.decodeUnseen(op.payloadJson)?.let { maxOf(it.first, lastTakenAtMs[title] ?: 0L)..it.last }
        if (unseen != null && !unseen.isEmpty()) {
            when (val server = personalDataApi.progressSince(op.targetContentId, unseen.first, scope)) {
                is ApiResult.Success -> if (server.data.hasFurtherPlace(position, unseen)) return WriteOutcome.TERMINAL
                is ApiResult.NetworkError -> return WriteOutcome.RETRIABLE
                // Without an answer to compare with, the newest listening or watching counts, as for any other run.
                is ApiResult.Error -> if (server.code >= 500) return WriteOutcome.RETRIABLE
            }
        }
        val result = personalDataApi.syncDownloadProgress(
            scope = scope,
            contentId = op.targetContentId,
            positionSeconds = position,
            durationSeconds = duration,
            updatedAt = java.time.Instant.ofEpochMilli(eventTimeMs(op, scope)).toString(),
        )
        return when {
            result is ApiResult.Success -> when (result.data) {
                DownloadProgressReceipt.ACCEPTED -> {
                    lastTakenAtMs[title] = op.createdAtMs
                    WriteOutcome.SYNCED
                }
                DownloadProgressReceipt.NOT_FOUND -> WriteOutcome.TERMINAL
                DownloadProgressReceipt.RETRY -> WriteOutcome.RETRIABLE
            }
            // A request the server can never accept is dropped.
            result is ApiResult.Error && result.code in FINAL_PROGRESS_REFUSALS -> WriteOutcome.TERMINAL
            // Everything else is sent again, including a send that may already have
            // been applied (a timeout, a reset, an unreadable answer): the server
            // merges on updated_at with strict newer-wins, so resending the same
            // event changes nothing (see eventTimeMs for a clock that is wrong).
            // Settling on doubt instead would delete positions the server never
            // received.
            else -> {
                // It may have arrived, so it no longer beats the server's answer at
                // start; newer progress from another device would win. Offline it
                // stays the resume point.
                if (mayHaveArrived(result)) {
                    // A local failure here must not turn the op terminal: it stays queued.
                    try {
                        markProgressSent(op)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "op ${op.id}: couldn't mark its position sent", e)
                    }
                }
                WriteOutcome.RETRIABLE
            }
        }
    }

    /** The server got a place past [position], or the end, while the run that reached [position] couldn't know of it. */
    private fun ProgressSince.hasFurtherPlace(position: Double, unseen: LongRange): Boolean {
        val saved = record?.takeIf { clocksAgree && it.savedAtSecond * 1000 > unseen.first && it.savedAtSecond * 1000 <= unseen.last } ?: return false
        return saved.completed || saved.positionSeconds > position
    }

    /**
     * When [op]'s position was played, by the server's clock if this device's is
     * more than two minutes off it. The server takes a time further ahead for
     * "now", so from a fast clock each resend would count as newer listening,
     * over whatever another device saved since. From a slow clock it accepts a
     * new place without storing it, because the older one it has looks newer.
     *
     * A place stamped later than this clock's present was stamped before the
     * clock was set back, so today's offset says nothing about it: it keeps its
     * own time, or it would pass for one played now.
     *
     * One right answer serves until something has to be sent again, so listening
     * doesn't ask with every place it sends.
     */
    private suspend fun eventTimeMs(op: DirtyOperationEntity, scope: AuthScopeSnapshot): Long {
        if (op.attemptCount == 0 && clockAgreesWithServerId == op.serverId) return op.createdAtMs
        if (op.createdAtMs > now()) return op.createdAtMs
        val offsetMs = (personalDataApi.serverClockOffsetMs(scope) as? ApiResult.Success)?.data ?: return op.createdAtMs
        val agrees = abs(offsetMs) <= MAX_CLOCK_SKEW_MS
        clockAgreesWithServerId = op.serverId.takeIf { agrees }
        return if (agrees) op.createdAtMs else op.createdAtMs + offsetMs
    }

    /** True when a progress send left the device and got no usable answer. */
    private fun mayHaveArrived(result: ApiResult<*>): Boolean {
        if (!RequestMutationFailure.isUncertain(result)) return false
        // Refused before sending: sign-in unavailable, a cleartext server the
        // user hasn't approved or the platform blocks, or a TLS handshake that failed.
        val failure = (result as? ApiResult.NetworkError)?.exception ?: return true
        return generateSequence(failure) { it.cause?.takeIf { cause -> cause !== it } }
            .none {
                it is SiloAuthUnavailableException || it is CleartextOriginNotApprovedException ||
                    it is javax.net.ssl.SSLHandshakeException || it is java.net.UnknownServiceException
            }
    }

    private suspend fun markProgressSent(op: DirtyOperationEntity) = userStateDao.markPlaybackProgressSent(
        op.serverId, op.accountId, op.profileId, op.targetContentId, op.targetFileId ?: -1, op.createdAtMs,
    )

    /**
     * The server has the position (or refused it for good), so from now on its
     * answer stands: drop the op. An accepted copy is kept, marked sent: online
     * the server's answer stands over it, and offline, where there is no server
     * answer to read, it is the resume point. A refused one is cleared. A newer
     * sample queued meanwhile keeps its row, unmarked, until its own op settles.
     */
    private suspend fun settleDownloadProgress(op: DirtyOperationEntity, accepted: Boolean) {
        db.withTransaction {
            dao.deleteById(op.id)
            if (accepted) {
                markProgressSent(op)
            } else if (
                dao.countNewerForTargetKind(op.serverId, op.accountId, op.profileId, op.targetContentId, op.opKind, op.id) == 0
            ) {
                // Stamped with the event it settles, so a sample taken after it but
                // written after this still counts as newer.
                userStateDao.clearPlaybackProgressBefore(
                    op.serverId, op.accountId, op.profileId, op.targetContentId,
                    admittedAtMs = op.createdAtMs + 1, updatedAtMs = op.createdAtMs,
                )
            }
        }
    }

    /**
     * Ebook progress replay with a monotonic guard: the server PUT is plain LWW, so
     * a stale offline replay could rewind reading position made on another device.
     * GET the server's progress first and only PUT when our local progress is
     * further ahead (mirrors the retired EbookProgressSyncer's guard). A 404 means
     * the server has no progress yet → push.
     */
    private suspend fun dispatchEbookProgress(
        op: DirtyOperationEntity,
        contentId: String,
        scope: AuthScopeSnapshot,
    ): WriteOutcome {
        val payload = OutboxOperation.decodeEbookProgressPayload(op.payloadJson)
        val request = SaveEbookProgressRequest(
            fileId = payload.fileId,
            location = payload.location,
            progress = payload.progress,
            updatedAt = payload.updatedAt,
        )
        if (ebookAuthorities != null) {
            val authority = ebookAuthorities.snapshotDurableLoginAuthority()
            if (payload.loginId != authority?.loginId || authority?.scope?.isSameIdentityAs(scope) != true)
                return WriteOutcome.RETRIABLE
            // The server orders the original event time, including newer backward moves.
            val result = ebookReaderApi.saveProgress(contentId, request, scope)
            return if (result is ApiResult.Error && result.code == 0) WriteOutcome.RETRIABLE
                else result.toWriteOutcome()
        }
        return when (val server = ebookReaderApi.getProgress(contentId, scope)) {
            is ApiResult.Success ->
                if (payload.progress > server.data.progress) {
                    ebookReaderApi.saveProgress(contentId, request, scope).toWriteOutcome()
                } else {
                    // Server is already at/ahead — nothing to push; the op is done.
                    WriteOutcome.SYNCED
                }
            is ApiResult.NetworkError -> WriteOutcome.RETRIABLE
            is ApiResult.Error ->
                if (server.code == 404) {
                    ebookReaderApi.saveProgress(contentId, request, scope).toWriteOutcome()
                } else {
                    server.toWriteOutcome()
                }
        }
    }

    /** Capped exponential backoff: 30s · 2^attempt, ceiling 6h. */
    private fun backoffMs(attemptCount: Int): Long {
        val shift = attemptCount.coerceIn(0, 20)
        val delay = BASE_BACKOFF_MS shl shift
        return if (delay <= 0L || delay > MAX_BACKOFF_MS) MAX_BACKOFF_MS else delay
    }

    companion object {
        private const val TAG = "SyncEngine"
        private const val BASE_BACKOFF_MS = 30_000L
        private const val MAX_BACKOFF_MS = 6L * 60 * 60 * 1000

        // Backstop against a pathological re-due loop; a normal drain terminates
        // long before this because each op is deleted or pushed into the future.
        private const val MAX_BATCHES = 1_000

        /** Malformed or for a title the server no longer has. */
        private val FINAL_PROGRESS_REFUSALS = setOf(400, 404, 422)

    }
}

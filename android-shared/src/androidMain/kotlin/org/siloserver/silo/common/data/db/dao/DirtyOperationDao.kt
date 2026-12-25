package org.siloserver.silo.common.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import org.siloserver.silo.common.data.db.entity.DirtyOperationEntity

/**
 * Outbox access: coalescing enqueue, scoped due-batch drain selection, atomic
 * claim, attempt bookkeeping, reclaim of crash-stranded rows, and delete-on-ack.
 *
 * Drain loop (see `SyncEngine`): reclaim stranded in-flight rows
 * ([deleteSupersededInFlight] then [resetInFlightToPending]) → [dueBatch] the
 * current scope → [claim] each (skip if not won) → send → [deleteById] on
 * success/terminal, or [recordFailure] on transient failure (unless a newer
 * pending op for the same key supersedes it — [countNewerPending] → [deleteById]).
 */
@Dao
interface DirtyOperationDao {

    // Personal-data v1 rows are held byte-for-byte, including crash-stranded rows.
    // Queued download progress is not one: it replays on its own, with its event time.
    @Query("SELECT COUNT(*) FROM dirty_operations WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId " +
        "AND targetContentId = :contentId AND opKind IN ('SET_WATCHED', 'SET_RATING')")
    suspend fun legacyPersonalCount(serverId: String, accountId: String, profileId: String, contentId: String): Int

    /** Watched marks and ratings of the item, of any app version, that the server may not have yet. */
    @Query("SELECT COUNT(*) FROM dirty_operations WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId " +
        "AND targetContentId = :contentId AND opKind IN ('SET_WATCHED', 'SET_RATING', 'PERSONAL_V2')")
    suspend fun unresolvedPersonalCount(serverId: String, accountId: String, profileId: String, contentId: String): Int

    @Query("SELECT contentId FROM content_item_state WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId " +
        "AND contentId IN (:contentIds) AND watchedUpdatedAtMs >= :sinceMs " +
        "UNION SELECT contentId FROM user_item_state WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId " +
        "AND contentId IN (:contentIds) AND positionUpdatedAtMs >= :sinceMs " +
        "UNION SELECT targetContentId FROM dirty_operations WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId " +
        "AND targetContentId IN (:contentIds) AND opKind IN ('SET_WATCHED', 'SET_POSITION')")
    suspend fun contentIdsWithPendingOrNewerUserState(
        serverId: String, accountId: String, profileId: String, contentIds: List<String>, sinceMs: Long,
    ): List<String>

    /**
     * Items whose local watched projection the server has not acknowledged yet:
     * a legacy `SET_WATCHED` op is still queued (pending, in flight, or held).
     * V2 personal writes project `watched` only after a verified 204, so an
     * unresolved `PERSONAL_V2` row never stands behind the projected value.
     */
    @Query("SELECT DISTINCT targetContentId FROM dirty_operations WHERE serverId = :serverId AND accountId = :accountId " +
        "AND profileId = :profileId AND targetContentId IN (:contentIds) AND opKind = 'SET_WATCHED' " +
        "AND state != 'legacy_membership_quarantined'")
    suspend fun contentIdsWithUnackedWatched(
        serverId: String, accountId: String, profileId: String, contentIds: List<String>,
    ): List<String>

    /** Download playback the server doesn't have yet, from after the item was last marked watched or unwatched here. */
    @Query(
        "SELECT o.* FROM dirty_operations o LEFT JOIN content_item_state c " +
            "ON c.serverId = o.serverId AND c.accountId = o.accountId AND c.profileId = o.profileId AND c.contentId = o.targetContentId " +
            "WHERE o.serverId = :serverId AND o.accountId = :accountId AND o.profileId = :profileId " +
            "AND o.opKind = 'SET_POSITION' AND o.opVersion >= 2 AND o.createdAtMs > COALESCE(c.watchedUpdatedAtMs, 0)",
    )
    fun queuedPositionsSinceMark(serverId: String, accountId: String, profileId: String): Flow<List<DirtyOperationEntity>>

    /**
     * A newer desired-state write supersedes any v2 personal row the previous attempt of its kind left
     * behind. The title's other kind keeps its row, whose answer may still be on the way. [kindlessKey]
     * is how earlier app versions wrote both.
     */
    @Query("DELETE FROM dirty_operations WHERE opKind = 'PERSONAL_V2' AND coalesceKey IN (:coalesceKey, :kindlessKey)")
    suspend fun deletePersonalV2(coalesceKey: String, kindlessKey: String)

    @Insert
    suspend fun insert(op: DirtyOperationEntity): Long

    /**
     * Enqueue, coalescing against any pending op with the same [DirtyOperationEntity.coalesceKey]:
     * the older un-synced op is dropped so only the latest intent is sent.
     * In-flight rows are left alone (a send is already underway for them).
     */
    @Transaction
    suspend fun enqueueCoalescing(op: DirtyOperationEntity): Long {
        deletePendingByCoalesceKey(op.coalesceKey)
        return insert(op)
    }

    @Query("UPDATE dirty_operations SET state = 'ebook_identity_quarantined' WHERE id = :id AND opKind = 'SET_EBOOK_PROGRESS' AND state = 'pending'")
    suspend fun quarantineEbookProgress(id: Long): Int

    /** The pages of these ebooks that the server hasn't taken, oldest first, also those that can't be sent any more. */
    @Query(
        "SELECT * FROM dirty_operations WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId " +
            "AND targetContentId IN (:contentIds) AND opKind = 'SET_EBOOK_PROGRESS' ORDER BY id",
    )
    suspend fun ebookTurns(serverId: String, accountId: String, profileId: String, contentIds: List<String>): List<DirtyOperationEntity>

    /** Drops the pages of these ebooks that were turned to before the op [beforeId] was queued. */
    @Query(
        "DELETE FROM dirty_operations WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId " +
            "AND targetContentId IN (:contentIds) AND opKind = 'SET_EBOOK_PROGRESS' AND id < :beforeId",
    )
    suspend fun deleteEbookTurns(serverId: String, accountId: String, profileId: String, contentIds: List<String>, beforeId: Long)

    @Query(
        "DELETE FROM dirty_operations WHERE coalesceKey = :coalesceKey AND state = '${DirtyOperationEntity.STATE_PENDING}'",
    )
    suspend fun deletePendingByCoalesceKey(coalesceKey: String)

    @Query(
        "SELECT * FROM dirty_operations WHERE coalesceKey = :coalesceKey AND state != 'legacy_membership_quarantined' " +
            "ORDER BY id DESC LIMIT 1",
    )
    suspend fun getLatestByCoalesceKey(coalesceKey: String): DirtyOperationEntity?

    /**
     * Enqueues [op] and pulls any backed-off sibling for the same item forward.
     *
     * `dueBatch` orders by `nextAttemptAtMs ASC, id ASC`, and `recordFailure`
     * pushes a failed op 30s·2ⁿ into the future — so an op enqueued now drains
     * *before* one that was created earlier and failed once. For a single item
     * that inverts creation order: mark an episode watched while the server is
     * flaky, then resume it, and the progress syncs first while the retried
     * watched lands 30s later and clears it. The episode vanishes from Continue
     * Watching on every device while the user is ten minutes in, and local and
     * server diverge permanently. Deterministic, not a race.
     *
     * Clamping rather than deleting the sibling is deliberate: deleting a
     * pending `SET_WATCHED` would strand `watched = true` locally with no
     * terminal op to revert it, and could drop a deliberately-requeued replay.
     * `attemptCount` is untouched, so backoff still grows on the next failure.
     */
    @Transaction
    suspend fun enqueueCoalescingRestoringItemOrder(op: DirtyOperationEntity, nowMs: Long): Long {
        clearBackoffForTargetContent(
            serverId = op.serverId,
            accountId = op.accountId,
            profileId = op.profileId,
            contentId = op.targetContentId,
            nowMs = nowMs,
        )
        return enqueueCoalescing(op)
    }

    @Query(
        "UPDATE dirty_operations SET nextAttemptAtMs = :nowMs " +
            "WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId " +
            "AND targetContentId = :contentId " +
            "AND state = '${DirtyOperationEntity.STATE_PENDING}' " +
            "AND nextAttemptAtMs > :nowMs",
    )
    suspend fun clearBackoffForTargetContent(
        serverId: String,
        accountId: String,
        profileId: String,
        contentId: String,
        nowMs: Long,
    )

    @Query(
        "DELETE FROM dirty_operations WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId " +
            "AND targetContentId = :contentId AND opKind = :opKind " +
            "AND state = '${DirtyOperationEntity.STATE_PENDING}'",
    )
    suspend fun deletePendingForTargetKind(
        serverId: String,
        accountId: String,
        profileId: String,
        contentId: String,
        opKind: String,
    )

    @Query(
        "SELECT COUNT(*) FROM dirty_operations WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId " +
            "AND targetContentId = :contentId AND opKind = :opKind " +
            "AND state = '${DirtyOperationEntity.STATE_IN_FLIGHT}'",
    )
    suspend fun countInFlightForTargetKind(
        serverId: String,
        accountId: String,
        profileId: String,
        contentId: String,
        opKind: String,
    ): Int

    /**
     * Oldest-due-first batch of sendable ops for one server/account/profile scope
     * (FIFO via the nextAttemptAtMs,id index). Scoped because the shared HTTP
     * client binds relative calls to the *current* server/profile — replaying a
     * different scope's rows would write to the wrong account.
     */
    @Query(
        "SELECT * FROM dirty_operations " +
            "WHERE state = '${DirtyOperationEntity.STATE_PENDING}' AND nextAttemptAtMs <= :nowMs " +
            "AND serverId = :serverId AND accountId = :accountId AND profileId = :profileId " +
            "ORDER BY nextAttemptAtMs ASC, id ASC LIMIT :limit",
    )
    suspend fun dueBatch(serverId: String, accountId: String, profileId: String, nowMs: Long, limit: Int): List<DirtyOperationEntity>

    /**
     * Due oldest operation for each content item. The anti-join is evaluated
     * before LIMIT so an older sibling in backoff cannot fall outside the SQL
     * page and let a newer operation overtake it.
     */
    @Query(
        "SELECT candidate.* FROM dirty_operations candidate " +
            "WHERE ${DirtyOperationEntity.REPLAYABLE} AND candidate.state = '${DirtyOperationEntity.STATE_PENDING}' " +
            "AND candidate.nextAttemptAtMs <= :nowMs " +
            "AND candidate.serverId = :serverId AND candidate.accountId = :accountId AND candidate.profileId = :profileId " +
            "AND NOT EXISTS (" +
            "SELECT 1 FROM dirty_operations older " +
            "WHERE older.opKind = candidate.opKind AND older.serverId = candidate.serverId " +
            "AND older.accountId = candidate.accountId AND older.profileId = candidate.profileId " +
            "AND older.targetContentId = candidate.targetContentId " +
            "AND older.state IN ('${DirtyOperationEntity.STATE_PENDING}', '${DirtyOperationEntity.STATE_IN_FLIGHT}') " +
            "AND older.id < candidate.id" +
            ") ORDER BY candidate.nextAttemptAtMs ASC, candidate.id ASC LIMIT :limit",
    )
    suspend fun dueTargetHeads(
        serverId: String,
        accountId: String,
        profileId: String,
        nowMs: Long,
        limit: Int,
    ): List<DirtyOperationEntity>

    /**
     * Atomically claim a pending op for sending. Returns the number of rows
     * updated: 1 if this caller won the claim, 0 if it was already claimed or
     * removed. The state guard makes this safe across concurrent drains/processes.
     */
    @Query(
        "UPDATE dirty_operations SET state = '${DirtyOperationEntity.STATE_IN_FLIGHT}' " +
            "WHERE id = :id AND state = '${DirtyOperationEntity.STATE_PENDING}'",
    )
    suspend fun claim(id: Long): Int

    /**
     * Ends the backoff of queued download playback progress, so the next drain
     * sends it. Used once the server is reachable again. Returns how many are
     * queued.
     */
    @Query(
        "UPDATE dirty_operations SET nextAttemptAtMs = MIN(nextAttemptAtMs, :nowMs) " +
            "WHERE opKind = 'SET_POSITION' AND opVersion >= 2 " +
            "AND state = '${DirtyOperationEntity.STATE_PENDING}'",
    )
    suspend fun makeDownloadProgressDue(nowMs: Long): Int

    /** Pending or in-flight [opKind] ops for the same item that were queued after [id]. */
    @Query(
        "SELECT COUNT(*) FROM dirty_operations WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId " +
            "AND targetContentId = :contentId AND opKind = :opKind AND id > :id " +
            "AND state IN ('${DirtyOperationEntity.STATE_PENDING}', '${DirtyOperationEntity.STATE_IN_FLIGHT}')",
    )
    suspend fun countNewerForTargetKind(serverId: String, accountId: String, profileId: String, contentId: String, opKind: String, id: Long): Int

    /** Count of pending ops for the same coalesce key that are newer than [id]. */
    @Query(
        "SELECT COUNT(*) FROM dirty_operations " +
            "WHERE coalesceKey = :coalesceKey AND state = '${DirtyOperationEntity.STATE_PENDING}' AND id > :id",
    )
    suspend fun countNewerPending(coalesceKey: String, id: Long): Int

    /**
     * Atomic resolution of a failed send: if a newer pending op for the same
     * coalesce key exists this op is superseded (deleted, returns true);
     * otherwise it is returned to pending with backoff (returns false). Done in
     * one transaction so a concurrent enqueue can't slip between the check and
     * the write and resurrect a stale op.
     */
    @Transaction
    suspend fun supersedeOrRecordFailure(
        id: Long,
        coalesceKey: String,
        nowMs: Long,
        nextAttemptAtMs: Long,
        error: String?,
    ): Boolean {
        if (countNewerPending(coalesceKey, id) > 0) {
            deleteById(id)
            return true
        }
        recordFailure(id, nowMs, nextAttemptAtMs, error)
        return false
    }

    /**
     * Drop in-flight rows (for one scope) the app was sending when it died, if a
     * newer pending op for the same key already supersedes them — sending the
     * stale value after the newer intent would corrupt state. Scoped so a drain
     * never touches another server/profile's rows.
     */
    @Query(
        "DELETE FROM dirty_operations WHERE ${DirtyOperationEntity.REPLAYABLE} AND state = '${DirtyOperationEntity.STATE_IN_FLIGHT}' " +
            "AND serverId = :serverId AND accountId = :accountId AND profileId = :profileId " +
            "AND EXISTS (SELECT 1 FROM dirty_operations newer " +
            "WHERE newer.coalesceKey = dirty_operations.coalesceKey " +
            "AND newer.serverId = dirty_operations.serverId AND newer.accountId = dirty_operations.accountId " +
            "AND newer.profileId = dirty_operations.profileId " +
            "AND newer.state = '${DirtyOperationEntity.STATE_PENDING}' AND newer.id > dirty_operations.id)",
    )
    suspend fun deleteSupersededInFlight(serverId: String, accountId: String, profileId: String)

    /** Return remaining crash-stranded in-flight rows (for one scope) to pending. */
    @Query(
        "UPDATE dirty_operations SET state = '${DirtyOperationEntity.STATE_PENDING}' " +
            "WHERE ${DirtyOperationEntity.REPLAYABLE} AND state = '${DirtyOperationEntity.STATE_IN_FLIGHT}' " +
            "AND serverId = :serverId AND accountId = :accountId AND profileId = :profileId",
    )
    suspend fun resetInFlightToPending(serverId: String, accountId: String, profileId: String)

    @Query(
        "UPDATE dirty_operations SET " +
            "state = '${DirtyOperationEntity.STATE_PENDING}', " +
            "attemptCount = attemptCount + 1, " +
            "lastAttemptAtMs = :nowMs, nextAttemptAtMs = :nextAttemptAtMs, lastError = :error " +
            "WHERE id = :id AND state != 'legacy_membership_quarantined'",
    )
    suspend fun recordFailure(id: Long, nowMs: Long, nextAttemptAtMs: Long, error: String?)

    @Query("SELECT * FROM dirty_operations WHERE id = :id")
    suspend fun getById(id: Long): DirtyOperationEntity?

    @Query("DELETE FROM dirty_operations WHERE id = :id AND state != 'legacy_membership_quarantined'")
    suspend fun deleteById(id: Long)

    @Query(
        "SELECT COUNT(*) FROM dirty_operations " +
            "WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId AND state != 'legacy_membership_quarantined'",
    )
    suspend fun countForScope(serverId: String, accountId: String, profileId: String): Int

    @Query("SELECT COUNT(*) FROM dirty_operations WHERE state != 'legacy_membership_quarantined'")
    suspend fun count(): Int

    @Query("SELECT COUNT(*) FROM dirty_operations WHERE state = 'legacy_membership_quarantined'")
    suspend fun quarantinedMembershipCount(): Int

    @Query("SELECT COUNT(*) FROM dirty_operations WHERE membershipAuthority = :authority AND state = 'membership_ready'")
    suspend fun readyMembershipCount(authority: String): Int

    /** Future worker cutover must use this count, not all unresolved membership states. */
    @Query("SELECT COUNT(*) FROM dirty_operations WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId " +
        "AND ${DirtyOperationEntity.REPLAYABLE} AND state IN ('pending', 'in_flight')")
    suspend fun runnableLegacyCountForScope(serverId: String, accountId: String, profileId: String): Int

    @Query("SELECT * FROM dirty_operations WHERE membershipAuthority = :authority " +
        "AND state = 'membership_ready' ORDER BY id LIMIT :limit")
    suspend fun readyMembershipCommands(authority: String, limit: Int): List<DirtyOperationEntity>

    /** Membership rows never enter the legacy retry/drain states. */
    @Query("DELETE FROM dirty_operations WHERE coalesceKey = :key AND state = 'membership_ready'")
    suspend fun deleteReadyMembership(key: String)

    @Transaction
    suspend fun enqueueMembership(op: DirtyOperationEntity): Long {
        require(op.state == "membership_ready" && !op.membershipAuthority.isNullOrBlank())
        deleteReadyMembership(op.coalesceKey)
        return insert(op)
    }

    @Query("UPDATE dirty_operations SET state = 'membership_sending', membershipClaim = :claim, " +
        "membershipOwner = :owner WHERE id = :id AND membershipAuthority = :authority " +
        "AND state = 'membership_ready' AND NOT EXISTS (SELECT 1 FROM dirty_operations older " +
        "WHERE older.coalesceKey = dirty_operations.coalesceKey AND older.state = 'membership_sending')")
    suspend fun claimMembership(id: Long, authority: String, claim: String, owner: String): Int

    @Query("UPDATE dirty_operations SET state = :state WHERE id = :id AND membershipClaim = :claim " +
        "AND membershipAuthority = :authority AND state = :expectedState")
    suspend fun transitionMembership(id: Long, claim: String, authority: String, expectedState: String, state: String): Int

    @Query("DELETE FROM dirty_operations WHERE id = :id AND membershipClaim = :claim " +
        "AND membershipAuthority = :authority AND state = :state")
    suspend fun resolveMembership(id: Long, claim: String, authority: String, state: String): Int

    /** Call once at process startup, before any membership sender starts. Never reclaim by timeout. */
    @Query("UPDATE dirty_operations SET state = 'membership_reconcile' " +
        "WHERE state = 'membership_sending' AND (membershipOwner IS NULL OR membershipOwner != :owner)")
    suspend fun recoverMembership(owner: String): Int

    @Query("SELECT * FROM dirty_operations WHERE membershipAuthority = :authority " +
        "AND state IN ('membership_ready', 'membership_reconcile', 'membership_paused') ORDER BY id LIMIT :limit")
    suspend fun membershipCommands(authority: String, limit: Int): List<DirtyOperationEntity>
}

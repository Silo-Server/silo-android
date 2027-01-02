package org.siloserver.silo.repository

import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.model.download.DownloadCapability
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadRequest
import org.siloserver.silo.model.download.DownloadStatus
import org.siloserver.silo.model.download.DownloadStatusEvent
import org.siloserver.silo.model.download.SkippedDownload
import org.siloserver.silo.model.download.statusEnum
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.api.DownloadsApi
import org.siloserver.silo.repository.port.DownloadDeletionPort
import org.siloserver.silo.repository.port.NoOpDownloadDeletionPort
import org.siloserver.silo.util.parseRfc3339ToEpochMillis
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Mirrors the server's download list into a [StateFlow] so the Downloads
 * screen, item-detail download button, and the WorkManager-driven download
 * worker can all observe the same state without polling the API
 * independently.
 *
 * **Disk-as-truth (v1.1).** The Android side seeds this cache from the
 * on-disk sidecar files at startup via [seedFromSidecars]. [refresh] then
 * *merges* the server view into that cache instead of overwriting it —
 * server-known records win on conflict (fresher status), except that a
 * locally completed download is never downgraded to the server's `ready` /
 * `downloading` for the same revision before its completion report lands
 * ([keepLocalCompletion]).
 * Records that only exist on disk (server cleaned them up while we were
 * offline, or we marked them [pendingDelete] but haven't synced yet) stay visible.
 *
 * **Two-phase delete.** The server has a quirky DELETE: for active records
 * (queued / downloading) it only flips status to cancelled rather than
 * removing the row; you have to DELETE again once it's cancelled to
 * actually remove it. Until then [refresh] would faithfully re-add the
 * ghost. We track [pendingDelete] ids and filter them out of [refresh]'s
 * merge so a deleted-by-the-user record stays gone even if it bounces
 * back from the server.
 */
class DownloadsRepository(
    private val api: DownloadsApi,
    private val deletions: DownloadDeletionPort = NoOpDownloadDeletionPort,
    private val authorities: org.siloserver.silo.network.DurableLoginAuthorityProvider? = null,
    private val devices: org.siloserver.silo.network.DeviceMetadataProvider? = null,
    private val identityTransitions: org.siloserver.silo.network.IdentityTransitionBarrier? = null,
    private val revokedCleanup: org.siloserver.silo.repository.port.RevokedDownloadCleanupPort =
        org.siloserver.silo.repository.port.NoLocalDownloadCopies,
) {

    private val _records = MutableStateFlow<List<DownloadRecord>>(emptyList())
    val records: StateFlow<List<DownloadRecord>> = _records.asStateFlow()

    /** Cached download capability (issue #20 §3). Null until the first
     *  successful [refreshCapability]; the quality picker reads it to gate the
     *  presets it offers. */
    private val _capability = MutableStateFlow<DownloadCapability?>(null)
    val capability: StateFlow<DownloadCapability?> = _capability.asStateFlow()

    /** Orders capability reads: the last one asked, and the newest one whose answer counts. */
    private val capabilityLock = Mutex()
    private var capabilityReads = 0L
    private var newestCapabilityRead = 0L

    /**
     * Fetch + cache the server's download capability. Best-effort: on failure
     * the cache keeps its previous value (or null). Reads can overlap, and an
     * answer older than the one shown is dropped, so a permission that was
     * withdrawn can't come back with a slow reply.
     *
     * [afterAccessChange] forgets what was allowed before: until the server
     * answers again, nothing asked earlier counts.
     */
    suspend fun refreshCapability(afterAccessChange: Boolean = false): ApiResult<DownloadCapability> {
        // First, before anything can suspend: a newer read may cancel this one.
        if (afterAccessChange) {
            capabilityLock.withLock {
                newestCapabilityRead = capabilityReads
                _capability.value = null
            }
        }
        val authority = authorities?.snapshotDurableLoginAuthority()
        if (!current(authority)) return changed()
        val read = capabilityLock.withLock { ++capabilityReads }
        val result = api.capability()
        if (!current(authority)) return changed()
        if (result is ApiResult.Success && !localWrite(authority) {
                capabilityLock.withLock {
                    if (read > newestCapabilityRead) {
                        newestCapabilityRead = read
                        _capability.value = result.data
                    }
                }
            }) return changed()
        return result
    }

    /** Ids the user has asked to delete but which the server still returns
     *  (active records that the server only marks cancelled on first DELETE).
     *  Cleared once the server actually drops the row from its list. In-memory,
     *  session-scoped; the durable cross-restart tombstone is [deletions] (used
     *  for offline-first delete — see [refresh] filtering + reconcile). */
    private val pendingDelete = mutableSetOf<String>()

    init {
        identityTransitions?.installGate { transition ->
            if (transition.phase == org.siloserver.silo.network.IdentityTransitionPhase.WILL_CHANGE) {
                _records.value = emptyList(); _capability.value = null; pendingDelete.clear()
            }
        }
    }

    /** Goes up when the active server, account or profile starts to change, before the new one is in place. */
    val ownerGeneration: StateFlow<Long> = identityTransitions?.generation ?: MutableStateFlow(0L)

    /**
     * Runs [block] while no owner change can happen, after waiting for one in
     * progress. Null, without running it, when the owner has changed since
     * [generation]. Keep [block] short: a profile switch waits for it.
     */
    suspend fun <T : Any> whileOwner(generation: Long, block: suspend () -> T): T? =
        if (identityTransitions == null) block() else identityTransitions.withCurrentGeneration(generation, block)

    private fun changed() = ApiResult.Error(0, "identity_changed", "The download account or profile changed.")
    private suspend fun current(authority: org.siloserver.silo.network.DurableLoginAuthority?): Boolean =
        authorities == null || (authority != null && authority == authorities.snapshotDurableLoginAuthority())
    private suspend fun localWrite(authority: org.siloserver.silo.network.DurableLoginAuthority?, block: suspend () -> Unit): Boolean {
        if (!current(authority)) return false
        if (authority == null) { block(); return true }
        return identityTransitions?.withCurrentGeneration(authority.scope.identityGeneration) { block(); true } == true
    }

    /**
     * Seed the in-memory cache from sidecars on disk. Idempotent: running
     * twice is harmless. Called by the Android `DownloadsViewModel` at app
     * start so an offline launch shows the Downloads tab populated before
     * any network call.
     */
    fun seedFromSidecars(records: List<DownloadRecord>) {
        if (records.isEmpty()) return
        _records.update { current ->
            val byId = current.associateBy { it.id }.toMutableMap()
            for (rec in records) {
                if (rec.id in pendingDelete) continue
                if (byId[rec.id] == null) byId[rec.id] = rec
            }
            byId.values.toList()
        }
    }

    /**
     * Seed the cache with what [load] reads for one owner. Nothing is seeded when
     * that owner is not the current one, or stops being it while [load] runs, so a
     * profile switch never carries one profile's downloads into the next one's
     * list. A download with a queued delete stays out even while its file remains.
     * Returns the ids to pass to [refresh] as `keepIdsAbsentFromServer`.
     */
    suspend fun seedSaved(
        serverId: String,
        accountId: String,
        profileId: String,
        load: suspend () -> List<DownloadRecord>,
    ): Set<String> {
        val authority = authorities?.snapshotDurableLoginAuthority()
        if (!current(authority) || !mayBelongTo(authority, serverId, accountId, profileId)) return emptySet()
        val saved = load()
        val deleting = deletions.allPendingRecordIds()
        val shown = saved.filterNot { it.id in deleting }
        if (!localWrite(authority) { seedFromSidecars(shown) }) return emptySet()
        return shown.mapTo(mutableSetOf()) { it.id }
    }

    /** False when a named server, account or profile is not [authority]'s. */
    private fun mayBelongTo(
        authority: org.siloserver.silo.network.DurableLoginAuthority?,
        serverId: String?,
        accountId: String?,
        profileId: String?,
    ): Boolean {
        val owner = authority?.scope ?: return true
        return (serverId == null || serverId == owner.serverId) &&
            (profileId == null || profileId == owner.profileId) &&
            (accountId == null || owner.accountId == null || accountId == owner.accountId)
    }

    /**
     * Merge the server's view into the cache. Server-side records win on
     * conflict (their status is fresher). Records absent from the server
     * response are kept *only* if there's still bytes on disk for them
     * (the caller passes [keepIdsAbsentFromServer] sourced from the disk
     * walk); otherwise they're dropped as truly-removed. Records the user
     * deleted — both this session's [pendingDelete] and the durable
     * cross-restart tombstones in [deletions] — are filtered out of the merge.
     *
     * When [serverId]/[accountId]/[profileId] are supplied (by the Downloads tab
     * for the active scope), this also reconciles that scope's durable tombstones:
     * any still-present server record gets its `DELETE` replayed, and a
     * tombstone is dropped once the server's list confirms the record is gone
     * (never on a possibly-bouncing 2xx). recordIds are server-unique, so the
     * *filter* is global, but the *clear* is scope-local — clearing one scope's
     * tombstone can never resurrect another scope's still-pending delete.
     */
    suspend fun refresh(
        keepIdsAbsentFromServer: Set<String> = emptySet(),
        serverId: String? = null,
        profileId: String? = null,
        accountId: String? = null,
    ): ApiResult<Unit> {
        val authority = authorities?.snapshotDurableLoginAuthority()
        if (!current(authority) || !mayBelongTo(authority, serverId, accountId, profileId)) return changed()
        return when (val result = api.list(authority?.scope)) {
            is ApiResult.Success -> {
                if (!current(authority)) return changed()
                val serverIds = result.data.downloads.map { it.id }.toSet()
                // A caller that names the server and profile but not the
                // account means the authority's account, never the empty
                // pre-account scope.
                val scopeAccountId = (accountId ?: authority?.scope?.accountId).orEmpty()
                val revokedScope = if (serverId != null && profileId != null) Triple(serverId, scopeAccountId, profileId)
                    else authority?.scope?.let { owner -> owner.profileId?.let { Triple(owner.serverId, owner.accountId.orEmpty(), it) } }
                val revoked = removeRevokedEntries(result.data.downloads, revokedScope, authority) ?: return changed()
                val durable = deletions.allPendingRecordIds()
                if (!localWrite(authority) {
                    val hidden = pendingDelete + durable + revoked
                    val serverList = result.data.downloads.filterNot { it.id in hidden }
                    _records.update { current ->
                        val local = current.associateBy { it.id }
                        serverList.map { keepLocalCompletion(it, local[it.id]) } +
                            current.filter { it.id !in serverIds && it.id !in hidden && it.id in keepIdsAbsentFromServer }
                    }
                }) return changed()
                if (serverId != null && profileId != null) {
                    val deviceId = devices?.current()?.id
                    for (pending in deletions.pendingForScope(serverId, scopeAccountId, profileId)) {
                        if (!current(authority)) return changed()
                        // Revoked entries were settled above, and only once their local copy is gone.
                        if (pending.recordId in revoked) continue
                        // Old tombstones have no provable saved-login/device ownership. Keep them isolated.
                        if (authority != null && (pending.loginId != authority.loginId || pending.origin != authority.scope.serverUrl || pending.deviceId != deviceId)) continue
                        if (pending.recordId !in serverIds) {
                            // A delete stopped halfway can have left the file: finish that first.
                            val fileId = pending.mediaFileId
                            val gone = fileId == null || removeLocalCopy(serverId, pending.accountId, profileId, pending.recordId, fileId)
                            if (gone) localWrite(authority) { deletions.remove(serverId, pending.accountId, profileId, pending.recordId); pendingDelete.remove(pending.recordId) }
                        } else serverDeleteConfirmedGone(pending.recordId, authority?.scope)
                    }
                }
                if (!localWrite(authority) { pendingDelete.removeAll((pendingDelete - durable) - serverIds) }) return changed()
                ApiResult.Success(Unit)
            }
            is ApiResult.Error -> result
            is ApiResult.NetworkError -> result
        }
    }

    /**
     * Administrator-revoked entries (§9.3). When the server reports
     * `revoked_removes_local`, each `revoked` row gets a durable tombstone first
     * (so a crash cannot lose the intent), then its local copy is removed, and
     * only then is the entry deleted on the server. A row whose local copy could
     * not be removed keeps its server entry and is retried on the next read.
     * Returns the revoked ids to hide from the cache (never shown as playable),
     * empty without the capability flag, or null when the owner changed.
     */
    private suspend fun removeRevokedEntries(
        rows: List<DownloadRecord>,
        scope: Triple<String, String, String>?,
        authority: org.siloserver.silo.network.DurableLoginAuthority?,
    ): Set<String>? {
        val revoked = rows.filter { it.status.equals(REVOKED_STATUS, ignoreCase = true) }
        if (revoked.isEmpty() || scope == null) return emptySet()
        val capability = _capability.value ?: (refreshCapability() as? ApiResult.Success)?.data
        // Unknown capability: keep revoked rows hidden and their tombstones
        // unreplayed, so a copy whose cleanup failed never loses its entry.
        ?: return revoked.mapTo(mutableSetOf()) { it.id }
        if (capability.revokedRemovesLocal != true) return emptySet()
        val (serverId, accountId, profileId) = scope
        for (row in revoked) {
            if (!current(authority)) return null
            val tombstoned = try {
                deletions.enqueue(serverId, accountId, profileId, row.id, row.mediaFileId); true
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { false }
            if (!localWrite(authority) { markPendingDelete(row.id) }) return null
            if (!tombstoned) continue
            val removed = removeLocalCopy(serverId, accountId, profileId, row.id, row.mediaFileId)
            if (removed && current(authority)) serverDeleteConfirmedGone(row.id, authority?.scope)
        }
        return revoked.mapTo(mutableSetOf()) { it.id }
    }

    /** True once nothing of the download's copy remains on this device. */
    private suspend fun removeLocalCopy(serverId: String, accountId: String, profileId: String, id: String, fileId: Int): Boolean = try {
        revokedCleanup.removeLocalCopy(serverId, accountId, profileId, id, fileId)
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { false }

    /** Server creates a record; we upsert into the cache so the UI updates
     *  immediately without waiting for the next refresh. */
    suspend fun create(request: DownloadRequest, expectedAuthority: org.siloserver.silo.network.DurableLoginAuthority? = null): ApiResult<DownloadRecord> {
        val authority = expectedAuthority ?: authorities?.snapshotDurableLoginAuthority()
        if (!current(authority)) return changed()
        sendQueuedDeletes(authority)
        return when (val r = api.create(request, authority?.scope)) {
            is ApiResult.Success -> {
                if (r.data.id in queuedDeletes(authority)) return deleteUnfinished()
                if (!localWrite(authority) { addCreated(r.data, authority) }) return changed()
                ApiResult.Success(r.data)
            }
            is ApiResult.Error -> r
            is ApiResult.NetworkError -> r
        }

    }

    /**
     * Syncs the deletes made here offline before a new request. The server would
     * otherwise hand back the entry it still has for that title, and its queued
     * delete would hide the new download and remove it with the next refresh.
     */
    private suspend fun sendQueuedDeletes(authority: org.siloserver.silo.network.DurableLoginAuthority?) {
        if (queuedDeletes(authority).isEmpty()) return
        val owner = authority?.scope ?: return
        refresh(_records.value.mapTo(mutableSetOf()) { it.id }, owner.serverId, owner.profileId, owner.accountId)
    }

    /** Entries this sign-in deleted here that the server may still have. */
    private suspend fun queuedDeletes(authority: org.siloserver.silo.network.DurableLoginAuthority?): Set<String> {
        val owner = authority?.scope ?: return emptySet()
        val profileId = owner.profileId ?: return emptySet()
        return pendingDeletionsForScope(owner.serverId, owner.accountId.orEmpty(), profileId).mapTo(mutableSetOf()) { it.recordId }
    }

    /**
     * Adds an entry the server handed out for a new request. A delete still stored
     * for it is from an earlier sign-in: it is never sent, but would hide this download.
     */
    private suspend fun addCreated(record: DownloadRecord, authority: org.siloserver.silo.network.DurableLoginAuthority?) {
        val owner = authority?.scope
        val profileId = owner?.profileId
        if (profileId != null) deletions.remove(owner.serverId, owner.accountId.orEmpty(), profileId, record.id)
        upsertLocal(record)
    }

    /** The server handed back an entry whose delete hasn't reached it. Its download would be removed again. */
    private fun deleteUnfinished() = ApiResult.Error(0, DELETE_UNFINISHED, "The earlier delete has not reached the server yet.",
        text = UiText.Key(SharedString.ServerErrorTryAgain))

    /** Read the revision for an older queued transfer without relying on the UI cache. */
    suspend fun resolveTransferRecord(
        id: String,
        fileId: Int,
        expectedAuthority: org.siloserver.silo.network.DurableLoginAuthority? = null,
    ): ApiResult<DownloadRecord> {
        val authority = expectedAuthority ?: authorities?.snapshotDurableLoginAuthority()
        if (!current(authority)) return changed()
        val result = api.list(authority?.scope)
        if (!current(authority)) return changed()
        return when (result) {
            is ApiResult.Success -> {
                val row = result.data.downloads.singleOrNull { it.id == id }
                    ?: return ApiResult.Error(404, "download_not_found", "The queued download no longer exists.")
                if (row.mediaFileId != fileId) return ApiResult.Error(409, "download_target_changed", "The queued download now targets another file.")
                // The next refresh removes the local copy (§9.3); the transfer stops here.
                if (row.status.equals(REVOKED_STATUS, ignoreCase = true)) return ApiResult.Error(409, "download_revoked", "An administrator revoked this download.")
                if (row.revision == null || row.revision < 1) return ApiResult.Error(0, "invalid_download_registry", "The download revision is unavailable.")
                ApiResult.Success(row)
            }
            is ApiResult.Error -> result
            is ApiResult.NetworkError -> result
        }
    }

    /**
     * Reports one local status event under [expectedAuthority] (the owner the
     * download ran for) and records the server's acknowledgement in the cache.
     * The result is returned as-is so the caller can tell a moved revision (409)
     * from a transient failure.
     */
    suspend fun reportStatus(
        id: String,
        event: DownloadStatusEvent,
        expectedAuthority: org.siloserver.silo.network.DurableLoginAuthority? = null,
    ): ApiResult<DownloadRecord> {
        val authority = expectedAuthority ?: authorities?.snapshotDurableLoginAuthority()
        if (!current(authority)) return changed()
        val result = api.reportStatus(id, event, authority?.scope)
        if (result is ApiResult.Success && !localWrite(authority) {
                // The worker publishes local status itself, and an answer can land
                // after the transfer moved on (completed, or failed and cleaned up),
                // or after a refresh installed a replacement revision. Only the
                // acknowledgement is taken from it, and only for the same revision.
                val row = result.data
                _records.update { list ->
                    list.map {
                        if (it.id != id || (it.revision != null && it.revision != row.revision)) it
                        else it.copy(completedAt = row.completedAt ?: it.completedAt, revision = row.revision,
                            statusEventAt = latestInstant(it.statusEventAt, row.statusEventAt))
                    }
                }
            }) return changed()
        return result
    }

    /**
     * Series-batch creation (one POST → N records sharing a batchId). All
     * returned records are upserted so the Downloads tab + per-row UI
     * update immediately. Caller is responsible for enqueueing one worker
     * per record on the Android side.
     */
    suspend fun createBatch(request: DownloadRequest, expectedAuthority: org.siloserver.silo.network.DurableLoginAuthority? = null): ApiResult<org.siloserver.silo.model.download.DownloadsListResponse> {
        val authority = expectedAuthority ?: authorities?.snapshotDurableLoginAuthority()
        if (!current(authority)) return changed()
        sendQueuedDeletes(authority)
        return when (val r = api.createBatch(request, authority?.scope)) {
            is ApiResult.Success -> {
                val deleting = queuedDeletes(authority)
                val (blocked, usable) = r.data.downloads.partition { it.id in deleting }
                if (usable.isEmpty() && blocked.isNotEmpty()) return deleteUnfinished()
                if (!localWrite(authority) { usable.forEach { addCreated(it, authority) } }) return changed()
                val skipped = r.data.skipped + blocked.map { SkippedDownload(it.episodeId.orEmpty(), DELETE_UNFINISHED) }
                ApiResult.Success(r.data.copy(downloads = usable, skipped = skipped))
            }
            is ApiResult.Error -> r
            is ApiResult.NetworkError -> r
        }

    }

    /**
     * Two-phase delete to handle the server's "cancel-then-delete" semantics
     * for active records (see class kdoc). The cache row is dropped only
     * once the *full* sequence confirms the removal — a 404 on the first
     * call (server never had / already removed the record, the local-only
     * case), or a success-or-404 on the second call that actually removes
     * the row. On failure of either call the row stays and is NOT marked
     * pending-delete, so the caller keeps the local bytes and surfaces the
     * error instead of orphaning them: [pendingDelete] is in-memory only,
     * and a restart would otherwise merge the server record back pointing
     * at deleted files. Calls DELETE up to twice — the second call is what
     * actually removes a previously-active record.
     */
    suspend fun delete(id: String, expectedAuthority: org.siloserver.silo.network.DurableLoginAuthority? = null): ApiResult<Unit> {
        // First DELETE: may only cancel if record was active.
        val authority = expectedAuthority ?: authorities?.snapshotDurableLoginAuthority()
        if (!current(authority)) return changed()
        val first = api.delete(id, authority?.scope)
        if (first is ApiResult.Error && first.code == 404) {
            // Server doesn't know this record — confirmed gone; drop locally.
            if (!localWrite(authority) { markPendingDelete(id); _records.update { list -> list.filterNot { it.id == id } } }) return changed()
            return ApiResult.Success(Unit)
        }
        if (first !is ApiResult.Success) return first.mapToUnit()
        // Second DELETE: removes the (now-cancelled) row. 404 is fine — it
        // means the first DELETE already removed it. Anything else means
        // the row may still exist server-side, so leave the cache untouched.
        val second = api.delete(id, authority?.scope)
        if (second is ApiResult.Success || (second is ApiResult.Error && second.code == 404)) {
            if (!localWrite(authority) { markPendingDelete(id); _records.update { list -> list.filterNot { it.id == id } } }) return changed()
            return ApiResult.Success(Unit)
        }
        return second.mapToUnit()
    }

    /**
     * Offline-first delete (Track B). Records a durable tombstone and drops the
     * record from the cache so the deleted download disappears immediately and
     * stays gone across restarts; the on-device bytes + Room metadata are removed
     * by the Android caller. The server `DELETE` is replayed by [refresh]'s
     * scope-local reconcile when back online. The tombstone is written BEFORE the
     * caller deletes bytes so a crash can't lose the server-delete intent.
     */
    suspend fun enqueueDurableDelete(serverId: String, accountId: String, profileId: String, recordId: String, mediaFileId: Int?) {
        val authority = authorities?.snapshotDurableLoginAuthority()
        check(current(authority)) { "The download owner changed" }
        deletions.enqueue(serverId, accountId, profileId, recordId, mediaFileId)
        check(localWrite(authority) {
            markPendingDelete(recordId)
            _records.update { list -> list.filterNot { it.id == recordId } }
        }) { "The download owner changed" }
    }

    /** Pending durable tombstones for a scope — lets the Android side finish an
     *  on-device cleanup interrupted by a crash (idempotent byte/metadata delete). */
    suspend fun pendingDeletionsForScope(serverId: String, accountId: String, profileId: String): List<org.siloserver.silo.repository.port.PendingDownloadDeletion> {
        val authority = authorities?.snapshotDurableLoginAuthority()
        if (!current(authority)) return emptyList()
        val device = devices?.current()?.id
        val pending = deletions.pendingForScope(serverId, accountId, profileId)
        if (!current(authority)) return emptyList()
        return pending.filter { authority == null || (authority.scope.serverId == serverId &&
            authority.scope.accountId.orEmpty() == accountId &&
            authority.scope.profileId == profileId && it.loginId == authority.loginId &&
            it.origin == authority.scope.serverUrl && it.deviceId == device) }
    }

    /** The server's two-phase DELETE, returning true iff the record is confirmed
     *  gone (first-call 404, or success/404 on the second). Used by [refresh]'s
     *  reconcile to replay an offline delete without touching cache state. */
    private suspend fun serverDeleteConfirmedGone(id: String, scope: org.siloserver.silo.network.AuthScopeSnapshot?): Boolean {
        val first = api.delete(id, scope)
        if (first is ApiResult.Error && first.code == 404) return true
        if (first !is ApiResult.Success) return false
        val second = api.delete(id, scope)
        return second is ApiResult.Success || (second is ApiResult.Error && second.code == 404)
    }

    private fun ApiResult<*>.mapToUnit(): ApiResult<Unit> = when (this) {
        is ApiResult.Success -> ApiResult.Success(Unit)
        is ApiResult.Error -> this
        is ApiResult.NetworkError -> this
    }

    /** Mark an id as user-deleted so future refreshes filter it out, even
     *  if the server still reports it (active records). Public so the
     *  Android ViewModel can call it from the delete-local-only branch. */
    fun markPendingDelete(id: String) {
        pendingDelete.add(id)
    }

    /**
     * Used by [org.siloserver.silo.network.api.DownloadsApi.create] and by the
     * Android-side `DownloadWorker` to publish progress (`bytesSent`,
     * `status` transitions) without an extra `GET /downloads` roundtrip.
     * [replacing] names an entry for the same file that [record] takes the place
     * of, so [recordForFile] can't find both.
     */
    fun upsertLocal(record: DownloadRecord, replacing: String? = null) {
        if (record.id in pendingDelete) return
        _records.update { all ->
            val list = all.filterNot { it.id == replacing && it.id != record.id }
            val replaced = list.map { if (it.id == record.id) record else it }
            if (replaced.any { it.id == record.id }) replaced else replaced + record
        }
    }

    /**
     * A download this device finished stays completed while the server still
     * reports it as `ready`/`downloading`: the completion report may not have
     * reached it yet (offline, or still queued). The completion only speaks for
     * the bytes it fetched, so the server row must be the same revision. A local
     * row without a stored revision (saved before it was kept) proves nothing,
     * and a replaced revision makes the server row win.
     */
    internal fun keepLocalCompletion(server: DownloadRecord, local: DownloadRecord?): DownloadRecord {
        if (local == null || local.statusEnum() != DownloadStatus.Completed) return server
        if (server.statusEnum() != DownloadStatus.Ready && server.statusEnum() != DownloadStatus.Downloading) return server
        if (local.revision == null || local.revision != server.revision) return server
        return server.copy(status = local.status, bytesSent = local.bytesSent, completedAt = server.completedAt ?: local.completedAt)
    }

    /** Compare event times at the client's millisecond precision, regardless of timestamp shape. */
    private fun latestInstant(a: String?, b: String?): String? {
        val aMillis = a?.let(::parseRfc3339ToEpochMillis)
        val bMillis = b?.let(::parseRfc3339ToEpochMillis)
        return when {
            bMillis == null -> a
            aMillis == null || bMillis > aMillis -> b
            else -> a
        }
    }

    private companion object {
        const val REVOKED_STATUS = "revoked"
        const val DELETE_UNFINISHED = "download_delete_unfinished"
    }

    fun record(id: String): DownloadRecord? = _records.value.firstOrNull { it.id == id }

    /** Lookup helper for callers (item detail) that key off `FileVersion.fileId`. */
    fun recordForFile(fileId: Int): DownloadRecord? =
        _records.value.firstOrNull { it.mediaFileId == fileId }
}

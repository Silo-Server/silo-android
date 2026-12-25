package org.siloserver.silo.common.data.repository

import org.siloserver.silo.model.ebook.EbookReaderProgress
import android.os.SystemClock
import androidx.room.withTransaction
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.common.data.db.entity.ContentItemStateEntity
import org.siloserver.silo.common.data.db.entity.DirtyOperationEntity
import org.siloserver.silo.common.data.db.entity.UserItemStateEntity
import org.siloserver.silo.common.data.sync.OutboxOperation
import org.siloserver.silo.common.data.sync.OutboxSyncScheduler
import org.siloserver.silo.common.data.sync.revertForTerminalOp
import org.siloserver.silo.common.data.sync.restorePlaybackProgressForTerminalOp
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DeviceMoment
import org.siloserver.silo.network.ServerClock
import org.siloserver.silo.repository.port.EbookPlace
import org.siloserver.silo.repository.port.EbookPlaces
import org.siloserver.silo.repository.port.EbookTurn
import org.siloserver.silo.repository.port.LocalReading
import org.siloserver.silo.repository.port.answeredWith
import org.siloserver.silo.repository.port.LocalContentState
import org.siloserver.silo.repository.port.LocalPlaybackProgress
import org.siloserver.silo.repository.port.LocalTrackSelection
import org.siloserver.silo.repository.port.OutboxHandle
import org.siloserver.silo.repository.port.PlaybackWriteScope
import org.siloserver.silo.repository.port.TrackSelectionFingerprintUpdate
import org.siloserver.silo.repository.port.UserItemStatePort
import org.siloserver.silo.repository.port.WriteOutcome
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.repository.port.PersonalWrite
import org.siloserver.silo.repository.port.PersonalWriteHandle
import java.util.UUID

/**
 * Room-backed [UserItemStatePort] (Track B). Each content-level mutation
 * writes an optimistic [ContentItemStateEntity] projection **and** a pending
 * [DirtyOperationEntity] outbox op in one transaction, then returns a handle so
 * [org.siloserver.silo.repository.PersonalDataRepository] can [resolve] the op
 * with the inline network outcome.
 *
 * Scope is captured as ONE atomic [AuthScopeSnapshot] per call (not separate
 * server/profile reads, which could straddle a switch). The snapshot's
 * `(serverId, accountId, profileId)` scopes the projection + outbox rows, and the handle
 * carries the snapshot so the repository can PIN the inline network call to the
 * exact scope the op was recorded for — a switch between record and send then
 * can't route the write to the wrong account. No active scope (or no profile) →
 * records nothing and returns [OutboxHandle.NONE]; the inline call still runs
 * (unpinned, current scope) so foreground behaviour is unchanged.
 *
 * Coalesce keys are scoped (`serverId|accountId|profileId|contentId|kind`) so
 * a newer pending op of the same kind+target replaces an older un-synced one
 * without crossing server/account/profile boundaries. Rows are keyed by the
 * snapshot's account ('' when it has none, e.g. a temporary overlay).
 */
class RoomUserItemStateRepository(
    private val db: SiloDatabase,
    private val snapshotProvider: suspend () -> AuthScopeSnapshot?,
    private val syncScheduler: OutboxSyncScheduler = OutboxSyncScheduler.NONE,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val ebookAuthorities: org.siloserver.silo.network.DurableLoginAuthorityProvider? = null,
    private val identityTransitions: org.siloserver.silo.network.IdentityTransitionBarrier? = null,
    private val serverClock: ServerClock = ServerClock { DeviceMoment(now()) },
) : UserItemStatePort {

    private val contentDao = db.contentItemStateDao()
    private val userStateDao = db.userItemStateDao()
    private val outboxDao = db.dirtyOperationDao()

    override suspend fun beginPersonalWrite(command: PersonalWrite): PersonalWriteHandle? {
        if (!command.valid()) return null
        val authority = ebookAuthorities?.snapshotDurableLoginAuthority() ?: return null
        val snapshot = authority.scope
        val profile = snapshot.profileId ?: return null
        val account = snapshot.accountId.orEmpty()
        if (snapshot.credentialGenerationId != null || !snapshot.isSameIdentityAs(snapshotProvider())) return null
        return db.withTransaction {
            // Not the login again: its lock can be held by a sign-out that waits
            // for an identity lock whose holder waits for this transaction.
            if (identityTransitions != null && identityTransitions.generation.value != snapshot.identityGeneration)
                return@withTransaction null
            // A v2 row left by a crashed or failed attempt is superseded by this newer desired state.
            val itemKey = "personal-v2|${snapshot.serverId}|$account|$profile|${command.itemId}"
            val coalesceKey = "$itemKey|${command.kind}"
            outboxDao.deletePersonalV2(coalesceKey, kindlessKey = itemKey)
            // Legacy bytes have no safe v2 replay authority; never coalesce, convert or supersede them.
            if (outboxDao.legacyPersonalCount(snapshot.serverId, account, profile, command.itemId) != 0)
                return@withTransaction null
            val nowMs = now()
            val payload = buildJsonObject {
                put("login_id", authority.loginId)
                put("origin", snapshot.serverUrl)
                put("method", command.method)
                put("path", command.path)
                command.body?.let { put("body", it) }
                put("command", SiloJson.encodeToJsonElement(PersonalWrite.serializer(), command))
                put("previous", command.stateIn(contentDao.get(snapshot.serverId, account, profile, command.itemId)))
            }.toString()
            val id = outboxDao.insert(DirtyOperationEntity(
                opKind = "PERSONAL_V2", serverId = snapshot.serverId, accountId = account, profileId = profile,
                targetContentId = command.itemId, targetFileId = null,
                coalesceKey = coalesceKey,
                idempotencyKey = idGenerator(), opVersion = 2, payloadJson = payload,
                state = "personal_uncertain", createdAtMs = nowMs,
            ))
            PersonalWriteHandle(id, snapshot, command)
        }
    }

    override suspend fun completePersonalWrite(handle: PersonalWriteHandle) {
        db.withTransaction {
            val row = outboxDao.getById(handle.opId) ?: return@withTransaction
            if (row.opKind != "PERSONAL_V2" || row.state != "personal_uncertain" ||
                row.serverId != handle.scope.serverId || row.accountId != handle.scope.accountId.orEmpty() ||
                row.profileId != handle.scope.profileId ||
                row.targetContentId != handle.command.itemId) return@withTransaction
            val saved = SiloJson.parseToJsonElement(row.payloadJson) as JsonObject
            if (saved["command"] != SiloJson.encodeToJsonElement(PersonalWrite.serializer(), handle.command)) return@withTransaction
            // Publish only an acknowledged write, and only over the value observed at admission. The title's
            // other values may have changed since: a rating saved while a watched change was on its way.
            // Unknown/rejected writes never persist an optimistic success after the UI rolls back.
            val current = contentDao.get(row.serverId, row.accountId, row.profileId, row.targetContentId)
            if (handle.command.stateIn(current) == saved["previous"]) {
                val nowMs = now()
                val previous = current ?: ContentItemStateEntity(row.serverId, row.accountId, row.profileId, row.targetContentId, null, null, null, nowMs, null)
                val projected = when (val command = handle.command) {
                    is PersonalWrite.Watched -> previous.copy(watched = command.watched, watchedUpdatedAtMs = nowMs)
                    is PersonalWrite.Rating -> previous.copy(ratingValue = command.rating)
                }
                contentDao.upsert(projected.copy(clientUpdatedAtMs = nowMs))
                if (handle.command is PersonalWrite.Watched)
                    userStateDao.clearPlaybackProgressBefore(row.serverId, row.accountId, row.profileId, row.targetContentId, row.createdAtMs, now())
            }
            outboxDao.deleteById(row.id)
        }
    }

    /** The part of a title's local state this write changes. */
    private fun PersonalWrite.stateIn(row: ContentItemStateEntity?): JsonObject = buildJsonObject {
        when (this@stateIn) {
            is PersonalWrite.Watched -> {
                put("watched", row?.watched)
                put("updated_at_ms", row?.watchedUpdatedAtMs)
            }
            is PersonalWrite.Rating -> put("rating", row?.ratingValue)
        }
    }

    override suspend fun abandonPersonalWrite(handle: PersonalWriteHandle) {
        val row = outboxDao.getById(handle.opId) ?: return
        if (row.opKind == "PERSONAL_V2" && row.state == "personal_uncertain") outboxDao.deleteById(row.id)
    }

    override suspend fun recordWatched(contentId: String, watched: Boolean): OutboxHandle =
        record(
            contentId,
            OutboxOperation.SET_WATCHED,
            JsonPrimitive(watched).toString(),
            clearPlaybackProgress = true,
        ) {
            it.copy(watched = watched)
        }

    override suspend fun recordFavorite(contentId: String, favorite: Boolean): OutboxHandle =
        error("Favorite writes require the durable MembershipPort")

    override suspend fun recordRating(contentId: String, rating: Int?): OutboxHandle =
        record(
            contentId,
            OutboxOperation.SET_RATING,
            if (rating == null) "null" else JsonPrimitive(rating).toString(),
        ) {
            it.copy(ratingValue = rating)
        }

    override suspend fun recordPosition(
        contentId: String,
        fileId: Int,
        positionSeconds: Double,
        durationSeconds: Double?,
    ) {
        val snapshot = snapshotProvider() ?: return
        val serverId = snapshot.serverId
        val profileId = snapshot.profileId ?: return
        recordPositionOwned(
            serverId = serverId,
            accountId = snapshot.accountId.orEmpty(),
            profileId = profileId,
            contentId = contentId,
            fileId = fileId,
            positionSeconds = positionSeconds,
            durationSeconds = durationSeconds,
            eventTimeMs = now(),
            queueForServer = false,
            runStartedAtMs = null,
        )
    }

    override suspend fun recordPosition(
        scope: PlaybackWriteScope,
        contentId: String,
        fileId: Int,
        positionSeconds: Double,
        durationSeconds: Double?,
        eventTimeMs: Long?,
        runStartedAtMs: Long?,
        reachedEndCredits: Boolean,
    ): Boolean {
        val current = snapshotProvider() ?: return false
        if (current.serverId != scope.serverId ||
            current.profileId != scope.profileId ||
            current.credentialGenerationId != scope.credentialGenerationId ||
            current.identityGeneration != scope.identityGeneration
        ) return false

        return recordPositionOwned(
            serverId = scope.serverId,
            // The identity generation matched, so the active account is the scope's.
            accountId = current.accountId.orEmpty(),
            profileId = scope.profileId,
            contentId = contentId,
            fileId = fileId,
            positionSeconds = positionSeconds,
            durationSeconds = durationSeconds,
            eventTimeMs = eventTimeMs ?: now(),
            // A temporary sign-in has no durable account to replay under later.
            queueForServer = scope.credentialGenerationId == null,
            runStartedAtMs = runStartedAtMs,
            reachedEndCredits = reachedEndCredits,
        )
    }

    private suspend fun recordPositionOwned(
        serverId: String,
        accountId: String,
        profileId: String,
        contentId: String,
        fileId: Int,
        positionSeconds: Double,
        durationSeconds: Double?,
        eventTimeMs: Long,
        queueForServer: Boolean,
        runStartedAtMs: Long?,
        reachedEndCredits: Boolean = false,
    ): Boolean {
        // Reject values that would enqueue invalid JSON and poison the drain
        // (a NaN/Infinity/negative would parse-fail after claim and retry forever).
        // Reject 0 too: a resume row is only readable when positionSeconds > 0, so
        // writing 0 can't help resume — it can only HARM it. On player teardown the
        // final recordPosition snapshots _uiState.position, which is 0 in the race
        // where the player was already reset/released; without this guard that stale
        // 0 overwrites a good resume locally AND syncs SET_POSITION=0 to the server,
        // so re-entering the detail shows "Play" instead of "Resume" (Jim TV/phone
        // QA 2026-07-10). Legit resets go through markUnwatched, not this path.
        if (contentId.isBlank() || !positionSeconds.isFinite() || positionSeconds <= 0.0) return false
        val safeDuration = durationSeconds?.takeIf { it.isFinite() && it > 0.0 }
        val queuedAtMs = now()

        val written = db.withTransaction {
            // File-level local projection for resume (preserve track/cfi fields).
            val existing = userStateDao.get(serverId, accountId, profileId, contentId, fileId)
            // A sample taken before the one already stored (an exit write that ran
            // late) must not replace it or be sent as newer. A stored time still in
            // the future came from a clock that was ahead and has been corrected.
            val storedAtMs = existing?.positionUpdatedAtMs
            if (storedAtMs != null && storedAtMs in (eventTimeMs + 1)..queuedAtMs) return@withTransaction false
            val coalesceKey = "$serverId|$accountId|$profileId|$contentId|${OutboxOperation.SET_POSITION}" +
                (runStartedAtMs?.let { "|$it" } ?: "")
            // An audiobook's run crosses files, so its newer sample may be another
            // file's. Queueing this one would drop that one unsent.
            val queuedSampleAtMs = outboxDao.getLatestByCoalesceKey(coalesceKey)?.createdAtMs
            if (queueForServer && queuedSampleAtMs != null && queuedSampleAtMs in (eventTimeMs + 1)..queuedAtMs) {
                return@withTransaction false
            }
            val row = existing?.copy(
                positionSeconds = positionSeconds,
                durationSeconds = safeDuration,
                clientUpdatedAtMs = eventTimeMs,
                // A new sample hasn't reached the server.
                serverUpdatedAtMs = null,
            ) ?: UserItemStateEntity(
                serverId = serverId,
                accountId = accountId,
                profileId = profileId,
                contentId = contentId,
                fileId = fileId,
                positionSeconds = positionSeconds,
                durationSeconds = safeDuration,
                audioFingerprint = null,
                subtitleFingerprint = null,
                cfi = null,
                readProgress = null,
                clientUpdatedAtMs = eventTimeMs,
                serverUpdatedAtMs = null,
            )
            userStateDao.upsert(row.copy(positionUpdatedAtMs = eventTimeMs, positionElapsedMs = SystemClock.elapsedRealtime()))
            if (!queueForServer) return@withTransaction true

            // Downloaded playback has no server session, so its progress waits in
            // the outbox and goes to POST /sync/progress with this event time. The
            // server applies its watched threshold and newest-write-wins. Samples
            // from one playback run collapse to the latest; each run keeps its own.
            // That write doesn't say which file played, so the server can't apply
            // its end-credits rule: a sample in the credits goes up as the full
            // duration, which the server stores as watched, as it does a streamed
            // stop there. Below the credits the real position goes up, so the
            // server's own threshold applies.
            val sentPosition = if (reachedEndCredits && safeDuration != null) safeDuration else positionSeconds
            outboxDao.enqueueCoalescingRestoringItemOrder(
                DirtyOperationEntity(
                    opKind = OutboxOperation.SET_POSITION,
                    serverId = serverId,
                    accountId = accountId,
                    profileId = profileId,
                    targetContentId = contentId,
                    targetFileId = fileId,
                    coalesceKey = coalesceKey,
                    idempotencyKey = idGenerator(),
                    opVersion = 2,
                    payloadJson = OutboxOperation.encodePositionPayload(sentPosition, safeDuration),
                    createdAtMs = eventTimeMs,
                    nextAttemptAtMs = queuedAtMs,
                ),
                nowMs = queuedAtMs,
            )
            true
        }
        // Online, send it now rather than at the next exit or app start.
        if (written && queueForServer) syncScheduler.requestSync()
        return written
    }

    override suspend fun localPosition(contentId: String, fileId: Int, includeSent: Boolean): Double? {
        val snapshot = snapshotProvider() ?: return null
        val profileId = snapshot.profileId ?: return null
        return userStateDao.pendingProgressForContentIds(snapshot.serverId, snapshot.accountId.orEmpty(), profileId, listOf(contentId), includeSent)
            .firstOrNull { it.fileId == fileId }
            ?.positionSeconds
    }

    override suspend fun localPositionForContent(contentId: String): LocalPlaybackProgress? {
        val snapshot = snapshotProvider() ?: return null
        val profileId = snapshot.profileId ?: return null
        val accountId = snapshot.accountId.orEmpty()
        return db.withTransaction {
            val rows = userStateDao.getByContent(snapshot.serverId, accountId, profileId, contentId)
            rows.latestProgress()?.let { latest ->
                // The sent mark also covers a send that got no answer, whose op
                // is still queued, so it takes both to call it acknowledged.
                val sentAtMs = rows.first { it.fileId == latest.fileId }.serverUpdatedAtMs
                val queued = userStateDao
                    .pendingProgressForContentIds(snapshot.serverId, accountId, profileId, listOf(contentId), includeSent = true)
                    .any { it.fileId == latest.fileId }
                val acknowledged = sentAtMs != null && !queued
                latest.copy(
                    acknowledged = acknowledged,
                    seenOnServer = acknowledged && sentAtMs > latest.sampledAtMs,
                )
            }
        }
    }

    override suspend fun markSeenOnServer(contentId: String, place: LocalPlaybackProgress) {
        val snapshot = snapshotProvider() ?: return
        val profileId = snapshot.profileId ?: return
        userStateDao.markPlaybackProgressSeen(
            snapshot.serverId, snapshot.accountId.orEmpty(), profileId, contentId, place.fileId, place.sampledAtMs,
        )
    }

    override suspend fun localPlaybackProgress(contentId: String, includeSent: Boolean): LocalPlaybackProgress? =
        localPlaybackProgressForContent(listOf(contentId), includeSent)[contentId]

    override suspend fun clearLocalPlaybackProgressBefore(
        contentIds: List<String>,
        admittedAtMs: Long,
        identityGeneration: Long,
    ) {
        if (contentIds.isEmpty()) return
        val snapshot = snapshotProvider() ?: return
        if (snapshot.isIdentityGenerationStamped && snapshot.identityGeneration != identityGeneration) return
        val profileId = snapshot.profileId ?: return
        db.withTransaction {
            val clearedAtMs = now()
            contentIds.distinct().forEach { contentId ->
                userStateDao.clearPlaybackProgressBefore(snapshot.serverId, snapshot.accountId.orEmpty(), profileId, contentId, admittedAtMs, clearedAtMs)
            }
        }
    }

    override suspend fun localPlaybackProgressForContent(
        contentIds: List<String>,
        includeSent: Boolean,
    ): Map<String, LocalPlaybackProgress> {
        if (contentIds.isEmpty()) return emptyMap()
        val snapshot = snapshotProvider() ?: return emptyMap()
        val profileId = snapshot.profileId ?: return emptyMap()
        return contentIds.distinct().chunked(MAX_IN_LIST_IDS)
            .flatMap { userStateDao.pendingProgressForContentIds(snapshot.serverId, snapshot.accountId.orEmpty(), profileId, it, includeSent) }
            .groupBy { it.contentId }
            .mapValues { (_, rows) -> rows.latestProgress() }
            .filterValues { it != null }
            .mapValues { (_, value) -> value!!.copy(serverTimeMs = serverClock.timeOf(DeviceMoment(value.sampledAtMs), snapshot.serverId)) }
    }

    override suspend fun recordAudioTrackSelection(
        contentId: String,
        fileId: Int,
        audioFingerprint: String?,
    ) {
        recordSingleTrackSelection(
            contentId = contentId,
            fileId = fileId,
            update = { it.copy(audioFingerprint = audioFingerprint?.trim()?.takeIf { value -> value.isNotBlank() }) },
        )
    }

    override suspend fun recordSubtitleTrackSelection(
        contentId: String,
        fileId: Int,
        subtitleFingerprint: String?,
    ) {
        recordSingleTrackSelection(
            contentId = contentId,
            fileId = fileId,
            update = { it.copy(subtitleFingerprint = subtitleFingerprint?.trim()?.takeIf { value -> value.isNotBlank() }) },
        )
    }

    override suspend fun recordTrackSelection(
        contentId: String,
        fileId: Int,
        audioUpdate: TrackSelectionFingerprintUpdate,
        subtitleUpdate: TrackSelectionFingerprintUpdate,
    ) {
        if (contentId.isBlank()) return
        val snapshot = snapshotProvider() ?: return
        val serverId = snapshot.serverId
        val profileId = snapshot.profileId ?: return
        recordTrackSelectionOwned(
            serverId = serverId,
            accountId = snapshot.accountId.orEmpty(),
            profileId = profileId,
            contentId = contentId,
            fileId = fileId,
            audioUpdate = audioUpdate,
            subtitleUpdate = subtitleUpdate,
        )
    }

    override suspend fun recordTrackSelection(
        scope: PlaybackWriteScope,
        contentId: String,
        fileId: Int,
        audioUpdate: TrackSelectionFingerprintUpdate,
        subtitleUpdate: TrackSelectionFingerprintUpdate,
    ): Boolean {
        val current = snapshotProvider() ?: return false
        if (current.serverId != scope.serverId ||
            current.profileId != scope.profileId ||
            current.credentialGenerationId != scope.credentialGenerationId ||
            current.identityGeneration != scope.identityGeneration
        ) return false

        return recordTrackSelectionOwned(
            serverId = scope.serverId,
            accountId = current.accountId.orEmpty(),
            profileId = scope.profileId,
            contentId = contentId,
            fileId = fileId,
            audioUpdate = audioUpdate,
            subtitleUpdate = subtitleUpdate,
        )
    }

    private suspend fun recordTrackSelectionOwned(
        serverId: String,
        accountId: String,
        profileId: String,
        contentId: String,
        fileId: Int,
        audioUpdate: TrackSelectionFingerprintUpdate,
        subtitleUpdate: TrackSelectionFingerprintUpdate,
    ): Boolean {
        if (contentId.isBlank()) return false
        val nowMs = now()

        db.withTransaction {
            val existing = userStateDao.get(serverId, accountId, profileId, contentId, fileId)
            val row = existing ?: UserItemStateEntity(
                serverId = serverId,
                accountId = accountId,
                profileId = profileId,
                contentId = contentId,
                fileId = fileId,
                positionSeconds = 0.0,
                durationSeconds = null,
                audioFingerprint = null,
                subtitleFingerprint = null,
                cfi = null,
                readProgress = null,
                clientUpdatedAtMs = nowMs,
                serverUpdatedAtMs = null,
            )
            userStateDao.upsert(
                row.copy(
                    audioFingerprint = audioUpdate.applyTo(row.audioFingerprint),
                    subtitleFingerprint = subtitleUpdate.applyTo(row.subtitleFingerprint),
                    clientUpdatedAtMs = nowMs,
                ),
            )
        }
        return true
    }

    override suspend fun localTrackSelection(contentId: String, fileId: Int): LocalTrackSelection? {
        val snapshot = snapshotProvider() ?: return null
        val profileId = snapshot.profileId ?: return null
        val row = userStateDao.get(snapshot.serverId, snapshot.accountId.orEmpty(), profileId, contentId, fileId) ?: return null
        if (row.audioFingerprint == null && row.subtitleFingerprint == null) return null
        return LocalTrackSelection(
            audioFingerprint = row.audioFingerprint,
            subtitleFingerprint = row.subtitleFingerprint,
        )
    }

    override suspend fun recordEbookProgress(contentId: String, fileId: Int, location: String, progress: Double) {
        val snapshot = snapshotProvider() ?: return
        recordEbookTurn(snapshot, contentId, EbookTurn(fileId, location, progress, serverClock.device.now()), null)
    }

    override suspend fun recordEbookProgress(authority: org.siloserver.silo.network.DurableLoginAuthority,
        contentId: String, turn: EbookTurn) {
        if (authority != ebookAuthorities?.snapshotDurableLoginAuthority()) return
        identityTransitions?.withCurrentGeneration(authority.scope.identityGeneration) {
            recordEbookTurn(authority.scope, contentId, turn, authority.loginId)
        }
    }

    private suspend fun recordEbookTurn(snapshot: AuthScopeSnapshot, contentId: String, turn: EbookTurn, loginId: String?) {
        if (contentId.isBlank() || turn.location.isBlank() || !turn.progress.isFinite()) return
        val profileId = snapshot.profileId ?: return
        val page = turn.copy(progress = turn.progress.coerceIn(0.0, 1.0))
        db.withTransaction {
            val rows = ebookRows(snapshot, profileId, contentId)
            if (rows.lastOrNull()?.isLaterThan(page.at) == true) return@withTransaction
            keepEbookPlaces(snapshot, profileId, contentId, EbookPlaces(
                byFile = rows.placesByFile() + (page.fileId to EbookPlace(page.location, page.progress)),
                lastFileId = page.fileId,
                waiting = page,
            ))
            outboxDao.enqueueCoalescing(
                DirtyOperationEntity(
                    opKind = OutboxOperation.SET_EBOOK_PROGRESS,
                    serverId = snapshot.serverId,
                    accountId = snapshot.accountId.orEmpty(),
                    profileId = profileId,
                    targetContentId = contentId,
                    targetFileId = page.fileId,
                    coalesceKey = "${snapshot.serverId}|${snapshot.accountId.orEmpty()}|$profileId|$contentId|" +
                        OutboxOperation.SET_EBOOK_PROGRESS + (loginId?.let { "|$it" } ?: ""),
                    idempotencyKey = idGenerator(),
                    opVersion = if (loginId == null) 1 else 2,
                    payloadJson = OutboxOperation.encodeEbookProgressPayload(page, loginId, snapshot.serverUrl),
                    createdAtMs = page.at.wallMs,
                ),
            )
        }
    }

    override suspend fun ebookPlaces(contentId: String): EbookPlaces {
        val snapshot = snapshotProvider() ?: return EbookPlaces()
        val profileId = snapshot.profileId ?: return EbookPlaces()
        return db.withTransaction { readEbookPlaces(snapshot, profileId, contentId) }
    }

    override suspend fun ebookPlaceAnswered(contentId: String, waiting: EbookTurn?, server: EbookReaderProgress): EbookPlaces {
        val snapshot = snapshotProvider()
        val profileId = snapshot?.profileId ?: return super.ebookPlaceAnswered(contentId, waiting, server)
        return db.withTransaction {
            val here = readEbookPlaces(snapshot, profileId, contentId)
            val stand = here.copy(waiting = here.waiting ?: waiting)
                .answeredWith(server) { serverClock.timeOf(it, snapshot.serverId) }
            if (stand.waiting == null) {
                // The server would refuse it as older, unless the ebook is marked unread first: then it would come back.
                outboxDao.deletePendingForTargetKind(
                    snapshot.serverId, snapshot.accountId.orEmpty(), profileId, contentId, OutboxOperation.SET_EBOOK_PROGRESS,
                )
            }
            keepEbookPlaces(snapshot, profileId, contentId, stand)
            stand
        }
    }

    override suspend fun waitingEbookPlaces(contentIds: List<String>): Map<String, LocalReading> {
        if (contentIds.isEmpty()) return emptyMap()
        val snapshot = snapshotProvider() ?: return emptyMap()
        val profileId = snapshot.profileId ?: return emptyMap()
        return waitingTurns(snapshot, profileId, contentIds.distinct())
            .mapValues { (_, turn) -> LocalReading(turn.progress, serverClock.timeOf(turn.at, snapshot.serverId)) }
    }

    /** The last page turned to in each of these ebooks that the server may not have yet. */
    private suspend fun waitingTurns(snapshot: AuthScopeSnapshot, profileId: String, contentIds: List<String>): Map<String, EbookTurn> =
        contentIds.chunked(MAX_IN_LIST_IDS)
            .flatMap { outboxDao.waitingEbookTurns(snapshot.serverId, snapshot.accountId.orEmpty(), profileId, it) }
            .mapNotNull { op -> OutboxOperation.ebookTurnOrNull(op.payloadJson, op.createdAtMs)?.let { op.targetContentId to it } }
            .toMap()

    /** The files of an ebook with a place, the one read last at the end. */
    private suspend fun ebookRows(snapshot: AuthScopeSnapshot, profileId: String, contentId: String): List<UserItemStateEntity> =
        userStateDao.getByContent(snapshot.serverId, snapshot.accountId.orEmpty(), profileId, contentId)
            .filter { it.cfi != null }.sortedBy { it.clientUpdatedAtMs }

    private fun List<UserItemStateEntity>.placesByFile(): Map<Int, EbookPlace> =
        associate { it.fileId to EbookPlace(it.cfi.orEmpty(), it.readProgress ?: 0.0, it.serverUpdatedAtMs) }

    /** Whether this last place came after a page turned to [at] that arrives here late. The server's is as late as the server says. */
    private fun UserItemStateEntity.isLaterThan(at: DeviceMoment): Boolean {
        val turnedMs = at.elapsedMs ?: return false
        val savedMs = positionElapsedMs ?: return false
        // Saved before that page, or before the device last booted.
        if (savedMs <= turnedMs || savedMs > (serverClock.device.now().elapsedMs ?: return false)) return false
        return serverUpdatedAtMs?.let { it >= serverClock.timeOf(at, serverId) } ?: true
    }

    private suspend fun readEbookPlaces(snapshot: AuthScopeSnapshot, profileId: String, contentId: String): EbookPlaces {
        val rows = ebookRows(snapshot, profileId, contentId)
        return EbookPlaces(
            byFile = rows.placesByFile(),
            lastFileId = rows.lastOrNull()?.fileId,
            waiting = waitingTurns(snapshot, profileId, listOf(contentId))[contentId],
        )
    }

    /** Stores [places] for what was known of the ebook. Only the file read last has a [UserItemStateEntity.clientUpdatedAtMs]. */
    private suspend fun keepEbookPlaces(snapshot: AuthScopeSnapshot, profileId: String, contentId: String, places: EbookPlaces) {
        val now = serverClock.device.now()
        userStateDao.deleteEbookPlaces(snapshot.serverId, snapshot.accountId.orEmpty(), profileId, contentId)
        places.byFile.forEach { (fileId, place) ->
            val last = fileId == places.lastFileId
            userStateDao.upsert(UserItemStateEntity(
                serverId = snapshot.serverId,
                accountId = snapshot.accountId.orEmpty(),
                profileId = profileId,
                contentId = contentId,
                fileId = fileId,
                positionSeconds = 0.0,
                durationSeconds = null,
                audioFingerprint = null,
                subtitleFingerprint = null,
                cfi = place.location,
                readProgress = place.progress,
                clientUpdatedAtMs = if (last) now.wallMs else 0L,
                serverUpdatedAtMs = place.serverTimeMs,
                positionElapsedMs = places.waiting?.at?.elapsedMs?.takeIf { last } ?: now.elapsedMs,
            ))
        }
    }

    override suspend fun resolve(handle: OutboxHandle, outcome: WriteOutcome) {
        if (handle.opId < 0) return
        when (outcome) {
            // Acked: normally drop the op. A watched mutation recorded while an
            // older position was already in flight stays queued for one final,
            // idempotent replay so that position cannot land last and resurrect
            // Continue Watching.
            WriteOutcome.SYNCED -> {
                val op = outboxDao.getById(handle.opId)
                val requiresReplay = op?.takeIf { it.opKind == OutboxOperation.SET_WATCHED }
                    ?.let { runCatching { OutboxOperation.decodeWatchedPayload(it.payloadJson).requiresReplay }.getOrDefault(false) }
                    ?: false
                if (requiresReplay) syncScheduler.requestSync()
                else outboxDao.deleteById(handle.opId)
            }
            // Rejected for good: drop the op AND revert the optimistic projection
            // field so the card overlay defers to server state (no fake local state
            // across cold starts).
            WriteOutcome.TERMINAL -> db.withTransaction {
                outboxDao.getById(handle.opId)?.let {
                    if (outboxDao.countNewerPending(it.coalesceKey, it.id) == 0) {
                        contentDao.revertForTerminalOp(it)
                        userStateDao.restorePlaybackProgressForTerminalOp(it)
                    }
                }
                outboxDao.deleteById(handle.opId)
            }
            // Transient: leave the pending op and ask the sync engine to drain it.
            // Triggered here (not in record()) so it can't race the inline call.
            WriteOutcome.RETRIABLE -> syncScheduler.requestSync()
        }
    }

    override suspend fun localContentStates(contentIds: List<String>): Map<String, LocalContentState> {
        if (contentIds.isEmpty()) return emptyMap()
        val snapshot = snapshotProvider() ?: return emptyMap()
        val profileId = snapshot.profileId ?: return emptyMap()
        val accountId = snapshot.accountId.orEmpty()
        val rows = contentIds.distinct().chunked(MAX_IN_LIST_IDS)
            .flatMap { contentDao.getForContentIds(snapshot.serverId, accountId, profileId, it) }
        val watchedIds = rows.filter { it.watched != null }.map { it.contentId }
        val pending = watchedIds.chunked(MAX_IN_LIST_IDS)
            .flatMapTo(HashSet()) { outboxDao.contentIdsWithUnackedWatched(snapshot.serverId, accountId, profileId, it) }
        return rows.associate {
            it.contentId to LocalContentState(
                watched = it.watched,
                favorite = null,
                watchedPending = it.contentId in pending,
                watchedAtMs = it.watchedUpdatedAtMs,
            )
        }
    }

    override suspend fun contentIdsWithPendingOrNewerUserState(contentIds: List<String>, sinceMs: Long): Set<String> {
        val snapshot = snapshotProvider() ?: return emptySet()
        val profileId = snapshot.profileId ?: return emptySet()
        // The UNION binds the ID list three times; stay below SQLite's older 999-variable limit.
        return contentIds.distinct().chunked(MAX_IN_LIST_IDS / 3).flatMap {
            outboxDao.contentIdsWithPendingOrNewerUserState(snapshot.serverId, snapshot.accountId.orEmpty(), profileId, it, sinceMs)
        }.toSet()
    }

    override suspend fun hasWatchedMarkSince(sinceMs: Long): Boolean {
        val snapshot = snapshotProvider() ?: return false
        val profileId = snapshot.profileId ?: return false
        return contentDao.hasWatchedMarkSince(snapshot.serverId, snapshot.accountId.orEmpty(), profileId, sinceMs)
    }

    // The queue says it, not the stored position: that stays after the server has the play, moves back
    // on a rewatch, and can belong to one part of a book.
    override fun finishedPlaysWaiting(): Flow<Map<String, Boolean>> = flow {
        val snapshot = snapshotProvider()
        val profileId = snapshot?.profileId ?: return@flow emit(emptyMap())
        emitAll(
            outboxDao.queuedPositionsSinceMark(snapshot.serverId, snapshot.accountId.orEmpty(), profileId).map { queued ->
                queued.sortedBy { it.createdAtMs }.groupBy({ it.targetContentId }) {
                    val (position, duration) = OutboxOperation.decodePositionPayload(it.payloadJson)
                    duration != null && position > duration * FINISHED_FRACTION
                }.filterValues { finished -> finished.any { it } }.mapValues { (_, finished) -> !finished.last() }
            },
        )
    }.distinctUntilChanged()

    private suspend fun record(
        contentId: String,
        opKind: String,
        payloadJson: String,
        clearPlaybackProgress: Boolean = false,
        applyField: (ContentItemStateEntity) -> ContentItemStateEntity,
    ): OutboxHandle {
        val snapshot = snapshotProvider() ?: return OutboxHandle.NONE
        val serverId = snapshot.serverId
        val accountId = snapshot.accountId.orEmpty()
        val profileId = snapshot.profileId ?: return OutboxHandle.NONE
        val nowMs = now()

        var opId = OutboxHandle.NONE.opId
        db.withTransaction {
            // Read-modify-write so a single-field mutation (e.g. favorite) does
            // not clobber another field (e.g. an existing rating) on the row.
            val existing = contentDao.get(serverId, accountId, profileId, contentId)
                ?: ContentItemStateEntity(
                    serverId = serverId,
                    accountId = accountId,
                    profileId = profileId,
                    contentId = contentId,
                    watched = null,
                    ratingValue = null,
                    favorite = null,
                    clientUpdatedAtMs = nowMs,
                    serverUpdatedAtMs = null,
                )
            contentDao.upsert(applyField(existing).copy(clientUpdatedAtMs = nowMs,
                watchedUpdatedAtMs = if (opKind == OutboxOperation.SET_WATCHED) nowMs else existing.watchedUpdatedAtMs))

            var operationPayload = payloadJson
            if (clearPlaybackProgress) {
                val watchedCoalesceKey = "$serverId|$accountId|$profileId|$contentId|${OutboxOperation.SET_WATCHED}"
                // An older watched mutation may already be in flight. Preserve
                // its rollback data too: if it fails after this newer intent is
                // queued, the older op deliberately defers rollback to us.
                val inheritedPayload = outboxDao.getLatestByCoalesceKey(watchedCoalesceKey)
                    ?.let { runCatching { OutboxOperation.decodeWatchedPayload(it.payloadJson) }.getOrNull() }
                val clearedByFile = inheritedPayload?.clearedProgress
                    .orEmpty()
                    .associateByTo(linkedMapOf()) { it.fileId }
                userStateDao.getByContent(serverId, accountId, profileId, contentId)
                    .filter { it.positionSeconds > 0.0 }
                    .forEach { row ->
                        clearedByFile[row.fileId] = OutboxOperation.ClearedPlaybackProgress(
                            fileId = row.fileId,
                            positionSeconds = row.positionSeconds,
                            previousClientUpdatedAtMs = row.clientUpdatedAtMs,
                            previousPositionUpdatedAtMs = row.positionUpdatedAtMs,
                            clearedAtMs = nowMs,
                        )
                    }
                val hasInFlightPosition = outboxDao.countInFlightForTargetKind(
                    serverId = serverId,
                    accountId = accountId,
                    profileId = profileId,
                    contentId = contentId,
                    opKind = OutboxOperation.SET_POSITION,
                ) > 0
                outboxDao.deletePendingForTargetKind(
                    serverId = serverId,
                    accountId = accountId,
                    profileId = profileId,
                    contentId = contentId,
                    opKind = OutboxOperation.SET_POSITION,
                )
                userStateDao.clearPlaybackProgress(serverId, accountId, profileId, contentId, nowMs)
                operationPayload = OutboxOperation.encodeWatchedPayload(
                    OutboxOperation.WatchedPayload(
                        watched = OutboxOperation.decodeBooleanPayload(payloadJson),
                        clearedProgress = clearedByFile.values.toList(),
                        requiresReplay = inheritedPayload?.requiresReplay == true || hasInFlightPosition,
                    ),
                )
            }

            opId = outboxDao.enqueueCoalescing(
                DirtyOperationEntity(
                    opKind = opKind,
                    serverId = serverId,
                    accountId = accountId,
                    profileId = profileId,
                    targetContentId = contentId,
                    targetFileId = null,
                    coalesceKey = "$serverId|$accountId|$profileId|$contentId|$opKind",
                    idempotencyKey = idGenerator(),
                    payloadJson = operationPayload,
                    createdAtMs = nowMs,
                    nextAttemptAtMs = nowMs,
                ),
            )
        }
        return OutboxHandle(opId, snapshot)
    }

    private suspend fun recordSingleTrackSelection(
        contentId: String,
        fileId: Int,
        update: (UserItemStateEntity) -> UserItemStateEntity,
    ) {
        if (contentId.isBlank()) return
        val snapshot = snapshotProvider() ?: return
        val serverId = snapshot.serverId
        val accountId = snapshot.accountId.orEmpty()
        val profileId = snapshot.profileId ?: return
        val nowMs = now()

        db.withTransaction {
            val existing = userStateDao.get(serverId, accountId, profileId, contentId, fileId)
            val row = existing ?: UserItemStateEntity(
                serverId = serverId,
                accountId = accountId,
                profileId = profileId,
                contentId = contentId,
                fileId = fileId,
                positionSeconds = 0.0,
                durationSeconds = null,
                audioFingerprint = null,
                subtitleFingerprint = null,
                cfi = null,
                readProgress = null,
                clientUpdatedAtMs = nowMs,
                serverUpdatedAtMs = null,
            )
            userStateDao.upsert(update(row).copy(clientUpdatedAtMs = nowMs))
        }
    }
}

private fun TrackSelectionFingerprintUpdate.applyTo(current: String?): String? =
    when (this) {
        TrackSelectionFingerprintUpdate.Preserve -> current
        TrackSelectionFingerprintUpdate.Clear -> null
        is TrackSelectionFingerprintUpdate.Set -> fingerprint.trim()
    }

// Android 11 and older SQLite reject statements with more than 999 bind
// variables, and a customized Home can hold more distinct items than that.
// Batches stay under the limit alongside the serverId/profileId arguments.
private const val MAX_IN_LIST_IDS = 900

/** The server's own default for when a title counts as watched, or an ebook as read. */
private const val FINISHED_FRACTION = 0.9

// Newest local write wins — NOT the furthest position. Picking the max
// position made a deliberate backward seek (or an old row for a different
// file version) permanently shadow the real resume point.
// Ordered by when the position was played rather than the row's last touch,
// which track-selection edits also bump.
internal fun List<UserItemStateEntity>.latestProgress(): LocalPlaybackProgress? =
    filter { it.positionSeconds.isFinite() && it.positionSeconds > 0.0 }
        .maxWithOrNull(
            compareBy<UserItemStateEntity> { it.playedAtMs() }
                .thenBy { it.positionSeconds }
                // Deterministic final tiebreak so equal-stamped rows across
                // file versions can't flip-flop between reads.
                .thenBy { it.fileId },
        )
        ?.let {
            LocalPlaybackProgress(
                fileId = it.fileId,
                positionSeconds = it.positionSeconds,
                durationSeconds = it.durationSeconds,
                sampledAtMs = it.playedAtMs(),
            )
        }

/** Rows written before positionUpdatedAtMs existed fall back to clientUpdatedAtMs. */
private fun UserItemStateEntity.playedAtMs(): Long = positionUpdatedAtMs ?: clientUpdatedAtMs

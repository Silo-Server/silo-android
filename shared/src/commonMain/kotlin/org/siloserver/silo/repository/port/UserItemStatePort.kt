package org.siloserver.silo.repository.port

import org.siloserver.silo.model.ebook.EbookReaderProgress
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.siloserver.silo.network.AuthScopeSnapshot

data class PlaybackWriteScope(
    val serverId: String,
    val profileId: String,
    val credentialGenerationId: String?,
    val identityGeneration: Long,
)

sealed interface TrackSelectionFingerprintUpdate {
    data object Preserve : TrackSelectionFingerprintUpdate
    data object Clear : TrackSelectionFingerprintUpdate

    data class Set(val fingerprint: String) : TrackSelectionFingerprintUpdate {
        init {
            require(fingerprint.isNotBlank()) { "Track-selection fingerprint must not be blank" }
        }
    }
}

/**
 * Local-first side-channel for **content-level** user-state mutations
 * (watched / favorite / rating). The strangler entry point for Track B:
 * [org.siloserver.silo.repository.PersonalDataRepository] records each mutation
 * through this port (optimistic local projection + a durable outbox op) before
 * calling the server, then [resolve]s the op with the network outcome.
 *
 * The port lives in `commonMain` so the shared repository can depend on it; the
 * real Room-backed implementation is Android-only and bound in the platform DI
 * module. On any target without that binding (commonMain tests), the
 * [NoOpUserItemStatePort] default keeps behaviour exactly network-only.
 *
 * Contract: `record*` persists the projection + a pending outbox op atomically
 * and returns a [OutboxHandle]; the caller then calls [resolve] with the
 * server result so the op can be acked, kept for retry, or dropped.
 */
interface UserItemStatePort {
    /** Persist before dispatch; null means missing authority or an unresolved predecessor. */
    suspend fun beginPersonalWrite(command: PersonalWrite): PersonalWriteHandle? = null
    /** Only a verified 204 projects the command locally and releases the journal row. */
    suspend fun completePersonalWrite(handle: PersonalWriteHandle) {}
    /**
     * Releases the journal row without projecting. Watched and rating writes are
     * idempotent desired-state writes, so an unacknowledged attempt is simply
     * retried by the next user action rather than blocking the item.
     */
    suspend fun abandonPersonalWrite(handle: PersonalWriteHandle) {}


    /** rating `null` clears the rating. */
    suspend fun recordWatched(contentId: String, watched: Boolean): OutboxHandle
    suspend fun recordFavorite(contentId: String, favorite: Boolean): OutboxHandle
    suspend fun recordRating(contentId: String, rating: Int?): OutboxHandle

    /** Reconcile the enqueued op with the inline network result. */
    suspend fun resolve(handle: OutboxHandle, outcome: WriteOutcome)

    /**
     * Records a local position only: an audiobook download opened offline whose
     * file isn't known to be the whole book. Nothing is queued for the server
     * and it never overrides the server's answer on cards or detail. Read back
     * by [localPositionForContent]. No-op on the default port.
     */
    suspend fun recordPosition(
        contentId: String,
        fileId: Int,
        positionSeconds: Double,
        durationSeconds: Double?,
    ) {
    }

    /**
     * Records a position the server doesn't get from a playback session, and
     * queues it with its event time, only while the captured playback identity
     * is still current: downloaded (local-file) playback, and every audiobook,
     * whose whole-book place no session reports. Streamed video never calls this.
     * [eventTimeMs] is when the sample was taken (default: now). Samples from one
     * playback run, identified by [runStartedAtMs], coalesce to the latest; each
     * run's last sample is sent, so a finished offline watch reaches the server
     * even if a rewatch follows before reconnecting. [reachedEndCredits] marks a
     * sample at or past the file's end credits: the server receives the full
     * [durationSeconds] for it, so it counts the title watched, while the local
     * resume point stays at [positionSeconds]. Returns true only when the write
     * was accepted.
     */
    suspend fun recordPosition(
        scope: PlaybackWriteScope,
        contentId: String,
        fileId: Int,
        positionSeconds: Double,
        durationSeconds: Double?,
        eventTimeMs: Long? = null,
        runStartedAtMs: Long? = null,
        reachedEndCredits: Boolean = false,
    ): Boolean = false

    /**
     * The download playback position for this file that is still waiting to reach
     * the server, or null. Lets the player resume a download from the newest
     * on-device position while it is unsynced. [includeSent] also counts one
     * sent without an answer, for a caller with no server answer to read
     * (offline). No-op (null) on the default port.
     */
    suspend fun localPosition(contentId: String, fileId: Int, includeSent: Boolean = false): Double? = null

    /**
     * The newest locally-recorded position across all files of a content item,
     * with when it was taken and whether the server acknowledged it. For
     * content-level resume (audiobooks), where the playing file id isn't known
     * yet and a place the server holds may be newer. No-op (null) on the
     * default port.
     */
    suspend fun localPositionForContent(contentId: String): LocalPlaybackProgress? = null

    /**
     * The book's detail showed [place], or a newer one: from then on a missing
     * one means it was cleared. A new sample starts over.
     */
    suspend fun markSeenOnServer(contentId: String, place: LocalPlaybackProgress) {}

    /**
     * The download playback position for a content item that is still waiting to
     * reach the server, including the file that produced it. Once the server
     * accepts it, this is null and the server's answer stands.
     */
    suspend fun localPlaybackProgress(contentId: String, includeSent: Boolean = false): LocalPlaybackProgress? = null

    /** Batched [localPlaybackProgress] for card/detail overlays. */
    suspend fun localPlaybackProgressForContent(
        contentIds: List<String>,
        includeSent: Boolean = false,
    ): Map<String, LocalPlaybackProgress> = emptyMap()

    /**
     * Clears local resume samples recorded before [admittedAtMs] for [contentIds].
     * A season or series watched write names only its parent, so the episodes it
     * reached keep their local progress unless the caller clears it here.
     * [identityGeneration] is the write's; nothing is cleared once the active
     * server, account, or profile has changed since.
     */
    suspend fun clearLocalPlaybackProgressBefore(
        contentIds: List<String>,
        admittedAtMs: Long,
        identityGeneration: Long,
    ) {}

    /**
     * Durably record per-file track selections. These are local-only hints for
     * future playback starts, stored as stable fingerprints rather than raw UI
     * ordinals so they survive track-list reordering. They do not enqueue a
     * server outbox op because the server currently models track choices as
     * playback-session inputs, not user state.
     */
    suspend fun recordAudioTrackSelection(contentId: String, fileId: Int, audioFingerprint: String?) {
    }

    suspend fun recordSubtitleTrackSelection(contentId: String, fileId: Int, subtitleFingerprint: String?) {
    }

    suspend fun recordTrackSelection(
        contentId: String,
        fileId: Int,
        audioFingerprint: String?,
        subtitleFingerprint: String?,
    ) {
        recordTrackSelection(
            contentId = contentId,
            fileId = fileId,
            audioUpdate = audioFingerprint.toTrackSelectionFingerprintUpdate(),
            subtitleUpdate = subtitleFingerprint.toTrackSelectionFingerprintUpdate(),
        )
    }

    suspend fun recordTrackSelection(
        contentId: String,
        fileId: Int,
        audioUpdate: TrackSelectionFingerprintUpdate,
        subtitleUpdate: TrackSelectionFingerprintUpdate,
    ) {
        when (audioUpdate) {
            TrackSelectionFingerprintUpdate.Preserve -> Unit
            TrackSelectionFingerprintUpdate.Clear ->
                recordAudioTrackSelection(contentId, fileId, null)
            is TrackSelectionFingerprintUpdate.Set ->
                recordAudioTrackSelection(contentId, fileId, audioUpdate.fingerprint.trim())
        }
        when (subtitleUpdate) {
            TrackSelectionFingerprintUpdate.Preserve -> Unit
            TrackSelectionFingerprintUpdate.Clear ->
                recordSubtitleTrackSelection(contentId, fileId, null)
            is TrackSelectionFingerprintUpdate.Set ->
                recordSubtitleTrackSelection(contentId, fileId, subtitleUpdate.fingerprint.trim())
        }
    }

    /**
     * Records a final track selection only while the auth identity captured for
     * this playback remains current. Returns true when the write was accepted.
     */
    suspend fun recordTrackSelection(
        scope: PlaybackWriteScope,
        contentId: String,
        fileId: Int,
        audioUpdate: TrackSelectionFingerprintUpdate,
        subtitleUpdate: TrackSelectionFingerprintUpdate,
    ): Boolean = false

    suspend fun localTrackSelection(contentId: String, fileId: Int): LocalTrackSelection? = null

    /**
     * Durably record ebook reading position (CFI [location] + [progress] 0..1) for
     * offline-safe resume + sync. Like [recordPosition] there is no inline call:
     * the local file-level projection (cfi/readProgress) is the resume source and a
     * single content-level op drains via the monotonic-guarded ebook sync (the
     * drain only pushes when local progress exceeds the server's, so a stale replay
     * never rewinds reading position). No-op on the default port.
     */
    suspend fun recordEbookProgress(
        contentId: String,
        fileId: Int,
        location: String,
        progress: Double,
    ) {
    }

    /** V2 event: capture authority and event time before queuing any delayed work. */
    suspend fun recordEbookProgress(authority: org.siloserver.silo.network.DurableLoginAuthority,
        contentId: String, fileId: Int, location: String, progress: Double, eventTimeMs: Long) {}

    /** Locally-recorded ebook resume point for a file, or null. No-op (null) by default. */
    suspend fun localEbookProgress(contentId: String, fileId: Int): EbookLocalProgress? = null

    /** Ebook places still waiting to reach the server, by content ID, for cards. Read back per file by [localEbookProgress]. */
    suspend fun pendingEbookProgressForContent(contentIds: List<String>): Map<String, EbookLocalProgress> = emptyMap()

    /**
     * The server named these times for its places in these ebooks. Whatever is
     * read here from now on is newer, so it is stamped later than them, also by
     * a clock that is slow.
     */
    suspend fun noteEbookPlacesOnServer(readAtMsByContentId: Map<String, Long>) {}

    /** Keeps the server's [place] in an ebook, unless a newer one is stored here: without the server it opens there too. */
    suspend fun keepEbookPlaceFromServer(contentId: String, place: EbookReaderProgress) {}

    /**
     * Local optimistic content-level state (watched/favorite) for the given content
     * ids, for overlaying onto displayed cards so a mutation — especially one made
     * offline — reflects immediately instead of the stale server snapshot baked into
     * a cached card. Batched (one query). Empty map by default / unknown ids absent.
     */
    suspend fun localContentStates(contentIds: List<String>): Map<String, LocalContentState> = emptyMap()

    /** Local writes that must take precedence over a server read started at [sinceMs]. */
    suspend fun contentIdsWithPendingOrNewerUserState(contentIds: List<String>, sinceMs: Long): Set<String> = emptySet()

    /** Whether the open profile marked anything watched or unwatched here since [sinceMs], a whole season or series included. */
    suspend fun hasWatchedMarkSince(sinceMs: Long): Boolean = false

    /**
     * Downloads the open profile played to the end here and the server doesn't know about yet.
     * One leaves once the server has the play, or when it's marked watched or unwatched here.
     * True for one that has been started again since.
     */
    fun finishedPlaysWaiting(): Flow<Map<String, Boolean>> = flowOf(emptyMap())
}

/**
 * Local optimistic content-level state; null fields = "no local opinion" (defer to server).
 *
 * [watchedPending] is true while the server has not acknowledged the local
 * [watched] value yet (an unresolved watched op is still in the outbox). The
 * projection row outlives the acknowledgement, so a [watched] value alone does
 * not say whether the server's episode counts already reflect it, or whether
 * the title was played somewhere since. [watchedAtMs] is when it was marked, to
 * compare with when the server was read.
 */
data class LocalContentState(
    val watched: Boolean?,
    val favorite: Boolean?,
    val watchedPending: Boolean = false,
    val watchedAtMs: Long? = null,
) {
    /**
     * Whether [watched] still replaces what the server said in a read that started at [readAtMs], or null when it was
     * never read: until the server has the mark and has been read since. The one rule for cards and for downloads.
     */
    fun markStands(readAtMs: Long?): Boolean = readAtMs == null || watchedPending || (watchedAtMs ?: 0L) >= readAtMs
}

/** Local per-file track choices; null fields mean "no local override". */
data class LocalTrackSelection(val audioFingerprint: String?, val subtitleFingerprint: String?)

/**
 * Local ebook resume point: CFI [location] + [progress] fraction (0..1), read at
 * [readAtMs]: this device's time, or just after the server's place it follows,
 * whichever is later. [onServer] once the server has shown this place or a newer one.
 */
data class EbookLocalProgress(val location: String, val progress: Double, val readAtMs: Long = 0L, val onServer: Boolean = false) {
    /**
     * Newer than what the server has from [serverReadAt], an ISO time. When the
     * server has nothing: unless it had this place, which was then cleared.
     */
    fun isNewerThan(serverReadAt: String?): Boolean = if (serverReadAt == null) !onServer else isNewerPlace(readAtMs, serverReadAt)
}

/** Whether a place taken here at [takenAtMs] is newer than the server's from [serverTime], an ISO time. Without one, it is. */
internal fun isNewerPlace(takenAtMs: Long, serverTime: String?): Boolean = takenAtMs > (serverTime.toEpochMsOrNull() ?: return true)

/** An ISO time from the server, or null when it sent none. */
fun String?.toEpochMsOrNull(): Long? = this?.let { runCatching { Instant.parse(it).toEpochMilliseconds() }.getOrNull() }

/** The places this device saved in an ebook's files, by file ID. */
suspend fun UserItemStatePort.localEbookPlaces(contentId: String, fileIds: List<Int>): Map<Int, EbookLocalProgress> =
    fileIds.mapNotNull { fileId -> localEbookProgress(contentId, fileId)?.let { fileId to it } }.toMap()

/**
 * The file of an ebook that was read last: the newest of the places this device
 * saved, by file ID, unless [server]'s is newer. Null when nobody has read it.
 */
fun lastReadEbookFile(local: Map<Int, EbookLocalProgress>, server: EbookReaderProgress?): Int? {
    val (fileId, place) = local.maxByOrNull { it.value.readAtMs } ?: return server?.fileId
    return if (server == null || place.isNewerThan(server.updatedAt)) fileId else server.fileId
}

/** Local video/audio resume point that has not necessarily synced to the server yet. */
data class LocalPlaybackProgress(
    val fileId: Int,
    val positionSeconds: Double,
    val durationSeconds: Double?,
    /** When the position was taken, by this device's clock. */
    val sampledAtMs: Long = 0L,
    /**
     * The server accepted this very sample, which doesn't mean it kept it.
     * This and [seenOnServer] are set only by [UserItemStatePort.localPositionForContent].
     */
    val acknowledged: Boolean = false,
    /** [UserItemStatePort.markSeenOnServer] was called for it since. */
    val seenOnServer: Boolean = false,
)

/**
 * Opaque reference to an enqueued outbox op. [NONE] means nothing was recorded
 * (e.g. no active server/profile scope, or the no-op port) — [resolve] ignores it.
 *
 * [scope] is the auth snapshot captured atomically when the op was recorded.
 * The repository pins the inline network call to it so a server/profile switch
 * between recording and sending can't route the write to the wrong account (and
 * then false-ack/delete the op). Null for the no-op port (single-scope) →
 * unpinned, preserving the original behaviour.
 */
data class OutboxHandle(val opId: Long, val scope: AuthScopeSnapshot? = null) {
    companion object {
        val NONE = OutboxHandle(-1L)
    }
}

/**
 * What the inline network call told us about a recorded op:
 * - [SYNCED] — server accepted it; delete the op (Task 5 must not replay it).
 * - [RETRIABLE] — transient (no network / 5xx / 408 / 429); keep it pending.
 * - [TERMINAL] — server rejected it (4xx); drop the op so a doomed write is not replayed.
 */
enum class WriteOutcome { SYNCED, RETRIABLE, TERMINAL }

private fun String?.toTrackSelectionFingerprintUpdate(): TrackSelectionFingerprintUpdate =
    this
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let(TrackSelectionFingerprintUpdate::Set)
        ?: TrackSelectionFingerprintUpdate.Clear

/** Network-only behaviour: records nothing, resolves to nothing. */
object NoOpUserItemStatePort : UserItemStatePort {
    override suspend fun recordWatched(contentId: String, watched: Boolean) = OutboxHandle.NONE
    override suspend fun recordFavorite(contentId: String, favorite: Boolean) = OutboxHandle.NONE
    override suspend fun recordRating(contentId: String, rating: Int?) = OutboxHandle.NONE
    override suspend fun resolve(handle: OutboxHandle, outcome: WriteOutcome) {}
}

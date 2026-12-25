package org.siloserver.silo.common.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index

/**
 * Local-first projection of **file-level** user state — resume position, track
 * selections, and ebook reading position.
 *
 * Identity is `(serverId, accountId, profileId, contentId, fileId)` because
 * Silo scopes all user state by server + account + profile (see `ScopedJsonFileStore` and
 * `DownloadStorage`), and progress/track/CFI are file-level (a multi-file
 * content item — e.g. a movie with multiple versions, or an audiobook with
 * many tracks — has independent positions per file).
 *
 * Content-level state (watched / rating / favorite) lives in a separate
 * [ContentItemStateEntity] keyed `(serverId, profileId, contentId)`: those
 * server APIs are keyed by item id only (no fileId), and the mutations can
 * fire before any file row exists, so they do not belong on a file row.
 *
 * Track selections are stored as **stable fingerprints**
 * `(index|language|codec|title|forced)` rather than raw UI indices, so a
 * selection survives a re-extracted track list whose ordering changed.
 *
 * `clientUpdatedAtMs` drives last-writer-wins + resume scans; `serverUpdatedAtMs`
 * marks a position the server has: null until it was sent, then the sample's own
 * time, and later than that once the server showed it back. An ebook keeps the
 * newest time the server named for its place there, on the row [NO_FILE].
 */
@Entity(
    tableName = "user_item_state",
    primaryKeys = ["serverId", "accountId", "profileId", "contentId", "fileId"],
    indices = [
        Index(value = ["serverId", "accountId", "profileId", "contentId"]),
        Index(value = ["serverId", "accountId", "profileId", "clientUpdatedAtMs"]),
    ],
)
data class UserItemStateEntity(
    val serverId: String,
    /** Saved account ([org.siloserver.silo.model.server.AccountEntry.localAccountId]); '' = written before accounts existed. */
    @ColumnInfo(defaultValue = "")
    val accountId: String,
    val profileId: String,
    val contentId: String,
    val fileId: Int,
    val positionSeconds: Double,
    val durationSeconds: Double?,
    // Stable selection fingerprints: (index|language|codec|title|forced), not raw UI index.
    val audioFingerprint: String?,
    val subtitleFingerprint: String?,
    val cfi: String?,
    val readProgress: Double?,
    val clientUpdatedAtMs: Long,
    val serverUpdatedAtMs: Long?,
    /** Timestamp of the watch/progress mutation, excluding ratings and track choices. */
    val positionUpdatedAtMs: Long? = null,
    /** The device's time since boot when the position was saved, which a changed clock doesn't touch. Null when it isn't known. */
    val positionElapsedMs: Long? = null,
) {
    companion object {
        /** The row of what is known about an ebook whichever of its files is open. */
        const val NO_FILE = 0
    }
}

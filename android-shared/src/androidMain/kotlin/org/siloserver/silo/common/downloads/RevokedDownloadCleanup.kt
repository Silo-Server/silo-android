package org.siloserver.silo.common.downloads

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.siloserver.silo.repository.port.RevokedDownloadCleanupPort

/**
 * Deletes this device's copy of a download that the user deleted or an
 * administrator revoked: stops its transfer, then removes the media file,
 * offline assets and metadata row under the slot lock, so a subtitle refresh
 * can't write them back. A slot now holding another download of the same file
 * is left alone.
 */
class RevokedDownloadCleanup(
    private val context: Context,
    private val storage: DownloadStorage,
    private val metadataStore: DownloadMetadataStore,
) : RevokedDownloadCleanupPort {

    override suspend fun removeLocalCopy(serverId: String, accountId: String, profileId: String, recordId: String, mediaFileId: Int): Boolean {
        DownloadWorker.cancelTransferAndAwait(context, recordId)
        return DownloadSlotLocks.of(serverId, accountId, profileId, mediaFileId).withLock {
            removeLocked(serverId, accountId, profileId, recordId, mediaFileId)
        }
    }

    /** [removeLocalCopy] for a caller that holds the slot's lock and knows that no transfer runs. */
    suspend fun removeLocked(serverId: String, accountId: String, profileId: String, recordId: String, mediaFileId: Int): Boolean {
        val row = metadataStore.readSidecar(serverId, accountId, profileId, mediaFileId)
        if (row != null && row.record.id != recordId) return true
        suspend fun deleteBytes() = withContext(Dispatchers.IO) {
            storage.delete(serverId, accountId, profileId, mediaFileId) ||
                !storage.exists(serverId, accountId, profileId, mediaFileId)
        }
        // A new download writes its row without this lock, so check the row again with the removal.
        return if (row == null) deleteBytes()
        else metadataStore.completePendingDeletion(serverId, accountId, profileId, mediaFileId, recordId) { deleteBytes() }
    }
}

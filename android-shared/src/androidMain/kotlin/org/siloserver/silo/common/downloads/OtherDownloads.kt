package org.siloserver.silo.common.downloads

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.siloserver.silo.common.player.ActivePlaybackFile
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.repository.port.RevokedDownloadCleanupPort

/** What the downloads of one server that the open profile can't see take on this device. */
data class OtherDownloadData(
    val serverId: String,
    val serverName: String,
    /** The server that is open now: these belong to its other profiles and accounts. */
    val isOpenServer: Boolean,
    val bytes: Long,
)

/**
 * The downloads on this device that the open profile's Downloads page leaves
 * out: those of other profiles and accounts, and of other saved servers.
 * Removing them frees the space and leaves the servers' own entries alone.
 */
class OtherDownloads(
    private val metadataStore: DownloadMetadataStore,
    private val storage: DownloadStorage,
    private val registry: ServerRegistry,
    private val cleanup: RevokedDownloadCleanupPort,
    private val activeProfileId: suspend () -> String?,
    private val playingFileId: () -> Int? = { ActivePlaybackFile.fileId.value },
) {
    /** One entry per saved server that has any, the open server first. */
    suspend fun list(): List<OtherDownloadData> = withContext(Dispatchers.IO) {
        val bytes = rows().groupBy({ it.serverId }, { savedBytes(it) }).mapValues { it.value.sum() }
        registry.entries.value
            .map { OtherDownloadData(it.id, it.displayName, it.id == registry.activeServerId.value, bytes[it.id] ?: 0) }
            .filter { it.bytes > 0 }
            .sortedByDescending { it.isOpenServer }
    }

    /** Removes what [list] shows for [serverId]. A file that is playing stays. */
    suspend fun remove(serverId: String) = withContext(NonCancellable + Dispatchers.IO) {
        // Chosen now, for the profile that is open now: after a switch, that one would count as another profile too.
        for (row in rows().filter { it.serverId == serverId }) {
            // Nor may the profile switched to lose anything.
            if (isOther(row)) removeRow(row)
        }
    }

    suspend fun hasAny(serverId: String, accountId: String, profileId: String): Boolean =
        metadataStore.listSidecars(serverId, accountId, profileId).isNotEmpty()

    /** Removes the downloads of a profile that no longer exists. */
    suspend fun removeProfile(serverId: String, accountId: String, profileId: String) = withContext(NonCancellable + Dispatchers.IO) {
        metadataStore.listAllSidecarsWithScope()
            .filter { it.serverId == serverId && it.accountId == accountId && it.profileId == profileId }
            .forEach { removeRow(it) }
    }

    private suspend fun removeRow(row: ScopedDownloadSidecar) {
        val record = row.sidecar.record
        if (record.mediaFileId == playingFileId()) return
        cleanup.removeLocalCopy(row.serverId, row.accountId, row.profileId, record.id, record.mediaFileId)
    }

    private suspend fun rows() = metadataStore.listAllSidecarsWithScope().filter { isOther(it) }

    private suspend fun isOther(row: ScopedDownloadSidecar): Boolean {
        // Without knowing what is open, nothing is known to be somebody else's.
        val openServer = registry.activeServerId.value ?: return false
        val openProfile = activeProfileId() ?: return false
        if (row.serverId != openServer || row.profileId != openProfile) return true
        val openAccount = registry.activeAccountId.value.orEmpty()
        // Files saved before accounts existed are also the open profile's when its account took them over.
        return row.accountId != openAccount &&
            !(row.accountId.isEmpty() && storage.legacyFilesOwner(row.serverId) == openAccount)
    }

    private fun savedBytes(row: ScopedDownloadSidecar): Long {
        val uri = row.sidecar.localUri
            ?: storage.locateLocalMedia(row.serverId, row.accountId, row.profileId, row.sidecar.record.mediaFileId)?.uriString
        return uri?.let(storage::partialSize) ?: 0
    }
}

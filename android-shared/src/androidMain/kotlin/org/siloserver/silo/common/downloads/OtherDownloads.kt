package org.siloserver.silo.common.downloads

import android.util.Log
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
        val viewer = openOwner() ?: return@withContext emptyList()
        val bytes = metadataStore.listAllSidecarsWithScope().filterNot { viewer.owns(it) }
            .groupBy({ it.serverId }, { savedBytes(it) }).mapValues { it.value.sum() }
        registry.entries.value
            .map { OtherDownloadData(it.id, it.displayName, it.id == registry.activeServerId.value, bytes[it.id] ?: 0) }
            .filter { it.bytes > 0 }
            .sortedByDescending { it.isOpenServer }
    }

    /** Removes what [list] shows for [serverId]. A file that is playing, or that can't be deleted now, stays. */
    suspend fun remove(serverId: String) = withContext(NonCancellable + Dispatchers.IO) {
        // Before anything else: after a switch, the profile that asked would count as another one too.
        val asker = openOwner() ?: return@withContext
        for (row in metadataStore.listAllSidecarsWithScope()) {
            if (row.serverId != serverId || asker.owns(row)) continue
            // Nor may the profile switched to lose anything.
            if (openOwner()?.owns(row) == false) removeRow(row)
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
        try {
            if (cleanup.removeLocalCopy(row.serverId, row.accountId, row.profileId, record.id, record.mediaFileId)) {
                // The server keeps its entry, so its owner downloads this title again under the same id.
                DownloadWorkerLifetime.forgetCancellation(record.id)
            }
        } catch (e: Exception) {
            Log.w(TAG, "could not remove download id=${record.id}", e)
        }
    }

    private class Owner(val serverId: String, val accountId: String, val profileId: String)

    /** Who has Silo open. While that isn't known, nothing is known to be somebody else's. */
    private suspend fun openOwner(): Owner? {
        val serverId = registry.activeServerId.value ?: return null
        val accountId = registry.activeAccountId.value.orEmpty()
        val profileId = activeProfileId() ?: return null
        // A switch in between would pair one account with another one's profile.
        return Owner(serverId, accountId, profileId)
            .takeIf { registry.activeServerId.value == serverId && registry.activeAccountId.value.orEmpty() == accountId }
    }

    private fun Owner.owns(row: ScopedDownloadSidecar): Boolean =
        row.serverId == serverId && row.profileId == profileId &&
            // Files saved before accounts existed also belong to the account that takes them over.
            (row.accountId == accountId || (row.accountId.isEmpty() && legacyOwner(serverId) == accountId))

    /** The account to take them over may not have done so yet: that needs free space, and waits for the startup pass. */
    private fun legacyOwner(serverId: String): String? = storage.legacyFilesOwner(serverId)
        ?: registry.accounts.value.firstOrNull { it.serverId == serverId && it.adoptsLegacyData }?.localAccountId

    private fun savedBytes(row: ScopedDownloadSidecar): Long {
        val uri = row.sidecar.localUri
            ?: storage.locateLocalMedia(row.serverId, row.accountId, row.profileId, row.sidecar.record.mediaFileId)?.uriString
        return uri?.let(storage::partialSize) ?: 0
    }

    private companion object {
        const val TAG = "OtherDownloads"
    }
}

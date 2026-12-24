package org.siloserver.silo.common.downloads

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.siloserver.silo.common.player.ActivePlaybackFile
import org.siloserver.silo.network.IdentityTransitionBarrier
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
    private val identities: IdentityTransitionBarrier,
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

    /** Who confirmed a removal. */
    class Asker internal constructor(internal val owner: Owner, internal val generation: Long)

    /** Whoever has Silo open. Read it in the tap itself: a moment later it can be somebody else. */
    fun asker(): Asker? {
        val generation = identities.generation.value
        val serverId = registry.activeServerId.value ?: return null
        val profileId = registry.activeEntry.value?.profileId ?: return null
        return Asker(Owner(serverId, registry.activeAccountId.value.orEmpty(), profileId), generation)
    }

    /**
     * Removes what [list] shows [asker] for [serverId]. A file that is playing, or
     * that can't be deleted now, stays. So does everything not yet removed when
     * another profile, account or server opens.
     */
    suspend fun remove(serverId: String, asker: Asker) = withContext(NonCancellable + Dispatchers.IO) {
        for (row in metadataStore.listAllSidecarsWithScope()) {
            if (row.serverId != serverId || asker.owner.owns(row)) continue
            if (identities.generation.value != asker.generation) break
            removeRow(row) { delete ->
                // No switch can begin or finish while this runs.
                identities.withCurrentGeneration(asker.generation) { openOwner() == asker.owner && delete() } == true
            }
        }
    }

    suspend fun hasAny(serverId: String, accountId: String, profileId: String): Boolean {
        val owner = Owner(serverId, accountId, profileId)
        return metadataStore.listAllSidecarsWithScope().any { owner.owns(it) }
    }

    /** Removes the downloads of a profile that no longer exists. */
    suspend fun removeProfile(serverId: String, accountId: String, profileId: String) = withContext(NonCancellable + Dispatchers.IO) {
        val owner = Owner(serverId, accountId, profileId)
        metadataStore.listAllSidecarsWithScope().filter { owner.owns(it) }.forEach { row -> removeRow(row) { it() } }
    }

    private suspend fun removeRow(row: ScopedDownloadSidecar, ifAllowed: suspend (delete: suspend () -> Boolean) -> Boolean) {
        val record = row.sidecar.record
        if (record.mediaFileId == playingFileId()) return
        try {
            cleanup.removeLocalCopy(row.serverId, row.accountId, row.profileId, record.id, record.mediaFileId) { delete ->
                // Stopping its transfer can take a while, and the file may be playing by now.
                ifAllowed { record.mediaFileId != playingFileId() && delete() }
            }
        } catch (e: Exception) {
            Log.w(TAG, "could not remove download id=${record.id}", e)
        }
        // Removed or kept, its owner can download this title again, under the same id.
        DownloadWorkerLifetime.forgetCancellation(record.id)
    }

    internal data class Owner(val serverId: String, val accountId: String, val profileId: String)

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

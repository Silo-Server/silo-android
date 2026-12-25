package org.siloserver.silo.common.downloads

import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.common.data.db.dao.CompletedDownloadRow
import org.siloserver.silo.common.data.db.dao.DownloadArtworkRow
import org.siloserver.silo.common.data.db.entity.DownloadEntity
import org.siloserver.silo.model.catalog.LeafItemUserData
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadSidecar
import org.siloserver.silo.model.download.DownloadStatus
import org.siloserver.silo.model.download.statusEnum

/**
 * Room-backed download metadata (Track B) — replaces the on-disk `.record.json`
 * sidecar tree. Holds the full local picture of every download (so the Downloads
 * tab + offline player resolve without the network). The actual media bytes stay
 * on disk/MediaStore via [DownloadStorage]; this is purely the metadata.
 *
 * Method names mirror the old sidecar API so callers changed only sync→suspend.
 */
class DownloadMetadataStore(private val db: SiloDatabase) {

    private val downloadDao = db.downloadDao()

    /** The last [saveUserData] since the app started. Kept here so that it outlives the page. */
    @Volatile var lastWatchRead: WatchRead? = null

    /** [itemIds] are the titles whose answer nothing on this device was about to change. */
    class WatchRead(val identityGeneration: Long, val elapsedAtMs: Long, val readAtMs: Long, val itemIds: Set<String>)

    suspend fun writeSidecar(serverId: String, accountId: String, profileId: String, sidecar: DownloadSidecar) {
        downloadDao.upsert(sidecar.toEntity(serverId, accountId, profileId))
    }

    /**
     * Saves what the server said about each file's title at [readAtMs]. Nothing
     * else of a row changes, so a transfer writing to it meanwhile loses nothing.
     */
    suspend fun saveUserData(
        serverId: String,
        accountId: String,
        profileId: String,
        userDataByFileId: Map<Int, LeafItemUserData>,
        readAtMs: Long,
    ) = db.withTransaction {
        userDataByFileId.forEach { (fileId, data) ->
            downloadDao.updateUserData(serverId, accountId, profileId, fileId, encodeUserData(data, readAtMs))
        }
    }

    /** Saves [sidecar] unless its slot or its record already has a row. False when it had one, which stays as it is. */
    suspend fun addSidecar(serverId: String, accountId: String, profileId: String, sidecar: DownloadSidecar): Boolean =
        downloadDao.insertIfAbsent(sidecar.toEntity(serverId, accountId, profileId)) != -1L

    suspend fun readSidecar(serverId: String, accountId: String, profileId: String, fileId: Int): DownloadSidecar? =
        downloadDao.get(serverId, accountId, profileId, fileId)?.toSidecar()

    /** Takes the slot's download away from the series monitor that registered it. */
    suspend fun clearBatch(serverId: String, accountId: String, profileId: String, fileId: Int) =
        downloadDao.clearBatch(serverId, accountId, profileId, fileId)

    /** [clearBatch] for several slots, all or none. */
    suspend fun clearBatches(serverId: String, accountId: String, profileId: String, fileIds: List<Int>) = db.withTransaction {
        fileIds.forEach { downloadDao.clearBatch(serverId, accountId, profileId, it) }
    }

    suspend fun deleteSidecar(serverId: String, accountId: String, profileId: String, fileId: Int) {
        downloadDao.delete(serverId, accountId, profileId, fileId)
    }

    /**
     * Writes what [update] makes of the slot's row, in one transaction, only
     * while the row still [matches]. A row replaced or deleted after the caller
     * last read it is left as it is. [update] may return null to write nothing.
     */
    suspend fun updateSidecarIf(
        serverId: String,
        accountId: String,
        profileId: String,
        fileId: Int,
        matches: (DownloadSidecar) -> Boolean,
        update: (DownloadSidecar) -> DownloadSidecar?,
    ): Boolean = db.withTransaction {
        val current = downloadDao.get(serverId, accountId, profileId, fileId)?.toSidecar()
            ?.takeIf(matches)
            ?: return@withTransaction false
        val updated = update(current) ?: return@withTransaction false
        downloadDao.upsert(updated.toEntity(serverId, accountId, profileId))
        true
    }

    /** A file slot may now contain a replacement download; an old tombstone cannot own it. */
    suspend fun completePendingDeletion(
        serverId: String,
        accountId: String,
        profileId: String,
        fileId: Int,
        recordId: String,
        deleteBytes: suspend () -> Boolean,
    ): Boolean = db.withTransaction {
        val row = downloadDao.get(serverId, accountId, profileId, fileId) ?: return@withTransaction false
        if (row.recordId != recordId) return@withTransaction false
        // Keep the identity check and cleanup together: a replacement metadata
        // write must not race between the check and removal of the file slot.
        if (!deleteBytes()) return@withTransaction false
        downloadDao.delete(serverId, accountId, profileId, fileId)
        true
    }

    suspend fun listSidecars(serverId: String, accountId: String, profileId: String): List<DownloadSidecar> {
        AccountDataAdoption.awaitFirstPass()
        return downloadDao.getAll(serverId, accountId, profileId).map { it.toSidecar() }
    }

    /** Whether [episode] fits under the storage limit of the series monitor that started it. One without a monitor always does. */
    suspend fun fitsSeriesLimit(serverId: String, accountId: String, profileId: String, episode: DownloadSidecar): Boolean {
        val monitor = db.seriesMonitorDao().all(serverId, accountId, profileId)
            .firstOrNull { it.id == episode.record.batchId && it.active && !it.stopPending } ?: return true
        if (monitor.maxStorageBytes <= 0 || episode.record.fileSize <= 0) return true
        val heldBack = DownloadStorageLimit.waitingForSeries.value
        val others = listSidecars(serverId, accountId, profileId).filter {
            it.seriesContentId == monitor.seriesId && it.record.id != episode.record.id && it.record.id !in heldBack &&
                it.record.statusEnum() != DownloadStatus.Failed && it.record.statusEnum() != DownloadStatus.Cancelled
        }
        return others.sumOf { it.record.fileSize } + episode.record.fileSize <= monitor.maxStorageBytes
    }

    suspend fun listAllSidecars(): List<DownloadSidecar> =
        downloadDao.getAllAcrossScopes().map { it.toSidecar() }

    /** Every download across all scopes, with its scope. */
    suspend fun listAllSidecarsWithScope(): List<ScopedDownloadSidecar> {
        AccountDataAdoption.awaitFirstPass()
        return downloadDao.getAllAcrossScopes().map { it.toScoped() }
    }

    /** Scope-agnostic lookup by file id (delete cleanup when the in-memory record is gone). */
    suspend fun locateSidecarByFileId(fileId: Int): ScopedDownloadSidecar? =
        downloadDao.findByFileId(fileId)?.toScoped()

    suspend fun locateSidecar(recordId: String): ScopedDownloadSidecar? = downloadDao.getByRecordId(recordId)?.toScoped()

    suspend fun locateSidecarByFileId(serverId: String, accountId: String, profileId: String, fileId: Int): ScopedDownloadSidecar? =
        downloadDao.get(serverId, accountId, profileId, fileId)?.toScoped()

    /** The file this scope's download [recordId] is saved under, or null when it has no row here. */
    suspend fun fileIdOf(serverId: String, accountId: String, profileId: String, recordId: String): Int? =
        downloadDao.getByRecordId(recordId)
            ?.takeIf { it.serverId == serverId && it.accountId == accountId && it.profileId == profileId }
            ?.mediaFileId

    suspend fun deleteAllForProfile(serverId: String, accountId: String, profileId: String) =
        downloadDao.deleteAll(serverId, accountId, profileId)

    suspend fun deleteAllForServer(serverId: String) =
        downloadDao.deleteAllForServer(serverId)

    /**
     * How many downloads [accountId] has on [serverId] (every profile), and
     * the bytes they hold on this device: what signing the account out
     * deletes, for its confirmation.
     */
    suspend fun downloadSummary(serverId: String, accountId: String): DownloadSummary {
        AccountDataAdoption.awaitFirstPass()
        val row = downloadDao.summaryForAccount(serverId, accountId)
        return DownloadSummary(count = row.count, totalBytes = row.totalBytes)
    }

    private fun DownloadEntity.toScoped() = ScopedDownloadSidecar(serverId, accountId, profileId, toSidecar())

    /**
     * Saved-artwork columns of every download that has any, emitting only when
     * they change. The download capture writes artwork after the completed
     * status, so the Downloads tab watches this to pick up the saved images.
     */
    fun savedArtworkChanges(): Flow<List<DownloadArtworkRow>> =
        downloadDao.observeSavedArtwork().distinctUntilChanged()

    /**
     * The movies, episodes and books one profile has finished downloading,
     * emitting only when they change, not on a transfer's progress. A row
     * outlives a file deleted outside the app; [DownloadStorage] knows that.
     */
    fun completedFiles(serverId: String, accountId: String, profileId: String): Flow<List<CompletedDownloadRow>> =
        downloadDao.observeCompletedFiles(serverId, accountId, profileId).distinctUntilChanged()

    /**
     * Ids of downloads whose worker failed for good, emitting only when the set
     * changes. The server row of such a download still says `downloading`, so
     * the Downloads tab watches this to show the failure from the local row.
     */
    fun failedRecordIdChanges(): Flow<List<String>> =
        downloadDao.observeFailedRecordIds().distinctUntilChanged()

    /** The downloads the viewer paused, with how much of each is saved. The server isn't told either. */
    fun pausedRecords(): Flow<List<DownloadRecord>> =
        downloadDao.observePaused().map { rows -> rows.map { it.toSidecar().record } }.distinctUntilChanged()
}

/** One download with the slot it is stored under. */
data class ScopedDownloadSidecar(
    val serverId: String,
    val accountId: String,
    val profileId: String,
    val sidecar: DownloadSidecar,
)

/** Number and on-device size of one account's downloads; see [DownloadMetadataStore.downloadSummary]. */
data class DownloadSummary(val count: Int, val totalBytes: Long)

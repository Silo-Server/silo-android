package org.siloserver.silo.common.downloads

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.common.downloads.DownloadEnqueuer.CancelScope
import org.siloserver.silo.common.player.ActivePlaybackFile
import org.siloserver.silo.model.download.DownloadSidecar
import org.siloserver.silo.model.download.DownloadStatus
import org.siloserver.silo.model.download.statusEnum

/**
 * The files "Delete after watching" may remove. The viewer isn't asked, so a
 * file stays whenever this device can't be sure they are done with it.
 */
class WatchedEpisodeFiles(
    db: SiloDatabase,
    private val metadata: DownloadMetadataStore,
    private val storage: DownloadStorage,
) {
    private val outbox = db.dirtyOperationDao()
    private val positions = db.userItemStateDao()

    /**
     * Whether the server may not know what this device does about the item: a
     * position or a watched mark waits to be sent, or was made at or after
     * [sinceMs]. An answer the server gave since then can be out of date.
     */
    suspend fun changedHere(owner: CancelScope, contentId: String, sinceMs: Long): Boolean =
        outbox.unresolvedPersonalCount(owner.serverId, owner.accountId, owner.profileId, contentId) > 0 ||
            outbox.contentIdsWithPendingOrNewerUserState(owner.serverId, owner.accountId, owner.profileId, listOf(contentId), sinceMs).isNotEmpty()

    /**
     * Whether the file of [episode], which the server, asked at [askedAtMs], says
     * was finished at [finishedAtMs], may go now: it is still that copy, it was
     * finished after that copy was saved, not started again here since, and it
     * isn't playing. [bootedAtMs] is when this device started, by the server's clock
     * and never too early. The caller holds the slot's lock until the file is gone.
     */
    suspend fun mayDelete(owner: CancelScope, episode: DownloadSidecar, finishedAtMs: Long, askedAtMs: Long, bootedAtMs: Long): Boolean {
        val fileId = episode.record.mediaFileId
        val savedAtMs = episode.savedAtMs ?: return false
        val saved = metadata.readSidecar(owner.serverId, owner.accountId, owner.profileId, fileId) ?: return false
        // Its monitor too: downloading it by hand makes it the viewer's own.
        val sameCopy = saved.record.id == episode.record.id && saved.record.revision == episode.record.revision &&
            saved.record.batchId == episode.record.batchId && saved.savedAtMs == savedAtMs &&
            saved.record.statusEnum() == DownloadStatus.Completed
        val contentId = saved.record.contentId
        if (!sameCopy || finishedAtMs <= savedAtMs || changedHere(owner, contentId, askedAtMs) ||
            startedAgainHere(owner, contentId, finishedAtMs, bootedAtMs)
        ) return false
        return withContext(Dispatchers.IO) {
            // A file that can't be seen may be on storage that is away, or no longer readable for this app.
            storage.exists(owner.serverId, owner.accountId, owner.profileId, fileId) && ActivePlaybackFile.fileId.value != fileId
        }
    }

    /**
     * Whether the item was played here after [finishedAtMs] and left unfinished.
     * The server accepts an early position without keeping it, and an admin sets
     * how early that is, so only this device knows. The last positions of a
     * finished viewing can be newer than its end too, but they are near the end.
     * This device's clock can have been wrong then and corrected since, so the time
     * since boot places it on the server's. A restart in between makes that later than
     * it was, never earlier. A position without one counts as new. Later by this
     * device's clock counts too: a finish made here offline has its time from that.
     * Three quarters errs towards keeping the file, and stays clear of long credits.
     */
    private suspend fun startedAgainHere(owner: CancelScope, contentId: String, finishedAtMs: Long, bootedAtMs: Long): Boolean =
        positions.getByContent(owner.serverId, owner.accountId, owner.profileId, contentId).any {
            val duration = it.durationSeconds
            val playedAtMs = it.positionUpdatedAtMs ?: it.clientUpdatedAtMs
            val elapsedMs = it.positionElapsedMs
            it.positionSeconds > 0 && (elapsedMs == null || maxOf(playedAtMs, bootedAtMs + elapsedMs) > finishedAtMs) &&
                (duration == null || it.positionSeconds < duration * 0.75)
        }
}

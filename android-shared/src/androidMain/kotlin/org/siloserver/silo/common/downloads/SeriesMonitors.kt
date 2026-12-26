package org.siloserver.silo.common.downloads

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.common.data.db.entity.SeriesMonitorEntity
import org.siloserver.silo.common.downloads.DownloadEnqueuer.CancelScope
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.model.catalog.EpisodeRange
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadSidecar
import org.siloserver.silo.model.download.DownloadStatus
import org.siloserver.silo.model.download.SeriesMonitor
import org.siloserver.silo.model.download.SeriesMonitorOptions
import org.siloserver.silo.model.download.editTo
import org.siloserver.silo.model.download.statusEnum
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.network.PROFILE_VERIFICATION_REQUIRED
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.apiv2.DownloadMonitorV2Api
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.DownloadsRepository
import kotlin.time.Instant

/**
 * The series this device keeps downloaded. The server stores the monitors and
 * decides which episodes they cover; nothing happens there until a device asks,
 * so [sync] runs when the app opens, from the periodic worker, and after every
 * change. Room mirrors the list so it can be shown offline.
 *
 * A saved episode belongs to the monitor its `batchId` names. Every other
 * download of the series was asked for by hand, and nothing here touches it.
 */
class SeriesMonitors(
    private val api: DownloadMonitorV2Api,
    db: SiloDatabase,
    private val downloads: DownloadsRepository,
    private val metadata: DownloadMetadataStore,
    private val enqueuer: DownloadEnqueuer,
    private val catalog: CatalogRepository,
    private val watched: WatchedEpisodeFiles,
    private val localCopies: RevokedDownloadCleanup,
    private val settings: PlayerSettingsStore,
    private val registry: ServerRegistry,
    private val authorities: DurableLoginAuthorityProvider,
    private val transitions: IdentityTransitionBarrier,
    private val isMetered: () -> Boolean,
    private val onEpisodesQueued: (count: Int, seriesTitles: Set<String>) -> Unit,
    /** Tells its owner that an episode can't be downloaded: its job would, but it never gets one. */
    private val onFailed: (CancelScope, DownloadSidecar, DownloadFailure) -> Unit = { _, _, _ -> },
    /** Starts a background [sync] soon, or once there is Wi-Fi ([DownloadSubscriptionWorker.syncSoon]). */
    private val requestSync: (onWifi: Boolean) -> Unit,
) {
    /** Who a change or a sync works for, from its start to its end. */
    private class Run(val authority: DurableLoginAuthority, val owner: CancelScope)

    /** What the server made of one monitor's sync. */
    private enum class SyncAnswer {
        Registered,

        /** This profile may not have the series any more. */
        Refused,

        /** More episodes than one sync looks through. Trying again wouldn't help. */
        TooLong,

        /** Offline, rate limited or down. */
        Unavailable,
    }

    private val dao = db.seriesMonitorDao()
    private val downloadDao = db.downloadDao()

    // A change and a sync both read the saved list and write it back.
    private val listLock = Mutex()

    // Reading a long series takes a while. One run at a time, and never while
    // holding listLock: a change must not wait for it.
    private val syncLock = Mutex()

    /** The active profile's monitors, active ones first, then by title. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val monitors: Flow<List<SeriesMonitor>> =
        registry.activeEntry.map { it.downloadOwner() }.distinctUntilChanged().flatMapLatest(::monitorsOf)

    internal fun monitorsOf(owner: CancelScope?): Flow<List<SeriesMonitor>> =
        dao.observe(owner?.serverId.orEmpty(), owner?.accountId.orEmpty(), owner?.profileId.orEmpty()).map { rows ->
            rows.filterNot { it.stopPending }.map { it.toModel() }
                .sortedWith(compareBy<SeriesMonitor> { !it.active }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.seriesTitle.orEmpty() })
        }

    private val unsyncedSeries = MutableStateFlow(emptySet<Pair<CancelScope, String>>())

    /** Series whose latest options no [sync] has applied, or whose last sync wasn't finished: what they are still to get is unknown. */
    internal val unsynced: StateFlow<Set<Pair<CancelScope, String>>> = unsyncedSeries.asStateFlow()

    /** Whether this profile has a monitor here, or a stop the server hasn't confirmed. */
    internal suspend fun hasAny(): Boolean = asOwner { saved(it).isNotEmpty() } == true

    /** Whether this profile may start monitors. An existing one can be stopped without it. */
    val canMonitor: Flow<Boolean> = downloads.capability.map { it?.canMonitorSeries == true }.distinctUntilChanged()

    /**
     * Starts monitoring a series, or saves new options for the monitor it already
     * has. Returns once the server has them; a background sync queues the episodes.
     */
    suspend fun save(seriesId: String, seriesTitle: String, options: SeriesMonitorOptions): ApiResult<Unit> = withContext(Dispatchers.IO) {
        forOwner { saveAs(it, seriesId, seriesTitle, options) } ?: ApiResult.Error(0, "identity_changed", "The active profile changed.")
    }

    private suspend fun saveAs(run: Run, seriesId: String, seriesTitle: String, options: SeriesMonitorOptions): ApiResult<Unit> {
        // A stop still on its way lands first, so a create for the same series
        // doesn't answer with the monitor that stop removes.
        finishStops(run)
        val rows = saved(run).filter { it.seriesId == seriesId }
        val saved = rows.firstOrNull { !it.stopPending }?.toModel()
        if (saved == null) {
            if (rows.isNotEmpty()) return ApiResult.Error(0, "stop_pending", "")
            val sent = sendDeletes(run)
            if (sent.isTemporary()) return sent
        }
        val monitor = saved ?: when (val created = create(seriesId, options, run)) {
            is ApiResult.Success -> created.data
            is ApiResult.Error -> return created
            is ApiResult.NetworkError -> return created
        }
        val named = monitor.copy(seriesTitle = seriesTitle)
        write(run) { dao.upsert(named.toEntity(run.owner)) }
        // The server answers a create for a series it already monitors with that
        // monitor, unchanged, so the options may still have to be applied.
        named.editTo(options)?.let { edit ->
            when (val updated = api.update(named, edit, run.authority.scope)) {
                is ApiResult.Success -> write(run) { dao.upsert(updated.data.copy(seriesTitle = seriesTitle).toEntity(run.owner)) }
                is ApiResult.Error -> {
                    if (updated.code == 404) remove(run, named.id)
                    return updated
                }
                is ApiResult.NetworkError -> return updated
            }
        }
        unsyncedSeries.update { it + (run.owner to seriesId) }
        requestSync(false)
        return ApiResult.Success(Unit)
    }

    /**
     * Stops a monitor and what it still had to download; finished episodes stay.
     * It leaves the list at once. Its DELETE is kept until the server confirms it,
     * so a stop made offline isn't undone by the next read.
     */
    suspend fun stop(monitor: SeriesMonitor) = withContext(Dispatchers.IO) {
        forOwner { run ->
            write(run) { dao.markStopped(run.owner.serverId, run.owner.accountId, run.owner.profileId, monitor.id) }
            finishStops(run)
            // Not sent, most likely offline: the background sync sends it once there is a network.
            if (saved(run).any { it.stopPending }) requestSync(false)
        }
    }

    /**
     * Registers and queues new episodes of every active monitor. False when it
     * should be tried again soon. With downloads over Wi-Fi only, it doesn't
     * start on mobile data and runs again once there is Wi-Fi.
     */
    suspend fun sync(): Boolean = withContext(Dispatchers.IO) {
        syncLock.withLock {
            // Null for a profile that left meanwhile: the one that came has its own to sync.
            asOwner(::syncAs) ?: (authorities.snapshotDurableLoginAuthority()?.scope?.profileId == null)
        }
    }

    private suspend fun syncAs(run: Run): Boolean {
        startWhatFits(run)
        if (waitsForWifi()) return true
        downloads.refreshCapability()
        val waiting = unsyncedSeries.value
        val listed = when (val result = listLock.withLock { readList(run) }) {
            is ApiResult.Success -> result.data
            is ApiResult.Error -> return !result.isTemporary()
            is ApiResult.NetworkError -> return false
        }
        val capability = downloads.capability.value
        // Without permission to download, the server refuses every series; that says nothing about the series.
        if (capability?.canMonitorSeries != true) return capability != null
        val active = listed.filter { it.active }
        // Sent before the sync: until then the server counts them towards a storage limit.
        if (deleteWatched(run, active)) sendDeletes(run)
        val synced = mutableListOf<SeriesMonitor>()
        var complete = true
        for (monitor in active) {
            if (waitsForWifi()) return true
            when (syncOne(run, monitor)) {
                SyncAnswer.Registered -> synced += monitor
                SyncAnswer.Refused -> hideSeries(run, monitor.id)
                SyncAnswer.TooLong -> Unit
                // The others would meet the same answer.
                SyncAnswer.Unavailable -> { complete = false; break }
            }
        }
        val added = mutableListOf<DownloadSidecar>()
        val adopted = adoptRegistered(run, synced, added)
        if (!adopted) complete = false
        val finished = if (adopted) synced else emptyList()
        // One saved again while this ran isn't in waiting, and stays.
        unsyncedSeries.update { it - waiting.intersect(keys(run, finished)) + keys(run, active - finished.toSet()) }
        val started = startWhatFits(run)
        notify(run, added.filter { it.record.id in started })
        return complete
    }

    private fun keys(run: Run, series: List<SeriesMonitor>) = series.mapTo(mutableSetOf()) { run.owner to it.seriesId }

    /** Starts held back episodes as soon as a download of the active profile is gone. Runs until it is cancelled. */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun startHeldBackEpisodes() {
        registry.activeEntry.map { it.downloadOwner() }.distinctUntilChanged().flatMapLatest { owner ->
            DownloadStorageLimit.waitingForSeries.map { it.isNotEmpty() }.distinctUntilChanged().flatMapLatest { waiting ->
                if (owner == null || !waiting) emptyFlow()
                else downloadDao.observeSeriesDownloads(owner.serverId, owner.accountId, owner.profileId)
                    .map { rows -> rows.map { it.recordId } }.distinctUntilChanged().drop(1)
            }
        }.collect { syncLock.withLock { asOwner(::startWhatFits) } }
    }

    /** Finishes pending stops, then takes over the server's list. Needs [listLock]. */
    private suspend fun readList(run: Run): ApiResult<List<SeriesMonitor>> {
        val saved = saved(run)
        if (downloads.capability.value?.canMonitorSeries != true && saved.isEmpty()) return ApiResult.Success(emptyList())
        finishStops(run)
        val listed = when (val result = api.list(run.authority.scope)) {
            is ApiResult.Success -> result.data
            is ApiResult.Error -> return result
            is ApiResult.NetworkError -> return result
        }
        val stopping = saved(run).filter { it.stopPending }.mapTo(mutableSetOf()) { it.id }
        // Stopped somewhere else.
        val listedIds = listed.mapTo(mutableSetOf()) { it.id }
        for (gone in saved(run).filter { !it.stopPending && it.id !in listedIds }) {
            if (!remove(run, gone.id)) return ApiResult.Error(0, "registry_unread", "What the monitor left couldn't be read.")
        }
        val titles = saved.associate { it.id to it.seriesTitle }
        val monitors = listed.filterNot { it.id in stopping }.map { monitor ->
            monitor.copy(seriesTitle = titles[monitor.id] ?: (detail(run, monitor.seriesId) as? ApiResult.Success)?.data?.title)
        }
        write(run) { dao.replaceListed(run.owner.serverId, run.owner.accountId, run.owner.profileId, monitors.map { it.toEntity(run.owner) }) }
        return ApiResult.Success(monitors)
    }

    private suspend fun create(seriesId: String, options: SeriesMonitorOptions, run: Run): ApiResult<SeriesMonitor> {
        val created = api.create(seriesId, options, run.authority.scope)
        if (created is ApiResult.Success || created is ApiResult.Error && !created.isTemporary()) return created
        // The create may have landed. It is never sent twice; the list tells.
        val listed = api.list(run.authority.scope) as? ApiResult.Success ?: return created
        return listed.data.firstOrNull { it.seriesId == seriesId }?.let { ApiResult.Success(it) } ?: created
    }

    private suspend fun syncOne(run: Run, monitor: SeriesMonitor): SyncAnswer =
        when (val result = api.sync(monitor, run.authority.scope)) {
            is ApiResult.Success -> {
                listLock.withLock {
                    // Stopped or edited meanwhile: the saved row is newer than what this sync read.
                    val saved = saved(run).firstOrNull { it.id == monitor.id }
                    if (result.data.removed) remove(run, monitor.id)
                    else result.data.reloaded?.takeIf { saved?.stopPending == false && saved.etag == monitor.etag }?.let { reloaded ->
                        write(run) { dao.upsert(reloaded.copy(seriesTitle = monitor.seriesTitle).toEntity(run.owner)) }
                    }
                }
                Log.i(TAG, "synced monitor registered=${result.data.registered} removed=${result.data.removed}")
                SyncAnswer.Registered
            }
            is ApiResult.Error -> {
                Log.w(TAG, "monitor sync refused ${result.code}")
                when {
                    result.error == DownloadMonitorV2Api.SYNC_TOO_LONG -> SyncAnswer.TooLong
                    result.isTemporary() -> SyncAnswer.Unavailable
                    else -> SyncAnswer.Refused
                }
            }
            is ApiResult.NetworkError -> { Log.w(TAG, "monitor sync failed", result.exception); SyncAnswer.Unavailable }
        }

    /** The profile may no longer open the series, so its monitor can be stopped but isn't named. */
    private suspend fun hideSeries(run: Run, id: String) = listLock.withLock {
        saved(run).firstOrNull { it.id == id }?.let { row -> write(run) { dao.upsert(row.copy(seriesTitle = null)) } }
    }

    /** Sends stops the server hasn't answered yet. Needs [listLock]. */
    private suspend fun finishStops(run: Run) {
        for (row in saved(run).filter { it.stopPending }) {
            endEpisodes(run, row.id)
            val result = api.delete(row.id, row.etag, run.authority.scope)
            if (result is ApiResult.Success) remove(run, row.id)
            // A refusal ends it too: the server still has the monitor, and the next read shows it again.
            else if (!result.isTemporary()) forget(run, row.id)
        }
    }

    /**
     * Sends every pending delete. The server never registers an episode again that
     * is deleted while its series is monitored, so deletes from before a new
     * monitor have to get there first. Ends with the first one that has to be
     * tried again.
     */
    private suspend fun sendDeletes(run: Run): ApiResult<Unit> {
        for (id in pendingDeletes(run)) {
            val result = downloads.delete(id, run.authority)
            if (result.isTemporary()) return result
        }
        return ApiResult.Success(Unit)
    }

    /** Saves the episodes a sync registered for the [synced] monitors, and adds them to [added]. False when some are still to be read. */
    private suspend fun adoptRegistered(run: Run, synced: List<SeriesMonitor>, added: MutableList<DownloadSidecar>): Boolean {
        if (synced.isEmpty()) return true
        if (refreshRegistry(run) !is ApiResult.Success) return false
        // Read after it: it can have finished a removal, which frees that file for a new entry.
        for ((monitor, records) in newMonitoredEpisodes(downloads.records.value, savedEpisodes(run), synced)) {
            val series = detail(run, monitor.seriesId)
            if (series.isTemporary()) return false
            for (record in records) {
                if (waitsForWifi()) return false
                val episode = detail(run, record.episodeId.orEmpty())
                if (episode.isTemporary()) return false
                if (series !is ApiResult.Success || episode !is ApiResult.Success) continue
                val row = enqueuer.episodeSidecar(record, monitor.seriesId, series.data, episode.data)
                var isNew = false
                whileMonitored(run, monitor.id) {
                    // While its page was read, the viewer can have cancelled it, or downloaded it by hand. That one stays.
                    if (downloads.records.value.any { it.id == record.id }) {
                        write(run) { isNew = metadata.addSidecar(run.owner.serverId, run.owner.accountId, run.owner.profileId, row) }
                    }
                } ?: break
                if (!isNew) continue
                added += row
                if (row.record.statusEnum() == DownloadStatus.Failed) {
                    write(run) { onFailed(run.owner, row, DownloadFailure.fromCode(row.failureCode)) }
                }
            }
        }
        return true
    }

    /**
     * Deletes the episodes of [monitors] set to delete after watching that this
     * profile finished since they were saved here. One that was watched before
     * it was saved stays, and a file that plays several episodes always stays:
     * the server lists it under the first one alone. The server doesn't register an
     * episode deleted like this again while the series is monitored. True when it
     * deleted something.
     */
    private suspend fun deleteWatched(run: Run, monitors: List<SeriesMonitor>): Boolean {
        val ids = monitors.filter { it.deleteWatched }.mapTo(mutableSetOf()) { it.id }
        val askedAtMs = System.currentTimeMillis()
        // An answer from before this device has sent everything can't settle it. The next run asks again.
        val episodes = savedEpisodes(run).filter {
            it.record.batchId in ids && it.record.statusEnum() == DownloadStatus.Completed && it.savedAtMs != null &&
                !watched.changedHere(run.owner, it.record.contentId, askedAtMs)
        }
        val oldestMs = episodes.mapNotNull { it.savedAtMs }.minOrNull() ?: return false
        val askedAtElapsedMs = SystemClock.elapsedRealtime()
        val finished = (api.finishedSince(Instant.fromEpochMilliseconds(oldestMs), run.authority.scope) as? ApiResult.Success)?.data ?: return false
        val bootedAtMs = finished.answeredAtMs - askedAtElapsedMs
        var deleted = false
        for (episode in episodes) {
            val finishedAtMs = finished.finishedAt[episode.record.contentId]?.toEpochMilliseconds() ?: continue
            // First, so an episode finished before it was saved doesn't cost a request at every sync.
            if (finishedAtMs <= (episode.savedAtMs ?: continue)) continue
            if (!isDoneWith(run, episode)) continue
            whileMonitored(run, episode.record.batchId.orEmpty(), { it.active && it.deleteWatched }) {
                attempt(run) { if (deleteIfStillDone(run, episode, finishedAtMs, askedAtMs, bootedAtMs)) deleted = true }
            }
        }
        return deleted
    }

    /**
     * Whether the episode's own page, read now, still says watched and not started
     * again, and that the file plays nothing else. The list can be minutes old by
     * then. False also while the server can't say: the file stays until a later sync.
     */
    private suspend fun isDoneWith(run: Run, episode: DownloadSidecar): Boolean {
        val page = detail(run, episode.record.contentId) as? ApiResult.Success ?: return false
        val watch = page.data.userData ?: return false
        if (!watch.played || (watch.positionSeconds ?: 0.0) > 0.0) return false
        val file = page.data.versions.firstOrNull { it.fileId == episode.record.mediaFileId } ?: return false
        return !EpisodeRange.isMultiEpisode(file)
    }

    private suspend fun deleteIfStillDone(run: Run, episode: DownloadSidecar, finishedAtMs: Long, askedAtMs: Long, bootedAtMs: Long): Boolean {
        val (serverId, profileId, accountId) = run.owner
        val fileId = episode.record.mediaFileId
        val slot = DownloadSlotLocks.of(serverId, accountId, profileId, fileId)
        // Its subtitles are being saved. That can take a while, and a stop would wait for this.
        if (!slot.tryLock()) return false
        try {
            ensureOwner(run)
            return watched.mayDelete(run.owner, episode, finishedAtMs, askedAtMs, bootedAtMs) && withContext(NonCancellable) {
                // Saved first, as for every delete, so a later refresh finishes one that stops halfway.
                downloads.enqueueDurableDelete(serverId, accountId, profileId, episode.record.id, fileId)
                val gone = localCopies.removeLocked(serverId, accountId, profileId, episode.record.id, fileId)
                Log.i(TAG, "deleted a watched episode gone=$gone")
                gone
            }
        } finally {
            slot.unlock()
        }
    }

    /**
     * Gives each unfinished episode of a monitor what it should have: a job if it
     * fits under the series' storage limit, none if it doesn't. So this starts new
     * episodes, ones that lost their job, and ones held back until now. Only the
     * device limit counts for an episode of unknown size. Needs no network.
     * Returns the downloads it started.
     */
    private suspend fun startWhatFits(run: Run): Set<String> {
        val withJob = enqueuer.idsWithJob() ?: return emptySet()
        // One whose removal was cut short still has its row. The next read of the server's list finishes it.
        val leaving = pendingDeletes(run)
        val episodes = savedEpisodes(run).filterNot { it.record.statusEnum() in GAVE_UP || it.record.id in leaving }
        val started = mutableSetOf<String>()
        val heldBack = mutableSetOf<String>()
        for (monitor in saved(run).filter { it.active && !it.stopPending }) {
            val (unfinished, others) = episodes.filter { it.seriesContentId == monitor.seriesId }
                .partition { it.record.batchId == monitor.id && !it.record.statusEnum().hasEnded() }
            var used = others.sumOf { it.record.fileSize }
            // One already on its way keeps its place before one that isn't.
            for (episode in unfinished.sortedWith(compareBy({ it.record.id !in withJob }, { it.seasonNumber ?: 0 }, { it.episodeNumber ?: 0 }))) {
                val id = episode.record.id
                val fits = monitor.maxStorageBytes <= 0 || episode.record.fileSize <= 0 || used + episode.record.fileSize <= monitor.maxStorageBytes
                if (fits) used += episode.record.fileSize else heldBack += id
                if (fits == (id in withJob)) continue
                val done = whileMonitored(run, monitor.id) {
                    attempt(run) {
                        if (!fits) enqueuer.holdBack(id)
                        // Read again, so one removed meanwhile doesn't come back.
                        else metadata.readSidecar(run.owner.serverId, run.owner.accountId, run.owner.profileId, episode.record.mediaFileId)
                            ?.takeIf { it.record.id == id }?.let { enqueuer.startSaved(it, run.authority) }
                    }
                }
                if (fits && done == true) started += id
            }
        }
        DownloadStorageLimit.waitingForSeries.value = heldBack
        return started
    }

    /** Runs [block] only while the monitor is still wanted and [allows] it. A stop or an edit waits for it, then sees what it saved. */
    private suspend fun <T : Any> whileMonitored(
        run: Run, id: String, allows: (SeriesMonitorEntity) -> Boolean = { true }, block: suspend () -> T,
    ): T? = listLock.withLock {
        if (saved(run).any { it.id == id && !it.stopPending && allows(it) }) block() else null
    }

    /** One download that fails to start or stop doesn't end the run; the next one tries it again. */
    private suspend fun attempt(run: Run, block: suspend () -> Unit): Boolean = try {
        block()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ensureOwner(run)
        Log.w(TAG, "a monitored episode was left as it is", e)
        false
    }

    private suspend fun notify(run: Run, started: List<DownloadSidecar>) {
        if (started.isEmpty()) return
        val titles = if (registry.mayNameDownloads(run.owner)) started.mapTo(mutableSetOf()) { it.title } else emptySet()
        write(run) { onEpisodesQueued(started.size, titles) }
    }

    /** True on mobile data while this profile downloads over Wi-Fi only. The sync then waits for Wi-Fi. */
    private suspend fun waitsForWifi(): Boolean =
        (isMetered() && settings.downloadsWifiOnlyFlow.first()).also { if (it) requestSync(true) }

    private suspend fun refreshRegistry(run: Run): ApiResult<Unit> {
        // The saved ones first: the server may not know yet that a download is finished here.
        val saved = downloads.seedSaved(run.owner.serverId, run.owner.accountId, run.owner.profileId) {
            savedDownloads(run).map { it.record }
        }
        return downloads.refresh(
            keepIdsAbsentFromServer = saved,
            serverId = run.owner.serverId, profileId = run.owner.profileId, accountId = run.owner.accountId,
        ).also { ensureOwner(run) }
    }

    private suspend fun detail(run: Run, contentId: String): ApiResult<ItemDetail> =
        catalog.getItemDetail(contentId, run.authority.scope).also { ensureOwner(run) }

    private suspend fun saved(run: Run): List<SeriesMonitorEntity> =
        dao.all(run.owner.serverId, run.owner.accountId, run.owner.profileId)

    /** Downloads deleted here that the server may still have. */
    private suspend fun pendingDeletes(run: Run): Set<String> =
        downloads.pendingDeletionsForScope(run.owner.serverId, run.owner.accountId, run.owner.profileId).mapTo(mutableSetOf()) { it.recordId }

    private suspend fun savedDownloads(run: Run): List<DownloadSidecar> =
        metadata.listSidecars(run.owner.serverId, run.owner.accountId, run.owner.profileId)

    private suspend fun savedEpisodes(run: Run): List<DownloadSidecar> = savedDownloads(run).filter { it.seriesContentId != null }

    /** Drops a monitor that is gone from the server. False, and it stays for a later try, when what it left there can't be read now. */
    private suspend fun remove(run: Run, id: String): Boolean {
        endEpisodes(run, id)
        return endUnsavedEpisodes(run, id).also { if (it) forget(run, id) }
    }

    private suspend fun forget(run: Run, id: String) =
        write(run) { dao.delete(run.owner.serverId, run.owner.accountId, run.owner.profileId, id) }

    /**
     * Deletes the entries a sync registered for a monitor and hadn't saved here when
     * it ended. The server registers nothing twice, so a new monitor of the series
     * would never get those episodes. False when they couldn't be read.
     */
    private suspend fun endUnsavedEpisodes(run: Run, monitorId: String): Boolean {
        if (refreshRegistry(run) !is ApiResult.Success) return false
        val leftOver = downloads.records.value.filter {
            it.batchId == monitorId && (!it.statusEnum().hasEnded() || it.statusEnum() == DownloadStatus.Failed)
        }
        for (record in leftOver) {
            // One downloaded by hand meanwhile can use the same entry.
            if (downloadDao.getByRecordId(record.id) == null) {
                downloads.enqueueDurableDelete(run.owner.serverId, run.owner.accountId, run.owner.profileId, record.id, null)
            }
        }
        return true
    }

    /** Deletes what a monitor still had to download; finished episodes stay. */
    private suspend fun endEpisodes(run: Run, monitorId: String) {
        fun DownloadSidecar?.isUnfinished() = this != null && record.batchId == monitorId &&
            (!record.statusEnum().hasEnded() || record.statusEnum() == DownloadStatus.Paused)
        for (episode in savedEpisodes(run).filter { it.isUnfinished() }) {
            val id = episode.record.id
            val fileId = episode.record.mediaFileId
            enqueuer.cancel(id)
            // Read again: it can have finished before its job stopped.
            val now = metadata.readSidecar(run.owner.serverId, run.owner.accountId, run.owner.profileId, fileId)
            if (now?.record?.id != id || !now.isUnfinished()) continue
            enqueuer.deleteLocalCopy(id, fileId, run.owner)
        }
    }

    /** [asOwner] for a change by the viewer: only for who was signed in before the wait for [listLock]. */
    private suspend fun <T : Any> forOwner(block: suspend (Run) -> T): T? = asOwner { run ->
        listLock.withLock {
            ensureOwner(run)
            block(run)
        }
    }

    /** Runs [block] for whoever is signed in. Null when nobody is, or when that changed before it was done. */
    private suspend fun <T : Any> asOwner(block: suspend (Run) -> T): T? {
        val authority = authorities.snapshotDurableLoginAuthority() ?: return null
        val owner = authority.scope.profileId?.let { CancelScope(authority.scope.serverId, it, authority.scope.accountId.orEmpty()) } ?: return null
        return try {
            block(Run(authority, owner))
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            // How the downloads code, and ensureOwner, say so.
            if (authorities.snapshotDurableLoginAuthority() == authority) throw e
            Log.i(TAG, "the profile changed")
            null
        }
    }

    private suspend fun ensureOwner(run: Run) =
        check(authorities.snapshotDurableLoginAuthority() == run.authority) { "The profile changed" }

    /** Writes only while [run]'s owner still owns the app's identity. */
    private suspend fun write(run: Run, block: suspend () -> Unit) {
        ensureOwner(run)
        val written = transitions.withCurrentGeneration(run.authority.scope.identityGeneration) { block(); true }
        check(written == true) { "The profile changed" }
    }

    private fun SeriesMonitor.toEntity(owner: CancelScope) = SeriesMonitorEntity(
        serverId = owner.serverId, accountId = owner.accountId, profileId = owner.profileId, id = id, seriesId = seriesId,
        seriesTitle = seriesTitle, mode = mode, targetSeason = targetSeason, seasonNumbers = seasonNumbers.joinToString(","),
        deleteWatched = deleteWatched,
        maxStorageBytes = maxStorageBytes, quality = quality, active = active, etag = etag,
    )

    private fun SeriesMonitorEntity.toModel() = SeriesMonitor(
        id = id, seriesId = seriesId, mode = mode, targetSeason = targetSeason,
        seasonNumbers = seasonNumbers.split(',').mapNotNull { it.toIntOrNull() }, deleteWatched = deleteWatched,
        maxStorageBytes = maxStorageBytes, quality = quality, active = active, etag = etag, seriesTitle = seriesTitle,
    )

    private companion object {
        const val TAG = "SeriesMonitors"

        /** Neither on this device nor on its way. */
        val GAVE_UP = setOf(DownloadStatus.Failed, DownloadStatus.Cancelled)
    }
}

/**
 * The entries of [registry] that one of the [synced] monitors registered and this
 * device hasn't saved. The server files them under the monitor's id. Any other
 * entry of the series can be a leftover that nobody asked this device to download.
 */
internal fun newMonitoredEpisodes(
    registry: List<DownloadRecord>,
    saved: List<DownloadSidecar>,
    synced: List<SeriesMonitor>,
): Map<SeriesMonitor, List<DownloadRecord>> {
    val savedIds = saved.mapTo(mutableSetOf()) { it.record.id }
    val savedFiles = saved.mapTo(mutableSetOf()) { it.record.mediaFileId }
    return synced.associateWith { monitor ->
        registry.filter { record ->
            record.batchId == monitor.id && record.contentId == monitor.seriesId && record.episodeId != null &&
                record.id !in savedIds && record.mediaFileId !in savedFiles &&
                record.statusEnum() in ADOPTABLE
        }
    }.filterValues { it.isNotEmpty() }
}

/**
 * What a sync takes over from the server's list. A failed one shows its reason and Retry:
 * the server doesn't register it again.
 */
private val ADOPTABLE = setOf(DownloadStatus.Preparing, DownloadStatus.Ready, DownloadStatus.Failed)

/** The profile this entry files downloads under; null without one. */
fun ServerEntry?.downloadOwner(): CancelScope? =
    this?.profileId?.let { CancelScope(id, it, accountId.orEmpty()) }

/**
 * Whether a notification may name what this profile downloads. Anyone holding the
 * phone can read it, so not for a profile with a PIN or one this device doesn't know,
 * nor once the server ended the session.
 */
fun ServerRegistry.mayNameDownloads(owner: CancelScope): Boolean =
    accounts.value.firstOrNull { it.localAccountId == owner.accountId && !it.needsSignIn }
        ?.cachedProfiles?.firstOrNull { it.id == owner.profileId }?.hasPin == false

/** An answer a later attempt can change; anything else is the server's decision. */
private fun ApiResult<*>.isTemporary(): Boolean = when (this) {
    is ApiResult.Success -> false
    is ApiResult.NetworkError -> true
    // A lapsed or changed PIN is settled by entering it again: a stop has to outlast that.
    is ApiResult.Error -> code == 0 || code == 401 || code == 408 || code == 429 || code >= 500 || error == PROFILE_VERIFICATION_REQUIRED
}

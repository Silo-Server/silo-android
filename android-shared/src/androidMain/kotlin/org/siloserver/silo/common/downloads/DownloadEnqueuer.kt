package org.siloserver.silo.common.downloads

import android.content.Context
import android.util.Log
import java.util.UUID
import java.util.concurrent.TimeoutException
import org.siloserver.silo.common.R
import androidx.work.Operation
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.player.PlaybackCapabilityDetector
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.common.settings.dolbyVisionPolicySnapshot
import org.siloserver.silo.model.download.DownloadQuality
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.effectiveDefault
import org.siloserver.silo.model.download.DownloadMediaType
import org.siloserver.silo.model.download.DownloadRequest
import org.siloserver.silo.model.download.DownloadSidecar
import org.siloserver.silo.model.download.DownloadStatus
import org.siloserver.silo.model.download.SkippedDownload
import org.siloserver.silo.model.download.statusEnum
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.DownloadsRepository
import org.siloserver.silo.repository.ProfileRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.EpisodeCodeStyle

/**
 * Thin Android-side helper that combines the cross-platform
 * [DownloadsRepository.create] call with the platform-specific
 * [DownloadWorker.enqueue] handoff. Centralises the (serverId, accountId, profileId)
 * resolution so ViewModels stay free of Android `Context` references.
 *
 * Also responsible for stashing the catalog metadata on disk at download
 * start: we resolve the [ItemDetail] here (one network call) and write the
 * initial [DownloadSidecar] before the worker even starts streaming bytes.
 * This is the only place we have both the catalog row and the download
 * record at the same time, so an offline app launch later doesn't need a
 * network round-trip to render the row's title and poster.
 */
class DownloadEnqueuer(
    private val context: Context,
    private val repository: DownloadsRepository,
    private val serverRegistry: ServerRegistry,
    private val profileRepository: ProfileRepository,
    private val playerSettingsStore: PlayerSettingsStore,
    private val catalogRepository: CatalogRepository,
    private val storage: DownloadStorage,
    private val metadataStore: DownloadMetadataStore,
    private val authorities: org.siloserver.silo.network.DurableLoginAuthorityProvider? = null,
    private val transitions: org.siloserver.silo.network.IdentityTransitionBarrier? = null,
    private val devices: org.siloserver.silo.network.DeviceMetadataProvider? = null,
    /** Supplies the decode caps sent with each create; null sends none. */
    private val capabilityDetector: PlaybackCapabilityDetector? = null,
) {
    private val localCopies = RevokedDownloadCleanup(context, storage, metadataStore)

    /**
     * Single-file download (movie or individual episode by fileId). Server
     * creates the record, we stash the sidecar, then the [DownloadWorker]
     * picks it up. On server failure, returns the [ApiResult.Error] /
     * [ApiResult.NetworkError] unchanged so the caller can surface a toast.
     */
    suspend fun start(
        contentId: String,
        fileId: Int,
        displayTitle: String,
        downloadQualityOverride: DownloadQuality? = null,
    ): ApiResult<Unit> {
        val authority = authorities?.snapshotDurableLoginAuthority()
        if (authorities != null && authority == null) return clientError(0, "identity_changed", R.string.downloads_error_needsLogin, "Downloads need a saved login.")
        Log.i(TAG, "start: contentId=$contentId fileId=$fileId title=$displayTitle")
        if (activeDownloadExists(fileId)) {
            Log.i(TAG, "start: fileId=$fileId already queued/downloading — skipping duplicate")
            return alreadyActive()
        }
        val record = when (val r = repository.create(
            downloadRequest(
                contentId = contentId,
                fileId = fileId,
                downloadQualityOverride = downloadQualityOverride,
            ),
            expectedAuthority = authority,
        )) {
            is ApiResult.Success -> r.data.also { Log.i(TAG, "start: server record id=${it.id} status=${it.status}") }
            is ApiResult.Error -> { Log.w(TAG, "start: server error ${r.code} ${r.message}"); return r }
            is ApiResult.NetworkError -> { Log.w(TAG, "start: network error", r.exception); return ApiResult.NetworkError(r.exception) }
        }
        val sidecar = buildInitialSidecar(record, contentId, displayTitle)
        finalizeAndEnqueue(record, sidecar, displayTitle, authority)
        return ApiResult.Success(Unit)
    }

    /**
     * Single-episode download. Resolves the episode's catalog row for rich
     * sidecar metadata (series title, S/E numbers, still image). The server
     * registers the entry under `seriesContentId` with `episodeContentId` as
     * its episode, and rejects an episode sent as the content id; the
     * `fileId` chosen here is the user-preferred quality.
     */
    suspend fun startEpisode(
        seriesContentId: String,
        episodeContentId: String,
        fileId: Int,
        seriesTitle: String,
        seasonNumber: Int?,
        episodeNumber: Int?,
        episodeTitle: String?,
        posterUrl: String? = null,
        posterIsEpisodeStill: Boolean? = null,
        downloadQualityOverride: DownloadQuality? = null,
    ): ApiResult<Unit> {
        val authority = authorities?.snapshotDurableLoginAuthority()
        if (authorities != null && authority == null) return clientError(0, "identity_changed", R.string.downloads_error_needsLogin, "Downloads need a saved login.")
        Log.i(TAG, "startEpisode: series=$seriesContentId ep=$episodeContentId fileId=$fileId S${seasonNumber}E${episodeNumber}")
        if (activeDownloadExists(fileId)) {
            Log.i(TAG, "startEpisode: fileId=$fileId already queued/downloading — skipping duplicate")
            return alreadyActive()
        }
        val shownEpisodeTitle = episodeTitle?.takeIf { it.isNotBlank() }
        val record = when (val r = repository.create(
            downloadRequest(
                contentId = seriesContentId,
                episodeId = episodeContentId,
                fileId = fileId,
                downloadQualityOverride = downloadQualityOverride,
            ),
            expectedAuthority = authority,
        )) {
            // Asked for by hand, even if a monitor registered it first: stopping the monitor leaves it alone.
            is ApiResult.Success -> r.data.copy(batchId = null)
            is ApiResult.Error -> { Log.w(TAG, "startEpisode: server error ${r.code} ${r.message}"); return r }
            is ApiResult.NetworkError -> { Log.w(TAG, "startEpisode: network error", r.exception); return ApiResult.NetworkError(r.exception) }
        }
        val episodeDetail = (catalogRepository.getItemDetail(episodeContentId) as? ApiResult.Success)?.data
        // Unknown numbers leave the S/E label out rather than print "S0E0".
        // A date-labeled series (sports) stores the air date instead.
        val episodeCode = if (seasonNumber != null && episodeNumber != null) {
            episodeTag(seasonNumber, episodeNumber, episodeDetail?.episodeLabels, episodeDetail?.airDate)
        } else {
            null
        }
        val displayTitle = listOfNotNull(seriesTitle, episodeCode).joinToString(" ") +
            (shownEpisodeTitle?.let { " · $it" } ?: "")
        val version = episodeDetail?.versionFor(record.mediaFileId)
        val sidecar = DownloadSidecar(
            record = record,
            title = seriesTitle,
            subtitle = listOfNotNull(episodeCode, shownEpisodeTitle).joinToString(" · ").ifEmpty { null },
            posterUrl = posterUrl,
            posterIsEpisodeStill = posterIsEpisodeStill,
            episodeUserData = episodeDetail?.userData,
            seriesTitle = seriesTitle,
            seriesContentId = seriesContentId,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            fileName = version?.fileName,
            container = version?.container,
            mediaType = DownloadMediaType.TvShow.wire,
            updatedAtMs = System.currentTimeMillis(),
        )
        finalizeAndEnqueue(record, sidecar, displayTitle, authority)
        return ApiResult.Success(Unit)
    }

    /** Whole-series download; see [startBatch]. */
    suspend fun startSeries(seriesContentId: String): ApiResult<Unit> = startBatch(seriesContentId, seasonNumber = null)

    /** Downloads every episode of one season; [seasonNumber] 0 is Specials. See [startBatch]. */
    suspend fun startSeason(seriesContentId: String, seasonNumber: Int): ApiResult<Unit> =
        startBatch(seriesContentId, seasonNumber)

    /**
     * Series or season download. One request with `series=true` returns N
     * records sharing a `batch_id`. We then look up the series detail + every
     * episode's metadata to enrich each record's sidecar (so the Downloads
     * tab can show "Severance · S01E03 · Defiant Jazz" rather than just a
     * file id), and enqueue one worker per record.
     *
     * Best-effort metadata: if catalog calls fail mid-way through, the
     * remaining sidecars get bare-bones titles instead of failing the
     * whole batch.
     */
    private suspend fun startBatch(seriesContentId: String, seasonNumber: Int?): ApiResult<Unit> {
        val authority = authorities?.snapshotDurableLoginAuthority()
        if (authorities != null && authority == null) return clientError(0, "identity_changed", R.string.downloads_error_needsLogin, "Downloads need a saved login.")
        Log.i(TAG, "startBatch: contentId=$seriesContentId season=${seasonNumber ?: "all"}")
        val created = when (val r = repository.createBatch(
            downloadRequest(
                contentId = seriesContentId,
                series = true,
                seasonNumber = seasonNumber,
                // Always Original, whatever the default quality is: a server
                // without `bulk_quality` refuses any other quality for a batch.
                downloadQualityOverride = DownloadQuality.Original,
            ),
            expectedAuthority = authority,
        )) {
            is ApiResult.Success -> r.data
            is ApiResult.Error -> { Log.w(TAG, "startBatch: server error ${r.code} ${r.message}"); return r }
            is ApiResult.NetworkError -> { Log.w(TAG, "startBatch: network error", r.exception); return ApiResult.NetworkError(r.exception) }
        }
        val records = created.downloads
        if (records.isEmpty()) return batchOutcome(created.skipped)

        val started = takeFromMonitors(records, authority)
        val series = (catalogRepository.getItemDetail(seriesContentId) as? ApiResult.Success)?.data
        val skipped = created.skipped.toMutableList()
        for (registered in records) {
            if (registered.id in started) continue
            // Same duplicate guard as start/startEpisode: a second worker for
            // an already-active fileId would wipe the first one's partial.
            if (activeDownloadExists(registered.mediaFileId) || completedLocalExists(registered, authority)) {
                Log.i(TAG, "startBatch: fileId=${registered.mediaFileId} already queued/downloading — skipping duplicate")
                continue
            }
            val record = restartedIfAbandoned(registered, seriesContentId, authority)
            if (record == null) {
                skipped += SkippedDownload(registered.episodeId.orEmpty(), registered.status)
                continue
            }
            val episode = record.episodeId?.let { (catalogRepository.getItemDetail(it) as? ApiResult.Success)?.data }
            startSaved(episodeSidecar(record.copy(batchId = null), seriesContentId, series, episode), authority)
        }
        return batchOutcome(skipped)
    }

    /** The row for an episode the server registered, named from the episode's own page and its series'. */
    fun episodeSidecar(record: DownloadRecord, seriesContentId: String, series: ItemDetail?, episode: ItemDetail?): DownloadSidecar {
        val seriesTitle = series?.title ?: UNKNOWN_SERIES_TITLE
        val season = episode?.seasonNumber
        val number = episode?.episodeNumber
        val version = episode?.versionFor(record.mediaFileId)
        return DownloadSidecar(
            record = record,
            title = seriesTitle,
            subtitle = if (season == null || number == null) UNKNOWN_EPISODE_SUBTITLE else {
                listOf(episodeTag(season, number, series?.episodeLabels, episode.airDate), episode.title).filter { it.isNotBlank() }.joinToString(" · ")
            },
            posterUrl = series?.posterUrl,
            posterThumbhash = series?.posterThumbhash,
            posterIsEpisodeStill = false,
            episodeUserData = episode?.userData,
            seriesTitle = seriesTitle,
            seriesContentId = seriesContentId,
            seasonNumber = season,
            episodeNumber = number,
            fileName = version?.fileName,
            container = version?.container,
            mediaType = DownloadMediaType.TvShow.wire,
            updatedAtMs = System.currentTimeMillis(),
            failureCode = DownloadFailure.ServerFailed.code.takeIf { record.statusEnum() == DownloadStatus.Failed },
        )
    }

    /** Saves the row of a download that has no job, and starts or continues it. */
    suspend fun startSaved(saved: DownloadSidecar, authority: org.siloserver.silo.network.DurableLoginAuthority?) =
        finalizeAndEnqueue(saved.record, saved, saved.notificationTitle(), authority)

    /** Ends the job of a download that has to wait. Its row stays for [startSaved]. */
    suspend fun holdBack(downloadId: String) = DownloadWorker.stopForRestart(context, downloadId)

    /** The downloads that have an unfinished job, or null when WorkManager can't say. */
    suspend fun idsWithJob(): Set<String>? = withContext(Dispatchers.IO) {
        runCatching {
            WorkManager.getInstance(context)
                .getWorkInfos(WorkQuery.fromStates(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED))
                .get()
                .mapNotNullTo(mutableSetOf()) { job -> job.tags.firstNotNullOfOrNull(DownloadWorker::downloadIdFromTag) }
        }.getOrNull()
    }

    /**
     * A batch hands back an episode's existing entry as it is, and the server
     * refuses the file of one it gave up on. Asking for that episode alone
     * replaces the entry. Null when that is refused too.
     */
    private suspend fun restartedIfAbandoned(
        record: org.siloserver.silo.model.download.DownloadRecord,
        seriesContentId: String,
        authority: org.siloserver.silo.network.DurableLoginAuthority?,
    ): org.siloserver.silo.model.download.DownloadRecord? {
        val status = record.statusEnum()
        if (status != DownloadStatus.Failed && status != DownloadStatus.Cancelled) return record
        val restarted = repository.create(
            downloadRequest(
                contentId = seriesContentId,
                episodeId = record.episodeId,
                fileId = record.mediaFileId,
                downloadQualityOverride = DownloadQuality.Original,
            ),
            expectedAuthority = authority,
        )
        Log.i(TAG, "startBatch: fileId=${record.mediaFileId} was ${record.status}, restarted=${restarted is ApiResult.Success}")
        return (restarted as? ApiResult.Success)?.data
    }

    private fun batchOutcome(skipped: List<SkippedDownload>): ApiResult<Unit> =
        if (skipped.isEmpty()) ApiResult.Success(Unit) else ApiResult.Error(0, "downloads_partially_skipped",
            context.resources.getQuantityString(R.plurals.downloads_error_partiallySkipped, skipped.size, skipped.size, LocaleFormat.integer(skipped.size)),
            "${skipped.size} episodes could not be downloaded. Available episodes were queued.")

    private suspend fun completedLocalExists(
        record: org.siloserver.silo.model.download.DownloadRecord,
        authority: org.siloserver.silo.network.DurableLoginAuthority?,
    ): Boolean {
        val owner = authority ?: return false
        if (owner != authorities?.snapshotDurableLoginAuthority()) return false
        val profile = owner.scope.profileId ?: return false
        val account = owner.scope.accountId.orEmpty()
        val local = metadataStore.readSidecar(owner.scope.serverId, account, profile, record.mediaFileId) ?: return false
        return local.record.id == record.id && local.record.statusEnum() == DownloadStatus.Completed &&
            storage.exists(owner.scope.serverId, account, profile, record.mediaFileId)
    }

    /**
     * Makes the saved episodes of a batch the viewer's own, before the batch reads a
     * page for each: stopping the monitor or Delete after watching leaves them alone,
     * also when the app is closed meanwhile. One the monitor holds back has no job, and
     * without its monitor nothing would start it, so it is started here. Returns those.
     */
    private suspend fun takeFromMonitors(
        records: List<DownloadRecord>,
        authority: org.siloserver.silo.network.DurableLoginAuthority?,
    ): Set<String> {
        val scope = authority?.scope ?: return emptySet()
        val profileId = scope.profileId ?: return emptySet()
        val accountId = scope.accountId.orEmpty()
        val asked = records.associateBy { it.mediaFileId }
        val monitored = metadataStore.listSidecars(scope.serverId, accountId, profileId)
            .filter { it.record.batchId != null && it.record.mediaFileId in asked }
        if (monitored.isEmpty()) return emptySet()
        val withJob = idsWithJob()
        // Of an entry the server replaced or gave up on, the batch starts the new one.
        val (waiting, others) = monitored.partition {
            val record = asked.getValue(it.record.mediaFileId)
            withJob != null && it.record.id !in withJob && !it.record.statusEnum().hasEnded() &&
                record.id == it.record.id && !record.statusEnum().hasEnded()
        }
        whileOwner(authority) { metadataStore.clearBatches(scope.serverId, accountId, profileId, others.map { it.record.mediaFileId }) }
        waiting.forEach { startSaved(it.copy(record = it.record.copy(batchId = null)), authority) }
        return waiting.mapTo(mutableSetOf()) { it.record.id }
    }

    /**
     * True when the active scope already has a queued/downloading record for
     * [fileId]. Two workers for one fileId share the same on-disk target, and
     * [DownloadStorage.prepareWrite] recreates that directory — so a duplicate
     * enqueue lets the second worker wipe the first one's partial mid-stream.
     * The sidecar store is the local source of truth for per-scope status —
     * but only while a worker is actually alive for it: a row can outlive its
     * work (cancel, process death mid-stream, WorkManager pruning), and a
     * stale Queued/Downloading row would otherwise block every future enqueue
     * for that file forever. So a row with no live work is dropped, not honoured.
     * One a series monitor started becomes the viewer's own here.
     */
    private suspend fun activeDownloadExists(fileId: Int): Boolean {
        val serverId = serverRegistry.activeServerId.value ?: DEFAULT_SERVER_ID
        val accountId = serverRegistry.activeAccountId.value.orEmpty()
        val profileId = profileRepository.getActiveProfileId() ?: DEFAULT_PROFILE_ID
        val existing = runCatching { metadataStore.readSidecar(serverId, accountId, profileId, fileId) }.getOrNull()
            ?: return false
        val status = existing.record.statusEnum()
        // Paused by the viewer: it has no job, and only Resume starts it again.
        if (status == DownloadStatus.Paused) {
            metadataStore.clearBatch(serverId, accountId, profileId, fileId)
            return true
        }
        val claimsActive = when (status) {
            DownloadStatus.Queued, DownloadStatus.Downloading -> true
            else -> false
        }
        if (!claimsActive) return false
        // WorkManager commits an enqueue on its own executor, so a just-written
        // row can briefly have no visible work. Trust the row inside that window
        // rather than racing a double-tap into a second worker.
        if (System.currentTimeMillis() - existing.updatedAtMs < WORK_VISIBILITY_GRACE_MS || hasLiveWork(existing.record.id)) {
            // Asked for by hand now, even if a monitor started it: stopping the monitor leaves it alone.
            metadataStore.clearBatch(serverId, accountId, profileId, fileId)
            return true
        }
        Log.i(TAG, "activeDownloadExists: fileId=$fileId sidecar is stale (no live work) — dropping")
        runCatching { metadataStore.deleteSidecar(serverId, accountId, profileId, fileId) }
            .onFailure { Log.w(TAG, "activeDownloadExists: stale deleteSidecar failed for fileId=$fileId", it) }
        return false
    }

    /** True when WorkManager still holds a non-terminal worker for [downloadId].
     *  Unknown (query threw) is reported as live so an unreadable WorkManager
     *  can't turn the duplicate guard into a partial-wiping double enqueue. */
    private suspend fun hasLiveWork(downloadId: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork(DownloadWorker.tagFor(downloadId))
                .get()
                .any { !it.state.isFinished }
        }.getOrElse {
            Log.w(TAG, "hasLiveWork: WorkManager query failed for id=$downloadId", it)
            true
        }
    }

    private suspend fun downloadRequest(
        contentId: String,
        fileId: Int? = null,
        episodeId: String? = null,
        series: Boolean = false,
        seasonNumber: Int? = null,
        downloadQualityOverride: DownloadQuality? = null,
    ): DownloadRequest {
        val quality = downloadQualityOverride
            ?: repository.capability.value.effectiveDefault(
                DownloadQuality.fromWire(playerSettingsStore.defaultDownloadQualityFlow.first()),
            )
        return DownloadRequest(
            contentId = contentId,
            episodeId = episodeId,
            fileId = fileId,
            series = series,
            seasonNumber = seasonNumber,
            quality = quality.wire,
            targetBitrateKbps = quality.targetBitrateKbps,
            // A failed probe must not block the download; the server then
            // treats the device as able to play the original.
            caps = capabilityDetector?.let { detector ->
                withContext(Dispatchers.Default) {
                    runCatching { detector.downloadCaps(dolbyVision = playerSettingsStore.dolbyVisionPolicySnapshot()) }
                        .onFailure { Log.w(TAG, "download caps probe failed", it) }
                        .getOrNull()
                }
            },
        )
    }

    private val networkRule = Mutex()

    /**
     * Gives the unfinished downloads of one profile the network rule its "Wi-Fi
     * only" setting asks for now. A job can't be read back from WorkManager, so
     * each one is rebuilt from its saved row. One without a row, or queued by
     * another sign-in, is left as it is: it must not continue as this one.
     * One call at a time, so the last one to finish read the latest setting.
     */
    suspend fun applyNetworkRule(scope: CancelScope) = networkRule.withLock {
        val authority = authorities?.snapshotDurableLoginAuthority() ?: return@withLock
        val owner = authority.scope
        if (owner.serverId != scope.serverId || owner.accountId.orEmpty() != scope.accountId || owner.profileId != scope.profileId) return@withLock
        val deviceId = devices?.current()?.id ?: return@withLock
        val wifiOnly = playerSettingsStore.downloadsWifiOnlyFlow.first()
        val ownerTag = DownloadWorker.ownerTag(authority.loginId, owner.serverUrl, deviceId)
        val outdated = withContext(Dispatchers.IO) {
            WorkManager.getInstance(context)
                .getWorkInfos(WorkQuery.fromStates(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED))
                .get()
        }.filter { ownerTag in it.tags && it.constraints.requiredNetworkType != DownloadWorker.networkRule(wifiOnly) }
        if (outdated.isEmpty()) return@withLock
        for (saved in metadataStore.listSidecars(scope.serverId, scope.accountId, scope.profileId)) {
            val job = outdated.firstOrNull { DownloadWorker.tagFor(saved.record.id) in it.tags } ?: continue
            val request = transferRequest(
                saved, saved.notificationTitle(), scope.serverId, scope.accountId, scope.profileId,
                wifiOnly, deviceId, authority, workId = job.id,
            )
            transitions?.withCurrentGeneration(owner.identityGeneration) {
                DownloadWorker.updateNetworkRule(context, saved.record.id, request)
            } ?: return@withLock
        }
    }

    private fun transferRequest(
        sidecar: DownloadSidecar,
        displayTitle: String,
        serverId: String,
        accountId: String,
        profileId: String,
        wifiOnly: Boolean,
        deviceId: String?,
        authority: org.siloserver.silo.network.DurableLoginAuthority?,
        workId: UUID? = null,
    ) = DownloadWorker.request(
        downloadId = sidecar.record.id,
        fileId = sidecar.record.mediaFileId,
        serverId = serverId,
        accountId = accountId,
        profileId = profileId,
        fileName = sidecar.fileName,
        container = sidecar.container,
        mediaType = sidecar.mediaType,
        displayTitle = displayTitle,
        wifiOnly = wifiOnly,
        deviceId = deviceId,
        loginId = authority?.loginId,
        origin = authority?.scope?.serverUrl,
        revision = sidecar.record.revision,
        workId = workId,
    )

    /**
     * Common tail: persists the sidecar and kicks off the
     * [DownloadWorker]. Pulls (serverId, accountId, profileId, wifiOnly) here once so
     * each entry point doesn't repeat the lookup. [restartOf] is the saved
     * download that this one starts again.
     */
    private suspend fun finalizeAndEnqueue(
        record: org.siloserver.silo.model.download.DownloadRecord,
        sidecar: DownloadSidecar,
        displayTitle: String,
        authority: org.siloserver.silo.network.DurableLoginAuthority?,
        restartOf: DownloadSidecar? = null,
    ) {
        check(authorities == null || authority == authorities.snapshotDurableLoginAuthority()) { "The download owner changed" }
        val serverId = serverRegistry.activeServerId.value ?: DEFAULT_SERVER_ID
        // The owner's account when there is one: the download is filed under
        // the account whose credentials created it.
        val accountId = authority?.scope?.accountId ?: serverRegistry.activeAccountId.value.orEmpty()
        val profileId = profileRepository.getActiveProfileId() ?: DEFAULT_PROFILE_ID
        val wifiOnly = playerSettingsStore.downloadsWifiOnlyFlow.first()
        val deviceId = devices?.current()?.id
        check(authority == null || !deviceId.isNullOrBlank()) { "The download device is unavailable" }
        fun enqueue() = DownloadWorker.enqueue(
            context,
            record.id,
            transferRequest(sidecar, displayTitle, serverId, accountId, profileId, wifiOnly, deviceId, authority),
        )
        // The Room metadata row is what makes the download visible in the
        // Downloads tab (it's the source of truth there). A write failure would
        // create an invisible download — log loudly. (Recovery: the worker
        // re-asserts the row on status transitions; full create-if-missing is a
        // tracked follow-up.)
        suspend fun persistAndEnqueue(): Operation {
            if (restartOf == null) {
                // The server keeps one entry per title. When it held another version, that
                // version's row goes with the write below, so nothing would point at its partial.
                metadataStore.fileIdOf(serverId, accountId, profileId, record.id)?.takeIf { it != record.mediaFileId }?.let { otherVersion ->
                    withContext(Dispatchers.IO) { storage.delete(serverId, accountId, profileId, otherVersion) }
                }
                // An earlier download of this file loses its row here, so it leaves the list too.
                val replaced = metadataStore.readSidecar(serverId, accountId, profileId, record.mediaFileId)?.record?.id
                repository.upsertLocal(record, replacing = replaced)
                metadataStore.writeSidecar(serverId, accountId, profileId, sidecar)
                return enqueue()
            }
            check(metadataStore.readSidecar(serverId, accountId, profileId, record.mediaFileId)?.record?.id == restartOf.record.id) {
                "The saved download changed"
            }
            // Bytes the new entry can't continue would still count against the storage limit.
            if (sidecar.localUri == null) withContext(Dispatchers.IO) { storage.delete(serverId, accountId, profileId, record.mediaFileId) }
            val notQueued = record.withWorkerStatus(restartOf.record.status)
            metadataStore.writeSidecar(serverId, accountId, profileId, sidecar.copy(record = notQueued, failureCode = restartOf.failureCode))
            repository.upsertLocal(notQueued, replacing = restartOf.record.id)
            val queued = enqueue()
            queued.awaitCommit()
            // The job writes the row under this same lock, so only after this.
            metadataStore.writeSidecar(serverId, accountId, profileId, sidecar)
            repository.upsertLocal(record)
            return queued
        }
        // The row, the job and its network rule belong together: a caller that
        // leaves doesn't stop this halfway.
        withContext(NonCancellable) {
            val queued = checkNotNull(whileOwner(authority) { persistAndEnqueue() }) { "The download owner changed" }
            // A setting changed since it was read above may have missed this job.
            try {
                queued.awaitCommit()
                if (playerSettingsStore.downloadsWifiOnlyFlow.first() != wifiOnly) applyNetworkRule(CancelScope(serverId, profileId, accountId))
            } catch (e: Exception) {
                Log.w(TAG, "could not check the network rule id=${record.id}", e)
            }
        }
    }

    /** The title a download's notification shows, from what was saved with it. */
    private fun DownloadSidecar.notificationTitle(): String =
        if (mediaType == DownloadMediaType.TvShow.wire) listOfNotNull(title, subtitle).joinToString(" ") else title

    private suspend fun buildInitialSidecar(
        record: org.siloserver.silo.model.download.DownloadRecord,
        contentId: String,
        fallbackTitle: String,
    ): DownloadSidecar {
        val detail = when (val r = catalogRepository.getItemDetail(contentId)) {
            is ApiResult.Success -> r.data
            else -> null
        }
        // An edition without a cover of its own shows its book's, as the book's page does.
        val cover = detail?.workId?.takeIf { detail.posterUrl.isNullOrBlank() }
            ?.let { book -> (catalogRepository.getItemDetail(book) as? ApiResult.Success)?.data }
            ?: detail
        val version = detail?.versionFor(record.mediaFileId)
        val mediaType = DownloadMediaType.fromCatalogType(detail?.type)
        return DownloadSidecar(
            record = record,
            title = detail?.title ?: fallbackTitle,
            posterUrl = cover?.posterUrl,
            posterThumbhash = cover?.posterThumbhash,
            posterIsEpisodeStill = cover?.posterIsEpisodeStill,
            // The server's progress list leaves ebooks out, so nothing would ever correct theirs.
            episodeUserData = detail?.userData?.takeIf { mediaType != DownloadMediaType.Ebook },
            year = detail?.year?.takeIf { it > 0 },
            seriesTitle = detail?.seriesTitle,
            // Stable TV grouping key — present for episode detail downloads via the
            // main detail button (this path), so they group like startEpisode's.
            seriesContentId = detail?.seriesId,
            seasonNumber = detail?.seasonNumber,
            episodeNumber = detail?.episodeNumber,
            subtitle = detail?.let { d ->
                val season = d.seasonNumber
                val episode = d.episodeNumber
                when {
                    d.seriesTitle != null && season != null && episode != null ->
                        "${d.seriesTitle} · ${episodeTag(season, episode, d.episodeLabels, d.airDate)}"
                    d.year > 0 -> "${d.year}"
                    else -> null
                }
            },
            fileName = version?.fileName,
            container = version?.container,
            mediaType = mediaType.wire,
            overview = detail?.overview,
            // Author drives the Downloads-tab books tiering (author → book) — capture
            // it for ebooks too, not just audiobooks.
            author = detail?.audiobook?.authorNames ?: detail?.ebook?.authorNames,
            narrator = detail?.audiobook?.narratorNames,
            // Truthful PER-FILE duration: a download is one file, and for a
            // multi-part audiobook the offline player treats this as the
            // stream's length — the whole-book total would run the slider and
            // resume in whole-book space against a single part's bytes. Fall
            // back to the audiobook total only when the file has no probed
            // duration.
            durationSeconds = version?.duration?.takeIf { it > 0.0 }
                ?: detail?.audiobook?.totalDurationSeconds?.toDouble(),
            chapters = version?.chapters,
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    private fun ItemDetail.versionFor(fileId: Int): FileVersion? =
        versions.firstOrNull { it.fileId == fileId }

    /**
     * Starts the saved download of [fileId] again: the same title, file and
     * quality. The server is asked first, because it may have given up on the
     * entry: `create` hands back one that is still good and replaces a failed
     * one. The partial is continued when the entry still names the same bytes,
     * and deleted otherwise. Until the new job is saved, the row says why it
     * failed, so a process that ends in between leaves Retry in place.
     */
    suspend fun retry(recordId: String, fileId: Int, scope: CancelScope): ApiResult<Unit> {
        val authority = authorities?.snapshotDurableLoginAuthority()
        ownerError(authority, scope)?.let { return it }
        val slot = metadataStore.readSidecar(scope.serverId, scope.accountId, scope.profileId, fileId)
            ?.takeIf { it.record.id == recordId }
            ?: return ApiResult.Success(Unit)
        val saved = if (slot.record.statusEnum().hasEnded()) slot else {
            // Only the server has reported this failure, and it forgets it below.
            val failed = slot.copy(
                record = slot.record.withWorkerStatus(DownloadStatus.Failed.wire),
                failureCode = DownloadFailure.ServerFailed.code,
            )
            val stored = whileOwner(authority) {
                metadataStore.updateSidecarIf(
                    scope.serverId, scope.accountId, scope.profileId, fileId,
                    matches = { it == slot }, update = { failed },
                )
            }
            if (stored != true) return retryNotStarted()
            failed
        }
        if (saved.record.statusEnum() == DownloadStatus.Completed) {
            // It can be readable again since the row was drawn: the storage came
            // back, or this Android version was just given access to it.
            val readable = withContext(Dispatchers.IO) { storage.exists(scope.serverId, scope.accountId, scope.profileId, fileId) }
            if (readable) return ApiResult.Success(Unit)
            // The file is gone from this device. The server's copy of a prepared
            // file may be gone too, so take a new entry, as the title page does.
            val removed = repository.delete(recordId, expectedAuthority = authority)
            if (removed !is ApiResult.Success) return removed
        }
        val seriesId = saved.seriesContentId?.takeIf { saved.mediaType == DownloadMediaType.TvShow.wire }
        val record = when (val r = repository.create(
            downloadRequest(
                contentId = seriesId ?: saved.record.contentId,
                episodeId = saved.record.contentId.takeIf { seriesId != null },
                fileId = fileId,
                downloadQualityOverride = DownloadQuality.fromWire(saved.record.quality),
            ),
            expectedAuthority = authority,
        )) {
            is ApiResult.Success -> r.data.copy(batchId = saved.record.batchId)
            is ApiResult.Error -> { Log.w(TAG, "retry: server error ${r.code} ${r.message}"); return r }
            is ApiResult.NetworkError -> { Log.w(TAG, "retry: network error", r.exception); return r }
        }
        val continues = record.id == saved.record.id && record.revision == saved.record.revision
        // The server may still say `downloading` from the attempt that failed.
        val restarted = if (record.statusEnum() == DownloadStatus.Preparing) record
            else record.withWorkerStatus(DownloadStatus.Ready.wire, bytesSent = if (continues) saved.record.bytesSent else 0)
        return startAgain(
            saved,
            saved.copy(
                record = restarted,
                localUri = saved.localUri.takeIf { continues },
                resumeValidator = saved.resumeValidator.takeIf { continues },
                failureCode = null,
                savedAtMs = null,
                updatedAtMs = System.currentTimeMillis(),
            ),
            authority,
        )
    }

    /** Queues [saved] again as [sidecar], in place of the job it had. */
    private suspend fun startAgain(
        saved: DownloadSidecar,
        sidecar: DownloadSidecar,
        authority: org.siloserver.silo.network.DurableLoginAuthority?,
    ): ApiResult<Unit> = try {
        // The old job can still be waiting to ask again about an entry the server
        // gave up on, or the process ended before a pause stopped it. The new job
        // would be dropped behind it.
        if (hasLiveWork(saved.record.id)) DownloadWorker.stopForRestart(context, saved.record.id)
        finalizeAndEnqueue(sidecar.record, sidecar, sidecar.notificationTitle(), authority, restartOf = saved)
        ApiResult.Success(Unit)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // The old job didn't stop in time, or the profile changed while it did.
        Log.w(TAG, "start again: not started", e)
        retryNotStarted()
    }

    /**
     * Stops the transfer of [fileId] and keeps the bytes it saved, until [resume].
     * The pause is saved before the job is stopped: the worker reads it to keep
     * the partial, and a process that ends in between leaves a paused download.
     * An episode its series' limit holds back stays as it is: it has no job, and
     * [resume] would start it past that limit.
     */
    suspend fun pause(recordId: String, fileId: Int, scope: CancelScope): ApiResult<Unit> {
        val authority = authorities?.snapshotDurableLoginAuthority()
        ownerError(authority, scope)?.let { return it }
        if (recordId in DownloadStorageLimit.waitingForSeries.value) return ApiResult.Success(Unit)
        val listed = repository.record(recordId)?.takeIf { it.statusEnum() in PAUSABLE }
        // A prepared file's size is only known to the running transfer.
        val knownSize = listed?.fileSize?.takeIf { it > 0 }
        // The saved row says so until the transfer starts, also once the server lists the file as ready.
        fun DownloadRecord.savedAsPreparing() = statusEnum() == DownloadStatus.Preparing && listed != null
        val saved = whileOwner(authority) {
            metadataStore.updateSidecarIf(
                scope.serverId, scope.accountId, scope.profileId, fileId,
                matches = { it.record.id == recordId && (it.record.statusEnum() in PAUSABLE || it.record.savedAsPreparing()) },
            ) {
                // The server can have raised the revision with the prepared file.
                val revision = if (it.record.savedAsPreparing()) listed?.revision else it.record.revision
                it.copy(
                    record = it.record.withWorkerStatus(DownloadStatus.Paused.wire, fileSize = knownSize).copy(revision = revision),
                    updatedAtMs = System.currentTimeMillis(),
                )
            }
        }
        if (saved != true) return ApiResult.Success(Unit)
        DownloadStorageLimit.markWaiting(recordId, false)
        try {
            DownloadWorker.stopForRestart(context, recordId)
        } catch (e: TimeoutException) {
            // The job was told to stop and will find the saved pause.
            Log.w(TAG, "pause: the job is slow to stop", e)
        }
        // The transfer may have finished or failed before it stopped, which stands.
        whileOwner(authority) {
            val paused = metadataStore.readSidecar(scope.serverId, scope.accountId, scope.profileId, fileId)
                ?.takeIf { it.record.id == recordId && it.record.statusEnum() == DownloadStatus.Paused }
            if (paused != null) {
                val record = paused.record.copy(bytesSent = paused.localUri?.let(storage::partialSize) ?: 0)
                metadataStore.writeSidecar(scope.serverId, scope.accountId, scope.profileId, paused.copy(record = record))
                repository.upsertLocal(record)
            }
            true
        }
        return ApiResult.Success(Unit)
    }

    /**
     * Queues a paused download again. The same entry, revision and partial go
     * back to the worker, which asks for the missing bytes only. The server isn't
     * asked first, so a resume made offline waits for a connection. An episode
     * its series' limit no longer has room for waits without a job, as a new one does.
     */
    suspend fun resume(recordId: String, fileId: Int, scope: CancelScope): ApiResult<Unit> {
        val authority = authorities?.snapshotDurableLoginAuthority()
        ownerError(authority, scope)?.let { return it }
        val saved = metadataStore.readSidecar(scope.serverId, scope.accountId, scope.profileId, fileId)
            ?.takeIf { it.record.id == recordId && it.record.statusEnum() == DownloadStatus.Paused }
            ?: return ApiResult.Success(Unit)
        val queued = saved.record.withWorkerStatus(DownloadStatus.Queued.wire)
        val sidecar = saved.copy(record = queued, updatedAtMs = System.currentTimeMillis())
        if (metadataStore.fitsSeriesLimit(scope.serverId, scope.accountId, scope.profileId, saved)) return startAgain(saved, sidecar, authority)
        return try {
            // Stopped while the row still says paused, which is what keeps the partial.
            if (hasLiveWork(recordId)) DownloadWorker.stopForRestart(context, recordId)
            val waits = whileOwner(authority) {
                metadataStore.updateSidecarIf(
                    scope.serverId, scope.accountId, scope.profileId, fileId, matches = { it == saved }, update = { sidecar },
                ).also {
                    if (it) {
                        DownloadStorageLimit.waitingForSeries.update { ids -> ids + recordId }
                        repository.upsertLocal(queued)
                    }
                }
            }
            if (waits == null) retryNotStarted() else ApiResult.Success(Unit)
        } catch (e: TimeoutException) {
            Log.w(TAG, "resume: the job is slow to stop", e)
            retryNotStarted()
        }
    }

    /**
     * Why a tap on a download saved in [scope] can't act now. The profile can
     * change between the tap and the request, and the new one must not start,
     * or take over, a download saved for the one that tapped.
     */
    private fun ownerError(authority: org.siloserver.silo.network.DurableLoginAuthority?, scope: CancelScope): ApiResult<Unit>? = when {
        authorities == null -> null
        authority == null ->
            clientError(0, "identity_changed", R.string.downloads_error_needsLogin, "Downloads need a saved login.")
        !downloadBelongsToScope(scope.serverId, scope.accountId, scope.profileId, authority) ->
            clientError(0, "identity_changed", R.string.downloads_error_ownerChanged, "The download owner changed.")
        else -> null
    }

    private fun retryNotStarted(): ApiResult<Unit> =
        clientError(0, "retry_not_started", R.string.detail_error_downloadStart, "The download could not be started again.")

    /** Runs [block] unless someone other than [authority] is using the app by now; null then. A worker's own row writes can't interleave. */
    private suspend fun <T : Any> whileOwner(authority: org.siloserver.silo.network.DurableLoginAuthority?, block: suspend () -> T): T? =
        if (authority == null) block() else transitions?.withCurrentGeneration(authority.scope.identityGeneration) { block() }

    /** Cancel a queued / in-flight download by record id (worker-tag).
     *  Leaves the file and its row alone: see [delete]. */
    suspend fun cancel(downloadId: String) {
        Log.i(TAG, "cancel: downloadId=$downloadId")
        DownloadWorker.cancelAndAwait(context, downloadId)
    }

    /**
     * Stops the transfer and waits for it. Returns false, and lets it end, when it is
     * already saving the finished file. A queued report to the server stays either way.
     */
    suspend fun cancelTransferUnlessFinishing(downloadId: String): Boolean =
        DownloadWorker.cancelTransferUnlessFinishing(context, downloadId)

    data class CancelScope(
        val serverId: String,
        val profileId: String,
        val accountId: String = "",
    )

    /** Capture identity synchronously with the UI record being acted on. */
    fun captureCancelScope(): CancelScope {
        val active = serverRegistry.activeEntry.value
        return CancelScope(
            serverId = active?.id ?: DEFAULT_SERVER_ID,
            profileId = active?.profileId ?: DEFAULT_PROFILE_ID,
            accountId = active?.accountId.orEmpty(),
        )
    }

    /**
     * Stops a download and deletes it from this device, offline too: only the
     * saved copy or partial and the server's record of it go, never the title
     * in the library. Leaving the page doesn't stop it halfway.
     *
     * With [serverFirst], for a download another one replaces, nothing changes
     * here until the server has deleted its entry: without a connection it
     * keeps its partial and its Retry.
     */
    suspend fun delete(
        recordId: String,
        fileId: Int,
        scope: CancelScope,
        serverFirst: Boolean = false,
    ): ApiResult<Unit> = withContext(NonCancellable) {
        val authority = authorities?.snapshotDurableLoginAuthority()
        // The profile can change between the tap and this request, as for a retry.
        if (authority != null && !downloadBelongsToScope(scope.serverId, scope.accountId, scope.profileId, authority)) {
            return@withContext clientError(0, "identity_changed", R.string.downloads_error_ownerChanged, "The download owner changed.")
        }
        if (serverFirst) {
            val answer = repository.delete(recordId, expectedAuthority = authority)
            if (answer !is ApiResult.Success) return@withContext answer
        }
        val removed = try {
            // A finished download can still be saving its subtitles: wait for that job too.
            cancel(recordId)
            deleteLocalCopy(recordId, fileId, scope)
        } catch (e: Exception) {
            Log.w(TAG, "delete: stopped for fileId=$fileId", e)
            false
        }
        when {
            // Once the tombstone is written, a later refresh finishes this.
            !removed -> ApiResult.Error(0, "local_delete_failed", message = "", detail = "The downloaded copy could not be removed.")
            serverFirst -> ApiResult.Success(Unit)
            // Without a connection the tombstone sends this on the next refresh.
            else -> when (val result = repository.delete(recordId, expectedAuthority = authority)) {
                is ApiResult.NetworkError -> ApiResult.Success(Unit)
                else -> result
            }
        }
    }

    /**
     * Removes the file and its row, unless another download of the same file has
     * them by now. The tombstone is written first, so a crash in between can't
     * lose the server's half of the delete, and the record can't come back with
     * the next refresh. False when the file is still there.
     */
    suspend fun deleteLocalCopy(recordId: String, fileId: Int?, scope: CancelScope): Boolean {
        repository.enqueueDurableDelete(scope.serverId, scope.accountId, scope.profileId, recordId, fileId)
        return fileId == null || localCopies.removeLocalCopy(scope.serverId, scope.accountId, scope.profileId, recordId, fileId)
    }

    /** The duplicate-guard skip result. Deliberately not [ApiResult.Success]:
     *  nothing was enqueued, and callers key their "download started" feedback
     *  off success. */
    private fun alreadyActive(): ApiResult<Unit> =
        clientError(409, ALREADY_ACTIVE_ERROR, R.string.downloads_error_alreadyActive, "Already downloading")

    /**
     * The compact "S2E5" tag, or the air date ("Nov 20, 2026") for a
     * date-labeled series. It is stored with the download (title, subtitle,
     * worker input), so it stays English like the rest of the stored text, and
     * records saved before the server sent `episode_labels` keep their numbers.
     */
    private fun episodeTag(season: Int, episode: Int, episodeLabels: String?, airDate: String?): String =
        EpisodeLabel.englishText(season, episode, episodeLabels, airDate, EpisodeCodeStyle.Plain)

    /**
     * An error this class writes: [message] in the app language for the screen
     * that shows it, [english] as the detail that a monitored download stores.
     */
    private fun clientError(code: Int, error: String, @androidx.annotation.StringRes message: Int, english: String) =
        ApiResult.Error(code, error, context.getString(message), detail = english)

    companion object {
        private const val TAG = "DownloadEnqueuer"
        const val DEFAULT_SERVER_ID = "default"
        const val DEFAULT_PROFILE_ID = "default"

        /** Local-only error code: this file already has a live download worker. */
        const val ALREADY_ACTIVE_ERROR = "download_already_active"

        /**
         * Saved as a download's series title when the series' own title is
         * unknown. Stored data, so it stays English; Downloads shows the
         * catalog's word in its place.
         */
        const val UNKNOWN_SERIES_TITLE = "Series"

        /** Saved as an episode's subtitle when its numbers are unknown; shown like [UNKNOWN_SERIES_TITLE]. */
        const val UNKNOWN_EPISODE_SUBTITLE = "Series episode"

        private const val WORK_VISIBILITY_GRACE_MS = 5_000L

        /** What a transfer that runs, or waits to, can be saved as. A file still being prepared has nothing to pause. */
        val PAUSABLE = setOf(DownloadStatus.Ready, DownloadStatus.Queued, DownloadStatus.Downloading)
    }
}

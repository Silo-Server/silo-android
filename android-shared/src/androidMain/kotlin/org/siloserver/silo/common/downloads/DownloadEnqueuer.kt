package org.siloserver.silo.common.downloads

import android.content.Context
import android.util.Log
import org.siloserver.silo.common.R
import androidx.work.WorkManager
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.player.PlaybackCapabilityDetector
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.common.settings.dolbyVisionPolicySnapshot
import org.siloserver.silo.model.download.DownloadQuality
import org.siloserver.silo.model.download.effectiveDefault
import org.siloserver.silo.model.download.DownloadMediaType
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadRequest
import org.siloserver.silo.model.download.DownloadSidecar
import org.siloserver.silo.model.download.DownloadStatus
import org.siloserver.silo.model.download.SkippedDownload
import org.siloserver.silo.model.download.statusEnum
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.apiv2.DownloadCreationV2Api
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.DownloadsRepository
import org.siloserver.silo.repository.ProfileRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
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
    /** One batch at a time: the next one must see what this one has started. */
    private val batches = Mutex()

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
            is ApiResult.Success -> r.data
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

    /**
     * Series download, or one season's when [seasonNumber] is set (0 is
     * Specials). [quality] and [templateFileId], the version every episode
     * should come closest to, are sent only to a server that takes them.
     * Episodes this device has or is fetching stay as they are; every other
     * one follows this request. [onRegistered] runs once the server has
     * accepted all of it, before the episodes are prepared here. When a later
     * page fails, the episodes registered by then still start, in the quality
     * asked for, and the failure is returned. One request with `series=true` returns N
     * records sharing a `batch_id`. We then look up the series detail + every
     * episode's metadata to enrich each record's sidecar (so the Downloads
     * tab can show "Severance · S01E03 · Defiant Jazz" rather than just a
     * file id), and enqueue one worker per record.
     *
     * Best-effort metadata: if catalog calls fail mid-way through, the
     * remaining sidecars get bare-bones titles instead of failing the
     * whole batch.
     */
    suspend fun startBatch(
        seriesContentId: String,
        seasonNumber: Int?,
        quality: DownloadQuality,
        templateFileId: Int?,
        onRegistered: () -> Unit = {},
    ): ApiResult<Unit> = batches.withLock { registerBatch(seriesContentId, seasonNumber, quality, templateFileId, onRegistered) }

    private suspend fun registerBatch(
        seriesContentId: String,
        seasonNumber: Int?,
        quality: DownloadQuality,
        templateFileId: Int?,
        onRegistered: () -> Unit,
    ): ApiResult<Unit> {
        val authority = authorities?.snapshotDurableLoginAuthority()
        if (authorities != null && authority == null) return clientError(0, "identity_changed", R.string.downloads_error_needsLogin, "Downloads need a saved login.")
        Log.i(TAG, "startBatch: contentId=$seriesContentId season=${seasonNumber ?: "all"}")
        val capability = repository.capability.value
        val batchQuality = quality.takeIf { capability?.bulkQuality == true } ?: DownloadQuality.Original
        val created = when (val r = repository.createBatch(
            downloadRequest(
                contentId = seriesContentId,
                series = true,
                seasonNumber = seasonNumber,
                fileId = templateFileId.takeIf { capability?.batchVersion == true },
                downloadQualityOverride = batchQuality,
            ),
            expectedAuthority = authority,
            replaceable = { entries ->
                // By its work, not its row: a row waiting for Wi-Fi still says "ready".
                val unclaimed = entries.filterNot { hasLiveWork(it.id) || completedLocalExists(it, authority) }
                if (unclaimed.size <= DownloadCreationV2Api.MAX_EXPECTED_ENTRIES) unclaimed else inPageOrder(unclaimed, seriesContentId, seasonNumber)
            },
        )) {
            is ApiResult.Success -> r.data
            is ApiResult.Error -> { Log.w(TAG, "startBatch: server error ${r.code} ${r.message}"); return batchFailure(r) }
            is ApiResult.NetworkError -> { Log.w(TAG, "startBatch: network error", r.exception); return ApiResult.NetworkError(r.exception) }
        }
        val records = created.downloads
        if (records.isEmpty()) return clientError(0, "no_downloads_created", R.string.detail_error_downloadStart, "The server did not create any downloads.")
        if (created.failure == null) onRegistered()

        val seriesDetail = (catalogRepository.getItemDetail(seriesContentId) as? ApiResult.Success)?.data
        val episodeByFileId = buildEpisodeIndexByFileId(seriesContentId, seasonNumber)
        val seriesTitle = seriesDetail?.title ?: UNKNOWN_SERIES_TITLE
        val posterUrl = seriesDetail?.posterUrl

        val skipped = created.skipped.toMutableList()
        for (record in records) {
            // Same duplicate guard as start/startEpisode: a second worker for
            // an already-active fileId would wipe the first one's partial.
            if (activeDownloadExists(record.mediaFileId) || completedLocalExists(record, authority)) {
                Log.i(TAG, "startBatch: fileId=${record.mediaFileId} already queued/downloading — skipping duplicate")
                continue
            }
            if (record.isAbandoned()) {
                skipped += SkippedDownload(record.episodeId.orEmpty(), record.status)
                continue
            }
            val ep = episodeByFileId[record.mediaFileId]
            val episodeDetail = ep?.let { (catalogRepository.getItemDetail(it.contentId) as? ApiResult.Success)?.data }
            val version = episodeDetail?.versionFor(record.mediaFileId)
            val sidecar = DownloadSidecar(
                record = record,
                title = seriesTitle,
                subtitle = ep?.let {
                    episodeTag(it.seasonNumber, it.episodeNumber, seriesDetail?.episodeLabels, it.airDate) +
                        (it.title?.takeIf { t -> t.isNotBlank() }?.let { t -> " · $t" } ?: "")
                } ?: UNKNOWN_EPISODE_SUBTITLE,
                posterUrl = posterUrl,
                posterThumbhash = seriesDetail?.posterThumbhash,
                posterIsEpisodeStill = false,
                episodeUserData = episodeDetail?.userData,
                seriesTitle = seriesTitle,
                seriesContentId = seriesContentId,
                seasonNumber = ep?.seasonNumber,
                episodeNumber = ep?.episodeNumber,
                fileName = version?.fileName,
                container = version?.container ?: ep?.files?.firstOrNull { it.fileId == record.mediaFileId }?.container,
                mediaType = DownloadMediaType.TvShow.wire,
                updatedAtMs = System.currentTimeMillis(),
            )
            val displayTitle = "$seriesTitle ${ep?.let { episodeTag(it.seasonNumber, it.episodeNumber, seriesDetail?.episodeLabels, it.airDate) } ?: ""}".trim()
            finalizeAndEnqueue(record, sidecar, displayTitle, authority)
        }
        return created.failure?.let(::batchFailure) ?: batchOutcome(skipped)
    }

    /**
     * Not every entry fits in one request, so those of the episodes asked for
     * come first, in the server's order. Failed ones lead the rest: they are
     * the ones that can't start as they are.
     */
    private suspend fun inPageOrder(entries: List<DownloadRecord>, seriesContentId: String, seasonNumber: Int?): List<DownloadRecord> {
        val position = buildEpisodeIndexByFileId(seriesContentId, seasonNumber).values
            .sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))
            .withIndex().associate { (index, episode) -> episode.contentId to index }
        return entries.sortedWith(compareBy({ position[it.episodeId] ?: Int.MAX_VALUE }, { !it.isAbandoned() }))
    }

    /** The server gave up on it, and refuses its file until the entry is replaced. */
    private fun DownloadRecord.isAbandoned(): Boolean =
        statusEnum() == DownloadStatus.Failed || statusEnum() == DownloadStatus.Cancelled

    /** Refusals the server explains to developers, not viewers. */
    private fun batchFailure(failure: ApiResult<Nothing>): ApiResult<Unit> = when {
        failure !is ApiResult.Error -> failure
        // An entry changed after it was listed; the next try lists the entries again.
        failure.error == "conflict" -> clientError(failure.code, failure.error, R.string.detail_error_downloadStart, failure.detail)
        // More episodes to convert than the account may have active. Other limits share the error, so its text tells them apart.
        failure.error == "rate_limited" && failure.detail == CONCURRENT_LIMIT_DETAIL ->
            failure.copy(
                text = UiText.Res(
                    R.string.downloads_failure_tooManyConversions,
                    // As its row in the sheet reads, in the same language.
                    listOf(UiText.Res(R.string.settingsManifest_downloads_default_quality_option_original)),
                ),
            )
        else -> failure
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

    /** Builds a fileId → EpisodeListItem map across [seasonNumber], or every season of
     *  [seriesContentId] when null. Used by [startBatch] to enrich each batched sidecar
     *  with episode metadata, and to order more entries than fit in one request. */
    private suspend fun buildEpisodeIndexByFileId(
        seriesContentId: String,
        seasonNumber: Int?,
    ): Map<Int, org.siloserver.silo.model.catalog.EpisodeListItem> {
        val seasonNumbers = seasonNumber?.let(::listOf) ?: when (val r = catalogRepository.getSeasons(seriesContentId)) {
            is ApiResult.Success -> r.data.seasons.map { it.seasonNumber }
            else -> return emptyMap()
        }
        val map = HashMap<Int, org.siloserver.silo.model.catalog.EpisodeListItem>()
        for (number in seasonNumbers) {
            val eps = when (val r = catalogRepository.getEpisodes(seriesContentId, number)) {
                is ApiResult.Success -> r.data.episodes
                else -> continue
            }
            for (ep in eps) {
                for (f in ep.files) {
                    map[f.fileId] = ep
                }
            }
        }
        return map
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
     */
    private suspend fun activeDownloadExists(fileId: Int): Boolean {
        val serverId = serverRegistry.activeServerId.value ?: DEFAULT_SERVER_ID
        val accountId = serverRegistry.activeAccountId.value.orEmpty()
        val profileId = profileRepository.getActiveProfileId() ?: DEFAULT_PROFILE_ID
        val existing = runCatching { metadataStore.readSidecar(serverId, accountId, profileId, fileId) }.getOrNull()
            ?: return false
        val claimsActive = when (existing.record.statusEnum()) {
            DownloadStatus.Queued, DownloadStatus.Downloading -> true
            else -> false
        }
        if (!claimsActive) return false
        // WorkManager commits an enqueue on its own executor, so a just-written
        // row can briefly have no visible work. Trust the row inside that window
        // rather than racing a double-tap into a second worker.
        if (System.currentTimeMillis() - existing.updatedAtMs < WORK_VISIBILITY_GRACE_MS) return true
        if (hasLiveWork(existing.record.id)) return true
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
            context = context,
            downloadId = record.id,
            fileId = record.mediaFileId,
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
            revision = record.revision,
        )
        // The Room metadata row is what makes the download visible in the
        // Downloads tab (it's the source of truth there). A write failure would
        // create an invisible download — log loudly. (Recovery: the worker
        // re-asserts the row on status transitions; full create-if-missing is a
        // tracked follow-up.)
        suspend fun persistAndEnqueue() {
            if (restartOf == null) {
                // The server keeps one entry per title. When it held another version, that
                // version's row goes with the write below, so nothing would point at its partial.
                metadataStore.fileIdOf(serverId, accountId, profileId, record.id)?.takeIf { it != record.mediaFileId }?.let { replaced ->
                    withContext(Dispatchers.IO) { storage.delete(serverId, accountId, profileId, replaced) }
                }
                repository.upsertLocal(record)
                metadataStore.writeSidecar(serverId, accountId, profileId, sidecar)
                enqueue()
                return
            }
            check(metadataStore.readSidecar(serverId, accountId, profileId, record.mediaFileId)?.record?.id == restartOf.record.id) {
                "The saved download changed"
            }
            // Bytes the new entry can't continue would still count against the storage limit.
            if (sidecar.localUri == null) withContext(Dispatchers.IO) { storage.delete(serverId, accountId, profileId, record.mediaFileId) }
            val notQueued = record.withWorkerStatus(restartOf.record.status)
            metadataStore.writeSidecar(serverId, accountId, profileId, sidecar.copy(record = notQueued, failureCode = restartOf.failureCode))
            repository.upsertLocal(notQueued, replacing = restartOf.record.id)
            enqueue().awaitCommit()
            // The job writes the row under this same lock, so only after this.
            metadataStore.writeSidecar(serverId, accountId, profileId, sidecar)
            repository.upsertLocal(record)
        }
        checkNotNull(whileOwner(authority) { persistAndEnqueue() }) { "The download owner changed" }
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
        val version = detail?.versionFor(record.mediaFileId)
        return DownloadSidecar(
            record = record,
            title = detail?.title ?: fallbackTitle,
            posterUrl = detail?.posterUrl,
            posterThumbhash = detail?.posterThumbhash,
            posterIsEpisodeStill = detail?.posterIsEpisodeStill,
            episodeUserData = detail?.userData.takeIf { detail?.type == "episode" },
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
            mediaType = DownloadMediaType.fromCatalogType(detail?.type).wire,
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
        if (authorities != null && authority == null) return clientError(0, "identity_changed", R.string.downloads_error_needsLogin, "Downloads need a saved login.")
        // The profile can change between the tap and this request. The new one must
        // not start, or take over, a download saved for the one that tapped.
        if (authority != null && !downloadBelongsToScope(scope.serverId, scope.accountId, scope.profileId, authority)) {
            return clientError(0, "identity_changed", R.string.downloads_error_ownerChanged, "The download owner changed.")
        }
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
            is ApiResult.Success -> r.data
            is ApiResult.Error -> { Log.w(TAG, "retry: server error ${r.code} ${r.message}"); return r }
            is ApiResult.NetworkError -> { Log.w(TAG, "retry: network error", r.exception); return r }
        }
        val continues = record.id == saved.record.id && record.revision == saved.record.revision
        // The server may still say `downloading` from the attempt that failed.
        val restarted = if (record.statusEnum() == DownloadStatus.Preparing) record
            else record.withWorkerStatus(DownloadStatus.Ready.wire, bytesSent = if (continues) saved.record.bytesSent else 0)
        return try {
            // The old job can still be waiting to ask again about an entry the server
            // gave up on, and the new one would be dropped behind it.
            if (hasLiveWork(recordId)) DownloadWorker.stopForRestart(context, recordId)
            finalizeAndEnqueue(
                restarted,
                saved.copy(
                    record = restarted,
                    localUri = saved.localUri.takeIf { continues },
                    resumeValidator = saved.resumeValidator.takeIf { continues },
                    failureCode = null,
                    updatedAtMs = System.currentTimeMillis(),
                ),
                saved.notificationTitle(),
                authority,
                restartOf = saved,
            )
            ApiResult.Success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The old job didn't stop in time, or the profile changed while it did.
            Log.w(TAG, "retry: not started", e)
            retryNotStarted()
        }
    }

    private fun retryNotStarted(): ApiResult<Unit> =
        clientError(0, "retry_not_started", R.string.detail_error_downloadStart, "The download could not be started again.")

    /** Runs [block] unless someone other than [authority] is using the app by now; null then. */
    private suspend fun <T : Any> whileOwner(authority: org.siloserver.silo.network.DurableLoginAuthority?, block: suspend () -> T): T? =
        if (authority == null) block() else transitions?.withCurrentGeneration(authority.scope.identityGeneration) { block() }

    /** Cancel a queued / in-flight download by record id (worker-tag).
     *  Callers that own the local metadata (Downloads tab) clean the sidecar up
     *  themselves; everyone else should use the [fileId] overload. */
    suspend fun cancel(downloadId: String) {
        Log.i(TAG, "cancel: downloadId=$downloadId")
        DownloadWorker.cancelAndAwait(context, downloadId)
    }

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
     * Cancel and forget in the explicitly captured identity scope. Leaving the
     * row behind made a cancelled download un-restartable; resolving scope
     * after a coroutine dispatch could instead delete the next profile's row.
     */
    suspend fun cancel(
        downloadId: String,
        fileId: Int,
        scope: CancelScope,
    ) {
        cancel(downloadId)
        // A worker stopped by the system keeps its partial for the retry; a
        // cancel while that retry waits runs no worker cleanup, and the row
        // removed below is the only pointer to those bytes.
        runCatching { storage.delete(scope.serverId, scope.accountId, scope.profileId, fileId) }
            .onFailure { Log.w(TAG, "cancel: partial delete failed for fileId=$fileId", it) }
        runCatching { metadataStore.deleteSidecar(scope.serverId, scope.accountId, scope.profileId, fileId) }
            .onFailure { Log.w(TAG, "cancel: deleteSidecar failed for fileId=$fileId", it) }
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

        private const val CONCURRENT_LIMIT_DETAIL = "concurrent download limit reached"
    }
}

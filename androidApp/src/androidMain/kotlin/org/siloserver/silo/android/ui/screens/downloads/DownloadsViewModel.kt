package org.siloserver.silo.android.ui.screens.downloads

import android.content.res.Resources
import android.os.SystemClock
import android.util.Log
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.downloads.DownloadEnqueuer
import org.siloserver.silo.common.downloads.DownloadFailure
import org.siloserver.silo.common.downloads.DownloadReclaimCandidate
import org.siloserver.silo.common.downloads.DownloadReclaimPlan
import org.siloserver.silo.common.downloads.DownloadMetadataStore
import org.siloserver.silo.common.downloads.DownloadReclaimPlanner
import org.siloserver.silo.common.downloads.DownloadSlotLocks
import org.siloserver.silo.common.downloads.DownloadStorage
import org.siloserver.silo.common.downloads.DownloadSubscriptionEvaluatorFactory
import org.siloserver.silo.common.downloads.DownloadTransferRates
import org.siloserver.silo.common.downloads.tileArtwork
import org.siloserver.silo.common.player.ActivePlaybackFile
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.model.download.DownloadMediaType
import org.siloserver.silo.model.catalog.EpisodeRange
import org.siloserver.silo.model.catalog.LeafItemUserData
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadSidecar
import org.siloserver.silo.model.download.DownloadStatus
import org.siloserver.silo.model.download.DownloadSubscription
import org.siloserver.silo.model.download.statusEnum
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.apiv2.WatchProgressV2Api
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.errorMessage
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.DownloadSubscriptionRepository
import org.siloserver.silo.repository.DownloadsRepository
import org.siloserver.silo.repository.ProfileRepository
import org.siloserver.silo.repository.port.UserItemStatePort
import org.siloserver.silo.repository.port.LocalContentState
import org.siloserver.silo.repository.port.LocalPlaybackProgress
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.network.isTimeout

/**
 * Leaf row in the Downloads tab. Movies / ebooks / audiobooks / single
 * episodes all render as a single [DownloadItem]. Progress is
 * `bytesSent / fileSize` clamped to [0, 1]; `isComplete` derives from
 * server status plus local file presence (so stale completed records whose
 * public file was removed by another app do not render as ready).
 */
data class DownloadItem(
    val id: String,
    val contentId: String,
    val title: String,
    val subtitle: String? = null,
    val posterUrl: String? = null,
    val posterThumbhash: String? = null,
    val posterIsEpisodeStill: Boolean? = null,
    /** What the profile has watched of it. Any title, not only episodes. */
    val episodeUserData: LeafItemUserData? = null,
    val fileSizeBytes: Long = 0,
    /** Bytes of the whole file, or 0 while nobody knows. */
    val expectedBytes: Long = 0,
    val progress: Float = 0f,
    val isComplete: Boolean = false,
    val status: DownloadStatus = DownloadStatus.Unknown,
    /** True when the record finished in a non-success terminal state
     *  (failed / cancelled / unknown). The UI shows a red badge. */
    val isFailed: Boolean = false,
    val isMissingLocal: Boolean = false,
    /** Why a [DownloadStatus.Failed] download failed; null for every other status. */
    val failure: DownloadFailure? = null,
    val mediaType: DownloadMediaType = DownloadMediaType.Unknown,
    val fileId: Int? = null,
    val localUri: String? = null,
    val displayName: String? = null,
    val container: String? = null,
    /** Requested public quality wire string (e.g. "original", "5mbps"). */
    val quality: String? = null,
    /** What the server actually delivered after any compatibility fallback;
     *  preferred over [quality] for display. Null on older/plain rows. */
    val effectiveQuality: String? = null,
) {
    val isWatched: Boolean get() = episodeUserData?.played == true

    /** On its way to this device: transferring, or waiting for its turn or for the server. */
    val isRunning: Boolean
        get() = when (status) {
            DownloadStatus.Queued, DownloadStatus.Preparing, DownloadStatus.Ready, DownloadStatus.Downloading -> true
            else -> false
        }
}

data class DownloadSubscriptionUiItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val enabled: Boolean,
    val lastEvaluatedAt: Long?,
    val lastError: String?,
)

internal data class DownloadItemFileState(
    val isComplete: Boolean,
    val isMissingLocal: Boolean,
    val isFailed: Boolean,
)

/**
 * Server readiness describes transfer admission; this device's terminal outcome
 * describes the saved file. The server only learns `downloading`/`completed`, so
 * a worker that failed for good leaves it at `downloading` and only the local
 * row knows nothing is running.
 */
internal fun downloadItemDisplayStatus(local: DownloadStatus, server: DownloadStatus?): DownloadStatus =
    if (local == DownloadStatus.Completed || local == DownloadStatus.Failed) local else server ?: local

internal fun downloadItemFileState(
    status: DownloadStatus,
    hasLocalMedia: Boolean,
): DownloadItemFileState {
    val isMissingLocal = status == DownloadStatus.Completed && !hasLocalMedia
    return DownloadItemFileState(
        isComplete = status == DownloadStatus.Completed && hasLocalMedia,
        isMissingLocal = isMissingLocal,
        // Only genuinely-terminal failures are red. Preparing/Ready are the
        // early transcode lifecycle states and Unknown is a not-yet-mapped
        // status from a newer server — all three are in-progress, not failed,
        // so a just-requested bitrate download no longer flashes a red badge
        // (issue #20 GAP 1).
        isFailed = isMissingLocal ||
            status in setOf(
                DownloadStatus.Failed,
                DownloadStatus.Cancelled,
            ),
    )
}

internal fun downloadItemDisplayProgress(
    status: DownloadStatus,
    rawProgress: Float,
    hasLocalMedia: Boolean,
): Float {
    if (status == DownloadStatus.Completed) return if (hasLocalMedia) 1f else 0f
    return rawProgress.coerceIn(0f, 1f)
}

/** [startedAgain] is null unless the item was finished here and the server doesn't know yet. */
internal fun resolveDownloadEpisodeUserData(
    saved: LeafItemUserData?, remote: LeafItemUserData?, localState: LocalContentState?,
    progress: LocalPlaybackProgress?, localOverridesRemote: Boolean, startedAgain: Boolean? = null,
): LeafItemUserData {
    if (remote != null && !localOverridesRemote) return remote
    val current = overlayDownloadEpisodeUserData(remote ?: saved, localState, progress)
    return if (startedAgain == null) current else current.copy(played = true, isInProgress = startedAgain)
}

internal fun overlayDownloadEpisodeUserData(
    saved: LeafItemUserData?,
    localState: LocalContentState?,
    progress: LocalPlaybackProgress?,
): LeafItemUserData {
    val original = saved ?: LeafItemUserData()
    // Watched mutations clear local resume state. Do not resurrect progress
    // captured when the download started after the user marks it unwatched.
    val resetProgress = localState?.watched != null && progress == null
    return original.copy(
        played = localState?.watched ?: original.played,
        positionSeconds = progress?.positionSeconds ?: if (resetProgress) 0.0 else original.positionSeconds,
        isInProgress = progress?.let { it.positionSeconds > 0 } ?: if (resetProgress) false else original.isInProgress,
    )
}

/**
 * Recursive hierarchy of downloaded content for the Downloads tab.
 *
 * - [Single] — a movie, ebook, audiobook, or standalone episode.
 * - [Season] — a season of a TV series; children are [Single] episodes.
 * - [Series] — a TV series; children are [Season]s (just one in the
 *   single-season case).
 *
 * Every node aggregates `totalBytesUsed`, `recordIds`, and
 * `progress` from its children so the renderer can show storage +
 * delete-all at every level.
 */
sealed class DownloadEntry {
    abstract val id: String
    abstract val title: String
    abstract val subtitle: String?
    abstract val posterUrl: String?
    abstract val posterThumbhash: String?
    abstract val totalBytesUsed: Long
    abstract val progress: Float
    abstract val isComplete: Boolean
    /** Flat list of every server record id under this node — used by
     *  the delete-at-this-level handler. */
    abstract val recordIds: List<String>

    data class Single(val item: DownloadItem) : DownloadEntry() {
        override val id = item.id
        override val title = item.title
        override val subtitle = item.subtitle
        override val posterUrl = item.posterUrl
        override val posterThumbhash = item.posterThumbhash
        override val totalBytesUsed = item.fileSizeBytes
        override val progress = item.progress
        override val isComplete = item.isComplete
        override val recordIds = listOf(item.id)
    }

    data class Season(
        /** Stable grouping key (series contentId, else title) — keeps the
         *  LazyColumn key + expansion state stable across renames/title collisions. */
        val seriesKey: String,
        val seriesTitle: String,
        val seasonNumber: Int,
        val episodes: List<Single>,
        override val posterUrl: String?,
        override val posterThumbhash: String?,
        /** The download whose artwork [posterUrl] is; it may be in another season. */
        val posterSource: DownloadItem? = null,
    ) : DownloadEntry() {
        override val id = "season:$seriesKey:$seasonNumber"
        /** The series; rows show "Season N" ([downloadEntryTitle]). */
        override val title = seriesTitle
        val completedCount = episodes.count { it.isComplete }
        /** Rows show "N of M episodes" ([downloadEntrySubtitle]). */
        override val subtitle: String? = null
        override val totalBytesUsed = episodes.sumOf { it.totalBytesUsed }
        override val progress = if (episodes.isEmpty()) 0f
            else episodes.map { it.progress }.average().toFloat()
        override val isComplete = episodes.isNotEmpty() && episodes.all { it.isComplete }
        override val recordIds = episodes.flatMap { it.recordIds }
    }

    data class Series(
        /** Stable grouping key (series contentId, else title). */
        val seriesKey: String,
        val seriesTitle: String,
        val seasons: List<Season>,
        override val posterUrl: String?,
        override val posterThumbhash: String?,
        /** The download whose artwork [posterUrl] is. */
        val posterSource: DownloadItem? = null,
    ) : DownloadEntry() {
        override val id = "series:$seriesKey"
        override val title = seriesTitle
        val totalEpisodes = seasons.sumOf { it.episodes.size }
        val completedEpisodes = seasons.sumOf { it.completedCount }
        /** Rows show "N of M episodes" ([downloadEntrySubtitle]). */
        override val subtitle: String? = null
        override val totalBytesUsed = seasons.sumOf { it.totalBytesUsed }
        override val progress = if (totalEpisodes == 0) 0f
            else seasons.sumOf { it.episodes.sumOf { ep -> ep.progress.toDouble() } }
                .div(totalEpisodes).toFloat()
        override val isComplete = seasons.isNotEmpty() && seasons.all { it.isComplete }
        override val recordIds = seasons.flatMap { it.recordIds }
    }

    /** Books grouped under an author (audiobooks/ebooks). One level: author →
     *  book. Only used when an author has 2+ downloaded books — a lone book
     *  renders as a flat [Single] (no needless drill-down). */
    data class Author(
        val authorName: String,
        val books: List<Single>,
        override val posterUrl: String?,
        override val posterThumbhash: String?,
    ) : DownloadEntry() {
        override val id = "author:$authorName"
        override val title = authorName
        val completedCount = books.count { it.isComplete }
        /** Rows show "N of M books" ([downloadEntrySubtitle]). */
        override val subtitle: String? = null
        override val totalBytesUsed = books.sumOf { it.totalBytesUsed }
        override val progress = if (books.isEmpty()) 0f
            else books.map { it.progress }.average().toFloat()
        override val isComplete = books.isNotEmpty() && books.all { it.isComplete }
        override val recordIds = books.flatMap { it.recordIds }
    }
}

/**
 * A media-type section: one of Movies, TV Shows, Audiobooks, eBooks,
 * or Other. Each section's [entries] is type-shaped — TV has [Series]
 * roots, everything else is flat [Single]s.
 */
data class DownloadTypeSection(
    /** Null for the downloads still on their way, of every media type. */
    val mediaType: DownloadMediaType?,
    val entries: List<DownloadEntry>,
    val totalBytesUsed: Long,
    val recordIds: List<String>,
) {
    val itemCount: Int get() = entries.sumOf { it.recordIds.size }
}

/**
 * A Downloads message: a catalog message resolved when it is shown, or text
 * the server or a failure supplied, shown as it arrived.
 */
sealed interface DownloadsText {
    data class Res(@StringRes val id: Int, val args: List<Any>) : DownloadsText {
        constructor(@StringRes id: Int, vararg args: Any) : this(id, args.toList())
    }

    data class Verbatim(val text: String) : DownloadsText

    /** Text the shared module names, such as an app-built error's [ApiResult.Error.text]. */
    data class Shared(val text: UiText) : DownloadsText

    fun resolve(resources: Resources): String = when (this) {
        is Res -> resources.getString(id, *args.toTypedArray())
        is Verbatim -> text
        is Shared -> text.text(resources)
    }
}

/** As [errorMessage]: the server's message, the network copy, else [fallback] with [args]. */
private fun ApiResult<*>.downloadsError(@StringRes fallback: Int, vararg args: Any): DownloadsText = when (this) {
    is ApiResult.Error -> text?.let(DownloadsText::Shared)
        ?: if (message.isBlank()) DownloadsText.Res(fallback, args.toList()) else DownloadsText.Verbatim(message)
    is ApiResult.NetworkError -> DownloadsText.Res(if (isTimeout) CommonR.string.catalog_error_timeout else CommonR.string.catalog_error_network)
    is ApiResult.Success -> DownloadsText.Res(fallback, args.toList())
}

/** [NoAnswer]: the server couldn't be reached for some or all of the list. */
enum class ReviewCheck { Checking, Done, NoAnswer }

private enum class FileCheck { OneEpisode, SeveralEpisodes, Unknown, NoConnection }

data class DownloadsUiState(
    val sections: List<DownloadTypeSection> = emptyList(),
    /** Downloads that ended without a playable file. They are not in [sections]. */
    val needsAttention: List<DownloadItem> = emptyList(),
    /** Downloads whose Retry is asking the server. */
    val retryingIds: Set<String> = emptySet(),
    val subscriptions: List<DownloadSubscriptionUiItem> = emptyList(),
    /** Watched downloads that Free Up Space offers to delete, in the order of [sections]. */
    val reclaimable: List<DownloadItem> = emptyList(),
    /** How far the open review is with asking the server about [reclaimable]; null until it was asked. */
    val reviewCheck: ReviewCheck? = null,
    /** The ones the server confirmed: watched, and an episode's file plays no other episode. */
    val reviewConfirmedIds: Set<String> = emptySet(),
    val totalBytesUsed: Long = 0,
    val keepWatchedDownloads: Boolean = false,
    val isLoading: Boolean = false,
    val isRunningMonitoredDownloads: Boolean = false,
    val isReclaiming: Boolean = false,
    val isRemovingAllDownloads: Boolean = false,
    val error: DownloadsText? = null,
) {
    /** "Is there anything?" — drives the Downloads-tab visibility in
     *  the bottom nav + the empty-state branch. */
    val isEmpty: Boolean get() = sections.isEmpty() && needsAttention.isEmpty()
}

/** One build of the tab: the media sections and the downloads that need the viewer. */
private data class DownloadsContent(
    val sections: List<DownloadTypeSection> = emptyList(),
    val needsAttention: List<DownloadItem> = emptyList(),
    val reclaimable: List<DownloadItem> = emptyList(),
) {
    val totalBytesUsed: Long
        get() = sections.sumOf { it.totalBytesUsed } + needsAttention.sumOf { it.fileSizeBytes }
}

private fun DownloadsUiState.with(content: DownloadsContent, totalBytesUsed: Long = content.totalBytesUsed): DownloadsUiState =
    copy(
        sections = content.sections,
        needsAttention = content.needsAttention,
        reclaimable = content.reclaimable,
        totalBytesUsed = totalBytesUsed,
    )

/**
 * Disk-as-truth Downloads orchestrator with hierarchical grouping.
 *
 * Boot sequence:
 *   1. Seed cache from on-disk sidecars so offline launches populate
 *      instantly.
 *   2. Best-effort server refresh — merges, never overwrites.
 *   3. Render UI tree.
 *
 * Render tree:
 *   sections [Movies / TV / Audiobooks / eBooks / Other]
 *     → entries (Single for leaves, Series → Season → Single for TV)
 *
 * Sidecar metadata is re-read on every records emission so an active
 * download's poster + title surface the moment its sidecar lands
 * (previously the row showed bare contentId until the next launch).
 */
class DownloadsViewModel(
    private val repository: DownloadsRepository,
    private val storage: DownloadStorage,
    private val metadataStore: DownloadMetadataStore,
    private val serverRegistry: ServerRegistry,
    private val profileRepository: ProfileRepository,
    private val downloadEnqueuer: DownloadEnqueuer,
    private val legacyImporter: org.siloserver.silo.common.downloads.LegacyDownloadImporter,
    private val subscriptionRepository: DownloadSubscriptionRepository,
    private val subscriptionEvaluatorFactory: DownloadSubscriptionEvaluatorFactory,
    private val userItemStatePort: UserItemStatePort,
    private val playerSettingsStore: PlayerSettingsStore,
    private val watchProgress: WatchProgressV2Api,
    private val catalogRepository: CatalogRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(DownloadsUiState(isLoading = true))
    val uiState: StateFlow<DownloadsUiState> = _uiState.asStateFlow()

    /** What the page last read, all of it for one owner; see [reloadSidecarMetadata]. */
    @Volatile private var saved = SavedDownloads(owner = null)

    /** Sidecar map keyed by record id. */
    private val metadataByRecordId: Map<String, DownloadSidecar> get() = saved.byRecordId

    /** Whose downloads the page shows; null while it shows none. Main thread only. */
    private var shownOwner: DownloadScope? = null

    /** The slot owner of a download. Two accounts on one server can share a profile id. */
    private data class DownloadScope(val serverId: String, val accountId: String, val profileId: String)

    /** The active owner, with the [DownloadsRepository.ownerGeneration] that holds for as long as it stays active. */
    private data class ActiveOwner(val scope: DownloadScope, val generation: Long)

    /** Replaced as a whole, so the rows of two owners never mix. */
    private data class SavedDownloads(
        val owner: DownloadScope?,
        val byRecordId: Map<String, DownloadSidecar> = emptyMap(),
        /** What the profile has watched of each download, by record id. */
        val userData: Map<String, LeafItemUserData> = emptyMap(),
        val subscriptions: List<DownloadSubscriptionUiItem> = emptyList(),
    )

    // All publication tokens are owned by the main-thread ViewModel scope.
    private var sectionsGeneration = 0L
    // One section build at a time, so a build never starts from a sidecar map
    // that an in-flight reload is about to replace and then wins publication.
    private val sectionsLock = Mutex()
    private val watchRefreshLock = Mutex()
    private val transferRates = DownloadTransferRates()

    private var reviewJob: Job? = null
    /** Downloads whose file plays more than the episode they are listed as, as far as the server was asked. */
    @Volatile private var severalEpisodeIds: Set<String> = emptySet()

    init {
        playerSettingsStore.keepWatchedDownloadsFlow.onEach { keepWatched ->
            _uiState.update { it.copy(keepWatchedDownloads = keepWatched) }
        }.launchIn(viewModelScope)
        // A book opened or stopped from the mini player changes what may be offered.
        ActivePlaybackFile.audiobookId.drop(1).onEach { publishLocalUserState() }.launchIn(viewModelScope)

        viewModelScope.launch {
            // Bootstrap: finish the one-time legacy sidecar→Room import before the
            // first metadata read, so pre-cutover downloads aren't briefly missing
            // on a cold start. Memoized — a no-op once the app-start pass has run.
            legacyImporter.awaitImport(System.currentTimeMillis())
            // The capture saves artwork after the completed status the records
            // collector reloads on, so a later artwork write needs its own
            // reload. Subscribed before the initial read below, so the dropped
            // first emission describes the state that read also sees.
            launch {
                metadataStore.savedArtworkChanges().drop(1).collect {
                    publishSections(forceReload = true)
                }
            }
            // A permanent worker failure is written only to Room: the server
            // row stays `downloading` and a refresh overwrites the in-memory push.
            // A non-empty first emission is kept: a worker restarted with the
            // process can fail between it and the initial read below.
            launch {
                metadataStore.failedRecordIdChanges().dropWhile { it.isEmpty() }.collect {
                    publishSections(forceReload = true)
                }
            }
            // The profile picker opens over this page, so another profile can become
            // active while it is up, during the first read or long after it.
            launch { repository.ownerGeneration.drop(1).collect { load() } }
            load()

            repository.records.collect { publishSections() }
        }
    }

    /** Shows the active owner's saved downloads, adds them to the list the whole app shares, and asks the server for changes. */
    private suspend fun load() {
        // Finish any offline delete interrupted by a crash between the durable
        // tombstone and the on-device cleanup (idempotent byte/metadata delete).
        // Before the refresh below, which drops the tombstone once the server's
        // record is gone, and with it the only pointer to the files.
        val finishedFor = finishPendingDeletions()
        publishSections(forceReload = true)
        val page = saved
        // Another owner became active meanwhile. Their own load follows, and
        // starts with their interrupted deletes.
        if (page.owner != finishedFor) return
        val (serverId, accountId, profileId) = finishedFor
        val keep = repository.seedSaved(serverId, accountId, profileId) { page.byRecordId.values.map { it.record } }
        viewModelScope.launch {
            val result = repository.refresh(
                keepIdsAbsentFromServer = keep,
                serverId = serverId,
                profileId = profileId,
                accountId = accountId,
            )
            if (result is ApiResult.Success) publishSections(forceReload = true)
        }
    }

    /** Read under the owner lock: a switch raises the generation before it writes the new profile. */
    private suspend fun activeOwner(): ActiveOwner {
        while (true) {
            val generation = repository.ownerGeneration.value
            repository.whileOwner(generation) { ActiveOwner(activeDownloadScope(), generation) }?.let { return it }
        }
    }

    /** Changes the page only while [owner] is still the active one. Returns whether it did. */
    private suspend fun showFor(owner: ActiveOwner, change: (DownloadsUiState) -> DownloadsUiState): Boolean =
        repository.whileOwner(owner.generation) { _uiState.update(change); true } == true

    /**
     * Rebuilds the tab from the shared records and the Room sidecars and publishes
     * it. The only way downloads reach the page: it reads again when the active
     * owner is not the one the sidecars were read for, and publishes nothing that
     * was built for someone else.
     * [forceReload] re-reads the sidecars even when no record is new or newly
     * completed (a later sidecar write, such as saved artwork).
     */
    private suspend fun publishSections(forceReload: Boolean = false) {
        // Before the lock: a build under way can take a while, and until it ends
        // the page would keep showing the last owner's titles.
        val active = activeOwner().scope
        if (shownOwner != null && shownOwner != active) {
            shownOwner = null
            _uiState.update { DownloadsUiState(isLoading = true, keepWatchedDownloads = it.keepWatchedDownloads) }
        }
        sectionsLock.withLock {
            while (!publishSectionsOnce(forceReload)) Unit
        }
    }

    /** False when another owner became active meanwhile, so nothing was published. */
    private suspend fun publishSectionsOnce(forceReload: Boolean): Boolean {
        val owner = activeOwner()
        val records = repository.records.value
        val generation = ++sectionsGeneration
        // Room is the source of truth for what's downloaded locally; the
        // tab is built from the Room sidecars (which always carry
        // title/poster/mediaType/series), NOT from server records joined
        // to a map that can be empty (the old path rendered a bare
        // contentId + MOVIES + "missing file" whenever the join missed).
        // Live byte-progress/status is overlaid from the in-memory server
        // records for in-flight items. Reload sidecars when a record the
        // map doesn't know about appears (newly enqueued), or when a
        // download finished: the worker writes the completed sidecar
        // (status + final file URI) before publishing the record, and
        // the local completion is what the row's Ready/Play state reads.
        val content = withContext(Dispatchers.IO) {
            val unseenCompletions = records.filter { sidecarMissesCompletion(it) }.map { it.id }
            // A registry read elsewhere (item detail, a background worker) can
            // remove a revoked download's saved copy; its row leaves [records].
            val recordIds = records.mapTo(mutableSetOf()) { it.id }
            val droppedSaved = (publishedRecordIds - recordIds).any { it in metadataByRecordId }
            publishedRecordIds = recordIds
            if (forceReload || saved.owner != owner.scope || droppedSaved || unseenCompletions.isNotEmpty() ||
                records.any { it.id !in metadataByRecordId }
            ) {
                reloadSidecarMetadata(owner)
                // Reload once per disagreement: a row the server holds as
                // completed while it downloads again locally must not
                // re-read Room on every progress tick.
                completionReloadIds = (completionReloadIds + unseenCompletions).filterTo(mutableSetOf()) {
                    metadataByRecordId[it]?.record?.statusEnum() != DownloadStatus.Completed
                }
            }
            buildContent(records.associateBy { it.id })
        }
        // A delete started meanwhile; it publishes when it is done.
        if (generation != sectionsGeneration) return true
        return showFor(owner) {
            shownOwner = owner.scope
            // Leaves any delete/refresh failure alone — refresh() and
            // clearError() manage the error lifecycle explicitly;
            // a progress tick must not wipe it before it's shown.
            it.with(content).copy(isLoading = false, subscriptions = saved.subscriptions)
        }
    }

    /** How fast a running download moves right now; 0 while it is unknown or stalled. */
    fun bytesPerSecond(id: String): Long = transferRates.bytesPerSecond(id, SystemClock.elapsedRealtime())

    /** Keeps what has been watched up to date while the page shows, for whoever is active. */
    suspend fun followWatchState(): Nothing = repository.ownerGeneration.collectLatest {
        // A switch raises the generation first; the plays below must be the new owner's.
        activeOwner()
        var waiting: Set<String>? = null
        userItemStatePort.finishedPlaysWaiting().map { it.keys }.collect { now ->
            val before = waiting
            val sent = before.orEmpty() - now
            waiting = now
            when {
                before == null -> viewModelScope.launch {
                    publishLocalUserState()
                    refreshWatchState()
                }
                (now - before).isNotEmpty() -> publishLocalUserState()
                // The server has these plays now, so only a read from after that says they were finished.
                metadataByRecordId.values.any { it.watchedItemId in sent && it.episodeUserData?.played != true } ->
                    viewModelScope.launch { refreshWatchState(force = true) }
            }
        }
    }

    private suspend fun publishLocalUserState() {
        // Before the first load the sidecars aren't read yet, and
        // publishing would show the empty state: wait for that load.
        if (_uiState.value.isLoading) _uiState.first { !it.isLoading }
        else publishSections(forceReload = true)
    }

    /**
     * Reads what the profile has watched and saves it with the downloads, so it also holds offline and after a restart.
     * The list is the profile's whole history, so a read serves for [maxAgeMs] unless [watchReadHolds] says otherwise.
     * [force] waits for a read that is under way. Returns whether the server's answer is that recent.
     */
    private suspend fun refreshWatchState(force: Boolean = false, maxAgeMs: Long = if (force) 0 else WATCH_READ_INTERVAL_MS): Boolean {
        if (force) watchRefreshLock.lock() else if (!watchRefreshLock.tryLock()) return false
        try {
            val page = saved
            val scope = activeDownloadScope()
            // Another owner became active; the page follows them from its own start.
            if (page.owner != scope) return false
            // The server's list leaves ebooks out.
            val downloads = page.byRecordId.values.filter { it.resolveSidecarMediaType() != DownloadMediaType.Ebook }
            val itemIds = downloads.mapTo(mutableSetOf()) { it.watchedItemId }
            if (itemIds.isEmpty()) return true
            val owner = watchProgress.capture() ?: return false
            if (watchReadHolds(owner.identityGeneration, downloads, maxAgeMs)) return true
            val elapsedMs = SystemClock.elapsedRealtime()
            val readAtMs = System.currentTimeMillis()
            // The server may get these plays only after it answers.
            val unsettled = userItemStatePort.contentIdsWithPendingOrNewerUserState(itemIds.toList(), readAtMs - WATCH_SETTLE_MS)
            // A failed read changes nothing.
            val progress = (watchProgress.list(owner) as? ApiResult.Success)?.data ?: return false
            if (activeDownloadScope() != scope || !watchProgress.current(owner)) return false
            metadataStore.saveUserData(
                scope.serverId, scope.accountId, scope.profileId,
                downloads.associate { it.record.mediaFileId to (progress[it.watchedItemId] ?: LeafItemUserData()) },
                readAtMs,
            )
            metadataStore.lastWatchRead =
                DownloadMetadataStore.WatchRead(owner.identityGeneration, elapsedMs, readAtMs, itemIds - unsettled)
            publishSections(forceReload = true)
            return true
        } finally {
            watchRefreshLock.unlock()
        }
    }

    /** Whether the last read still speaks for [downloads]: same sign-in and profile, younger than [maxAgeMs], and nothing changed here since. */
    private suspend fun watchReadHolds(identityGeneration: Long, downloads: List<DownloadSidecar>, maxAgeMs: Long): Boolean {
        val read = metadataStore.lastWatchRead ?: return false
        return read.identityGeneration == identityGeneration &&
            SystemClock.elapsedRealtime() - read.elapsedAtMs < maxAgeMs &&
            downloads.all { it.userDataReadAtMs != null && it.watchedItemId in read.itemIds } &&
            // Any mark counts: one on a season or series doesn't name the episodes it changed.
            !userItemStatePort.hasWatchedMarkSince(read.readAtMs) &&
            userItemStatePort.contentIdsWithPendingOrNewerUserState(downloads.map { it.watchedItemId }, read.readAtMs).isEmpty()
    }

    fun refresh() {
        viewModelScope.launch {
            publishSections(forceReload = true)
            launch { refreshWatchState() }
            val page = saved
            val owner = activeOwner()
            // Another owner became active meanwhile; their own load follows.
            if (page.owner != owner.scope) return@launch
            val keep = page.byRecordId.keys
            val (serverId, accountId, profileId) = owner.scope
            when (val r = repository.refresh(keepIdsAbsentFromServer = keep, serverId = serverId, profileId = profileId, accountId = accountId)) {
                is ApiResult.Success -> {
                    _uiState.update { it.copy(error = null) }
                    // A refresh can remove revoked downloads' local copies, which
                    // only the Room sidecars show; re-read them.
                    publishSections(forceReload = true)
                }
                // Says nothing about the downloads of an owner who became active since.
                is ApiResult.Error, is ApiResult.NetworkError ->
                    showFor(owner) { it.copy(error = r.downloadsError(CommonR.string.downloads_error_refresh)) }
            }
        }
    }

    fun runMonitoredDownloadsNow() {
        viewModelScope.launch {
            _uiState.update { it.copy(isRunningMonitoredDownloads = true) }
            val (serverId, accountId, profileId) = activeDownloadScope()
            val now = System.currentTimeMillis()
            val evaluator = subscriptionEvaluatorFactory.create()
            var firstError: DownloadsText? = null

            val active = runCatching { subscriptionRepository.active(serverId, accountId, profileId) }
                .getOrElse { error ->
                    _uiState.update {
                        it.copy(
                            isRunningMonitoredDownloads = false,
                            error = error.message?.let(DownloadsText::Verbatim)
                                ?: DownloadsText.Res(CommonR.string.downloads_error_loadMonitored),
                        )
                    }
                    return@launch
                }

            for (subscription in active) {
                runCatching {
                    evaluator.evaluate(subscription)
                    subscriptionRepository.updateEvaluation(serverId, accountId, profileId, subscription.id, now, null, now)
                }.onFailure { error ->
                    if (firstError == null) {
                        firstError = error.message?.let(DownloadsText::Verbatim)
                            ?: DownloadsText.Res(CommonR.string.downloads_error_monitoredFailed)
                    }
                    subscriptionRepository.updateEvaluation(
                        serverId = serverId,
                        accountId = accountId,
                        profileId = profileId,
                        id = subscription.id,
                        evaluatedAt = now,
                        error = error.message ?: error::class.simpleName,
                        updatedAt = now,
                    )
                }
            }

            refresh()
            _uiState.update {
                it.copy(
                    isRunningMonitoredDownloads = false,
                    error = firstError ?: it.error,
                )
            }
        }
    }

    /** Asks the server again before Review lists anything: what was read earlier can miss a mark removed on another device. */
    fun refreshReclaimable() {
        _uiState.update { it.copy(reviewCheck = ReviewCheck.Checking, reviewConfirmedIds = emptySet()) }
        reviewJob?.cancel()
        reviewJob = viewModelScope.launch {
            val owner = activeOwner()
            // After a restart Review can be open before the downloads are read.
            _uiState.first { !it.isLoading }
            if (!refreshWatchState(force = true)) {
                showFor(owner) { it.copy(reviewCheck = ReviewCheck.NoAnswer) }
                return@launch
            }
            val listed = _uiState.value.reclaimable
            val checks = checkEpisodeFiles(listed.filter { it.mediaType == DownloadMediaType.TvShow })
            if (FileCheck.SeveralEpisodes in checks.values) publishLocalUserState()
            // Only for whom the server was asked.
            showFor(owner) { state ->
                state.copy(
                    reviewCheck = if (FileCheck.NoConnection in checks.values) ReviewCheck.NoAnswer else ReviewCheck.Done,
                    // Never read means only a mark made here says it is watched, as for every ebook: the server's list leaves them out.
                    reviewConfirmedIds = listed.map { it.id }.filterTo(mutableSetOf()) {
                        metadataByRecordId[it]?.userDataReadAtMs != null && (checks[it] ?: FileCheck.OneEpisode) == FileCheck.OneEpisode
                    },
                )
            }
        }
    }

    /** What the server says about the file of each of [episodes], by record id; a few requests at a time. */
    private suspend fun checkEpisodeFiles(episodes: List<DownloadItem>): Map<String, FileCheck> = coroutineScope {
        val owner = watchProgress.capture()
        val slots = Semaphore(EPISODE_PAGES_AT_ONCE)
        val noConnection = AtomicBoolean()
        episodes.map { episode ->
            async {
                slots.withPermit {
                    // Without a connection the rest would each wait for their own timeout.
                    val check = if (noConnection.get()) FileCheck.NoConnection else checkEpisodeFile(episode.id, episode.contentId, episode.fileId, owner)
                    if (check == FileCheck.NoConnection) noConnection.set(true)
                    episode.id to check
                }
            }
        }.awaitAll().toMap()
    }

    /**
     * A file can play several episodes while the download is saved, and shown, as the first one only. The episode's own
     * page says so. One that does is never offered from then on: an episode after the first may not be watched.
     */
    private suspend fun checkEpisodeFile(recordId: String, contentId: String, fileId: Int?, owner: AuthScopeSnapshot?): FileCheck {
        val page = when (val result = catalogRepository.getItemDetail(contentId, owner ?: return FileCheck.Unknown)) {
            is ApiResult.Success -> result.data
            is ApiResult.Error -> return FileCheck.Unknown
            is ApiResult.NetworkError -> return FileCheck.NoConnection
        }
        val file = page.versions.firstOrNull { it.fileId == fileId } ?: return FileCheck.Unknown
        if (!EpisodeRange.isMultiEpisode(file)) return FileCheck.OneEpisode
        severalEpisodeIds = severalEpisodeIds + recordId
        return FileCheck.SeveralEpisodes
    }

    /**
     * Deletes the reviewed downloads that are still watched, on this device and not playing.
     * A list that has been open for a while is checked with the server first. Without an answer the saved state holds.
     */
    fun reclaimWatched(reviewedIds: Set<String>) {
        viewModelScope.launch {
            _uiState.update { it.copy(isReclaiming = true) }
            refreshWatchState(force = true, maxAgeMs = REVIEW_MAX_AGE_MS)
            removeRecords(reviewedIds.toList(), onlyReclaimable = true)
            _uiState.update { it.copy(isReclaiming = false) }
        }
    }

    /** Idempotently complete on-device cleanup for any durable delete tombstone
     *  in the active scope — covers a crash between tombstone enqueue and byte
     *  deletion. The server side is replayed by [repository.refresh]'s reconcile. */
    private suspend fun finishPendingDeletions(): DownloadScope {
        val owner = activeOwner().scope
        val (serverId, accountId, profileId) = owner
        val pending = runCatching { repository.pendingDeletionsForScope(serverId, accountId, profileId) }
            .getOrElse { emptyList() }
        for (p in pending) {
            val fileId = p.mediaFileId ?: continue
            DownloadSlotLocks.of(p.serverId, p.accountId, p.profileId, fileId).withLock {
                metadataStore.completePendingDeletion(p.serverId, p.accountId, p.profileId, fileId, p.recordId) {
                    withContext(Dispatchers.IO) {
                        storage.delete(p.serverId, p.accountId, p.profileId, fileId) ||
                            !storage.exists(p.serverId, p.accountId, p.profileId, fileId)
                    }
                }
            }
        }
        return owner
    }

    /** Clear a surfaced error once the UI has shown it (e.g. after the
     *  snackbar is dismissed). */
    fun clearError() {
        _uiState.update { it.copy(error = null) }
    }

    /** Remove a single record by id (leaf row). */
    fun removeDownload(id: String) {
        viewModelScope.launch { removeRecords(listOf(id)) }
    }

    /** Start a failed download again. One request per download at a time. */
    fun retryDownload(item: DownloadItem) {
        val fileId = item.fileId ?: return
        if (item.id in _uiState.value.retryingIds) return
        _uiState.update { it.copy(retryingIds = it.retryingIds + item.id) }
        viewModelScope.launch {
            try {
                val scope = saved.owner ?: activeDownloadScope()
                val result = downloadEnqueuer.retry(
                    item.id, fileId,
                    DownloadEnqueuer.CancelScope(scope.serverId, scope.profileId, scope.accountId),
                )
                if (result !is ApiResult.Success) {
                    _uiState.update { it.copy(error = result.downloadsError(CommonR.string.detail_error_downloadStart)) }
                }
                // The new status is on the saved row, which a known record id doesn't re-read.
                publishSections(forceReload = true)
            } finally {
                _uiState.update { it.copy(retryingIds = it.retryingIds - item.id) }
            }
        }
    }

    /**
     * Remove several records: a selection, or everything under an entry or section.
     * Those in [unlessFinished] were not finished when the user was asked, and stay
     * if they have finished since, even when the page does not show it yet.
     */
    fun removeDownloadIds(ids: List<String>, unlessFinished: Set<String> = emptySet()) {
        viewModelScope.launch { removeRecords(ids, unlessFinished) }
    }

    fun removeAllDownloads() {
        viewModelScope.launch {
            _uiState.update { it.copy(isRemovingAllDownloads = true) }
            try {
                reloadSidecarMetadata()
                val ids = (repository.records.value.map { it.id } + metadataByRecordId.keys).distinct()
                removeRecords(ids)
            } finally {
                _uiState.update { it.copy(isRemovingAllDownloads = false) }
            }
        }
    }

    /** Whether the download's own row says it finished, and its file is there. */
    private suspend fun hasFinished(id: String, fileId: Int, scope: DownloadScope): Boolean {
        val (serverId, accountId, profileId) = scope
        val saved = metadataStore.readSidecar(serverId, accountId, profileId, fileId)?.record
        return saved?.id == id && saved.statusEnum() == DownloadStatus.Completed &&
            withContext(Dispatchers.IO) { storage.locateLocalMedia(serverId, accountId, profileId, fileId) != null }
    }

    private suspend fun removeRecords(
        ids: List<String>,
        unlessFinished: Set<String> = emptySet(),
        onlyReclaimable: Boolean = false,
    ) {
        if (ids.isEmpty()) return
        ++sectionsGeneration
        // The page as the user saw it: a switch meanwhile must not point these ids at another owner.
        var page = saved
        val scope = page.owner ?: activeDownloadScope()
        val (serverId, accountId, profileId) = scope

        var firstError: DownloadsText? = null
        var keptFinished = false
        var canAskServer = true
        for (id in ids) {
            // Asked again for each one: the deletions before it wait for the server, long enough to press Play,
            // start it again or switch profile.
            if (onlyReclaimable) {
                // A page that can't be read changes nothing: it was read for the review, or the person chose this one.
                metadataByRecordId[id]?.takeIf { canAskServer && it.resolveSidecarMediaType() == DownloadMediaType.TvShow }?.let {
                    val check = checkEpisodeFile(id, it.watchedItemId, it.record.mediaFileId, watchProgress.capture())
                    if (check == FileCheck.NoConnection) canAskServer = false
                }
                if (!isReclaimableNow(id)) continue
                // The rows that check just read. Another owner's say nothing about these ids.
                page = saved
                if (page.owner != scope) break
            }
            val record = repository.records.value.firstOrNull { it.id == id }
            val sidecar = page.byRecordId[id]
            // A question that outlived a profile switch: this owner has no such download.
            if (record == null && sidecar == null) continue
            val fileId = record?.mediaFileId ?: sidecar?.record?.mediaFileId
            if (id in unlessFinished && fileId != null) {
                // Look before stopping the worker, which may still be saving subtitles
                // for a finished file, and again after, when it can no longer finish.
                val finished = hasFinished(id, fileId, scope) ||
                    !downloadEnqueuer.cancelTransferUnlessFinishing(id) ||
                    hasFinished(id, fileId, scope)
                if (finished) {
                    Log.i(TAG, "remove($id): finished since the user was asked, kept")
                    keptFinished = true
                    continue
                }
            }
            Log.i(TAG, "remove($id): record=${record?.status ?: "(missing)"} fileId=$fileId")

            // Local-first, offline-safe delete. A download delete only removes the
            // on-device copy + the server's *download record* (never the library
            // media), so it must not require the network. Cancel any active worker,
            // write a DURABLE tombstone (so the record can't resurrect as a ghost on
            // the next online refresh — written BEFORE byte deletion so a crash can't
            // lose the server-delete intent), then drop the bytes + metadata.
            // Completed media can still be capturing subtitle sidecars. Wait
            // for that worker too, before removing files or its metadata row.
            downloadEnqueuer.cancel(id)
            // Drop the in-memory sidecar maps BEFORE the tombstone: enqueueDurableDelete
            // emits on repository.records and the collector rebuilds sections from
            // metadataByRecordId — if the entry were still present the deleted row would
            // survive that emission, and no later emission is guaranteed.
            saved = saved.copy(byRecordId = saved.byRecordId - id)
            removingRecordIds = removingRecordIds + id
            try {
                repository.enqueueDurableDelete(serverId, accountId, profileId, id, fileId)
                if (fileId != null) {
                    // A subtitle refresh rewrites this slot's files and row
                    // under the same lock, so it cannot write the row back.
                    DownloadSlotLocks.of(serverId, accountId, profileId, fileId).withLock {
                        // Another download of the same file may have taken the slot since the page was read.
                        val row = metadataStore.readSidecar(serverId, accountId, profileId, fileId)
                        if (row == null || row.record.id == id) {
                            withContext(Dispatchers.IO) {
                                storage.delete(serverId, accountId, profileId, fileId)
                            }
                            metadataStore.deleteSidecar(serverId, accountId, profileId, fileId)
                        }
                    }
                }
            } finally {
                // Also covers the fileId == null branch, which never reaches
                // deleteSidecar and would otherwise hold the guard forever.
                removingRecordIds = removingRecordIds - id
            }

            // Best-effort server reconcile now. Offline → NetworkError: the durable
            // tombstone replays the DELETE on the next online refresh, so the local
            // delete still "succeeds" — no blocking error. A real server error (4xx)
            // is surfaced but the local copy is already gone.
            when (val result = repository.delete(id)) {
                is ApiResult.Success -> Log.i(TAG, "remove($id): server delete OK")
                is ApiResult.Error -> {
                    Log.w(TAG, "remove($id): server returned ${result.code} ${result.message}")
                    if (firstError == null) firstError = result.downloadsError(CommonR.string.downloads_error_delete, result.code)
                }
                is ApiResult.NetworkError -> {
                    Log.i(TAG, "remove($id): offline — tombstoned, will reconcile on reconnect")
                }
            }
        }
        // repository.delete() filters an already-filtered list, so the records
        // StateFlow conflates it and the collector never re-emits — rebuild the tree
        // here or the deleted rows stay on screen until the next refresh.
        // A kept download has a newer row than the one the page last read.
        publishSections(forceReload = keptFinished)
        _uiState.update { it.copy(error = firstError ?: it.error) }
    }

    /** Open in a player, also in picture in picture or as a minimized book. */
    private fun DownloadSidecar.isInUse(): Boolean =
        record.mediaFileId == ActivePlaybackFile.fileId.value || record.contentId == ActivePlaybackFile.audiobookId.value

    /** What Free Up Space offers: watched downloads whose file is here, except those in use or being watched again. */
    private fun reclaimPlan(sidecars: List<DownloadSidecar>, items: Map<String, DownloadItem>): DownloadReclaimPlan {
        return DownloadReclaimPlanner().plan(
            sidecars.map { sidecar ->
                val item = items.getValue(sidecar.record.id)
                DownloadReclaimCandidate(
                    recordId = item.id,
                    contentId = item.contentId,
                    mediaFileId = sidecar.record.mediaFileId,
                    title = item.title,
                    status = item.status.wire,
                    fileSizeBytes = item.fileSizeBytes,
                    completed = item.isComplete && item.isWatched && item.episodeUserData?.isInProgress != true &&
                        item.id !in severalEpisodeIds,
                    inUse = sidecar.isInUse(),
                    updatedAtMs = sidecar.updatedAtMs,
                )
            },
        )
    }

    /** Reads the open profile's downloads again, so one that belongs to another profile is never reclaimable. */
    private suspend fun isReclaimableNow(id: String): Boolean = withContext(Dispatchers.IO) {
        reloadSidecarMetadata()
        val sidecar = metadataByRecordId[id] ?: return@withContext false
        val saved = listOf(sidecar)
        reclaimPlan(saved, itemsByRecordId(saved, repository.records.value.associateBy { it.id })).count > 0
    }

    /** One filesystem walk loads both lookup maps. Call on Dispatchers.IO. */
    /**
     * Records whose sidecar is mid-deletion.
     *
     * The in-memory maps are dropped before the durable tombstone (so the row
     * disappears at once), but the Room sidecar is only removed after a
     * file/MediaStore delete. The tombstone's own emission wakes the records
     * collector, which reloads sidecars wholesale — resurrecting the row as a
     * red "file missing" entry until some later emission. Reloads subtract
     * these ids so a delete in flight cannot be undone by a concurrent reload.
     */
    private var removingRecordIds: Set<String> = emptySet()

    /** Reads [owner]'s rows and monitored series. Keeps what is there when someone else has become active by then. */
    private suspend fun reloadSidecarMetadata(owner: ActiveOwner? = null) {
        val reading = owner ?: activeOwner()
        val active = reading.scope
        val subscriptions = subscriptionRepository.all(active.serverId, active.accountId, active.profileId).map { it.toUiItem() }
        // Only the active account's downloads: another account on this server
        // can have the same profile id (`default`).
        val scoped = run {
            runCatching { metadataStore.listAllSidecarsWithScope() }.getOrElse { emptyList() }
                .filter {
                    it.serverId == active.serverId && it.accountId == active.accountId && it.profileId == active.profileId
                }
        }
        // A queued delete (the user's, or a revoked download whose local copy
        // could not be removed yet) must not show its saved file as playable.
        val pendingDeletes = runCatching {
            repository.pendingDeletionsForScope(active.serverId, active.accountId, active.profileId)
        }.getOrElse { emptyList() }.mapTo(mutableSetOf()) { it.recordId }
        val userData = currentUserData(scoped.map { it.sidecar })
        repository.whileOwner(reading.generation) {
            // Filtered as it is stored, so a delete that starts while this waits cannot be undone.
            val byRecordId = scoped
                .associate { it.sidecar.record.id to it.sidecar }
                .filterKeys { it !in removingRecordIds && it !in pendingDeletes }
            saved = SavedDownloads(active, byRecordId, userData, subscriptions)
        }
    }

    /** Record ids of the last [publishSections] call, guarded by its lock. */
    private var publishedRecordIds: Set<String> = emptySet()

    /** Completed records whose sidecar still disagreed after a reload. */
    private var completionReloadIds: Set<String> = emptySet()

    private fun sidecarMissesCompletion(record: DownloadRecord): Boolean =
        record.statusEnum() == DownloadStatus.Completed && record.id !in completionReloadIds &&
            metadataByRecordId[record.id]?.record?.statusEnum()?.let { it != DownloadStatus.Completed } == true

    private suspend fun activeDownloadScope(): DownloadScope {
        val serverId = serverRegistry.activeServerId.value ?: DownloadEnqueuer.DEFAULT_SERVER_ID
        val accountId = serverRegistry.activeAccountId.value.orEmpty()
        val profileId = withContext(Dispatchers.IO) {
            profileRepository.getActiveProfileId()
        } ?: DownloadEnqueuer.DEFAULT_PROFILE_ID
        return DownloadScope(serverId, accountId, profileId)
    }

    private fun DownloadSubscription.toUiItem(): DownloadSubscriptionUiItem =
        DownloadSubscriptionUiItem(
            id = id,
            title = displayTitle,
            subtitle = "${mediaKind.name} · ${targetType.name} · ${quality.label}",
            enabled = enabled,
            lastEvaluatedAt = lastEvaluatedAt,
            lastError = lastError,
        )

    companion object {
        private const val TAG = "DownloadsViewModel"
        private const val EPISODE_PAGES_AT_ONCE = 4
        private const val REVIEW_MAX_AGE_MS = 60_000L
        /** As on iPhone. */
        private const val WATCH_READ_INTERVAL_MS = 10 * 60_000L
        /** How long the server may take to get the end of a play streamed here. */
        private const val WATCH_SETTLE_MS = 10_000L
    }

    // ── Sectioning + grouping ─────────────────────────────────────────────

    /**
     * Build a [DownloadItem] from a Room sidecar (the authoritative local
     * picture — always carries title/poster/mediaType/series). Live status +
     * bytes are overlaid from [live] (the in-memory server record) for in-flight
     * items; a completed local-only download (server forgot it) uses the sidecar.
     */
    private fun DownloadSidecar.toDownloadItem(live: DownloadRecord?): DownloadItem {
        val rec = live ?: record
        val mediaType = resolveSidecarMediaType()
        val located = saved.owner?.let { (serverId, accountId, profileId) ->
            storage.locateLocalMedia(serverId, accountId, profileId, record.mediaFileId)
        }
        val knownSize = if (rec.fileSize > 0) rec.fileSize else record.fileSize
        val status = downloadItemDisplayStatus(record.statusEnum(), live?.statusEnum())
        val fileState = downloadItemFileState(status = status, hasLocalMedia = located != null)
        // Shown size = REAL on-disk bytes via fd-stat (MediaStore SIZE is stale/0
        // while the item is pending, so don't trust located.sizeBytes mid-download),
        // falling back to the live record's bytesSent. Never the sidecar's claimed
        // fileSize, which overstates queued/failed/missing rows (Codex).
        val sizeUri = localUri ?: located?.uriString
        val shownBytes = (sizeUri?.let { storage.partialSize(it) }?.takeIf { it > 0 })
        // No real bytes on disk: a completed-but-missing row is 0 (don't show a
        // stale size or inflate the header); an in-flight row uses live bytesSent.
            ?: if (status == DownloadStatus.Completed) 0L else rec.bytesSent
        // Not the live record's bytes: a list refresh or a restart sets those back to 0, and the jump would count as speed.
        if (status == DownloadStatus.Downloading) transferRates.record(record.id, shownBytes, SystemClock.elapsedRealtime())
        // From the bytes shown: after a restart the live record counts from 0 again until the transfer resumes.
        val displayProgress = downloadItemDisplayProgress(
            status = status,
            rawProgress = if (knownSize > 0) (shownBytes.toFloat() / knownSize).coerceIn(0f, 1f) else 0f,
            hasLocalMedia = located != null,
        )
        // Saved artwork is checked on disk here, like the media file above;
        // callers build items on Dispatchers.IO.
        val artwork = tileArtwork()
        return DownloadItem(
            id = record.id,
            contentId = record.contentId,
            title = title,
            subtitle = subtitle,
            posterUrl = artwork.url,
            posterThumbhash = artwork.thumbhash,
            posterIsEpisodeStill = artwork.isEpisodeStill,
            episodeUserData = saved.userData[record.id] ?: episodeUserData,
            fileSizeBytes = shownBytes,
            expectedBytes = knownSize,
            progress = displayProgress,
            isComplete = fileState.isComplete,
            status = status,
            isFailed = fileState.isFailed,
            isMissingLocal = fileState.isMissingLocal,
            failure = when {
                status != DownloadStatus.Failed -> null
                record.statusEnum() == DownloadStatus.Failed -> DownloadFailure.fromCode(failureCode)
                // Only the server says so: this device's worker hasn't asked since.
                else -> DownloadFailure.ServerFailed
            },
            mediaType = mediaType,
            fileId = record.mediaFileId,
            localUri = located?.uriString,
            displayName = located?.displayName ?: fileName,
            container = container,
            // Prefer the live record's quality (fresher for in-flight rows),
            // falling back to the sidecar's stored record (issue #20 GAP 5).
            quality = rec.quality ?: record.quality,
            effectiveQuality = rec.effectiveQuality ?: record.effectiveQuality,
        )
    }

    private fun DownloadSidecar.resolveSidecarMediaType(): DownloadMediaType {
        val explicit = DownloadMediaType.fromWire(mediaType)
        if (explicit != DownloadMediaType.Unknown) return explicit
        return if (!seriesTitle.isNullOrBlank()) DownloadMediaType.TvShow else DownloadMediaType.Movie
    }

    /** The item whose progress counts for this download: the episode, not its series. */
    private val DownloadSidecar.watchedItemId: String get() = record.episodeId ?: record.contentId

    /** What the profile has watched of each download, by record id: the last server read, and what happened here since. */
    private suspend fun currentUserData(sidecars: Collection<DownloadSidecar>): Map<String, LeafItemUserData> {
        val ids = sidecars.map { it.watchedItemId }
        val marks = userItemStatePort.localContentStates(ids)
        val positions = userItemStatePort.localPlaybackProgressForContent(ids)
        val finishedHere = userItemStatePort.finishedPlaysWaiting().first()
        val changedSinceRead = sidecars.groupBy({ it.userDataReadAtMs }, { it.watchedItemId }).flatMapTo(mutableSetOf()) { (readAtMs, read) ->
            readAtMs?.let { userItemStatePort.contentIdsWithPendingOrNewerUserState(read, it) }.orEmpty()
        }
        return sidecars.associate { sidecar ->
            val id = sidecar.watchedItemId
            val readAtMs = sidecar.userDataReadAtMs
            sidecar.record.id to resolveDownloadEpisodeUserData(
                saved = sidecar.episodeUserData,
                remote = sidecar.episodeUserData.takeIf { readAtMs != null },
                localState = marks[id]?.takeIf { it.markStands(readAtMs) },
                progress = positions[id],
                localOverridesRemote = id in changedSinceRead,
                startedAgain = finishedHere[id],
            )
        }
    }

    /**
     * Builds the tab from the Room sidecars (source of truth). [liveById]
     * overlays in-flight progress.
     */
    private suspend fun buildContent(liveById: Map<String, DownloadRecord>): DownloadsContent {
        val sidecars = metadataByRecordId.values.toList()
        if (sidecars.isEmpty()) return DownloadsContent()
        val items = itemsByRecordId(sidecars, liveById)
        val (attention, rest) = sidecars.partition { items.getValue(it.record.id).isFailed }
        val (running, finished) = rest.partition { items.getValue(it.record.id).isRunning }
        val finishedSections = buildSections(finished, items)
        val reclaimableIds = reclaimPlan(finished, items).items.mapTo(mutableSetOf()) { it.recordId }
        return DownloadsContent(
            sections = listOfNotNull(runningSection(running, items)) + finishedSections,
            needsAttention = attention.sortedByDescending { it.updatedAtMs }.map { items.getValue(it.record.id) },
            reclaimable = finishedSections.flatMap { it.entries }.flatMap { it.recordIds }
                .filter { it in reclaimableIds }.map(items::getValue),
        )
    }

    /** Each one stats its files on disk, so build them once. */
    private fun itemsByRecordId(sidecars: List<DownloadSidecar>, liveById: Map<String, DownloadRecord>): Map<String, DownloadItem> =
        sidecars.associate { it.record.id to it.toDownloadItem(liveById[it.record.id]) }

    /** The downloads on their way, whatever they are: transferring ones first, then in the order they were asked for. */
    private fun runningSection(sidecars: List<DownloadSidecar>, items: Map<String, DownloadItem>): DownloadTypeSection? {
        if (sidecars.isEmpty()) return null
        val entries = sidecars
            .sortedWith(
                compareBy(
                    { items.getValue(it.record.id).status != DownloadStatus.Downloading },
                    { it.record.createdAt },
                    { it.record.id },
                ),
            )
            .map { DownloadEntry.Single(items.getValue(it.record.id)) }
        return DownloadTypeSection(
            mediaType = null,
            entries = entries,
            totalBytesUsed = entries.sumOf { it.totalBytesUsed },
            recordIds = entries.flatMap { it.recordIds },
        )
    }

    /** Per-mediaType sections in stable display order. */
    private fun buildSections(sidecars: List<DownloadSidecar>, items: Map<String, DownloadItem>): List<DownloadTypeSection> {
        val byType = sidecars.groupBy { it.resolveSidecarMediaType() }
        val sectionOrder = listOf(
            DownloadMediaType.Movie,
            DownloadMediaType.TvShow,
            DownloadMediaType.Audiobook,
            DownloadMediaType.Ebook,
            DownloadMediaType.Unknown,
        )
        return sectionOrder.mapNotNull { type ->
            val group = byType[type].orEmpty()
            if (group.isEmpty()) return@mapNotNull null
            val entries = when (type) {
                DownloadMediaType.TvShow -> group.toTvEntries(items)
                DownloadMediaType.Audiobook, DownloadMediaType.Ebook -> group.toBookEntries(items)
                else -> group.sortedByDescending { it.updatedAtMs }
                    .map { DownloadEntry.Single(items.getValue(it.record.id)) }
            }
            DownloadTypeSection(
                mediaType = type,
                entries = entries,
                totalBytesUsed = entries.sumOf { it.totalBytesUsed },
                recordIds = entries.flatMap { it.recordIds },
            )
        }
    }

    /**
     * TV branch: sidecars → [Series] → [Season] → [Single]. Grouped by STABLE
     * series content id (rename-safe), falling back to seriesTitle only when the
     * id is absent (rows written before seriesContentId existed). A sidecar with
     * no series at all surfaces as a Single so it's still deletable.
     */
    private fun List<DownloadSidecar>.toTvEntries(items: Map<String, DownloadItem>): List<DownloadEntry> {
        val bySeries = LinkedHashMap<String, MutableList<DownloadSidecar>>()
        val orphans = mutableListOf<DownloadSidecar>()
        for (sc in this) {
            val key = sc.seriesContentId?.takeIf { it.isNotBlank() }
                ?: sc.seriesTitle?.takeIf { it.isNotBlank() }
            if (key == null) orphans += sc else bySeries.getOrPut(key) { mutableListOf() } += sc
        }
        val seriesEntries = bySeries.map { (seriesKey, group) ->
            // Empty when no download named its series; rows then show "Series" ([downloadEntryTitle]).
            val seriesTitle = group.firstNotNullOfOrNull { it.seriesTitle?.takeIf { t -> t.isNotBlank() } }.orEmpty()
            val artwork = group.tileArtwork()
            val poster = artwork.url
            val thumb = artwork.thumbhash
            // The download the rows' artwork belongs to; a saved series
            // poster is never a still, whichever download saved it.
            val posterSource = group.firstOrNull { it.posterUrl != null }?.let {
                items.getValue(it.record.id).copy(posterIsEpisodeStill = artwork.isEpisodeStill)
            }
            val bySeason = LinkedHashMap<Int, MutableList<DownloadSidecar>>()
            for (sc in group) bySeason.getOrPut(sc.seasonNumber ?: -1) { mutableListOf() } += sc
            val seasons = bySeason.toSortedMap().map { (season, seasonScs) ->
                val episodes = seasonScs
                    .sortedBy { it.episodeNumber ?: Int.MAX_VALUE }
                    .map { DownloadEntry.Single(items.getValue(it.record.id)) }
                DownloadEntry.Season(
                    seriesKey = seriesKey,
                    seriesTitle = seriesTitle,
                    seasonNumber = season,
                    episodes = episodes,
                    posterUrl = poster,
                    posterThumbhash = thumb,
                    posterSource = posterSource,
                )
            }
            DownloadEntry.Series(
                seriesKey = seriesKey,
                seriesTitle = seriesTitle,
                seasons = seasons,
                posterUrl = poster,
                posterThumbhash = thumb,
                posterSource = posterSource,
            )
        }
        return seriesEntries + orphans.map { DownloadEntry.Single(items.getValue(it.record.id)) }
    }

    /**
     * Books branch (audiobooks/ebooks): group by author → book. An author with a
     * single downloaded book renders as a flat [Single] (no drill-down clutter);
     * 2+ become an [Author] aggregate. Books with no author surface as Singles.
     */
    private fun List<DownloadSidecar>.toBookEntries(items: Map<String, DownloadItem>): List<DownloadEntry> {
        val byAuthor = LinkedHashMap<String, MutableList<DownloadSidecar>>()
        val orphans = mutableListOf<DownloadSidecar>()
        for (sc in this) {
            val author = sc.author?.trim()?.takeIf { it.isNotBlank() }
            if (author == null) orphans += sc else byAuthor.getOrPut(author) { mutableListOf() } += sc
        }
        val authorEntries = byAuthor.map { (author, group) ->
            val books = group
                .sortedBy { it.title }
                .map { DownloadEntry.Single(items.getValue(it.record.id)) }
            if (books.size == 1) {
                books.first()
            } else {
                DownloadEntry.Author(
                    authorName = author,
                    books = books,
                    posterUrl = group.firstNotNullOfOrNull { it.posterUrl },
                    posterThumbhash = group.firstNotNullOfOrNull { it.posterThumbhash },
                )
            }
        }
        return authorEntries + orphans
            .sortedByDescending { it.updatedAtMs }
            .map { DownloadEntry.Single(items.getValue(it.record.id)) }
    }
}

package org.siloserver.silo.common.downloads

import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.common.data.db.dao.SeriesDownloadRow
import org.siloserver.silo.model.calendar.CalendarFilter
import org.siloserver.silo.model.calendar.CalendarResponse
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadStatus
import org.siloserver.silo.model.download.SeriesMonitor
import org.siloserver.silo.model.download.SeriesMonitorActivity
import org.siloserver.silo.model.download.SeriesMonitorActivity.Phase
import org.siloserver.silo.model.download.SeriesMonitorStatus
import org.siloserver.silo.model.download.UpcomingEpisode
import org.siloserver.silo.model.download.status
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.repository.CalendarRepository
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.DownloadsRepository
import org.siloserver.silo.util.parseRfc3339ToEpochMillis

/** A monitored series as the app shows it: what it downloads and what happens next. */
data class MonitoredSeries(
    val monitor: SeriesMonitor,
    val status: SeriesMonitorStatus,
    /** Its episodes still to air, empty until the calendar has loaded. */
    val upcoming: List<UpcomingEpisode> = emptyList(),
    /** Episodes this device has or is getting. */
    val knownEpisodeIds: Set<String> = emptySet(),
    val posterUrl: String? = null,
    val posterThumbhash: String? = null,
)

/** What one profile monitors. [SeriesMonitorOverview.shown] gives it to that profile only. */
class MonitoredSeriesState internal constructor(internal val owner: DownloadEnqueuer.CancelScope, internal val series: List<MonitoredSeries>)

/** The active profile's [MonitoredSeries], for the series page, the Downloads tab and the Monitored list. */
class SeriesMonitorOverview(
    private val monitors: SeriesMonitors,
    db: SiloDatabase,
    private val downloads: DownloadsRepository,
    private val waits: DownloadWaitReasons,
    private val calendar: CalendarRepository,
    private val catalog: CatalogRepository,
    private val registry: ServerRegistry,
) {
    private data class Artwork(val url: String?, val thumbhash: String?)

    /** What the server added for one signed-in profile; dropped when the profile changes. */
    private data class Schedule(
        val owner: DownloadEnqueuer.CancelScope?,
        val upcoming: Map<String, List<UpcomingEpisode>>? = null,
        val artwork: Map<String, Artwork> = emptyMap(),
        val loadedAtMs: Long = 0,
    )

    private val dao = db.downloadDao()
    private val schedule = MutableStateFlow(Schedule(owner = null))
    private val refreshLock = Mutex()

    /** Null until the active profile's monitors have been read once. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val state: StateFlow<MonitoredSeriesState?> = registry.activeEntry.map { it.downloadOwner() }.distinctUntilChanged()
        .flatMapLatest { owner -> if (owner == null) flowOf(null) else stateOf(owner) }
        .conflate()
        .stateIn(CoroutineScope(SupervisorJob() + Dispatchers.Default), SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    /** The series in [state], or null while it is still another profile's: the last one read stays until the next is. */
    fun shown(state: MonitoredSeriesState?): List<MonitoredSeries>? = state?.takeIf { it.owner == owner() }?.series

    private fun stateOf(owner: DownloadEnqueuer.CancelScope): Flow<MonitoredSeriesState> = combine(
        combine(monitors.monitorsOf(owner), monitors.unsynced, ::Pair),
        dao.observeSeriesDownloads(owner.serverId, owner.accountId, owner.profileId).distinctUntilChanged(),
        downloads.records, waits.byId, schedule,
    ) { (monitors, unsynced), rows, live, waits, schedule ->
        val known = schedule.takeIf { it.owner == owner }
        val bySeries = rows.groupBy { it.seriesContentId }
        val liveById = live.associateBy { it.id }
        monitors.map { monitor ->
            val saved = bySeries[monitor.seriesId].orEmpty()
            // Without a title the profile can't open the series, or nothing has named it yet.
            val art = known?.artwork?.get(monitor.seriesId)?.takeIf { monitor.seriesTitle != null }
            val upcoming = known?.upcoming?.let { it[monitor.seriesId].orEmpty() }
            // A failed download doesn't count, so its episode can still be named as next.
            val episodeIds = saved.filter { it.status != DownloadStatus.Failed.wire }.mapTo(mutableSetOf()) { it.contentId }
            MonitoredSeries(
                monitor = monitor,
                status = monitor.status(
                    activity = saved.mapNotNull { it.activity(liveById[it.recordId], waits[it.recordId]) },
                    upcoming = upcoming.takeIf { monitor.seriesTitle != null && (owner to monitor.seriesId) !in unsynced },
                    knownEpisodeIds = episodeIds,
                    nowMs = System.currentTimeMillis(),
                ),
                upcoming = upcoming.orEmpty(),
                knownEpisodeIds = episodeIds,
                posterUrl = art?.url,
                posterThumbhash = art?.thumbhash,
            )
        }
    }.distinctUntilChanged().map { MonitoredSeriesState(owner, it) }

    /**
     * Reads what airs in the next month and the posters still missing. Air dates
     * are read again at most every [REFRESH_MS] unless [force]; a failed read
     * keeps the last ones.
     */
    suspend fun refresh(force: Boolean = false) {
        refreshLock.withLock { refreshLocked(force) }
    }

    private suspend fun refreshLocked(force: Boolean) {
        val owner = owner()
        if (schedule.value.owner != owner) schedule.value = Schedule(owner)
        val now = System.currentTimeMillis()
        if (force || schedule.value.upcoming == null || now - schedule.value.loadedAtMs > REFRESH_MS) {
            val zone = ZoneId.systemDefault()
            val today = LocalDate.now(zone)
            val scope = calendar.capture() ?: return
            val read = calendar.getCalendar(
                start = today.toString(), end = today.plusDays(WINDOW_DAYS).toString(),
                filter = CalendarFilter.Everything, timezone = zone.id, owner = scope,
            )
            if (owner() != owner) return
            if (read is ApiResult.Success) {
                schedule.update { it.copy(upcoming = upcomingEpisodes(read.data, now, zone), loadedAtMs = now) }
            }
        }
        for (monitor in monitors.monitors.first()) {
            if (monitor.seriesTitle == null || monitor.seriesId in schedule.value.artwork) continue
            val scope = calendar.capture() ?: return
            val detail = (catalog.getItemDetail(monitor.seriesId, scope) as? ApiResult.Success)?.data ?: continue
            if (owner() != owner) return
            schedule.update { it.copy(artwork = it.artwork + (monitor.seriesId to Artwork(detail.posterUrl, detail.posterThumbhash))) }
        }
    }

    private fun owner() = registry.activeEntry.value.downloadOwner()

    private companion object {
        const val STOP_AFTER_MS = 5_000L
        const val REFRESH_MS = 15 * 60 * 1000L

        /** The calendar answers at most 31 days at once. */
        const val WINDOW_DAYS = 30L
    }
}

/** What this saved episode is doing, or null once it has ended (or the viewer has to act). */
internal fun SeriesDownloadRow.activity(live: DownloadRecord?, wait: DownloadWaitReason?): SeriesMonitorActivity? {
    val saved = DownloadStatus.fromWire(status)
    // As in the Downloads tab: this device decides when its own copy is finished, failed or paused.
    val current = if (saved == DownloadStatus.Completed || saved == DownloadStatus.Failed || saved == DownloadStatus.Paused) saved
        else live?.let { DownloadStatus.fromWire(it.status) } ?: saved
    val phase = when (current) {
        DownloadStatus.Preparing -> Phase.Preparing
        DownloadStatus.Downloading, DownloadStatus.Ready, DownloadStatus.Queued -> when (wait) {
            DownloadWaitReason.StorageLimit -> Phase.DeviceStorageLimit
            DownloadWaitReason.SeriesStorageLimit -> Phase.SeriesStorageLimit
            DownloadWaitReason.Connection -> Phase.WaitingForConnection
            DownloadWaitReason.Wifi -> Phase.WaitingForWifi
            null -> if (current == DownloadStatus.Downloading) {
                Phase.Downloading(live?.takeIf { it.fileSize > 0 }?.let { (it.bytesSent.toFloat() / it.fileSize).coerceIn(0f, 1f) } ?: 0f)
            } else {
                Phase.Queued
            }
        }
        DownloadStatus.Completed, DownloadStatus.Failed, DownloadStatus.Cancelled, DownloadStatus.Paused, DownloadStatus.Unknown -> return null
    }
    return SeriesMonitorActivity(seasonNumber, episodeNumber, phase)
}

/**
 * Episodes still to air, by series. One with an exact time counts until then;
 * one dated only by day counts from the next day on, since the calendar can't
 * say whether today's has aired. A season premiere without a number stands for
 * its first episode.
 */
internal fun upcomingEpisodes(calendar: CalendarResponse, nowMs: Long, zone: ZoneId): Map<String, List<UpcomingEpisode>> {
    val tomorrowMs = java.time.Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    return calendar.events.flatMap { it.items }.mapNotNull { item ->
        val premiere = item.type == "season_premiere"
        if (item.type != "episode" && !premiere) return@mapNotNull null
        val series = item.seriesId?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val season = item.seasonNumber ?: return@mapNotNull null
        val episode = item.episodeNumber ?: if (premiere) 1 else return@mapNotNull null
        val exactMs = item.airAt?.let(::parseRfc3339ToEpochMillis)
        val airsAtMs = exactMs
            ?: runCatching { LocalDate.parse(item.localAirDate).atStartOfDay(zone).toInstant().toEpochMilli() }.getOrNull()
            ?: return@mapNotNull null
        if (if (exactMs != null) airsAtMs <= nowMs else airsAtMs < tomorrowMs) return@mapNotNull null
        series to UpcomingEpisode(item.contentId, season, episode, airsAtMs)
    }.groupBy({ it.first }, { it.second })
}

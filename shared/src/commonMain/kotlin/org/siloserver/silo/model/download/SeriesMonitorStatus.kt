package org.siloserver.silo.model.download

/** An episode of a series that airs soon, from the airing calendar. */
data class UpcomingEpisode(
    val contentId: String,
    val seasonNumber: Int,
    val episodeNumber: Int,
    val airsAtMs: Long,
)

/** One of a monitored series' downloads that is still on its way to this device. */
data class SeriesMonitorActivity(
    val seasonNumber: Int?,
    val episodeNumber: Int?,
    val phase: Phase,
) {
    sealed interface Phase {
        data class Downloading(val fraction: Float) : Phase
        data object Preparing : Phase
        data object Queued : Phase
        data object WaitingForWifi : Phase
        data object WaitingForConnection : Phase
        data object SeriesStorageLimit : Phase
        data object DeviceStorageLimit : Phase
    }
}

/** What a monitored series does next. */
sealed interface SeriesMonitorStatus {
    data object Paused : SeriesMonitorStatus

    /** Its next episode would push the series past its storage limit. */
    data class OutOfSpace(val limitBytes: Long) : SeriesMonitorStatus
    data class Downloading(val episodeNumber: Int?, val fraction: Float) : SeriesMonitorStatus
    data class Waiting(val episodeNumber: Int?, val phase: SeriesMonitorActivity.Phase) : SeriesMonitorStatus

    /** Nothing is on its way; the next episode in scope airs then. */
    data class Next(val episode: UpcomingEpisode) : SeriesMonitorStatus
    data object UpToDate : SeriesMonitorStatus

    /** Nothing is on its way and the calendar hasn't loaded, so whether anything is due is unknown. */
    data object Monitoring : SeriesMonitorStatus
}

/** Whether the monitor's rule covers an episode of [season] that hasn't aired yet. */
internal fun seriesMonitorCovers(mode: SeriesMonitorMode, targetSeason: Int?, seasonNumbers: List<Int>, season: Int): Boolean =
    when (mode) {
        SeriesMonitorMode.All, SeriesMonitorMode.Future -> true
        SeriesMonitorMode.LatestSeason -> season >= (targetSeason ?: 0)
        SeriesMonitorMode.SpecificSeasons -> season in seasonNumbers
    }

/** The first episode the rule covers that is still to air and isn't already on this device or on its way. */
fun nextMonitoredEpisode(
    mode: SeriesMonitorMode,
    targetSeason: Int?,
    seasonNumbers: List<Int>,
    upcoming: List<UpcomingEpisode>,
    knownEpisodeIds: Set<String>,
    nowMs: Long,
): UpcomingEpisode? = upcoming
    .filter {
        it.airsAtMs > nowMs && it.contentId !in knownEpisodeIds &&
            seriesMonitorCovers(mode, targetSeason, seasonNumbers, it.seasonNumber)
    }
    .minWithOrNull(compareBy({ it.airsAtMs }, { it.seasonNumber }, { it.episodeNumber }))

/**
 * A paused monitor says so first. Otherwise a download held back by storage
 * outranks one in flight, which outranks one waiting, and only a series with
 * nothing on its way names its next air date. [upcoming] is null until the
 * calendar has loaded.
 */
fun SeriesMonitor.status(
    activity: List<SeriesMonitorActivity>,
    upcoming: List<UpcomingEpisode>?,
    knownEpisodeIds: Set<String>,
    nowMs: Long,
): SeriesMonitorStatus {
    if (!active) return SeriesMonitorStatus.Paused
    if (activity.any { it.phase == SeriesMonitorActivity.Phase.DeviceStorageLimit }) {
        return SeriesMonitorStatus.Waiting(null, SeriesMonitorActivity.Phase.DeviceStorageLimit)
    }
    if (activity.any { it.phase == SeriesMonitorActivity.Phase.SeriesStorageLimit }) {
        return SeriesMonitorStatus.OutOfSpace(maxStorageBytes)
    }
    val ordered = activity.sortedWith(compareBy({ it.seasonNumber ?: 0 }, { it.episodeNumber ?: 0 }))
    ordered.forEach { item ->
        (item.phase as? SeriesMonitorActivity.Phase.Downloading)?.let {
            return SeriesMonitorStatus.Downloading(item.episodeNumber, it.fraction)
        }
    }
    ordered.firstOrNull()?.let { return SeriesMonitorStatus.Waiting(it.episodeNumber, it.phase) }
    if (upcoming == null) return SeriesMonitorStatus.Monitoring
    return SeriesMonitorMode.fromWire(mode)
        ?.let { nextMonitoredEpisode(it, targetSeason, seasonNumbers, upcoming, knownEpisodeIds, nowMs) }
        ?.let { SeriesMonitorStatus.Next(it) }
        ?: SeriesMonitorStatus.UpToDate
}

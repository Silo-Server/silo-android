package org.siloserver.silo.android.ui.screens.downloads

import android.content.res.Resources
import android.icu.text.ListFormatter
import android.os.Build
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import org.siloserver.silo.android.ui.util.formatBytes
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.model.download.DownloadQuality
import org.siloserver.silo.model.download.SeriesMonitor
import org.siloserver.silo.model.download.SeriesMonitorActivity.Phase
import org.siloserver.silo.model.download.SeriesMonitorMode
import org.siloserver.silo.model.download.SeriesMonitorStatus

internal const val BYTES_PER_GB = 1_073_741_824L

/** What a monitor downloads: "Future episodes", "Last season · Season 3 on · 10 Mbps". */
internal fun Resources.monitorRule(monitor: SeriesMonitor): String {
    val rule = when (SeriesMonitorMode.fromWire(monitor.mode)) {
        SeriesMonitorMode.All -> getString(R.string.downloads_monitor_rule_all)
        SeriesMonitorMode.Future -> getString(R.string.downloads_monitor_rule_future)
        SeriesMonitorMode.LatestSeason -> monitor.targetSeason
            ?.let { getString(R.string.downloads_monitor_rule_lastSeasonFrom, LocaleFormat.integer(it)) }
            ?: getString(R.string.downloads_monitor_rule_lastSeason)
        SeriesMonitorMode.SpecificSeasons -> monitorSeasons(monitor.seasonNumbers)
        null -> return getString(R.string.downloads_monitor_rule_unknown)
    }
    val quality = monitor.quality?.let(DownloadQuality::fromWire)?.takeIf { it != DownloadQuality.Original } ?: return rule
    return "$rule · ${quality.label}"
}

/** "Season 4", "Seasons 2 and 3", "Seasons 1, 2, and 4". */
internal fun Resources.monitorSeasons(seasons: List<Int>): String {
    val sorted = seasons.distinct().sorted().map { LocaleFormat.integer(it) }
    return when (sorted.size) {
        0 -> getString(R.string.downloads_monitor_seasons_none)
        1 -> getString(R.string.downloads_monitor_seasons_single, sorted.single())
        else -> getString(R.string.downloads_monitor_seasons_list, listText(sorted))
    }
}

private fun listText(items: List<String>): String =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        ListFormatter.getInstance(LocaleFormat.interfaceLocale()).format(items)
    } else {
        items.joinToString(", ")
    }

/** One line for a list row: "Episode 6 on Thursday". */
internal fun Resources.monitorStatusLine(status: SeriesMonitorStatus): String = when (status) {
    SeriesMonitorStatus.Paused -> getString(R.string.downloads_monitor_status_paused)
    is SeriesMonitorStatus.OutOfSpace -> getString(R.string.downloads_monitor_status_outOfSpace, monitorLimit(status.limitBytes))
    is SeriesMonitorStatus.Downloading -> {
        val percent = LocaleFormat.integer((status.fraction * 100).toInt())
        status.episodeNumber?.let { getString(R.string.downloads_monitor_status_downloading, LocaleFormat.integer(it), percent) }
            ?: getString(R.string.downloads_monitor_status_downloadingUnnamed, percent)
    }
    is SeriesMonitorStatus.Waiting -> monitorWaitingLine(status)
    is SeriesMonitorStatus.Next -> monitorNextLine(status, NEXT_LINES)
    SeriesMonitorStatus.UpToDate -> getString(R.string.downloads_monitor_status_upToDate)
    SeriesMonitorStatus.Monitoring -> getString(R.string.downloads_monitor_status_monitoring)
}

/** The series page's line: "Episode 6 downloads Thursday". */
internal fun Resources.monitorHeadline(status: SeriesMonitorStatus): String = when (status) {
    SeriesMonitorStatus.Paused -> getString(R.string.downloads_monitor_headline_paused)
    is SeriesMonitorStatus.Next -> monitorNextLine(status, HEADLINES)
    else -> monitorStatusLine(status)
}

private fun Resources.monitorWaitingLine(status: SeriesMonitorStatus.Waiting): String {
    if (status.phase == Phase.DeviceStorageLimit) return getString(R.string.downloads_device_storageFull)
    val (named, unnamed) = when (status.phase) {
        Phase.WaitingForWifi -> R.string.downloads_monitor_waiting_wifi to R.string.downloads_monitor_waiting_unnamedWifi
        Phase.WaitingForConnection -> R.string.downloads_monitor_waiting_connection to R.string.downloads_monitor_waiting_unnamedConnection
        Phase.Preparing -> R.string.downloads_monitor_waiting_preparing to R.string.downloads_monitor_waiting_unnamedPreparing
        else -> R.string.downloads_monitor_waiting_next to R.string.downloads_monitor_waiting_unnamedNext
    }
    return status.episodeNumber?.let { getString(named, LocaleFormat.integer(it)) } ?: getString(unnamed)
}

/** The messages for one air date: a season premiere names its season, any other episode its number. */
private class NextLines(
    val seasonToday: Int, val seasonTomorrow: Int, val seasonOn: Int,
    val episodeToday: Int, val episodeTomorrow: Int, val episodeOn: Int,
)

private val NEXT_LINES = NextLines(
    R.string.downloads_monitor_next_seasonStartsToday, R.string.downloads_monitor_next_seasonStartsTomorrow,
    R.string.downloads_monitor_next_seasonStartsOn, R.string.downloads_monitor_next_episodeToday,
    R.string.downloads_monitor_next_episodeTomorrow, R.string.downloads_monitor_next_episodeOn,
)
private val HEADLINES = NextLines(
    R.string.downloads_monitor_headline_seasonToday, R.string.downloads_monitor_headline_seasonTomorrow,
    R.string.downloads_monitor_headline_seasonOn, R.string.downloads_monitor_headline_episodeToday,
    R.string.downloads_monitor_headline_episodeTomorrow, R.string.downloads_monitor_headline_episodeOn,
)

private fun Resources.monitorNextLine(status: SeriesMonitorStatus.Next, lines: NextLines): String {
    val premiere = status.episode.episodeNumber == 1
    val number = LocaleFormat.integer(if (premiere) status.episode.seasonNumber else status.episode.episodeNumber)
    return when (val day = monitorDay(status.episode.airsAtMs)) {
        MonitorDay.Today -> getString(if (premiere) lines.seasonToday else lines.episodeToday, number)
        MonitorDay.Tomorrow -> getString(if (premiere) lines.seasonTomorrow else lines.episodeTomorrow, number)
        is MonitorDay.On -> getString(if (premiere) lines.seasonOn else lines.episodeOn, number, day.date)
    }
}

internal sealed interface MonitorDay {
    data object Today : MonitorDay
    data object Tomorrow : MonitorDay

    /** A weekday within the week ("Thursday"), otherwise "Oct 15". */
    data class On(val date: String) : MonitorDay
}

internal fun monitorDay(atMs: Long, today: LocalDate = LocalDate.now(), zone: ZoneId = ZoneId.systemDefault()): MonitorDay {
    val date = Instant.ofEpochMilli(atMs).atZone(zone).toLocalDate()
    val days = ChronoUnit.DAYS.between(today, date)
    return when {
        days <= 0 -> MonitorDay.Today
        days == 1L -> MonitorDay.Tomorrow
        days < 7 -> MonitorDay.On(LocaleFormat.dateFormatter("EEEE", "EEEE").format(date))
        else -> MonitorDay.On(LocaleFormat.dateFormatter("MMMd", "MMM d").format(date))
    }
}

/** "10 GB" for the choices; a limit another client set can read "1.5 GB". */
internal fun Resources.monitorLimit(bytes: Long): String = when {
    bytes == 0L -> getString(R.string.downloads_seriesSheet_storageLimitNone)
    bytes % BYTES_PER_GB == 0L ->
        getString(R.string.detail_sizeGb, NumberFormat.getIntegerInstance(LocaleFormat.locale()).format(bytes / BYTES_PER_GB))
    else -> formatBytes(bytes)
}

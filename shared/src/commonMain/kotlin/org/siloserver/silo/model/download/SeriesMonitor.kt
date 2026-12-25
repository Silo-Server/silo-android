package org.siloserver.silo.model.download

/**
 * A series this device keeps downloaded, as the server stores it. [etag] is its
 * validator when it was last read; writes and syncs name it.
 */
data class SeriesMonitor(
    val id: String,
    val seriesId: String,
    /** A [SeriesMonitorMode] wire value; kept as sent, so one from a newer server survives. */
    val mode: String,
    val targetSeason: Int?,
    val seasonNumbers: List<Int>,
    /** Whether the device deletes its episodes once they are watched. The server only stores the choice. */
    val deleteWatched: Boolean,
    /** 0 means no limit. Enforced on the device. */
    val maxStorageBytes: Long,
    /** Null from a server whose monitors download originals only. */
    val quality: String?,
    val active: Boolean,
    val etag: String,
    /** Saved with the monitor so lists have a name offline; the server doesn't send it. */
    val seriesTitle: String? = null,
)

enum class SeriesMonitorMode(val wire: String) {
    All("all"),
    Future("future"),
    LatestSeason("latest_season"),

    /** Set by another client: it can be kept here, not chosen. */
    SpecificSeasons("specific_seasons");

    companion object {
        fun fromWire(value: String?): SeriesMonitorMode? = entries.firstOrNull { it.wire == value }
    }
}

/** What a new monitor starts with. [quality] is null for a server without `monitor_quality`. */
data class SeriesMonitorOptions(
    val mode: String,
    val deleteWatched: Boolean,
    val maxStorageBytes: Long,
    val quality: String?,
)

/** The fields an edit changes. A null field stays as the server has it. */
data class SeriesMonitorEdit(
    val mode: String? = null,
    val deleteWatched: Boolean? = null,
    val maxStorageBytes: Long? = null,
    val quality: String? = null,
    val active: Boolean? = null,
)

/**
 * The edit that turns this monitor into [wanted], or null when nothing changes.
 * An unchanged rule or quality is left out, because the server checks whatever
 * it receives and may no longer accept one it already stores.
 */
fun SeriesMonitor.editTo(wanted: SeriesMonitorOptions): SeriesMonitorEdit? = SeriesMonitorEdit(
    mode = wanted.mode.takeIf { it != mode },
    deleteWatched = wanted.deleteWatched.takeIf { it != deleteWatched },
    maxStorageBytes = wanted.maxStorageBytes.takeIf { it != maxStorageBytes },
    quality = wanted.quality?.takeIf { it != (quality ?: DownloadQuality.Original.wire) },
    active = true.takeIf { !active },
).takeIf { it != SeriesMonitorEdit() }

package org.siloserver.silo.android.ui.screens.detail

import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.download.DownloadAccess
import org.siloserver.silo.model.download.DownloadCapability
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadStatus
import org.siloserver.silo.model.download.statusEnum

/** Where a title's download is, as the page's Download control shows it. */
enum class DetailDownloadPhase { None, Preparing, Downloading, Paused, Downloaded, Failed }

data class DetailDownloadState(
    val isDownloaded: Boolean = false,
    val progress: Float? = null,
    val needsLocalRecovery: Boolean = false,
    val phase: DetailDownloadPhase = DetailDownloadPhase.None,
    /** The download this describes, whichever version of the title it holds. */
    val record: DownloadRecord? = null,
) {
    /** Saved on this device, on its way, or failed and waiting for a decision. */
    val hasDownload: Boolean get() = phase != DetailDownloadPhase.None
}

/** What the page's Download control does for this viewer. */
enum class DetailDownloadOffer {
    /** The server hasn't said yet: the control holds its place, dimmed. */
    Loading,
    Available,

    /** This account may not download: the control is dimmed, and a tap says why. */
    Restricted,
    Hidden,
}

/**
 * A title already on this device, or on its way there, keeps its working
 * control ([hasDownload]) whatever the server now allows.
 */
internal fun detailDownloadOffer(capability: DownloadCapability?, hasDownload: Boolean): DetailDownloadOffer = when {
    hasDownload -> DetailDownloadOffer.Available
    capability == null -> DetailDownloadOffer.Loading
    else -> when (capability.access) {
        DownloadAccess.Usable -> DetailDownloadOffer.Available
        DownloadAccess.Restricted -> DetailDownloadOffer.Restricted
        DownloadAccess.Hidden -> DetailDownloadOffer.Hidden
    }
}

/**
 * Whether the page may start a new download: only once the server has said
 * yes. A title that already has one keeps its control ([detailDownloadOffer]),
 * which is not a reason to start others.
 */
internal fun mayStartDownloads(capability: DownloadCapability?): Boolean = capability?.isUsable == true

internal enum class DetailDownloadTapAction {
    Start,
    Cancel,
    Ignore,
    ReplaceAndStart,
}

internal fun detailDownloadStateFor(
    version: FileVersion?,
    records: List<DownloadRecord>,
    hasLocalMedia: Boolean? = null,
): DetailDownloadState = detailDownloadStateForFile(version?.fileId, records, hasLocalMedia)

/**
 * Download state for a specific media file id — used for per-episode indicators
 * in the episode list (the episode's downloadable file), mirroring the movie /
 * audiobook path which keys off [FileVersion.fileId].
 */
internal fun detailDownloadStateForFile(
    fileId: Int?,
    records: List<DownloadRecord>,
    hasLocalMedia: Boolean? = null,
): DetailDownloadState =
    detailDownloadStateOf(fileId?.let { f -> records.firstOrNull { it.mediaFileId == f } }, hasLocalMedia)

/**
 * Download state for a movie or an episode. The server keeps one download per
 * title on a device, so this finds it whichever version the page shows. The
 * shown file comes first: an older app could save two, and saved the episodes
 * of a whole series under the series alone.
 */
internal fun detailDownloadStateForTitle(
    contentId: String,
    shownFileId: Int?,
    records: List<DownloadRecord>,
    hasLocalMedia: (fileId: Int) -> Boolean,
): DetailDownloadState {
    val record = records.firstOrNull { it.mediaFileId == shownFileId }
        ?: records.filter { it.titleId == contentId }.maxByOrNull { it.createdAt }
    return detailDownloadStateOf(record, record?.let { hasLocalMedia(it.mediaFileId) })
}

/**
 * The movie, book or episode this download is filed under. The server names an
 * episode beside its series; a row read from this device names the episode alone.
 */
internal val DownloadRecord.titleId: String
    get() = episodeId?.takeIf(String::isNotBlank) ?: contentId

private fun detailDownloadStateOf(record: DownloadRecord?, hasLocalMedia: Boolean?): DetailDownloadState {
    val status = record?.statusEnum()
    val progress = record
        ?.takeIf {
            // Preparing/Ready are the early transcode lifecycle states — treat
            // them as in-flight so the button shows progress (0%), not a fresh
            // "download" affordance that would re-POST (issue #20 GAP 1).
            status == DownloadStatus.Downloading ||
                status == DownloadStatus.Queued ||
                status == DownloadStatus.Preparing ||
                status == DownloadStatus.Ready ||
                status == DownloadStatus.Paused
        }
        ?.let { rec ->
            if (rec.fileSize > 0) {
                (rec.bytesSent.toFloat() / rec.fileSize.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
        }
    val isCompleted = status == DownloadStatus.Completed
    val isMissingLocal = isCompleted && hasLocalMedia == false
    return DetailDownloadState(
        isDownloaded = isCompleted && !isMissingLocal,
        progress = progress,
        needsLocalRecovery = isMissingLocal,
        phase = when {
            isMissingLocal -> DetailDownloadPhase.None
            isCompleted -> DetailDownloadPhase.Downloaded
            status == DownloadStatus.Failed -> DetailDownloadPhase.Failed
            status == DownloadStatus.Downloading -> DetailDownloadPhase.Downloading
            status == DownloadStatus.Paused -> DetailDownloadPhase.Paused
            progress != null -> DetailDownloadPhase.Preparing
            else -> DetailDownloadPhase.None
        },
        record = record,
    )
}

/**
 * True when every episode in [episodes] that has a file is saved on this device,
 * in any of its versions. A finished download whose file is gone doesn't count,
 * so the season can be downloaded again.
 */
internal fun isSeasonDownloaded(
    episodes: List<EpisodeListItem>,
    completedFileIds: Set<Int>,
    hasLocalMedia: (fileId: Int) -> Boolean,
): Boolean {
    val playable = episodes.filter { it.files.isNotEmpty() }
    return playable.isNotEmpty() && playable.all { episode ->
        episode.files.any { it.fileId in completedFileIds && hasLocalMedia(it.fileId) }
    }
}

internal fun detailDownloadTapAction(
    status: DownloadStatus?,
    forceRedownloadMissingLocal: Boolean,
): DetailDownloadTapAction = when (status) {
    // Preparing/Ready are in-flight (server building or ready-to-fetch), so a
    // tap cancels like Queued/Downloading rather than starting a duplicate. So
    // does one on a paused download, which holds part of the file.
    DownloadStatus.Preparing,
    DownloadStatus.Ready,
    DownloadStatus.Queued,
    DownloadStatus.Downloading,
    DownloadStatus.Paused,
    -> DetailDownloadTapAction.Cancel
    DownloadStatus.Completed -> {
        if (forceRedownloadMissingLocal) {
            DetailDownloadTapAction.ReplaceAndStart
        } else {
            DetailDownloadTapAction.Ignore
        }
    }
    else -> DetailDownloadTapAction.Start
}

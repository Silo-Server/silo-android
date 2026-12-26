package org.siloserver.silo.model.download

import org.siloserver.silo.model.catalog.VersionChapter
import org.siloserver.silo.model.catalog.LeafItemUserData
import kotlinx.serialization.Serializable

/**
 * Local-only on-disk record stored next to a downloaded media file at
 * `<filesDir>/downloads/<serverId>/<profileId>/<fileId>.record.json`.
 *
 * Unlike [DownloadRecord] (which is the wire shape — strictly mirrors the
 * server's `downloadResponse` struct and cannot grow new fields without
 * breaking the API contract), the sidecar is the client's full picture of
 * what's on disk: server state + the catalog metadata we need to render
 * the row offline. The whole reason it exists: without the catalog fields
 * stashed locally, an offline Downloads tab can show neither title nor
 * poster even when the bytes are sitting right there on disk.
 *
 * Written by [org.siloserver.silo.common.downloads.DownloadEnqueuer] at
 * download start and rewritten by [org.siloserver.silo.common.downloads.DownloadWorker]
 * on every status transition (downloading → completed / failed). Read by
 * [org.siloserver.silo.repository.DownloadsRepository] on init to seed the
 * in-memory cache before any server refresh, and by the player's offline
 * path to find the local file's contentId without a network round-trip.
 */
@Serializable
data class DownloadSidecar(
    val record: DownloadRecord,
    val title: String,
    val subtitle: String? = null,
    val posterUrl: String? = null,
    val posterThumbhash: String? = null,
    /** Null on older downloads; episode artwork is protected conservatively. */
    val posterIsEpisodeStill: Boolean? = null,
    /** What the profile had watched of it at [userDataReadAtMs], or when the download started. Any title, not only episodes. */
    val episodeUserData: LeafItemUserData? = null,
    /** When [episodeUserData] was last read from the server; null when it still is what the download started with. */
    val userDataReadAtMs: Long? = null,
    val year: Int? = null,
    val seriesTitle: String? = null,
    /** Stable parent series/show content id — the rename-safe grouping key for the
     *  tiered Downloads tab (TV/manga). Null for movies; books group by [author]. */
    val seriesContentId: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    /** Original server-provided basename for the downloaded file, when
     *  available. Downloads are stored using this name under a fileId-owned
     *  directory so local playback/reading sees the real format. */
    val fileName: String? = null,
    /** Server-provided container / extension hint for the downloaded file. */
    val container: String? = null,
    /** Android MediaStore / public file URI for the downloaded bytes. */
    val localUri: String? = null,
    /** Stable wire string of [org.siloserver.silo.model.download.DownloadMediaType]
     *  — drives Downloads-tab section + renderer choice. Default empty
     *  for back-compat with sidecars written before this field existed;
     *  those decode as [DownloadMediaType.Unknown] but the viewmodel can
     *  reclassify via `seriesTitle != null` heuristic when re-rendering. */
    val mediaType: String = "",
    /** Catalog overview/description, cached so the offline player can show an
     *  "About" section without a server round-trip. */
    val overview: String? = null,
    /** Audiobook author display string, for the offline player header. */
    val author: String? = null,
    /** Audiobook narrator display string, for the offline player header. */
    val narrator: String? = null,
    /** Total media duration (seconds), so the offline progress bar + chapter
     *  ticks render without the server detail. */
    val durationSeconds: Double? = null,
    /** Chapter spans, cached so the offline audiobook player can show the
     *  chapter list + chapter-aware progress. Empty/absent for non-chaptered
     *  media and for sidecars written before this field existed. */
    val chapters: List<VersionChapter>? = null,
    /** HTTP validator (strong ETag, else Last-Modified) captured at download start,
     *  used to send `If-Range` when resuming an interrupted transfer so a changed
     *  source file restarts cleanly instead of corrupting. Null/absent = none. */
    val resumeValidator: String? = null,
    /** Why a `failed` download failed: a stable code the app words when it shows
     *  it. Null for every other status and for failures saved before it existed. */
    val failureCode: String? = null,
    /** Audio tracks of the downloaded file and the subtitle sidecars saved beside
     *  it, captured from the offline manifest when the download completed. Null
     *  for downloads completed before this existed (legacy offline playback). */
    val offlineTracks: OfflineTrackInfo? = null,
    /** Absolute path of the item's own poster (an episode's image for episodes),
     *  saved from the offline manifest when the download completed. Null when
     *  none was saved, including downloads completed before this existed. */
    val offlinePosterPath: String? = null,
    /** Absolute path of the parent series poster saved with an episode download.
     *  Null for movies and for servers whose manifest does not list it. */
    val offlineSeriesPosterPath: String? = null,
    /** ThumbHash of the parent series poster, from the episode's offline manifest. */
    val seriesPosterThumbhash: String? = null,
    /** Wall-clock millis when the sidecar was last written. Diagnostic only;
     *  helps debug stale-file scenarios via `ls -la`. */
    val updatedAtMs: Long,
    /** When this copy was complete, by the server's clock. Null on older downloads, when the server didn't say the time, and when it was already watched by then. */
    val savedAtMs: Long? = null,
)

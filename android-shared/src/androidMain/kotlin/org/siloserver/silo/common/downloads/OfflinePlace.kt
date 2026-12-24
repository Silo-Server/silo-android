package org.siloserver.silo.common.downloads

import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.LeafItemUserData
import org.siloserver.silo.model.download.DownloadSidecar
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.port.LocalPlaybackProgress
import org.siloserver.silo.repository.port.UserItemStatePort

/**
 * Where a download goes on while the server gives no answer.
 *
 * [stored] is the server's last answer on this device: the title's cached
 * detail, or what Downloads read since ([fromDownloads]).
 */
class OfflinePlace(
    val stored: LeafItemUserData?,
    val fromDownloads: Boolean,
    /** This device's own place, when it is newer than [stored]. */
    val local: LocalPlaybackProgress?,
    /** When the server was last known to hold the place; 0 when never. */
    val knownAtMs: Long,
) {
    val positionSeconds: Double? get() = local?.positionSeconds ?: stored?.positionSeconds
}

suspend fun offlinePlace(
    contentId: String,
    sidecar: DownloadSidecar,
    cached: ItemDetail?,
    catalog: CatalogRepository,
    userItemState: UserItemStatePort,
): OfflinePlace {
    val cachedAtMs = if (cached == null) 0L else catalog.itemDetailCachedAtMs(contentId) ?: 0L
    // Without a read since, it is what the download started with, which any cached detail beats.
    val readAtMs = sidecar.userDataReadAtMs ?: 0L
    val fromDownloads = sidecar.episodeUserData != null && (cached?.userData == null || readAtMs > cachedAtMs)
    val storedAtMs = if (fromDownloads) readAtMs else cachedAtMs
    val local = userItemState.localPositionForContent(contentId)
    return OfflinePlace(
        stored = if (fromDownloads) sidecar.episodeUserData else cached?.userData,
        fromDownloads = fromDownloads,
        // An answer read right after playing can still miss the place that was on its way.
        local = local?.takeIf { !it.acknowledged || it.sampledAtMs + SEND_TIME_MS > storedAtMs },
        knownAtMs = maxOf(storedAtMs, local?.takeIf { it.acknowledged }?.sampledAtMs ?: 0L),
    )
}

private const val SEND_TIME_MS = 60_000L

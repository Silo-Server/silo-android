package org.siloserver.silo.playback

import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.LeafItemUserData
import org.siloserver.silo.model.catalog.PlaybackEdition
import org.siloserver.silo.model.catalog.PlaybackVariant
import org.siloserver.silo.model.catalog.playbackEditions
import org.siloserver.silo.model.settings.QualityPresets
import kotlin.math.abs

/**
 * The file a detail page shows, and that its Play and Download use. Edition is
 * the cut; Version Auto picks a file within it and never changes it. Web,
 * Apple and Roku follow the same rule, so every client picks the same file.
 *
 * - [pinnedFileId], an explicit Version pick, wins. Picking an edition clears
 *   it, so it is normally inside the current edition.
 * - The edition is [editionId] (the viewer's pick), else the one last played
 *   ([lastEditionKey], where a present "" names the unnamed edition, then the
 *   edition of [lastFileId]), else the first edition in server order
 *   (`playback_variants`, falling back to `versions`).
 * - Auto is the first file in server order within the edition's first-part
 *   files at or below [preferredQuality], else the closest file above it, else
 *   a file of unknown resolution. History picks only the edition, with one
 *   exception: while the item is [inProgress], a later part of a multi-part
 *   item the viewer stopped in, so Resume continues that part. Without a
 *   resume point Auto is part 1, so a rewatch starts at the beginning.
 */
fun selectDetailPlaybackVersion(
    versions: List<FileVersion>,
    variants: List<PlaybackVariant>,
    pinnedFileId: Int?,
    editionId: String?,
    lastFileId: Int?,
    lastEditionKey: String?,
    inProgress: Boolean,
    preferredQuality: String?,
): FileVersion? {
    if (versions.isEmpty()) return null
    versions.firstOrNull { it.fileId == pinnedFileId }?.let { return it }
    val cap = qualityCap(preferredQuality)
    val editions = playbackEditions(versions, variants)
    if (editions.isEmpty()) return autoFile(versions.firstParts(versions), cap)
    val edition = editionId?.let { id -> editions.firstOrNull { it.id == id } }
        ?: lastPlayedEdition(editions, lastFileId, lastEditionKey)
        ?: editions.first()
    val lastFile = versions.firstOrNull { it.fileId == lastFileId }
    if (inProgress && lastFile != null && lastFile.fileId in edition.fileIds &&
        firstPlaybackPart(versions, lastFile).fileId != lastFile.fileId
    ) {
        return lastFile
    }
    return edition.autoFile(cap)
}

/**
 * Whether the item has a resume point: a saved position above 0. The played
 * flag is ignored, because the server resets the position to 0 when a title
 * finishes and keeps played set during a rewatch.
 */
val LeafItemUserData?.hasResumePoint: Boolean
    get() = (this?.positionSeconds ?: 0.0) > 0.0

/** The file Version Auto picks in this edition, which picking the edition keeps. */
fun PlaybackEdition.autoVersion(preferredQuality: String?): FileVersion = autoFile(qualityCap(preferredQuality))

private fun PlaybackEdition.autoFile(cap: Int?): FileVersion = autoFile(versions.firstParts(versions), cap)

/** Auto starts a multi-part item at its first part; later parts are reached by playing on. */
private fun List<FileVersion>.firstParts(all: List<FileVersion>): List<FileVersion> =
    filter { firstPlaybackPart(all, it).fileId == it.fileId }.ifEmpty { this }

/**
 * The file id Play sends for a detail page's [displayed] version, so Play
 * starts the file the page shows. A pin, or a file whose tracks were picked,
 * is always sent. An Auto file is sent unless it is the last-played file: the
 * player picks that one itself and keeps a start from the beginning on a
 * multi-part item's first part.
 */
fun detailPlaybackFileId(
    displayed: FileVersion?,
    pinned: Boolean,
    tracksPicked: Boolean,
    lastFileId: Int?,
): Int? = displayed?.fileId?.takeIf { pinned || tracksPicked || it != lastFileId }

/**
 * [detailPlaybackFileId] for a start from the beginning: unless a version is
 * [pinned], a later part of a multi-part item gives way to the first one. The
 * displayed file is the part the viewer stopped in, and a track pick sends it.
 */
fun detailStartOverFileId(
    versions: List<FileVersion>,
    displayed: FileVersion?,
    pinned: Boolean,
    tracksPicked: Boolean,
    lastFileId: Int?,
): Int? {
    val fileId = detailPlaybackFileId(displayed, pinned, tracksPicked, lastFileId)
    if (pinned || fileId == null || displayed == null) return fileId
    return firstPlaybackPart(versions, displayed).fileId
}

/**
 * How far apart two versions' lengths can be for either to fill the same slot
 * of a channel. The server allows the same difference.
 */
const val SLOT_LENGTH_TOLERANCE_SECONDS = 5.0

/**
 * The file a channel starts for the program on air: Version Auto within the
 * edition of the file its schedule was built from, among the versions as long
 * as that file. A longer or shorter one is left for the server to fall back
 * to. Null when the title no longer lists the scheduled file.
 */
fun selectChannelVersion(
    scheduledFileId: Int,
    versions: List<FileVersion>,
    variants: List<PlaybackVariant>,
    preferredQuality: String?,
): FileVersion? {
    val scheduled = versions.firstOrNull { it.fileId == scheduledFileId } ?: return null
    val edition = playbackEditions(versions, variants).firstOrNull { scheduledFileId in it.fileIds }
    val sameLength = edition?.versions.orEmpty().filter {
        scheduled.duration > 0 && it.duration > 0 && (it.presentationPartTotal ?: 0) <= 1 &&
            abs(it.duration - scheduled.duration) <= SLOT_LENGTH_TOLERANCE_SECONDS
    }
    return if (sameLength.isEmpty()) scheduled else autoFile(sameLength, qualityCap(preferredQuality))
}

/** Whether every version is 4K or larger. */
fun List<FileVersion>.areOnly4K(): Boolean =
    isNotEmpty() && all { resolutionRank(it.resolution) >= resolutionRank("2160p") }

/** The last-played edition: [lastEditionKey] when it names one, else the edition of [lastFileId]. */
private fun lastPlayedEdition(
    editions: List<PlaybackEdition>,
    lastFileId: Int?,
    lastEditionKey: String?,
): PlaybackEdition? {
    lastEditionKey?.trim()?.let { key -> editions.firstOrNull { it.id == key } }?.let { return it }
    return lastFileId?.let { id -> editions.firstOrNull { id in it.fileIds } }
}

/**
 * Version Auto within one edition's first-part [candidates]: preserves server
 * order and applies only [cap] (null is no cap) — first known-resolution file
 * at or below [cap], else the first file of the closest known resolution above
 * it. A file of unknown resolution is picked only when no file's resolution is
 * known.
 */
private fun autoFile(candidates: List<FileVersion>, cap: Int?): FileVersion {
    val known = candidates.filter { resolutionRank(it.resolution) > 0 }
    if (known.isEmpty()) return candidates.first()
    if (cap == null) return known.first()
    known.firstOrNull { resolutionRank(it.resolution) <= cap }?.let { return it }
    val closest = known.minOf { resolutionRank(it.resolution) }
    return known.first { resolutionRank(it.resolution) == closest }
}

/** The resolution [preferredQuality] caps Auto at, or null for no cap (Auto, Original, or no resolution). */
private fun qualityCap(preferredQuality: String?): Int? =
    resolutionRank(QualityPresets.normalizeResolution(preferredQuality)).takeIf { it > 0 }

/** The server's resolution rank (`access` quality order), with the 4K and 8K aliases; 0 is unknown. */
private fun resolutionRank(value: String?): Int = when (value?.trim()?.lowercase()) {
    "480p" -> 1
    "720p" -> 2
    "1080p" -> 3
    "2160p", "4k" -> 4
    "4320p", "8k" -> 5
    else -> 0
}

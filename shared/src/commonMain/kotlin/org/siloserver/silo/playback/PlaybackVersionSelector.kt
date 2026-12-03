package org.siloserver.silo.playback

import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.PlaybackVariant
import org.siloserver.silo.model.catalog.playbackEditions
import org.siloserver.silo.model.playback.PLAYBACK_QUALITY_AUTO
import org.siloserver.silo.model.playback.videoQualityPreference

/**
 * Selects the file for a direct playback start (Continue Watching, Up Next, or
 * a start without a detail-page pin): [lastFileId] when still listed, else the
 * first file in server order (the server's recommended edition in [variants]
 * when present, otherwise [versions]) that satisfies the local
 * [preferredQuality] cap.
 */
fun selectPlaybackVersion(
    versions: List<FileVersion>,
    lastFileId: Int?,
    preferredQuality: String?,
    variants: List<PlaybackVariant> = emptyList(),
): FileVersion {
    require(versions.isNotEmpty()) { "versions must not be empty" }

    if (lastFileId != null) {
        versions.firstOrNull { it.fileId == lastFileId }?.let { return it }
    }

    val candidates = if (variants.isNotEmpty()) {
        playbackEditions(versions, variants).firstOrNull()?.versions?.takeIf { it.isNotEmpty() } ?: versions
    } else {
        versions
    }

    val target = videoQualityPreference(preferredQuality) ?: PLAYBACK_QUALITY_AUTO
    if (target == PLAYBACK_QUALITY_AUTO) {
        return candidates.first()
    }

    val preferredRank = playbackResolutionRank(target)
    if (preferredRank <= 0) {
        return candidates.first()
    }
    val known = candidates.filter { playbackResolutionRank(it.resolution) > 0 }
    if (known.isEmpty()) return candidates.first()
    known.firstOrNull { playbackResolutionRank(it.resolution) <= preferredRank }?.let { return it }
    val closest = known.minOf { playbackResolutionRank(it.resolution) }
    return known.first { playbackResolutionRank(it.resolution) == closest }
}

fun playbackResolutionRank(value: String?): Int {
    val normalized = value?.trim()?.lowercase().orEmpty()
    val numericHeight = RESOLUTION_HEIGHT_REGEX
        .find(normalized)
        ?.groupValues
        ?.getOrNull(1)
        ?.toIntOrNull()
    return when {
        numericHeight != null -> numericHeight
        normalized.contains("4320") || normalized.contains("8k") -> 4320
        normalized.contains("2160") || normalized.contains("4k") || normalized.contains("uhd") -> 2160
        normalized.contains("1440") || normalized.contains("qhd") -> 1440
        normalized.contains("1080") || normalized.contains("fhd") -> 1080
        normalized.contains("720") || normalized.contains("hd") -> 720
        normalized.contains("576") -> 576
        normalized.contains("480") || normalized.contains("sd") -> 480
        else -> 0
    }
}

private val RESOLUTION_HEIGHT_REGEX = Regex("""\b(\d{3,4})(?:p|i)?\b""")

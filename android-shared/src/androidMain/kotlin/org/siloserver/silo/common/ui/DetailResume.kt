package org.siloserver.silo.common.ui

import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.LeafItemUserData
import org.siloserver.silo.model.catalog.normalizedEditionKey

/** A rewatch can have a saved position even when the played flag is still set. */
fun eligibleResumePosition(positionSeconds: Double?, durationSeconds: Double?): Double? {
    val position = positionSeconds?.takeIf { it.isFinite() && it > 30.0 } ?: return null
    return position.takeUnless { isAtPlaybackEnd(it, durationSeconds) }
}

/** The last five seconds count as the end: nothing is left to resume. False while the duration is unknown. */
fun isAtPlaybackEnd(positionSeconds: Double, durationSeconds: Double?): Boolean {
    val duration = durationSeconds?.takeIf { it.isFinite() && it > 0.0 } ?: return false
    return positionSeconds >= duration - 5.0
}

/**
 * Encodes of the same cut share progress. Prefer the actual last file, then
 * the saved edition key when that file belongs to another library. Without
 * either clue, keep the saved point until we know the editions differ.
 */
fun savedPositionMatchesEdition(
    userData: LeafItemUserData?,
    shown: FileVersion?,
    versions: List<FileVersion>,
): Boolean {
    if (shown == null || userData == null) return true
    val last = userData.lastFileId?.let { id -> versions.firstOrNull { it.fileId == id } }
    // Each part has its own clock, even within one edition.
    if (last != null && last.fileId != shown.fileId) {
        if ((last.presentationPartIndex ?: 1) != (shown.presentationPartIndex ?: 1)) return false
        val multipart = listOf(last, shown).any {
            (it.presentationPartTotal ?: 1) > 1 || (it.presentationPartIndex ?: 1) > 1
        }
        if (multipart && last.presentationGroupKey != shown.presentationGroupKey) return false
    }
    val savedKey = if (last != null) last.editionKey else userData.lastEditionKey ?: return true
    return normalizedEditionKey(savedKey) == normalizedEditionKey(shown.editionKey)
}

fun detailResumePosition(
    userData: LeafItemUserData?,
    shown: FileVersion? = null,
    versions: List<FileVersion> = emptyList(),
): Double? = eligibleResumePosition(userData?.positionSeconds, userData?.durationSeconds)
    ?.takeIf { savedPositionMatchesEdition(userData, shown, versions) }

/** An unknown duration still allows Resume, but gives us no fraction to shade. */
fun resumeFraction(positionSeconds: Double?, durationSeconds: Double?): Float? {
    val position = positionSeconds?.takeIf { it.isFinite() && it > 0.0 } ?: return null
    val duration = durationSeconds?.takeIf { it.isFinite() && it > 0.0 } ?: return null
    return (position / duration).coerceAtMost(1.0).toFloat()
}

package org.siloserver.silo.android.ui.screens.player

import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.catalog.SubtitleTrack
import org.siloserver.silo.model.playback.AutoSubtitleCandidate
import org.siloserver.silo.model.playback.AutoSubtitleContext
import org.siloserver.silo.model.playback.AutoSubtitleResolution
import org.siloserver.silo.model.playback.SubtitleTrackSignature
import org.siloserver.silo.model.playback.combinedSubtitleSelectionIndexes
import org.siloserver.silo.model.playback.resolveAutoSubtitle
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.model.playback.toAutoSubtitleCandidate
import org.siloserver.silo.model.playback.playsAs
import org.siloserver.silo.playback.canonicalSubtitleLanguage
import org.siloserver.silo.playback.hasPositiveSubtitleDiscriminator
import org.siloserver.silo.playback.matchesSubtitleMediaIdentity
import org.siloserver.silo.playback.playbackSubtitleIdentity
import org.siloserver.silo.playback.resolveDownloadedSubtitlePreferenceOrdinal
import org.siloserver.silo.playback.subtitleLabelIndicatesHearingImpaired
import org.siloserver.silo.playback.subtitleMediaIdentityOrNull

internal sealed class MobileSubtitleAutoSelection {
    data object NoChange : MobileSubtitleAutoSelection()
    data object Disable : MobileSubtitleAutoSelection()
    data class Select(val ordinal: Int) : MobileSubtitleAutoSelection()
}

internal fun mobileSubtitleIdentity(subtitle: PlayerSubtitleInfo): SubtitleIdentity =
    playbackSubtitleIdentity(subtitle)

internal fun resolveMobileSubtitleOrdinal(
    identity: SubtitleIdentity,
    subtitles: List<PlayerSubtitleInfo>,
): Int? {
    if (identity == SubtitleIdentity.Off) return -1
    if (identity is SubtitleIdentity.Downloaded) {
        return resolveDownloadedSubtitlePreferenceOrdinal(identity, subtitles)
    }

    val exactMatches = subtitles.indices.filter { index ->
        val row = subtitles[index]
        when (identity) {
            SubtitleIdentity.Off -> false
            is SubtitleIdentity.ServerSidecar -> {
                val media = identity.media
                media == null &&
                    row.index == identity.serverIndex &&
                    mobileSubtitleIdentity(row) is SubtitleIdentity.ServerSidecar
            }
            is SubtitleIdentity.ServerBurnIn -> {
                val media = identity.media
                media == null &&
                    row.index == identity.serverIndex &&
                    mobileSubtitleIdentity(row) is SubtitleIdentity.ServerBurnIn
            }
            is SubtitleIdentity.Embedded -> {
                val rowIdentity = mobileSubtitleIdentity(row)
                identity.media.trackId != null &&
                    rowIdentity is SubtitleIdentity.Embedded &&
                    rowIdentity.media.matchesSubtitleMediaIdentity(identity.media)
            }
            is SubtitleIdentity.Downloaded -> {
                val rowIdentity = mobileSubtitleIdentity(row)
                row.downloadId == identity.downloadId &&
                    rowIdentity is SubtitleIdentity.Downloaded &&
                    rowIdentity.media.matchesSubtitleMediaIdentity(identity.media)
            }
            is SubtitleIdentity.LocalMedia3 -> {
                val rowIdentity = mobileSubtitleIdentity(row)
                identity.media.trackId != null &&
                    rowIdentity is SubtitleIdentity.LocalMedia3 &&
                    rowIdentity.media.matchesSubtitleMediaIdentity(identity.media)
            }
        }
    }
    if (exactMatches.size == 1) return exactMatches.single()
    if (exactMatches.size > 1) return null
    // A sidecar pick the server can only burn in commits as burn-in of that
    // same server track; the row the viewer picked is still the sidecar row.
    if (identity is SubtitleIdentity.ServerBurnIn) {
        subtitles.indices.singleOrNull { index ->
            mobileSubtitleIdentity(subtitles[index]).playsAs(identity)
        }?.let { return it }
    }

    val targetMedia = identity.subtitleMediaIdentityOrNull() ?: return null
    if (!targetMedia.hasPositiveSubtitleDiscriminator()) return null
    val typedMatches = subtitles.indices.filter { index ->
        val rowIdentity = mobileSubtitleIdentity(subtitles[index])
        val rowMedia = rowIdentity.subtitleMediaIdentityOrNull() ?: return@filter false
        // A saved burn-in of a sidecar pick (deliveredAs) still names that
        // sidecar row when the row has moved to another index.
        val compatibleKind = identity::class == rowIdentity::class ||
            identity is SubtitleIdentity.ServerBurnIn && rowIdentity is SubtitleIdentity.ServerSidecar
        compatibleKind && rowMedia.matchesSubtitleMediaIdentity(targetMedia)
    }
    return typedMatches.singleOrNull()
}

/**
 * The phone's Auto pick, made by the shared [resolveAutoSubtitle] — the same
 * rule the TV player and the detail page apply, so the two apps start the same
 * file on the same track. In particular "Show forced subtitles" never lets a
 * forced track outrank the full-dialogue track when subtitles are wanted
 * (product owner call, 2026-08-16); the phone used to let a forced text track
 * jump the queue.
 *
 * [trackSignature] is the series choice saved on the server: the track it
 * describes is picked outright, else it breaks ties within the language.
 * Candidates keep the phone's own SDH reading (label, source and URL).
 */
internal fun resolveMobileAutoSubtitleSelection(
    audioTracks: List<AudioTrack>,
    selectedAudioIndex: Int,
    subtitles: List<PlayerSubtitleInfo>,
    preferredLanguage: String?,
    subtitleMode: String?,
    showForcedSubtitles: Boolean,
    trackSignature: SubtitleTrackSignature? = null,
    fallbackLanguage: String? = null,
): MobileSubtitleAutoSelection {
    if (subtitles.isEmpty()) return MobileSubtitleAutoSelection.NoChange
    // An ORDINAL into audioTracks: audio carries no index on the wire.
    val audioLanguage = audioTracks.getOrNull(selectedAudioIndex)?.language
    val resolution = resolveAutoSubtitle(
        candidates = subtitles.mapIndexed { ordinal, subtitle ->
            subtitle.toMobileAutoSubtitleCandidate().copy(selectionIndex = ordinal)
        },
        context = AutoSubtitleContext(
            preferredLanguage = preferredLanguage,
            mode = subtitleMode,
            showForced = showForcedSubtitles,
            audioLanguage = audioLanguage,
            trackSignature = trackSignature,
            fallbackLanguage = fallbackLanguage,
        ),
    )
    return when (resolution) {
        AutoSubtitleResolution.NoChange -> MobileSubtitleAutoSelection.NoChange
        AutoSubtitleResolution.Disable -> MobileSubtitleAutoSelection.Disable
        is AutoSubtitleResolution.Select -> MobileSubtitleAutoSelection.Select(resolution.candidate.selectionIndex)
    }
}

/**
 * The server's number for the subtitle at [position] in a version's list. The
 * list holds embedded tracks first, while the server counts external ones
 * first. Off (-1) and rows past the list keep their number.
 */
internal fun List<SubtitleTrack>.serverSubtitleIndex(position: Int): Int =
    combinedSubtitleSelectionIndexes(this).getOrNull(position) ?: position

/** The reverse of [serverSubtitleIndex]. */
internal fun List<SubtitleTrack>.catalogSubtitlePosition(serverIndex: Int): Int =
    combinedSubtitleSelectionIndexes(this).indexOf(serverIndex).takeIf { it >= 0 } ?: serverIndex

/**
 * Finds the subtitle picked on the title page, a position in the catalog
 * `FileVersion.subtitleTracks` list, among the [mountedSubtitles] the player
 * selects from. The server's number names it. A title alone doesn't: the
 * server titles every untitled SRT track "SUBRIP". Where the row with that
 * number is plainly another track, the pick is matched by its language, flags
 * and title instead. Null leaves the choice to persisted or auto selection.
 */
internal fun resolveInitialMobileSubtitleOrdinal(
    requestedOrdinal: Int,
    catalogTracks: List<SubtitleTrack>,
    mountedSubtitles: List<PlayerSubtitleInfo>,
): Int? {
    if (requestedOrdinal == -1) return -1
    val serverIndex = catalogTracks.serverSubtitleIndex(requestedOrdinal)
    val numbered = mountedSubtitles.indexOfFirst { it.index == serverIndex }.takeIf { it >= 0 }
    val requested = catalogTracks.getOrNull(requestedOrdinal) ?: return numbered
    if (numbered != null && !mountedSubtitles[numbered].contradicts(requested)) return numbered

    val sameKind = mountedSubtitles.indices.filter { mountedSubtitles[it].hasLanguageAndFlagsOf(requested) }
    return sameKind.firstOrNull { mountedSubtitles[it].hasTitleOf(requested) }
        ?: sameKind.firstOrNull { mountedSubtitles[it].hasLanguageAndCodecOf(requested) }
}

/** What a row leaves out, as embedded bitmap rows do, contradicts nothing. */
private fun PlayerSubtitleInfo.contradicts(track: SubtitleTrack): Boolean {
    val mountedLanguage = canonicalSubtitleLanguage(language)
    val trackLanguage = canonicalSubtitleLanguage(track.language)
    val otherLanguage = mountedLanguage != null && trackLanguage != null && mountedLanguage != trackLanguage
    val otherForcedFlag = forced != null && forced != track.forced
    return otherLanguage || otherForcedFlag
}

private fun PlayerSubtitleInfo.hasLanguageAndFlagsOf(track: SubtitleTrack): Boolean =
    canonicalSubtitleLanguage(language) == canonicalSubtitleLanguage(track.language) &&
        (forced == true) == track.forced &&
        isEffectivelyHearingImpaired() ==
        (track.hearingImpaired || subtitleLabelIndicatesHearingImpaired(track.title))

private fun PlayerSubtitleInfo.hasTitleOf(track: SubtitleTrack): Boolean {
    val title = track.title?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    return label?.trim().equals(title, ignoreCase = true)
}

private fun PlayerSubtitleInfo.hasLanguageAndCodecOf(track: SubtitleTrack): Boolean {
    if (canonicalSubtitleLanguage(track.language) == null) return false
    val targetCodec = normalizedSubtitleCodec(track.codec)
    val mountedCodec = normalizedSubtitleCodec(codec ?: subtitleCodecFromUrl(url))
    return targetCodec == null || mountedCodec == null || targetCodec == mountedCodec
}

private fun normalizedSubtitleCodec(codecOrMime: String?): String? {
    val normalized = codecOrMime
        ?.trim()
        ?.takeIf { it.isNotBlank() }
        ?.filter { it.isLetterOrDigit() }
        ?.lowercase()
        ?: return null
    return when {
        normalized == "ass" || normalized == "ssa" || normalized.contains("xssa") -> "ssa"
        normalized == "srt" || normalized.contains("subrip") -> "srt"
        normalized == "vtt" || normalized == "textvtt" || normalized.contains("webvtt") -> "vtt"
        normalized.contains("pgs") -> "pgs"
        normalized.contains("dvd") || normalized.contains("vobsub") -> "vobsub"
        normalized.contains("dvbsub") -> "dvbsub"
        else -> normalized
    }
}

/**
 * The phone's SDH predicate reads the server's flag, then the runtime label,
 * source and URL rather than the catalog title, so it replaces the shared
 * title check.
 */
internal fun PlayerSubtitleInfo.toMobileAutoSubtitleCandidate(): AutoSubtitleCandidate =
    toAutoSubtitleCandidate().copy(title = label, hearingImpaired = isEffectivelyHearingImpaired())

private fun PlayerSubtitleInfo.isEffectivelyHearingImpaired(): Boolean =
    hearingImpaired == true ||
        subtitleLabelIndicatesHearingImpaired(label) ||
        subtitleLabelIndicatesHearingImpaired(source) ||
        subtitleLabelIndicatesHearingImpaired(url)

private fun subtitleCodecFromUrl(url: String?): String? =
    url
        ?.substringBefore('?')
        ?.substringBefore('#')
        ?.substringAfterLast('.', missingDelimiterValue = "")
        ?.takeIf { it.isNotBlank() }

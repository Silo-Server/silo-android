package org.siloserver.silo.player

import java.text.Collator
import java.util.Locale
import org.siloserver.silo.model.catalog.SubtitleTrack
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.playback.canonicalSubtitleLanguage
import org.siloserver.silo.playback.subtitleLabelIndicatesHearingImpaired

/** What [subtitleDisplayOrder] ranks a track by. */
data class SubtitleOrderTraits(
    val language: String?,
    val codec: String?,
    val forced: Boolean,
    val hearingImpaired: Boolean,
    val isDefault: Boolean,
)

/** SDH counts from the server's flag or the track's own title. */
fun SubtitleTrack.orderTraits(): SubtitleOrderTraits = SubtitleOrderTraits(
    language = language,
    codec = codec,
    forced = forced,
    hearingImpaired = hearingImpaired || subtitleLabelIndicatesHearingImpaired(title),
    isDefault = isDefault,
)

/** [orderTraits] for a track of the player's own list. */
fun PlayerSubtitleInfo.orderTraits(): SubtitleOrderTraits = SubtitleOrderTraits(
    language = language,
    codec = codec,
    forced = forced == true,
    hearingImpaired = hearingImpaired == true || subtitleLabelIndicatesHearingImpaired(catalogLabel ?: label),
    isDefault = isDefault == true,
)

/**
 * The order a subtitle list shows [tracks] in, as positions into [tracks]:
 * the language group of [preferredLanguage] first, then the other languages
 * by their name in [languageLocale], then tracks without a language. Within a
 * language, text formats lead bitmap ones, then full dialogue leads forced
 * and SDH, then the file's default leads. Ties keep the order of [tracks].
 *
 * Display only, matching Apple's `SubtitleDisplayOrder`: a row keeps the
 * identity of its position in [tracks], so selection never changes.
 */
fun subtitleDisplayOrder(
    tracks: List<SubtitleOrderTraits>,
    preferredLanguage: String?,
    languageLocale: Locale,
): List<Int> {
    if (tracks.size < 2) return tracks.indices.toList()
    val languages = tracks.map { canonicalSubtitleLanguage(it.language) }
    val preferred = canonicalSubtitleLanguage(preferredLanguage)
    val names = languages.filterNotNull().distinct()
        .associateWith { trackLanguageDisplayName(it, languageLocale) ?: it }
    val collator = Collator.getInstance(languageLocale)
    val groupRanks = names.keys
        .sortedWith(
            compareBy<String> { it != preferred }
                .thenBy(collator) { names.getValue(it) }
                .thenBy { it },
        )
        .withIndex()
        .associate { (rank, language) -> language to rank }
    return tracks.indices.sortedWith(
        compareBy<Int>(
            { groupRanks[languages[it]] ?: groupRanks.size },
            { subtitleFormatRank(tracks[it].codec) },
            { subtitleVariantRank(tracks[it]) },
            { !tracks[it].isDefault },
        ),
    )
}

private fun subtitleVariantRank(track: SubtitleOrderTraits): Int = when {
    track.hearingImpaired -> 2
    track.forced -> 1
    else -> 0
}

private fun subtitleFormatRank(codec: String?): Int {
    val value = codec?.lowercase(Locale.US)?.takeIf { it.isNotBlank() } ?: return 7
    return when {
        value == "srt" || value.contains("subrip") -> 0
        value.contains("ass") -> 1
        value.contains("ssa") -> 2
        value.contains("vtt") -> 3
        value.contains("mov_text") || value.contains("movtext") || value.contains("tx3g") -> 4
        value == "sup" || value.contains("pgs") || value.contains("hdmv") -> 5
        value.contains("dvd") || value.contains("vobsub") || value.contains("dvb") -> 6
        else -> 7
    }
}

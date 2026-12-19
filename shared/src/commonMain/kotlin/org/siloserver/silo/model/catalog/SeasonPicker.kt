package org.siloserver.silo.model.catalog

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A season of a series that no library has a file for
 * (`listCatalogItemUnavailableSeasons`): missing once an episode has aired,
 * upcoming while every dated episode airs today or later.
 */
@Serializable
data class UnavailableSeason(
    @SerialName("content_id") val contentId: String,
    @SerialName("season_number") val seasonNumber: Int,
    val title: String? = null,
    @SerialName("poster_url") val posterUrl: String? = null,
    @SerialName("poster_thumbhash") val posterThumbhash: String? = null,
    val state: String = "",
    @SerialName("first_air_date") val firstAirDate: String? = null,
    @SerialName("last_air_date") val lastAirDate: String? = null,
    @SerialName("aired_episode_count") val airedEpisodeCount: Int = 0,
    @SerialName("upcoming_episode_count") val upcomingEpisodeCount: Int = 0,
) {
    val isUpcoming: Boolean get() = state == "upcoming"
    val isMissing: Boolean get() = state == "missing"

    /**
     * The season as the page's season reads take it: its content id works
     * with the episode, gap and request-state reads, and it has no episodes.
     */
    fun toSeason(): Season = Season(
        contentId = contentId,
        seasonNumber = seasonNumber,
        title = title,
        airDate = firstAirDate,
        posterUrl = posterUrl,
        posterThumbhash = posterThumbhash,
    )
}

/** Consecutive missing seasons shown as one season picker entry until unfolded. */
data class MissingSeasonRun(val seasons: List<UnavailableSeason>) {
    /** Keyed by its first season, so its unfold state survives reloads. */
    val key: String get() = "season-run:${first.contentId}"
    val first: UnavailableSeason get() = seasons.first()
    val last: UnavailableSeason get() = seasons.last()
}

/** One entry of a series' season picker. */
sealed interface SeasonPickerEntry {
    val key: String

    /** A season the library has. */
    data class Library(val season: Season) : SeasonPickerEntry {
        override val key: String get() = season.contentId
    }

    /** A single missing or upcoming season. */
    data class Unavailable(val season: UnavailableSeason) : SeasonPickerEntry {
        override val key: String get() = season.contentId
    }

    /** A folded run of missing seasons. */
    data class Run(val run: MissingSeasonRun) : SeasonPickerEntry {
        override val key: String get() = run.key
    }

    /**
     * The entry at either end of an unfolded run that folds it back. The
     * first takes the run's own key, so focus and scroll hold as it unfolds.
     */
    data class Fold(val run: MissingSeasonRun, val atEnd: Boolean) : SeasonPickerEntry {
        override val key: String get() = if (atEnd) run.key + ":end" else run.key
    }
}

/**
 * The season picker of a series page: the library's seasons with the ones it
 * has none of. Matches the web's `buildSeasonPickerEntries`.
 */
object SeasonPicker {
    /**
     * The number of seasons a series page shows ("2 Seasons"): the
     * library's numbered seasons, never its missing or upcoming ones. Until
     * the library's seasons are read, the server's [serverCount] stands.
     * Null when there is none to show.
     */
    fun seasonCount(library: List<Season>, serverCount: Int?): Int? {
        val count = if (library.isEmpty()) serverCount else library.count { !it.isSpecialsForDisplay() }
        return count?.takeIf { it > 0 }
    }

    /**
     * The selected [seasonNumber] is not one of the [library]'s seasons, so
     * the page has nothing to play: no Play and no Watch Party. Decided from
     * [library] alone, so it holds while the list of unavailable seasons is
     * still being read (back from another page) or after that read failed;
     * that list only describes such a season. False while [library] is empty
     * (not read yet, or its read failed), so a page's default season never
     * counts as one.
     */
    fun selectsUnavailableSeason(library: List<Season>, seasonNumber: Int?): Boolean =
        seasonNumber != null && library.isNotEmpty() && library.none { it.seasonNumber == seasonNumber }

    /**
     * The season numbered [seasonNumber] when it is one the library has none
     * of: missing or upcoming, and not in [library]. Null for a library
     * season, one in a state this app does not know, or one not listed, and
     * while [library] is empty (not read yet, or its read failed), so a page's
     * default season never counts as one.
     */
    fun unavailableSeason(library: List<Season>, unavailable: List<UnavailableSeason>, seasonNumber: Int?): UnavailableSeason? {
        if (seasonNumber == null || seasonNumber <= 0 || library.isEmpty() ||
            library.any { it.seasonNumber == seasonNumber }
        ) return null
        return unavailable.firstOrNull { it.seasonNumber == seasonNumber && (it.isMissing || it.isUpcoming) }
    }

    /**
     * The numbers of the [unavailable] seasons the picker can list: numbered,
     * and missing or upcoming. A selected season the library has none of stays
     * selected only while this holds it, so a season in a state this app does
     * not know is never kept selected without a picker entry or gap cards.
     */
    fun listedSeasonNumbers(unavailable: List<UnavailableSeason>): Set<Int> =
        unavailable.filter { it.seasonNumber > 0 && (it.isMissing || it.isUpcoming) }.mapTo(HashSet()) { it.seasonNumber }

    /**
     * [library] and [unavailable] merged in season order, Specials first as
     * the library lists them ([sortedForDisplay]). Consecutive missing
     * seasons (no library or upcoming season between them) of more than one
     * become one run entry, unless its key is in [unfolded], where a Fold
     * entry sits at each end of its seasons instead. Gaps in numbering alone
     * do not break a run; upcoming seasons never fold. An unavailable season
     * the library now has, specials, and a season in a state other than
     * missing or upcoming are left out, as on the web. Empty while [library]
     * is (not read yet, or its read failed): no entry could be opened as an
     * unavailable season until it is, see [unavailableSeason].
     */
    fun entries(library: List<Season>, unavailable: List<UnavailableSeason>, unfolded: Set<String>): List<SeasonPickerEntry> {
        if (library.isEmpty()) return emptyList()
        val have = library.mapTo(HashSet()) { it.seasonNumber }
        val merged = (
            library.map { it.seasonNumber to SeasonPickerEntry.Library(it) } +
                unavailable
                    .distinctBy { it.seasonNumber }
                    .filter { it.seasonNumber > 0 && it.seasonNumber !in have && (it.isMissing || it.isUpcoming) }
                    .map { it.seasonNumber to SeasonPickerEntry.Unavailable(it) }
            ).sortedWith(
                compareByDescending<Pair<Int, SeasonPickerEntry>> { (_, entry) ->
                    entry is SeasonPickerEntry.Library && entry.season.isSpecialsForDisplay()
                }.thenBy { it.first },
            ).map { it.second }

        val entries = mutableListOf<SeasonPickerEntry>()
        val run = mutableListOf<UnavailableSeason>()
        fun flush() {
            when {
                run.size > 1 -> {
                    val folded = MissingSeasonRun(run.toList())
                    if (folded.key in unfolded) {
                        entries += SeasonPickerEntry.Fold(folded, atEnd = false)
                        folded.seasons.forEach { entries += SeasonPickerEntry.Unavailable(it) }
                        entries += SeasonPickerEntry.Fold(folded, atEnd = true)
                    } else {
                        entries += SeasonPickerEntry.Run(folded)
                    }
                }
                run.size == 1 -> entries += SeasonPickerEntry.Unavailable(run.single())
            }
            run.clear()
        }
        for (entry in merged) {
            if (entry is SeasonPickerEntry.Unavailable && entry.season.isMissing) {
                run += entry.season
                continue
            }
            flush()
            entries += entry
        }
        flush()
        return entries
    }
}

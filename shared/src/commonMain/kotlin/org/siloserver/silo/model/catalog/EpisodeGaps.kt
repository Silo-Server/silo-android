package org.siloserver.silo.model.catalog

/** Whether a season's fileless episode airs today or later, or aired before today. */
enum class EpisodeGapKind { Upcoming, Missing }

/** An episode the season lists without a file ([EpisodeGaps.split]). */
data class EpisodeGap(val episode: EpisodeListItem, val kind: EpisodeGapKind) {
    val contentId: String get() = episode.contentId
    val episodeNumber: Int get() = episode.episodeNumber
}

/** An image for a gap card: a URL and its thumbhash. */
data class GapImage(val url: String?, val thumbhash: String?)

/** A run of more than [EpisodeGaps.MISSING_STACK_THRESHOLD] missing episodes, shown as one stack card. */
data class MissingRun(val gaps: List<EpisodeGap>) {
    /** Keyed by its first episode, so its unfold state survives reloads. */
    val key: String get() = "gap-run:${first.contentId}"
    val first: EpisodeGap get() = gaps.first()
    val last: EpisodeGap get() = gaps.last()
    val seasonNumber: Int get() = first.episode.seasonNumber
}

sealed interface MissingGroup<T> {
    data class Single<T>(val item: T) : MissingGroup<T>
    data class Stack<T>(val items: List<T>) : MissingGroup<T>
}

/** One card of a season's episode rail: a real episode or one of the gap cards. */
sealed interface EpisodeRailEntry {
    val key: String

    /** The season the card belongs to. */
    val seasonNumber: Int

    data class Episode(val episode: EpisodeListItem) : EpisodeRailEntry {
        override val key: String get() = episode.contentId
        override val seasonNumber: Int get() = episode.seasonNumber
    }

    /** A single upcoming or missing episode. */
    data class Gap(val gap: EpisodeGap) : EpisodeRailEntry {
        override val key: String get() = gap.contentId
        override val seasonNumber: Int get() = gap.episode.seasonNumber
    }

    /** A folded run of missing episodes. */
    data class Stack(val run: MissingRun) : EpisodeRailEntry {
        override val key: String get() = run.key
        override val seasonNumber: Int get() = run.seasonNumber
    }

    /**
     * The card at either end of an unfolded run that folds it back. The first
     * takes the stack's own key, so focus and scroll hold as the run unfolds.
     */
    data class Fold(val run: MissingRun, val atEnd: Boolean) : EpisodeRailEntry {
        override val key: String get() = if (atEnd) run.key + ":end" else run.key
        override val seasonNumber: Int get() = run.seasonNumber
    }

    /**
     * Where a continuous rail crosses from one library season to the next
     * over [seasons] the library has none of (TV only): one marker for the
     * whole gap, which selects them as their season picker entry does.
     * Counted as its first season, so it joins neither neighbour's run.
     */
    data class SeasonGap(val seasons: List<UnavailableSeason>) : EpisodeRailEntry {
        override val key: String get() = "season-gap:${seasons.first().contentId}"
        override val seasonNumber: Int get() = seasons.first().seasonNumber

        /** The picker's run of these seasons; null for a single season. */
        val run: MissingSeasonRun? get() = MissingSeasonRun(seasons).takeIf { seasons.size > 1 }
    }
}

/**
 * Upcoming and missing episodes on a season's episode rail ("gaps"): the
 * season's listed episodes the library has no file for, placed among the real
 * episodes by number. Matches the web's `upcomingEpisodes.ts`.
 */
object EpisodeGaps {
    /** Runs longer than this many missing episodes fold into one stack card. */
    const val MISSING_STACK_THRESHOLD = 3

    private val calendarDate = Regex("""\d{4}-\d{2}-\d{2}""")

    /**
     * Files each dated, unlisted episode of [unavailable] by the viewer's local
     * date [today] (`YYYY-MM-DD`): airing today or later is upcoming, earlier
     * is missing. Undated episodes, repeats and ones [listed] already holds (a
     * file arrived since) are left out. Sorted by episode number.
     */
    fun split(unavailable: List<EpisodeListItem>, listed: List<EpisodeListItem>, today: String): List<EpisodeGap> {
        val listedIds = listed.mapTo(HashSet()) { it.contentId }
        return unavailable
            // A repeated row would repeat a rail key, which the rails reject.
            .distinctBy { it.contentId }
            .filter { it.contentId !in listedIds }
            .mapNotNull { episode ->
                val airs = episode.airDate?.take(10)?.takeIf(calendarDate::matches) ?: return@mapNotNull null
                EpisodeGap(episode, if (airs >= today) EpisodeGapKind.Upcoming else EpisodeGapKind.Missing)
            }
            .sortedBy { it.episodeNumber }
    }

    /**
     * The art a gap card shows: the episode's own still, then the season
     * poster, then the series poster; null for a blank card. A still the
     * server filled in from series artwork (`still_is_episode_still` false)
     * does not count as the episode's own. [hideStill] skips the episode's
     * still: the profile hides images of unwatched episodes, which a gap is.
     */
    fun artwork(
        episode: EpisodeListItem,
        seasonPoster: GapImage?,
        seriesPoster: GapImage?,
        hideStill: Boolean = false,
    ): GapImage? {
        val still = episode.stillUrl?.takeIf { !hideStill && it.isNotBlank() && episode.stillIsEpisodeStill != false }
        if (still != null) return GapImage(still, episode.stillThumbhash)
        return listOfNotNull(seasonPoster, seriesPoster).firstOrNull { !it.url.isNullOrBlank() }
    }

    /**
     * The art a skipped-seasons marker tries in turn, each one when the one
     * before fails to load: [first]'s poster, then the series poster. Empty,
     * or all failed, leaves the plain card.
     */
    fun markerArtwork(first: UnavailableSeason, seriesPoster: GapImage?): List<GapImage> =
        listOfNotNull(GapImage(first.posterUrl, first.posterThumbhash), seriesPoster)
            .filter { !it.url.isNullOrBlank() }
            .distinctBy { it.url }

    /**
     * Groups missing episodes into cards: a run of more than three missing
     * episodes with no other shown card between them (an episode with a file,
     * an upcoming card) becomes one stack. [shownNumbers] are the episode
     * numbers of every other card; gaps in numbering alone do not break a run.
     */
    fun <T> groupMissingRuns(missing: List<T>, shownNumbers: List<Int>, number: (T) -> Int): List<MissingGroup<T>> {
        val runs = mutableListOf<MutableList<T>>()
        for (item in missing.sortedBy(number)) {
            val previous = runs.lastOrNull()?.last()
            val broken = previous == null || shownNumbers.any { it > number(previous) && it < number(item) }
            if (broken) runs.add(mutableListOf(item)) else runs.last().add(item)
        }
        return runs.flatMap { run ->
            if (run.size > MISSING_STACK_THRESHOLD) {
                listOf(MissingGroup.Stack(run))
            } else {
                run.map { MissingGroup.Single(it) }
            }
        }
    }

    /**
     * [episodes] with one season's [unavailable] episodes placed by number in
     * that season ([split] by [today]), long missing runs folded into a stack
     * unless their key is in [unfolded], where a Fold card sits at each end of
     * the run instead. At equal numbers the real episode comes first. Gaps of a
     * season with no real episode in a non-empty [episodes] are left out; with
     * no episodes at all, the gaps are the rail.
     */
    fun rail(
        episodes: List<EpisodeListItem>,
        unavailable: List<EpisodeListItem>,
        today: String,
        unfolded: Set<String>,
    ): List<EpisodeRailEntry> {
        val real = episodes.map { EpisodeRailEntry.Episode(it) }
        val gaps = split(unavailable, episodes, today)
        if (gaps.isEmpty()) return real
        val season = gaps.first().episode.seasonNumber
        val seasonEpisodes = episodes.filter { it.seasonNumber == season }
        if (episodes.isNotEmpty() && seasonEpisodes.isEmpty()) return real

        val upcoming = gaps.filter { it.kind == EpisodeGapKind.Upcoming }
        val shownNumbers = seasonEpisodes.flatMap { listOfNotNull(it.episodeNumber, it.episodeNumberEnd) } +
            upcoming.map { it.episodeNumber }
        // Each inserted card with the number it sorts by. An unfolded run's
        // episodes carry their own numbers and its Folds the run's first and
        // last, so a real episode still comes before a missing one of its
        // number, and the stable sort keeps the Folds at the run's ends.
        val inserts = mutableListOf<Pair<Int, EpisodeRailEntry>>()
        upcoming.forEach { inserts += it.episodeNumber to EpisodeRailEntry.Gap(it) }
        groupMissingRuns(gaps.filter { it.kind == EpisodeGapKind.Missing }, shownNumbers) { it.episodeNumber }
            .forEach { group ->
                when (group) {
                    is MissingGroup.Single -> inserts += group.item.episodeNumber to EpisodeRailEntry.Gap(group.item)
                    is MissingGroup.Stack -> {
                        val run = MissingRun(group.items)
                        val number = run.first.episodeNumber
                        if (run.key in unfolded) {
                            inserts += number to EpisodeRailEntry.Fold(run, atEnd = false)
                            run.gaps.forEach { inserts += it.episodeNumber to EpisodeRailEntry.Gap(it) }
                            inserts += run.last.episodeNumber to EpisodeRailEntry.Fold(run, atEnd = true)
                        } else {
                            inserts += number to EpisodeRailEntry.Stack(run)
                        }
                    }
                }
            }
        val pending = ArrayDeque(inserts.sortedBy { it.first })

        val result = ArrayList<EpisodeRailEntry>(real.size + pending.size)
        for ((index, entry) in real.withIndex()) {
            val episode = entry.episode
            if (episode.seasonNumber == season) {
                while (pending.isNotEmpty() && pending.first().first < episode.episodeNumber) {
                    result += pending.removeFirst().second
                }
            }
            result += entry
            val seasonEnds = index == real.lastIndex || real[index + 1].episode.seasonNumber != episode.seasonNumber
            if (episode.seasonNumber == season && seasonEnds) {
                while (pending.isNotEmpty()) result += pending.removeFirst().second
            }
        }
        pending.forEach { result += it.second }
        return result
    }

    /**
     * A rail of several seasons' [episodes] (a TV series' continuous rail),
     * each season's run carrying the gaps read for it in [unavailable]
     * (season number → its fileless episodes) as [rail] places them. A
     * season's leading gaps so sit before its first real episode, in episode
     * order. With no real episodes at all, the one season's gaps are the rail.
     *
     * Where the rail crosses from one season to a later one over seasons
     * [missingSeasons] lists as missing, a [EpisodeRailEntry.SeasonGap] sits
     * between them, after the first season's trailing gaps: one per run of
     * missing seasons, split where the picker splits its runs: at any other
     * listed season (an upcoming one) and at any of [librarySeasons], the
     * library's seasons as the picker has them, whose episodes may not have
     * reached the rail yet. A season in [librarySeasons] is never marked
     * missing. Upcoming seasons get none, and nothing
     * marks the seasons before the first or after the last one shown.
     */
    fun seasonsRail(
        episodes: List<EpisodeListItem>,
        unavailable: Map<Int, List<EpisodeListItem>>,
        today: String,
        unfolded: Set<String>,
        missingSeasons: List<UnavailableSeason> = emptyList(),
        librarySeasons: Set<Int> = emptySet(),
    ): List<EpisodeRailEntry> {
        if (episodes.isEmpty()) return unavailable.values.singleOrNull()?.let { rail(emptyList(), it, today, unfolded) }.orEmpty()
        val runs = mutableListOf<MutableList<EpisodeListItem>>()
        for (episode in episodes) {
            if (runs.lastOrNull()?.last()?.seasonNumber == episode.seasonNumber) runs.last() += episode
            else runs += mutableListOf(episode)
        }
        // The seasons the picker lists: a state this app doesn't know is left out.
        val listed = missingSeasons
            .filter { it.seasonNumber > 0 && it.seasonNumber !in librarySeasons && (it.isMissing || it.isUpcoming) }
            .distinctBy { it.seasonNumber }.associateBy { it.seasonNumber }
        return runs.flatMapIndexed { index, run ->
            val season = run.first().seasonNumber
            val previous = runs.getOrNull(index - 1)?.first()?.seasonNumber
            val between = if (previous == null || previous >= season) IntRange.EMPTY else (previous + 1) until season
            // Any other season the picker lists (a library season whose
            // episodes aren't on the rail yet, an upcoming one) breaks its
            // run, so it splits the marker too.
            val markers = mutableListOf<EpisodeRailEntry>()
            var skipped = mutableListOf<UnavailableSeason>()
            fun flush() {
                if (skipped.isNotEmpty()) markers += EpisodeRailEntry.SeasonGap(skipped)
                skipped = mutableListOf()
            }
            for (number in between) {
                val listedSeason = listed[number]
                when {
                    listedSeason?.isMissing == true -> skipped += listedSeason
                    listedSeason != null || number in librarySeasons -> flush()
                }
            }
            flush()
            markers + rail(run, unavailable[season].orEmpty(), today, unfolded)
        }
    }

    /**
     * Where a jump across a season boundary lands on a continuous rail: the
     * entry of [targetKey]'s season run nearest the side focus came from. Moving
     * forward ([direction] > 0) that is the run's first entry, so leading gap
     * and stack cards come before its first playable episode; moving backward
     * it is the run's last entry, after any trailing gaps. Markers of seasons
     * skipped on that side come first, so it lands on the one nearest the
     * season focus left. Null when
     * [targetKey] isn't on the rail.
     */
    fun edgeEntry(entries: List<EpisodeRailEntry>, targetKey: String, direction: Int): EpisodeRailEntry? {
        var index = entries.indexOfFirst { it.key == targetKey }
        if (index < 0) return null
        val season = entries[index].seasonNumber
        val step = if (direction > 0) -1 else if (direction < 0) 1 else return entries[index]
        while (entries.getOrNull(index + step)?.seasonNumber == season) index += step
        // Crossing skipped seasons meets their markers first.
        while (entries.getOrNull(index + step) is EpisodeRailEntry.SeasonGap) index += step
        return entries[index]
    }
}

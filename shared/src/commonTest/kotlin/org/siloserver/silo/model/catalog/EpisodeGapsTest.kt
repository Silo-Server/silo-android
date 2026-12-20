package org.siloserver.silo.model.catalog

import kotlin.test.Test
import kotlin.test.assertEquals

class EpisodeGapsTest {
    private fun episode(
        id: String,
        number: Int = 1,
        airDate: String? = null,
        season: Int = 1,
        still: String? = null,
        stillIsEpisodeStill: Boolean? = null,
    ) = EpisodeListItem(
        contentId = id,
        seasonNumber = season,
        episodeNumber = number,
        airDate = airDate,
        stillUrl = still,
        stillIsEpisodeStill = stillIsEpisodeStill,
    )

    @Test
    fun splitsByTheLocalDateWithTodayCountingAsUpcoming() {
        val gaps = EpisodeGaps.split(
            unavailable = listOf(
                episode("aired", 1, "2026-11-29"),
                episode("yesterday", 2, "2026-12-07"),
                episode("today", 3, "2026-12-08"),
                episode("later", 4, "2027-01-03"),
                episode("undated", 5, null),
                episode("garbage", 6, "soon"),
            ),
            listed = emptyList(),
            today = "2026-12-08",
        )
        assertEquals(
            listOf(
                "aired" to EpisodeGapKind.Missing,
                "yesterday" to EpisodeGapKind.Missing,
                "today" to EpisodeGapKind.Upcoming,
                "later" to EpisodeGapKind.Upcoming,
            ),
            gaps.map { it.episode.contentId to it.kind },
        )
    }

    @Test
    fun leavesOutAnEpisodeTheSeasonAlreadyLists() {
        val gaps = EpisodeGaps.split(
            unavailable = listOf(episode("early", 1, "2026-12-20"), episode("found", 2, "2026-11-01")),
            listed = listOf(episode("early"), episode("found")),
            today = "2026-12-08",
        )
        assertEquals(emptyList(), gaps)
    }

    @Test
    fun listsAnEpisodeTheServerRepeatsOnce() {
        val gaps = EpisodeGaps.split(
            unavailable = listOf(episode("twice", 1, "2026-11-01"), episode("twice", 1, "2026-11-01"), episode("once", 2, "2026-11-08")),
            listed = emptyList(),
            today = "2026-12-08",
        )
        assertEquals(listOf("twice", "once"), gaps.map { it.contentId })
    }

    @Test
    fun artPrefersTheEpisodesOwnStillThenSeasonThenSeriesPoster() {
        val season = GapImage("/season.webp", "s")
        val series = GapImage("/series.webp", "p")
        assertEquals(
            GapImage("/still.webp", null),
            EpisodeGaps.artwork(episode("a", still = "/still.webp", stillIsEpisodeStill = true), season, series),
        )
        // A still the server filled in from series artwork is not the episode's own.
        assertEquals(
            season,
            EpisodeGaps.artwork(episode("b", still = "/backdrop.webp", stillIsEpisodeStill = false), season, series),
        )
        assertEquals(series, EpisodeGaps.artwork(episode("c"), GapImage(null, null), series))
        assertEquals(null, EpisodeGaps.artwork(episode("d"), null, GapImage("", null)))
    }

    @Test
    fun artSkipsTheEpisodesStillWhenTheProfileHidesEpisodeImages() {
        val season = GapImage("/season.webp", "s")
        val series = GapImage("/series.webp", "p")
        val withStill = episode("a", still = "/still.webp", stillIsEpisodeStill = true)
        assertEquals(season, EpisodeGaps.artwork(withStill, season, series, hideStill = true))
        assertEquals(series, EpisodeGaps.artwork(withStill, null, series, hideStill = true))
    }

    @Test
    fun skippedSeasonsMarkerTriesTheSeasonPosterThenTheSeriesPoster() {
        val series = GapImage("/series.webp", "p")
        val season = UnavailableSeason(contentId = "s3", seasonNumber = 3, posterUrl = "/s3.webp", posterThumbhash = "t")
        // Each one is tried in turn when the one before fails to load.
        assertEquals(listOf(GapImage("/s3.webp", "t"), series), EpisodeGaps.markerArtwork(season, series))
        assertEquals(listOf(series), EpisodeGaps.markerArtwork(season.copy(posterUrl = " "), series))
        // A season that reuses the series poster is tried once, or the fallback never advances.
        assertEquals(listOf(GapImage("/series.webp", "t")), EpisodeGaps.markerArtwork(season.copy(posterUrl = "/series.webp"), series))
        assertEquals(emptyList<GapImage>(), EpisodeGaps.markerArtwork(season.copy(posterUrl = null), GapImage(null, null)))
        assertEquals(emptyList<GapImage>(), EpisodeGaps.markerArtwork(season.copy(posterUrl = null), null))
    }

    private fun shape(groups: List<MissingGroup<Int>>): List<String> = groups.map { group ->
        when (group) {
            is MissingGroup.Single -> "${group.item}"
            is MissingGroup.Stack -> "${group.items.first()}-${group.items.last()}"
        }
    }

    @Test
    fun foldsRunsLongerThanThreeBetweenShownCards() {
        val groups = EpisodeGaps.groupMissingRuns(
            missing = listOf(2, 3, 4, 10, 11, 13, 14, 15, 16, 17),
            shownNumbers = listOf(1, 5, 9, 12),
            number = { it },
        )
        assertEquals(listOf("2", "3", "4", "10", "11", "13-17"), shape(groups))
    }

    @Test
    fun numberingGapsAloneDoNotBreakARun() {
        val groups = EpisodeGaps.groupMissingRuns(
            missing = listOf(101, 102, 150, 199, 200),
            shownNumbers = listOf(100, 201),
            number = { it },
        )
        assertEquals(listOf("101-200"), shape(groups))
    }

    private fun keys(entries: List<EpisodeRailEntry>) = entries.map(EpisodeRailEntry::key)

    @Test
    fun railPlacesGapsByNumberAndFoldsLongRuns() {
        val real = listOf(episode("e1", 1), episode("e3", 3), episode("e9", 9))
        val unavailable = listOf(
            episode("m2", 2, "2026-01-02"),
            episode("m4", 4, "2026-01-04"),
            episode("m5", 5, "2026-01-05"),
            episode("m6", 6, "2026-01-06"),
            episode("m7", 7, "2026-01-07"),
            episode("u10", 10, "2027-01-01"),
        )
        val folded = EpisodeGaps.rail(real, unavailable, today = "2026-12-08", unfolded = emptySet())
        assertEquals(listOf("e1", "m2", "e3", "gap-run:m4", "e9", "u10"), keys(folded))

        val unfolded = EpisodeGaps.rail(real, unavailable, today = "2026-12-08", unfolded = setOf("gap-run:m4"))
        assertEquals(
            listOf("e1", "m2", "e3", "gap-run:m4", "m4", "m5", "m6", "m7", "gap-run:m4:end", "e9", "u10"),
            keys(unfolded),
        )
        // The first Fold card takes the stack's own slot, so focus stays put as the run unfolds.
        assertEquals(false, (unfolded[3] as EpisodeRailEntry.Fold).atEnd)
    }

    @Test
    fun railKeepsTheRealEpisodeFirstAtAnEqualNumberAndShowsGapsOfAnEmptySeason() {
        val entries = EpisodeGaps.rail(
            episodes = listOf(episode("e2", 2)),
            unavailable = listOf(episode("dup2", 2, "2026-01-01")),
            today = "2026-12-08",
            unfolded = emptySet(),
        )
        assertEquals(listOf("e2", "dup2"), keys(entries))

        // An unfolded run keeps the real episode first at its last number too.
        val run = EpisodeGaps.rail(
            episodes = listOf(episode("e1", 1), episode("e5", 5)),
            unavailable = (2..5).map { episode("m$it", it, "2026-01-0$it") },
            today = "2026-12-08",
            unfolded = setOf("gap-run:m2"),
        )
        assertEquals(listOf("e1", "gap-run:m2", "m2", "m3", "m4", "e5", "m5", "gap-run:m2:end"), keys(run))

        val empty = EpisodeGaps.rail(
            episodes = emptyList(),
            unavailable = listOf(episode("u1", 1, "2027-01-01")),
            today = "2026-12-08",
            unfolded = emptySet(),
        )
        assertEquals(listOf("u1"), keys(empty))
    }

    @Test
    fun aContinuousRailPlacesEachLoadedSeasonsGapsInEpisodeOrder() {
        // Season 2 starts with missing E01–E04: they sit before its first
        // playable episode, so moving forward from season 1 meets them first.
        val real = listOf(episode("s1e1", 1), episode("s1e2", 2), episode("s2e5", 5, season = 2))
        val gaps = mapOf(
            1 to listOf(episode("s1u3", 3, "2027-01-01")),
            2 to (1..4).map { episode("s2m$it", it, "2026-01-0$it", season = 2) },
        )
        val entries = EpisodeGaps.seasonsRail(real, gaps, today = "2026-12-08", unfolded = emptySet())
        assertEquals(listOf("s1e1", "s1e2", "s1u3", "gap-run:s2m1", "s2e5"), keys(entries))

        // A season whose gaps aren't read yet shows only its real episodes.
        assertEquals(listOf("s1e1", "s1e2", "s1u3", "s2e5"), keys(EpisodeGaps.seasonsRail(real, mapOf(1 to gaps.getValue(1)), "2026-12-08", emptySet())))
        // With no real episodes at all, one season's gaps are the rail.
        assertEquals(listOf("s1u3"), keys(EpisodeGaps.seasonsRail(emptyList(), mapOf(1 to gaps.getValue(1)), "2026-12-08", emptySet())))
    }
    @Test
    fun anEdgeJumpLandsOnTheSeasonsFirstEntryInTheDirectionOfTravel() {
        val real = listOf(episode("s1e1", 1), episode("s1e2", 2), episode("s2e5", 5, season = 2))
        val gaps = mapOf(
            1 to listOf(episode("s1u3", 3, "2027-01-01")),
            2 to (1..4).map { episode("s2m$it", it, "2026-01-0$it", season = 2) },
        )
        val entries = EpisodeGaps.seasonsRail(real, gaps, today = "2026-12-08", unfolded = emptySet())
        // Forward into season 2 meets its leading stack before E05.
        assertEquals("gap-run:s2m1", EpisodeGaps.edgeEntry(entries, "s2e5", direction = 1)?.key)
        // Backward into season 1 meets its trailing upcoming card before E02.
        assertEquals("s1u3", EpisodeGaps.edgeEntry(entries, "s1e2", direction = -1)?.key)
        // A season with no gaps on the near side lands on the episode itself.
        assertEquals("s1e1", EpisodeGaps.edgeEntry(entries, "s1e1", direction = 1)?.key)
        assertEquals(null, EpisodeGaps.edgeEntry(entries, "absent", direction = 1))
    }

    private fun unavailableSeason(number: Int, state: String = "missing") =
        UnavailableSeason(contentId = "season-$number", seasonNumber = number, state = state)

    @Test
    fun aContinuousRailMarksTheMissingSeasonsItSkipsOnce() {
        // The library has seasons 1, 5 and 7; 2–4 and 6 are missing, 9 is
        // missing after the last library season, 8 upcoming.
        val real = listOf(episode("s1e1", 1), episode("s5e1", 1, season = 5), episode("s7e1", 1, season = 7))
        val seasons = listOf(2, 3, 4, 6, 9).map { unavailableSeason(it) } + unavailableSeason(8, "upcoming")
        val entries = EpisodeGaps.seasonsRail(real, emptyMap(), "2026-12-08", emptySet(), missingSeasons = seasons)
        assertEquals(listOf("s1e1", "season-gap:season-2", "s5e1", "season-gap:season-6", "s7e1"), keys(entries))
        val run = entries[1] as EpisodeRailEntry.SeasonGap
        assertEquals(listOf(2, 3, 4), run.seasons.map { it.seasonNumber })
        assertEquals("season-run:season-2", run.run?.key)
        assertEquals(listOf(6), (entries[3] as EpisodeRailEntry.SeasonGap).seasons.map { it.seasonNumber })
        assertEquals(null, (entries[3] as EpisodeRailEntry.SeasonGap).run)

        // The marker follows a season's trailing gaps and comes before the next one's leading gaps.
        val withGaps = EpisodeGaps.seasonsRail(
            real.take(2),
            mapOf(1 to listOf(episode("s1m2", 2, "2020-01-01")), 5 to listOf(episode("s5m0", 0, "2020-01-01", season = 5))),
            "2026-12-08",
            emptySet(),
            missingSeasons = seasons,
        )
        assertEquals(listOf("s1e1", "s1m2", "season-gap:season-2", "s5m0", "s5e1"), keys(withGaps))

        // Adjacent seasons, or no list of missing seasons: no marker.
        assertEquals(listOf("s1e1", "s5e1"), keys(EpisodeGaps.seasonsRail(real.take(2), emptyMap(), "2026-12-08", emptySet())))
        assertEquals(
            listOf("s5e1", "s7e1"),
            keys(EpisodeGaps.seasonsRail(real.drop(1), emptyMap(), "2026-12-08", emptySet(), missingSeasons = listOf(unavailableSeason(6, "upcoming")))),
        )
    }

    @Test
    fun anUpcomingSeasonBetweenMissingOnesSplitsTheirMarkerAsThePickerSplitsItsRun() {
        // The library has seasons 1 and 7; 2–3 and 5–6 are missing with 4
        // upcoming between them, so the picker shows two runs, not one.
        val real = listOf(episode("s1e1", 1), episode("s7e1", 1, season = 7))
        val seasons = listOf(2, 3, 5, 6).map { unavailableSeason(it) } + unavailableSeason(4, "upcoming")
        val entries = EpisodeGaps.seasonsRail(real, emptyMap(), "2026-12-08", emptySet(), missingSeasons = seasons)
        assertEquals(listOf("s1e1", "season-gap:season-2", "season-gap:season-5", "s7e1"), keys(entries))
        val runs = entries.filterIsInstance<EpisodeRailEntry.SeasonGap>().map { it.run?.key }
        val pickerRuns = SeasonPicker.entries(
            listOf(1, 7).map { Season(contentId = "lib-$it", seasonNumber = it) },
            seasons,
            emptySet(),
        ).filterIsInstance<SeasonPickerEntry.Run>().map { it.run.key }
        assertEquals(pickerRuns, runs)

        // A single missing season on either side of the upcoming one is its own marker.
        val singles = EpisodeGaps.seasonsRail(
            real,
            emptyMap(),
            "2026-12-08",
            emptySet(),
            missingSeasons = listOf(unavailableSeason(2), unavailableSeason(3, "upcoming"), unavailableSeason(4)),
        )
        assertEquals(listOf("s1e1", "season-gap:season-2", "season-gap:season-4", "s7e1"), keys(singles))
        assertEquals(listOf(null, null), singles.filterIsInstance<EpisodeRailEntry.SeasonGap>().map { it.run })

        // A season in a state this app doesn't know is left out, as the picker leaves it out.
        val unknown = listOf(unavailableSeason(2), unavailableSeason(3, "archived"), unavailableSeason(4))
        val acrossUnknown = EpisodeGaps.seasonsRail(real, emptyMap(), "2026-12-08", emptySet(), missingSeasons = unknown)
        assertEquals(
            SeasonPicker.entries(listOf(1, 7).map { Season(contentId = "lib-$it", seasonNumber = it) }, unknown, emptySet())
                .filterIsInstance<SeasonPickerEntry.Run>().map { it.run.key },
            acrossUnknown.filterIsInstance<EpisodeRailEntry.SeasonGap>().map { it.run?.key },
        )
    }

    @Test
    fun aLibrarySeasonWhoseEpisodesAreNotOnTheRailYetSplitsTheMarker() {
        // Seasons 2–4 were missing; season 3 has since reached the library,
        // which the picker knows before season 3's episodes join the rail.
        // The stale list still calls season 3 missing.
        val real = listOf(episode("s1e1", 1), episode("s5e1", 1, season = 5))
        val seasons = listOf(2, 3, 4).map { unavailableSeason(it) }
        val library = listOf(1, 3, 5)
        val entries = EpisodeGaps.seasonsRail(
            real,
            emptyMap(),
            "2026-12-08",
            emptySet(),
            missingSeasons = seasons,
            librarySeasons = library.toSet(),
        )
        assertEquals(listOf("s1e1", "season-gap:season-2", "season-gap:season-4", "s5e1"), keys(entries))
        // Each marker is one of the picker's entries.
        val picker = SeasonPicker.entries(library.map { Season(contentId = "lib-$it", seasonNumber = it) }, seasons, emptySet())
        val pickerSingles = picker.filterIsInstance<SeasonPickerEntry.Unavailable>().map { it.season.contentId }
        assertEquals(pickerSingles, entries.filterIsInstance<EpisodeRailEntry.SeasonGap>().map { it.seasons.single().contentId })
    }

    @Test
    fun anEdgeJumpAcrossSkippedSeasonsLandsOnTheirMarker() {
        val real = listOf(episode("s1e1", 1), episode("s1e2", 2), episode("s38e1", 1, season = 38))
        val entries = EpisodeGaps.seasonsRail(real, emptyMap(), "2026-12-08", emptySet(), missingSeasons = (2..37).map { unavailableSeason(it) })
        // Crossing the gap either way meets the marker before the next season.
        assertEquals("season-gap:season-2", EpisodeGaps.edgeEntry(entries, "s38e1", direction = 1)?.key)
        assertEquals("season-gap:season-2", EpisodeGaps.edgeEntry(entries, "s1e2", direction = -1)?.key)

        // Two markers side by side (missing 2–3, upcoming 4, missing 5–6):
        // the jump meets the one nearer the season focus left, either way.
        val split = EpisodeGaps.seasonsRail(
            listOf(episode("s1e1", 1), episode("s7e1", 1, season = 7)),
            emptyMap(),
            "2026-12-08",
            emptySet(),
            missingSeasons = listOf(2, 3, 5, 6).map { unavailableSeason(it) } + unavailableSeason(4, "upcoming"),
        )
        assertEquals("season-gap:season-2", EpisodeGaps.edgeEntry(split, "s7e1", direction = 1)?.key)
        assertEquals("season-gap:season-5", EpisodeGaps.edgeEntry(split, "s1e1", direction = -1)?.key)
    }
}

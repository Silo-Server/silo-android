package org.siloserver.silo.model.catalog

import kotlin.test.Test
import kotlin.test.assertEquals

class SeasonPickerTest {
    private fun have(n: Int) = Season(contentId = "have-$n", seasonNumber = n)
    private fun missing(n: Int) = UnavailableSeason(contentId = "missing-$n", seasonNumber = n, state = "missing")
    private fun upcoming(n: Int) = UnavailableSeason(contentId = "upcoming-$n", seasonNumber = n, state = "upcoming")

    private fun describe(entries: List<SeasonPickerEntry>) = entries.map { entry ->
        when (entry) {
            is SeasonPickerEntry.Library -> entry.season.contentId
            is SeasonPickerEntry.Unavailable -> entry.season.contentId
            is SeasonPickerEntry.Run -> "run:" + entry.run.seasons.joinToString(",") { it.seasonNumber.toString() }
            is SeasonPickerEntry.Fold -> if (entry.atEnd) "fold-end" else "fold"
        }
    }

    @Test
    fun aSelectionOutsideTheLibrarySeasonsIsUnavailableBeforeTheUnavailableListAnswers() {
        // Back from a cast page the unavailable list is read again; until it
        // answers, the library seasons alone decide that Play has nothing to play.
        assertEquals(true, SeasonPicker.selectsUnavailableSeason(listOf(have(1), have(2)), 5))
        assertEquals(false, SeasonPicker.selectsUnavailableSeason(listOf(have(1), have(2)), 2))
        // Not read yet (or failed): the page's default season never counts.
        assertEquals(false, SeasonPicker.selectsUnavailableSeason(emptyList(), 5))
        assertEquals(false, SeasonPicker.selectsUnavailableSeason(listOf(have(1)), null))
    }

    @Test
    fun collapsesConsecutiveMissingSeasonsIntoOneRunAndKeepsALoneOneSingle() {
        // Bob's Burgers: season 1 in the library, 2–16 missing.
        val bobs = SeasonPicker.entries(listOf(have(1)), (2..16).map(::missing), unfolded = emptySet())
        assertEquals(listOf("have-1", "run:" + (2..16).joinToString(",")), describe(bobs))
        // The Pitt: 2 missing, 3 upcoming. Frieren: one missing season.
        assertEquals(
            listOf("have-1", "missing-2", "upcoming-3"),
            describe(SeasonPicker.entries(listOf(have(1)), listOf(missing(2), upcoming(3)), emptySet())),
        )
        assertEquals(listOf("have-1", "missing-2"), describe(SeasonPicker.entries(listOf(have(1)), listOf(missing(2)), emptySet())))
    }

    @Test
    fun breaksARunAtALibraryOrUpcomingSeasonNeverAtAGapInNumbering() {
        val entries = SeasonPicker.entries(
            listOf(have(1), have(5)),
            listOf(missing(2), missing(3), missing(6), upcoming(7), missing(8), missing(10), missing(11)),
            emptySet(),
        )
        assertEquals(
            listOf("have-1", "run:2,3", "have-5", "missing-6", "upcoming-7", "run:8,10,11"),
            describe(entries),
        )
    }

    @Test
    fun neverCollapsesUpcomingSeasonsAndOrdersEverythingBySeasonNumber() {
        val entries = SeasonPicker.entries(
            listOf(have(0), have(2)),
            listOf(upcoming(4), upcoming(3), missing(1)),
            emptySet(),
        )
        assertEquals(listOf("have-0", "missing-1", "have-2", "upcoming-3", "upcoming-4"), describe(entries))
    }

    @Test
    fun listsSpecialsFirstWhateverTheirNumber() {
        // As the library's seasons are listed, even without the unavailable list.
        val specials = Season(contentId = "specials", seasonNumber = 99, isSpecials = true)
        assertEquals(
            listOf("specials", "have-1", "run:2,3", "have-4"),
            describe(SeasonPicker.entries(listOf(specials, have(1), have(4)), listOf(missing(2), missing(3)), emptySet())),
        )
        assertEquals(
            listOf("specials", "have-1"),
            describe(SeasonPicker.entries(listOf(specials, have(1)), emptyList(), emptySet())),
        )
    }

    @Test
    fun dropsAnUnavailableSeasonTheLibraryNowHasAndAnySpecials() {
        val entries = SeasonPicker.entries(
            listOf(have(1), have(2)),
            listOf(missing(0), missing(2), missing(3)),
            emptySet(),
        )
        assertEquals(listOf("have-1", "have-2", "missing-3"), describe(entries))
    }

    @Test
    fun leavesOutASeasonInAStateItDoesNotKnow() {
        // A later server may add a state; only missing seasons fold into runs.
        val partial = UnavailableSeason(contentId = "partial-3", seasonNumber = 3, state = "partial")
        val blank = UnavailableSeason(contentId = "blank-5", seasonNumber = 5)
        val entries = SeasonPicker.entries(listOf(have(1)), listOf(missing(2), partial, missing(4), blank, missing(6)), emptySet())
        assertEquals(listOf("have-1", "run:2,4,6"), describe(entries))
    }

    @Test
    fun listsNoUnavailableSeasonUntilTheLibrarysSeasonsAreRead() {
        // The unavailable-seasons read answered first, or the library's read
        // failed: a missing or upcoming entry could be picked before the
        // page can open it as one.
        assertEquals(emptyList(), describe(SeasonPicker.entries(emptyList(), listOf(missing(2), missing(3), upcoming(4)), emptySet())))
    }

    @Test
    fun anUnfoldedRunShowsItsSeasonsBetweenTwoFoldEntries() {
        val folded = SeasonPicker.entries(listOf(have(1)), listOf(missing(2), missing(3), upcoming(4)), emptySet())
        val run = (folded[1] as SeasonPickerEntry.Run).run
        val unfolded = SeasonPicker.entries(listOf(have(1)), listOf(missing(2), missing(3), upcoming(4)), setOf(run.key))
        assertEquals(listOf("have-1", "fold", "missing-2", "missing-3", "fold-end", "upcoming-4"), describe(unfolded))
        // The first Fold takes the run's key, so focus and scroll hold as it unfolds.
        assertEquals(run.key, unfolded[1].key)
        assertEquals(unfolded.size, unfolded.map { it.key }.toSet().size)
    }

    @Test
    fun aSelectionIsAnUnavailableSeasonOnlyWhenTheLibraryHasNoneOfItAndItsStateIsKnown() {
        val unavailable = listOf(missing(1), missing(2), upcoming(3), UnavailableSeason(contentId = "partial-4", seasonNumber = 4, state = "partial"))
        val library = listOf(have(1))
        assertEquals("missing-2", SeasonPicker.unavailableSeason(library, unavailable, 2)?.contentId)
        assertEquals("upcoming-3", SeasonPicker.unavailableSeason(library, unavailable, 3)?.contentId)
        // The library has season 1 now; season 4's state is unknown; season 9 is not listed.
        assertEquals(null, SeasonPicker.unavailableSeason(library, unavailable, 1))
        assertEquals(null, SeasonPicker.unavailableSeason(library, unavailable, 4))
        assertEquals(null, SeasonPicker.unavailableSeason(library, unavailable, 9))
        assertEquals(null, SeasonPicker.unavailableSeason(library, unavailable, null))
        // Until the library's seasons are read, or when that read fails, no selection is one:
        // the phone's default season 1 is not a missing season 1.
        assertEquals(null, SeasonPicker.unavailableSeason(emptyList(), unavailable, 1))
    }

    @Test
    fun theSeasonCountIsTheLibrarysNumberedSeasonsOnly() {
        // The Pitt: the server's metadata lists three seasons, the library has one plus specials.
        assertEquals(1, SeasonPicker.seasonCount(listOf(have(0), have(1)), serverCount = 3))
        // Until the library's seasons are read, the server's count stands.
        assertEquals(3, SeasonPicker.seasonCount(emptyList(), serverCount = 3))
        assertEquals(null, SeasonPicker.seasonCount(listOf(have(0)), serverCount = null))
    }
}

package org.siloserver.silo.model.catalog

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.SharedPlural
import org.siloserver.silo.model.request.PersonMissingTitlesCapability

class PersonPresentationTest {
    @Test
    fun metadataBadgesFormatDatesAgeAndBirthplace() {
        val person = Person(
            id = 1,
            name = "Andy Weir",
            birthDate = "1972-06-16",
            birthplace = "Davis, California",
        )

        assertEquals(
            listOf(
                UiText.Key(SharedString.PersonBorn, listOf(UiText.CalendarDate(1972, 6, 16))),
                UiText.Plural(SharedPlural.PersonYearsOld, 54),
                UiText.Raw("Davis, California"),
            ),
            personMetadataBadges(person, todayIso = "2026-06-19"),
        )
    }

    @Test
    fun metadataBadgesFormatDeathAge() {
        val person = Person(
            id = 2,
            name = "Example Person",
            birthDate = "1950-01-10",
            deathDate = "2020-01-09",
        )

        assertEquals(
            listOf(
                UiText.Key(SharedString.PersonBorn, listOf(UiText.CalendarDate(1950, 1, 10))),
                UiText.Key(SharedString.PersonDiedAge, listOf(UiText.CalendarDate(2020, 1, 9), UiText.Number(69))),
            ),
            personMetadataBadges(person, todayIso = "2026-06-19"),
        )
    }

    @Test
    fun aDateThatIsNotOnTheCalendarShowsAsWritten() {
        assertEquals(UiText.Raw("1980-02-30"), formattedPersonDate("1980-02-30"))
        assertEquals(UiText.Raw("1980"), formattedPersonDate("1980"))
        assertEquals(UiText.CalendarDate(1980, 2, 29), formattedPersonDate("1980-02-29"))
    }

    @Test
    fun initialsUseFirstTwoNameParts() {
        assertEquals("AW", personInitials("Andy Weir"))
        assertEquals("P", personInitials("Prince"))
        assertEquals("?", personInitials("   "))
    }

    @Test
    fun worksCountLabelDistinguishesLoadedTotalAndMore() {
        assertEquals(
            UiText.Plural(SharedPlural.TitleCount, 12, listOf(UiText.GroupedCount(12))),
            personWorksCountLabel(total = 12, loaded = 12, hasMore = false),
        )
        assertEquals(
            UiText.Plural(SharedPlural.PersonTitlesOf, 1284, listOf(UiText.GroupedCount(1284), UiText.GroupedCount(60))),
            personWorksCountLabel(total = 1284, loaded = 60, hasMore = true),
        )
        assertEquals(
            UiText.Plural(SharedPlural.TitleCountMore, 60, listOf(UiText.GroupedCount(60))),
            personWorksCountLabel(total = 0, loaded = 60, hasMore = true),
        )
        assertEquals(null, personWorksCountLabel(total = 0, loaded = 0, hasMore = false))
    }

    @Test
    fun tvFiltersExcludeReading() {
        assertTrue(personWorksFiltersForMobile().any { it.key == "reading" })
        assertFalse(personWorksFiltersForTv().any { it.key == "reading" })
        assertTrue(isReadingMediaType("ebook"))
        assertTrue(isReadingMediaType("comic"))
        assertTrue(isReadingMediaType("manga"))
        assertFalse(isReadingMediaType("audiobook"))
    }

    @Test
    fun notInLibraryToggleNeedsTheCapabilityAndATmdbId() {
        val linked = Person(id = 1, name = "Emilia Clarke", tmdbId = "1223786")
        val available = PersonMissingTitlesCapability(state = "available", allowed = true)
        assertTrue(showsPersonMissingTitles(available, person = linked))
        // Older servers don't answer the capability at all.
        assertFalse(showsPersonMissingTitles(null, person = linked))
        assertFalse(showsPersonMissingTitles(available.copy(state = "disabled"), person = linked))
        // A profile blocked from requests: the list would answer 403.
        assertFalse(showsPersonMissingTitles(available.copy(allowed = false), person = linked))
        assertFalse(showsPersonMissingTitles(available.copy(allowed = null), person = linked))
        assertFalse(showsPersonMissingTitles(available, person = linked.copy(tmdbId = null)))
        assertFalse(showsPersonMissingTitles(available, person = linked.copy(tmdbId = " ")))
        assertFalse(showsPersonMissingTitles(available, person = null))
    }
}

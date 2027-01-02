package org.siloserver.silo.common.livetv

import org.siloserver.silo.viewmodel.GuideSelection
import org.siloserver.silo.model.livetv.TvCredit
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.livetv.GuideBlock
import org.siloserver.silo.livetv.GuideCell
import org.siloserver.silo.livetv.OnNowEntry
import org.siloserver.silo.livetv.OnNowProgram
import org.siloserver.silo.livetv.TvUtcOffsets
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.livetv.TvGuideCell
import org.siloserver.silo.model.livetv.TvProgram
import org.siloserver.silo.model.livetv.TvProgramSummary
import org.siloserver.silo.model.livetv.TvUtcOffset
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** How Live TV writes times and the lines of a card: the server's offsets first, the device's zone rules second. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LiveTvFormatTest {
    private val resources = ApplicationProvider.getApplicationContext<android.content.Context>().resources
    private fun ms(text: String) = Instant.parse(text).toEpochMilli()
    private fun offsets(vararg entries: Pair<String, Int>) = TvUtcOffsets.of(entries.map { TvUtcOffset(it.first, it.second) })
    private fun format(zone: String, chosen: String?, offsets: TvUtcOffsets = TvUtcOffsets.None) =
        LiveTvFormat(resources, LiveTvFormat.zoneFor(zone), Locale.US, chosen, offsets)

    private fun program(start: String, end: String, season: Int? = null, episode: Int? = null, subtitle: String? = null) =
        TvProgram(id = "p", startAt = start, endAt = end, title = "Title", subtitle = subtitle, seasonNumber = season, episodeNumber = episode)

    // U+202F and U+00A0 stand between the time and "PM" on newer platforms.
    private fun String.plain() = replace('\u202F', ' ').replace('\u00A0', ' ')

    @Test
    fun aTimeIsWrittenAtTheServersOffsetWhateverTheDeviceKnowsOfTheZone() {
        val six = ms("2026-01-02T18:00:00Z")
        // The device holds old rules for the zone: the server says +02:00, the device would say +01:00.
        val stale = format("Europe/Berlin", "Europe/Berlin", offsets("2026-01-02T17:00:00Z" to 7200))
        assertEquals("8:00 PM", stale.time(six).plain())
        // A zone name the device has never heard of: its own zone is the only thing it could fall back on.
        val unknown = LiveTvFormat(resources, ZoneId.of("UTC"), Locale.US, "Mars/Olympus_Mons", offsets("2026-01-02T17:00:00Z" to -12600))
        assertEquals("2:30 PM", unknown.time(six).plain())
        assertTrue(unknown.showsZoneLine)
        assertEquals("Mars/Olympus Mons", unknown.zoneName())
        assertEquals("-03:30", unknown.playerZoneId(six))
    }

    @Test
    fun aRangeNamesItsZoneOnlyWhereThatIsNotTheDevices() {
        val eight = ms("2026-01-02T20:00:00Z")
        fun range(f: LiveTvFormat, start: Long = eight) = f.zonedTimeRange(start, start + 3_600_000).plain()
        assertEquals("8:00 PM – 9:00 PM", range(LiveTvFormat(resources, ZoneId.of("UTC"), Locale.US)))
        assertEquals("9:00 PM – 10:00 PM CET", range(format("Europe/Berlin", "Europe/Berlin")))
        val unknown = LiveTvFormat(resources, ZoneId.of("UTC"), Locale.US, "Mars/Olympus_Mons", offsets("2026-01-02T17:00:00Z" to -12600))
        assertEquals("4:30 PM – 5:30 PM GMT-3:30", range(unknown))
        // An hour that comes twice: without its zone the program would end when it starts.
        assertEquals("2:30 AM CEST – 2:30 AM CET", range(format("Europe/Berlin", "Europe/Berlin"), ms("2026-10-25T00:30:00Z")))
    }

    @Test
    fun anOffsetChangeInsideTheWindowMovesTimesAndDaysFromItsInstantOn() {
        val change = "2026-03-29T01:00:00Z"
        val f = format("UTC", "Europe/Berlin", offsets("2026-03-28T22:00:00Z" to 3600, change to 7200))
        assertEquals("1:59 AM", f.time(ms(change) - 60_000).plain())
        assertEquals("3:00 AM", f.time(ms(change)).plain())
        // 22:30 UTC is still the 28th at +01:00 and 23:30 that evening; both are one day.
        assertTrue(f.sameDay(ms("2026-03-28T22:30:00Z"), ms("2026-03-28T22:59:00Z")))
        assertFalse(f.sameDay(ms("2026-03-28T22:30:00Z"), ms("2026-03-28T23:00:00Z")))
    }

    @Test
    fun withoutOffsetsOrBeforeTheirFirstInstantTheDevicesRulesForTheZoneDecide() {
        val six = ms("2026-01-02T18:00:00Z")
        // No offsets at all.
        assertEquals("7:00 PM", format("Europe/Berlin", "Europe/Berlin").time(six).plain())
        assertEquals("Europe/Berlin", format("Europe/Berlin", "Europe/Berlin").playerZoneId(six))
        // An instant before what the server described.
        assertEquals("7:00 PM", format("Europe/Berlin", "Europe/Berlin", offsets("2026-01-02T19:00:00Z" to 7200)).time(six).plain())
        val device = format("Europe/Berlin", null, offsets("2026-01-02T17:00:00Z" to 0))
        assertEquals("7:00 PM", device.time(six).plain())
        assertNull(device.playerZoneId(six))
        // A profile that follows the device names no zone.
        assertFalse(LiveTvFormat(resources, ZoneId.systemDefault(), Locale.US, null).showsZoneLine)
        assertNull(LiveTvFormat(resources, ZoneId.systemDefault(), Locale.US, null).playerZoneId(six))
    }

    @Test
    fun timeLeftRoundsUpToTheMinuteAndWholeHoursCarryNoMinutes() {
        val f = format("UTC", null)
        val now = ms("2026-01-02T18:00:00Z")
        assertEquals("2h left", f.timeLeft(now + 120 * 60_000, now))
        assertEquals("1h 29m left", f.timeLeft(now + 89 * 60_000 - 30_000, now))
        assertEquals("1m left", f.timeLeft(now + 1_000, now))
        assertNull(f.timeLeft(now, now))
        assertNull(f.timeLeft(now - 60_000, now))
    }

    @Test
    fun aCardsSecondLineIsTheEpisodeForASeriesAndGenresAndYearForAMovie() {
        val f = format("UTC", null)
        val start = "2026-01-02T18:00:00Z"
        val end = "2026-01-02T19:00:00Z"
        fun onNow(program: TvProgram, summary: TvProgramSummary?) = OnNowProgram(program, summary, ms(start), ms(end))
        assertEquals("S1 · E6 · Finding the Mirror", f.secondLine(onNow(program(start, end, 1, 6, "Finding the Mirror"), null)))
        val movie = TvProgramSummary(mediaItemId = "m", type = "movie", title = "Title", year = 2020, genres = listOf("Animation", "Family", "Comedy"))
        assertEquals("Animation · 2020", f.secondLine(onNow(program(start, end), movie)))
        val live = program(start, end).copy(categories = listOf("News"), year = 2026, rating = "G")
        assertEquals("News · 2026 · G", f.programFacts(onNow(live, null)))
        assertNull(f.secondLine(onNow(program(start, end), null)))
    }

    @Test
    fun guideDescriptionAnnouncesTheFullProgramRangeAtBothWindowEdges() {
        val f = format("UTC", null)
        val start = "2026-01-02T20:30:00Z"
        val end = "2026-01-02T21:00:00Z"
        val show = program("2026-01-02T20:15:00Z", "2026-01-02T21:15:00Z")
        val cell = GuideCell("1:0", ms(start), ms(end), TvGuideCell(start, end, TvGuideCell.STATUS_PROGRAM, show))
        val visible = GuideBlock(cell.key, cell.startMs, cell.endMs, listOf(cell))
        val spoken = f.cellDescription(TvChannel("1", "Harbor News"), visible, ms(start)).plain()
        assertTrue("8:15 PM" in spoken && "9:15 PM" in spoken, spoken)
    }

    @Test
    fun aProgramsMarkIsReadOutAfterItsTitle() {
        val f = format("UTC", null)
        val start = "2026-01-02T18:00:00Z"
        val end = "2026-01-02T19:00:00Z"
        val station = TvChannel("1", "Harbor News")
        val show = program(start, end, 1, 6).copy(isLive = true, isNew = true)
        val card = f.cardDescription(OnNowEntry(station, OnNowProgram(show, null, ms(start), ms(end)), null))
        assertTrue("Title, Live, S1 · E6" in card, card)

        val cell = GuideCell("1:0", ms(start), ms(end), TvGuideCell(start, end, TvGuideCell.STATUS_PROGRAM, show))
        val block = GuideBlock(cell.key, cell.startMs, cell.endMs, listOf(cell))
        assertTrue("Title, Live, S1 · E6" in f.cellDescription(station, block, ms(start)))
        // Before it is on, a broadcast is only what else it is.
        assertTrue("Title, New, S1 · E6" in f.cellDescription(station, block, ms(start) - 1))
    }

    @Test
    fun aCutCellStillSaysWhenItsProgramReallyBeganAndEnds() {
        val f = format("UTC", null)
        val windowStart = ms("2026-01-02T18:00:00Z")
        // The program began before the window; the cell is cut to it.
        val cut = GuideCell("1:0", windowStart, ms("2026-01-02T18:20:00Z"), TvGuideCell("2026-01-02T18:00:00Z", "2026-01-02T18:20:00Z", TvGuideCell.STATUS_PROGRAM, program("2026-01-02T17:30:00Z", "2026-01-02T18:20:00Z")))
        assertEquals(ms("2026-01-02T17:30:00Z") to ms("2026-01-02T18:20:00Z"), f.programBounds(cut))
        assertEquals(0.8f, f.programProgress(cut, ms("2026-01-02T18:10:00Z")), 0.001f)
        // A gap has only its own times.
        val gap = GuideCell("1:1", windowStart, windowStart + 600_000, TvGuideCell("2026-01-02T18:00:00Z", "2026-01-02T18:10:00Z", TvGuideCell.STATUS_UNAVAILABLE))
        assertEquals(windowStart to windowStart + 600_000, f.programBounds(gap))
    }

    @Test
    fun aRangeNamesTheZoneWhereItIsNotTheDevicesOrChangesUnderIt() {
        val start = ms("2026-01-02T18:00:00Z")
        val end = ms("2026-01-02T19:00:00Z")
        val device = LiveTvFormat(resources, ZoneId.systemDefault(), Locale.US, null)
        assertEquals(device.timeRange(start, end), device.zonedTimeRange(start, end))

        // A zone no device knows goes by the server's offset.
        val unknown = LiveTvFormat(resources, ZoneId.of("UTC"), Locale.US, "Mars/Olympus_Mons", offsets("2026-01-02T17:00:00Z" to -12600))
        assertEquals("2:30 PM – 3:30 PM GMT-3:30", unknown.zonedTimeRange(start, end).plain())

        // Clocks go back: an hour's program ends when it began.
        val back = "2026-10-25T01:00:00Z"
        val f = format("UTC", "Europe/Berlin", offsets("2026-10-24T22:00:00Z" to 7200, back to 3600))
        val (from, to) = f.zonedTimeRange(ms(back) - 30 * 60_000, ms(back) + 30 * 60_000).plain().split(" – ")
        assertTrue(from.startsWith("2:30 AM ") && to.startsWith("2:30 AM ") && from != to, "$from, $to")
    }

    @Test
    fun theDetailsDateAnEpisodeByItsAirDateAndALiveProgramThatIsNoMovieOnlyByYear() {
        val f = format("UTC", null)
        val base = program("2026-01-02T18:00:00Z", "2026-01-02T19:00:00Z").copy(categories = listOf("Drama", "drama", " ", "Crime"), year = 1995)
        fun facts(program: TvProgram, mode: String = "live", summary: TvProgramSummary? = null) = f.detailFacts(
            GuideSelection(TvChannel("1", "One", mode = mode), GuideCell("p", 0, 1, TvGuideCell("", "", TvGuideCell.STATUS_PROGRAM, program), summary)),
        ).joinToString(" · ")
        assertEquals("Drama · Crime · Aired Jan 20, 2008", facts(base.copy(airDate = "2008-01-20")))
        val released = base.copy(releaseDate = "1995-06-30", rating = "PG")
        assertEquals("Drama · Crime · 1995 · PG", facts(released))
        assertEquals("Drama · Crime · Jun 30, 1995 · PG", facts(released.copy(kind = "movie")))
        assertEquals("Mystery · Jun 30, 1995 · R · 1h 30m", facts(released, "scheduled", TvProgramSummary(genres = listOf("Mystery"), contentRating = "R", runtime = 90)))
        // A date that is none falls back to the year, and a bare program says nothing.
        assertEquals("Drama · Crime · 1995", facts(base.copy(airDate = "soon")))
        assertEquals("", facts(program("", "")))
    }

    @Test
    fun creditsNameEachKnownRoleOnceInTheOrderTheyCome() {
        val lines = creditLines(
            listOf(
                TvCredit("director", "Dee"), TvCredit("actor", "Ann", "Captain Rowe"), TvCredit("later_role", "X"),
                TvCredit("actor", "Bo"), TvCredit("actor", "Bo"), TvCredit("guest", " "),
            ),
        )
        assertEquals(listOf(listOf("Dee"), listOf("Ann", "Bo")), lines.map { line -> line.people.map { it.name } })
    }
}

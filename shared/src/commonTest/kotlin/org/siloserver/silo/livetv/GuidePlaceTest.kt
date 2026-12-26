package org.siloserver.silo.livetv

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GuidePlaceTest {
    private val hour = 60 * MINUTE

    /** 18:00; the clock in these tests is a few minutes past it. */
    private val six = guideNowViewStart(T0)
    private val view = 150 * MINUTE

    private fun blocks(vararg ends: Pair<String, Long>): List<GuideBlock> {
        var start = six - hour
        return guideBlocks(
            ends.map { (id, end) ->
                GuideCell(id, start, end, if (id == "gap") gapCell(start, end) else programCell(id, start, end)).also { start = end }
            },
            minMs = 0,
        )
    }

    private fun List<GuideBlock>.at(place: GuidePlace, nowMs: Long = T0) =
        place.timeAt(nowMs).let { at -> first { at >= it.startMs && at < it.endMs } }.cells.first().program?.id

    @Test
    fun aProgramStaysChosenThroughTheHalfHourAndNowMovesOn() {
        val row = blocks("news" to six + 2 * hour, "film" to six + 4 * hour)
        // On air since five: at 18:30 and at 19:00 the viewer is still on it, whatever hours are read.
        assertEquals("news", row.at(GuidePlace(), T0 + 30 * MINUTE))
        assertEquals("news", row.at(GuidePlace(), T0 + hour))
        assertEquals("film", row.at(GuidePlace(), six + 2 * hour))
        // A program the viewer went to stays theirs, and so does the time on screen.
        val film = GuidePlace().step(row, 1, T0, view)!!
        assertEquals("film", row.at(film, T0 + 90 * MINUTE))
        assertEquals(film.viewStartAt(T0), film.viewStartAt(T0 + 90 * MINUTE))
    }

    @Test
    fun rightAndLeftVisitEachProgramAndComeBackToNow() {
        val row = blocks("a" to six + hour, "b" to six + 2 * hour, "c" to six + 5 * hour / 2, "d" to six + 4 * hour)
        var place = GuidePlace()
        val visited = List(3) {
            place = place.step(row, 1, T0, view)!!
            val block = row.first { place.timeAt(T0) in it.startMs until it.endMs }
            assertTrue(block.startMs >= place.viewStartAt(T0) && block.endMs <= place.viewStartAt(T0) + view, "off screen")
            block.cells.first().program?.id
        }
        assertEquals(listOf<String?>("b", "c", "d"), visited)
        repeat(2) { place = place.step(row, -1, T0, view)!! }
        assertEquals("b", row.at(place))
        assertEquals(GuidePlace(), place.step(row, -1, T0, view))
        // From what is on now, Left goes to the channel.
        assertNull(GuidePlace().step(row, -1, T0, view))
    }

    @Test
    fun anEntryLongerThanTheScreenIsCrossedAScreenAtATime() {
        val row = blocks("a" to six + hour, "gap" to six + 9 * hour, "z" to six + 10 * hour)
        var place = GuidePlace().step(row, 1, T0, view)!!
        var presses = 1
        while (row.at(place) == null) {
            val before = place
            place = place.step(row, 1, T0, view)!!
            assertTrue(place.viewStartAt(T0) > before.viewStartAt(T0))
            assertTrue(place.viewStartAt(T0) - before.viewStartAt(T0) <= view)
            presses += 1
        }
        assertEquals("z", row.at(place))
        assertTrue(presses in 4..7, "$presses presses")
        while (row.at(place) != "a") place = place.step(row, -1, T0, view)!!
        assertEquals(GuidePlace(), place)
    }

    @Test
    fun timeNotReadYetIsCrossedByTheHalfHour() {
        val first = GuidePlace().step(emptyList(), 1, T0, view)!!
        assertEquals(six + 30 * MINUTE, first.timeAt(T0))
        // Past the last program read, the next press goes on into the time after it.
        val row = blocks("a" to six + hour)
        assertEquals(six + hour, GuidePlace().step(row, 1, T0, view)!!.timeAt(T0))
    }

    @Test
    fun leftStopsAtNowAlsoThroughTimeNotReadYetAndAcrossALongProgram() {
        // Nothing of the way back is read, or only the evening is, or it is one long broadcast.
        val evening = guideBlocks(listOf(GuideCell("late", six + 5 * hour, six + 6 * hour, programCell("late", six + 5 * hour, six + 6 * hour))), minMs = 0)
        for (row in listOf(emptyList(), evening, blocks("marathon" to six + 9 * hour))) {
            var place: GuidePlace? = GuidePlace(six + 5 * hour + 10 * MINUTE, six + 5 * hour)
            var presses = 0
            while (place != null && place != GuidePlace()) {
                assertTrue(place.timeAt(T0) > T0 && presses++ < 20, "went past now: $place")
                place = place.step(row, -1, T0, view)
            }
            assertEquals(GuidePlace(), place)
            assertNull(GuidePlace().step(row, -1, T0, view))
        }
        // From yesterday, Right stops there as well.
        val before = GuidePlace(six - 10 * MINUTE, six - hour)
        assertEquals(GuidePlace(), before.step(emptyList(), 1, T0, view))
    }

    @Test
    fun theHoursReadFollowTheViewAndStayInsideWhatTheServerKeeps() {
        val held = guideWindowStart(T0)
        // Two half hours pass at Now: the hours held still do.
        assertEquals(held, guideHoursFor(six + hour, six + hour + view, held, T0 + hour))
        // Six hours on, others are read, with room on both sides of the screen.
        val later = guideHoursFor(six + 6 * hour, six + 6 * hour + view, held, T0)
        assertTrue(later + 30 * MINUTE <= six + 6 * hour && later + GUIDE_WINDOW_MS >= six + 6 * hour + view + 30 * MINUTE)

        val end = clampGuideView(Long.MAX_VALUE / 2, view, T0)
        val last = guideHoursFor(end, end + view, held, T0)
        assertTrue(last + GUIDE_WINDOW_MS <= T0 + GUIDE_FUTURE_LIMIT_MS)
        // Everything on screen at the very end can be read, wherever in its half hour the clock is.
        for (now in listOf(six, six + 29 * MINUTE, T0)) {
            val far = clampGuideView(Long.MAX_VALUE / 2, view, now)
            assertTrue(guideHoursFor(far, far + view, held, now) + GUIDE_WINDOW_MS >= far + view)
            var place = GuidePlace(far, far)
            repeat(5) { place = place.step(emptyList(), 1, now, view) ?: place }
            assertTrue(place.timeAt(now) < far + view)
        }
        // There, asking again does not ask for other hours for ever.
        assertEquals(last, guideHoursFor(end, end + view, last, T0))
    }
}

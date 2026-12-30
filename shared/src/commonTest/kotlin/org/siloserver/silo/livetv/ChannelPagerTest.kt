package org.siloserver.silo.livetv

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.network.ApiResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a screen can rely on while it scrolls a lineup it never holds: 20,000 channels unless a test says otherwise. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChannelPagerTest {
    private class Lineup(scope: TestScope) {
        var channels = List(20_000) { "ch$it" }
        var revision = "a"
        var gate: CompletableDeferred<Unit>? = null
        /** Holds only the answers that say where a channel is now. */
        var lookupGate: CompletableDeferred<Unit>? = null
        var offline = false
        /** So many answers say that the search is not finished. */
        var partialAnswers = 0
        /** The most rows a page holds, as when the server's size limit cuts it. */
        var pageCut = Int.MAX_VALUE
        val asks = mutableListOf<ListAsk>()
        val pager = ChannelPager<OnNowEntry>(scope.backgroundScope) { ask ->
            asks += ask
            val answer = answer(ask)
            gate?.await()
            if (ask.around != null) lookupGate?.await()
            answer
        }

        private fun answer(ask: ListAsk): ApiResult<ListPage<OnNowEntry>> {
            if (offline) return ApiResult.NetworkError(IllegalStateException("offline"))
            val offset = if (ask.around == null) ask.offset else {
                val at = channels.indexOf(ask.around)
                if (at < 0) return notFound()
                (at - ask.limit / 2).coerceAtLeast(0)
            }
            val rows = channels.drop(offset).take(minOf(ask.limit, pageCut)).map { OnNowEntry(tvChannel(it), null, null) }
            return ApiResult.Success(ListPage(offset, channels.size, rows, revision, partial = partialAnswers-- > 0))
        }

        val window get() = pager.state.value.window!!
        fun shown(index: Int) = window[index]?.channel?.id
    }

    private fun lineup(block: suspend TestScope.(Lineup) -> Unit) = runTest {
        val lineup = Lineup(this)
        lineup.pager.setActive(true)
        runCurrent()
        lineup.pager.look(0, 8)
        runCurrent()
        block(lineup)
    }

    @Test
    fun oneShortPageShowsTheFirstScreenAndScrollingNeverHoldsTheLineup() = lineup { list ->
        assertEquals(1, list.asks.size)
        assertEquals(20_000, list.window.total)
        assertEquals("ch8", list.shown(8))

        for (first in 0..2_000 step 5) {
            list.pager.look(first, first + 8)
            runCurrent()
            assertEquals("ch$first", list.shown(first))
            assertEquals("ch${first + 8}", list.shown(first + 8))
            assertTrue(list.window.items.size <= LIST_HELD)
        }
        // Forty rows a page, each read once.
        assertTrue(list.asks.size <= 2_020 / LIST_PAGE + 2, "${list.asks.size} reads")
    }

    @Test
    fun aFlingFarDownReadsOnlyWhereItStops() = lineup { list ->
        val before = list.asks.size
        list.pager.look(12_000, 12_008)
        runCurrent()
        assertEquals("ch12000", list.shown(12_000))
        assertEquals(before + 1, list.asks.size)

        // Past the last row there is nothing to wait for.
        list.pager.look(19_991, 19_999)
        runCurrent()
        assertEquals("ch19999", list.shown(19_999))
        assertEquals(20_000, list.window.end)
    }

    @Test
    fun aLineupThatChangesUnderTheViewerKeepsTheirRowsAndMovesWithThem() = lineup { list ->
        list.pager.look(500, 508, anchor = 503)
        runCurrent()
        val before = list.asks.size

        // Three channels appear above; the rows stay on screen while the answer is on its way.
        list.channels = listOf("new1", "new2", "new3") + list.channels
        list.revision = "b"
        list.gate = CompletableDeferred()
        list.pager.refresh()
        runCurrent()
        assertEquals("ch503", list.shown(503))
        list.gate!!.complete(Unit)
        list.gate = null
        runCurrent()

        assertEquals(3, list.window.move.by)
        assertEquals("ch503", list.shown(506))
        assertEquals(before + 1, list.asks.size)
    }

    @Test
    fun aChannelMovedFarAwayIsFoundAgainAndOneThatLeftGivesItsPlaceToTheNext() = lineup { list ->
        list.pager.look(500, 508)
        runCurrent()
        list.channels = List(3_000) { "new$it" } + list.channels
        list.revision = "b"
        list.pager.refresh()
        runCurrent()
        assertEquals(3_000, list.window.move.by)
        assertEquals("ch500", list.shown(3_500))

        list.channels = list.channels - "ch500"
        list.revision = "c"
        list.pager.refresh()
        runCurrent()
        assertEquals(3_000, list.window.move.by)
        assertEquals("ch501", list.shown(3_500))

        // Most of the lineup goes: the last rows are shown, not an empty list.
        list.channels = List(50) { "left$it" }
        list.revision = "d"
        list.pager.refresh()
        runCurrent()
        assertEquals(50, list.window.total)
        assertEquals("left49", list.shown(49))
    }

    @Test
    fun aLookupAnsweredLateLeavesTheViewerOnTheChannelTheyWentToMeanwhile() {
        // Nothing moved in the list, or three channels appeared above.
        for (added in listOf(0, 3)) lineup { list ->
            list.channels = List(added) { "new$it" } + list.channels
            list.revision = "b"
            // The next page is of the changed list and does not hold the viewer's row.
            val lookup = CompletableDeferred<Unit>()
            list.lookupGate = lookup
            list.pager.look(22, 30)
            runCurrent()
            assertEquals("ch22", list.asks.last().around)

            list.pager.look(35, 43)
            lookup.complete(Unit)
            runCurrent()
            assertEquals(added, list.window.move.by)
            assertEquals("ch35", list.shown(35 + added))
        }
    }

    @Test
    fun aViewerWhoWentPastWhatALateLookupFoundIsLookedUpAgainAndNeverThrownBack() = lineup { list ->
        list.pager.look(40, 48)
        runCurrent()
        list.channels = List(30) { "new$it" } + list.channels
        list.revision = "b"
        var lookup = CompletableDeferred<Unit>()
        list.lookupGate = lookup
        list.pager.refresh()
        runCurrent()
        assertEquals("ch40", list.asks.last().around)

        // Their channel is among the rows held, and not among those around the one asked about.
        list.pager.look(75, 83)
        list.lookupGate = null
        lookup.complete(Unit)
        runCurrent()
        assertEquals(30, list.window.move.by)
        assertEquals("ch75", list.shown(105))

        // Gone on to rows never read, they are on no channel yet: the list stays where they took it.
        list.channels = List(30) { "newer$it" } + list.channels
        list.revision = "c"
        lookup = CompletableDeferred()
        list.lookupGate = lookup
        list.pager.refresh()
        runCurrent()
        assertEquals("ch75", list.asks.last().around)
        list.pager.look(4_000, 4_008)
        lookup.complete(Unit)
        runCurrent()
        assertEquals(30, list.window.move.by)
        assertEquals(list.channels[4_000], list.shown(4_000))
    }

    @Test
    fun aFailedReadKeepsTheRowsAndIsTriedAgainByItself() = lineup { list ->
        list.offline = true
        list.pager.look(35, 43)
        runCurrent()
        assertTrue(list.pager.state.value.failed)
        assertEquals("ch35", list.shown(35))
        assertNull(list.shown(43))

        list.offline = false
        advanceTimeBy(2_001)
        assertEquals("ch43", list.shown(43))
        assertEquals(false, list.pager.state.value.failed)
    }

    @Test
    fun aLongWaitAfterFailuresEndsWhenTheServerMayAnswerAgain() {
        // What ends the wait, and how long the rows may still take.
        val wakes = listOf<Pair<Long, (ChannelPager<OnNowEntry>) -> Unit>>(
            0L to { it.retry() },
            0L to { it.refresh() },
            0L to { it.setActive(false); it.setActive(true) },
            // Someone scrolling over empty rows must not send a read for each of them.
            2_000L to { it.look(201, 209) },
        )
        for ((waitMs, wake) in wakes) lineup { list ->
            list.offline = true
            list.pager.look(200, 208)
            // The sixth try failed at 60 seconds: the next one is half a minute away.
            advanceTimeBy(61_000)
            list.offline = false
            val before = list.asks.size
            wake(list.pager)
            advanceTimeBy(waitMs + 1)
            assertEquals("ch201", list.shown(201))
            assertTrue(list.asks.size - before <= 3, "${list.asks.size - before} reads")
        }
    }

    @Test
    fun aRefreshOnItsWayIsNotLostWhenItsReadStartsOver() = lineup { list ->
        list.gate = CompletableDeferred()
        list.pager.refresh()
        runCurrent()
        list.gate = null
        val before = list.asks.size
        list.pager.retry()
        runCurrent()
        assertEquals(before + 1, list.asks.size)
        assertEquals(false, list.pager.state.value.loading)
    }

    @Test
    fun aPageTheServerCutShortLeavesNoHoleBehindIt() = lineup { list ->
        list.pager.look(6_000, 6_008)
        runCurrent()
        list.pageCut = 7
        // Back up: the page before the rows held must reach them.
        for (first in 5_990 downTo 5_800 step 10) {
            list.pager.look(first, first + 8)
            runCurrent()
            (first..first + 8).forEach { assertEquals("ch$it", list.shown(it)) }
        }
    }

    @Test
    fun aListOpensAtTheChannelPlayingOrAtItsTopWhenItDoesNotHoldIt() = lineup { list ->
        list.pager.open("ch9000")
        runCurrent()
        assertEquals("ch9000", list.shown(list.window.move.by))

        list.pager.open("elsewhere")
        runCurrent()
        assertEquals(0, list.window.move.by)
        assertEquals("ch0", list.shown(0))
    }

    @Test
    fun comingBackFromAChannelTheListDoesNotHoldKeepsTheViewersPlace() = lineup { list ->
        list.pager.look(300, 308, anchor = 304)
        runCurrent()
        list.pager.setActive(false)
        list.pager.goTo("elsewhere")
        list.pager.goTo("nowhere")
        list.pager.setActive(true)
        runCurrent()
        assertEquals(304, list.window.move.by)
        assertEquals("ch304", list.shown(304))
        // The rows are as old as the visit: they are read again.
        assertNull(list.asks.last().around)
    }

    @Test
    fun anotherListOnTheSameRowsOfTheScreenIsStillReadForAllOfThem() = lineup { list ->
        // The screen shows rows 0 to 8 before and after, so it has nothing new to say.
        list.pager.open()
        runCurrent()
        list.pager.refreshScreen()
        runCurrent()
        assertEquals(ListAsk(0, 9), list.asks.last())

        list.pager.open("ch9000")
        runCurrent()
        list.pager.refreshScreen()
        runCurrent()
        assertEquals(ListAsk(9_000, 9), list.asks.last())
    }

    @Test
    fun aSearchTheServerIsStillFillingIsAskedAgainUntilItIsDone() = lineup { list ->
        list.channels = emptyList()
        list.partialAnswers = 3
        list.pager.open()
        runCurrent()
        assertTrue(list.pager.state.value.partial)
        assertEquals(0, list.window.total)

        // The third answer has the first find. It is shown while the rest is still on its way.
        advanceTimeBy(1_501)
        list.channels = listOf("comet")
        advanceTimeBy(1_501)
        assertEquals("comet", list.shown(0))
        assertTrue(list.pager.state.value.partial)
        advanceTimeBy(1_501)
        assertFalse(list.pager.state.value.partial)
        val asked = list.asks.size
        advanceTimeBy(60_000)
        assertEquals(asked, list.asks.size)
    }

    @Test
    fun aSearchThatNeverFinishesIsGivenUpAfterHalfAMinute() = lineup { list ->
        list.channels = emptyList()
        list.partialAnswers = Int.MAX_VALUE
        list.pager.open()
        advanceTimeBy(29_000)
        assertTrue(list.pager.state.value.partial)
        advanceTimeBy(3_000)
        assertFalse(list.pager.state.value.partial)
        val asked = list.asks.size
        advanceTimeBy(60_000)
        assertEquals(asked, list.asks.size)
        // Another search starts over.
        list.pager.open()
        runCurrent()
        assertTrue(list.pager.state.value.partial)
    }

    @Test
    fun offScreenNothingIsRead() = lineup { list ->
        list.pager.setActive(false)
        val before = list.asks.size
        list.pager.refresh()
        list.pager.look(300, 308)
        runCurrent()
        assertEquals(before, list.asks.size)

        list.pager.setActive(true)
        runCurrent()
        assertNotNull(list.shown(300))
    }
}

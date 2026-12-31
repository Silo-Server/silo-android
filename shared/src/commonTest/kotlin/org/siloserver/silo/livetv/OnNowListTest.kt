package org.siloserver.silo.livetv

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.livetv.TvListPosition
import org.siloserver.silo.model.livetv.TvProgramKind
import org.siloserver.silo.network.ApiResult
import kotlin.test.Test
import kotlin.test.assertEquals

/** The list of channels under the player, which no guide keeps up to date for it. */
@OptIn(ExperimentalCoroutinesApi::class)
class OnNowListTest {
    @Test
    fun anOpenListFollowsWhatTheServerSaysChangedAndAClosedOneReadsNothing() = runTest {
        val api = FakeLiveTvApi()
        var title = "news"
        api.onNowAnswer = { ApiResult.Success(onNowPage(listOf(onNowItem("1", title)))) }
        val store = LiveTvStore(api, FakeLiveTvSettings(), backgroundScope, { T0 + testScheduler.currentTime }, noFrames)
        val list = OnNowList(store, backgroundScope, { T0 + testScheduler.currentTime }) { filter, ask -> store.onNow(filter, ask, null) }
        list.setActive(true)
        runCurrent()
        assertEquals("news", list.state.value.window!![0]?.now?.program?.id)

        title = "film"
        store.onFrame(TvFrame(TvFrame.Kind.Event, TvFrame.GUIDE_CHANGED, "rev"))
        runCurrent()
        assertEquals("film", list.state.value.window!![0]?.now?.program?.id)

        store.deviceClockChanged()
        runCurrent()
        assertEquals(3, api.count("on-now"))

        list.setActive(false)
        store.onFrame(TvFrame(TvFrame.Kind.Event, TvFrame.GUIDE_CHANGED, "rev"))
        runCurrent()
        assertEquals(3, api.count("on-now"))
    }

    @Test
    fun aClockSetBackDoesNotStopTheListFromFollowingItsPrograms() = runTest {
        var setBackMs = 0L
        val serverNow = { T0 + testScheduler.currentTime }
        val now = { serverNow() - setBackMs }
        val api = FakeLiveTvApi()
        api.onNowAnswer = {
            val slot = (serverNow() - T0) / (5 * MINUTE)
            val item = onNowItem("1", "p$slot", startMs = T0 + slot * 5 * MINUTE, endMs = T0 + (slot + 1) * 5 * MINUTE)
            ApiResult.Success(onNowPage(listOf(item), serverNowMs = serverNow()))
        }
        val store = LiveTvStore(api, FakeLiveTvSettings(), backgroundScope, now, noFrames)
        val list = OnNowList(store, backgroundScope, now) { filter, ask -> store.onNow(filter, ask, null) }
        list.setActive(true)
        advanceTimeBy(5 * MINUTE + 2_000)
        assertEquals("p1", list.state.value.window!![0]?.now?.program?.id)

        setBackMs = 60 * MINUTE
        store.deviceClockChanged()
        advanceTimeBy(5 * MINUTE)
        assertEquals("p2", list.state.value.window!![0]?.now?.program?.id)
    }

    @Test
    fun comingBackAfterAProgramEndedReadsTheRowsOnce() = runTest {
        val api = FakeLiveTvApi()
        val now = { T0 + testScheduler.currentTime }
        api.onNowAnswer = {
            val slot = (now() - T0) / (5 * MINUTE)
            val item = onNowItem("1", "p$slot", startMs = T0 + slot * 5 * MINUTE, endMs = T0 + (slot + 1) * 5 * MINUTE)
            ApiResult.Success(onNowPage(listOf(item), serverNowMs = now()))
        }
        val store = LiveTvStore(api, FakeLiveTvSettings(), backgroundScope, now, noFrames)
        val list = OnNowList(store, backgroundScope, now) { filter, ask -> store.onNow(filter, ask, null) }
        list.setActive(true)
        runCurrent()
        list.setActive(false)
        advanceTimeBy(6 * MINUTE)

        val answer = CompletableDeferred<Unit>()
        api.onNowGate = answer
        list.setActive(true)
        runCurrent()
        answer.complete(Unit)
        advanceTimeBy(30_000)
        assertEquals("p1", list.state.value.window!![0]?.now?.program?.id)
        assertEquals(2, api.count("on-now"))

        advanceTimeBy(4 * MINUTE)
        assertEquals("p2", list.state.value.window!![0]?.now?.program?.id)
    }

    @Test
    fun rowsReadForOneProfileNeverStandBesideThoseOfTheNext() = runTest {
        val api = FakeLiveTvApi()
        // Both profiles have the same lineup at the same revision, and their own favorites.
        var favorite = true
        api.onNowAnswer = { query ->
            val items = (query.offset until query.offset + query.limit).map {
                onNowItem("$it", "p").let { item -> item.copy(channel = item.channel.copy(favorite = favorite)) }
            }
            ApiResult.Success(onNowPage(items).copy(position = TvListPosition(query.offset, 20_000)))
        }
        val now = { T0 + testScheduler.currentTime }
        val store = LiveTvStore(api, FakeLiveTvSettings(), backgroundScope, now, noFrames)
        val list = OnNowList(store, backgroundScope, now) { filter, ask -> store.onNow(filter, ask, null) }
        list.setActive(true)
        runCurrent()

        val late = CompletableDeferred<Unit>()
        api.onNowGate = late
        list.look(30, 38)
        runCurrent()
        api.onNowGate = null
        favorite = false
        store.reset()
        late.complete(Unit)
        advanceTimeBy(10_000)

        val rows = list.state.value.window!!.items
        assertEquals("38", list.state.value.window!![38]?.channel?.id)
        assertEquals(emptyList(), rows.filter { it.channel.favorite }.map { it.channel.id })
    }

    @Test
    fun aListOfOneTypeIsReadAgainByTheClockAndKeepsItsRowsThroughAnUnfinishedAnswer() = runTest {
        val api = FakeLiveTvApi()
        var channels = listOf("1", "2")
        var partial = false
        val kinds = mutableSetOf<TvProgramKind?>()
        api.onNowAnswer = { query ->
            kinds += query.programKind
            // No program on screen ends while the test runs.
            val items = channels.map { onNowItem(it, "p", endMs = T0 + 600 * MINUTE) }
            ApiResult.Success(onNowPage(items).copy(position = TvListPosition(0, items.size), searchRevision = "$channels", searchPartial = partial))
        }
        val now = { T0 + testScheduler.currentTime }
        val store = LiveTvStore(api, FakeLiveTvSettings(), backgroundScope, now, noFrames)
        val list = OnNowList(store, backgroundScope, now) { filter, ask -> store.onNow(filter, ask, null) }
        fun shown() = list.state.value.window?.items?.map { it.channel.id }
        list.open(ListFilter(kind = TvProgramKind.Movie))
        list.setActive(true)
        runCurrent()
        assertEquals(listOf("1", "2"), shown())
        assertEquals(setOf<TvProgramKind?>(TvProgramKind.Movie), kinds)

        channels = listOf("1", "2", "3")
        advanceTimeBy(31_000)
        assertEquals(listOf("1", "2", "3"), shown())

        // The server had no time to look: that says nothing about the channels.
        channels = emptyList()
        partial = true
        advanceTimeBy(30_000)
        assertEquals(listOf("1", "2", "3"), shown())
        partial = false
        advanceTimeBy(2_000)
        assertEquals(emptyList(), shown())

        // Without a type nothing is read by the clock.
        list.open(ListFilter())
        runCurrent()
        val reads = api.count("on-now")
        advanceTimeBy(5 * MINUTE)
        assertEquals(reads, api.count("on-now"))
    }
}

package org.siloserver.silo.viewmodel

import org.siloserver.silo.model.livetv.TvProgramSummary
import org.siloserver.silo.model.livetv.TvGuideCell
import kotlinx.coroutines.flow.first
import androidx.lifecycle.ViewModelStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.siloserver.silo.livetv.FakeLiveTvApi
import org.siloserver.silo.livetv.FakeLiveTvSettings
import org.siloserver.silo.livetv.GuideCell
import org.siloserver.silo.livetv.tvChannel
import kotlinx.coroutines.launch
import org.siloserver.silo.livetv.GuideView
import org.siloserver.silo.livetv.GuideViewPreference
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.livetv.onNowItem
import org.siloserver.silo.livetv.onNowPage
import org.siloserver.silo.livetv.MINUTE
import org.siloserver.silo.livetv.T0
import org.siloserver.silo.livetv.TvFrame
import org.siloserver.silo.livetv.guidePage
import org.siloserver.silo.livetv.guideWindowStart
import org.siloserver.silo.livetv.noFrames
import org.siloserver.silo.model.livetv.TvGuideQuery
import org.siloserver.silo.model.livetv.TvListPosition
import org.siloserver.silo.model.livetv.TvOnNowQuery
import org.siloserver.silo.model.livetv.TvCapabilities
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.repository.CatalogRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LiveTvGuideViewModelTest {
    private class Rig(scope: TestScope) {
        /** Time the device spent asleep: the clock moved, no timer counted it. */
        var sleptMs = 0L
        val clock = { T0 + scope.testScheduler.currentTime + sleptMs }
        val api = FakeLiveTvApi()
        val queries = mutableListOf<TvGuideQuery>()
        val settings = FakeLiveTvSettings()
        val store = LiveTvStore(api, settings, scope.backgroundScope, clock, noFrames)

        /** What this device remembers of the view; the grid's tests start on the grid. */
        var remembered: GuideView? = GuideView.FullGuide
        val preference = object : GuideViewPreference {
            override fun read() = remembered
            override fun write(view: GuideView) {
                remembered = view
            }
        }
        lateinit var viewModel: LiveTvGuideViewModel
        val state get() = viewModel.state.value

        /** The server says the schedule changed. */
        suspend fun changed() = store.onFrame(TvFrame(TvFrame.Kind.Event, TvFrame.GUIDE_CHANGED, api.revision))

        init {
            api.guideAnswer = { query ->
                queries += query
                ApiResult.Success(guidePage(emptyList(), query.startMs, query.endMs, serverNowMs = clock(), revision = api.revision))
            }
        }
    }

    private fun guide(
        remembered: GuideView? = GuideView.FullGuide,
        /** Scripts the server before the guide opens. */
        server: (Rig) -> Unit = {},
        block: suspend TestScope.(Rig) -> Unit,
    ) = runTest {
        // Runs a launch at once, as viewModelScope does on a device: what a read's start wakes runs before that start returns.
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val client = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
        val holder = ViewModelStore()
        try {
            val rig = Rig(this)
            rig.remembered = remembered
            server(rig)
            rig.viewModel = LiveTvGuideViewModel(rig.store, CatalogRepository(CatalogApi(client)), rig.clock, rig.preference)
            holder.put("guide", rig.viewModel)
            runCurrent()
            block(rig)
        } finally {
            holder.clear()
            client.close()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun playerGuideIsTemporaryAndLiveDetailsDoNotRequireALibraryItem() = guide(remembered = GuideView.OnNow) { rig ->
        rig.viewModel.showView(GuideView.FullGuide)
        runCurrent()
        assertEquals(GuideView.OnNow, rig.remembered)
        assertEquals(GuideView.FullGuide, rig.state.view)
        val reads = rig.queries.size
        rig.viewModel.setView(GuideView.FullGuide)
        runCurrent()
        assertEquals(GuideView.FullGuide, rig.remembered)
        assertEquals(reads, rig.queries.size)
        val program = org.siloserver.silo.livetv.program("show").copy(mediaItemId = null)
        rig.api.programAnswer = { ApiResult.Success(program.copy(description = "From the station")) }
        val slot = org.siloserver.silo.model.livetv.TvGuideCell(program.startAt, program.endAt, "program", program)
        rig.viewModel.select(tvChannel("1").copy(mode = "live"), GuideCell("cell", T0, T0 + MINUTE, slot))
        runCurrent()
        assertEquals("From the station", rig.state.selection?.cell?.program?.description)
        assertEquals(false, rig.state.selection?.itemFailed)
    }

    @Test
    fun theClockPassingTheHalfHourReadsNothingAndOtherHoursAreReadWhenTheyComeOnScreen() = guide { rig ->
        val view = 150 * MINUTE
        fun look(fromMs: Long) = rig.viewModel.lookAtGrid(0, 6, fromMs, fromMs + view)
        val opened = guideWindowStart(T0)
        assertEquals(opened, rig.queries.single().startMs)

        // At Now the screen moves with the clock, inside the hours already read.
        look(opened + 30 * MINUTE)
        look(opened + 90 * MINUTE)
        runCurrent()
        assertEquals(1, rig.queries.size)

        // Seven hours pass with the device asleep, or the viewer goes there.
        look(opened + 450 * MINUTE)
        runCurrent()
        assertEquals(2, rig.queries.size)
        assertTrue(rig.queries.last().startMs < opened + 450 * MINUTE)
        assertTrue(rig.queries.last().endMs > opened + 450 * MINUTE + view)
    }

    @Test
    fun theAnswerForHoursTheViewerLeftIsNotWaitedFor() = guide { rig ->
        val opened = guideWindowStart(T0)
        val late = CompletableDeferred<Unit>()
        rig.api.guideGate = late
        rig.changed()
        runCurrent()
        assertEquals(opened, rig.queries.last().startMs)
        rig.api.guideGate = null
        rig.api.guideAnswer = { query ->
            rig.queries += query
            val row = org.siloserver.silo.model.livetv.TvGuideRow(tvChannel("1"), emptyList())
            ApiResult.Success(guidePage(listOf(row), query.startMs, query.endMs, revision = rig.api.revision))
        }

        val before = rig.queries.size
        val there = opened + 20 * 60 * MINUTE
        rig.viewModel.lookAtGrid(0, 6, there, there + 150 * MINUTE)
        runCurrent()
        assertEquals(1, rig.queries.size - before)
        val row = rig.state.guide!![0]!!
        assertTrue(there >= row.startMs && there + 150 * MINUTE <= row.endMs)
        late.complete(Unit)
        runCurrent()
        assertEquals(row, rig.state.guide!![0])
    }

    @Test
    fun whileOffScreenTheGuideReadsNothingAndComingBackReadsOnce() = guide { rig ->
        val before = rig.queries.size
        rig.viewModel.paused()

        repeat(3) {
            rig.store.onFrame(TvFrame(TvFrame.Kind.Event, TvFrame.GUIDE_CHANGED, null))
            runCurrent()
        }
        assertEquals(before, rig.queries.size)

        rig.viewModel.resumed()
        runCurrent()
        assertEquals(before + 1, rig.queries.size)
    }

    @Test
    fun aFilterWhoseCollectionWasHiddenElsewhereFallsBackToAllAndReadsAllChannels() = guide { rig ->
        rig.viewModel.setFilter(GuideFilter.Collection("col"))
        runCurrent()
        assertEquals("col", rig.queries.last().collectionId)

        // Hidden from the manage view, not through the filter's own Hide.
        rig.store.setCollectionHidden("col", hidden = true)
        runCurrent()

        assertEquals(GuideFilter.All, rig.state.filter)
        // The rows on screen are read for All, not left as the hidden collection's.
        assertNull(rig.queries.last().collectionId)
    }

    @Test
    fun aFailedReadForANewFilterShowsTheFailureNotTheRowsOfTheFilterBefore() = guide { rig ->
        rig.api.guideAnswer = { query ->
            if (query.favoritesOnly) ApiResult.NetworkError(IllegalStateException("offline"))
            else ApiResult.Success(guidePage(listOf(org.siloserver.silo.model.livetv.TvGuideRow(org.siloserver.silo.livetv.tvChannel("1"), emptyList())), query.startMs, query.endMs, revision = rig.api.revision))
        }
        rig.changed()
        runCurrent()
        assertEquals(1, rig.state.guide?.items?.size)

        rig.viewModel.setFilter(GuideFilter.Favorites)
        runCurrent()

        // No rows of All under the Favorites chip; the screens show Retry for a guide that is not there.
        assertNull(rig.state.guide)
        assertEquals(true, rig.state.failed)

        // A refresh that fails keeps the rows it was refreshing.
        rig.viewModel.setFilter(GuideFilter.All)
        runCurrent()
        rig.api.guideAnswer = { ApiResult.NetworkError(IllegalStateException("offline")) }
        rig.changed()
        runCurrent()
        assertEquals(1, rig.state.guide?.items?.size)
    }

    @Test
    fun aGuideOpenedWithoutANetworkFillsAtOnceWhenThereIsOne() {
        for (view in GuideView.entries) guide(remembered = view, server = { rig ->
            rig.api.offline = true
            rig.api.onNowAnswer = { ApiResult.Success(onNowPage(listOf(onNowItem("1", "p1")))) }
            rig.api.guideAnswer = { query ->
                val row = org.siloserver.silo.model.livetv.TvGuideRow(tvChannel("1"), emptyList())
                ApiResult.Success(guidePage(listOf(row), query.startMs, query.endMs))
            }
        }) { rig ->
            // The sixth try failed at 60 seconds: the next one is half a minute away.
            advanceTimeBy(61_000)
            assertEquals(true, if (view == GuideView.OnNow) rig.state.onNowFailed else rig.state.failed)
            assertEquals(false, rig.state.lineup.loaded)

            rig.api.offline = false
            rig.store.networkReturned()
            runCurrent()
            assertEquals(1, if (view == GuideView.OnNow) rig.state.onNow?.total else rig.state.guide?.total)
            assertEquals(true, rig.state.lineup.loaded)
        }
    }

    // -- The two views --

    @Test
    fun aDeviceThatRemembersNothingLandsOnTheFullGuideAndTheChoiceIsRemembered() = guide(remembered = null) { rig ->
        assertEquals(GuideView.FullGuide, rig.state.view)
        // The grid asks for artwork with its programs.
        assertEquals(true, rig.queries.single().includeSummary)
        // The cards are not read behind the grid.
        assertEquals(0, rig.api.count("on-now"))

        rig.viewModel.setView(GuideView.OnNow)
        runCurrent()

        assertEquals(GuideView.OnNow, rig.remembered)
        assertEquals(1, rig.api.count("on-now"))
        assertEquals(1, rig.queries.size)
    }

    @Test
    fun aDeviceThatChoseTheFullGuideOpensOnIt() = guide(remembered = GuideView.FullGuide) { rig ->
        assertEquals(GuideView.FullGuide, rig.state.view)
        assertEquals(0, rig.api.count("on-now"))
    }

    @Test
    fun onNowIsReadForTheFilterAndAChannelWithNothingOnKeepsItsPlace() = guide(remembered = GuideView.OnNow) { rig ->
        val asked = mutableListOf<Pair<String?, Boolean>>()
        rig.api.onNowAnswer = { query ->
            asked += query.collectionId to query.favoritesOnly
            ApiResult.Success(onNowPage(listOf(onNowItem("1", "p1"), onNowItem("2", null), onNowItem("3", "p3"))))
        }

        rig.viewModel.setFilter(GuideFilter.Favorites)
        runCurrent()

        assertEquals("" to true, asked.last().let { (it.first ?: "") to it.second })
        val items = rig.state.onNow!!.items
        assertEquals(listOf("1", "2", "3"), items.map { it.channel.id })
        assertNull(items[1].now)
    }

    @Test
    fun aScheduleEventReadsOnNowAgainAndSoDoesAnEventAtTheSameRevisionRightAfterAnOwnFavorite() = guide(remembered = GuideView.OnNow) { rig ->
        rig.api.onNowAnswer = { ApiResult.Success(onNowPage(listOf(onNowItem("1", "p1")), revision = rig.api.revision)) }
        rig.changed()
        runCurrent()
        val before = rig.api.count("on-now")

        rig.store.onFrame(TvFrame(TvFrame.Kind.Event, TvFrame.GUIDE_CHANGED, rig.api.revision))
        runCurrent()
        assertEquals(before + 1, rig.api.count("on-now"))

        // The star turns at once, and the write reads On Now again.
        rig.viewModel.toggleFavorite(rig.state.onNow!!.items.single().channel)
        runCurrent()
        val afterWrite = rig.api.count("on-now")
        // The server folded a schedule rebuild into a guide event at the revision the write left.
        rig.store.onFrame(TvFrame(TvFrame.Kind.Event, TvFrame.GUIDE_CHANGED, rig.api.revision))
        runCurrent()
        assertEquals(afterWrite + 1, rig.api.count("on-now"))
    }

    @Test
    fun onlyTheCardsOnScreenAreReadAgainAndOnlyWhenOneOfTheirProgramsEnds() {
        val asked = mutableListOf<TvOnNowQuery>()
        guide(remembered = GuideView.OnNow, server = { rig ->
            rig.api.onNowAnswer = { query ->
                asked += query
                val now = rig.clock()
                val items = (query.offset until minOf(query.offset + query.limit, 20_000)).map { index ->
                    when {
                        // Somewhere in a long lineup a program ends every few seconds.
                        index >= 20 -> onNowItem("$index", "c${now / 10_000}", startMs = now, endMs = now + 10_000)
                        now < T0 + 5 * MINUTE -> onNowItem("$index", "f", startMs = T0 - MINUTE, endMs = T0 + 5 * MINUTE)
                        else -> onNowItem("$index", "g", startMs = T0 + 5 * MINUTE, endMs = T0 + 95 * MINUTE)
                    }
                }
                ApiResult.Success(onNowPage(items, serverNowMs = now).copy(position = TvListPosition(query.offset, 20_000)))
            }
        }) { rig ->
            rig.viewModel.lookAtCards(0, 5)
            runCurrent()
            assertEquals(1, asked.size)
            assertEquals(20_000, rig.state.onNow?.total)
            advanceTimeBy(5 * MINUTE)
            assertEquals(1, asked.size)
            advanceTimeBy(2_000)
            // The film on screen ended: its six cards, and nothing for the next hour and a half.
            assertEquals(TvOnNowQuery(limit = 6, backdropWidth = 640), asked.last())
            advanceTimeBy(80 * MINUTE)
            assertEquals(2, asked.size)
            assertEquals("g", rig.state.onNow!![0]?.now?.program?.id)

            // Rows scrolled to are brought up to date at once; on a screen of short clips the reads then keep a distance.
            rig.viewModel.lookAtCards(25, 30)
            runCurrent()
            assertEquals(TvOnNowQuery(limit = 6, offset = 25, backdropWidth = 640), asked.last())
            val before = asked.size
            advanceTimeBy(60_001)
            assertEquals(3, asked.size - before)

            // Passing the clips on the way reads them once. Among long programs again, they ask for nothing more.
            rig.viewModel.lookAtCards(0, 5)
            advanceTimeBy(2 * MINUTE)
            val left = asked.size
            rig.viewModel.lookAtCards(25, 30)
            rig.viewModel.lookAtCards(0, 5)
            advanceTimeBy(2 * MINUTE)
            assertEquals(1, asked.size - left)
        }
    }

    @Test
    fun aSearchLeavesTheGuideWhereItWasAndThePlayerLeavesItAtItsChannel() = guide(server = { rig ->
        rig.api.guideAnswer = { query ->
            rig.queries += query
            val all = if (query.search.isEmpty()) List(20_000) { "$it" } else listOf("77", "78")
            val offset = query.around?.let { all.indexOf(it) - query.limit / 2 }?.coerceAtLeast(0) ?: query.offset
            val rows = all.drop(offset).take(query.limit).map { org.siloserver.silo.model.livetv.TvGuideRow(tvChannel(it), emptyList()) }
            ApiResult.Success(guidePage(rows, query.startMs, query.endMs).copy(position = TvListPosition(offset, all.size)))
        }
    }) { rig ->
        fun atTop() = rig.state.guide!!.let { it[it.move.by]?.channel?.id }
        val from = guideWindowStart(T0) + 30 * MINUTE
        rig.viewModel.lookAtGrid(135, 142, from, from + 150 * MINUTE, anchor = 137)
        runCurrent()

        rig.viewModel.search("  bay   news ")
        runCurrent()
        assertEquals("bay news", rig.queries.last().search)
        assertEquals(2, rig.state.guide?.total)
        rig.viewModel.search("")
        runCurrent()
        assertEquals("137", atTop())

        val now = rig.state.nowRequests
        rig.viewModel.paused()
        rig.viewModel.goTo("9000")
        val reads = rig.queries.size
        runCurrent()
        assertEquals(reads, rig.queries.size)
        rig.viewModel.resumed()
        runCurrent()
        assertEquals("9000", atTop())
        assertEquals(now + 1, rig.state.nowRequests)
    }

    @Test
    fun choosingTheGuideStartsItOverAndDropsWhatWasOnItsWay() = guide(server = { rig ->
        rig.api.guideAnswer = { query ->
            rig.queries += query
            val offset = query.around?.let { (it.toInt() - 20).coerceAtLeast(0) } ?: query.offset
            val rows = (offset until offset + query.limit).map { org.siloserver.silo.model.livetv.TvGuideRow(tvChannel("$it"), emptyList()) }
            ApiResult.Success(guidePage(rows, query.startMs, query.endMs).copy(position = TvListPosition(offset, 5_000)))
        }
    }) { rig ->
        val opened = guideWindowStart(T0)
        val tomorrow = opened + 24 * 60 * MINUTE
        // The guide was opened around a channel far down, and shows other hours there.
        rig.viewModel.goTo("900")
        runCurrent()
        rig.viewModel.lookAtGrid(900, 906, tomorrow, tomorrow + 150 * MINUTE)
        runCurrent()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        rig.api.guideGate = gate
        rig.viewModel.lookAtGrid(1_400, 1_406, tomorrow, tomorrow + 150 * MINUTE)
        runCurrent()

        assertTrue(rig.viewModel.setView(GuideView.FullGuide))
        // The rows on screen stay until the first ones arrive.
        assertTrue(rig.state.guide!!.start > 0)
        // A fling that still runs, and a second press, change nothing about what is read.
        rig.viewModel.lookAtGrid(1_410, 1_416, tomorrow, tomorrow + 150 * MINUTE)
        assertTrue(rig.viewModel.setView(GuideView.FullGuide))
        assertTrue(rig.state.guide!!.start > 0)
        gate.complete(Unit)
        runCurrent()
        val guide = rig.state.guide!!
        assertEquals(0, guide.start)
        assertEquals(0, guide.move.by)
        assertTrue(guide.move.glide)
        assertEquals("0", guide[0]?.channel?.id)
        assertEquals(0, rig.queries.last().offset)
        assertTrue(rig.queries.last().let { T0 in it.startMs until it.endMs })

        // At the top and at now already, there is nothing to read again.
        val reads = rig.queries.size
        rig.viewModel.setView(GuideView.FullGuide)
        runCurrent()
        assertEquals(reads, rig.queries.size)
    }

    @Test
    fun aQueuedRefreshWaitsUntilTheGuideReturns() = guide { rig ->
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        rig.api.guideGate = gate
        rig.changed()
        runCurrent()
        val reads = rig.queries.size
        rig.changed()
        rig.viewModel.paused()
        gate.complete(Unit)
        runCurrent()
        assertEquals(reads, rig.queries.size)
        rig.viewModel.resumed()
        runCurrent()
        assertEquals(reads + 1, rig.queries.size)
    }

    @Test
    fun changingZonesDropsBothViewsAndRereadsOnlyTheVisibleOne() = guide { rig ->
        rig.viewModel.setView(GuideView.OnNow)
        runCurrent()
        rig.settings.timezone = "Europe/Berlin"
        rig.api.onNowGate = kotlinx.coroutines.CompletableDeferred()
        rig.store.reloadLineup()
        runCurrent()
        assertEquals("Europe/Berlin", rig.state.chosenTimeZone)
        assertNull(rig.state.guide)
        assertNull(rig.state.onNow)
        assertEquals(2, rig.api.count("on-now"))
        assertEquals(1, rig.api.count("guide"))
    }

    // -- One favorite state for every list, and no star that turns back --

    /** A server with channels "1" and "2" whose On Now and guide answers carry the favorites it holds. */
    private fun starServer(rig: Rig) {
        rig.api.channelItems = listOf(tvChannel("1"), tvChannel("2"))
        rig.api.onNowAnswer = {
            ApiResult.Success(onNowPage(rig.api.channelItems.map { onNowItem(it.id, "p${it.id}").copy(channel = it) }, revision = rig.api.revision))
        }
        rig.api.guideAnswer = { query ->
            rig.queries += query
            val rows = rig.api.channelItems.map { org.siloserver.silo.model.livetv.TvGuideRow(it, emptyList()) }
            ApiResult.Success(guidePage(rows, query.startMs, query.endMs, serverNowMs = rig.clock(), revision = rig.api.revision))
        }
    }

    private fun Rig.cardStar(id: String) = state.onNow!!.items.first { it.channel.id == id }.channel.favorite
    private fun Rig.rowStar(id: String) = state.guide!!.items.first { it.channel.id == id }.channel.favorite

    @Test
    fun inTheFullGuideTheStarTurnsAtOnceAndEveryListAgrees() = guide(remembered = GuideView.FullGuide, server = ::starServer) { rig ->
        // The guide read that follows the write is slow.
        rig.api.guideGate = kotlinx.coroutines.CompletableDeferred()

        // The hero and the grid draw the guide row's channel, and the tap sends that channel.
        rig.viewModel.toggleFavorite(rig.state.guide!!.items.first().channel)
        runCurrent()

        assertEquals(true, rig.rowStar("1"))
        assertEquals(listOf("favorite 1 true"), rig.api.calls.filter { it.startsWith("favorite") })

        // The details, opened now, say the same.
        rig.viewModel.select(rig.state.guide!!.items.first().channel, GuideCell("1:0", T0, T0 + MINUTE, org.siloserver.silo.livetv.gapCell(T0, T0 + MINUTE)))
        assertEquals(true, rig.state.selection!!.channel.favorite)
    }

    @Test
    fun anOnNowAnswerFromBeforeTheTapDoesNotTurnTheStarBack() = guide(remembered = GuideView.OnNow, server = ::starServer) { rig ->
        val seen = mutableListOf<Boolean>()
        backgroundScope.launch { rig.viewModel.state.collect { state -> state.onNow?.items?.firstOrNull { it.channel.id == "2" }?.let { seen += it.channel.favorite } } }
        // A refresh is on the wire, worked out before the tap.
        val stale = kotlinx.coroutines.CompletableDeferred<Unit>()
        rig.api.onNowGate = stale
        rig.changed()
        runCurrent()

        rig.viewModel.toggleFavorite(rig.state.onNow!!.items.first { it.channel.id == "2" }.channel)
        runCurrent()
        assertEquals(true, rig.cardStar("2"))
        val tapped = seen.size

        // The stale answer lands, then the read the write asked for.
        rig.api.onNowGate = null
        stale.complete(Unit)
        runCurrent()

        assertEquals(true, rig.cardStar("2"))
        assertEquals(emptyList(), seen.drop(tapped - 1).filter { !it })
    }

    @Test
    fun twoStarsTappedInARowAreWrittenInOrderAndNeitherBounces() = guide(remembered = GuideView.OnNow, server = ::starServer) { rig ->
        val seen = mutableListOf<Pair<Boolean, Boolean>>()
        backgroundScope.launch { rig.viewModel.state.collect { state -> state.onNow?.takeIf { it.items.size == 2 }?.let { seen += it.items[0].channel.favorite to it.items[1].channel.favorite } } }
        val firstWrite = kotlinx.coroutines.CompletableDeferred<Unit>()
        rig.api.favoriteGate = firstWrite

        rig.viewModel.toggleFavorite(rig.state.onNow!!.items[0].channel)
        runCurrent()
        rig.viewModel.toggleFavorite(rig.state.onNow!!.items[1].channel)
        runCurrent()

        // Both stars are on; the second write waits for the first.
        assertEquals(true to true, rig.cardStar("1") to rig.cardStar("2"))
        assertEquals(listOf("favorite 1 true"), rig.api.calls.filter { it.startsWith("favorite") })
        val tapped = seen.size

        rig.api.favoriteGate = null
        firstWrite.complete(Unit)
        runCurrent()

        assertEquals(listOf("favorite 1 true", "favorite 2 true"), rig.api.calls.filter { it.startsWith("favorite") })
        assertEquals(true to true, rig.cardStar("1") to rig.cardStar("2"))
        // From the second tap on, no state showed either star off.
        assertEquals(emptyList(), seen.drop(tapped - 1).filter { it != (true to true) })
    }

    @Test
    fun aRefusedFavoriteGoesBackToWhatTheServerHasAndSaysSo() = guide(remembered = GuideView.OnNow, server = ::starServer) { rig ->
        rig.api.favoriteAnswer = ApiResult.Error(500, "internal", "failed")

        rig.viewModel.toggleFavorite(rig.state.onNow!!.items[0].channel)
        runCurrent()

        assertEquals(false, rig.cardStar("1"))
        assertEquals(GuideNotice.FavoriteFailed, rig.state.notice)
    }

    @Test
    fun deniedUndoWaitsForTheRestoredCollectionAndUsesItsCurrentName() = guide { rig ->
        rig.store.refreshCapability()
        rig.viewModel.setFilter(GuideFilter.Collection("col"))
        rig.viewModel.hideSelectedCollection()
        runCurrent()
        val id = rig.state.noticeId
        assertTrue(rig.viewModel.availableNotice(id) is GuideNotice.CollectionHidden)

        val pending = CompletableDeferred<Unit>()
        rig.api.channelsGate = pending
        rig.store.reloadLineup()
        runCurrent()
        rig.api.capability = ApiResult.Success(TvCapabilities("available", false))
        rig.store.refreshCapability()
        runCurrent()
        rig.viewModel.finishNotice(id, undo = true)
        assertNull(rig.viewModel.availableNotice(id))
        assertEquals(0, rig.api.count("hidden col false"))
        assertTrue(rig.state.notice is GuideNotice.CollectionHidden)

        rig.api.capability = ApiResult.Success(TvCapabilities("available", true))
        rig.store.refreshCapability()
        rig.api.collectionItems = listOf(rig.api.collectionItems.single().copy(name = "Movies"))
        assertNull(rig.viewModel.availableNotice(id))
        val refresh = launch { rig.viewModel.refreshNoticeLineup(id) }
        runCurrent()
        pending.complete(Unit)
        refresh.join()
        runCurrent()
        val notice = rig.viewModel.availableNotice(id) as GuideNotice.CollectionHidden
        assertEquals("Movies", notice.collection.name)
        rig.viewModel.finishNotice(id, undo = true)
        runCurrent()
        assertNull(rig.state.notice)
        assertEquals(1, rig.api.count("hidden col false"))
    }

    @Test
    fun anotherGrantOrProfileCannotUndoThePreviousProfilesCollection() = guide { rig ->
        rig.store.refreshCapability()
        val collection = rig.api.collectionItems.single()
        rig.viewModel.setCollectionHidden(collection, hidden = true, announce = true)
        runCurrent()
        val id = rig.state.noticeId
        rig.api.collectionItems = emptyList()
        rig.store.reloadLineup()
        runCurrent()
        assertNull(rig.viewModel.availableNotice(id))
        rig.viewModel.finishNotice(id, undo = true)

        rig.store.reset()
        rig.api.collectionItems = listOf(collection.copy(hidden = true))
        rig.store.refreshCapability()
        rig.store.reloadLineup()
        runCurrent()
        assertNull(rig.viewModel.availableNotice(id))
        rig.viewModel.finishNotice(id, undo = true)
        runCurrent()
        assertEquals(0, rig.api.count("hidden col false"))
    }

    @Test
    fun failedWritesWhileDeniedSurviveUntilTheirOwnMessageIsDismissed() = guide { rig ->
        rig.api.capability = ApiResult.Success(TvCapabilities("available", false))
        rig.store.refreshCapability()
        val failure = ApiResult.Error(403, "forbidden", "")
        rig.api.hideAnswer = failure
        rig.viewModel.setCollectionHidden(rig.api.collectionItems.single(), hidden = true)
        runCurrent()
        val hidden = rig.state.noticeId
        rig.viewModel.finishNotice(hidden)
        assertEquals(GuideNotice.CollectionFailed, rig.state.notice)
        rig.api.favoriteAnswer = failure
        rig.viewModel.toggleFavorite(tvChannel("1"))
        runCurrent()
        val first = rig.state.noticeId
        assertNull(rig.viewModel.availableNotice(first))
        rig.api.capability = ApiResult.Success(TvCapabilities("available", true))
        rig.store.refreshCapability()
        runCurrent()
        assertEquals(GuideNotice.FavoriteFailed, rig.viewModel.availableNotice(first))
        rig.viewModel.toggleFavorite(tvChannel("1"))
        runCurrent()
        rig.viewModel.finishNotice(first)
        assertEquals(GuideNotice.FavoriteFailed, rig.state.notice)
        rig.viewModel.finishNotice(rig.state.noticeId)
        assertNull(rig.state.notice)
    }

    @Test
    fun failedWriteReturningAfterProfileSwitchCannotPostFeedback() = guide { rig ->
        val gate = CompletableDeferred<Unit>()
        rig.api.favoriteGate = gate
        rig.api.favoriteAnswer = ApiResult.Error(403, "forbidden", "")
        rig.viewModel.toggleFavorite(tvChannel("1"))
        runCurrent()
        rig.store.reset()
        gate.complete(Unit)
        runCurrent()
        assertNull(rig.state.notice)
    }

    @Test
    fun aFavoriteWriteReadsOnNowOnce() = guide(remembered = GuideView.OnNow, server = ::starServer) { rig ->
        val before = rig.api.count("on-now")
        // On Now answers before the four list requests do.
        val lists = kotlinx.coroutines.CompletableDeferred<Unit>()
        rig.api.channelsGate = lists

        rig.viewModel.toggleFavorite(rig.state.onNow!!.items[0].channel)
        runCurrent()
        lists.complete(Unit)
        runCurrent()

        assertEquals(1, rig.api.count("on-now") - before)
    }

    // -- Opening --

    @Test
    fun openingLiveTvReadsTheViewOnceAndOnlyAReturnReadsAgain() = guide(remembered = GuideView.OnNow) { rig ->
        // What the screen reports when it first reaches "resumed".
        rig.viewModel.resumed()
        runCurrent()
        assertEquals(1, rig.api.count("on-now"))

        rig.viewModel.paused()
        rig.viewModel.resumed()
        runCurrent()
        assertEquals(2, rig.api.count("on-now"))
    }

    @Test
    fun theCardsOfTheFilterBeforeAreNotShownUnderTheNewOne() = guide(remembered = GuideView.OnNow, server = ::starServer) { rig ->
        assertEquals(2, rig.state.onNow!!.items.size)
        rig.api.onNowGate = kotlinx.coroutines.CompletableDeferred()

        rig.viewModel.setFilter(GuideFilter.Favorites)
        runCurrent()

        // Still being read: nothing of "All" stands under the Favorites chip.
        assertNull(rig.state.onNow)
        assertEquals(true, rig.state.onNowLoading)
    }

    @Test
    fun anAnswerForTheFilterBeforeNeverStandsUnderTheNewOne() {
        val asked = mutableListOf<TvOnNowQuery>()
        guide(remembered = GuideView.OnNow, server = { rig ->
            rig.api.onNowAnswer = { query ->
                asked += query
                // Every channel's program ends at the next five minutes, so the cards are out of date after a while away.
                val slot = (rig.clock() - T0) / (5 * MINUTE)
                val (name, total) = if (query.favoritesOnly) "favorite" to 300 else "all" to 20_000
                val items = (query.offset until minOf(query.offset + query.limit, total)).map {
                    onNowItem("$name$it", "p$slot", startMs = T0 + slot * 5 * MINUTE, endMs = T0 + (slot + 1) * 5 * MINUTE)
                }
                ApiResult.Success(onNowPage(items, serverNowMs = rig.clock()).copy(position = TvListPosition(query.offset, total)))
            }
        }) { rig ->
            rig.viewModel.lookAtCards(38, 45)
            runCurrent()
            rig.viewModel.paused()
            advanceTimeBy(6 * MINUTE)

            val before = asked.size
            val late = CompletableDeferred<Unit>()
            rig.api.onNowGate = late
            rig.viewModel.resumed()
            runCurrent()
            assertEquals(1, asked.size - before)

            val answer = CompletableDeferred<Unit>()
            rig.api.onNowGate = answer
            rig.viewModel.setFilter(GuideFilter.Favorites)
            late.complete(Unit)
            runCurrent()
            assertNull(rig.state.onNow)

            answer.complete(Unit)
            runCurrent()
            assertEquals(300, rig.state.onNow?.total)
            assertEquals(emptyList(), rig.state.onNow!!.items.map { it.channel.id }.filterNot { it.startsWith("favorite") })
        }
    }

    private fun cell(id: String, mediaItemId: String? = null, summary: TvProgramSummary? = null): GuideCell {
        val program = org.siloserver.silo.livetv.program(id, mediaItemId = mediaItemId)
        return GuideCell(id, T0, T0 + MINUTE, TvGuideCell(program.startAt, program.endAt, TvGuideCell.STATUS_PROGRAM, program), summary)
    }

    private fun Rig.programReads() = api.calls.filter { it.startsWith("program ") }

    @Test
    fun thePreviewReadsOnlyTheLiveProgramTheRemoteRestsOnAndOnlyOnce() = guide { rig ->
        val live = tvChannel("1").copy(mode = "live")
        rig.api.programAnswer = { ApiResult.Success(org.siloserver.silo.livetv.program(it).copy(description = "About $it")) }
        for (id in listOf("a", "b", "c", "d")) {
            rig.viewModel.previewOf(live, cell(id))
            advanceTimeBy(300)
        }
        assertEquals(emptyList(), rig.programReads())
        advanceTimeBy(200)
        assertEquals(listOf("program d"), rig.programReads())
        assertEquals("About d", rig.viewModel.preview.value?.description)
        // Going back to it, and opening its details, ask for nothing.
        rig.viewModel.previewOf(live, cell("a"))
        rig.viewModel.previewOf(live, cell("d"))
        advanceTimeBy(1_000)
        rig.viewModel.select(live, cell("d"))
        runCurrent()
        assertEquals("About d", rig.state.selection?.cell?.program?.description)
        assertEquals(false, rig.state.selection?.itemLoading)
        assertEquals(listOf("program d"), rig.programReads())
        // What was read grows old.
        rig.sleptMs += 11 * MINUTE
        rig.viewModel.previewOf(live, cell("d"))
        advanceTimeBy(1_000)
        assertEquals(2, rig.programReads().size)
        // The guide already describes a scheduled program.
        rig.viewModel.previewOf(tvChannel("2"), cell("s", "m", TvProgramSummary(overview = "Plot")))
        advanceTimeBy(1_000)
        assertEquals(2, rig.programReads().size)
    }

    @Test
    fun aScheduledProgramThatComesWithItsSummaryNeedsNoLibraryItem() = guide(
        server = { it.api.capability = ApiResult.Success(TvCapabilities("available", true, programDetails = true)) },
    ) { rig ->
        rig.store.refreshCapability()
        rig.api.programAnswer = {
            ApiResult.Success(org.siloserver.silo.livetv.program(it, mediaItemId = "m").copy(description = "Plot", summary = TvProgramSummary(mediaItemId = "m")))
        }
        rig.viewModel.select(tvChannel("1"), cell("s", "m"))
        runCurrent()
        val open = rig.state.selection
        assertEquals("Plot", open?.cell?.program?.description)
        assertEquals("m", open?.libraryId)
        assertEquals(false to false, open?.itemLoading to open?.itemFailed)
        assertEquals(listOf("program s 640"), rig.programReads())
    }

    @Test
    fun detailsOpenedBeforeThePreviewReadsAskForTheLiveProgramOnce() = guide(
        server = { it.api.capability = ApiResult.Success(TvCapabilities("available", true, programDetails = true)) },
    ) { rig ->
        rig.store.refreshCapability()
        val live = tvChannel("1").copy(mode = "live")
        rig.api.programAnswer = { ApiResult.Success(org.siloserver.silo.livetv.program(it).copy(description = "About $it")) }
        rig.viewModel.previewOf(live, cell("a"))
        advanceTimeBy(100)
        rig.viewModel.select(live, cell("a"))
        advanceTimeBy(1_000)
        // Without an artwork size: a live program has no library artwork.
        assertEquals(listOf("program a"), rig.programReads())
        rig.viewModel.clearSelection()
        rig.viewModel.previewOf(live, cell("a"))
        assertEquals("About a", rig.viewModel.preview.value?.description)
        advanceTimeBy(1_000)
        assertEquals(1, rig.programReads().size)
    }

    @Test
    fun anOlderServerIsAskedForNoArtworkSizeAndAMissingLibraryItemIsSaid() = guide { rig ->
        rig.viewModel.select(tvChannel("1"), cell("s", "m", TvProgramSummary(mediaItemId = "m")))
        // The library item is read over the mocked client, off the test's clock.
        kotlinx.coroutines.withContext(Dispatchers.Default) {
            kotlinx.coroutines.withTimeout(5_000) { rig.viewModel.state.first { it.selection?.itemLoading == false } }
        }
        assertEquals(true, rig.state.selection?.itemFailed)
        assertNull(rig.state.selection?.libraryId)
        assertEquals(listOf("program s"), rig.programReads())
    }
}

package org.siloserver.silo.common.livetv

import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.siloserver.silo.common.R
import org.siloserver.silo.livetv.ChannelPhase
import org.siloserver.silo.livetv.GuideView
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.TvStreamAnswer
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.viewmodel.GuideUiState
import org.siloserver.silo.viewmodel.LiveTvGuideViewModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LiveViewerTest {
    private fun withViewer(
        check: TestScope.(LiveViewer, LiveTvTestServer, LiveTvStore, LiveTvGuideViewModel) -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val client = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
        val models = ViewModelStore()
        try {
            val server = LiveTvTestServer()
            val store = LiveTvStore(server, NoTvSettings, backgroundScope, { 0L }, { emptyFlow() })
            val guide = LiveTvGuideViewModel(store, CatalogRepository(CatalogApi(client)))
            models.put("guide", guide)
            val viewer = LiveViewer()
            models.put("viewer", viewer)
            check(viewer, server, store, guide)
        } finally {
            models.clear()
            client.close()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aChannelLinkCanRetryTransientFailuresBeforeAskingToPlay() = withViewer { viewer, server, store, guide ->
        val requested = mutableListOf<String>()
        val station = TvChannel("42", "Two")
        server.lookup = { id ->
            requested += id
            when (requested.size) {
                1 -> ApiResult.NetworkError(Exception("offline"))
                2 -> ApiResult.Error(503, "unavailable", "Unavailable")
                else -> ApiResult.Success(station)
            }
        }
        var approve: (() -> Unit)? = null
        viewer.open(station.id, store, guide) { approve = it }
        repeat(2) {
            runCurrent()
            assertEquals(ChannelLinkState.Failed(station.id), viewer.linkState)
            assertNull(approve)
            viewer.retryLink(store, guide) { approve = it }
            assertEquals(ChannelLinkState.Loading, viewer.linkState)
            viewer.retryLink(store, guide) { error("already in progress") }
        }
        runCurrent()
        assertEquals(List(3) { station.id }, requested)
        assertNull(viewer.linkState)
        assertNull(viewer.channel)
        requireNotNull(approve).invoke()
        assertEquals(station, viewer.channel)
    }

    @Test
    fun aNewLinkCanOpenAfterClosingTheViewer() = withViewer { viewer, server, store, guide ->
        val reads = mutableListOf<String>()
        server.lookup = { id ->
            reads += id
            ApiResult.Success(TvChannel(id, "Station"))
        }
        viewer.openInitialChannel("1", store, guide) { it() }
        runCurrent()
        viewer.open("1", store, guide) { error("duplicate open") }
        viewer.close()
        viewer.openInitialChannel("1", store, guide) { error("route replayed after closing") }
        runCurrent()
        assertNull(viewer.channel)
        viewer.open("2", store, guide) { it() }
        runCurrent()
        assertEquals(listOf("1", "2"), reads)
        assertEquals("2", viewer.channel?.id)
    }

    @Test
    fun aMissingChannelHasNoRetry() = withViewer { viewer, server, store, guide ->
        viewer.open("gone", store, guide) { error("missing channel") }
        runCurrent()
        assertEquals(ChannelLinkState.Missing, viewer.linkState)
        server.lookup = { error("unexpected retry") }
        viewer.retryLink(store, guide) { error("missing channel") }
        viewer.dismissMissingLink()
        assertNull(viewer.linkState)
        viewer.open("gone", store, guide) { error("link replayed on return to guide") }
        runCurrent()
        assertNull(viewer.channel)
    }

    @Test
    fun aLinkIsAPickLikeAnyOtherAndLeavesTheChannelPlayingUntilThen() = withViewer { viewer, server, store, guide ->
        val first = TvChannel("1", "One", mode = "live")
        val second = TvChannel("2", "Two", mode = "live")
        viewer.watch(first, guide.state.value) { it() }
        viewer.pictureShown(first)
        val answer = CompletableDeferred<ApiResult<TvChannel>>()
        server.lookup = { answer.await() }
        viewer.followLink("2", store, guide) { it() }
        runCurrent()
        assertEquals(first, viewer.channel)
        assertNull(viewer.linkState, "the page of a link covers the picture")
        answer.complete(ApiResult.Success(second))
        runCurrent()
        assertEquals(second, viewer.channel)
        // A dead channel gives way to the one before it, as after a pick.
        assertTrue(viewer.changeRefused(second, LiveStop.NotAnswering))
        assertEquals(first, viewer.channel)
    }

    @Test
    fun everyPickGoesToTheConnectedTvWhileTheChannelHerePlaysOn() = withViewer { viewer, server, store, guide ->
        val first = TvChannel("1", "One", mode = "live")
        viewer.watch(first, guide.state.value) { it() }
        val onTv = mutableListOf<String>()
        viewer.playElsewhere = { station, _ -> onTv += station.id }
        server.lookup = { ApiResult.Success(TvChannel(it, "Station", mode = "live")) }
        viewer.watch(TvChannel("2", "Two", mode = "live"), guide.state.value) { it() }
        viewer.followLink("3", store, guide) { it() }
        runCurrent()
        viewer.step(1, { guide.state.value }, { it() }) { _, _ -> TvChannel("4", "Four", mode = "live") }
        runCurrent()
        // Also the one that plays here already.
        viewer.followLink("1", store, guide) { it() }
        assertEquals(listOf("2", "3", "4", "1"), onTv)
        assertEquals(first, viewer.channel)
    }

    @Test
    fun aLinkToTheChannelThatPlaysOnlyBringsItUp() = withViewer { viewer, server, store, guide ->
        val first = TvChannel("1", "One", mode = "live")
        viewer.watch(first, guide.state.value) { it() }
        viewer.minimize(guide)
        server.lookup = { error("nothing to look up") }
        viewer.followLink("1", store, guide) { error("nothing to start") }
        runCurrent()
        assertEquals(first, viewer.channel)
        assertFalse(viewer.docked)
    }

    @Test
    fun aLinkThatLeadsNowhereSaysSoOverThePictureThatPlays() = withViewer { viewer, server, store, guide ->
        val first = TvChannel("1", "One", mode = "live")
        viewer.watch(first, guide.state.value) { it() }
        for ((answer, lost) in listOf(
            ApiResult.Error(404, "tv_not_found", "") to ChannelLinkState.Missing,
            ApiResult.NetworkError(Exception("offline")) to ChannelLinkState.Failed("2"),
        )) {
            viewer.minimize(guide)
            server.lookup = { answer }
            viewer.followLink("2", store, guide) { error("nothing to start") }
            runCurrent()
            assertEquals(lost, viewer.lostLink)
            assertEquals(first, viewer.channel)
            assertFalse(viewer.docked, "the notice stands over the picture")
            assertNull(viewer.linkState)
            viewer.dismissRefusal()
            assertNull(viewer.lostLink)
        }
        // A pick has the last word over a link still on its way.
        val answer = CompletableDeferred<ApiResult<TvChannel>>()
        server.lookup = { answer.await() }
        viewer.followLink("2", store, guide) { error("overtaken") }
        runCurrent()
        val third = TvChannel("3", "Three", mode = "live")
        viewer.watch(third, guide.state.value) { it() }
        answer.complete(ApiResult.Success(TvChannel("2", "Two", mode = "live")))
        runCurrent()
        assertEquals(third, viewer.channel)
    }

    @Test
    fun leavingDuringRetryDropsTheLateChannel() = withViewer { viewer, server, store, guide ->
        server.lookup = { ApiResult.NetworkError(Exception("offline")) }
        viewer.open("42", store, guide) { error("offline") }
        runCurrent()
        val answer = CompletableDeferred<TvChannel>()
        server.lookup = { ApiResult.Success(answer.await()) }
        viewer.retryLink(store, guide) { error("viewer already closed") }
        runCurrent()
        assertEquals(ChannelLinkState.Loading, viewer.linkState)
        viewer.close()
        answer.complete(TvChannel("42", "Two"))
        runCurrent()
        assertNull(viewer.linkState)
        assertNull(viewer.channel)
    }

    @Test
    fun scheduledRecoveryKeepsTheSessionInChargeOfRetrying() {
        // The connection is the problem in both, so neither blames the program.
        for (phase in listOf(ChannelPhase.Unreachable, ChannelPhase.StartFailed(true))) {
            val waiting = requireNotNull(scheduledMessage(phase))
            assertEquals(R.string.tv_live_reconnecting, waiting.title)
            assertTrue(waiting.busy)
            assertFalse(waiting.offerRetry)
        }
        val refused = requireNotNull(scheduledMessage(ChannelPhase.StartFailed(false)))
        assertEquals(R.string.tv_player_startFailed_nextProgram, refused.detail)
        assertFalse(refused.offerRetry)
        assertFalse(requireNotNull(scheduledMessage(ChannelPhase.NothingPlaying)).offerRetry)
        assertTrue(requireNotNull(scheduledMessage(ChannelPhase.ChannelGone)).offerRetry)
    }

    @Test
    fun playNamesTheReasonItWentToLive() {
        assertEquals(R.string.tv_live_pausedTooLong, MovedToLive.PausedTooLong.text)
        assertEquals(R.string.tv_live_restarted, MovedToLive.Restarted.text)
    }

    @Test
    fun everyReasonALiveChannelStopsHasItsOwnWords() {
        val messages = LiveStop.entries.associateWith { stopMessage(it).run { title to detail } }
        assertEquals(messages.size, messages.values.toSet().size)
        assertTrue(messages.values.none { it.first == R.string.tv_player_startFailed_title })
        // An address the server may not reach is no fault of the format.
        val refused = LiveStreamSession.refusedBecause(TvStreamAnswer.Refused(422, "tv_source_refused"))
        assertEquals(R.string.error_tv_source_refused, stopMessage(assertNotNull(refused)).detail)
    }

    @Test
    fun theLastChannelIsTheOneThatShowedAPictureLastAlsoWhileAnotherTunes() = withViewer { viewer, _, _, guide ->
        val (x, a, b) = listOf("x", "a", "b").map { TvChannel(it, it, mode = "live") }
        fun pick(station: TvChannel) = viewer.watch(station, guide.state.value) { it() }
        for (station in listOf(x, a)) {
            pick(station)
            viewer.pictureShown(station)
        }
        assertEquals(x, viewer.previousChannel)
        pick(b)
        assertEquals(a, viewer.previousChannel)
        viewer.pictureShown(b)
        assertEquals(a, viewer.previousChannel)
        pick(a)
        assertEquals(b, viewer.previousChannel)
    }

    @Test
    fun aPickedChannelIsWhereTheListOpensNext() = withViewer { viewer, _, _, guide ->
        viewer.listStart = "end of a row"
        viewer.watch(TvChannel("a", "a", mode = "live"), guide.state.value) { it() }
        assertNull(viewer.listStart)
    }

    @Test
    fun aRefusedChangeGoesBackOnceAndTheKeysCountOnFromTheRefusedChannel() = withViewer { viewer, _, _, guide ->
        val stations = (1..5).map { TvChannel("$it", "Station $it", mode = "live") }
        fun step(by: Int) = viewer.step(by, { guide.state.value }, { it() }) { from, places ->
            stations[(stations.indexOfFirst { it.id == from } + places).mod(stations.size)]
        }
        viewer.watch(stations[0], guide.state.value) { it() }
        viewer.pictureShown(stations[0])

        // Quick presses add up, though nothing was tuned in between.
        repeat(3) { step(1) }
        runCurrent()
        assertEquals("4", viewer.channel?.id)
        assertTrue(viewer.settling)

        assertTrue(viewer.changeRefused(stations[3], LiveStop.NoStreamSource))
        assertEquals("1", viewer.channel?.id)
        assertEquals(RefusedSwitch(stations[3], LiveStop.NoStreamSource), viewer.refusedSwitch)
        // The channel it went back to is refused too: that reason stays on screen.
        viewer.pictureEnded(stations[0])
        assertFalse(viewer.changeRefused(stations[0], LiveStop.NoStreamSource))

        step(1)
        runCurrent()
        assertEquals("5", viewer.channel?.id)
        assertNull(viewer.refusedSwitch)
        // Nothing plays, so there is nothing to go back to.
        assertFalse(viewer.canGoBackFrom(stations[4]))
    }

    @Test
    fun aSecondRefusalBeforeThePictureIsBackGoesToTheSameChannel() = withViewer { viewer, _, _, guide ->
        val stations = (1..3).map { TvChannel("$it", "Station $it", mode = "live") }
        viewer.watch(stations[0], guide.state.value) { it() }
        viewer.pictureShown(stations[0])
        for (dead in stations.drop(1)) {
            viewer.watch(dead, guide.state.value) { it() }
            assertTrue(viewer.canGoBackFrom(dead))
            assertTrue(viewer.changeRefused(dead, LiveStop.SourceDown))
            assertEquals("1", viewer.channel?.id)
            assertEquals(dead, viewer.refusedSwitch?.channel)
        }
    }

    @Test
    fun aPickOrACloseEndsEveryPressStillWaitingForItsChannel() = withViewer { viewer, _, _, guide ->
        val stations = (1..5).map { TvChannel("$it", "Station $it", mode = "live") }
        for (close in listOf(false, true)) {
            val slow = CompletableDeferred<Unit>()
            viewer.watch(stations[0], guide.state.value) { it() }
            repeat(2) {
                viewer.step(1, { guide.state.value }, { it() }) { from, by ->
                    slow.await()
                    stations[stations.indexOfFirst { it.id == from } + by]
                }
            }
            runCurrent()
            if (close) viewer.close() else viewer.watch(stations[4], guide.state.value) { it() }
            slow.complete(Unit)
            runCurrent()
            assertEquals(if (close) null else "5", viewer.channel?.id)
        }

        // The same for a press that waits for the viewer to leave a Watch Party.
        viewer.watch(stations[0], guide.state.value) { it() }
        var left: (() -> Unit)? = null
        viewer.step(1, { guide.state.value }, { left = it }) { _, _ -> stations[1] }
        runCurrent()
        viewer.watch(stations[4], guide.state.value) { it() }
        requireNotNull(left).invoke()
        assertEquals("5", viewer.channel?.id)
    }

    @Test
    fun theSameDirectionMovesPastARefusedChannelForAMinute() = withViewer { viewer, _, _, guide ->
        val stations = (1..5).map { TvChannel("$it", "Station $it", mode = "live") }
        fun step(by: Int): String? {
            viewer.step(by, { guide.state.value }, { it() }) { from, places ->
                stations[(stations.indexOfFirst { it.id == from } + places).mod(stations.size)]
            }
            runCurrent()
            return viewer.channel?.id
        }
        fun refuseSecond() {
            viewer.watch(stations[0], guide.state.value) { it() }
            viewer.pictureShown(stations[0])
            assertEquals("2", step(1))
            assertTrue(viewer.changeRefused(stations[1], LiveStop.SourceDown))
            // The old channel plays again, and its notice is gone.
            viewer.pictureShown(stations[0])
            viewer.dismissRefusal()
        }
        refuseSecond()
        advanceTimeBy(59_000)
        assertEquals("3", step(1))
        // Channel 3 is dead as well: the next press moves on from there.
        assertTrue(viewer.changeRefused(stations[2], LiveStop.SourceDown))
        assertEquals("4", step(1))

        refuseSecond()
        advanceTimeBy(60_001)
        assertEquals("2", step(1))

        // The other direction would land on the channel that plays, where nothing happens. It goes one further.
        refuseSecond()
        assertEquals("5", step(-1))
        // Only right after a refusal: from here on, each press is one channel.
        assertEquals("4", step(-1))

        // A pick from a list ends it as well.
        refuseSecond()
        viewer.watch(stations[4], guide.state.value) { it() }
        assertEquals("4", step(-1))
    }

    @Test
    fun switchingBetweenLiveAndScheduledClosesTheChannelListAndTunesTheOneChosen() {
        val film = TvChannel("3", "Cinema", "3", mode = "scheduled", favorite = true, group = "Studio")
        val live = TvChannel("7", "North News", "7", mode = "live", group = "Studio")
        val viewer = LiveViewer()
        for (target in listOf(film, live, film)) {
            viewer.drawer = true
            viewer.watch(target, GuideUiState()) { it() }
            assertFalse(viewer.drawer)
            assertEquals(target, viewer.channel)
        }
    }

    @Test
    fun openingTheGuideWhileTunedRetainsTheStationAndBackRestoresPlayback() = withViewer { viewer, _, _, guide ->
        val station = TvChannel("3", "Cinema", mode = "scheduled")
        guide.showView(GuideView.OnNow)
        viewer.watch(station, guide.state.value) { it() }
        viewer.drawer = true
        viewer.showGuide(guide)
        assertTrue(viewer.returnToPlayer && viewer.docked)
        assertFalse(viewer.drawer)
        assertEquals(GuideView.FullGuide, guide.state.value.view)
        viewer.restore()
        assertFalse(viewer.returnToPlayer || viewer.docked)
        assertEquals(station, viewer.channel)
        viewer.minimize(guide)
        assertTrue(viewer.docked)
        assertFalse(viewer.returnToPlayer)
        assertEquals(GuideView.OnNow, guide.state.value.view)
    }

    @Test
    fun theChannelSheetLeavesRoomForThePictureEvenInCompactWindows() {
        for (screen in listOf(600.dp, 960.dp, 1280.dp)) {
            assertTrue(channelSheetWidth(screen) in (screen * .42f)..(screen * .48f))
        }
        assertTrue(channelSheetWidth(320.dp) < 320.dp)
    }

    @Test
    fun selectingEitherChannelTypeWaitsForPartyDeparture() {
        for (mode in listOf("live", "virtual")) {
            val viewer = LiveViewer()
            val channel = TvChannel("1", "One", mode = mode)
            var pending: (() -> Unit)? = null
            viewer.watch(channel, GuideUiState()) { pending = it }
            assertNull(viewer.channel)
            requireNotNull(pending).invoke()
            assertEquals(channel, viewer.channel)

            // Dismissing a later request keeps the current channel and the open directory.
            viewer.drawer = true
            viewer.watch(channel.copy(id = "2"), GuideUiState()) { }
            assertEquals(channel, viewer.channel)
            assertTrue(viewer.drawer)
        }
    }

    @Test
    fun aPickForgetsWhereACardOpenedTheList() = withViewer { viewer, _, _, guide ->
        viewer.listStart = "edge"
        viewer.watch(TvChannel("1", "One"), guide.state.value) { it() }
        assertNull(viewer.listStart)
    }
}

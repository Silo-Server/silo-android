package org.siloserver.silo.common.livetv

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.livetv.ChannelSessionState
import org.siloserver.silo.livetv.GuideCell
import org.siloserver.silo.livetv.ListWindow
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.livetv.OnNowEntry
import org.siloserver.silo.livetv.OnNowProgram
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.livetv.TvGuideCell
import org.siloserver.silo.model.livetv.TvOnNowItem
import org.siloserver.silo.model.livetv.TvOnNowPage
import org.siloserver.silo.model.livetv.TvOnNowQuery
import org.siloserver.silo.model.livetv.TvOnNowSlot
import org.siloserver.silo.model.livetv.TvProgram
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.LiveTvApi
import org.siloserver.silo.util.formatEpochMillisRfc3339 as timestamp
import org.siloserver.silo.viewmodel.GuideUiState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class LiveViewerRefreshTest {
    private val viewer = LiveViewer()
    private val station = TvChannel("1", "One", mode = "live")
    private val show = TvProgram("slot", station.id, timestamp(0), timestamp(300_000), "News")

    @Test
    fun aTunedStationReadsOnlyItsOwnRowWhenItsProgramEndsAndKeepsItsTitleThroughAFailure() = runTest {
        val reads = mutableListOf<Long>()
        val api = object : LiveTvApi by LiveTvTestServer() {
            override suspend fun onNow(query: TvOnNowQuery): ApiResult<TvOnNowPage> {
                assertEquals(TvOnNowQuery(1, channelId = station.id), query)
                reads += currentTime
                if (reads.size == 2) return ApiResult.NetworkError(Exception("offline"))
                val item = TvOnNowItem(station, next = TvOnNowSlot(show.copy(startAt = timestamp(240_000)))).let {
                    if (reads.size == 1) it.copy(now = TvOnNowSlot(show.copy(endAt = timestamp(240_000)))) else it.copy(now = TvOnNowSlot(show))
                }
                return ApiResult.Success(TvOnNowPage(listOf(item), serverTime = timestamp(currentTime + 60_000)))
            }
        }
        val store = LiveTvStore(api, NoTvSettings, backgroundScope, { currentTime }, { emptyFlow() })
        viewer.watch(station, GuideUiState()) { it() }
        val job = backgroundScope.launch { viewer.refreshPrograms(store, station) }
        advanceTimeBy(181_000)
        assertEquals(listOf(0L), reads)
        runCurrent()
        assertEquals(listOf(0L, 181_000L), reads)
        assertEquals("News", viewer.currentProgram(station, ChannelSessionState(), 239_000)?.heading)
        advanceTimeBy(60_001)
        assertEquals(listOf(0L, 181_000L, 241_000L), reads)
        job.cancel()
        advanceTimeBy(300_000)
        assertEquals(3, reads.size)
    }

    @Test
    fun theTitleTheViewerJustSawStandsUntilTheStationsOwnRowIsRead() = runTest {
        val late = CompletableDeferred<Unit>()
        val api = object : LiveTvApi by LiveTvTestServer() {
            override suspend fun onNow(query: TvOnNowQuery): ApiResult<TvOnNowPage> {
                late.await()
                return ApiResult.Success(TvOnNowPage(listOf(TvOnNowItem(station, TvOnNowSlot(show.copy(title = "Updated")))), serverTime = timestamp(currentTime)))
            }
        }
        val store = LiveTvStore(api, NoTvSettings, backgroundScope, { currentTime }, { emptyFlow() })
        val card = OnNowEntry(station, OnNowProgram(show, null, 0L, 300_000L), null)
        viewer.watch(station, GuideUiState(onNow = ListWindow(20_000, 1_700, listOf(card), "rev"))) { it() }
        backgroundScope.launch { viewer.refreshPrograms(store, station) }
        runCurrent()
        assertEquals("News", viewer.currentProgram(station, ChannelSessionState(), 100_000)?.heading)
        late.complete(Unit)
        runCurrent()
        assertEquals("Updated", viewer.currentProgram(station, ChannelSessionState(), 100_000)?.heading)
        // Another station does not show this one's program while its own is read.
        val other = TvChannel("2", "Two", mode = "live")
        viewer.watch(other, GuideUiState()) { it() }
        assertNull(viewer.currentProgram(other, ChannelSessionState(), 100_000))
    }

    @Test
    fun nextProgramFollowsTheTunedStationAcrossSourceAndSlotChanges() = runTest {
        val scheduled = TvChannel("2", "Two", mode = "virtual")
        val next = show.copy(id = "later", channelId = scheduled.id, startAt = timestamp(300_000), endAt = timestamp(600_000), title = "Film")
        val session = ChannelSessionState(channelId = scheduled.id, next = GuideCell(
            next.id, 300_000L, 600_000L, TvGuideCell(next.startAt, next.endAt, TvGuideCell.STATUS_PROGRAM, next),
        ))
        assertEquals("Film", viewer.nextProgram(scheduled, session, 100_000)?.heading)
        assertNull(viewer.nextProgram(scheduled, session, 300_000))
        assertNull(viewer.nextProgram(station, session, 100_000))
        val api = object : LiveTvApi by LiveTvTestServer() {
            override suspend fun onNow(query: TvOnNowQuery): ApiResult<TvOnNowPage> {
                val item = TvOnNowItem(station, TvOnNowSlot(show), next = TvOnNowSlot(next.copy(channelId = station.id, title = "Sport")))
                return ApiResult.Success(TvOnNowPage(listOf(item), serverTime = timestamp(currentTime)))
            }
        }
        viewer.watch(station, GuideUiState()) { it() }
        val store = LiveTvStore(api, NoTvSettings, backgroundScope, { currentTime }, { emptyFlow() })
        backgroundScope.launch { viewer.refreshPrograms(store, station) }
        runCurrent()
        assertEquals("Sport", viewer.nextProgram(station, session, 100_000)?.heading)
        assertNull(viewer.nextProgram(station, session, 300_000))
    }

    @Test
    fun scheduledTitleFollowsTheMatchingSessionUntilItsSlotEnds() {
        val scheduled = station.copy(mode = "virtual")
        val state = ChannelSessionState(channelId = scheduled.id, program = show, slotEndAtMs = 200_000L)
        assertEquals("News", viewer.currentProgram(scheduled, state, 100_000)?.heading)
        assertNull(viewer.currentProgram(scheduled, state, 200_000))
        assertEquals("News", viewer.currentProgram(scheduled, state.copy(paused = true), 200_000)?.heading)
        assertNull(viewer.currentProgram(scheduled, state.copy(channelId = "other"), 100_000))
    }
}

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
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ChannelSessionTest {
    private class Rig(val scope: TestScope) {
        val api = FakeLiveTvApi()
        val settings = FakeLiveTvSettings()
        val clock = { T0 + scope.testScheduler.currentTime }
        val store = LiveTvStore(api, settings, scope.backgroundScope, clock, noFrames)
        val log = mutableListOf<String>()
        val session = ChannelSession(store, scope.backgroundScope, clock) { log += it }
        val state get() = session.state.value
        val play get() = assertNotNull(state.play)

        /** The channel whose program plays, from the item's name. */
        val playingChannel get() = play.contentId.removePrefix("item-").substringBefore('-')

        /** Every channel plays a program that ends [slotMs] after the hour it was tuned in. */
        fun onAirEverywhere(slotMs: Long = 30 * MINUTE) {
            api.tuneAnswer = { id ->
                val n = (clock() - T0) / slotMs
                ApiResult.Success(onAir("$id-p$n", "${100 + n}", T0 + (n + 1) * slotMs, clock(), position = (clock() - T0 - n * slotMs) / 1000.0))
            }
        }
    }

    private fun TestScope.rig() = Rig(this).also { it.onAirEverywhere() }

    @Test
    fun handsThePlayerTheTunedFileAndItsCatalogItem() = runTest {
        val rig = rig()
        rig.session.open("2")
        runCurrent()

        assertEquals(ChannelPhase.Playing, rig.state.phase)
        assertEquals("2", rig.playingChannel)
        assertEquals(100, rig.play.fileId)
        assertEquals("item-2-p0", rig.play.contentId)
    }

    @Test
    fun theSeekLimitIsTheTunedPositionPlusTheTimeSinceTheAnswer() = runTest {
        val rig = rig()
        advanceTimeBy(5 * MINUTE)
        rig.session.open("2")
        runCurrent()
        assertEquals(300.0, rig.session.livePositionSeconds())

        advanceTimeBy(42_000)

        assertEquals(342.0, rig.session.livePositionSeconds())
    }

    @Test
    fun aNetworkThatReturnsEndsTheWaitOfAPlayThatBroke() = runTest {
        val rig = rig()
        rig.session.open("2")
        runCurrent()
        // From the second failure in a row on, each waits a quarter of a minute and no longer.
        repeat(3) { round ->
            rig.session.playerStartFailed(rig.play, transient = true)
            if (round < 2) advanceTimeBy(15_100)
        }
        assertEquals(ChannelPhase.StartFailed(retrying = true), rig.state.phase)

        rig.session.networkReturned()
        runCurrent()

        assertEquals(ChannelPhase.Playing, rig.state.phase)
        val playing = rig.play.mountKey
        // A program that plays keeps its player.
        rig.session.networkReturned()
        runCurrent()
        assertEquals(playing, rig.play.mountKey)
    }

    @Test
    fun startsOneNewPlayForTheNextProgramAndIgnoresTheOldFilesLateEnd() = runTest {
        val rig = rig()
        rig.session.open("2")
        runCurrent()
        val first = rig.play

        advanceTimeBy(30 * MINUTE + 1_000)
        val second = rig.play
        assertNotEquals(first.playKey, second.playKey)
        assertEquals(101, second.fileId)
        rig.session.playerEnded(first)
        advanceTimeBy(10_000)

        assertEquals(second, rig.state.play)
        assertEquals(2, rig.log.count { it.startsWith("livetv_play_start") })
    }

    @Test
    fun aPausedChannelKeepsWhatWasPausedUntilPlay() = runTest {
        val rig = rig()
        rig.session.open("2")
        runCurrent()
        val paused = rig.play
        rig.session.setPaused(true)

        // The next program starts, then the channel goes quiet, then another one starts.
        advanceTimeBy(30 * MINUTE + 1_000)
        assertEquals(paused, rig.state.play)
        val onAir = rig.api.tuneAnswer
        rig.api.tuneAnswer = { ApiResult.Success(unavailable(60, rig.clock())) }
        advanceTimeBy(30 * MINUTE)
        assertEquals(paused, rig.state.play)
        rig.api.tuneAnswer = onAir
        advanceTimeBy(5 * MINUTE)
        assertEquals(paused, rig.state.play)
        assertEquals(ChannelPhase.Playing, rig.state.phase)
        assertEquals("2-p0", rig.state.program?.id)

        rig.session.setPaused(false)
        runCurrent()
        assertEquals("item-2-p2", rig.play.contentId)
        assertEquals(ChannelPhase.Playing, rig.state.phase)
    }

    @Test
    fun aChannelOpenedPausedNamesWhatIsOnAndPlaysNothingUntilPlay() = runTest {
        val rig = rig()
        rig.session.open("2", paused = true)
        runCurrent()
        assertEquals("2-p0", rig.state.program?.id)
        advanceTimeBy(30 * MINUTE + 1_000)
        rig.session.resumed()
        rig.session.networkReturned()
        runCurrent()
        assertEquals("2-p1", rig.state.program?.id)
        assertNull(rig.state.play)
        assertTrue(rig.state.paused)

        rig.session.setPaused(false)
        runCurrent()
        assertEquals("item-2-p1", rig.play.contentId)
        // The pause was that channel's. Another one the viewer picks plays.
        rig.session.setPaused(true)
        rig.session.open("1")
        runCurrent()
        assertEquals("1", rig.playingChannel)
    }

    @Test
    fun aPausedPlayThatBreaksIsNotStartedAgainUntilPlay() = runTest {
        val rig = rig()
        rig.session.open("2")
        runCurrent()
        val first = rig.play
        rig.session.setPaused(true)
        rig.session.playerStartFailed(first, transient = true)
        advanceTimeBy(10 * MINUTE)
        assertNull(rig.state.play)
        // Nothing is being tried again, and the screen must not say so.
        assertEquals(ChannelPhase.Tuning, rig.state.phase)

        rig.session.setPaused(false)
        runCurrent()
        assertEquals(first.playKey, rig.play.playKey)
        assertNotEquals(first.mountKey, rig.play.mountKey)
    }

    @Test
    fun aRetuneThatNamesTheSameProgramKeepsThePlayerAcrossTheBackground() = runTest {
        val rig = rig()
        rig.session.open("2")
        runCurrent()
        val first = rig.play

        // Paused, then two minutes in the background, then back.
        rig.session.playerReported(first, positionSeconds = 12.0, playing = false)
        advanceTimeBy(2 * MINUTE)
        rig.session.resumed()
        runCurrent()

        assertEquals(first, rig.state.play)
        assertEquals(1, rig.log.count { it.startsWith("livetv_play_start") })
        // The channel moved on meanwhile: the viewer is offered the way back.
        assertTrue(rig.state.behindLive)
    }

    @Test
    fun behindLiveIsNotClaimedWhileAStreamIsOnlyStarting() = runTest {
        val rig = rig()
        rig.session.open("2")
        runCurrent()

        rig.session.playerReported(rig.play, positionSeconds = 0.0, playing = true)
        advanceTimeBy(8_000)
        rig.session.playerReported(rig.play, positionSeconds = 3.0, playing = true)

        assertFalse(rig.state.behindLive)
    }

    @Test
    fun saysNothingIsPlayingWhenTheFileIsShorterThanItsSlotWithTheChannelStillUsable() = runTest {
        val rig = rig()
        rig.session.open("2")
        runCurrent()

        advanceTimeBy(10 * MINUTE)
        rig.session.playerEnded(rig.play)
        runCurrent()
        assertEquals(ChannelPhase.BetweenPrograms, rig.state.phase)
        assertNull(rig.state.play)

        rig.session.open("3")
        runCurrent()
        assertEquals("3", rig.playingChannel)
    }

    @Test
    fun anUnavailableChannelWaitsCalmlyThenPlays() = runTest {
        val rig = rig()
        rig.api.tuneAnswer = { ApiResult.Success(unavailable(60, rig.clock())) }
        rig.session.open("2")
        runCurrent()
        assertEquals(ChannelPhase.NothingPlaying, rig.state.phase)

        rig.onAirEverywhere()
        advanceTimeBy(61_000)

        assertEquals(ChannelPhase.Playing, rig.state.phase)
    }

    @Test
    fun triesTheSameProgramAgainAfterAServerErrorEachTimeAfterALongerWait() = runTest {
        val rig = rig()
        rig.session.open("2")
        runCurrent()
        val first = rig.play

        rig.session.playerStartFailed(first, transient = true)
        assertEquals(ChannelPhase.StartFailed(retrying = true), rig.state.phase)
        assertNull(rig.state.play)
        advanceTimeBy(4_900)
        assertNull(rig.state.play)
        advanceTimeBy(200)
        val second = rig.play
        assertEquals(first.playKey, second.playKey)
        assertEquals(first.attempt + 1, second.attempt)

        rig.session.playerStartFailed(second, transient = true)
        advanceTimeBy(14_000)
        assertNull(rig.state.play)
        advanceTimeBy(1_500)
        assertEquals(first.attempt + 2, rig.play.attempt)
    }

    @Test
    fun aPlayerThatStopsAfterFailingToStartIsNotTheEndOfItsProgram() = runTest {
        val rig = rig()
        rig.session.open("2")
        runCurrent()
        val first = rig.play

        // A stream with nothing in it: the player reports the failure, and stops.
        rig.session.playerStartFailed(first, transient = true)
        rig.session.playerEnded(first)
        assertEquals(ChannelPhase.StartFailed(retrying = true), rig.state.phase)
        advanceTimeBy(5_100)

        // The same program is tried again instead of waiting out its slot.
        assertEquals(first.playKey, rig.play.playKey)
        assertEquals(first.attempt + 1, rig.play.attempt)
    }

    @Test
    fun aRefusedStartWaitsForTheNextProgram() = runTest {
        val rig = rig()
        advanceTimeBy(29 * MINUTE + 58_000)
        rig.session.open("2")
        runCurrent()
        val first = rig.play

        rig.session.playerStartFailed(first, transient = false)
        assertEquals(ChannelPhase.StartFailed(retrying = false), rig.state.phase)
        // The next program is on air two seconds later, but never sooner than the wait.
        advanceTimeBy(4_000)
        assertNull(rig.state.play)
        advanceTimeBy(2_000)

        assertNotEquals(first.playKey, rig.play.playKey)
    }

    @Test
    fun aRefusedStartIsNotTriedAgainWhileItsProgramIsStillOn() = runTest {
        val rig = rig()
        rig.session.open("2")
        runCurrent()

        rig.session.playerStartFailed(rig.play, transient = false)
        advanceTimeBy(10 * MINUTE)

        assertNull(rig.state.play)
        assertEquals(1, rig.log.count { it.startsWith("livetv_play_start") })
    }

    @Test
    fun theChannelCanStillBeChangedFromAFailure() = runTest {
        val rig = rig()
        rig.session.open("2")
        runCurrent()
        rig.session.playerStartFailed(rig.play, transient = false)

        rig.session.open("1")
        runCurrent()

        assertEquals("1", rig.playingChannel)
        assertEquals(ChannelPhase.Playing, rig.state.phase)
    }

    @Test
    fun saysSoWhenAChannelOpenedByItsIdIsNotInTheLineup() = runTest {
        val rig = rig()
        rig.api.tuneAnswer = { notFound() }

        rig.session.open("withheld")
        runCurrent()

        assertEquals(ChannelPhase.ChannelGone, rig.state.phase)
        assertEquals("withheld", rig.state.channelId)
    }

    @Test
    fun saysNotAvailableWhenTvIsTurnedOffUnderIt() = runTest {
        val rig = rig()
        rig.session.open("2")
        runCurrent()
        assertIs<ChannelPhase.Playing>(rig.state.phase)

        rig.api.capability = ApiResult.Success(org.siloserver.silo.model.livetv.TvCapabilities("disabled", true))
        rig.store.onFrame(TvFrame(TvFrame.Kind.Event, TvFrame.GUIDE_CHANGED, null))
        runCurrent()

        assertEquals(ChannelPhase.NotAvailable, rig.state.phase)
        assertNull(rig.state.play)
    }

    @Test
    fun theLastChannelIsWrittenAfterFiveSecondsOnAChannelNotWhileZapping() = runTest {
        val rig = rig()
        rig.session.open("1")
        runCurrent()
        advanceTimeBy(3_000)
        rig.session.open("2")
        advanceTimeBy(3_000)
        rig.session.open("3")
        advanceTimeBy(4_900)
        assertTrue(rig.settings.writes.isEmpty())

        advanceTimeBy(200)

        assertEquals(listOf("3"), rig.settings.writes)
    }

    @Test
    fun theLastChannelIsNotWrittenAgainWhenItAlreadyHoldsThisChannel() = runTest {
        val rig = rig()
        rig.settings.lastChannel = "2"
        rig.session.open("2")
        advanceTimeBy(60_000)
        rig.session.resumed()
        advanceTimeBy(60_000)

        assertTrue(rig.settings.writes.isEmpty())
    }

    @Test
    fun theLastChannelIsNotWrittenForAChannelWithNothingOnAir() = runTest {
        val rig = rig()
        rig.api.tuneAnswer = { ApiResult.Success(unavailable(300, rig.clock())) }
        rig.session.open("2")
        advanceTimeBy(60_000)

        assertTrue(rig.settings.writes.isEmpty())
    }

    // -- A play that breaks --

    @Test
    fun aStreamThatBreaksMidPlayIsTriedAgainFromWhereTheChannelIsByThen() = runTest {
        val rig = rig()
        rig.session.open("2")
        runCurrent()
        val first = rig.play
        rig.session.playerReported(first, positionSeconds = 10.0, playing = true)
        advanceTimeBy(2 * MINUTE)

        // The stream closed twenty-eight minutes short of its file.
        rig.session.playerStartFailed(first, transient = true)
        assertEquals(ChannelPhase.StartFailed(retrying = true), rig.state.phase)
        assertNull(rig.state.play)
        advanceTimeBy(5_100)

        // The same program, a new player, starting at the channel's position now.
        assertEquals(first.playKey, rig.play.playKey)
        assertEquals(first.attempt + 1, rig.play.attempt)
        assertEquals(125.1, rig.session.livePositionSeconds())
    }

    @Test
    fun aPlayThatBreaksRightAfterEachStartStillBacksOff() = runTest {
        val rig = rig()
        rig.session.open("2")
        runCurrent()
        val first = rig.play
        rig.session.playerReported(first, positionSeconds = 1.0, playing = true)
        rig.session.playerStartFailed(first, transient = true)
        advanceTimeBy(5_100)
        val second = rig.play
        // A picture for two seconds is not a play that works.
        rig.session.playerReported(second, positionSeconds = 1.0, playing = true)
        advanceTimeBy(2_000)
        rig.session.playerReported(second, positionSeconds = 3.0, playing = true)
        rig.session.playerStartFailed(second, transient = true)

        advanceTimeBy(14_000)
        assertNull(rig.state.play)
        advanceTimeBy(1_500)
        assertEquals(first.attempt + 2, rig.play.attempt)
    }

    @Test
    fun aPlayThatRanSteadilyStartsTheWaitsOverWhenItBreaks() = runTest {
        val rig = rig()
        rig.session.open("2")
        runCurrent()
        val first = rig.play
        rig.session.playerStartFailed(first, transient = true)
        advanceTimeBy(5_100)
        val second = rig.play
        rig.session.playerReported(second, positionSeconds = 1.0, playing = true)
        advanceTimeBy(40_000)
        rig.session.playerReported(second, positionSeconds = 41.0, playing = true)

        rig.session.playerStartFailed(second, transient = true)
        advanceTimeBy(5_100)

        assertEquals(first.attempt + 2, rig.play.attempt)
    }

    // -- The lineup and the feature changing under a channel --

    @Test
    fun aChannelThatLeftTheLineupRefreshesTheListsAndPlaysAgainWhenTheyHoldItOnceMore() = runTest {
        val rig = rig()
        rig.store.ensureLineup()
        runCurrent()
        val readsBefore = rig.api.count("channels")
        rig.api.channelItems = listOf(tvChannel("1"), tvChannel("3"))
        rig.api.tuneAnswer = { notFound() }

        rig.session.open("2")
        runCurrent()

        assertEquals(ChannelPhase.ChannelGone, rig.state.phase)
        // The lists are read again, once.
        assertEquals(readsBefore + 1, rig.api.count("channels"), rig.api.calls.toString())

        rig.api.channelItems = listOf(tvChannel("1"), tvChannel("2"), tvChannel("3"))
        rig.onAirEverywhere()
        rig.store.reloadLineup()
        runCurrent()

        assertEquals(ChannelPhase.Playing, rig.state.phase)
        assertEquals("2", rig.playingChannel)
    }

    @Test
    fun aChannelBackInTheLineupPlaysOnceItCanBeReadThoughTheFirstReadFailed() = runTest {
        val rig = rig()
        rig.store.ensureLineup()
        runCurrent()
        rig.api.channelItems = listOf(tvChannel("1"), tvChannel("3"))
        rig.api.tuneAnswer = { notFound() }
        rig.session.open("2")
        runCurrent()
        assertEquals(ChannelPhase.ChannelGone, rig.state.phase)

        // The new lists arrive, and then the network goes.
        rig.api.channelItems = listOf(tvChannel("1"), tvChannel("2"), tvChannel("3"))
        rig.api.afterChannels = { rig.api.offline = true }
        rig.onAirEverywhere()
        rig.store.reloadLineup()
        runCurrent()
        assertEquals(ChannelPhase.ChannelGone, rig.state.phase)

        rig.api.offline = false
        advanceTimeBy(5_001)
        assertEquals("2", rig.playingChannel)
    }

    @Test
    fun liveTvComingBackOnTunesTheChannelAgain() = runTest {
        val rig = rig()
        rig.session.open("2")
        runCurrent()
        rig.api.capability = ApiResult.Success(org.siloserver.silo.model.livetv.TvCapabilities("disabled", true))
        rig.store.refreshCapability()
        runCurrent()
        assertEquals(ChannelPhase.NotAvailable, rig.state.phase)

        rig.api.capability = ApiResult.Success(org.siloserver.silo.model.livetv.TvCapabilities("available", true))
        rig.store.refreshCapability()
        runCurrent()

        assertEquals(ChannelPhase.Playing, rig.state.phase)
        assertEquals("2", rig.playingChannel)
    }

    @Test
    fun aClockStepAsksTheServerAgainAndKeepsThePlayer() = runTest {
        val rig = rig()
        rig.session.open("2")
        runCurrent()
        val first = rig.play
        val tunes = rig.api.count("tune")

        rig.store.deviceClockChanged()
        runCurrent()

        assertEquals(tunes + 1, rig.api.count("tune"))
        assertEquals(first, rig.state.play)
    }

    // -- The channel's own guide read --

    @Test
    fun theChannelReadsAShortGuideAndReadsAgainOnlyWhenItsSlotIsOver() = runTest {
        val rig = rig()
        val windows = mutableListOf<Long>()
        rig.api.guideAnswer = { query ->
            windows += query.endMs - query.startMs
            ApiResult.Success(guidePage(emptyList(), query.startMs, query.endMs))
        }

        rig.session.open("2")
        runCurrent()

        // A half-hour slot: the read reaches an hour past it, not six hours.
        assertEquals(1, windows.size)
        assertTrue(windows.single() <= 2 * 60 * MINUTE, "read ${windows.single() / MINUTE} minutes")

        // Programs roll over inside what was read: nothing more is asked.
        advanceTimeBy(31 * MINUTE)
        assertEquals(1, windows.size)
        // Past its end, the next program brings one more read.
        advanceTimeBy(90 * MINUTE)
        assertEquals(2, windows.size)
    }

    // -- A slot the server took out --

    @Test
    fun aStartIsTriedAgainOnlyAfterATuneAndASlotTheServerTookOutReadsAsNothingScheduled() = runTest {
        val rig = rig()
        rig.session.open("2")
        runCurrent()
        val first = rig.play

        // The start answers 404: the file is gone, and the server takes the slot out.
        rig.session.playerStartFailed(first, transient = true)
        rig.api.tuneAnswer = { ApiResult.Success(unavailable(retryAfterSeconds = 120, serverNowMs = rig.clock())) }
        advanceTimeBy(5_100)

        assertEquals(ChannelPhase.NothingPlaying, rig.state.phase)
        assertNull(rig.state.play)
        assertEquals(1, rig.log.count { it.startsWith("livetv_play_start") })
    }

    @Test
    fun aStandingRefusalOfASlotTheServerTookOutReadsAsNothingScheduledAtOnce() = runTest {
        val rig = rig()
        rig.session.open("2")
        runCurrent()
        val first = rig.play
        rig.api.tuneAnswer = { ApiResult.Success(unavailable(retryAfterSeconds = 120, serverNowMs = rig.clock())) }

        rig.session.playerStartFailed(first, transient = false)
        runCurrent()

        assertEquals(ChannelPhase.NothingPlaying, rig.state.phase)
    }

    @Test
    fun nextComesFromTheChannelsOwnRowAndNoOtherChannelIsRead() = runTest {
        val rig = rig()
        val asked = mutableListOf<String?>()
        rig.api.guideAnswer = { query ->
            asked += query.channelId
            val rows = listOfNotNull(query.channelId).map { id ->
                org.siloserver.silo.model.livetv.TvGuideRow(
                    tvChannel(id),
                    listOf(
                        programCell("$id-now", query.startMs, T0 + 30 * MINUTE),
                        programCell("$id-next", T0 + 30 * MINUTE, query.endMs),
                    ),
                )
            }
            ApiResult.Success(guidePage(rows, query.startMs, query.endMs))
        }

        rig.session.open("2")
        runCurrent()

        assertEquals(listOf<String?>("2"), asked)
        assertEquals("2-next", rig.state.next?.program?.id)
    }

    @Test
    fun changingChannelWhileTheRowBeforeIsStillBeingReadReadsTheNewChannelsRow() = runTest {
        val rig = rig()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val asked = mutableListOf<String?>()
        rig.api.guideAnswer = { query ->
            asked += query.channelId
            ApiResult.Success(
                guidePage(
                    listOf(
                        org.siloserver.silo.model.livetv.TvGuideRow(
                            tvChannel(query.channelId ?: "x"),
                            listOf(
                                programCell("${query.channelId}-now", query.startMs, T0 + 30 * MINUTE),
                                programCell("${query.channelId}-next", T0 + 30 * MINUTE, query.endMs),
                            ),
                        ),
                    ),
                    query.startMs,
                    query.endMs,
                ),
            )
        }
        rig.api.guideGate = gate
        rig.session.open("2")
        runCurrent()
        assertEquals(listOf<String?>("2"), asked)
        rig.api.guideGate = null
        rig.session.open("1")
        gate.complete(Unit)
        runCurrent()

        assertEquals("1-next", rig.state.next?.program?.id)
        assertTrue("1" in asked)
    }
}

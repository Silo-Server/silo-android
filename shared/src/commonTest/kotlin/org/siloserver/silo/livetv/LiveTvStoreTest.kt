package org.siloserver.silo.livetv

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.livetv.TvCapabilities
import org.siloserver.silo.model.livetv.TvGroup
import org.siloserver.silo.model.livetv.TvHomeRow
import org.siloserver.silo.model.livetv.TvHomeRows
import org.siloserver.silo.model.livetv.TvOnNowItem
import org.siloserver.silo.model.livetv.TvOnNowPage
import org.siloserver.silo.model.livetv.TvOnNowQuery
import org.siloserver.silo.network.ApiResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LiveTvStoreTest {
    private class Rig(scope: TestScope, frames: () -> Flow<String> = noFrames) {
        val api = FakeLiveTvApi()
        val settings = FakeLiveTvSettings()
        val store = LiveTvStore(api, settings, scope.backgroundScope, { T0 + scope.testScheduler.currentTime }, frames)
        var guideReloads = 0
        val scheduleChanges = mutableListOf<Boolean>()

        init {
            scope.backgroundScope.launch { store.guideReloads.collect { guideReloads++ } }
            scope.backgroundScope.launch { store.scheduleChanges.collect { scheduleChanges += it } }
        }

        /** The star of a row read before the profile changed anything. */
        fun starOnScreen(id: String) = store.withFavorites(tvChannel(id), 0L).favorite

        /** The star of a row the server answers now. */
        fun starReadNow(id: String) = store.withFavorites(api.channelItems.first { it.id == id }, store.readStamp()).favorite
    }

    private fun TestScope.loaded(frames: () -> Flow<String> = noFrames): Rig {
        val rig = Rig(this, frames)
        runCurrent()
        rig.store.ensureLineup()
        runCurrent()
        return rig
    }

    private fun snapshot(revision: String?) = TvFrame(TvFrame.Kind.Snapshot, null, revision)
    private fun guideChanged(revision: String?) = TvFrame(TvFrame.Kind.Event, TvFrame.GUIDE_CHANGED, revision)
    private fun collectionsChanged(revision: String?) = TvFrame(TvFrame.Kind.Event, TvFrame.COLLECTIONS_CHANGED, revision)

    @Test
    fun homeReadsOnlyEligibleRowsOnePageEach() = runTest {
        val rig = Rig(this)
        val row = TvHomeRow("first", "favorites", 2, available = true, hidden = false)
        rig.api.rows = TvHomeRows(listOf(
            row,
            row.copy(id = "hidden", hidden = true),
            row.copy(id = "missing", source = "collection"),
            row.copy(id = "group", source = "group", group = "News", itemLimit = 100),
            row.copy(id = "collection", source = "collection", collectionId = "col"),
            row.copy(id = "blocked", available = false),
        ))
        val requests = mutableListOf<TvOnNowQuery>()
        rig.api.onNowAnswer = {
            requests += it
            ApiResult.Success(TvOnNowPage(
                items = rig.api.channelItems.map { channel -> TvOnNowItem(channel) },
            ))
        }
        rig.store.refreshCapability()
        assertTrue(rig.store.homeRows().rows.isEmpty())
        assertEquals(0, rig.api.count("homeRows"))
        rig.api.capability = ApiResult.Success(TvCapabilities("available", true, homeRows = true))
        rig.store.refreshCapability()
        val rows = rig.store.homeRows().rows
        assertEquals(listOf("first", "group", "collection"), rows.map { it.row.id })
        assertEquals(2, rows.first().onNow.items.size)
        assertEquals(3, requests.size)
        assertTrue(requests.first().favoritesOnly)
        assertEquals("News", requests[1].group)
        assertEquals(50, requests[1].limit)
        assertEquals("col", requests.last().collectionId)
        rig.store.reset()
        assertFalse(rig.store.homeRowsAvailable.value)
        rig.api.capability = ApiResult.Success(TvCapabilities("available", false, homeRows = true))
        rig.store.refreshCapability()
        assertTrue(rig.store.homeRows().rows.isEmpty())
        assertEquals(1, rig.api.count("homeRows"))
    }

    @Test
    fun anExtraBufferIsOfferedOnlyToAProfileWithLiveChannels() = runTest {
        val rig = Rig(this)
        val offers = TvCapabilities("available", true, supportedModes = listOf("scheduled", "live"), liveBufferDefaultSeconds = 0)
        for (without in listOf(
            offers.copy(liveBufferDefaultSeconds = null),
            offers.copy(supportedModes = listOf("scheduled")),
            offers.copy(allowed = false),
            offers.copy(state = "disabled"),
        )) {
            rig.api.capability = ApiResult.Success(offers)
            rig.store.refreshCapability()
            assertEquals(0, rig.store.liveBufferDefault.value)
            rig.api.capability = ApiResult.Success(without)
            rig.store.refreshCapability()
            assertNull(rig.store.liveBufferDefault.value)
        }
    }

    @Test
    fun removingAndRestoringHomeAccessInvalidatesThePreviousReturnAndPendingRead() = runTest {
        val rig = Rig(this)
        val allowed = TvCapabilities("available", true, homeRows = true)
        rig.api.capability = ApiResult.Success(allowed)
        rig.api.rows = TvHomeRows(listOf(TvHomeRow("row", "favorites", 1, available = true, hidden = false)))
        rig.api.onNowAnswer = { ApiResult.Success(TvOnNowPage(items = listOf(onNowItem("1", "show")))) }
        rig.store.refreshCapability()
        val before = rig.store.homeRowsGeneration.value
        rig.store.refreshCapability()
        assertEquals(before, rig.store.homeRowsGeneration.value)

        rig.api.onNowGate = CompletableDeferred()
        val read = launch { assertTrue(rig.store.homeRows().rows.isEmpty()) }
        runCurrent()
        assertEquals(1, rig.api.count("on-now"))
        rig.api.capability = ApiResult.Success(allowed.copy(homeRows = false))
        rig.store.refreshCapability()
        rig.api.capability = ApiResult.Success(allowed)
        rig.store.refreshCapability()
        assertTrue(rig.store.homeRowsGeneration.value != before)
        rig.api.onNowGate!!.complete(Unit)
        read.join()
        assertEquals(1, rig.store.homeRows().rows.size)
    }

    @Test
    fun switchingBetweenTwoEnabledProfilesDiscardsTheEntirePreviousPreview() = runTest {
        val rig = Rig(this)
        val row = TvHomeRow("first", "favorites", 2, available = true, hidden = false)
        rig.api.rows = TvHomeRows(listOf(row, row.copy(id = "second")))
        rig.api.capability = ApiResult.Success(TvCapabilities("available", true, homeRows = true))
        rig.store.refreshCapability()
        rig.api.onNowGate = CompletableDeferred()
        rig.api.onNowAnswer = { ApiResult.Success(TvOnNowPage(items = listOf(TvOnNowItem(tvChannel("1"))))) }
        val read = launch { assertTrue(rig.store.homeRows().rows.isEmpty()) }
        runCurrent()
        assertEquals(1, rig.api.count("on-now"))
        rig.store.reset()
        rig.store.refreshCapability()
        rig.api.onNowGate!!.complete(Unit)
        read.join()
        assertEquals(1, rig.api.count("on-now"))
    }

    @Test
    fun homeUsesTheProfileClockBeforeOpeningTheGuideAndDropsALateAnswerAfterSwitch() = runTest {
        val rig = Rig(this)
        rig.api.capability = ApiResult.Success(TvCapabilities("available", true, homeRows = true))
        rig.api.rows = TvHomeRows(listOf(TvHomeRow("row", "favorites", 1, available = true, hidden = false)))
        rig.api.onNowAnswer = { ApiResult.Success(TvOnNowPage(items = listOf(onNowItem("1", "show")))) }
        rig.store.refreshCapability()
        rig.settings.timezone = "Europe/Berlin"
        assertEquals(1, rig.store.homeRows().rows.size)
        assertEquals("Europe/Berlin", rig.store.chosenTimeZone.value)
        assertEquals(0, rig.api.count("channels"))
        assertTrue(rig.settings.writes.isEmpty())

        rig.settings.timeZoneGate = CompletableDeferred()
        val late = launch { assertTrue(rig.store.homeRows().rows.isEmpty()) }
        runCurrent()
        rig.store.reset()
        rig.store.refreshCapability()
        rig.settings.timeZoneGate!!.complete(Unit)
        late.join()
        assertNull(rig.store.chosenTimeZone.value)
        assertEquals(1, rig.api.count("on-now"))
        rig.settings.timezone = null
        rig.store.homeRows()
        assertNull(rig.store.chosenTimeZone.value)
    }

    @Test
    fun aHomeRowThatCannotBeReadStaysAsItWasAndOneThatIsGoneLeaves() = runTest {
        val rig = Rig(this)
        val row = TvHomeRow("first", "favorites", 2, available = true, hidden = false)
        rig.api.rows = TvHomeRows(listOf(row, row.copy(id = "col", source = "collection", collectionId = "col")))
        rig.api.capability = ApiResult.Success(TvCapabilities("available", true, homeRows = true))
        rig.store.refreshCapability()
        fun shows(program: String) = ApiResult.Success(TvOnNowPage(items = listOf(onNowItem("1", program))))
        rig.api.onNowAnswer = { shows("before") }
        val shown = rig.store.homeRows()
        assertEquals(listOf("first", "col"), shown.rows.map { it.row.id })
        assertFalse(shown.failed)

        // One row fails in passing, the other is read.
        rig.api.onNowAnswer = { if (it.favoritesOnly) ApiResult.Error(503, "unavailable", "") else shows("after") }
        val partly = rig.store.homeRows(shown.rows)
        assertEquals(listOf("before", "after"), partly.rows.map { it.onNow.items.single().now?.program?.id })
        assertTrue(partly.failed)

        // Without a network not even the layout can be read.
        rig.api.offline = true
        assertEquals(LiveTvHomeAnswer(shown.rows, failed = true), rig.store.homeRows(shown.rows))
        rig.api.offline = false

        // The profile is no longer shown that collection: the server said so, and nothing failed.
        rig.api.onNowAnswer = { if (it.favoritesOnly) shows("after") else notFound() }
        val without = rig.store.homeRows(shown.rows)
        assertEquals(listOf("first"), without.rows.map { it.row.id })
        assertFalse(without.failed)

        // A layout without rows is an answer as well.
        rig.api.rows = TvHomeRows()
        assertEquals(LiveTvHomeAnswer(emptyList()), rig.store.homeRows(shown.rows))
    }

    // -- Capability gating --

    @Test
    fun theEntryShowsOnlyWhenTvIsOnAndTheProfileMayUseIt() = runTest {
        val rig = Rig(this)
        assertFalse(rig.store.available.value)
        // Still unknown: an open screen must not say "not available" yet.
        assertFalse(rig.store.knownUnavailable.value)

        for ((state, allowed, expected) in listOf(
            Triple("available", true, true),
            Triple("available", false, false),
            Triple("disabled", true, false),
        )) {
            rig.api.capability = ApiResult.Success(TvCapabilities(state, allowed))
            rig.store.refreshCapability()
            assertEquals(expected, rig.store.available.value, "$state allowed=$allowed")
            assertEquals(!expected, rig.store.knownUnavailable.value)
        }
    }

    @Test
    fun aFailedProbeKeepsThePreviousAnswerAndAServerWithoutTvHidesIt() = runTest {
        val rig = Rig(this)
        rig.store.refreshCapability()
        assertTrue(rig.store.available.value)

        rig.api.capability = ApiResult.NetworkError(IllegalStateException("offline"))
        rig.store.refreshCapability()
        assertTrue(rig.store.available.value)
        rig.api.capability = ApiResult.Error(500, "internal", "")
        rig.store.refreshCapability()
        assertTrue(rig.store.available.value)

        rig.api.capability = ApiResult.Error(404, "not_found", "")
        rig.store.refreshCapability()
        assertFalse(rig.store.available.value)
        assertTrue(rig.store.knownUnavailable.value)
    }

    @Test
    fun aProfileSwitchClearsEveryAnswerHeld() = runTest {
        val rig = loaded()
        rig.store.refreshCapability()
        rig.store.noteClockOffset(4_000)

        rig.store.reset()

        assertFalse(rig.store.available.value)
        assertFalse(rig.store.knownUnavailable.value)
        assertEquals(TvLineup(), rig.store.lineup.value)
        assertEquals(0L, rig.store.clockOffsetMs.value)
    }

    @Test
    fun anAnswerFromBeforeAProfileSwitchNeverShowsForTheNextProfile() = runTest {
        val rig = Rig(this)
        runCurrent()
        rig.api.channelsGate = CompletableDeferred()
        rig.store.ensureLineup()
        runCurrent()

        rig.store.reset()
        // The read the profile before started lands now.
        rig.api.channelsGate!!.complete(Unit)
        runCurrent()

        assertEquals(TvLineup(), rig.store.lineup.value)
    }

    @Test
    fun aReadThatAnswersTurnedOffHidesTheEntryAtOnce() = runTest {
        val rig = loaded()
        rig.store.refreshCapability()
        rig.api.tuneAnswer = { disabled() }
        rig.api.capability = ApiResult.Success(TvCapabilities("disabled", true))

        rig.store.tune("1")
        runCurrent()

        assertFalse(rig.store.available.value)
        assertTrue(rig.store.knownUnavailable.value)
        assertEquals(TvLineup(), rig.store.lineup.value)
    }

    @Test
    fun aProgramOrChannelReadThatAnswersTurnedOffHidesTheEntryToo() = runTest {
        val rig = loaded()
        rig.store.refreshCapability()
        assertTrue(rig.store.available.value)
        rig.api.programAnswer = { disabled() }
        rig.api.capability = ApiResult.Success(TvCapabilities("disabled", true))

        rig.store.program("p")
        runCurrent()

        assertFalse(rig.store.available.value)
        assertTrue(rig.store.knownUnavailable.value)
    }

    // -- Events --

    @Test
    fun theFirstSnapshotChangesNothing() = runTest {
        val rig = loaded()
        val reads = rig.api.count("channels")

        rig.store.onFrame(snapshot("rev"))
        runCurrent()

        assertEquals(reads, rig.api.count("channels"))
        assertEquals(0, rig.guideReloads)
        assertTrue(rig.scheduleChanges.isEmpty())
    }

    @Test
    fun guideChangedDropsGuidePagesEvenWhenTheRevisionIsTheSame() = runTest {
        val rig = loaded()
        val reads = rig.api.count("channels")
        val probes = rig.api.count("capabilities")

        rig.store.onFrame(guideChanged("rev"))
        runCurrent()

        assertEquals(1, rig.guideReloads)
        // A schedule rebuild leaves the lists and the slot on air as they are.
        assertEquals(reads, rig.api.count("channels"))
        assertEquals(listOf(false), rig.scheduleChanges)
        // The on/off switch arrives as this event.
        assertEquals(probes + 1, rig.api.count("capabilities"))
    }

    @Test
    fun aDifferentOrNullRevisionReloadsChannelsAndCollectionsAndTellsATunedChannel() = runTest {
        val rig = loaded()
        val reads = rig.api.count("channels")

        rig.api.revision = "rev2"
        rig.store.onFrame(guideChanged("rev2"))
        runCurrent()
        assertEquals(reads + 1, rig.api.count("channels"))
        assertEquals(listOf(true), rig.scheduleChanges)

        // Null: the server could not read the revision; treated as another one.
        rig.store.onFrame(guideChanged(null))
        runCurrent()
        assertEquals(reads + 2, rig.api.count("channels"))
        assertEquals(listOf(true, true), rig.scheduleChanges)
    }

    @Test
    fun collectionsChangedForTheRevisionHeldIsIgnoredAndANewOneReloadsWithoutRetuning() = runTest {
        val rig = loaded()
        val reads = rig.api.count("channels")

        rig.store.onFrame(collectionsChanged("rev"))
        runCurrent()
        assertEquals(reads, rig.api.count("channels"))
        assertEquals(0, rig.guideReloads)

        rig.api.revision = "rev2"
        rig.store.onFrame(collectionsChanged("rev2"))
        runCurrent()
        assertEquals(reads + 1, rig.api.count("channels"))
        assertEquals(1, rig.guideReloads)
        assertTrue(rig.scheduleChanges.isEmpty())
    }

    @Test
    fun aSnapshotAfterAReconnectDropsGuidePagesAndRetunesWhateverTheRevision() = runTest {
        val rig = loaded()
        rig.store.onFrame(snapshot("rev"))
        runCurrent()

        // The socket came back: it does not say what changed while it was away.
        rig.store.onFrame(snapshot("rev"))
        runCurrent()

        assertEquals(1, rig.guideReloads)
        assertEquals(listOf(true), rig.scheduleChanges)
    }

    @Test
    fun framesFromTheSocketAreDecodedAndApplied() = runTest {
        val socket = MutableSharedFlow<String>()
        val rig = loaded { socket }
        rig.store.refreshCapability()
        rig.store.connectRealtime()
        runCurrent()

        socket.emit("""{"type":"hello"}""")
        socket.emit("""{"type":"snapshot","channel":"tv","data":{"lineup_revision":"rev"}}""")
        socket.emit("""{"type":"event","channel":"catalog","event":"tv.guide_changed","data":{"lineup_revision":"x"}}""")
        socket.emit("""{"type":"event","channel":"tv","event":"tv.later_event","data":null}""")
        runCurrent()
        assertEquals(0, rig.guideReloads)

        socket.emit("""{"type":"event","channel":"tv","event":"tv.guide_changed","event_id":"1","data":{"lineup_revision":"rev"}}""")
        runCurrent()
        assertEquals(1, rig.guideReloads)
        // A null body is a revision other than the held one.
        socket.emit("""{"type":"event","channel":"tv","event":"tv.collections_changed","data":null}""")
        runCurrent()
        assertEquals(2, rig.guideReloads)

        // The end of a live session names it, and says nothing about the lineup.
        val ended = mutableListOf<String>()
        backgroundScope.launch { rig.store.endedSessions.collect { ended += it } }
        runCurrent()
        socket.emit("""{"type":"event","channel":"tv","event":"tv.session_ended","data":{"session_id":"s1","reason":"signed_out"}}""")
        socket.emit("""{"type":"event","channel":"tv","event":"tv.session_ended","data":null}""")
        runCurrent()
        assertEquals(listOf("s1"), ended)
        assertEquals(2, rig.guideReloads)
    }

    @Test
    fun aServerThatNeverServedTheCapabilityIsNotSubscribed() = runTest {
        var connections = 0
        val rig = Rig(this) { connections++; MutableSharedFlow() }
        rig.api.capability = ApiResult.Error(404, "not_found", "")
        rig.store.refreshCapability()

        rig.store.connectRealtime()
        advanceTimeBy(120_000)

        assertEquals(0, connections)
    }

    @Test
    fun eitherCollectionReadCanDisableTv() = runTest {
        for (hidden in listOf(false, true)) {
            val rig = loaded()
            rig.store.refreshCapability()
            rig.api.failCollections = hidden
            rig.api.capability = ApiResult.NetworkError(Exception())
            rig.store.reloadLineup()
            runCurrent()
            assertFalse(rig.store.available.value)
            assertFalse(rig.store.lineup.value.loaded)
        }
    }

    @Test
    fun transientCapabilityFailureRecoversWhileInFront() = runTest {
        val rig = Rig(this)
        rig.api.capability = ApiResult.NetworkError(Exception())
        rig.store.refreshCapability()
        rig.store.connectRealtime()
        runCurrent()
        rig.api.capability = ApiResult.Success(TvCapabilities("available", true))
        advanceTimeBy(30_000)
        assertTrue(rig.store.available.value)
    }

    @Test
    fun staleCapabilityCannotReopenTv() = runTest {
        val rig = loaded()
        val gate = CompletableDeferred<Unit>()
        rig.api.capabilityGate = gate
        launch { rig.store.refreshCapability() }
        runCurrent()
        rig.api.capabilityGate = null
        rig.api.capability = ApiResult.Success(TvCapabilities("disabled", false))
        rig.store.refreshCapability()
        gate.complete(Unit)
        runCurrent()
        assertFalse(rig.store.available.value)
    }

    @Test
    fun cancelledFavoriteDoesNotMaskLaterReads() = runTest {
        val rig = loaded()
        rig.api.favoriteGate = CompletableDeferred()
        val write = launch { rig.store.setFavorite("2", true) }
        runCurrent()
        write.cancel()
        runCurrent()
        assertFalse(rig.starReadNow("2"))
        assertNull(rig.store.favoriteMarks.value["2"])
    }

    @Test
    fun cancellingAQueuedToggleLeavesTheFirstWriteInControl() = runTest {
        val rig = loaded()
        val gate = CompletableDeferred<Unit>()
        rig.api.favoriteGate = gate
        launch { rig.store.setFavorite("2", true) }
        runCurrent()
        val second = launch { rig.store.setFavorite("2", false) }
        runCurrent()
        second.cancel()
        runCurrent()
        assertTrue(rig.starOnScreen("2"))
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, rig.api.count("favorite"))
        assertTrue(rig.starOnScreen("2"))
    }

    @Test
    fun refusedTogglePreservesAcceptedStarWhileReloadIsPending() = runTest {
        val rig = loaded()
        rig.api.channelsGate = CompletableDeferred()
        launch { rig.store.setFavorite("2", true) }
        runCurrent()
        rig.api.favoriteAnswer = notFound()
        rig.store.setFavorite("2", false)
        assertTrue(rig.starOnScreen("2"))
        rig.api.channelsGate!!.complete(Unit)
    }

    @Test
    fun aLostHideResponseReconcilesTheLineup() = runTest {
        val rig = loaded()
        rig.api.hideAnswer = ApiResult.NetworkError(Exception())
        rig.store.setCollectionHidden("col", true)
        runCurrent()
        assertTrue(rig.store.lineup.value.collections.isEmpty())
    }

    // -- Favorites and hidden collections --

    @Test
    fun aFavoriteTurnsAtOnceAndReloadsListsAndGuidesOnce() = runTest {
        val rig = loaded()
        val reads = rig.api.count("channels")
        rig.api.channelsGate = CompletableDeferred()

        val write = launch { rig.store.setFavorite("2", true) }
        runCurrent()
        // The star turned before the server's lists were read again.
        assertTrue(rig.starOnScreen("2"))
        rig.api.channelsGate!!.complete(Unit)
        runCurrent()
        write.join()

        assertEquals(reads + 1, rig.api.count("channels"))
        assertEquals(1, rig.guideReloads)

        // The server's echo of this profile's own write is not a second change.
        rig.store.onFrame(collectionsChanged(rig.api.revision))
        runCurrent()
        assertEquals(reads + 1, rig.api.count("channels"))
        assertEquals(1, rig.guideReloads)
    }

    @Test
    fun anEventThatArrivesBeforeTheOwnReloadLandedDoesNotReloadTwice() = runTest {
        val rig = loaded()
        val reads = rig.api.count("channels")
        rig.api.channelsGate = CompletableDeferred()

        val write = launch { rig.store.setFavorite("2", true) }
        runCurrent()
        val echo = launch { rig.store.onFrame(collectionsChanged(rig.api.revision)) }
        runCurrent()
        rig.api.channelsGate!!.complete(Unit)
        runCurrent()
        write.join()
        echo.join()

        assertEquals(reads + 1, rig.api.count("channels"))
        assertEquals(1, rig.guideReloads)
    }

    @Test
    fun aRefusedFavoriteTurnsBackAndReloadsNothing() = runTest {
        val rig = loaded()
        val reads = rig.api.count("channels")
        rig.api.favoriteAnswer = notFound()

        rig.store.setFavorite("2", true)
        runCurrent()

        assertFalse(rig.starOnScreen("2"))
        assertEquals(reads, rig.api.count("channels"))
        assertEquals(0, rig.guideReloads)
    }

    @Test
    fun hidingACollectionLeavesItInTheManageListSoItCanBeShownAgain() = runTest {
        val rig = loaded()

        rig.store.setCollectionHidden("col", true)
        runCurrent()
        assertTrue(rig.store.lineup.value.collections.isEmpty())
        assertEquals(listOf(true), rig.store.lineup.value.allCollections.map { it.hidden })

        // Undo.
        rig.store.setCollectionHidden("col", false)
        runCurrent()
        assertEquals(listOf("col"), rig.store.lineup.value.collections.map { it.id })
        assertEquals(2, rig.guideReloads)
    }

    @Test
    fun aResponseWithANewerLineupRevisionReloadsTheLists() = runTest {
        val rig = loaded()
        val reads = rig.api.count("channels")
        rig.api.revision = "rev2"
        rig.api.tuneAnswer = { ApiResult.Success(unavailable(60, T0).copy(lineupRevision = "rev2")) }

        rig.store.tune("1")
        runCurrent()

        assertEquals(reads + 1, rig.api.count("channels"))
        assertEquals(1, rig.guideReloads)
    }

    // -- Time zone --

    @Test
    fun timesFollowTheDeviceUntilTheProfilePicksAZone() = runTest {
        val unset = loaded()
        // `UTC` from the contract default is no viewer's choice.
        assertNull(unset.store.chosenTimeZone.value)

        val rig = Rig(this)
        rig.settings.timezone = "Europe/Berlin"
        rig.store.ensureLineup()
        runCurrent()
        assertEquals("Europe/Berlin", rig.store.chosenTimeZone.value)
    }

    @Test
    fun onlyTheCollectionsEventIsTheEchoOfAnOwnWriteAGuideEventAtTheSameRevisionIsNot() = runTest {
        val rig = loaded()
        rig.store.setFavorite("2", true)
        runCurrent()
        val reloads = rig.guideReloads
        val channelReads = rig.api.count("channels")

        // The echo of the write: nothing to do, the write already read everything.
        rig.store.onFrame(collectionsChanged(rig.api.revision))
        runCurrent()
        assertEquals(reloads, rig.guideReloads)

        // A schedule rebuild the server folded into a guide event at that same
        // revision, inside the echo window: the guides are read again.
        rig.store.onFrame(guideChanged(rig.api.revision))
        runCurrent()
        assertEquals(reloads + 1, rig.guideReloads)
        // The lists were not: the revision did not move.
        assertEquals(channelReads, rig.api.count("channels"))
    }

    @Test
    fun aFavoriteWriteThatAnswersAfterAProfileSwitchTouchesNothingOfTheNewProfile() = runTest {
        val rig = loaded()
        // Profile A's write is refused, and answers only after the switch to B.
        rig.api.favoriteAnswer = ApiResult.Error(500, "internal", "failed")
        val gate = CompletableDeferred<Unit>()
        rig.api.favoriteGate = gate
        val write = launch { rig.store.setFavorite("2", true) }
        runCurrent()

        rig.store.reset()
        rig.api.channelItems = listOf(tvChannel("2", favorite = true))
        rig.store.ensureLineup()
        runCurrent()
        val reads = rig.api.count("channels")
        gate.complete(Unit)
        write.join()
        runCurrent()

        // B's own favorite on the same channel id is not turned back by A's failure.
        assertTrue(rig.starReadNow("2"))
        assertTrue(rig.store.lineup.value.first!!.favorite)
        assertEquals(reads, rig.api.count("channels"))
    }

    @Test
    fun aLineupReadThatWasOutWhenTvWasTurnedOffPublishesNothing() = runTest {
        val rig = loaded()
        rig.store.refreshCapability()
        rig.api.channelsGate = CompletableDeferred()
        rig.store.reloadLineup()
        runCurrent()

        rig.api.capability = ApiResult.Success(TvCapabilities("disabled", true))
        rig.store.refreshCapability()
        rig.api.channelsGate!!.complete(Unit)
        runCurrent()

        assertEquals(TvLineup(), rig.store.lineup.value)
    }

    @Test
    fun listsReadAcrossALineupChangeAreReadAgainBeforeTheyArePublished() = runTest {
        val rig = Rig(this)
        // The lineup moves between the channel list and the collection lists, once.
        rig.api.afterChannels = {
            rig.api.afterChannels = {}
            rig.api.revision = "rev-2"
        }

        rig.store.ensureLineup()
        runCurrent()

        assertTrue(rig.store.lineup.value.loaded)
        assertEquals(2, rig.api.count("channels"))
    }

    @Test
    fun aReadOfTheGroupsThatBrokeOffDoesNotReplaceALongerList() = runTest {
        val rig = Rig(this)
        fun groups() = rig.store.lineup.value.groups.map { it.name }
        rig.api.groupItems = listOf(TvGroup("News"), TvGroup("Sports"))
        rig.store.reloadLineup().join()

        rig.api.groupItems = listOf(TvGroup("News"))
        rig.api.groupsCutShort = true
        rig.store.reloadLineup().join()
        assertEquals(listOf("News", "Sports"), groups())

        // A whole list replaces it, also a shorter one.
        rig.api.groupsCutShort = false
        rig.store.reloadLineup().join()
        assertEquals(listOf("News"), groups())
    }

    // -- The channel beside one, without the lineup --

    @Test
    fun quickStepsAnswerFromTheChannelsNearbyAndGoRoundTheEnds() = runTest {
        val rig = loaded()
        rig.api.channelItems = List(20_000) { tvChannel("$it") }
        var reads = rig.api.count("channels")

        var id = "1700"
        repeat(10) { id = rig.store.channelBeside(id, 1)!!.id }
        assertEquals("1710", id)
        assertEquals(1, rig.api.count("channels") - reads)

        reads = rig.api.count("channels")
        assertEquals("19999", rig.store.channelBeside("0", -1)?.id)
        assertEquals("0", rig.store.channelBeside("19999", 1)?.id)
        // A channel the profile hid has no place: up is the first, down the last.
        assertEquals("0", rig.store.channelBeside("hidden", 1)?.id)
        assertEquals("19999", rig.store.channelBeside("hidden", -1)?.id)
        // A few small pages at the ends, never the list between them.
        assertTrue(rig.api.count("channels") - reads <= 9)

        rig.api.channelItems = listOf(tvChannel("only"))
        rig.store.noteLineupRevision("next")
        assertNull(rig.store.channelBeside("only", 1))
    }

    @Test
    fun aStepAcrossAChangedLineupStillGoesToTheNextChannel() = runTest {
        val rig = loaded()
        rig.api.channelItems = List(100) { tvChannel("$it") }
        // Holds the channels 0 to 39.
        assertEquals("21", rig.store.channelBeside("20", 1)?.id)

        // Two channels appear above before the one after the last of those is read.
        rig.api.channelItems = listOf(tvChannel("new1"), tvChannel("new2")) + rig.api.channelItems
        rig.api.revision = "changed"
        assertEquals("40", rig.store.channelBeside("39", 1)?.id)
    }

    @Test
    fun aStepAfterTheProfileHidACollectionPassesItsChannels() = runTest {
        val rig = loaded()
        assertEquals("2", rig.store.channelBeside("1", 1)?.id)

        rig.api.channelItems = listOf(tvChannel("1"), tvChannel("3"))
        rig.api.revision = "hidden"
        rig.store.setCollectionHidden("col", hidden = true)
        runCurrent()
        assertEquals("3", rig.store.channelBeside("1", 1)?.id)
    }
}

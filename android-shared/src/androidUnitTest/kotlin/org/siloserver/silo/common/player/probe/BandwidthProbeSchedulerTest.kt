package org.siloserver.silo.common.player.probe

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.common.player.PlaybackNetworkEvidenceProvider
import org.siloserver.silo.common.player.PlaybackNetworkSnapshot
import org.siloserver.silo.domain.player.SpeedTestMode
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.HttpOrigin
import org.siloserver.silo.network.localroute.LocalRoute
import org.siloserver.silo.network.apiv2.BandwidthProbeResponseV2
import org.siloserver.silo.network.apiv2.PlaybackBandwidthProbeResultV2
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a start on server-1 sends when its media may take the local route. */
private fun BandwidthProbeScheduler.freshEstimateKbps(): Int? = freshEstimateKbps("server-1", allowsLocalRoute = true)

class BandwidthProbeSchedulerTest {
    private class Network(initial: PlaybackNetworkSnapshot) : PlaybackNetworkEvidenceProvider {
        val state = MutableStateFlow(initial)
        override fun snapshot(): PlaybackNetworkSnapshot = state.value
        override val updates: Flow<PlaybackNetworkSnapshot> get() = state
    }

    private class Server(
        private val nowMs: () -> Long,
    ) : BandwidthProbeServer {
        var lookup: BandwidthProbeTargetLookup = BandwidthProbeTargetLookup.Found(probeTarget())
        var lookups = 0
        val modes = mutableListOf<SpeedTestMode>()
        val downloads get() = modes.size
        var storedChecks = 0
        val reports = mutableListOf<PlaybackBandwidthProbeResultV2>()

        /** What `GET /api/v2/playback/connection` holds for this device; none by default. */
        var stored: StoredReadingLookup = StoredReadingLookup.Found(null, null)

        /** How that read answers; [stored] at once by default. */
        var readStored: suspend () -> StoredReadingLookup = { stored }

        /** What a download answers; by default 1 MB every 100 ms, which times at 80 Mbps. */
        var answer: suspend (suspend (BandwidthProbeResponseV2) -> BandwidthProbeResult) -> BandwidthProbeResult = { read ->
            read(BandwidthProbeResponseV2.Body { delay(100); 1_000_000 })
        }

        /** How the capability read answers; [lookup] at once by default. */
        var readTarget: suspend () -> BandwidthProbeTargetLookup = { lookup }

        override suspend fun target(): BandwidthProbeTargetLookup = readTarget().also { lookups += 1 }

        override suspend fun download(
            target: BandwidthProbeTarget,
            mode: SpeedTestMode,
            read: suspend (BandwidthProbeResponseV2) -> BandwidthProbeResult,
        ): BandwidthProbeResult {
            modes += mode
            return answer(read)
        }

        /** Serves [target] from now on. */
        fun serve(target: BandwidthProbeTarget) {
            lookup = BandwidthProbeTargetLookup.Found(target)
        }

        /** What a report answers; the server stores it by default. */
        var report: suspend () -> ProbeReport = {
            val latest = reports.last()
            val previous = stored as? StoredReadingLookup.Found
            stored = StoredReadingLookup.Found(
                probe = BandwidthEstimate(
                    kbps = latest.kbps,
                    transport = latest.transport,
                    measuredAtEpochMs = nowMs(),
                    lowerBound = latest.lowerBound == true,
                ),
                sample = previous?.sample?.takeIf { latest.manual != true },
            )
            ProbeReport.STORED
        }

        override suspend fun report(target: BandwidthProbeTarget, result: PlaybackBandwidthProbeResultV2): ProbeReport {
            reports += result
            return report()
        }

        override suspend fun storedReading(target: BandwidthProbeTarget): StoredReadingLookup =
            readStored().also { storedChecks += 1 }
    }

    private class Harness(
        val test: TestScope,
        snapshot: PlaybackNetworkSnapshot = WIFI,
        phoneOrTablet: Boolean = false,
    ) {
        val network = Network(snapshot)
        val server = Server(nowMs = { 1_760_000_000_000 + test.currentTime })
        val media = MutableStateFlow(false)
        val activeServer = MutableStateFlow<String?>("server-1")
        val profileSwitches = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val route = MutableStateFlow<LocalRoute?>(null)
        val scheduler = BandwidthProbeScheduler(
            server = server,
            network = network,
            mediaActive = media,
            activeServer = activeServer,
            scope = test.backgroundScope,
            profileSwitches = profileSwitches,
            localRoute = route,
            probe = BandwidthProbe(clock = { test.currentTime }),
            elapsedClock = { test.currentTime },
            wallClock = { 1_760_000_000_000 + test.currentTime },
        ).also { it.observe(phoneOrTablet) }

        fun foreground() {
            scheduler.onForeground()
            test.runCurrent()
        }

        private fun measuredAt(ageMs: Long) = 1_760_000_000_000 + test.currentTime - ageMs

        /** A probe the server holds, measured [ageMs] before now on the harness's wall clock. */
        fun storedReading(kbps: Int, ageMs: Long, lowerBound: Boolean = false) = StoredReadingLookup.Found(
            probe = BandwidthEstimate(kbps, "wifi", measuredAt(ageMs), lowerBound),
            sample = null,
        )

        /** A playback sample the server holds, taken [ageMs] before now. */
        fun storedSample(kbps: Int, ageMs: Long) =
            StoredReadingLookup.Found(probe = null, sample = PlaybackSample(kbps, measuredAt(ageMs)))
    }

    /** Advances [ms] and runs what is due at the end, which [advanceTimeBy] leaves. */
    private fun TestScope.advanceThrough(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun aBackgroundProbeRunsAfterTheStartDelayAndIsReported() = runTest {
        val harness = Harness(this)
        harness.foreground()
        assertEquals(1, harness.server.storedChecks, "the check reads the server at once")
        advanceTimeBy(PROBE_START_DELAY_MS - 1)
        assertEquals(0, harness.server.downloads)

        advanceThrough(1 + QUICK_TEST_MS)
        assertEquals(listOf(SpeedTestMode.QUICK), harness.server.modes)
        assertEquals(80_000, harness.scheduler.freshEstimateKbps())
        assertEquals(listOf(PlaybackBandwidthProbeResultV2(80_000, 10_000_000, 1_000, "wifi")), harness.server.reports)
        assertEquals(80_000, harness.scheduler.lastMeasurement.value?.kbps)
        assertEquals(1, harness.server.storedChecks)
    }

    @Test
    fun aReadingLastsItsLifetime() = runTest {
        val harness = Harness(this)
        val measured = assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertEquals(80_000, measured.estimate.kbps)

        advanceTimeBy(BANDWIDTH_READING_LIFETIME_MS - 1)
        runCurrent()
        assertEquals(80_000, harness.scheduler.freshEstimateKbps())
        advanceTimeBy(1)
        runCurrent()
        assertNull(harness.scheduler.freshEstimateKbps())
        // Not in the foreground, so nothing measures again.
        assertEquals(1, harness.server.downloads)
    }

    @Test
    fun aReadingInHandIsNotMeasuredAgainUntilItsLifetimeEnds() = runTest {
        val harness = Harness(this)
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(1, harness.server.downloads)

        // Coming back to the foreground reads the server again, and the
        // reading in hand still proves the link. Nothing checks on a timer
        // while Silo stays in the foreground.
        harness.scheduler.onBackground()
        harness.foreground()
        advanceTimeBy(BANDWIDTH_READING_LIFETIME_MS + PROBE_START_DELAY_MS)
        assertEquals(1, harness.server.downloads)
        assertEquals(2, harness.server.storedChecks)

        // The next check after it expires finds the server's copy just as old, and measures.
        harness.server.stored = harness.storedReading(80_000, BANDWIDTH_READING_LIFETIME_MS + 1)
        harness.scheduler.onBackground()
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(3, harness.server.storedChecks)
        assertEquals(2, harness.server.downloads)
    }

    @Test
    fun aYoungReadingOnTheServerStandsInForAMeasurement() = runTest {
        val harness = Harness(this)
        harness.server.stored = harness.storedReading(48_000, ageMs = 2 * 24 * 60 * 60 * 1000L)
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(1, harness.server.storedChecks)
        assertEquals(0, harness.server.downloads)
        assertTrue(harness.server.reports.isEmpty())
        assertEquals(48_000, harness.scheduler.freshEstimateKbps())
        assertEquals(48_000, harness.scheduler.lastMeasurement.value?.kbps)
    }

    @Test
    fun aStartInTheFirstSecondsSendsTheServersReading() = runTest {
        val harness = Harness(this)
        harness.server.stored = harness.storedReading(48_000, ageMs = 60_000)
        harness.foreground()
        assertEquals(0L, currentTime)
        assertEquals(48_000, harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun anExpiredReadingOnTheServerIsMeasuredAgain() = runTest {
        val harness = Harness(this)
        harness.server.stored = harness.storedReading(48_000, ageMs = BANDWIDTH_READING_LIFETIME_MS + 1)
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(1, harness.server.downloads)
        assertEquals(80_000, harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun aFailedServerCheckMeasuresNothingAndWaitsForTheNextCheck() = runTest {
        val harness = Harness(this)
        harness.server.stored = StoredReadingLookup.Failed(null)
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(0, harness.server.downloads)

        harness.server.stored = StoredReadingLookup.Found(null, null)
        advanceTimeBy(IDLE_MS)
        assertEquals(1, harness.server.storedChecks, "no retry on a timer")
        harness.network.state.value = WIFI.copy(networkId = 2)
        runCurrent()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(1, harness.server.downloads)
    }

    @Test
    fun noCheckMeasuresBeforeARateLimitsRetryAfter() = runTest {
        val harness = Harness(this)
        harness.server.answer = { read -> read(BandwidthProbeResponseV2.RateLimited(600)) }
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(1, harness.server.downloads)

        harness.server.answer = { read -> read(BandwidthProbeResponseV2.Body { delay(100); 1_000_000 }) }
        harness.scheduler.onBackground()
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(1, harness.server.downloads, "inside the Retry-After")

        advanceTimeBy(600_000)
        harness.scheduler.onBackground()
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(2, harness.server.downloads)
    }

    @Test
    fun aNetworkChangeTakesTheServersReadingForTheNewNetwork() = runTest {
        val harness = Harness(this)
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertNotNull(harness.scheduler.freshEstimateKbps())

        harness.server.stored = harness.storedReading(30_000, ageMs = 60_000)
        harness.network.state.value = WIFI.copy(networkId = 2)
        runCurrent()
        assertEquals(30_000, harness.scheduler.freshEstimateKbps(), "the new network's reading, at once")
        assertEquals(30_000, harness.scheduler.lastMeasurement.value?.kbps)

        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(1, harness.server.downloads, "the change alone measures nothing")
        assertEquals(30_000, harness.scheduler.freshEstimateKbps())

        // A network the server has no reading for is measured.
        harness.server.stored = StoredReadingLookup.Found(null, null)
        harness.network.state.value = WIFI.copy(networkId = 3)
        runCurrent()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(2, harness.server.downloads)
        assertEquals(80_000, harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun aLostNetworkDiscardsTheCacheEvenWhenTheSameOneReturns() = runTest {
        val harness = Harness(this)
        harness.scheduler.runNow()
        harness.network.state.value = PlaybackNetworkSnapshot()
        runCurrent()
        harness.network.state.value = WIFI
        runCurrent()
        assertNull(harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun snapshotUpdatesOnTheSameNetworkKeepTheCache() = runTest {
        val harness = Harness(this)
        harness.scheduler.runNow()
        harness.network.state.value = WIFI.copy(bandwidthEstimateKbps = 12_000, linkDownstreamKbps = 400_000, validated = false)
        runCurrent()
        assertEquals(80_000, harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun aReadingTakenOverTheLocalRouteGoesOnlyWithStartsThatTakeIt() = runTest {
        val harness = Harness(this)
        harness.route.value = ROUTE
        runCurrent()
        assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertEquals(80_000, harness.scheduler.freshEstimateKbps("server-1", allowsLocalRoute = true))
        // A Watch Party start keeps its media on the saved address.
        assertNull(harness.scheduler.freshEstimateKbps("server-1", allowsLocalRoute = false))
    }

    @Test
    fun theLocalRouteComingOrGoingIsANetworkChange() = runTest {
        val harness = Harness(this)
        harness.server.stored = harness.storedReading(30_000, ageMs = 60_000)
        harness.foreground()
        assertEquals(30_000, harness.scheduler.freshEstimateKbps())

        // The route comes back shortly after the network does: read again over it.
        harness.server.stored = harness.storedReading(400_000, ageMs = 60_000)
        harness.route.value = ROUTE
        runCurrent()
        assertEquals(2, harness.server.storedChecks)
        assertEquals(400_000, harness.scheduler.freshEstimateKbps())

        harness.route.value = null
        runCurrent()
        assertEquals(3, harness.server.storedChecks)
    }

    @Test
    fun aNetworkValidatedAgainIsCheckedAgain() = runTest {
        val harness = Harness(this, WIFI.copy(validated = false))
        harness.server.stored = StoredReadingLookup.Failed(null)
        harness.foreground()
        assertEquals(1, harness.server.storedChecks)

        harness.server.stored = harness.storedReading(30_000, ageMs = 60_000)
        harness.network.state.value = WIFI
        runCurrent()
        assertEquals(2, harness.server.storedChecks)
        assertEquals(30_000, harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun aNetworkValidatedAgainReadsAgainRatherThanJoinTheReadFromBefore() = runTest {
        val harness = Harness(this, WIFI.copy(validated = false))
        var reads = 0
        harness.server.readStored = {
            reads += 1
            // The read sent before the network reached the server never answers.
            if (reads == 1) awaitCancellation()
            harness.storedReading(30_000, ageMs = 60_000)
        }
        harness.foreground()
        assertEquals(1, reads)

        harness.network.state.value = WIFI
        runCurrent()
        assertEquals(2, reads)
        assertEquals(30_000, harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun aStartOnAnotherServerSendsNoReading() = runTest {
        val harness = Harness(this)
        assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        // A Cast hand-off from a phone signed in to another server.
        assertNull(harness.scheduler.freshEstimateKbps("server-2", allowsLocalRoute = true))
    }

    @Test
    fun noConnectionReadingOrTestUnderABorrowedIdentity() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget().let {
            BandwidthProbeTarget(it.url, it.scope.copy(credentialGenerationId = "hand-off"))
        })
        harness.server.stored = harness.storedReading(30_000, ageMs = 60_000)
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(0, harness.server.storedChecks)
        assertEquals(0, harness.server.downloads)
        assertNull(harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun aMeasurementForAnotherServerIsNotUsed() = runTest {
        val harness = Harness(this)
        harness.scheduler.runNow()
        harness.activeServer.value = "server-2"
        runCurrent()
        assertNull(harness.scheduler.freshEstimateKbps())
        assertNull(harness.scheduler.lastMeasurement.value)
    }

    @Test
    fun meteredAndCellularNetworksAreNeverProbed() = runTest {
        for (snapshot in listOf(WIFI.copy(metered = true), CELLULAR, CELLULAR.copy(vpn = true, metered = true))) {
            val harness = Harness(this, snapshot)
            harness.foreground()
            advanceTimeBy(IDLE_MS)
            assertEquals(ProbeOutcome.Metered, harness.scheduler.runNow())
            assertEquals(0, harness.server.downloads, "$snapshot")
            assertEquals(0, harness.server.lookups, "$snapshot")
        }
    }

    @Test
    fun aVpnsOwnMeteredFlagIsIgnoredAsForTheCellularQuality() = runTest {
        // Android marks most VPNs metered; the phone plays its main quality here.
        val harness = Harness(this, WIFI.copy(vpn = true, metered = true))
        assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertEquals(80_000, harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun aPhoneRunsNoAutomaticTestOnALinkOfUnknownType() = runTest {
        val phone = Harness(this, VPN_ONLY, phoneOrTablet = true)
        phone.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(1, phone.server.storedChecks, "it still reads the server")
        assertEquals(0, phone.server.downloads)
        // Unmetered for Test speed and for starts.
        assertIs<ProbeOutcome.Measured>(phone.scheduler.runNow())
        assertEquals(80_000, phone.scheduler.freshEstimateKbps())

        val tv = Harness(this, VPN_ONLY)
        tv.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(listOf(SpeedTestMode.QUICK), tv.server.modes, "a TV tests as usual")
    }

    @Test
    fun aCachedResultIsNotSentOnceTheNetworkIsMetered() = runTest {
        val harness = Harness(this)
        harness.scheduler.runNow()
        // The same network, marked metered by the user: another network key.
        harness.network.state.value = WIFI.copy(metered = true)
        runCurrent()
        assertNull(harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun aServerWithoutTheFeatureIsNeverProbed() = runTest {
        val harness = Harness(this)
        harness.server.lookup = BandwidthProbeTargetLookup.NotSupported
        harness.foreground()
        advanceTimeBy(PROBE_START_DELAY_MS + IDLE_MS)
        assertEquals(1, harness.server.lookups, "no retries until the next foreground or sign-in")
        assertEquals(ProbeOutcome.NotSupported, harness.scheduler.runNow())
        assertEquals(0, harness.server.downloads)
        assertNull(harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun signedOutIsNotSupported() = runTest {
        val harness = Harness(this)
        harness.activeServer.value = null
        assertEquals(ProbeOutcome.NotSupported, harness.scheduler.runNow())
        assertEquals(0, harness.server.lookups)
    }

    @Test
    fun aRateLimitedTestReportsItsRetryAfter() = runTest {
        val harness = Harness(this)
        harness.server.answer = { read -> read(BandwidthProbeResponseV2.RateLimited(42)) }
        assertEquals(ProbeOutcome.RateLimited(42), harness.scheduler.runNow())
        assertNull(harness.scheduler.freshEstimateKbps())
        assertTrue(harness.server.reports.isEmpty())
    }

    @Test
    fun mediaStartingCancelsARunningProbe() = runTest {
        val harness = Harness(this)
        val outcome = async { harness.scheduler.runNow() }
        advanceTimeBy(500)
        assertEquals(1, harness.server.downloads)
        harness.media.value = true
        runCurrent()
        assertEquals(ProbeOutcome.PlaybackActive, outcome.await())
        assertNull(harness.scheduler.freshEstimateKbps())
        assertTrue(harness.server.reports.isEmpty())
    }

    @Test
    fun aPlaybackStartHoldsChecksOffForTheQuietPeriod() = runTest {
        val harness = Harness(this)
        harness.scheduler.playbackStarting()
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(1, harness.server.storedChecks)
        assertEquals(0, harness.server.downloads)

        advanceTimeBy(PLAYBACK_START_QUIET_MS)
        harness.scheduler.onBackground()
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(1, harness.server.downloads)
    }

    @Test
    fun testSpeedRunsAsSoonAsPlaybackEnds() = runTest {
        val harness = Harness(this)
        harness.scheduler.playbackStarting()
        harness.media.value = true
        runCurrent()
        assertEquals(ProbeOutcome.PlaybackActive, harness.scheduler.runNow())
        assertEquals(0, harness.server.downloads)
        harness.media.value = false
        runCurrent()
        assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
    }

    @Test
    fun aCheckDuringPlaybackStillTakesTheServersReading() = runTest {
        val harness = Harness(this)
        harness.server.stored = harness.storedReading(48_000, ageMs = 60_000)
        harness.media.value = true
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(1, harness.server.storedChecks)
        assertEquals(0, harness.server.downloads)
        assertEquals(48_000, harness.scheduler.freshEstimateKbps(), "the next start sends it")
    }

    @Test
    fun aStartDuringTheCheckLetsItFinishReadingButNotTest() = runTest {
        val harness = Harness(this)
        val reading = CompletableDeferred<StoredReadingLookup>()
        harness.server.readStored = { reading.await() }
        harness.server.serve(probeTarget(targetKbps = 50_000))
        harness.foreground()
        harness.scheduler.playbackStarting()
        runCurrent()
        reading.complete(harness.storedReading(30_000, ageMs = 60_000, lowerBound = true))
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(0, harness.server.downloads)
        assertEquals(30_000, harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun aNetworkChangeDuringTheServerReadStartsItsOwnCheck() = runTest {
        val harness = Harness(this)
        var reads = 0
        harness.server.readStored = {
            reads += 1
            // The first network's read never answers.
            if (reads == 1) awaitCancellation()
            harness.storedReading(30_000, ageMs = 60_000)
        }
        harness.foreground()
        assertEquals(1, reads)

        harness.network.state.value = WIFI.copy(networkId = 2)
        runCurrent()
        assertEquals(2, reads)
        assertEquals(30_000, harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun eachServerKeepsItsOwnRateLimit() = runTest {
        val harness = Harness(this)
        harness.server.answer = { read -> read(BandwidthProbeResponseV2.RateLimited(600)) }
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(1, harness.server.downloads)

        harness.server.serve(probeTarget().let {
            BandwidthProbeTarget(it.url, AuthScopeSnapshot("server-2", "profile-1", "https://two.example", null))
        })
        harness.activeServer.value = "server-2"
        runCurrent()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(2, harness.server.downloads, "server-2 answers with its own 429")

        harness.server.serve(probeTarget())
        harness.activeServer.value = "server-1"
        runCurrent()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(2, harness.server.downloads, "server-1 is still inside its Retry-After")
    }

    @Test
    fun aPlaybackStartCancelsARunningProbe() = runTest {
        val harness = Harness(this)
        val started = CompletableDeferred<Unit>()
        harness.server.answer = { read ->
            started.complete(Unit)
            read(BandwidthProbeResponseV2.Body { delay(100); 1_000_000 })
        }
        val outcome = async { harness.scheduler.runNow() }
        started.await()
        harness.scheduler.playbackStarting()
        runCurrent()
        assertEquals(ProbeOutcome.PlaybackActive, outcome.await())
    }

    @Test
    fun aStartBeforeTestSpeedDownloadsStopsIt() = runTest {
        val harness = Harness(this)
        val answered = CompletableDeferred<Unit>()
        harness.server.readTarget = { answered.await(); harness.server.lookup }
        val outcome = async { harness.scheduler.runNow() }
        runCurrent()
        // The start goes out before the player begins loading.
        harness.scheduler.playbackStarting()
        runCurrent()
        answered.complete(Unit)
        assertEquals(ProbeOutcome.PlaybackActive, outcome.await())
        assertEquals(0, harness.server.downloads)
    }

    @Test
    fun aResultTheServerRefusedIsNeverKept() = runTest {
        val harness = Harness(this)
        harness.server.report = { ProbeReport.REFUSED }
        val measured = assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertEquals(false, measured.saved)
        assertNull(harness.scheduler.freshEstimateKbps())
        assertNull(harness.scheduler.lastMeasurement.value)
    }

    @Test
    fun aResultWhoseReportGotNoAnswerGoesWithStartsButNotToSettings() = runTest {
        val harness = Harness(this)
        harness.server.report = { ProbeReport.UNSENT }
        val measured = assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertEquals(false, measured.saved)
        assertEquals(80_000, harness.scheduler.freshEstimateKbps())
        assertNull(harness.scheduler.lastMeasurement.value, "Settings keeps the server's reading")
    }

    @Test
    fun aStartOrLeavingTheForegroundLetsTheReportFinish() = runTest {
        val harness = Harness(this)
        val reporting = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<ProbeReport>()
        harness.server.report = {
            reporting.complete(Unit)
            answer.await()
        }
        val outcome = async { harness.scheduler.runNow() }
        reporting.await()
        harness.scheduler.playbackStarting()
        harness.scheduler.onBackground()
        runCurrent()
        answer.complete(ProbeReport.STORED)
        assertEquals(true, assertIs<ProbeOutcome.Measured>(outcome.await()).saved)
        assertEquals(80_000, harness.scheduler.lastMeasurement.value?.kbps)
    }

    @Test
    fun leavingTheForegroundStopsTheSchedule() = runTest {
        val harness = Harness(this)
        harness.foreground()
        harness.scheduler.onBackground()
        advanceTimeBy(PROBE_START_DELAY_MS + IDLE_MS)
        assertEquals(0, harness.server.downloads)
    }

    @Test
    fun testSpeedReplacesARunningAutomaticCheck() = runTest {
        val harness = Harness(this)
        harness.foreground()
        advanceTimeBy(PROBE_START_DELAY_MS + 500)
        assertEquals(1, harness.server.downloads)
        assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertEquals(2, harness.server.downloads)
        assertEquals(1, harness.server.reports.size)
    }

    @Test
    fun testSpeedJoinsTestSpeed() = runTest {
        val harness = Harness(this)
        val first = async { harness.scheduler.runNow() }
        advanceTimeBy(500)
        assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertIs<ProbeOutcome.Measured>(first.await())
        assertEquals(1, harness.server.downloads)
    }

    @Test
    fun testSpeedRunsTheAccurateTest() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(targetKbps = 50_000))
        val measured = assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertEquals(10_100L, currentTime, "the target does not stop it")
        assertEquals(listOf(SpeedTestMode.ACCURATE), harness.server.modes)
        assertEquals(80_000, measured.estimate.kbps)
        assertEquals(
            listOf(PlaybackBandwidthProbeResultV2(80_000, 30_000_000, 3_000, "wifi", manual = true)),
            harness.server.reports,
        )
    }

    @Test
    fun testSpeedMeasuresEvenWithAYoungReadingOnTheServer() = runTest {
        val harness = Harness(this)
        harness.server.stored = harness.storedReading(48_000, ageMs = 60_000)
        assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertEquals(0, harness.server.storedChecks)
        assertEquals(1, harness.server.downloads)
    }

    @Test
    fun aQuickTestThatReachesTheTargetReportsALowerBound() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(targetKbps = 50_000))
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + 1_100)
        assertEquals(
            listOf(PlaybackBandwidthProbeResultV2(50_000, 5_000_000, 500, "wifi", lowerBound = true)),
            harness.server.reports,
        )
        assertEquals(50_000, harness.scheduler.freshEstimateKbps())
        assertEquals(true, harness.scheduler.lastMeasurement.value?.lowerBound)
    }

    @Test
    fun aTargetUnderTheEstimatesFloorMeasuresNothing() = runTest {
        val harness = Harness(this)
        // An admin cap of 50 kbps; a start would be refused for a 63 kbps reading.
        harness.server.serve(probeTarget(targetKbps = 63))
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(1, harness.server.downloads)
        assertTrue(harness.server.reports.isEmpty())
        assertNull(harness.scheduler.freshEstimateKbps())
        assertNull(harness.scheduler.lastMeasurement.value)
    }

    @Test
    fun aLowerBoundProvesTheLinkOnlyWhileItReachesTheTarget() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(targetKbps = 50_000))
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + 1_100)
        assertEquals(1, harness.server.downloads)

        // A lower bound in hand is not enough to skip the check: the target may have moved.
        harness.scheduler.onBackground()
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + 1_100)
        assertEquals(2, harness.server.storedChecks)
        assertEquals(1, harness.server.downloads, "50 Mbps still proves a 50 Mbps target")

        harness.server.serve(probeTarget(targetKbps = 60_000))
        harness.scheduler.onBackground()
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + 1_100)
        assertEquals(2, harness.server.downloads)
        assertEquals(60_000, harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun aLowerBoundOnTheServerBelowTheTargetIsTestedAgain() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(targetKbps = 50_000))
        harness.server.stored = harness.storedReading(30_000, ageMs = 60_000, lowerBound = true)
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + 1_100)
        assertEquals(1, harness.server.downloads)
        assertEquals(50_000, harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun aPlaybackSampleAtTheTargetProvesTheLink() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(targetKbps = 50_000))
        harness.server.stored = harness.storedSample(60_000, ageMs = 60_000)
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(0, harness.server.downloads)
        assertEquals(60_000, harness.scheduler.freshEstimateKbps())
        assertNull(harness.scheduler.lastMeasurement.value, "a sample is not a probe reading")
    }

    @Test
    fun withoutATargetAnyCurrentReadingProvesTheLink() = runTest {
        for (stored in listOf(
            { harness: Harness -> harness.storedSample(90_000, ageMs = 60_000) },
            { harness: Harness -> harness.storedReading(30_000, ageMs = 60_000, lowerBound = true) },
        )) {
            val harness = Harness(this)
            harness.server.stored = stored(harness)
            harness.foreground()
            advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
            assertEquals(1, harness.server.storedChecks)
            assertEquals(0, harness.server.downloads)
            assertNotNull(harness.scheduler.freshEstimateKbps())
        }
    }

    @Test
    fun aSampleAndAProbeSendTheHigher() = runTest {
        val harness = Harness(this)
        harness.server.stored = StoredReadingLookup.Found(
            probe = BandwidthEstimate(40_000, "wifi", 1_760_000_000_000 - 60_000),
            sample = PlaybackSample(90_000, 1_760_000_000_000 - 60_000),
        )
        harness.foreground()
        assertEquals(90_000, harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun aTestSpeedResultReplacesAHigherPlaybackSample() = runTest {
        data class Case(val name: String, val manual: Boolean, val report: ProbeReport, val sends: Int)
        for (case in listOf(
            Case("Test speed", manual = true, ProbeReport.STORED, sends = 80_000),
            Case("Test speed whose report got no answer", manual = true, ProbeReport.UNSENT, sends = 80_000),
            Case("automatic test", manual = false, ProbeReport.STORED, sends = 90_000),
        )) {
            val harness = Harness(this)
            // Below the target, the sample does not prove the link, so the check tests too.
            harness.server.serve(probeTarget(targetKbps = 100_000))
            harness.server.stored = harness.storedSample(90_000, ageMs = 60_000)
            harness.server.report = { case.report }
            harness.foreground()
            if (case.manual) {
                assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
            } else {
                advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
            }
            assertEquals(1, harness.server.reports.size, case.name)
            assertEquals(case.sends, harness.scheduler.freshEstimateKbps(), case.name)
        }
    }

    @Test
    fun anExpiredSampleIsNotSent() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(targetKbps = 50_000, automatic = false))
        harness.server.stored = harness.storedSample(60_000, ageMs = BANDWIDTH_READING_LIFETIME_MS)
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertNull(harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun theServersLifetimeJudgesTheReadings() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(lifetimeMs = 60_000))
        harness.server.stored = harness.storedReading(48_000, ageMs = 60_000)
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(1, harness.server.downloads)
        assertEquals(80_000, harness.scheduler.freshEstimateKbps())
        advanceTimeBy(60_000)
        assertNull(harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun automaticTestsOffLeaveTestSpeed() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(automatic = false))
        harness.foreground()
        advanceTimeBy(PROBE_START_DELAY_MS + IDLE_MS)
        assertEquals(1, harness.server.storedChecks)
        assertEquals(0, harness.server.downloads)

        assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertEquals(listOf(SpeedTestMode.ACCURATE), harness.server.modes)
    }

    @Test
    fun anotherProfileOnTheSameServerChecksAgainUnderItsTarget() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(targetKbps = 50_000))
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + 1_100)
        assertEquals(1, harness.server.downloads)

        // The new profile can play more, so its target is higher than the lower bound in hand.
        harness.server.serve(probeTarget(targetKbps = 60_000))
        harness.profileSwitches.tryEmit(Unit)
        runCurrent()
        assertEquals(2, harness.server.storedChecks, "the switch reads the server at once")
        advanceThrough(PROBE_START_DELAY_MS + 1_100)
        assertEquals(2, harness.server.downloads)
        assertEquals(60_000, harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun profileSwitchesAreProfileChangesOnTheSameServer() = runTest {
        val switches = flowOf(
            "server-1" to null,
            "server-1" to "profile-1",
            "server-1" to "profile-2",
            "server-2" to "profile-3",
            "server-2" to null,
            "server-2" to "profile-4",
            null to null,
        ).profileSwitches().toList()
        assertEquals(1, switches.size, "only profile-1 to profile-2")
    }

    @Test
    fun aServerTimeAheadOfThisClockCountsAsNow() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(targetKbps = 50_000))
        // The server's clock runs ten minutes ahead.
        harness.server.stored = harness.storedReading(30_000, ageMs = -10 * 60_000L, lowerBound = true)
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + 1_100)
        assertEquals(1, harness.server.downloads)
        // The new test is newer, though the server dated the old reading later.
        assertEquals(50_000, harness.scheduler.lastMeasurement.value?.kbps)
        assertEquals(50_000, harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun aStoredReadingOutsideTheEstimatesBoundsIsIgnored() = runTest {
        val harness = Harness(this)
        harness.server.stored = harness.storedReading(50, ageMs = 60_000)
        harness.foreground()
        assertNull(harness.scheduler.freshEstimateKbps(), "a start would be refused for it")
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(1, harness.server.downloads, "it proves nothing")
    }

    @Test
    fun retestAfterDefersEarlyProbingAndWakesUpWhenDue() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(targetKbps = 50_000))
        val deadlineMs = 1_760_000_000_000L + 15 * 60_000L
        harness.server.stored = StoredReadingLookup.Found(
            probe = BandwidthEstimate(10_000, "wifi", 1_760_000_000_000L - 15 * 60_000L, lowerBound = false),
            sample = null,
            learnedLimitPresent = false,
            retestAfterEpochMs = deadlineMs,
        )
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(0, harness.server.downloads, "must not probe before retest_after")

        // Advance to deadline: wakeup fires, sees retest_after <= now, and probes.
        advanceThrough(15 * 60_000L + PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(1, harness.server.downloads, "wakes up and probes once retest_after arrives")
    }

    @Test
    fun playbackExitRechecksWhenConstrainedAndRecoveryDropsStaleLocalProbe() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(targetKbps = 50_000))
        harness.server.stored = StoredReadingLookup.Found(
            probe = BandwidthEstimate(10_000, "wifi", 1_760_000_000_000L - 10 * 60_000L, lowerBound = false),
            sample = null,
            learnedLimitPresent = true,
            retestAfterEpochMs = 1_760_000_000_000L + 20 * 60_000L,
        )
        harness.foreground()
        assertEquals(10_000, harness.scheduler.freshEstimateKbps())

        // Clean post-stall recovery drops the stale 10 Mbps settled probe locally so next start isn't capped.
        harness.scheduler.notePlaybackRecovery(headroomKbps = 40_000, cleanPlayedMs = 180_000L)
        runCurrent()
        assertNull(harness.scheduler.freshEstimateKbps())

        // Playback runs past quiet window, then exits: triggers a background check because constrained.
        harness.media.value = true
        runCurrent()
        advanceThrough(PLAYBACK_START_QUIET_MS + 1_000L)
        val checksBeforeExit = harness.server.storedChecks
        harness.media.value = false
        runCurrent()
        assertEquals(checksBeforeExit + 1, harness.server.storedChecks)
        assertNull(harness.scheduler.freshEstimateKbps(), "racing connection check must not restore the stale recovered probe")
    }

    @Test
    fun recoveryCutoffBlocksStaleStoredProbeUntilNewerProbeOrNetworkChange() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(targetKbps = 50_000))
        val staleMeasuredAt = 1_760_000_000_000L - 10 * 60_000L
        harness.server.stored = StoredReadingLookup.Found(
            probe = BandwidthEstimate(10_000, "wifi", staleMeasuredAt, lowerBound = false),
            sample = null,
            learnedLimitPresent = true,
            retestAfterEpochMs = 1_760_000_000_000L + 20 * 60_000L,
        )
        harness.foreground()
        assertEquals(10_000, harness.scheduler.freshEstimateKbps())
        assertEquals(10_000, harness.scheduler.lastMeasurement.value?.kbps)

        // Clean recovery invalidates the stale settled probe locally while plan_summary is still queued.
        harness.scheduler.notePlaybackRecovery(headroomKbps = 40_000, cleanPlayedMs = 180_000L)
        runCurrent()
        assertNull(harness.scheduler.freshEstimateKbps())
        assertNull(harness.scheduler.lastMeasurement.value)

        // A playback-exit check racing ahead of plan_summary reads the old settled probe: must stay stripped.
        harness.media.value = true
        runCurrent()
        harness.media.value = false
        runCurrent()
        assertNull(harness.scheduler.freshEstimateKbps())
        assertNull(harness.scheduler.lastMeasurement.value)

        // A strictly newer probe from the server clears the cutoff and is accepted.
        val newerMeasuredAt = 1_760_000_000_000L + currentTime
        harness.server.stored = StoredReadingLookup.Found(
            probe = BandwidthEstimate(35_000, "wifi", newerMeasuredAt, lowerBound = false),
            sample = null,
            learnedLimitPresent = false,
            retestAfterEpochMs = newerMeasuredAt + 30 * 60_000L,
        )
        harness.scheduler.onBackground()
        harness.foreground()
        assertEquals(35_000, harness.scheduler.freshEstimateKbps())
        assertEquals(35_000, harness.scheduler.lastMeasurement.value?.kbps)

        // Recovery cutoff is connection-scoped: switching networks clears it.
        advanceThrough(180_000L)
        harness.scheduler.notePlaybackRecovery(headroomKbps = 60_000, cleanPlayedMs = 180_000L)
        runCurrent()
        assertNull(harness.scheduler.freshEstimateKbps())

        harness.server.stored = StoredReadingLookup.Found(
            probe = BandwidthEstimate(15_000, "wifi", staleMeasuredAt, lowerBound = false),
            sample = null,
            learnedLimitPresent = false,
            retestAfterEpochMs = 1_760_000_000_000L + currentTime + 30 * 60_000L,
        )
        harness.network.state.value = WIFI.copy(networkId = 2)
        runCurrent()
        assertEquals(15_000, harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun playbackExitDuringQuietPeriodRearmsDueRecoveryProbe() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(targetKbps = 50_000))
        val pastDeadline = 1_760_000_000_000L - 1_000L
        harness.server.stored = StoredReadingLookup.Found(
            probe = BandwidthEstimate(10_000, "wifi", 1_760_000_000_000L - 31 * 60_000L, lowerBound = false),
            sample = null,
            learnedLimitPresent = true,
            retestAfterEpochMs = pastDeadline,
        )
        // Playback starts at t = 0 while a recovery retest is already due.
        harness.media.value = true
        harness.foreground()
        advanceThrough(10_000L)
        assertEquals(0, harness.server.downloads)

        // Playback exits inside the 60 s quiet period: check runs, hits quiet-period gate at t = 15 s,
        // and arms retestWakeupJob for t = 60 s.
        harness.media.value = false
        runCurrent()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(0, harness.server.downloads, "must not probe during playback start quiet period")

        // Still quiet right before the 60 s mark.
        advanceThrough(PLAYBACK_START_QUIET_MS - currentTime - 1L)
        assertEquals(0, harness.server.downloads)

        // Quiet period ends at t = 60 s -> wakeup fires, waits start delay, and probes.
        advanceThrough(1L + PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(1, harness.server.downloads, "due recovery probe must run once the quiet period expires")
    }

    @Test
    fun retestWakeupBlockedByQuietPeriodRearmsForEndOfQuietPeriod() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(targetKbps = 50_000))
        val deadlineMs = 1_760_000_000_000L + 30_000L
        harness.server.stored = StoredReadingLookup.Found(
            probe = BandwidthEstimate(10_000, "wifi", 1_760_000_000_000L - 29 * 60_000L, lowerBound = false),
            sample = null,
            learnedLimitPresent = false,
            retestAfterEpochMs = deadlineMs,
        )
        harness.foreground()
        assertEquals(0, harness.server.downloads)

        // Brief playback from t = 5 s to t = 15 s starts a quiet window until t = 65 s.
        advanceThrough(5_000L)
        harness.media.value = true
        runCurrent()
        advanceThrough(10_000L)
        harness.media.value = false
        runCurrent()
        assertEquals(0, harness.server.downloads)

        // Deadline arrives at t = 30 s inside the quiet window: wakeup checks, hits quiet gate at t = 35 s,
        // and re-arms for t = 65 s.
        advanceThrough(15_000L + PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(0, harness.server.downloads, "must defer probe until quiet period ends")

        advanceThrough(65_000L - currentTime - 1L)
        assertEquals(0, harness.server.downloads)

        // Quiet period expires at t = 65 s -> re-armed wakeup fires and probes.
        advanceThrough(1L + PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(1, harness.server.downloads, "re-armed wakeup must probe after quiet period ends")
    }

    @Test
    fun automaticProbeStayingConstrainedRearmsWakeupForNewRetestAfter() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(targetKbps = 50_000))
        // Slow link: 100 KB every 100 ms = 8,000 kbps (below 50,000 kbps target).
        var bytesPerTick = 100_000
        harness.server.answer = { read ->
            read(BandwidthProbeResponseV2.Body { delay(100); bytesPerTick })
        }
        val firstDeadlineMs = 1_760_000_000_000L + 15 * 60_000L
        harness.server.stored = StoredReadingLookup.Found(
            probe = BandwidthEstimate(8_000, "wifi", 1_760_000_000_000L - 15 * 60_000L, lowerBound = false),
            sample = null,
            learnedLimitPresent = false,
            retestAfterEpochMs = firstDeadlineMs,
        )
        harness.server.report = {
            val latest = harness.server.reports.last()
            val measuredAt = 1_760_000_000_000L + currentTime
            val stillConstrained = latest.lowerBound != true && latest.kbps < 50_000
            harness.server.stored = StoredReadingLookup.Found(
                probe = BandwidthEstimate(latest.kbps, latest.transport, measuredAt, latest.lowerBound == true),
                sample = null,
                learnedLimitPresent = false,
                retestAfterEpochMs = if (stillConstrained) measuredAt + 30 * 60_000L else null,
            )
            ProbeReport.STORED
        }

        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(0, harness.server.downloads, "must wait for initial retest_after")

        // First retest runs at 15 min, stays slow at 8 Mbps, and refreshes connection to arm the 30 min retest_after.
        advanceThrough(15 * 60_000L + PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(1, harness.server.downloads)
        assertEquals(8_000, harness.scheduler.freshEstimateKbps())

        // Must not re-probe before the new 30-minute retest_after.
        advanceThrough(29 * 60_000L)
        assertEquals(1, harness.server.downloads)

        // Link recovers before the next wakeup: re-armed wakeup fires at +30 min and reaches the 50 Mbps target.
        bytesPerTick = 1_000_000
        advanceThrough(1 * 60_000L + PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(2, harness.server.downloads, "re-armed wakeup must probe again at the new retest_after")
        assertEquals(50_000, harness.scheduler.freshEstimateKbps())

        // Once recovered, no further timer probes run.
        advanceThrough(IDLE_MS)
        assertEquals(2, harness.server.downloads)
    }

    @Test
    fun recoveryCutoffRejectsClampedStaleServerProbeWhenClientClockLagsServer() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(targetKbps = 50_000, automatic = false))
        // Client wall clock lags the server by 24 days.
        val serverSkewMs = 24L * 24 * 60 * 60 * 1000L
        val preClearServerMeasuredAt = 1_760_000_000_000L + serverSkewMs
        harness.server.stored = StoredReadingLookup.Found(
            probe = BandwidthEstimate(3_800, "wifi", preClearServerMeasuredAt, lowerBound = false),
            sample = null,
            learnedLimitPresent = true,
            retestAfterEpochMs = preClearServerMeasuredAt + 15 * 60_000L,
        )
        harness.foreground()
        assertEquals(3_800, harness.scheduler.freshEstimateKbps())
        assertEquals(3_800, harness.scheduler.lastMeasurement.value?.kbps)

        // Playback starts at t = 60 s and runs cleanly for 139 s (until t = 199 s).
        advanceThrough(60_000L)
        harness.media.value = true
        runCurrent()
        // A mid-playback connection check returning the same server probe must not rejuvenate its clamped timestamp.
        advanceThrough(30_000L)
        harness.scheduler.onBackground()
        harness.foreground()
        assertEquals(3_800, harness.scheduler.freshEstimateKbps())

        advanceThrough(109_000L)
        harness.scheduler.notePlaybackRecovery(headroomKbps = 25_000, cleanPlayedMs = 139_000L)
        runCurrent()
        assertNull(harness.scheduler.freshEstimateKbps())
        assertNull(harness.scheduler.lastMeasurement.value)

        // Playback exits at t = 200 s; GET /connection races plan_summary and returns the pre-clear probe.
        // fromServer(now) clamps preClearServerMeasuredAt to t = 200 s (> cutoff t = 60 s), yet the
        // unclamped server timestamp matches the invalidated probe and must still be rejected.
        advanceThrough(1_000L)
        val checksBeforeExit = harness.server.storedChecks
        harness.media.value = false
        runCurrent()
        assertEquals(checksBeforeExit + 1, harness.server.storedChecks)
        assertNull(harness.scheduler.freshEstimateKbps(), "clamped stale server probe must not defeat recovery cutoff")
        assertNull(harness.scheduler.lastMeasurement.value)

        // A strictly newer server probe (even while still ahead of the lagging client clock) clears the cutoff.
        val newerServerMeasuredAt = preClearServerMeasuredAt + 10 * 60_000L
        harness.server.stored = StoredReadingLookup.Found(
            probe = BandwidthEstimate(35_000, "wifi", newerServerMeasuredAt, lowerBound = false),
            sample = null,
            learnedLimitPresent = false,
            retestAfterEpochMs = null,
        )
        harness.scheduler.onBackground()
        harness.foreground()
        assertEquals(35_000, harness.scheduler.freshEstimateKbps())
        assertEquals(35_000, harness.scheduler.lastMeasurement.value?.kbps)

        // Invalidate again, then have the server confirm clearance with probe == null: cutoff must clear.
        advanceThrough(180_000L)
        harness.scheduler.notePlaybackRecovery(headroomKbps = 60_000, cleanPlayedMs = 180_000L)
        runCurrent()
        assertNull(harness.scheduler.freshEstimateKbps())

        harness.server.stored = StoredReadingLookup.Found(probe = null, sample = null)
        harness.scheduler.onBackground()
        harness.foreground()
        assertNull(harness.scheduler.freshEstimateKbps())
        assertNull(harness.scheduler.lastMeasurement.value)

        // Once the server confirmed clearance, a subsequent stored probe is no longer blocked by the old cutoff.
        harness.server.stored = StoredReadingLookup.Found(
            probe = BandwidthEstimate(20_000, "wifi", preClearServerMeasuredAt, lowerBound = false),
            sample = null,
        )
        harness.scheduler.onBackground()
        harness.foreground()
        assertEquals(20_000, harness.scheduler.freshEstimateKbps())
        assertEquals(20_000, harness.scheduler.lastMeasurement.value?.kbps)
    }

    @Test
    fun recoveryCutoffDropsStaleRetestAfterWhenRacingProbeStrippedWithoutLearnedLimit() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(targetKbps = 50_000, automatic = true))
        val serverSkewMs = 24L * 24 * 60 * 60 * 1000L
        val preClearServerMeasuredAt = 1_760_000_000_000L + serverSkewMs
        harness.server.stored = StoredReadingLookup.Found(
            probe = BandwidthEstimate(3_800, "wifi", preClearServerMeasuredAt, lowerBound = false),
            sample = null,
            learnedLimitPresent = false,
            retestAfterEpochMs = preClearServerMeasuredAt + 15 * 60_000L,
        )
        harness.foreground()
        assertEquals(3_800, harness.scheduler.freshEstimateKbps())

        advanceThrough(60_000L)
        harness.media.value = true
        runCurrent()
        advanceThrough(139_000L)
        harness.scheduler.notePlaybackRecovery(headroomKbps = 25_000, cleanPlayedMs = 139_000L)
        runCurrent()

        // Playback exits past the quiet period; racing GET /connection returns pre-clear probe + retest_after
        // with no learned limit. Stripping the stale probe also drops the pre-clear retest_after so an
        // automatic probe can run after PROBE_START_DELAY_MS instead of deferring for the skewed deadline.
        advanceThrough(1_000L)
        harness.media.value = false
        runCurrent()
        assertNull(harness.scheduler.freshEstimateKbps())
        advanceThrough(PROBE_START_DELAY_MS + 1_100)
        assertEquals(1, harness.server.downloads)
        assertEquals(50_000, harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun authoritativeServerCheckWithNullProbeClearsStoredReadingButPreservesUnsavedLocalProbe() = runTest {
        // Part 1: server-stored probe is cleared when GET /connection returns probe == null.
        val serverCleared = Harness(this)
        serverCleared.server.serve(probeTarget(targetKbps = 50_000, automatic = true))
        serverCleared.server.stored = serverCleared.storedReading(3_800, ageMs = 60_000, lowerBound = false)
        serverCleared.foreground()
        assertEquals(3_800, serverCleared.scheduler.freshEstimateKbps())
        assertEquals(3_800, serverCleared.scheduler.lastMeasurement.value?.kbps)
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(0, serverCleared.server.downloads, "settled server probe initially proves the link")

        serverCleared.server.stored = StoredReadingLookup.Found(probe = null, sample = null)
        serverCleared.scheduler.onBackground()
        serverCleared.foreground()
        assertNull(serverCleared.scheduler.freshEstimateKbps(), "cleared server probe must drop cached estimate")
        assertNull(serverCleared.scheduler.lastMeasurement.value, "cleared server probe must clear Settings reading")

        advanceThrough(PROBE_START_DELAY_MS + 1_100)
        assertEquals(1, serverCleared.server.downloads, "provesTheLink must no longer block probing after server clears probe")
        assertEquals(50_000, serverCleared.scheduler.freshEstimateKbps())

        // Part 2: an unsaved local measurement (UNSENT) is preserved for starts while lastMeasurement clears.
        val unsavedLocal = Harness(this)
        unsavedLocal.server.serve(probeTarget(targetKbps = 50_000, automatic = true))
        unsavedLocal.server.stored = unsavedLocal.storedReading(3_800, ageMs = 60_000, lowerBound = false)
        unsavedLocal.foreground()
        assertEquals(3_800, unsavedLocal.scheduler.freshEstimateKbps())
        assertEquals(3_800, unsavedLocal.scheduler.lastMeasurement.value?.kbps)

        unsavedLocal.server.report = { ProbeReport.UNSENT }
        val measured = assertIs<ProbeOutcome.Measured>(unsavedLocal.scheduler.runNow())
        assertEquals(false, measured.saved)
        assertEquals(80_000, unsavedLocal.scheduler.freshEstimateKbps())
        assertEquals(3_800, unsavedLocal.scheduler.lastMeasurement.value?.kbps, "Settings still shows server reading")

        unsavedLocal.server.stored = StoredReadingLookup.Found(probe = null, sample = null)
        unsavedLocal.scheduler.onBackground()
        unsavedLocal.foreground()
        assertEquals(80_000, unsavedLocal.scheduler.freshEstimateKbps(), "unsaved local probe stays available for starts")
        assertNull(unsavedLocal.scheduler.lastMeasurement.value, "Settings clears when server holds no probe")
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(1, unsavedLocal.server.downloads, "unsaved local settled probe still proves the link")
    }

    @Test
    fun failedPostProbeRefreshRetriesLookupAndAdoptsNewRetestAfter() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(targetKbps = 50_000))
        // Slow link: 100 KB every 100 ms = 8,000 kbps (below 50,000 kbps target).
        var bytesPerTick = 100_000
        harness.server.answer = { read ->
            read(BandwidthProbeResponseV2.Body { delay(100); bytesPerTick })
        }
        val firstDeadlineMs = 1_760_000_000_000L + 15 * 60_000L
        harness.server.stored = StoredReadingLookup.Found(
            probe = BandwidthEstimate(8_000, "wifi", 1_760_000_000_000L - 15 * 60_000L, lowerBound = false),
            sample = null,
            learnedLimitPresent = false,
            retestAfterEpochMs = firstDeadlineMs,
        )
        var remainingLookupFailures = 0
        harness.server.report = {
            val latest = harness.server.reports.last()
            val measuredAt = 1_760_000_000_000L + currentTime
            val stillConstrained = latest.lowerBound != true && latest.kbps < 50_000
            harness.server.stored = StoredReadingLookup.Found(
                probe = BandwidthEstimate(latest.kbps, latest.transport, measuredAt, latest.lowerBound == true),
                sample = null,
                learnedLimitPresent = false,
                retestAfterEpochMs = if (stillConstrained) measuredAt + 30 * 60_000L else null,
            )
            if (harness.server.reports.size == 1) {
                // Fail the immediate post-probe refresh and the first retry to verify retry + backoff.
                remainingLookupFailures = 2
            }
            ProbeReport.STORED
        }
        harness.server.readStored = {
            if (remainingLookupFailures > 0) {
                remainingLookupFailures -= 1
                StoredReadingLookup.Failed(null)
            } else {
                harness.server.stored
            }
        }

        harness.foreground()
        assertEquals(1, harness.server.storedChecks)
        assertEquals(0, harness.server.downloads)

        // First retest runs at 15 min, stays slow at 8 Mbps, and its immediate post-probe refresh fails.
        advanceThrough(15 * 60_000L + PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(1, harness.server.downloads)
        assertEquals(3, harness.server.storedChecks)
        assertEquals(8_000, harness.scheduler.freshEstimateKbps())

        // First retry waits POST_PROBE_REFRESH_RETRY_MS, fails again, and backs off to 2x.
        advanceThrough(POST_PROBE_REFRESH_RETRY_MS - 1L)
        assertEquals(3, harness.server.storedChecks)
        advanceThrough(1L)
        assertEquals(4, harness.server.storedChecks, "failed post-probe refresh must schedule a retry check")
        assertEquals(1, harness.server.downloads)

        // Second retry fires after 2x backoff, succeeds, and adopts the server's 30-min retest_after.
        advanceThrough(2 * POST_PROBE_REFRESH_RETRY_MS - 1L)
        assertEquals(4, harness.server.storedChecks)
        advanceThrough(1L)
        assertEquals(5, harness.server.storedChecks, "backed-off retry must re-check connection state")
        assertEquals(1, harness.server.downloads)

        // Wait until just before the adopted 30-min retest_after (3 min have elapsed since the probe).
        val remainingUntilRetestMs = 30 * 60_000L - 3 * POST_PROBE_REFRESH_RETRY_MS
        advanceThrough(remainingUntilRetestMs - 1L)
        assertEquals(5, harness.server.storedChecks, "successful retry must stop refresh retry loop")
        assertEquals(1, harness.server.downloads)

        // Link recovers before the adopted deadline; wakeup fires at retest_after and probes.
        bytesPerTick = 1_000_000
        advanceThrough(1L + PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(2, harness.server.downloads, "adopted retest_after wakeup must run recovery probe")
        assertEquals(50_000, harness.scheduler.freshEstimateKbps())

        // Once recovered, no further timer probes run.
        advanceThrough(IDLE_MS)
        assertEquals(2, harness.server.downloads)
    }

    @Test
    fun recoveryCutoffAcceptsNewerServerProbeWhenServerClockLagsClient() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(targetKbps = 50_000, automatic = false))
        // Server wall clock lags the client by 1 hour.
        val serverLagMs = 60 * 60_000L
        val staleServerMeasuredAt = 1_760_000_000_000L - serverLagMs - 10 * 60_000L
        harness.server.stored = StoredReadingLookup.Found(
            probe = BandwidthEstimate(3_800, "wifi", staleServerMeasuredAt, lowerBound = false),
            sample = null,
            learnedLimitPresent = true,
            retestAfterEpochMs = 1_760_000_000_000L + 20 * 60_000L,
        )
        harness.foreground()
        assertEquals(3_800, harness.scheduler.freshEstimateKbps())
        assertEquals(3_800, harness.scheduler.lastMeasurement.value?.kbps)

        // Clean recovery at t = 180 s sets client cutoffEpochMs = 1_760_000_000_000L and
        // invalidatedServerMeasuredAtEpochMs = staleServerMeasuredAt.
        advanceThrough(180_000L)
        harness.scheduler.notePlaybackRecovery(headroomKbps = 25_000, cleanPlayedMs = 180_000L)
        runCurrent()
        assertNull(harness.scheduler.freshEstimateKbps())
        assertNull(harness.scheduler.lastMeasurement.value)

        // Racing GET /connection with the invalidated server probe is still stripped.
        harness.scheduler.onBackground()
        harness.foreground()
        assertNull(harness.scheduler.freshEstimateKbps(), "stale server probe must remain stripped")
        assertNull(harness.scheduler.lastMeasurement.value)

        // A genuinely newer server probe arrives at staleServerMeasuredAt + 5 min (still 65 min
        // before client cutoffEpochMs): server-clock comparison accepts it and clears the cutoff.
        val newerServerMeasuredAt = staleServerMeasuredAt + 5 * 60_000L
        harness.server.stored = StoredReadingLookup.Found(
            probe = BandwidthEstimate(35_000, "wifi", newerServerMeasuredAt, lowerBound = false),
            sample = null,
            learnedLimitPresent = false,
            retestAfterEpochMs = null,
        )
        harness.scheduler.onBackground()
        harness.foreground()
        assertEquals(35_000, harness.scheduler.freshEstimateKbps(), "newer server probe must be accepted despite server clock lag")
        assertEquals(35_000, harness.scheduler.lastMeasurement.value?.kbps)

        // Accepting the newer server-stored probe cleared recoveredProbeCutoff.
        harness.server.stored = StoredReadingLookup.Found(
            probe = BandwidthEstimate(20_000, "wifi", staleServerMeasuredAt, lowerBound = false),
            sample = null,
        )
        harness.scheduler.onBackground()
        harness.foreground()
        assertEquals(20_000, harness.scheduler.freshEstimateKbps(), "accepted newer probe must clear recoveredProbeCutoff")
        assertEquals(20_000, harness.scheduler.lastMeasurement.value?.kbps)
    }

    private companion object {
        /** Long enough for any timer the scheduler might wrongly keep. */
        const val IDLE_MS = 60 * 60 * 1000L

        /** A quick test of the default body without a target: the first byte at 100 ms, then 3 s. */
        const val QUICK_TEST_MS = 3_100L

        fun probeTarget(
            targetKbps: Int? = null,
            automatic: Boolean = true,
            lifetimeMs: Long = BANDWIDTH_READING_LIFETIME_MS,
        ) = BandwidthProbeTarget(
            url = "https://silo.example/probe",
            scope = AuthScopeSnapshot("server-1", "profile-1", "https://silo.example", null),
            targetKbps = targetKbps,
            automatic = automatic,
            readingLifetimeMs = lifetimeMs,
        )

        val WIFI = PlaybackNetworkSnapshot(connected = true, validated = true, transport = "wifi", networkId = 1)
        val ROUTE = LocalRoute(
            serverId = "server-1",
            savedOrigin = HttpOrigin("https", "silo.example", 443),
            localOrigin = HttpOrigin("https", "192.168.1.20", 8096),
            generation = 1,
        )
        val CELLULAR = PlaybackNetworkSnapshot(connected = true, validated = true, transport = "cellular", cellular = true, networkId = 3)

        /** A VPN that names no network under it, marked metered as Android marks most VPNs. */
        val VPN_ONLY = PlaybackNetworkSnapshot(
            connected = true, validated = true, metered = true, transport = "vpn", vpn = true, networkId = 4,
        )
    }
}

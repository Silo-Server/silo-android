package org.siloserver.silo.common.player.probe

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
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
import org.siloserver.silo.network.apiv2.ParallelProbeDownload
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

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

        /** What a download answers; by default 1 MB every 100 ms, which times at 80 Mbps. */
        var answer: suspend (suspend (BandwidthProbeResponseV2) -> BandwidthProbeResult) -> BandwidthProbeResult = { read ->
            read(BandwidthProbeResponseV2.Body { delay(100); 1_000_000 })
        }

        override suspend fun target(): BandwidthProbeTargetLookup = lookup.also { lookups += 1 }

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

        /** The server stores every report. */
        override suspend fun report(target: BandwidthProbeTarget, result: PlaybackBandwidthProbeResultV2): ProbeReport {
            reports += result
            stored = StoredReadingLookup.Found(
                probe = BandwidthEstimate(
                    kbps = result.kbps,
                    transport = result.transport,
                    measuredAtEpochMs = nowMs(),
                    lowerBound = result.lowerBound == true,
                ),
                sample = null,
            )
            return ProbeReport.STORED
        }

        override suspend fun storedReading(target: BandwidthProbeTarget): StoredReadingLookup =
            stored.also { storedChecks += 1 }
    }

    private class Harness(
        val test: TestScope,
        snapshot: PlaybackNetworkSnapshot = WIFI,
        phoneOrTablet: Boolean = false,
    ) {
        val network = Network(snapshot)
        val server = Server(nowMs = { 1_760_000_000_000 + test.currentTime })
        val media = MutableStateFlow(false)
        val route = MutableStateFlow<LocalRoute?>(null)
        val scheduler = BandwidthProbeScheduler(
            server = server,
            network = network,
            mediaActive = media,
            activeServer = MutableStateFlow("server-1"),
            scope = test.backgroundScope,
            localRoute = route,
            probe = BandwidthProbe(clock = { test.currentTime }),
            elapsedClock = { test.currentTime },
            wallClock = { 1_760_000_000_000 + test.currentTime },
        ).also { it.observe(phoneOrTablet) }

        fun foreground() {
            scheduler.onForeground()
            test.runCurrent()
        }

        /** A probe the server holds, measured [ageMs] before now on the harness's wall clock. */
        fun storedReading(kbps: Int, ageMs: Long) = StoredReadingLookup.Found(
            probe = BandwidthEstimate(kbps, "wifi", 1_760_000_000_000 + test.currentTime - ageMs),
            sample = null,
        )
    }

    /** Advances [ms] and runs what is due at the end, which [advanceTimeBy] leaves. */
    private fun TestScope.advanceThrough(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun aStartBeforeTheAutomaticTestDoesNotSendThePreviousPlaybackRate() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(targetKbps = 50_000))
        harness.server.stored = StoredReadingLookup.Found(
            probe = null,
            sample = PlaybackSample(15_858, 1_760_000_000_000L),
        )
        harness.foreground()
        assertNull(harness.scheduler.freshEstimateKbps())
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(1, harness.server.downloads)
        assertEquals(50_000, harness.scheduler.freshEstimateKbps())
    }

    @Test
    fun aNewerSampleCannotStandInForAProbeThatExpiresWhileTheAppIsOpen() = runTest {
        val harness = Harness(this, phoneOrTablet = true)
        harness.server.stored = harness.storedReading(45_908, ageMs = BANDWIDTH_READING_LIFETIME_MS - 1_000)
            .copy(sample = PlaybackSample(15_512, 1_760_000_000_000L))
        harness.foreground()
        assertEquals(45_908, harness.scheduler.freshEstimateKbps())
        advanceThrough(1_000)
        assertNull(harness.scheduler.freshEstimateKbps())
        assertEquals(1, harness.server.storedChecks)
    }

    @Test
    fun aSampleAtTheTargetCanSkipATestButOnlyRaisesACurrentProbe() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(targetKbps = 50_000))
        val sample = PlaybackSample(60_000, 1_760_000_000_000L)
        harness.server.stored = StoredReadingLookup.Found(probe = null, sample = sample)
        harness.foreground()
        advanceThrough(PROBE_START_DELAY_MS + QUICK_TEST_MS)
        assertEquals(0, harness.server.downloads)
        assertNull(harness.scheduler.freshEstimateKbps())

        harness.scheduler.onBackground()
        harness.server.stored = StoredReadingLookup.Found(
            probe = BandwidthEstimate(40_000, "wifi", sample.measuredAtEpochMs, lowerBound = true),
            sample = sample,
        )
        harness.foreground()
        assertEquals(60_000, harness.scheduler.freshEstimateKbps())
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
    fun fourConnectionsShareOneClockAndOnlyTheBaselineReachesAuto() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(parallel = true))
        val groups = mutableListOf<String>()
        var open = 0
        val parallel = ParallelProbeDownload { group, consume ->
            groups += group
            open++
            try {
                consume(BandwidthProbeResponseV2.Body { delay(100); 1_000_000 })
            } finally {
                open--
            }
        }
        harness.server.answer = { read ->
            read(BandwidthProbeResponseV2.Body(parallel) { delay(100); 1_000_000 })
        }
        assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertEquals(10_100L, currentTime)
        assertEquals(4, groups.size)
        assertEquals(1, groups.distinct().size)
        assertEquals(0, open)
        assertEquals(320_000, harness.scheduler.parallelMeasurement.value?.kbps)
        assertEquals(80_000, harness.server.reports.single().kbps)
        assertEquals(80_000, harness.scheduler.freshEstimateKbps())
        harness.network.state.value = WIFI.copy(networkId = 2)
        runCurrent()
        assertNull(harness.scheduler.parallelMeasurement.value)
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
    fun cleanPlaybackCannotReviveAnExpiredSpeedTest() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(targetKbps = 50_000, automatic = false))
        harness.server.stored = harness.storedReading(10_000, ageMs = BANDWIDTH_READING_LIFETIME_MS - 1_000)
        harness.foreground()
        advanceThrough(1_000)
        harness.scheduler.notePlaybackRecovery(headroomKbps = 40_000, cleanPlayedMs = 180_000L)
        runCurrent()
        assertNull(harness.scheduler.freshEstimateKbps())
        assertEquals(10_000, harness.scheduler.lastMeasurement.value?.kbps)
    }

    @Test
    fun recoveryReplacesAnOutgrownSettledProbeWithALowerBoundAtTheHeadroom() = runTest {
        val harness = Harness(this)
        harness.server.serve(probeTarget(targetKbps = 50_000, automatic = false))
        harness.server.stored = harness.storedReading(10_000, ageMs = 10 * 60_000L)
        harness.foreground()
        assertEquals(10_000, harness.scheduler.freshEstimateKbps())

        // Under a quarter more than the probe: (10,000 × 5 + 3) / 4 = 12,500.
        harness.scheduler.notePlaybackRecovery(headroomKbps = 12_499, cleanPlayedMs = 180_000L)
        runCurrent()
        assertEquals(10_000, harness.scheduler.freshEstimateKbps())
        // Measured inside the clean window: the window does not outgrow it.
        harness.scheduler.notePlaybackRecovery(headroomKbps = 40_000, cleanPlayedMs = 11 * 60_000L)
        runCurrent()
        assertEquals(10_000, harness.scheduler.freshEstimateKbps())

        harness.scheduler.notePlaybackRecovery(headroomKbps = 12_500, cleanPlayedMs = 180_000L)
        runCurrent()
        val replaced = BandwidthEstimate(12_500, "wifi", 1_760_000_000_000L + currentTime, lowerBound = true)
        assertEquals(12_500, harness.scheduler.freshEstimateKbps(), "the next start sends the headroom, not the old probe")
        assertEquals(replaced, harness.scheduler.lastMeasurement.value)

        // A lower bound is not outgrown again.
        harness.scheduler.notePlaybackRecovery(headroomKbps = 40_000, cleanPlayedMs = 180_000L)
        runCurrent()
        assertEquals(replaced, harness.scheduler.lastMeasurement.value)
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

    private companion object {
        /** Long enough for any timer the scheduler might wrongly keep. */
        const val IDLE_MS = 60 * 60 * 1000L

        /** A quick test of the default body without a target: the first byte at 100 ms, then 3 s. */
        const val QUICK_TEST_MS = 3_100L

        fun probeTarget(
            targetKbps: Int? = null,
            automatic: Boolean = true,
            parallel: Boolean = false,
        ) = BandwidthProbeTarget(
            url = "https://silo.example/probe",
            scope = AuthScopeSnapshot("server-1", "profile-1", "https://silo.example", null),
            targetKbps = targetKbps,
            automatic = automatic,
            parallel = parallel,
        )

        val WIFI = PlaybackNetworkSnapshot(connected = true, validated = true, transport = "wifi", networkId = 1)
        val ROUTE = LocalRoute(
            serverId = "server-1",
            savedOrigin = HttpOrigin("https", "silo.example", 443),
            localOrigin = HttpOrigin("https", "192.168.1.20", 8096),
            generation = 1,
        )
        val CELLULAR = PlaybackNetworkSnapshot(connected = true, validated = true, transport = "cellular", cellular = true, networkId = 3)
    }
}

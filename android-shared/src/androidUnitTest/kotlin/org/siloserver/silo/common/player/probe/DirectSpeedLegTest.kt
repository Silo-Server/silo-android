package org.siloserver.silo.common.player.probe

import java.lang.reflect.Proxy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.direct.Reading
import org.siloserver.silo.common.direct.comparisonNetworkKey
import org.siloserver.silo.common.direct.DirectBinding
import org.siloserver.silo.common.direct.DirectClient
import org.siloserver.silo.common.direct.DirectProbeOpening
import org.siloserver.silo.common.direct.DirectProbeUrl
import org.siloserver.silo.common.direct.DirectRouteComparison
import org.siloserver.silo.common.direct.DirectSpeedComparison
import org.siloserver.silo.common.player.PlaybackNetworkEvidenceProvider
import org.siloserver.silo.common.player.PlaybackNetworkSnapshot
import org.siloserver.silo.domain.player.SpeedTestMode
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.HttpOrigin
import org.siloserver.silo.network.apiv2.BandwidthProbeResponseV2
import org.siloserver.silo.network.apiv2.PlaybackBandwidthProbeResultV2
import org.siloserver.silo.network.apiv2.ProbeHttpProtocol
import org.siloserver.silo.network.localroute.LocalRoute
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Silo Direct leg of **Test speed** and of an automatic comparison, and the readings each test hands the bundle. */
class DirectSpeedLegTest {
    private class Network : PlaybackNetworkEvidenceProvider {
        val state = MutableStateFlow(WIFI)
        override fun snapshot(): PlaybackNetworkSnapshot = state.value
        override val updates: Flow<PlaybackNetworkSnapshot> get() = state
    }

    /**
     * One body: [chunk] bytes every 100 ms (80 Mbps by default), ending after [endAfterMs] or cut
     * (a failed read, as the gateway cutting it) after [cutAfterMs] when
     * given, on [protocol].
     */
    private class Body(
        val test: TestScope,
        val protocol: ProbeHttpProtocol? = ProbeHttpProtocol.H2,
        val receipt: String? = null,
        val endAfterMs: Long? = null,
        val cutAfterMs: Long? = null,
        val chunk: Int = 1_000_000,
    ) {
        fun response(): BandwidthProbeResponseV2 {
            val start = test.currentTime
            return BandwidthProbeResponseV2.Body(connectionReceipt = receipt, protocol = protocol) {
                delay(100)
                val elapsed = test.currentTime - start
                if (cutAfterMs != null && elapsed > cutAfterMs) throw ProbeDownloadFailed()
                if (endAfterMs != null && elapsed > endAfterMs) -1 else chunk
            }
        }
    }

    private class Server(val test: TestScope, val events: MutableList<String>) : BandwidthProbeServer {
        var body = Body(test)
        val modes = mutableListOf<SpeedTestMode>()
        val reports = mutableListOf<PlaybackBandwidthProbeResultV2>()
        var regularEndedAt = 0L
        /** What the server answers a Direct result's report with. */
        var directReport = ProbeReport.STORED
        /** Runs inside each report, while it is in flight. */
        var duringReport: suspend () -> Unit = {}
        var target = TARGET
        override suspend fun target() = BandwidthProbeTargetLookup.Found(target)
        override suspend fun download(
            target: BandwidthProbeTarget,
            mode: SpeedTestMode,
            read: suspend (BandwidthProbeResponseV2) -> BandwidthProbeResult,
        ): BandwidthProbeResult {
            modes += mode
            events += "regular download $mode"
            val started = test.currentTime
            return read(body.response()).also { regularEndedAt = test.currentTime - started }
        }
        override suspend fun report(target: BandwidthProbeTarget, result: PlaybackBandwidthProbeResultV2): ProbeReport {
            reports += result
            duringReport()
            val direct = result.connectionReceipt == "direct-receipt"
            events += "report " + if (direct) "direct" else "regular"
            return if (direct) directReport else ProbeReport.STORED
        }
        var stored = StoredReadingLookup.Found(null, null)
        var reads = 0
        override suspend fun storedReading(target: BandwidthProbeTarget) = stored.also { reads++ }
    }

    private class Direct(val events: MutableList<String>) : DirectSpeedTests {
        var runs = true
        val openings = ArrayDeque<DirectProbeOpening>()
        /** Runs as each probe is opened. */
        var onOpen: () -> Unit = {}
        val readings = mutableListOf<Reading>()
        val probeSizes = mutableListOf<Long>()
        /** The binding each Direct reading was recorded through. */
        val recordedThrough = mutableListOf<DirectBinding>()
        override suspend fun runsDirectLeg(scope: AuthScopeSnapshot): Boolean {
            events += "runsDirectLeg"
            return runs
        }
        /** Nothing compared the two paths on the network in use lately. */
        var lacksComparison = false
        /** Whether a direct path is up for an automatic test, or comes up for one that waits. */
        var path: suspend (waits: Boolean) -> Boolean = { true }
        val comparisons = mutableListOf<Pair<String, DirectRouteComparison>>()
        override fun lacksRouteComparison(scope: AuthScopeSnapshot, network: String) = lacksComparison
        override suspend fun hasDirectPath(scope: AuthScopeSnapshot, waits: Boolean) = path(waits)
        override fun recordRouteComparison(scope: AuthScopeSnapshot, network: String, comparison: DirectRouteComparison) {
            comparisons += network to comparison
        }
        override suspend fun openProbe(scope: AuthScopeSnapshot, sizeBytes: Long): DirectProbeOpening {
            events += "openProbe"
            probeSizes += sizeBytes
            onOpen()
            return openings.removeFirstOrNull() ?: DirectProbeOpening.Opened(DirectProbeUrl(PROBE_URL), binding(), checkNotNull(key))
        }
        override suspend fun record(scope: AuthScopeSnapshot, reading: Reading) {
            events += "record ${reading.transport} ${reading.source}"
            readings += reading
        }
        /** Whether the client takes a Direct reading handed to it. */
        var takesDirect = true
        /** Runs once the client has taken a Direct reading, before the leg hears of it. */
        var afterTakingDirect: suspend () -> Unit = {}
        override suspend fun recordDirect(binding: DirectBinding, reading: Reading): Boolean {
            if (!takesDirect) return false
            record(TARGET.scope, reading)
            recordedThrough += binding
            afterTakingDirect()
            return true
        }
        override fun comparison(): DirectSpeedComparison? = null

        /** The account whose client serves the tests. */
        var key: String? = ACCOUNT
        override fun clientKey(): String? = key
    }

    private class Harness(val test: TestScope, wallClock: (() -> Long)? = null) {
        val network = Network()
        val localRoute = MutableStateFlow<LocalRoute?>(null)
        val profileSwitches = MutableSharedFlow<Unit>()
        val events = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val server = Server(test, events)
        val direct = Direct(events)
        var directBody = Body(test, protocol = ProbeHttpProtocol.H1, receipt = "direct-receipt")
        var directAnswer: (suspend (suspend (BandwidthProbeResponseV2) -> BandwidthProbeResult) -> BandwidthProbeResult)? = null
        var directEndedAt = 0L
        val mediaActive = MutableStateFlow(false)
        val activeServer = MutableStateFlow<String?>("server-1")

        /** What a no-path leg dropped of the serving client's readings, if one did. */
        val drop: DirectDrop? get() = scheduler.directDropped.value[direct.key]

        /** When the serving client's readings were last dropped, if they were. */
        val dropped: Long? get() = drop?.beforeUnixMs
        val scheduler = BandwidthProbeScheduler(
            server = server,
            network = network,
            mediaActive = mediaActive,
            activeServer = activeServer,
            scope = test.backgroundScope,
            profileSwitches = profileSwitches,
            localRoute = localRoute,
            probe = BandwidthProbe(clock = { test.currentTime }),
            direct = direct,
            directDownload = DirectProbeDownload { probe, read ->
                events += "direct download"
                assertEquals(PROBE_URL, probe.url)
                val started = test.currentTime
                (directAnswer?.invoke(read) ?: read(directBody.response())).also { directEndedAt = test.currentTime - started }
            },
            elapsedClock = { test.currentTime },
            wallClock = wallClock ?: { WALL + test.currentTime },
            log = { logs += it },
        ).also { it.observe() }
    }

    @Test
    fun `Test speed runs the regular leg, then the Direct leg, and reports each`() = runTest {
        val harness = Harness(this)
        assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertEquals(
            listOf(
                "runsDirectLeg", "regular download ACCURATE", "report regular", "record REGULAR MANUAL",
                "openProbe", "direct download", "report direct", "record DIRECT MANUAL",
            ),
            harness.events,
        )
        assertIs<DirectLegOutcome.Measured>(harness.scheduler.directLeg.value)
    }

    @Test
    fun `without a Direct client Test speed sends what it sent before`() = runTest {
        val harness = Harness(this)
        harness.direct.runs = false
        // A body that runs out early: without a Direct leg it is the settled rate, as before.
        harness.server.body = Body(this, endAfterMs = 4_000)
        assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertEquals(listOf("runsDirectLeg", "regular download ACCURATE", "report regular", "record REGULAR MANUAL"), harness.events)
        assertEquals(listOf(PlaybackBandwidthProbeResultV2(80_000, 30_000_000, 3_000, "wifi", manual = true)), harness.server.reports)
        assertNull(harness.scheduler.directLeg.value)

        // The full 10 seconds when no Direct leg follows.
        harness.server.body = Body(this)
        harness.scheduler.runNow()
        assertEquals(100 + SpeedTestMode.ACCURATE.maxMs, harness.server.regularEndedAt)
    }

    @Test
    fun `both legs read for at most 8 seconds, and one that runs out early is a lower bound`() = runTest {
        val harness = Harness(this)
        harness.scheduler.runNow()
        assertEquals(100 + DIRECT_LEG_MAX_MS, harness.server.regularEndedAt)
        assertEquals(100 + DIRECT_LEG_MAX_MS, harness.directEndedAt)
        assertTrue(harness.server.reports.all { it.lowerBound == null })

        harness.server.reports.clear()
        harness.server.body = Body(this, endAfterMs = 4_000)
        harness.directBody = Body(this, protocol = ProbeHttpProtocol.H1, receipt = "direct-receipt", endAfterMs = 3_000)
        harness.scheduler.runNow()
        assertEquals(listOf(true, true), harness.server.reports.map { it.lowerBound })
        assertEquals(listOf(true, true), harness.direct.readings.takeLast(2).map { it.lowerBound })
    }

    @Test
    fun `one tap stays under the account's probe limit`() = runTest {
        val harness = Harness(this)
        harness.scheduler.runNow()
        assertEquals(listOf(DIRECT_LEG_BYTES), harness.direct.probeSizes)
        // The most the regular leg asks for: the accurate test, or the baseline and its four comparison downloads.
        val regular = maxOf(SpeedTestMode.ACCURATE.requestBytes, SpeedTestMode.BASELINE.requestBytes + SpeedTestMode.PARALLEL.requestBytes)
        assertTrue(DIRECT_LEG_BYTES <= 500_000_000)
        assertTrue(regular + DIRECT_LEG_BYTES + SpeedTestMode.QUICK.requestBytes < 2_000_000_000)
    }

    @Test
    fun `the Direct result is reported with manual and its receipt, and not at all without one`() = runTest {
        val harness = Harness(this)
        harness.scheduler.runNow()
        val sent = harness.server.reports.last()
        assertEquals("direct-receipt", sent.connectionReceipt)
        assertEquals(true, sent.manual)
        assertEquals(80_000, sent.kbps)
        assertEquals("wifi", sent.transport)

        harness.server.reports.clear()
        harness.directBody = Body(this, protocol = ProbeHttpProtocol.H1, receipt = null)
        harness.scheduler.runNow()
        assertEquals(1, harness.server.reports.size, "only the regular leg's")
        assertEquals("record DIRECT MANUAL", harness.events.last(), "the bundle still gets the reading")
    }

    @Test
    fun `an unavailable Direct leg is said so and measures nothing`() = runTest {
        val harness = Harness(this)
        harness.direct.openings += DirectProbeOpening.Unavailable(ACCOUNT)
        assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertEquals(DirectLegOutcome.Unavailable, harness.scheduler.directLeg.value)
        assertTrue("direct download" !in harness.events)

        harness.events.clear()
        harness.direct.openings += DirectProbeOpening.NoLeg
        harness.scheduler.runNow()
        assertTrue("direct download" !in harness.events)
    }

    @Test
    fun `each test hands the bundle its reading, with the protocol it negotiated`() = runTest {
        val harness = Harness(this)
        harness.scheduler.runNow()
        val (regular, direct) = harness.direct.readings
        assertEquals(Reading.Transport.REGULAR, regular.transport)
        assertEquals(Reading.Source.MANUAL, regular.source)
        assertEquals(Reading.HttpProtocol.H2, regular.protocol)
        assertEquals(80_000, regular.kbps)
        // The settled rate: the last six windows of the 8 seconds.
        assertEquals(3_000, regular.ms)
        assertEquals(30_000_000, regular.bytes)
        assertEquals(1, regular.lanes)
        assertEquals(WALL, regular.startedUnixMs)
        assertEquals(Reading.Transport.DIRECT, direct.transport)
        assertEquals(Reading.Source.MANUAL, direct.source)
        assertEquals(Reading.HttpProtocol.H1, direct.protocol)
        assertTrue(direct.startedUnixMs > regular.startedUnixMs)

        // A protocol the stack does not name is not recorded.
        harness.direct.readings.clear()
        harness.server.body = Body(this, protocol = null)
        harness.directBody = Body(this, protocol = null, receipt = "direct-receipt")
        harness.scheduler.runNow()
        assertTrue(harness.direct.readings.isEmpty())
    }

    @Test
    fun `an automatic test with nothing to compare measures the regular path and asks the bundle nothing`() = runTest {
        val harness = Harness(this)
        harness.scheduler.onForeground()
        advanceTimeBy(PROBE_START_DELAY_MS + 3_200)
        runCurrent()
        assertEquals(listOf("regular download QUICK", "report regular", "record REGULAR QUICK"), harness.events)
        assertEquals(Reading.Source.QUICK, harness.direct.readings.single().source)
    }

    // The automatic comparison

    /** A harness whose server holds a reading that proves the link, on a network where nothing compared the paths. */
    private fun TestScope.uncompared() = Harness(this).also {
        it.direct.lacksComparison = true
        it.server.stored = StoredReadingLookup.Found(BandwidthEstimate(300_000, "wifi", WALL), null)
    }

    /** Silo comes to the foreground, and [ms] pass. */
    private fun TestScope.foreground(harness: Harness, ms: Long = COMPARISON_MS) {
        harness.scheduler.onForeground()
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun `an automatic test compares the paths where nothing did lately, neither stopping at the target`() = runTest {
        val harness = uncompared()
        // Both paths reach this target in their first counted window.
        harness.server.target = BandwidthProbeTarget(TARGET.url, TARGET.scope, targetKbps = 50_000)
        harness.server.body = Body(this, chunk = 2_000_000)
        foreground(harness)

        assertEquals(
            listOf(
                "regular download QUICK", "report regular", "record REGULAR QUICK",
                "openProbe", "direct download", "report direct", "record DIRECT QUICK",
            ),
            harness.events,
        )
        assertEquals(listOf(SpeedTestMode.QUICK.requestBytes), harness.direct.probeSizes)
        assertEquals(listOf(160_000, 80_000), harness.server.reports.map { it.kbps })
        assertTrue(harness.server.reports.all { it.manual == null && it.lowerBound == null })
        val (network, compared) = harness.direct.comparisons.single()
        assertEquals(comparisonNetworkKey(WIFI), network)
        assertEquals(DirectRouteComparison(160_000, 80_000, false, WALL + COMPARISON_MS), compared)
        assertTrue(compared.prefersRegular)
    }

    @Test
    fun `Test speed records the comparison too, and a direct leg that ran out of bytes is a lower bound in it`() = runTest {
        val harness = Harness(this)
        harness.scheduler.runNow()
        assertEquals(false, harness.direct.comparisons.single().second.directIsLowerBound)

        harness.directBody = Body(this, protocol = ProbeHttpProtocol.H1, receipt = "direct-receipt", endAfterMs = 3_000)
        harness.server.body = Body(this, chunk = 4_000_000)
        harness.scheduler.runNow()
        assertEquals(true, harness.direct.comparisons.last().second.directIsLowerBound)
        assertFalse(harness.direct.comparisons.last().second.prefersRegular)
    }

    /** Silo leaves the foreground and comes back, and [ms] pass. */
    private fun TestScope.returnToSilo(harness: Harness, ms: Long = COMPARISON_MS) {
        harness.scheduler.onBackground()
        runCurrent()
        foreground(harness, ms)
    }

    private val Harness.directLegs get() = events.count { it == "openProbe" }

    @Test
    fun `a comparison that measured nothing is not repeated at once, and is an hour later or on another network`() = runTest {
        val harness = uncompared()
        harness.directAnswer = { BandwidthProbeResult.TooLittleData }
        foreground(harness)
        assertEquals(1, harness.directLegs)
        assertTrue(harness.direct.comparisons.isEmpty())

        returnToSilo(harness)
        assertEquals(1, harness.directLegs)
        assertEquals(1, harness.server.modes.size, "the reading in hand proves the link")
        advanceTimeBy(COMPARISON_RETRY_MS)
        returnToSilo(harness)
        assertEquals(2, harness.directLegs)

        harness.network.state.value = WIFI.copy(networkId = 2)
        advanceTimeBy(COMPARISON_MS)
        runCurrent()
        assertEquals(3, harness.directLegs)
    }

    @Test
    fun `a reconnect to the same network does not run a comparison again`() = runTest {
        val harness = uncompared()
        harness.directAnswer = { BandwidthProbeResult.TooLittleData }
        harness.network.state.value = WIFI.copy(linkKey = "wlan0|192.168.1.1")
        foreground(harness)
        assertEquals(1, harness.directLegs)

        harness.network.state.value = WIFI.copy(networkId = 2, linkKey = "wlan0|192.168.1.1")
        advanceTimeBy(COMPARISON_MS)
        runCurrent()
        assertEquals(1, harness.directLegs)
    }

    @Test
    fun `a comparison cut short in either leg, or whose regular leg failed, does not start the hour`() = runTest {
        val regularLeg = PROBE_START_DELAY_MS + 1_000
        val directLeg = PROBE_START_DELAY_MS + 4_000
        val stops = mapOf<String, (Harness) -> Unit>(
            "background" to { it.scheduler.onBackground() },
            "network change" to { it.network.state.value = WIFI.copy(networkId = 2) },
        )
        for ((name, stop) in stops) for (at in listOf(regularLeg, directLeg)) {
            val case = "$name at $at ms"
            val harness = uncompared()
            foreground(harness, at)
            assertEquals(at == directLeg, "direct download" in harness.events, case)
            stop(harness)
            runCurrent()
            harness.scheduler.onBackground()
            runCurrent()
            assertTrue(harness.direct.comparisons.isEmpty(), case)

            // The same connection again.
            harness.network.state.value = WIFI
            runCurrent()
            foreground(harness)
            assertEquals(1, harness.direct.comparisons.size, case)
        }

        val failed = uncompared()
        failed.server.body = Body(this, endAfterMs = 0)
        foreground(failed)
        assertTrue("openProbe" !in failed.events, "${failed.events}")
        failed.server.body = Body(this)
        returnToSilo(failed)
        assertEquals(1, failed.direct.comparisons.size, "the regular leg failed")
    }

    @Test
    fun `a comparison that playback cut short runs after it, with no return to the foreground`() = runTest {
        for (at in listOf(PROBE_START_DELAY_MS + 1_000, PROBE_START_DELAY_MS + 4_000)) for (plays in listOf(10_000L, 600_000L, null)) {
            val case = "at $at ms, playing $plays ms"
            val harness = uncompared()
            foreground(harness, at)
            harness.scheduler.playbackStarting()
            runCurrent()
            if (plays != null) {
                harness.mediaActive.value = true
                advanceTimeBy(plays)
                assertTrue(harness.direct.comparisons.isEmpty(), case)
                harness.mediaActive.value = false
            }
            runCurrent()
            val regular = harness.server.modes.size
            if (plays != 600_000L) {
                advanceTimeBy(PLAYBACK_START_QUIET_MS - (plays ?: 0) - 1)
                assertEquals(regular, harness.server.modes.size, "$case: the quiet period")
            }
            advanceTimeBy(1 + COMPARISON_MS)
            runCurrent()
            assertEquals(1, harness.direct.comparisons.size, case)
        }
    }

    @Test
    fun `a comparison that playback held off runs after it`() = runTest {
        val harness = uncompared()
        harness.scheduler.playbackStarting()
        harness.mediaActive.value = true
        runCurrent()
        foreground(harness, PLAYBACK_START_QUIET_MS)
        assertTrue(harness.events.isEmpty())
        harness.mediaActive.value = false
        runCurrent()
        advanceTimeBy(COMPARISON_MS)
        runCurrent()
        assertEquals(1, harness.direct.comparisons.size)
    }

    @Test
    fun `playback that ends with nothing to compare reads and tests nothing`() = runTest {
        val harness = uncompared()
        harness.direct.lacksComparison = false
        foreground(harness)
        val reads = harness.server.reads
        harness.mediaActive.value = true
        runCurrent()
        harness.mediaActive.value = false
        advanceTimeBy(PLAYBACK_START_QUIET_MS + COMPARISON_MS)
        runCurrent()
        assertEquals(reads, harness.server.reads)
        assertTrue(harness.events.isEmpty())
    }

    @Test
    fun `the server's hold on tests holds a comparison, which runs once it is over`() = runTest {
        val harness = uncompared()
        harness.server.stored = harness.server.stored.copy(retestAfterEpochMs = WALL + 600_000)
        foreground(harness, 300_000)
        // Playback in between does not lift it.
        harness.mediaActive.value = true
        runCurrent()
        harness.mediaActive.value = false
        advanceTimeBy(299_999)
        assertTrue(harness.events.isEmpty(), "${harness.events}")
        advanceTimeBy(1 + COMPARISON_MS)
        runCurrent()
        assertEquals(1, harness.direct.comparisons.size)
    }

    @Test
    fun `a path still coming up holds no ordinary test back, and is compared once it is there`() = runTest {
        val harness = uncompared()
        harness.server.stored = StoredReadingLookup.Found(null, null)
        harness.server.target = BandwidthProbeTarget(TARGET.url, TARGET.scope, targetKbps = 50_000)
        harness.direct.path = { waits -> if (waits) delay(4_000); waits }
        foreground(harness, PROBE_START_DELAY_MS + 1_100)
        // The ordinary test: it stopped at the target, a lower bound.
        assertEquals(listOf(50_000), harness.server.reports.map { it.kbps })
        assertEquals(true, harness.server.reports.single().lowerBound)

        advanceTimeBy(4_000 + COMPARISON_MS)
        runCurrent()
        assertEquals(listOf(SpeedTestMode.QUICK, SpeedTestMode.QUICK), harness.server.modes)
        assertEquals(1, harness.direct.comparisons.size)
    }

    @Test
    fun `leaving the foreground as the ordinary test reports ends the wait for a comparison`() = runTest {
        val harness = uncompared()
        harness.server.stored = StoredReadingLookup.Found(null, null)
        harness.direct.path = { waits -> waits }
        harness.server.duringReport = { harness.scheduler.onBackground() }
        foreground(harness, 2 * COMPARISON_MS)
        assertEquals(listOf("regular download QUICK", "report regular", "record REGULAR QUICK"), harness.events)
    }

    @Test
    fun `without a direct path the automatic test is what it was, and the hour does not start`() = runTest {
        val harness = uncompared()
        harness.direct.path = { false }
        foreground(harness)
        assertTrue(harness.events.isEmpty(), "a current reading proves the link")

        // No reading: the ordinary quick test runs.
        harness.server.stored = StoredReadingLookup.Found(null, null)
        returnToSilo(harness)
        assertEquals(listOf("regular download QUICK", "report regular", "record REGULAR QUICK"), harness.events)

        harness.direct.path = { true }
        returnToSilo(harness)
        assertEquals(1, harness.direct.comparisons.size)
    }

    @Test
    fun `an automatic leg whose bytes run out before its time is a lower bound`() = runTest {
        val harness = uncompared()
        // 100 MB in 2.4 s from the first byte, about 330 Mbps, against a regular path three times as fast.
        harness.server.body = Body(this, chunk = 12_000_000, endAfterMs = 900)
        harness.directBody = Body(this, protocol = ProbeHttpProtocol.H1, receipt = "direct-receipt", chunk = 4_000_000, endAfterMs = 2_500)
        foreground(harness)
        val compared = harness.direct.comparisons.single().second
        assertEquals(320_000, compared.directKbps)
        assertTrue(compared.directIsLowerBound)
        assertFalse(compared.prefersRegular)
        assertEquals(listOf(true, true), harness.server.reports.map { it.lowerBound })
    }

    @Test
    fun `no automatic comparison where automatic tests may not run, or on the Local route`() = runTest {
        val cases = mapOf<String, (Harness) -> Unit>(
            "automatic tests off" to { it.server.target = BandwidthProbeTarget(TARGET.url, TARGET.scope, automatic = false) },
            "metered" to { it.network.state.value = WIFI.copy(metered = true) },
            "media playing" to { it.mediaActive.value = true },
            "playback just started" to { it.scheduler.playbackStarting() },
            "Local route" to { it.localRoute.value = LOCAL_ROUTE },
        )
        for ((name, arrange) in cases) {
            val harness = uncompared()
            arrange(harness)
            runCurrent()
            foreground(harness)
            assertTrue(harness.events.isEmpty(), "$name: ${harness.events}")
        }
    }

    @Test
    fun `playback that starts while the path comes up holds the comparison off`() = runTest {
        val harness = uncompared()
        harness.direct.path = { waits -> if (waits) delay(5_000); waits }
        foreground(harness, PROBE_START_DELAY_MS + 1_000)
        harness.scheduler.playbackStarting()
        advanceTimeBy(COMPARISON_MS)
        runCurrent()
        assertTrue(harness.events.isEmpty(), "${harness.events}")
    }

    @Test
    fun `the probe URL is in no log line`() = runTest {
        val harness = Harness(this)
        harness.scheduler.runNow()
        harness.directAnswer = { _ -> BandwidthProbeResult.NetworkError(java.io.IOException("unexpected end of stream on $PROBE_URL")) }
        harness.scheduler.runNow()
        assertTrue(harness.logs.any { "direct leg failed" in it })
        assertTrue(harness.logs.none { "secret-token" in it }, harness.logs.joinToString("\n"))
    }

    // The probe URL's lifetime

    @Test
    fun `a slow first byte measures for what is left of the URL's life, a lower bound when it ends early`() = runTest {
        val harness = Harness(this)
        harness.directAnswer = { read -> delay(3_000); read(harness.directBody.response()) }
        assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        // First byte 3.1 s in: 5.5 s of whole windows are left before 9 s, not 8 s from the first byte.
        assertEquals(3_100 + 5_500, harness.directEndedAt)
        assertTrue(harness.directEndedAt <= DIRECT_PROBE_READ_WITHIN_MS)
        assertNull(harness.server.reports.last().lowerBound, "it read all the time it had")
        assertIs<DirectLegOutcome.Measured>(harness.scheduler.directLeg.value)

        // A body that ends before that time is a lower bound.
        harness.directBody = Body(this, protocol = ProbeHttpProtocol.H1, receipt = "direct-receipt", endAfterMs = 4_000)
        harness.scheduler.runNow()
        assertEquals(true, harness.server.reports.last().lowerBound)
        assertEquals(true, harness.direct.readings.last().lowerBound)
    }

    @Test
    fun `a first byte that leaves fewer than three whole windows of the URL's life measures nothing`() = runTest {
        val harness = Harness(this)
        // First byte 7.8 s in: 1.2 s left, two whole windows.
        harness.directAnswer = { read -> delay(7_700); read(harness.directBody.response()) }
        assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertNull(harness.scheduler.directLeg.value, "a leg that had a path is not an unavailable one")
        assertEquals(listOf("report regular"), harness.events.filter { it.startsWith("report") })
        assertTrue(harness.direct.readings.none { it.transport == Reading.Transport.DIRECT })

        // First byte 7.4 s in: 1.6 s left, three whole windows: the ramp-up and two counted.
        harness.directAnswer = { read -> delay(7_300); read(harness.directBody.response()) }
        harness.scheduler.runNow()
        assertIs<DirectLegOutcome.Measured>(harness.scheduler.directLeg.value)
        assertEquals(7_400 + 1_500, harness.directEndedAt)
        assertEquals("record DIRECT MANUAL", harness.events.last())
    }

    @Test
    fun `a body cut mid-read after some data is a measured lower bound`() = runTest {
        val harness = Harness(this)
        harness.directBody = Body(this, protocol = ProbeHttpProtocol.H1, receipt = "direct-receipt", cutAfterMs = 4_000)
        assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        val sent = harness.server.reports.last()
        assertEquals("direct-receipt", sent.connectionReceipt)
        assertEquals(true, sent.lowerBound)
        assertEquals(80_000, sent.kbps)
        assertEquals(Reading.Transport.DIRECT, harness.direct.readings.last().transport)
        assertTrue(harness.direct.readings.last().lowerBound)
        assertIs<DirectLegOutcome.Measured>(harness.scheduler.directLeg.value)
    }

    @Test
    fun `a body cut before any data is a failure`() = runTest {
        val harness = Harness(this)
        harness.directBody = Body(this, protocol = ProbeHttpProtocol.H1, receipt = "direct-receipt", cutAfterMs = 0)
        assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertNull(harness.scheduler.directLeg.value, "a leg that had a path is not an unavailable one")
        assertEquals(listOf("report regular"), harness.events.filter { it.startsWith("report") })
        assertTrue(harness.direct.readings.none { it.transport == Reading.Transport.DIRECT })
        assertTrue(harness.logs.any { "direct leg failed" in it }, harness.logs.joinToString("\n"))
    }

    // A leg that had a path and brought nothing to keep

    @Test
    fun `a Direct leg that had a path and failed keeps the outcome and the reading from before it`() = runTest {
        val harness = Harness(this)
        harness.scheduler.runNow()
        val measured = assertIs<DirectLegOutcome.Measured>(harness.scheduler.directLeg.value)
        harness.events.clear()
        harness.directAnswer = { _ -> BandwidthProbeResult.NetworkError(java.io.IOException("reset")) }
        assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertEquals(measured, harness.scheduler.directLeg.value)
        assertNull(harness.dropped, "nothing says the path is missing")
        assertEquals(listOf("report regular"), harness.events.filter { it.startsWith("report") })
        assertEquals(listOf("record REGULAR MANUAL"), harness.events.filter { it.startsWith("record") })
    }

    @Test
    fun `after no path, a leg that has a path and fails takes the unavailable away and leaves the reading dropped`() = runTest {
        val harness = Harness(this)
        harness.scheduler.runNow()
        harness.direct.openings += DirectProbeOpening.Unavailable(ACCOUNT)
        harness.scheduler.runNow()
        assertEquals(DirectLegOutcome.Unavailable, harness.scheduler.directLeg.value)
        val dropped = assertNotNull(harness.dropped)

        harness.directAnswer = { _ -> BandwidthProbeResult.NetworkError(java.io.IOException("reset")) }
        harness.scheduler.runNow()
        assertNull(harness.scheduler.directLeg.value, "this leg had a path")
        assertEquals(dropped, harness.dropped)
    }

    @Test
    fun `a Direct result the server will not store is not kept, and the reading from before it stays`() = runTest {
        val harness = Harness(this)
        harness.scheduler.runNow()
        val measured = assertIs<DirectLegOutcome.Measured>(harness.scheduler.directLeg.value)
        harness.events.clear()
        harness.server.directReport = ProbeReport.REFUSED
        assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertEquals(measured, harness.scheduler.directLeg.value)
        assertEquals(listOf("record REGULAR MANUAL"), harness.events.filter { it.startsWith("record") })
        assertNull(harness.dropped)
        assertTrue(harness.logs.any { "report refused, not kept" in it }, harness.logs.joinToString("\n"))
    }

    // Readings the bundle gets

    @Test
    fun `a Test speed over the server's Local route reports to the server but is not a regular reading`() = runTest {
        val harness = Harness(this)
        // The coordinator runs no Direct leg on the Local route.
        harness.direct.runs = false
        harness.localRoute.value = LOCAL_ROUTE
        runCurrent()
        assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertEquals(listOf("runsDirectLeg", "regular download ACCURATE", "report regular"), harness.events)
        assertTrue(harness.direct.readings.isEmpty())

        // Another server's route is not this one's.
        harness.events.clear()
        harness.localRoute.value = LOCAL_ROUTE.copy(serverId = "server-2")
        runCurrent()
        harness.scheduler.runNow()
        assertEquals("record REGULAR MANUAL", harness.events.last())
    }

    @Test
    fun `an automatic test over the server's Local route reports to the server but is not a regular reading`() = runTest {
        val harness = Harness(this)
        harness.localRoute.value = LOCAL_ROUTE
        runCurrent()
        harness.scheduler.onForeground()
        advanceTimeBy(PROBE_START_DELAY_MS + 3_200)
        runCurrent()
        assertEquals(listOf("regular download QUICK", "report regular"), harness.events)
        assertTrue(harness.direct.readings.isEmpty())
    }

    @Test
    fun `whether a regular reading goes to the bundle follows the Local route the test measured over`() = runTest {
        val harness = Harness(this)
        harness.direct.runs = false
        // The route comes up while the report is in flight: the test measured the regular path.
        harness.server.duringReport = { harness.localRoute.value = LOCAL_ROUTE }
        assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertEquals("record REGULAR MANUAL", harness.events.last())
        runCurrent()

        // The route goes away while the report is in flight: the test measured the LAN.
        harness.events.clear()
        harness.server.duringReport = { harness.localRoute.value = null }
        assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertEquals(listOf("runsDirectLeg", "regular download ACCURATE", "report regular"), harness.events)
    }

    @Test
    fun `the Direct reading is recorded through the binding that opened the probe`() = runTest {
        val harness = Harness(this)
        val opener = binding()
        harness.direct.openings += DirectProbeOpening.Opened(DirectProbeUrl(PROBE_URL), opener, ACCOUNT)
        harness.scheduler.runNow()
        assertTrue(harness.direct.recordedThrough.single() === opener)
    }

    // What the Direct row is cleared by

    @Test
    fun `a profile switch after a test clears the Direct outcome`() = runTest {
        val harness = Harness(this)
        harness.scheduler.runNow()
        assertIs<DirectLegOutcome.Measured>(harness.scheduler.directLeg.value)
        harness.profileSwitches.emit(Unit)
        runCurrent()
        assertNull(harness.scheduler.directLeg.value)
    }

    @Test
    fun `a profile switch during the Direct leg keeps nothing of it`() = runTest {
        val harness = Harness(this)
        val test = async { harness.scheduler.runNow() }
        // The regular leg ends 8.1 s in; the Direct one is reading by 10 s.
        advanceTimeBy(10_000)
        assertTrue("direct download" in harness.events)
        harness.profileSwitches.emit(Unit)
        runCurrent()
        test.await()
        advanceTimeBy(20_000)
        runCurrent()
        assertNull(harness.scheduler.directLeg.value)
        assertTrue("report direct" !in harness.events && "record DIRECT MANUAL" !in harness.events, harness.events.toString())
    }

    @Test
    fun `a network change clears the Direct outcome`() = runTest {
        val harness = Harness(this)
        harness.direct.openings += DirectProbeOpening.Unavailable(ACCOUNT)
        harness.scheduler.runNow()
        assertEquals(DirectLegOutcome.Unavailable, harness.scheduler.directLeg.value)
        harness.network.state.value = WIFI.copy(networkId = 2)
        runCurrent()
        assertNull(harness.scheduler.directLeg.value)
    }

    // A 429, and a cancelled leg

    @Test
    fun `a 429 on the Direct leg leaves its outcome alone, gives the wait, holds automatic tests and reports nothing`() = runTest {
        val harness = Harness(this)
        harness.directAnswer = { read -> read(BandwidthProbeResponseV2.RateLimited(600)) }
        val outcome = assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertEquals(600, outcome.retryAfterSeconds)
        assertNull(harness.scheduler.directLeg.value)
        assertNull(harness.dropped)
        assertEquals(listOf("report regular"), harness.events.filter { it.startsWith("report") })
        assertTrue(harness.direct.readings.none { it.transport == Reading.Transport.DIRECT })

        harness.events.clear()
        harness.scheduler.onForeground()
        advanceTimeBy(PROBE_START_DELAY_MS + 3_200)
        runCurrent()
        assertTrue(harness.events.none { it.startsWith("regular download") }, harness.events.toString())

        // The same test without the 429 lets the automatic test run.
        val control = Harness(this)
        control.scheduler.runNow()
        control.events.clear()
        control.scheduler.onForeground()
        advanceTimeBy(PROBE_START_DELAY_MS + 3_200)
        runCurrent()
        assertEquals("regular download QUICK", control.events.firstOrNull())
    }

    @Test
    fun `a 429 on the Direct leg after a measured one keeps that one, and sends and records nothing`() = runTest {
        val harness = Harness(this)
        harness.scheduler.runNow()
        val measured = assertIs<DirectLegOutcome.Measured>(harness.scheduler.directLeg.value)
        harness.events.clear()
        harness.directAnswer = { read -> read(BandwidthProbeResponseV2.RateLimited(30)) }
        val outcome = assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertEquals(30, outcome.retryAfterSeconds)
        assertEquals(measured, harness.scheduler.directLeg.value)
        assertEquals(listOf("report regular"), harness.events.filter { it.startsWith("report") })
        assertEquals(listOf("record REGULAR MANUAL"), harness.events.filter { it.startsWith("record") })
        assertNull(harness.dropped)
    }

    @Test
    fun `measured, no path, then a 429 - the leg stays unavailable and the first reading stays dropped`() = runTest {
        val harness = Harness(this)
        harness.scheduler.runNow()
        val firstStarted = assertIs<DirectLegOutcome.Measured>(harness.scheduler.directLeg.value).startedUnixMs
        harness.direct.openings += DirectProbeOpening.Unavailable(ACCOUNT)
        harness.scheduler.runNow()
        assertEquals(DirectLegOutcome.Unavailable, harness.scheduler.directLeg.value)
        val dropped = assertNotNull(harness.dropped)
        assertTrue(dropped > firstStarted)

        harness.directAnswer = { read -> read(BandwidthProbeResponseV2.RateLimited(30)) }
        harness.scheduler.runNow()
        assertEquals(DirectLegOutcome.Unavailable, harness.scheduler.directLeg.value)
        assertEquals(dropped, harness.dropped)

        // A network change forgets the leg, not that the reading before it was dropped.
        harness.network.state.value = WIFI.copy(networkId = 2)
        runCurrent()
        assertNull(harness.scheduler.directLeg.value)
        assertEquals(dropped, harness.dropped)
        // Another profile of the same account has the same client and the same readings.
        harness.profileSwitches.emit(Unit)
        runCurrent()
        assertEquals(dropped, harness.dropped)
        // Another account has a client of its own, with nothing dropped; back on the first, the drop still holds.
        harness.direct.key = "account-2"
        assertNull(harness.dropped)
        harness.direct.key = "account-1"
        assertEquals(dropped, harness.dropped)
    }

    @Test
    fun `a leg's result belongs to the client that opened its probe`() = runTest {
        val harness = Harness(this)
        harness.direct.openings += DirectProbeOpening.Unavailable(ACCOUNT)
        // Another account's client serves by the time the opening is answered.
        harness.direct.onOpen = { harness.direct.key = "account-2" }
        harness.scheduler.runNow()
        assertNotNull(harness.scheduler.directDropped.value[ACCOUNT], "the leg was the first account's")
        assertNull(harness.scheduler.directDropped.value["account-2"])
    }

    @Test
    fun `a measured reading stands through a clock set back since a leg that found no path`() = runTest {
        var wall = WALL
        val harness = Harness(this, wallClock = { wall })
        harness.direct.openings += DirectProbeOpening.Unavailable(ACCOUNT)
        harness.scheduler.runNow()
        val dropped = assertNotNull(harness.dropped)

        wall = WALL - 3_600_000
        harness.scheduler.runNow()
        val measured = assertIs<DirectLegOutcome.Measured>(harness.scheduler.directLeg.value)
        assertTrue(measured.startedUnixMs < dropped, "the clock went back")
        // The reading began before the drop by the clock: it is the one kept from it.
        assertEquals(DirectDrop(dropped, keptStartedUnixMs = measured.startedUnixMs), harness.drop)
        assertFalse(assertNotNull(harness.drop).drops(measured.startedUnixMs))
        // And still after the leg is forgotten on another network.
        harness.network.state.value = WIFI.copy(networkId = 2)
        runCurrent()
        assertNull(harness.scheduler.directLeg.value)
        assertEquals(DirectDrop(dropped, keptStartedUnixMs = measured.startedUnixMs), harness.drop)
    }

    @Test
    fun `a leg without a protocol after a clock set back leaves older readings dropped and publishes none`() = runTest {
        var wall = WALL
        val harness = Harness(this, wallClock = { wall })
        harness.direct.openings += DirectProbeOpening.Unavailable(ACCOUNT)
        harness.scheduler.runNow()
        val dropped = assertNotNull(harness.dropped)
        // The bundle still holds a reading from just before that leg.
        val olderStarted = dropped - 100

        // The clock goes back an hour, and the next leg measures but its reading never reaches the bundle.
        wall = WALL - 3_600_000
        harness.directBody = Body(this, protocol = null, receipt = "direct-receipt")
        harness.scheduler.runNow()
        assertEquals("direct-receipt", harness.server.reports.last().connectionReceipt)
        assertNull(harness.scheduler.directLeg.value, "a path was found but no reading was recorded")
        assertTrue(harness.direct.readings.none { it.transport == Reading.Transport.DIRECT }, "nothing was recorded")
        assertEquals(DirectDrop(dropped), harness.drop, "the drop did not move back or keep an unrecorded reading")
        assertTrue(assertNotNull(harness.drop).drops(olderStarted))
    }

    @Test
    fun `a second leg that finds no path after a clock set back leaves the drop where it was`() = runTest {
        var wall = WALL
        val harness = Harness(this, wallClock = { wall })
        harness.direct.openings += DirectProbeOpening.Unavailable(ACCOUNT)
        harness.scheduler.runNow()
        val dropped = assertNotNull(harness.dropped)

        // The bundle still holds a reading from just before that leg; the clock goes back past it.
        wall = WALL - 3_600_000
        harness.direct.openings += DirectProbeOpening.Unavailable(ACCOUNT)
        harness.scheduler.runNow()
        assertEquals(dropped, harness.dropped)
        assertTrue(assertNotNull(harness.drop).drops(dropped - 100))
    }

    @Test
    fun `a leg that finds no path drops the reading measured since the last one, whatever the clock says`() = runTest {
        var wall = WALL
        val harness = Harness(this, wallClock = { wall })
        harness.direct.openings += DirectProbeOpening.Unavailable(ACCOUNT)
        harness.scheduler.runNow()
        wall = WALL + 60_000
        harness.scheduler.runNow()
        val measured = assertIs<DirectLegOutcome.Measured>(harness.scheduler.directLeg.value)
        assertTrue(measured.startedUnixMs > assertNotNull(harness.dropped), "measured after the drop, by the clock too")

        // The clock goes back to before both, and a leg finds no path.
        wall = WALL - 3_600_000
        harness.direct.openings += DirectProbeOpening.Unavailable(ACCOUNT)
        harness.scheduler.runNow()
        assertTrue(assertNotNull(harness.drop).drops(measured.startedUnixMs))
    }

    @Test
    fun `a leg that finds no path drops the reading its client holds, also one the clock dates later`() = runTest {
        val harness = Harness(this)
        // Nothing was dropped before, and the client holds a reading from before the clock was set back.
        val held = WALL + 3_600_000
        harness.direct.openings += DirectProbeOpening.Unavailable(ACCOUNT, heldStartedUnixMs = held)
        harness.scheduler.runNow()
        assertTrue(assertNotNull(harness.drop).drops(held))
    }

    @Test
    fun `no path with the client's reading unread drops every reading until a later leg's is kept`() = runTest {
        var wall = WALL
        val harness = Harness(this, wallClock = { wall })
        // The client may hold a reading the clock dates later, and what it holds could not be read.
        harness.direct.openings += DirectProbeOpening.Unavailable(ACCOUNT, heldUnread = true)
        harness.scheduler.runNow()
        val drop = assertNotNull(harness.drop)
        assertTrue(drop.drops(WALL + 3_600_000) && drop.drops(WALL - 1))

        wall = WALL + 60_000
        harness.scheduler.runNow()
        val measured = assertIs<DirectLegOutcome.Measured>(harness.scheduler.directLeg.value)
        val after = assertNotNull(harness.drop)
        assertFalse(after.drops(measured.startedUnixMs), "the leg's own reading is kept")
        assertTrue(after.drops(WALL + 3_600_000), "the unread one stays dropped")
    }

    @Test
    fun `no path answered after the network changed is not that network's answer and drops nothing`() = runTest {
        val harness = Harness(this)
        harness.scheduler.runNow()
        assertIs<DirectLegOutcome.Measured>(harness.scheduler.directLeg.value)
        harness.direct.openings += DirectProbeOpening.Unavailable(ACCOUNT)
        // The network changes while the probe is being opened.
        harness.direct.onOpen = { harness.network.state.value = WIFI.copy(networkId = 2) }
        harness.scheduler.runNow()
        runCurrent()
        assertNull(harness.drop)
        assertNull(harness.scheduler.directLeg.value, "the change forgot the leg, and the old test left none")
    }

    @Test
    fun `an accepted reading that returns after a newer no-path result stays dropped even when the cutoff repeats`() = runTest {
        var wall = WALL
        val harness = Harness(this, wallClock = { wall })
        harness.direct.openings += DirectProbeOpening.Unavailable(ACCOUNT)
        harness.scheduler.runNow()
        val cutoff = assertNotNull(harness.dropped)

        wall -= 3_600_000
        val accepted = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        harness.direct.afterTakingDirect = {
            accepted.complete(Unit)
            finish.await()
        }
        val first = async { harness.scheduler.runNow() }
        accepted.await()
        val held = harness.direct.readings.single { it.transport == Reading.Transport.DIRECT }
        try {
            harness.network.state.value = WIFI.copy(networkId = 2)
            runCurrent()
            harness.direct.openings += DirectProbeOpening.Unavailable(ACCOUNT, heldStartedUnixMs = held.startedUnixMs)
            harness.scheduler.runNow()
            assertEquals(DirectLegOutcome.Unavailable, harness.scheduler.directLeg.value)
            assertEquals(cutoff, harness.dropped, "the clock moved back, so the cutoff did not advance")
        } finally {
            finish.complete(Unit)
        }
        assertEquals(ProbeOutcome.Interrupted, first.await())
        assertTrue(assertNotNull(harness.drop).drops(held.startedUnixMs))

        // A new test after the drop can still keep a reading under that same cutoff.
        wall += 30_000
        harness.scheduler.runNow()
        val fresh = assertIs<DirectLegOutcome.Measured>(harness.scheduler.directLeg.value)
        assertEquals(fresh.startedUnixMs, harness.drop?.keptStartedUnixMs)
        assertTrue(assertNotNull(harness.drop).drops(held.startedUnixMs))
    }

    @Test
    fun `a leg cut short as its client takes the reading still keeps that reading from the drop`() = runTest {
        var wall = WALL
        val harness = Harness(this, wallClock = { wall })
        harness.direct.openings += DirectProbeOpening.Unavailable(ACCOUNT)
        harness.scheduler.runNow()
        wall = WALL - 3_600_000
        // Playback starts while the client is taking the reading: the test is cut short there.
        harness.direct.afterTakingDirect = {
            harness.mediaActive.value = true
            delay(1)
        }
        harness.scheduler.runNow()
        runCurrent()
        val taken = harness.direct.readings.last { it.transport == Reading.Transport.DIRECT }
        assertEquals(taken.startedUnixMs, harness.drop?.keptStartedUnixMs)
        assertEquals(DirectLegOutcome.Unavailable, harness.scheduler.directLeg.value, "cut short: the outcome is what it was")
    }

    @Test
    fun `a leg cut short by a network change as its client takes the reading leaves no outcome on the new network`() = runTest {
        val harness = Harness(this)
        // The change is taken in, and the test cancelled, while the client is still taking the reading.
        harness.direct.afterTakingDirect = {
            harness.network.state.value = WIFI.copy(networkId = 2)
            delay(1)
        }
        harness.scheduler.runNow()
        runCurrent()
        assertTrue(harness.direct.readings.any { it.transport == Reading.Transport.DIRECT }, "the client took the reading")
        assertNull(harness.scheduler.directLeg.value)
    }

    @Test
    fun `a leg cut short by a profile switch or a server change as its client takes the reading leaves no outcome`() = runTest {
        val cuts = listOf<suspend (Harness) -> Unit>({ it.profileSwitches.emit(Unit) }, { it.activeServer.value = "server-2" })
        for (cut in cuts) {
            val harness = Harness(this)
            harness.direct.afterTakingDirect = {
                cut(harness)
                delay(1)
            }
            harness.scheduler.runNow()
            runCurrent()
            assertTrue(harness.direct.readings.any { it.transport == Reading.Transport.DIRECT }, "the client took the reading")
            assertNull(harness.scheduler.directLeg.value)
        }
    }

    @Test
    fun `no path answered after the server changed drops nothing either`() = runTest {
        val harness = Harness(this)
        harness.direct.openings += DirectProbeOpening.Unavailable(ACCOUNT)
        harness.direct.onOpen = { harness.activeServer.value = "server-2" }
        harness.scheduler.runNow()
        runCurrent()
        assertNull(harness.drop)
        assertNull(harness.scheduler.directLeg.value)
    }

    @Test
    fun `a leg whose reading its client refused keeps the previous measurement and its timestamp`() = runTest {
        var wall = WALL
        val harness = Harness(this, wallClock = { wall })
        harness.direct.openings += DirectProbeOpening.Unavailable(ACCOUNT)
        harness.scheduler.runNow()
        wall = WALL - 3_600_000
        harness.scheduler.runNow()
        val first = assertIs<DirectLegOutcome.Measured>(harness.scheduler.directLeg.value)
        assertEquals(first.startedUnixMs, harness.drop?.keptStartedUnixMs)

        // The next leg measures, and the client is gone or refuses the reading: the first one's still stands.
        wall += 30_000
        harness.direct.takesDirect = false
        harness.server.reports.clear()
        harness.scheduler.runNow()
        assertEquals("direct-receipt", harness.server.reports.last().connectionReceipt)
        assertEquals(first, harness.scheduler.directLeg.value)
        assertEquals(first.startedUnixMs, harness.drop?.keptStartedUnixMs)
    }

    @Test
    fun `a probe not opened for a reason other than no path leaves the leg as it was`() = runTest {
        val harness = Harness(this)
        harness.scheduler.runNow()
        val measured = assertIs<DirectLegOutcome.Measured>(harness.scheduler.directLeg.value)
        harness.direct.openings += DirectProbeOpening.Failed
        harness.scheduler.runNow()
        assertEquals(measured, harness.scheduler.directLeg.value)
        assertNull(harness.dropped)

        harness.direct.openings += DirectProbeOpening.Unavailable(ACCOUNT)
        harness.scheduler.runNow()
        val dropped = assertNotNull(harness.dropped)
        harness.direct.openings += DirectProbeOpening.Failed
        harness.scheduler.runNow()
        assertEquals(DirectLegOutcome.Unavailable, harness.scheduler.directLeg.value, "nothing was learned of the path")
        assertEquals(dropped, harness.dropped)
    }

    @Test
    fun `while a Direct leg runs, and after one cut short, its outcome is what it was before`() = runTest {
        val harness = Harness(this)
        // From "unavailable": a leg that then has a path changes nothing until it ends.
        harness.direct.openings += DirectProbeOpening.Unavailable(ACCOUNT)
        harness.scheduler.runNow()
        assertEquals(DirectLegOutcome.Unavailable, harness.scheduler.directLeg.value)
        val dropped = assertNotNull(harness.dropped)
        harness.events.clear()

        val test = async { harness.scheduler.runNow() }
        advanceTimeBy(10_000)
        assertTrue("direct download" in harness.events)
        assertEquals(DirectLegOutcome.Unavailable, harness.scheduler.directLeg.value, "still running")
        harness.mediaActive.value = true
        runCurrent()
        assertIs<ProbeOutcome.Measured>(test.await())
        assertEquals(DirectLegOutcome.Unavailable, harness.scheduler.directLeg.value, "cut short")
        assertEquals(dropped, harness.dropped)
        assertEquals(listOf("report regular"), harness.events.filter { it.startsWith("report") })
        assertTrue(harness.events.none { it == "record DIRECT MANUAL" })

        // From a reading: the same.
        harness.mediaActive.value = false
        runCurrent()
        harness.scheduler.runNow()
        val measured = assertIs<DirectLegOutcome.Measured>(harness.scheduler.directLeg.value)
        harness.events.clear()
        val second = async { harness.scheduler.runNow() }
        advanceTimeBy(10_000)
        assertEquals(measured, harness.scheduler.directLeg.value, "still running")
        harness.mediaActive.value = true
        runCurrent()
        second.await()
        assertEquals(measured, harness.scheduler.directLeg.value, "cut short")
        assertTrue(harness.events.none { it == "record DIRECT MANUAL" || it == "report direct" })
    }

    @Test
    fun `a stop during the regular report prevents the pending Direct download`() = runTest {
        for (background in listOf(false, true)) {
            val harness = Harness(this)
            harness.server.duringReport = {
                if (background) harness.scheduler.onBackground() else harness.scheduler.playbackStarting()
                // The report is still pending when the scheduler handles playbackStarting.
                delay(1)
            }

            assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
            assertFalse("openProbe" in harness.events)
            assertEquals(listOf("report regular"), harness.events.filter { it.startsWith("report") })
            assertEquals(listOf(Reading.Transport.REGULAR), harness.direct.readings.map { it.transport })
            assertNull(harness.scheduler.directLeg.value)
        }
    }

    @Test
    fun `media starting during the Direct leg keeps the regular result and half-reports nothing, and the next test runs`() = runTest {
        val harness = Harness(this)
        val test = async { harness.scheduler.runNow() }
        advanceTimeBy(10_000)
        assertTrue("direct download" in harness.events)
        harness.mediaActive.value = true
        runCurrent()
        assertIs<ProbeOutcome.Measured>(test.await())
        assertEquals(listOf("report regular"), harness.events.filter { it.startsWith("report") })
        assertEquals(listOf(Reading.Transport.REGULAR), harness.direct.readings.map { it.transport })
        assertNull(harness.scheduler.directLeg.value)

        harness.mediaActive.value = false
        runCurrent()
        harness.events.clear()
        assertIs<ProbeOutcome.Measured>(harness.scheduler.runNow())
        assertEquals("record DIRECT MANUAL", harness.events.last())
        assertIs<DirectLegOutcome.Measured>(harness.scheduler.directLeg.value)
    }

    private companion object {
        const val WALL = 1_760_000_000_000L

        /** An automatic comparison: the start delay, then two quick tests of 3 s from a first byte at 100 ms. */
        const val COMPARISON_MS = PROBE_START_DELAY_MS + 2 * 3_100L

        /** The key of the client that serves the tests, its account's. */
        const val ACCOUNT = "account-1"
        const val PROBE_URL = "http://127.0.0.1:41234/probe/secret-token"
        val WIFI = PlaybackNetworkSnapshot(connected = true, validated = true, transport = "wifi", networkId = 1)
        val LOCAL_ROUTE = LocalRoute("server-1", HttpOrigin("https", "silo.example", 443), HttpOrigin("https", "192.168.1.20", 443), generation = 1)

        /** A binding to a client no test calls: the scheduler only hands it back. */
        fun binding() = DirectBinding(
            Proxy.newProxyInstance(DirectClient::class.java.classLoader, arrayOf(DirectClient::class.java)) { _, _, _ ->
                error("not called")
            } as DirectClient,
            generation = 0,
        ) { true }

        val TARGET = BandwidthProbeTarget(
            url = "https://silo.example/probe",
            scope = AuthScopeSnapshot("server-1", "profile-1", "https://silo.example", null),
        )
    }
}

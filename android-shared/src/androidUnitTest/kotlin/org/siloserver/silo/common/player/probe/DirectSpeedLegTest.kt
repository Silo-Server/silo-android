package org.siloserver.silo.common.player.probe

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.direct.Reading
import org.siloserver.silo.common.direct.DirectProbeOpening
import org.siloserver.silo.common.direct.DirectProbeUrl
import org.siloserver.silo.common.direct.DirectSpeedComparison
import org.siloserver.silo.common.player.PlaybackNetworkEvidenceProvider
import org.siloserver.silo.common.player.PlaybackNetworkSnapshot
import org.siloserver.silo.domain.player.SpeedTestMode
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.apiv2.BandwidthProbeResponseV2
import org.siloserver.silo.network.apiv2.PlaybackBandwidthProbeResultV2
import org.siloserver.silo.network.apiv2.ProbeHttpProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Silo Direct leg of **Test speed** and the readings each test hands the bundle. */
class DirectSpeedLegTest {
    private class Network : PlaybackNetworkEvidenceProvider {
        val state = MutableStateFlow(WIFI)
        override fun snapshot(): PlaybackNetworkSnapshot = state.value
        override val updates: Flow<PlaybackNetworkSnapshot> get() = state
    }

    /** One body: 1 MB every 100 ms (80 Mbps), ending after [endAfterMs] when given, on [protocol]. */
    private class Body(val test: TestScope, val protocol: ProbeHttpProtocol? = ProbeHttpProtocol.H2, val receipt: String? = null, val endAfterMs: Long? = null) {
        var endedAtMs: Long? = null
        fun response(): BandwidthProbeResponseV2 {
            val start = test.currentTime
            return BandwidthProbeResponseV2.Body(connectionReceipt = receipt, protocol = protocol) {
                delay(100)
                if (endAfterMs != null && test.currentTime - start > endAfterMs) -1 else 1_000_000
            }
        }
    }

    private class Server(val test: TestScope, val events: MutableList<String>) : BandwidthProbeServer {
        var body = Body(test)
        val modes = mutableListOf<SpeedTestMode>()
        val reports = mutableListOf<PlaybackBandwidthProbeResultV2>()
        var regularEndedAt = 0L
        override suspend fun target() = BandwidthProbeTargetLookup.Found(TARGET)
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
            events += "report " + if (result.connectionReceipt == "direct-receipt") "direct" else "regular"
            return ProbeReport.STORED
        }
        override suspend fun storedReading(target: BandwidthProbeTarget) = StoredReadingLookup.Found(null, null)
    }

    private class Direct(val events: MutableList<String>) : DirectSpeedTests {
        var runs = true
        val openings = ArrayDeque<DirectProbeOpening>()
        val readings = mutableListOf<Reading>()
        val probeSizes = mutableListOf<Long>()
        override suspend fun runsDirectLeg(scope: AuthScopeSnapshot): Boolean {
            events += "runsDirectLeg"
            return runs
        }
        override suspend fun openProbe(scope: AuthScopeSnapshot, sizeBytes: Long): DirectProbeOpening {
            events += "openProbe"
            probeSizes += sizeBytes
            return openings.removeFirstOrNull() ?: DirectProbeOpening.Opened(DirectProbeUrl(PROBE_URL))
        }
        override suspend fun record(scope: AuthScopeSnapshot, reading: Reading) {
            events += "record ${reading.transport} ${reading.source}"
            readings += reading
        }
        override fun comparison(): DirectSpeedComparison? = null
    }

    private class Harness(val test: TestScope) {
        val events = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val server = Server(test, events)
        val direct = Direct(events)
        var directBody = Body(test, protocol = ProbeHttpProtocol.H1, receipt = "direct-receipt")
        var directAnswer: (suspend (suspend (BandwidthProbeResponseV2) -> BandwidthProbeResult) -> BandwidthProbeResult)? = null
        var directEndedAt = 0L
        val scheduler = BandwidthProbeScheduler(
            server = server,
            network = Network(),
            mediaActive = MutableStateFlow(false),
            activeServer = MutableStateFlow("server-1"),
            scope = test.backgroundScope,
            probe = BandwidthProbe(clock = { test.currentTime }),
            direct = direct,
            directDownload = DirectProbeDownload { probe, read ->
                events += "direct download"
                assertEquals(PROBE_URL, probe.url)
                val started = test.currentTime
                (directAnswer?.invoke(read) ?: read(directBody.response())).also { directEndedAt = test.currentTime - started }
            },
            elapsedClock = { test.currentTime },
            wallClock = { WALL + test.currentTime },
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
        harness.direct.openings += DirectProbeOpening.Unavailable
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
    fun `the automatic test records its reading and asks the bundle nothing that wakes the engine`() = runTest {
        val harness = Harness(this)
        harness.scheduler.onForeground()
        advanceTimeBy(PROBE_START_DELAY_MS + 3_200)
        runCurrent()
        assertEquals(listOf("regular download QUICK", "report regular", "record REGULAR QUICK"), harness.events)
        assertEquals(Reading.Source.QUICK, harness.direct.readings.single().source)
    }

    @Test
    fun `the probe URL is in no log line`() = runTest {
        val harness = Harness(this)
        harness.scheduler.runNow()
        harness.directAnswer = { _ -> BandwidthProbeResult.NetworkError(java.io.IOException("unexpected end of stream on $PROBE_URL")) }
        harness.scheduler.runNow()
        assertEquals(DirectLegOutcome.Unavailable, harness.scheduler.directLeg.value)
        assertTrue(harness.logs.any { "direct leg" in it })
        assertTrue(harness.logs.none { "secret-token" in it }, harness.logs.joinToString("\n"))
    }

    private companion object {
        const val WALL = 1_760_000_000_000L
        const val PROBE_URL = "http://127.0.0.1:41234/probe/secret-token"
        val WIFI = PlaybackNetworkSnapshot(connected = true, validated = true, transport = "wifi", networkId = 1)
        val TARGET = BandwidthProbeTarget(
            url = "https://silo.example/probe",
            scope = AuthScopeSnapshot("server-1", "profile-1", "https://silo.example", null),
        )
    }
}

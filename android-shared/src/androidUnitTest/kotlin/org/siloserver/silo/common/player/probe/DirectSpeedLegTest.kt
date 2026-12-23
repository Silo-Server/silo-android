package org.siloserver.silo.common.player.probe

import java.lang.reflect.Proxy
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
     * One body: [chunk] bytes every 100 ms (80 Mbps by default), ending after [endAfterMs] when
     * given, on [protocol].
     */
    private class Body(
        val test: TestScope,
        val protocol: ProbeHttpProtocol = ProbeHttpProtocol.H2,
        val receipt: String? = null,
        val endAfterMs: Long? = null,
        val chunk: Int = 1_000_000,
    ) {
        fun response(): BandwidthProbeResponseV2 {
            val start = test.currentTime
            return BandwidthProbeResponseV2.Body(connectionReceipt = receipt, protocol = protocol) {
                delay(100)
                val elapsed = test.currentTime - start
                if (endAfterMs != null && elapsed > endAfterMs) -1 else chunk
            }
        }
    }

    private class Server(test: TestScope, val events: MutableList<String>) : BandwidthProbeServer {
        var body = Body(test)
        val reports = mutableListOf<PlaybackBandwidthProbeResultV2>()
        var target = TARGET
        override suspend fun target() = BandwidthProbeTargetLookup.Found(target)
        override suspend fun download(
            target: BandwidthProbeTarget,
            mode: SpeedTestMode,
            read: suspend (BandwidthProbeResponseV2) -> BandwidthProbeResult,
        ): BandwidthProbeResult {
            events += "regular download $mode"
            return read(body.response())
        }
        override suspend fun report(target: BandwidthProbeTarget, result: PlaybackBandwidthProbeResultV2): ProbeReport {
            reports += result
            events += "report " + if (result.connectionReceipt == "direct-receipt") "direct" else "regular"
            return ProbeReport.STORED
        }
        var stored = StoredReadingLookup.Found(null, null)
        override suspend fun storedReading(target: BandwidthProbeTarget) = stored
    }

    private class Direct(val events: MutableList<String>) : DirectSpeedTests {
        val readings = mutableListOf<Reading>()
        val probeSizes = mutableListOf<Long>()
        override suspend fun runsDirectLeg(scope: AuthScopeSnapshot): Boolean {
            events += "runsDirectLeg"
            return true
        }
        /** Nothing compared the two paths on the network in use lately. */
        var lacksComparison = false
        val comparisons = mutableListOf<Pair<String, DirectRouteComparison>>()
        override fun lacksRouteComparison(scope: AuthScopeSnapshot, network: String) = lacksComparison
        override suspend fun hasDirectPath(scope: AuthScopeSnapshot, waits: Boolean) = true
        override fun recordRouteComparison(scope: AuthScopeSnapshot, network: String, comparison: DirectRouteComparison) {
            comparisons += network to comparison
        }
        override suspend fun openProbe(scope: AuthScopeSnapshot, sizeBytes: Long): DirectProbeOpening {
            events += "openProbe"
            probeSizes += sizeBytes
            return DirectProbeOpening.Opened(DirectProbeUrl(PROBE_URL), binding(), ACCOUNT)
        }
        override suspend fun record(scope: AuthScopeSnapshot, reading: Reading) {
            events += "record ${reading.transport} ${reading.source}"
            readings += reading
        }
        override suspend fun recordDirect(binding: DirectBinding, reading: Reading): Boolean {
            record(TARGET.scope, reading)
            return true
        }
        override fun comparison(): DirectSpeedComparison? = null
        override fun clientKey(): String? = ACCOUNT
    }

    private class Harness(test: TestScope) {
        val network = Network()
        val localRoute = MutableStateFlow<LocalRoute?>(null)
        val profileSwitches = MutableSharedFlow<Unit>()
        val events = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val server = Server(test, events)
        val direct = Direct(events)
        var directBody = Body(test, protocol = ProbeHttpProtocol.H1, receipt = "direct-receipt")
        var directAnswer: (suspend (suspend (BandwidthProbeResponseV2) -> BandwidthProbeResult) -> BandwidthProbeResult)? = null
        val mediaActive = MutableStateFlow(false)
        val scheduler = BandwidthProbeScheduler(
            server = server,
            network = network,
            mediaActive = mediaActive,
            activeServer = MutableStateFlow("server-1"),
            scope = test.backgroundScope,
            profileSwitches = profileSwitches,
            localRoute = localRoute,
            probe = BandwidthProbe(clock = { test.currentTime }),
            direct = direct,
            directDownload = DirectProbeDownload { probe, read ->
                events += "direct download"
                assertEquals(PROBE_URL, probe.url)
                directAnswer?.invoke(read) ?: read(directBody.response())
            },
            elapsedClock = { test.currentTime },
            wallClock = { WALL + test.currentTime },
            log = { logs += it },
        ).also { it.observe() }
    }

    /** A harness whose server holds a reading that proves the link, on a network where nothing compared the paths. */
    private fun TestScope.uncompared() = Harness(this).also {
        it.direct.lacksComparison = true
        it.server.stored = StoredReadingLookup.Found(BandwidthEstimate(300_000, "wifi", WALL), null)
    }

    /** Silo comes to the foreground, and an automatic comparison has time to run. */
    private fun TestScope.foreground(harness: Harness) {
        harness.scheduler.onForeground()
        advanceTimeBy(COMPARISON_MS)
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
    fun `the probe URL is in no log line`() = runTest {
        val harness = Harness(this)
        harness.scheduler.runNow()
        harness.directAnswer = { _ -> BandwidthProbeResult.NetworkError(java.io.IOException("unexpected end of stream on $PROBE_URL")) }
        harness.scheduler.runNow()
        assertTrue(harness.logs.any { "direct leg failed" in it })
        assertTrue(harness.logs.none { "secret-token" in it }, harness.logs.joinToString("\n"))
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

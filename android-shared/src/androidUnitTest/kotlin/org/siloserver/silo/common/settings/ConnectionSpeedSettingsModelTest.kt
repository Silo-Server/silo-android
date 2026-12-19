package org.siloserver.silo.common.settings

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import org.siloserver.silo.common.player.PlaybackNetworkEvidenceProvider
import org.siloserver.silo.common.player.PlaybackNetworkSnapshot
import org.siloserver.silo.common.player.probe.BandwidthProbeResult
import org.siloserver.silo.common.player.probe.BandwidthProbeScheduler
import org.siloserver.silo.common.player.probe.BandwidthProbeServer
import org.siloserver.silo.common.player.probe.BandwidthProbeTarget
import org.siloserver.silo.common.player.probe.BandwidthProbeTargetLookup
import org.siloserver.silo.common.player.probe.ProbeReport
import org.siloserver.silo.common.player.probe.StoredReadingLookup
import org.siloserver.silo.domain.player.SpeedTestMode
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.BandwidthProbeResponseV2
import org.siloserver.silo.network.apiv2.PlaybackBandwidthProbeResultV2
import org.siloserver.silo.network.apiv2.PlaybackV2Api
import org.siloserver.silo.repository.PlaybackConnectionRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.siloserver.direct.Reading
import java.lang.reflect.Proxy
import org.siloserver.silo.common.direct.DirectBinding
import org.siloserver.silo.common.direct.DirectClient
import org.siloserver.silo.common.direct.DirectProbeUrl
import org.siloserver.silo.common.player.probe.BandwidthProbe
import org.siloserver.silo.common.player.probe.DirectProbeDownload
import org.siloserver.silo.network.apiv2.ProbeHttpProtocol
import org.siloserver.silo.common.direct.DirectProbeOpening
import org.siloserver.silo.common.direct.DirectSpeedComparison
import org.siloserver.silo.common.direct.DirectSpeedReading
import org.siloserver.silo.common.player.probe.DirectSpeedTests
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionSpeedSettingsModelTest {
    /** The probe's server side: every download is refused with a `429`, unless [refused] is false. */
    private class ProbeServer : BandwidthProbeServer {
        var refused = true
        val reports = mutableListOf<PlaybackBandwidthProbeResultV2>()

        override suspend fun target() = BandwidthProbeTargetLookup.Found(BandwidthProbeTarget(PROBE_URL, SCOPE))

        override suspend fun download(
            target: BandwidthProbeTarget,
            mode: SpeedTestMode,
            read: suspend (BandwidthProbeResponseV2) -> BandwidthProbeResult,
        ): BandwidthProbeResult = read(if (refused) BandwidthProbeResponseV2.RateLimited(RETRY_AFTER_SECONDS) else body())

        override suspend fun report(target: BandwidthProbeTarget, result: PlaybackBandwidthProbeResultV2) =
            ProbeReport.STORED.also { reports += result }

        override suspend fun storedReading(target: BandwidthProbeTarget) = StoredReadingLookup.Found(null, null)
    }

    /**
     * The bundle as the speed test sees it: a Direct client whose direct
     * reading is [direct]. With [runsLeg], Test speed runs a Direct leg, whose
     * probe opens unless [noPath], and whose download is [directAnswer].
     */
    private class Bundle : DirectSpeedTests {
        var direct: DirectSpeedReading? = null
        var comparisons = 0
        var runsLeg = false
        var noPath = false
        var directAnswer: () -> BandwidthProbeResponseV2 = { body(receipt = "direct-receipt") }
        val directRecorded = mutableListOf<Reading>()
        override suspend fun runsDirectLeg(scope: AuthScopeSnapshot) = runsLeg
        override suspend fun openProbe(scope: AuthScopeSnapshot, sizeBytes: Long) = when {
            !runsLeg -> DirectProbeOpening.NoLeg
            noPath -> DirectProbeOpening.Unavailable(checkNotNull(key), direct?.startedUnixMs)
            else -> DirectProbeOpening.Opened(DirectProbeUrl("http://127.0.0.1:1/probe"), binding(), checkNotNull(key))
        }
        override suspend fun record(scope: AuthScopeSnapshot, reading: Reading) = Unit
        override suspend fun recordDirect(binding: DirectBinding, reading: Reading): Boolean {
            directRecorded += reading
            direct = DirectSpeedReading(reading.kbps, reading.lowerBound, reading.startedUnixMs, ageSeconds = 0)
            return true
        }
        override fun comparison() = DirectSpeedComparison(direct, null).also { comparisons++ }

        /** The account whose client serves. */
        var key: String? = "account-1"
        override fun clientKey(): String? = key
    }

    /** A dispatcher that runs nothing until the test runs it, in the order the test picks. */
    private class HeldDispatcher : CoroutineDispatcher() {
        val pending = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            pending += block
        }
    }

    private class Harness(val test: TestScope, bundleDispatcher: CoroutineDispatcher = StandardTestDispatcher(test.testScheduler)) {
        /** How each `GET /api/v2/playback/connection` answers, by its number from 1: the body. */
        var connection: suspend (read: Int) -> String = { "{\"connection\":\"local\"}" }
        private var reads = 0

        /** Whether the capabilities read fails, which fails the connection read. */
        var capabilitiesFail = false
        var failedCapabilityReads = 0
        val network = MutableStateFlow(WIFI)
        val bundle = Bundle()

        private val client = HttpClient(
            MockEngine(
                MockEngineConfig().apply {
                    dispatcher = StandardTestDispatcher(test.testScheduler)
                    addHandler { request ->
                        if (capabilitiesFail && request.url.encodedPath == "/api/v2/playback/capabilities") {
                            failedCapabilityReads++
                            return@addHandler respond("", HttpStatusCode.InternalServerError)
                        }
                        val body = when (request.url.encodedPath) {
                            "/api/v2/playback/capabilities" ->
                                """{"state":"available","allowed":true,"protocol_versions":[3],""" +
                                    """"features":["buffering_quality_v1","connection_speed_v1"],"bandwidth_probe_url":"$PROBE_URL"}"""
                            "/api/v2/playback/connection" -> connection(++reads)
                            else -> error("Unexpected request ${request.url}")
                        }
                        respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                    }
                },
            ),
        ) { install(ContentNegotiation) { json(SiloJson) } }

        private val tokens = object : TokenManager by TokenManagerImpl() {
            override suspend fun snapshotCurrentScope() = SCOPE
        }

        val server = ProbeServer()

        val model = ConnectionSpeedSettingsModel(
            probe = BandwidthProbeScheduler(
                server = server,
                network = object : PlaybackNetworkEvidenceProvider {
                    override fun snapshot() = network.value
                    override val updates: Flow<PlaybackNetworkSnapshot> get() = network
                },
                mediaActive = MutableStateFlow(false),
                activeServer = MutableStateFlow(SCOPE.serverId),
                scope = test.backgroundScope,
                elapsedClock = { test.testScheduler.currentTime },
                wallClock = { WALL + test.testScheduler.currentTime },
                probe = BandwidthProbe(clock = { test.testScheduler.currentTime }),
                direct = bundle,
                directDownload = DirectProbeDownload { _, read -> read(bundle.directAnswer()) },
            ),
            connection = PlaybackConnectionRepository(PlaybackV2Api(client, ApiV2Gate.Unrestricted), tokens),
            scope = test.backgroundScope,
            timeSource = test.testTimeSource,
            directClient = flowOf(true),
            bundleDispatcher = bundleDispatcher,
        )

        val learnedLimitKbps: Int? get() = model.settings.value?.connection?.learnedLimit?.kbps
        val message: ConnectionSpeedMessage? get() = model.state.value.message
        val direct: DirectSpeedRow? get() = model.state.value.direct

        /** Presses Test speed and waits, in test time, until it ends. */
        fun testSpeed() {
            model.testSpeed()
            test.runCurrent()
            while (model.state.value.testing) {
                test.advanceTimeBy(100)
                test.runCurrent()
            }
        }
    }

    @Test
    fun aSlowReadFromBeforeAResetDoesNotBringTheLimitBack() = runTest {
        val harness = Harness(this)
        val slow = CompletableDeferred<Unit>()
        harness.connection = { read ->
            if (read == 1) {
                // The page's read, answered after the Reset.
                slow.await()
                """{"connection":"local","learned_limit":{"kbps":20000}}"""
            } else {
                """{"connection":"local"}"""
            }
        }
        launch { harness.model.read() }
        runCurrent()

        // Reset's read answers first: the limit is gone.
        harness.model.read()
        assertNull(harness.learnedLimitKbps)

        slow.complete(Unit)
        runCurrent()
        assertNull(harness.learnedLimitKbps, "the older answer is dropped")
    }

    @Test
    fun tryAgainInCountsDownFromThe429NotFromTheReadThatFollows() = runTest {
        val harness = Harness(this)
        harness.connection = { delay(20_000); "{\"connection\":\"local\"}" }
        harness.model.testSpeed()
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(ConnectionSpeedMessage.TryAgainIn(RETRY_AFTER_SECONDS - 20), harness.message, "20 s spent reading")

        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(ConnectionSpeedMessage.TryAgainIn(RETRY_AFTER_SECONDS - 21), harness.message)
        advanceTimeBy(8_999)
        runCurrent()
        assertEquals(ConnectionSpeedMessage.TryAgainIn(1), harness.message)
        advanceTimeBy(1)
        runCurrent()
        assertNull(harness.message, "30 seconds after the 429")
    }

    @Test
    fun aWaitThatPassedDuringTheReadShowsNoMessage() = runTest {
        val harness = Harness(this)
        harness.connection = { delay(31_000); "{\"connection\":\"local\"}" }
        harness.model.testSpeed()
        advanceTimeBy(31_000)
        runCurrent()
        assertFalse(harness.model.state.value.testing)
        assertNull(harness.message)
    }

    @Test
    fun theDirectRowShowsTheReadingOfTheTestThatJustRanEvenWhenTheConnectionReadFails() = runTest {
        val harness = Harness(this)
        harness.bundle.direct = DirectSpeedReading(50_000, lowerBound = false, startedUnixMs = 1, ageSeconds = 600)
        harness.model.read()
        runCurrent()
        assertEquals(50_000, harness.model.state.value.direct?.reading?.kbps)

        harness.server.refused = false
        harness.bundle.runsLeg = true
        harness.bundle.directAnswer = { body(receipt = "direct-receipt", endAfterMs = 4_000) }
        harness.capabilitiesFail = true
        harness.testSpeed()

        assertFalse(harness.model.state.value.testing)
        assertEquals(1, harness.failedCapabilityReads)
        val taken = harness.bundle.directRecorded.single()
        assertEquals(80_000, taken.kbps)
        val row = assertNotNull(harness.direct?.reading)
        assertEquals(taken.kbps, row.kbps.toLong())
        assertTrue(row.lowerBound)
        assertEquals("wifi", row.transport)
    }

    @Test
    fun theBundleIsReadOnTheDispatcherTheModelWasGiven() = runTest {
        val held = HeldDispatcher()
        val harness = Harness(this, held)
        launch { harness.model.read() }
        runCurrent()
        assertEquals(0, harness.bundle.comparisons, "nothing read on the caller's dispatcher")
        assertTrue(held.pending.isNotEmpty())
        while (held.pending.isNotEmpty()) held.pending.removeFirst().run()
        runCurrent()
        assertTrue(harness.bundle.comparisons > 0)
    }

    @Test
    fun anOlderReadOfTheBundleThatReturnsLastDoesNotReplaceANewerOne() = runTest {
        val held = HeldDispatcher()
        val harness = Harness(this, held)
        runCurrent()
        // The read the page starts with.
        while (held.pending.isNotEmpty()) held.pending.removeFirst().run()
        runCurrent()

        launch { harness.model.read() }
        runCurrent()
        launch { harness.model.read() }
        runCurrent()
        assertEquals(2, held.pending.size, "both reads wait on the bundle")
        val (older, newer) = held.pending.toList()
        held.pending.clear()

        harness.bundle.direct = DirectSpeedReading(90_000, lowerBound = false, startedUnixMs = 2, ageSeconds = 0)
        newer.run()
        runCurrent()
        assertEquals(90_000, harness.model.state.value.direct?.reading?.kbps)

        harness.bundle.direct = DirectSpeedReading(50_000, lowerBound = false, startedUnixMs = 1, ageSeconds = 600)
        older.run()
        runCurrent()
        assertEquals(90_000, harness.model.state.value.direct?.reading?.kbps, "the older answer is dropped")
    }

    @Test
    fun theDirectRowIsHiddenOnAMeteredOrCellularNetwork() = runTest {
        val harness = Harness(this)
        harness.bundle.direct = DirectSpeedReading(50_000, lowerBound = false, startedUnixMs = 1, ageSeconds = 0)
        harness.model.read()
        runCurrent()
        assertEquals(50_000, harness.model.state.value.direct?.reading?.kbps)

        for (network in listOf(WIFI.copy(metered = true), WIFI.copy(transport = "cellular", cellular = true, metered = true))) {
            harness.network.value = network
            runCurrent()
            assertTrue(harness.model.state.value.skipped != null, "skipped on $network")
            assertNull(harness.model.state.value.direct, "hidden on $network")
        }
        harness.network.value = WIFI
        runCurrent()
        assertEquals(50_000, harness.model.state.value.direct?.reading?.kbps)
    }

    // Only the Direct leg refused, and what comes before and after it

    @Test
    fun aRefusedDirectLegKeepsTheEarlierReadingAndSaysWhenToTryAgain() = runTest {
        val harness = Harness(this)
        harness.server.refused = false
        harness.bundle.runsLeg = true
        harness.bundle.direct = DirectSpeedReading(50_000, lowerBound = false, startedUnixMs = 1, ageSeconds = 600)
        harness.model.read()
        runCurrent()
        val before = assertNotNull(harness.direct?.reading)

        harness.bundle.directAnswer = { BandwidthProbeResponseV2.RateLimited(RETRY_AFTER_SECONDS) }
        harness.testSpeed()
        assertEquals(DirectSpeedRow(before.copy(measuredAtEpochMs = harness.direct?.reading?.measuredAtEpochMs)), harness.direct)
        val shownAt = assertNotNull(harness.direct?.reading?.measuredAtEpochMs)
        assertTrue(shownAt <= System.currentTimeMillis() - 600_000, "still 10 minutes old")
        assertIs<ConnectionSpeedMessage.TryAgainIn>(harness.message)
        assertEquals(1, harness.server.reports.size, "only the regular result was sent")
        assertTrue(harness.bundle.directRecorded.isEmpty())
    }

    @Test
    fun aRefusedDirectLegWithNoEarlierReadingIsStillNotMeasured() = runTest {
        val harness = Harness(this)
        harness.server.refused = false
        harness.bundle.runsLeg = true
        harness.bundle.directAnswer = { BandwidthProbeResponseV2.RateLimited(RETRY_AFTER_SECONDS) }
        harness.testSpeed()
        assertEquals(DirectSpeedRow(), harness.direct)
        assertIs<ConnectionSpeedMessage.TryAgainIn>(harness.message)
    }

    @Test
    fun aRefusedTestKeepsTheDirectRowAsItWas() = runTest {
        val harness = Harness(this)
        harness.bundle.runsLeg = true
        harness.bundle.direct = DirectSpeedReading(50_000, lowerBound = false, startedUnixMs = 1, ageSeconds = 600)
        harness.testSpeed()
        assertEquals(50_000, harness.direct?.reading?.kbps)
        assertFalse(harness.direct?.unavailable == true)
        assertEquals(ConnectionSpeedMessage.TryAgainIn(RETRY_AFTER_SECONDS), harness.message)
        assertTrue(harness.server.reports.isEmpty())
    }

    @Test
    fun noPathDropsTheEarlierReadingAndARefusedLegDoesNotBringItBack() = runTest {
        val harness = Harness(this)
        harness.server.refused = false
        harness.bundle.runsLeg = true
        harness.testSpeed()
        assertEquals(80_000, harness.direct?.reading?.kbps)

        harness.bundle.noPath = true
        harness.testSpeed()
        assertEquals(DirectSpeedRow(unavailable = true), harness.direct)

        harness.bundle.noPath = false
        harness.bundle.directAnswer = { BandwidthProbeResponseV2.RateLimited(RETRY_AFTER_SECONDS) }
        harness.testSpeed()
        assertEquals(DirectSpeedRow(unavailable = true), harness.direct)
        assertIs<ConnectionSpeedMessage.TryAgainIn>(harness.message)
    }

    @Test
    fun aDirectLegThatHadAPathAndFailedKeepsTheEarlierReading() = runTest {
        val harness = Harness(this)
        harness.server.refused = false
        harness.bundle.runsLeg = true
        harness.bundle.direct = DirectSpeedReading(50_000, lowerBound = false, startedUnixMs = 1, ageSeconds = 600)
        harness.model.read()
        runCurrent()

        // The probe answered with a status that is neither a body nor a refusal to wait out.
        harness.bundle.directAnswer = { BandwidthProbeResponseV2.Unavailable(503) }
        harness.testSpeed()
        assertEquals(50_000, harness.direct?.reading?.kbps)
        assertFalse(harness.direct?.unavailable == true)
        val shownAt = assertNotNull(harness.direct?.reading?.measuredAtEpochMs)
        assertTrue(shownAt <= System.currentTimeMillis() - 600_000, "still 10 minutes old")
        assertNull(harness.message)
        assertTrue(harness.bundle.directRecorded.isEmpty())
    }

    @Test
    fun aDirectLegThatFailedWithNoEarlierReadingIsNotMeasuredYet() = runTest {
        val harness = Harness(this)
        harness.server.refused = false
        harness.bundle.runsLeg = true
        harness.bundle.directAnswer = { BandwidthProbeResponseV2.Unavailable(503) }
        harness.testSpeed()
        assertEquals(DirectSpeedRow(), harness.direct)
    }

    @Test
    fun afterNoPathALegThatHadAPathAndFailedReadsNotMeasuredYet() = runTest {
        val harness = Harness(this)
        harness.server.refused = false
        harness.bundle.runsLeg = true
        harness.testSpeed()
        assertEquals(80_000, harness.direct?.reading?.kbps)
        harness.bundle.noPath = true
        harness.testSpeed()
        assertEquals(DirectSpeedRow(unavailable = true), harness.direct)

        // There is a path now, so "unavailable" goes; the reading no path dropped does not come back.
        harness.bundle.noPath = false
        harness.bundle.directAnswer = { BandwidthProbeResponseV2.Unavailable(503) }
        harness.testSpeed()
        assertEquals(DirectSpeedRow(), harness.direct)
    }

    @Test
    fun whatNoPathDroppedIsThatAccountsAlone() = runTest {
        val harness = Harness(this)
        harness.server.refused = false
        harness.bundle.runsLeg = true
        harness.testSpeed()
        assertEquals(80_000, harness.direct?.reading?.kbps)
        harness.bundle.noPath = true
        harness.testSpeed()
        harness.bundle.noPath = false
        harness.bundle.directAnswer = { BandwidthProbeResponseV2.Unavailable(503) }
        harness.testSpeed()
        assertEquals(DirectSpeedRow(), harness.direct, "the first account's reading is dropped")

        // Another account's client has readings of its own, older than that drop, which nothing dropped.
        harness.bundle.key = "account-2"
        harness.bundle.direct = DirectSpeedReading(30_000, lowerBound = false, startedUnixMs = 1, ageSeconds = 60)
        harness.model.read()
        runCurrent()
        assertEquals(30_000, harness.direct?.reading?.kbps)

        // Back on the first account, its reading is still dropped.
        harness.bundle.key = "account-1"
        harness.bundle.direct = DirectSpeedReading(80_000, lowerBound = false, startedUnixMs = 2, ageSeconds = 600)
        harness.model.read()
        runCurrent()
        assertEquals(DirectSpeedRow(), harness.direct)
    }

    @Test
    fun aDirectLegThatMeasuresAfterNoPathOrARefusalShowsItsReading() = runTest {
        val harness = Harness(this)
        harness.server.refused = false
        harness.bundle.runsLeg = true
        harness.bundle.noPath = true
        harness.testSpeed()
        assertEquals(DirectSpeedRow(unavailable = true), harness.direct)

        harness.bundle.noPath = false
        harness.testSpeed()
        assertEquals(80_000, harness.direct?.reading?.kbps)
        assertNull(harness.message)

        harness.bundle.directAnswer = { BandwidthProbeResponseV2.RateLimited(RETRY_AFTER_SECONDS) }
        harness.testSpeed()
        assertIs<ConnectionSpeedMessage.TryAgainIn>(harness.message)
        assertEquals(false, harness.direct?.reading?.lowerBound)
        harness.bundle.directAnswer = { body(receipt = "direct-receipt", endAfterMs = 4_000) }
        harness.testSpeed()
        assertFalse(harness.direct?.unavailable == true)
        assertEquals(true, harness.direct?.reading?.lowerBound, "the new, shorter reading")
        assertNull(harness.message)
    }

    private companion object {
        const val WALL = 1_760_000_000_000L
        const val RETRY_AFTER_SECONDS = 30
        const val PROBE_URL = "https://silo.example/api/v2/playback/bandwidth-probe"
        val SCOPE = AuthScopeSnapshot("server-1", "profile-1", "https://silo.example", null)
        val WIFI = PlaybackNetworkSnapshot(connected = true, validated = true, transport = "wifi", networkId = 1)

        /** 1 MB every 100 ms of test time (80 Mbps), ending after [endAfterMs] when given. */
        fun body(receipt: String? = null, endAfterMs: Long? = null): BandwidthProbeResponseV2 {
            var elapsed = 0L
            return BandwidthProbeResponseV2.Body(connectionReceipt = receipt, protocol = ProbeHttpProtocol.H2) {
                delay(100)
                elapsed += 100
                if (endAfterMs != null && elapsed > endAfterMs) -1 else 1_000_000
            }
        }

        /** A binding to a client no test calls: the scheduler only hands it back. */
        fun binding() = DirectBinding(
            Proxy.newProxyInstance(DirectClient::class.java.classLoader, arrayOf(DirectClient::class.java)) { _, _, _ ->
                error("not called")
            } as DirectClient,
            generation = 0,
        ) { true }
    }
}

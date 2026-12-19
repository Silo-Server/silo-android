package org.siloserver.silo.common.direct

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.siloserver.direct.ConnectionPath
import org.siloserver.direct.FailureReason
import org.siloserver.direct.Intent
import org.siloserver.direct.MediaTransport
import org.siloserver.direct.PlanRoute
import org.siloserver.direct.Reading
import org.siloserver.silo.common.player.DirectGatewayRoutes
import org.siloserver.silo.common.player.DirectReplanOutcome
import org.siloserver.silo.common.player.DirectSessionControl
import org.siloserver.silo.common.player.PlaybackRoute
import org.siloserver.silo.common.player.RouteOpening
import org.siloserver.silo.model.playback.DirectPlanSource
import org.siloserver.silo.model.playback.PlaybackPlanV3
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.repository.MediaTransportAdvice
import org.siloserver.silo.repository.SignOutTarget

/**
 * Contract v1 step 8: the plan actions answered by the playback side, each
 * for the plan it names, on the client that raised it.
 */
class SiloDirectPlanActionsTest {
    private val own = AuthScopeSnapshot(
        serverId = "entry-1", profileId = "profile-1", serverUrl = "https://silo.example/base", profileToken = null, accountId = "local-1",
    )
    private val account = DirectAccount("entry-1", "local-1", "https://silo.example/base", "device-1", "server-1", "user-1", "profile-1", true)
    private val serverPlan = """{"plan_id":"plan-1","plan_attempt_key":"k","session_id":"s1","media_transport":"direct","delivery":"original_http","stream":{"url":"/api/v2/stream/s1","protocol":"http_progressive"},"decision_reason":"direct","requested_media_file_id":"42","effective_media_file_id":"42"}"""

    private class Tokens : TokenManager by TokenManagerImpl() {
        override val tokensSaved: MutableSharedFlow<Unit> = MutableSharedFlow()
        var lookups = 0
        override suspend fun getAccessTokenForScope(scope: AuthScopeSnapshot): String {
            lookups++
            return "bearer-1"
        }
    }

    /**
     * Behaves as the bundle does where it matters: an action stays in the
     * status until the call that answers it, an open for a session closes its
     * previous route, and every open returns new URLs.
     */
    private class Client(val name: String) : DirectClient {
        val calls = mutableListOf<String>()
        val out = MutableSharedFlow<DirectStatus>(extraBufferCapacity = 16)
        var actions = listOf<DirectAction>()
        var requireHttp11 = false
        private var opens = 0
        override val statuses get() = out
        override suspend fun setCapability(document: String) = Unit
        override fun setConnectionPath(path: ConnectionPath) = Unit
        override fun setLocalRoute(active: Boolean) = Unit
        override fun setTicket(enrollId: String, ticket: String, expiresAtUnixMs: Long) = Unit
        override suspend fun enrollFailed(enrollId: String, code: String) = Unit
        override fun noteIntent(intent: Intent) = Unit
        override suspend fun mediaTransport() = DirectAdvice(MediaTransport.DIRECT, false)
        override suspend fun openPlan(plan: String, bearer: String): DirectRoute {
            calls += "open"
            val routed = plan.replace("/api/v2/stream/s1", "http://127.0.0.1:41234/d/T${++opens}/api/v2/stream/s1")
            return DirectRoute(routed, "plan-1", PlanRoute.Executor.GATEWAY, MediaTransport.DIRECT, requireHttp11)
        }
        override fun closePlan(route: DirectRoute) { calls += "close" }
        override fun updateAuthorization(route: DirectRoute, bearer: String) { calls += "authorize" }
        override fun dismissAction(actionId: String, planId: String?) {
            calls += "dismiss $actionId" + (planId?.let { " $it" } ?: "")
            answer(actionId)
        }
        override fun sampleFailed(sampleId: String) {
            calls += "sampleFailed $sampleId"
            answer(actions.firstOrNull { it is DirectPlanAction.RegularSample && it.sampleId == sampleId }?.id)
        }
        override fun recordReading(reading: Reading) {
            calls += "reading ${reading.sampleId} ${reading.transport} ${reading.source} lanes=${reading.lanes} " +
                "kbps=${reading.kbps} bytes=${reading.bytes} ms=${reading.ms} started=${reading.startedUnixMs} " +
                "protocol=${reading.protocol} lowerBound=${reading.lowerBound}"
            answer(actions.firstOrNull { it is DirectPlanAction.RegularSample && it.sampleId == reading.sampleId }?.id)
        }
        override suspend fun openProbe(sizeBytes: Long, bearer: String) = error("no probe here")
        override fun speedComparison() = DirectSpeedComparison(null, null)
        override fun status() = DirectStatus("active", "direct", "direct", "", emptyList(), actions)
        override suspend fun close() = Unit

        fun raise(vararg raised: DirectAction) {
            actions = raised.toList()
            out.tryEmit(status())
        }

        private fun answer(actionId: String?) {
            actions = actions.filterNot { it.id == actionId }
            out.tryEmit(status())
        }
    }

    private class Sessions : DirectSessionControl {
        var playing = true
        var outcome = DirectReplanOutcome.OPENED
        var failure: Throwable? = null
        val calls = mutableListOf<String>()
        override fun isPlaying(route: PlaybackRoute) = playing
        /** Held until completed, as an order the manager keeps waiting; [cancelled] once its caller gave up. */
        var hold: CompletableDeferred<DirectReplanOutcome>? = null
        var cancelled = false
        val routes = mutableListOf<PlaybackRoute>()
        override suspend fun replanForDirect(route: PlaybackRoute, mediaTransport: String, requireHttp11: Boolean): DirectReplanOutcome {
            failure?.let { throw it }
            calls += "replan $mediaTransport http11=$requireHttp11"
            routes += route
            hold?.let {
                try {
                    return it.await()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    cancelled = true
                    throw e
                }
            }
            return outcome
        }
        override suspend fun stopForDirect(route: PlaybackRoute): Boolean {
            calls += "stop"
            return true
        }
        override suspend fun reopenForDirect(route: PlaybackRoute): Boolean {
            calls += "reopen"
            return true
        }
    }

    private class Sampler : DirectRegularSampler(OkHttpClient()) {
        var answer: DirectRegularSampler.Sample? = DirectRegularSampler.Sample(bytes = 500_000, ms = 1_000, startedUnixMs = 123L, protocol = Reading.HttpProtocol.H1)
        var gate: CompletableDeferred<Unit>? = null
        val requests = mutableListOf<String>()
        override suspend fun sample(url: String, headers: Map<String, String>, maxBytes: Long, maxMs: Long, http11: Boolean): DirectRegularSampler.Sample? {
            requests += "$url $headers max=$maxBytes/$maxMs http11=$http11"
            gate?.await()
            return answer
        }
    }

    private val clients = mutableListOf<Client>()
    private val tokens = Tokens()
    private val sessions = Sessions()
    private val sampler = Sampler()
    private val logs = mutableListOf<String>()
    private lateinit var coordinator: SiloDirectCoordinator
    private lateinit var playback: SiloDirectPlayback
    private lateinit var actions: SiloDirectPlanActions

    @AfterTest
    fun tearDown() {
        DirectGatewayRoutes.clearForTest()
        SiloDirect.clearForTest()
    }

    private val server = object : DirectServer {
        override suspend fun capability(account: DirectAccount) = CapabilityAnswer.Document("""{"state":"available","allowed":true}""")
        override suspend fun enroll(account: DirectAccount, nodeKey: String, connectionPath: ConnectionPath) = EnrollAnswer.NoResponse
        override suspend fun withdraw(account: DirectAccount, signOutTarget: SignOutTarget?) = WithdrawAnswer.DONE
        override suspend fun identify(account: DirectAccount) = IdentityAnswer.UNKNOWN
        override suspend fun isOwnLogin(account: DirectAccount) = true
    }

    /** A coordinator with this handler, and plan-1 opened and playing on its client. */
    private suspend fun TestScope.playing(): Client {
        coordinator = SiloDirectCoordinator(backgroundScope, { key -> Client(key.baseUrl).also { clients += it } }, server, log = { logs += it })
        coordinator.update(account)
        runCurrent()
        playback = SiloDirectPlayback(tokens, { coordinator }, backgroundScope, log = {})
        actions = SiloDirectPlanActions(playback, sessions, sampler, deviceId = { "device-1" }, coordinator = { coordinator }, log = { logs += it })
        coordinator.planActionHandler = actions
        open()
        return clients.last()
    }

    private suspend fun TestScope.open(identity: AuthScopeSnapshot = own): RouteOpening.Opened {
        val binding = (playback.advise(own) as MediaTransportAdvice.Send).binding
        val decoded = SiloJson.decodeFromString<PlaybackPlanV3>(serverPlan.replace("\"42\"", "42"))
        val opened = assertIs<RouteOpening.Opened>(playback.open(decoded.copy(directSource = DirectPlanSource(serverPlan, binding, identity)), "s1"))
        runCurrent()
        return opened
    }

    private val replan = DirectPlanAction.Replan("p1", "plan-1", MediaTransport.REGULAR, true, FailureReason.PATH_LOST)
    private val stop = DirectPlanAction.StopDirectOnly("x1", "plan-1", FailureReason.DIRECT_UNAVAILABLE)
    private val sample = DirectPlanAction.RegularSample("r1", "sample-1", "plan-1", 2_000_000, 3_000, false)

    private fun Client.answers() = calls.filterNot { it == "open" || it == "close" || it == "authorize" }

    // replan

    @Test
    fun `a replan replans the playing session with the action's transport and leaves the answer to its successor's open`() = runTest {
        val client = playing()
        client.raise(replan)
        runCurrent()
        assertEquals(listOf("replan regular http11=true"), sessions.calls)
        assertEquals(emptyList(), client.answers())
        // The status lists it until it is answered: a second status starts nothing more.
        client.raise(replan)
        runCurrent()
        assertEquals(1, sessions.calls.size)
        // Its reason went to the log, and the log only.
        assertTrue(logs.any { "reason=path_lost" in it })
    }

    @Test
    fun `a replan is dismissed only when the replan that carried it failed for good`() = runTest {
        val expected = mapOf(
            DirectReplanOutcome.FAILED to listOf("dismiss p1"),
            // Answered by its successor's open, by its route's close, or by the order already kept.
            DirectReplanOutcome.OPENED to emptyList(),
            DirectReplanOutcome.ENDED to emptyList(),
            DirectReplanOutcome.BUSY to emptyList(),
        )
        for ((outcome, answers) in expected) {
            clients.clear()
            sessions.calls.clear()
            sessions.outcome = outcome
            val client = playing()
            client.raise(replan)
            runCurrent()
            assertEquals(answers, client.answers(), "$outcome")
        }
    }

    @Test
    fun `a replan whose order waits is never dismissed, and ends without an answer when its client goes away`() = runTest {
        val client = playing()
        sessions.hold = CompletableDeferred()
        client.raise(replan)
        runCurrent()
        assertEquals(listOf("replan regular http11=true"), sessions.calls)
        assertEquals(emptyList(), client.answers())
        // The client closes (another server): the wait ends, and nothing goes to either client.
        coordinator.update(account.copy(baseUrl = "https://other.example"))
        runCurrent()
        assertTrue(sessions.cancelled)
        assertEquals(emptyList(), client.answers())
        assertEquals(emptyList(), clients.last().answers())
        assertTrue(logs.any { "replan p1 dropped: its client is gone" in it })
    }

    @Test
    fun `a token refresh while a replan's order waits re-authorizes the route in place and leaves the order waiting`() = runTest {
        val client = playing()
        sessions.hold = CompletableDeferred()
        client.raise(replan)
        runCurrent()
        // The saved tokens change: the route gets the new bearer, and nothing is opened, closed or answered.
        tokens.tokensSaved.emit(Unit)
        runCurrent()
        assertEquals(listOf("open", "authorize"), client.calls)
        assertEquals(listOf("replan regular http11=true"), sessions.calls)
        assertTrue(!sessions.cancelled)
        assertEquals(listOf<DirectAction>(replan), client.actions)
        // The order goes on to its own end: its successor's open answers it, as before.
        sessions.hold!!.complete(DirectReplanOutcome.OPENED)
        runCurrent()
        assertEquals(emptyList(), client.answers())
    }

    @Test
    fun `an action's route is looked up among its own client's routes only`() = runTest {
        val old = playing()
        val oldBinding = (playback.advise(own) as MediaTransportAdvice.Send).binding as DirectBinding
        val oldRoute = checkNotNull(playback.routeFor("plan-1", oldBinding))
        coordinator.update(account.copy(baseUrl = "https://other.example"))
        runCurrent()
        // The newer client opens the same plan ID: the newest open of plan-1 is now its.
        open()
        val newer = clients.last()
        assertTrue(newer !== old)
        val newerBinding = (playback.advise(own) as MediaTransportAdvice.Send).binding as DirectBinding
        assertTrue(playback.routeFor("plan-1", oldBinding) === oldRoute)
        assertTrue(playback.routeFor("plan-1", newerBinding) !== oldRoute)
        // The newer client's replan reaches the session through its own route, never the old one.
        newer.raise(DirectPlanAction.Replan("p2", "plan-1", MediaTransport.REGULAR, false, FailureReason.PATH_LOST))
        runCurrent()
        assertTrue(sessions.routes.single() === playback.routeFor("plan-1", newerBinding))
    }

    @Test
    fun `an action for a plan this process does not play is dismissed and reaches no session`() = runTest {
        val client = playing()
        sessions.playing = false
        client.raise(replan, stop, sample, DirectPlanAction.ReopenPlans("o1", listOf("plan-1", "plan-9")))
        runCurrent()
        assertEquals(listOf("dismiss p1", "dismiss x1", "sampleFailed sample-1", "dismiss o1 plan-1", "dismiss o1 plan-9"), client.answers())
        assertEquals(emptyList(), sessions.calls)
        assertEquals(emptyList(), sampler.requests)
    }

    @Test
    fun `an action from a closed client sends no call to the newer client`() = runTest {
        val old = playing()
        var oldBinding: DirectBinding? = null
        coordinator.planActionHandler = DirectPlanActionHandler { _, from -> oldBinding = from }
        old.raise(DirectPlanAction.Replan("p0", "plan-1", MediaTransport.REGULAR, false, FailureReason.PATH_LOST))
        runCurrent()
        coordinator.update(account.copy(baseUrl = "https://other.example"))
        runCurrent()
        val newer = clients.last()
        for (action in listOf(replan, stop, sample, DirectPlanAction.ReopenPlans("o1", listOf("plan-1")))) {
            actions.handle(action, checkNotNull(oldBinding))
        }
        runCurrent()
        assertEquals(emptyList(), newer.calls)
        assertEquals(emptyList(), sessions.calls)
        assertEquals(emptyList(), sampler.requests)
    }

    @Test
    fun `a handler failure costs its action only and the coordinator goes on`() = runTest {
        val client = playing()
        sessions.failure = IllegalStateException("player gone")
        client.raise(replan)
        runCurrent()
        sessions.failure = null
        client.raise(replan, stop)
        runCurrent()
        assertEquals(listOf("stop"), sessions.calls)
        assertTrue(logs.any { "replan p1 handler failed" in it })
    }

    // stop_direct_only

    @Test
    fun `stop_direct_only stops the playing session and logs its reason`() = runTest {
        val client = playing()
        client.raise(stop)
        runCurrent()
        assertEquals(listOf("stop"), sessions.calls)
        // Closing the route answers it; nothing else goes to the bundle or the server.
        assertEquals(emptyList(), client.answers())
        assertTrue(logs.any { "stop_direct_only x1 reason=direct_unavailable" in it })
    }

    // regular_sample

    @Test
    fun `a regular sample reads the plan's media URL on the saved address and records what it measured`() = runTest {
        val client = playing()
        client.requireHttp11 = true
        open()
        client.raise(sample)
        runCurrent()
        assertEquals(
            listOf(
                "https://silo.example/base/api/v2/stream/s1 " +
                    "{Authorization=Bearer bearer-1, X-Profile-Id=profile-1, X-Silo-Device-Id=device-1} max=2000000/3000 http11=true",
            ),
            sampler.requests,
        )
        assertEquals(
            listOf("reading sample-1 REGULAR SAMPLE lanes=1 kbps=4000 bytes=500000 ms=1000 started=123 protocol=H1 lowerBound=false"),
            client.answers(),
        )
    }

    @Test
    fun `a regular sample on an HTTP route fails before the bearer lookup even with a live HTTPS client`() = runTest {
        val client = playing()
        open(own.copy(serverUrl = "http://silo.example/base", profileToken = "profile-1"))
        val lookupsBefore = tokens.lookups
        client.raise(sample)
        runCurrent()
        assertEquals(lookupsBefore, tokens.lookups)
        assertTrue(sampler.requests.isEmpty())
        assertEquals(listOf("sampleFailed sample-1"), client.answers())
    }

    @Test
    fun `a sample whose GET fails or is cancelled answers SampleFailed and never a reading`() = runTest {
        val client = playing()
        sampler.answer = null
        client.raise(sample)
        runCurrent()
        assertEquals(listOf("sampleFailed sample-1"), client.answers())

        // Cancelled mid-GET: failed all the same, on the client that raised it.
        client.calls.clear()
        var from: DirectBinding? = null
        coordinator.planActionHandler = DirectPlanActionHandler { _, origin -> from = origin }
        val second = DirectPlanAction.RegularSample("r2", "sample-2", "plan-1", 2_000_000, 3_000, false)
        client.raise(second)
        runCurrent()
        sampler.answer = DirectRegularSampler.Sample(bytes = 1, ms = 1, startedUnixMs = 1L, protocol = Reading.HttpProtocol.H1)
        sampler.gate = CompletableDeferred()
        val taking = backgroundScope.launch { actions.handle(second, checkNotNull(from)) }
        runCurrent()
        taking.cancel()
        runCurrent()
        assertEquals(listOf("sampleFailed sample-2"), client.answers())
    }

    @Test
    fun `a playlist plan is never sampled - a few kilobytes of playlist is no reading of the link`() = runTest {
        val client = playing()
        clients.clear()
        playback.close(checkNotNull(playback.routeFor("plan-1", (playback.advise(own) as MediaTransportAdvice.Send).binding as DirectBinding)))
        val hls = serverPlan.replace("\"protocol\":\"http_progressive\"", "\"protocol\":\"hls\",\"mime_type\":\"application/x-mpegURL\"")
        val binding = (playback.advise(own) as MediaTransportAdvice.Send).binding
        val decoded = SiloJson.decodeFromString<PlaybackPlanV3>(hls.replace("\"42\"", "42"))
        assertIs<RouteOpening.Opened>(playback.open(decoded.copy(directSource = DirectPlanSource(hls, binding, own)), "s1"))
        runCurrent()
        client.raise(sample)
        runCurrent()
        assertEquals(emptyList(), sampler.requests)
        assertEquals(listOf("sampleFailed sample-1"), client.answers())
        assertTrue(isPlaylist(hls))
        assertTrue(!isPlaylist(serverPlan))
    }

    @Test
    fun `a sample of a route that closes meanwhile is cancelled and failed`() = runTest {
        val client = playing()
        sampler.gate = CompletableDeferred()
        client.raise(sample)
        runCurrent()
        assertEquals(1, sampler.requests.size)
        assertEquals(emptyList(), client.answers())
        playback.close(checkNotNull(playback.routeFor("plan-1", (playback.advise(own) as MediaTransportAdvice.Send).binding as DirectBinding)))
        runCurrent()
        assertEquals(listOf("sampleFailed sample-1"), client.answers())
    }

    // reopen_plans

    @Test
    fun `reopen_plans opens each playing plan again and dismisses the rest by plan`() = runTest {
        val client = playing()
        client.raise(DirectPlanAction.ReopenPlans("o1", listOf("plan-1", "plan-9")))
        runCurrent()
        assertEquals(listOf("reopen"), sessions.calls)
        assertEquals(listOf("dismiss o1 plan-9"), client.answers())
    }
}

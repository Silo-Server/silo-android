package org.siloserver.silo.common.direct

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.direct.ConnectionPath
import org.siloserver.direct.ErrorCode
import org.siloserver.direct.Intent
import org.siloserver.direct.MediaTransport
import org.siloserver.direct.PlanRoute
import org.siloserver.direct.SiloDirectException
import org.siloserver.silo.common.player.DirectGatewayRoutes
import org.siloserver.silo.common.player.LiveRouteCancellation
import org.siloserver.silo.common.player.RouteOpening
import org.siloserver.silo.model.playback.PlaybackPlanV3
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.HttpOrigin
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.localroute.LocalRoute
import org.siloserver.silo.network.localroute.LocalRoutes
import org.siloserver.silo.repository.MediaTransportAdvice
import org.siloserver.silo.repository.SignOutTarget

class SiloDirectPlaybackTest {
    private val own = AuthScopeSnapshot(
        serverId = "entry-1", profileId = "profile-1", serverUrl = "https://silo.example/base", profileToken = null, accountId = "local-1",
    )
    private val account = DirectAccount("entry-1", "local-1", "https://silo.example/base", "device-1", "server-1", "user-1", "profile-1", true)
    private val serverPlan = """{"plan_id":"plan-1","plan_attempt_key":"k","session_id":"s1","media_transport":"direct","delivery":"original_http","stream":{"url":"/api/v2/stream/s1","protocol":"http_progressive"},"decision_reason":"direct","requested_media_file_id":"42","effective_media_file_id":"42"}"""

    private class Tokens(var scope: AuthScopeSnapshot) : TokenManager by TokenManagerImpl() {
        var bearer = "bearer-1"
        var afterRead: suspend () -> Unit = {}
        /** Another identity's bearer, which no route of [own]'s may ever get. */
        val others = mutableMapOf<AuthScopeSnapshot, String>()
        val saved = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        override val tokensSaved: SharedFlow<Unit> get() = saved
        override suspend fun snapshotCurrentScope() = scope
        override suspend fun getAccessTokenForScope(scope: AuthScopeSnapshot): String? {
            val result = others[scope] ?: bearer
            afterRead()
            return result
        }
    }

    private class Client : DirectClient {
        val calls = mutableListOf<String>()
        var openFailure: Throwable? = null
        var duringOpen: suspend () -> Unit = {}
        var executor = PlanRoute.Executor.GATEWAY
        override val statuses = emptyFlow<DirectStatus>()
        override suspend fun setCapability(document: String) = Unit
        override fun setConnectionPath(path: ConnectionPath) = Unit
        override fun setLocalRoute(active: Boolean) = Unit
        override fun setTicket(enrollId: String, ticket: String, expiresAtUnixMs: Long) = Unit
        override suspend fun enrollFailed(enrollId: String, code: String) = Unit
        override fun noteIntent(intent: Intent) = Unit
        override suspend fun mediaTransport() = DirectAdvice(MediaTransport.DIRECT, false)
        override suspend fun openPlan(plan: String, bearer: String): DirectRoute {
            openFailure?.let { throw it }
            calls += "open $bearer"
            duringOpen()
            val routed = if (executor == PlanRoute.Executor.GATEWAY) {
                plan.replace("/api/v2/stream/s1", "http://127.0.0.1:41234/d/TOKEN/api/v2/stream/s1")
            } else plan
            return DirectRoute(routed, "plan-1", executor, MediaTransport.DIRECT, false)
        }
        override fun closePlan(route: DirectRoute) { calls += "close" }
        override fun updateAuthorization(route: DirectRoute, bearer: String) { calls += "authorize $bearer" }
        override fun dismissAction(actionId: String, planId: String?) = Unit
        override fun sampleFailed(sampleId: String) = Unit
        override fun recordReading(reading: org.siloserver.direct.Reading) = Unit
        override suspend fun openProbe(sizeBytes: Long, bearer: String) = error("no probe here")
        override fun speedComparison() = DirectSpeedComparison(null, null)
        override fun status() = DirectStatus("off", "regular", "regular", "", emptyList(), emptyList())
        override suspend fun close() = Unit
    }

    private val server = object : DirectServer {
        override suspend fun capability(account: DirectAccount) = CapabilityAnswer.Document("""{"state":"available","allowed":true}""")
        override suspend fun enroll(account: DirectAccount, nodeKey: String, connectionPath: ConnectionPath) = EnrollAnswer.NoResponse
        override suspend fun withdraw(account: DirectAccount, signOutTarget: SignOutTarget?) = WithdrawAnswer.DONE
        override suspend fun identify(account: DirectAccount) = IdentityAnswer.UNKNOWN
        override suspend fun isOwnLogin(account: DirectAccount) = true
    }

    @AfterTest
    fun tearDown() {
        DirectGatewayRoutes.clearForTest()
        SiloDirect.clearForTest()
    }

    private val logs = mutableListOf<String>()
    private var coordinator: SiloDirectCoordinator? = null

    private fun TestScope.setUp(): Triple<SiloDirectPlayback, Client, Tokens> {
        val client = Client()
        val coordinator = SiloDirectCoordinator(backgroundScope, { client }, server, log = {})
        this@SiloDirectPlaybackTest.coordinator = coordinator
        coordinator.update(account)
        runCurrent()
        val tokens = Tokens(own)
        val playback = SiloDirectPlayback(tokens, { coordinator }, backgroundScope, log = { logs += it })
        runCurrent()
        return Triple(playback, client, tokens)
    }

    private suspend fun SiloDirectPlayback.plan(): PlaybackPlanV3 {
        val binding = (advise(own) as MediaTransportAdvice.Send).binding
        val decoded = SiloJson.decodeFromString<PlaybackPlanV3>(serverPlan.replace("\"42\"", "42"))
        return decoded.copy(directSource = org.siloserver.silo.model.playback.DirectPlanSource(serverPlan, binding, own))
    }

    @Test
    fun `a failed coordinator startup still enforces Direct only and allows Automatic`() = runTest {
        val playback = SiloDirectPlayback(Tokens(own), scope = backgroundScope)
        assertNull(SiloDirect.coordinator)
        assertTrue(playback.followsRuleFive(own))
        assertEquals(MediaTransportAdvice.Stop, playback.advise(own))

        val waiting = async { playback.awaitRuleFive(own) }
        runCurrent()
        assertFalse(waiting.isCompleted)
        val setting = MutableStateFlow("direct_only")
        backgroundScope.launch { SiloDirect.followConnectionPaths(connectionPaths(flowOf(own.accountId)) { setting }) }
        assertTrue(waiting.await())
        assertTrue(playback.isDirectOnly)
        assertTrue(SiloDirect.isDirectOnly)
        assertTrue(SiloDirect.states.first()!!.directOnly)
        assertEquals(MediaTransportAdvice.Stop, playback.advise(own))
        assertEquals(MediaTransportAdvice.Stop, playback.adviseWithoutWait(own))
        assertEquals(MediaTransportAdvice.Stop, playback.adviseWithoutDirect(own, decided = true))
        val borrowed = own.copy(credentialGenerationId = "borrowed")
        assertFalse(playback.followsRuleFive(borrowed))
        assertEquals(MediaTransportAdvice.NotEligible, playback.advise(borrowed))

        setting.value = "automatic"
        runCurrent()
        assertFalse(playback.isDirectOnly)
        assertFalse(SiloDirect.isDirectOnly)
        assertFalse(SiloDirect.states.first()!!.directOnly)
        assertFalse(playback.followsRuleFive(own))
        assertFalse(playback.awaitRuleFive(own))
        assertEquals(MediaTransportAdvice.NotEligible, playback.advise(own))
        assertEquals(MediaTransportAdvice.NotEligible, playback.adviseWithoutWait(own))
        assertEquals(MediaTransportAdvice.NotEligible, playback.adviseWithoutDirect(own))
        assertEquals(MediaTransportAdvice.Stop, playback.advise(own.copy(accountId = "local-2")))
    }

    @Test
    fun `without a coordinator the Local wait rechecks its login and server address`() = runTest {
        val playback = SiloDirectPlayback(Tokens(own), scope = backgroundScope)
        val active = MutableStateFlow(own.accountId)
        backgroundScope.launch {
            SiloDirect.followConnectionPaths(connectionPaths(active) { id ->
                flowOf(if (id == own.accountId) "direct_only" else "automatic")
            })
        }
        runCurrent()
        val waiting = async { playback.advise(own) }
        runCurrent()
        assertFalse(waiting.isCompleted)
        active.value = "local-2"
        assertEquals(MediaTransportAdvice.Stop, waiting.await())

        active.value = own.accountId
        runCurrent()
        val route = LocalRoute(own.serverId, HttpOrigin("https", "silo.example", 443), HttpOrigin("https", "192.168.1.20", 443), 1)
        try {
            LocalRoutes.state.publish(route.copy(serverId = "entry-2"))
            assertEquals(MediaTransportAdvice.Stop, playback.advise(own))
            LocalRoutes.state.publish(route.copy(savedOrigin = route.savedOrigin.copy(host = "other.example")))
            val local = async { playback.adviseWithoutDirect(own) }
            runCurrent()
            assertFalse(local.isCompleted)
            LocalRoutes.state.publish(route)
            assertEquals(MediaTransportAdvice.LocalOnly, local.await())
            assertEquals(MediaTransportAdvice.LocalOnly, playback.advise(own))
        } finally {
            LocalRoutes.state.publish(null)
        }
    }

    @Test
    fun `a gateway that fails registration closes its handle and reports the previous route lost`() = runTest {
        val (playback, client, _) = setUp()
        val plan = playback.plan()
        // Leave a valid plan with a URL the fixture's gateway cannot rewrite to loopback.
        val unrouted = plan.copy(directSource = plan.directSource!!.copy(json = serverPlan.replace("/stream/s1", "/stream/other")))
        assertEquals(
            RouteOpening.Failed(notRunnable = false, reason = "unreadable_route", routeLost = true),
            playback.open(unrouted, "s1"),
        )
        runCurrent()
        assertEquals(listOf("open bearer-1", "close"), client.calls)
        assertNull(SiloDirect.playing)
    }

    @Test
    fun `a gateway route mounts its loopback plan, is approved while open and closes once`() = runTest {
        val (playback, client, _) = setUp()
        val opened = assertIs<RouteOpening.Opened>(playback.open(playback.plan(), "s1"))
        assertEquals("http://127.0.0.1:41234/d/TOKEN/api/v2/stream/s1", opened.plan.stream.url)
        assertEquals("gateway", opened.route.executor)
        assertEquals("direct", opened.route.mediaTransport)
        assertTrue(DirectGatewayRoutes.approves(opened.plan.stream.url))
        assertEquals(opened.route, SiloDirect.playing)
        assertFalse(opened.route.toString().contains("TOKEN"))

        playback.close(opened.route)
        playback.close(opened.route)
        runCurrent()
        assertFalse(DirectGatewayRoutes.approves(opened.plan.stream.url))
        assertNull(SiloDirect.playing)
        assertEquals(listOf("open bearer-1", "close"), client.calls)
    }

    @Test
    fun `an app route plays the server's plan and lists nothing on loopback`() = runTest {
        val (playback, client, _) = setUp()
        client.executor = PlanRoute.Executor.APP
        val plan = playback.plan()
        val opened = assertIs<RouteOpening.Opened>(playback.open(plan, "s1"))
        assertEquals(plan, opened.plan)
        assertFalse(DirectGatewayRoutes.approves("http://127.0.0.1:41234/"))
    }

    @Test
    fun `the bundle's refusal reaches the player as a failure, plan_not_runnable marked`() = runTest {
        val (playback, client, _) = setUp()
        client.openFailure = SiloDirectException(ErrorCode.PLAN_NOT_RUNNABLE)
        assertEquals(RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable"), playback.open(playback.plan(), "s1"))
        client.openFailure = IllegalStateException("bundle bug")
        assertEquals(RouteOpening.Failed(notRunnable = false, reason = "IllegalStateException"), playback.open(playback.plan(), "s1"))
        assertEquals(RouteOpening.NotOpened, playback.open(playback.plan().copy(directSource = null), "s1"))
    }

    @Test
    fun `a save collected during open reaches the gateway before the plan is returned`() = runTest {
        val (playback, client, tokens) = setUp()
        client.duringOpen = {
            tokens.bearer = "bearer-2"
            tokens.saved.emit(Unit)
            runCurrent() // The save collector runs before openPlan gives the route back.
        }
        val opened = assertIs<RouteOpening.Opened>(playback.open(playback.plan(), "s1"))
        assertEquals(listOf("open bearer-1", "authorize bearer-2"), client.calls)
        assertTrue(DirectGatewayRoutes.approves(opened.plan.stream.url))
    }

    @Test
    fun `a gateway whose login ended during open closes and reports the previous route lost`() = runTest {
        val (playback, client, tokens) = setUp()
        client.duringOpen = { tokens.bearer = "" }
        val failed = assertIs<RouteOpening.Failed>(playback.open(playback.plan(), "s1"))
        assertTrue(failed.routeLost)
        tokens.bearer = "later-login"
        tokens.saved.emit(Unit)
        runCurrent()
        assertEquals(listOf("open bearer-1", "close"), client.calls)
        assertNull(SiloDirect.playing)
        assertFalse(DirectGatewayRoutes.approves("http://127.0.0.1:41234/"))
    }

    @Test
    fun `cancellation during the second token read closes the live plan`() = runTest {
        val (playback, client, tokens) = setUp()
        client.duringOpen = { tokens.afterRead = { throw CancellationException("cancelled") } }
        assertFailsWith<LiveRouteCancellation> { playback.open(playback.plan(), "s1") }
        runCurrent()
        assertEquals(listOf("open bearer-1", "close"), client.calls)
        assertNull(SiloDirect.playing)
        assertFalse(DirectGatewayRoutes.approves("http://127.0.0.1:41234/"))
    }

    @Test
    fun `a delayed 401 lookup cannot overwrite a newer rotation`() = runTest {
        val (playback, client, tokens) = setUp()
        val opened = assertIs<RouteOpening.Opened>(playback.open(playback.plan(), "s1"))
        val gateway = checkNotNull(DirectGatewayRoutes.routeFor(opened.plan.stream.url))
        val release = CompletableDeferred<Unit>()
        tokens.afterRead = {
            tokens.afterRead = {}
            release.await()
        }
        val retry = async { gateway.reauthorize() }
        runCurrent()
        tokens.bearer = "bearer-2"
        tokens.saved.emit(Unit)
        runCurrent()
        release.complete(Unit)
        assertTrue(retry.await())
        runCurrent()
        assertEquals("authorize bearer-2", client.calls.last())
    }

    @Test
    fun `every token save hands each open gateway route the identity's bearer`() = runTest {
        val (playback, client, tokens) = setUp()
        val opened = assertIs<RouteOpening.Opened>(playback.open(playback.plan(), "s1"))
        tokens.bearer = "bearer-2"
        tokens.saved.emit(Unit)
        runCurrent()
        assertEquals("authorize bearer-2", client.calls.last())
        playback.close(opened.route)
        tokens.saved.emit(Unit)
        runCurrent()
        assertEquals(1, client.calls.count { it.startsWith("authorize") })
    }

    @Test
    fun `a route carries its attempt's own bearer, at open and at every re-authorization`() = runTest {
        val (playback, client, tokens) = setUp()
        val plan = playback.plan()
        // Another profile became current between the start and the adoption.
        val other = own.copy(profileId = "profile-2")
        tokens.scope = other
        tokens.others[other] = "other-bearer"
        val opened = assertIs<RouteOpening.Opened>(playback.open(plan, "s1"))
        tokens.saved.emit(Unit)
        runCurrent()
        // And a 401 on the route reauthorizes with the same identity.
        assertTrue(DirectGatewayRoutes.routeFor(opened.plan.stream.url)!!.reauthorize())
        assertEquals(listOf("open bearer-1", "authorize bearer-1", "authorize bearer-1"), client.calls)
    }

    @Test
    fun `a route close is logged once, without its URL`() = runTest {
        val (playback, _, _) = setUp()
        val opened = assertIs<RouteOpening.Opened>(playback.open(playback.plan(), "s1"))
        playback.close(opened.route)
        playback.close(opened.route)
        assertEquals(listOf("plan closed executor=gateway transport=direct"), logs.filter { it.startsWith("plan closed") })
        assertTrue(logs.none { "TOKEN" in it || "127.0.0.1" in it })
    }

    @Test
    fun `a route a newer open replaced is remembered as retired, one closed at its end is not`() = runTest {
        val (playback, _, _) = setUp()
        val first = assertIs<RouteOpening.Opened>(playback.open(playback.plan(), "s1"))
        assertFalse(DirectGatewayRoutes.isRetired(first.plan.stream.url))
        playback.close(first.route, replaced = true)
        assertTrue(DirectGatewayRoutes.isRetired(first.plan.stream.url))
        DirectGatewayRoutes.clearForTest()
        val second = assertIs<RouteOpening.Opened>(playback.open(playback.plan(), "s1"))
        playback.close(second.route)
        assertFalse(DirectGatewayRoutes.isRetired(second.plan.stream.url))
    }

    @Test
    fun `the opener answers whether the device is direct-only from its connection path`() = runTest {
        val (playback, _, _) = setUp()
        assertFalse(playback.isDirectOnly)
        coordinator!!.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        runCurrent()
        assertTrue(playback.isDirectOnly)
    }

    @Test
    fun `the debug status describes the route still playing when a newer one closes`() = runTest {
        val (playback, _, _) = setUp()
        val playing = assertIs<RouteOpening.Opened>(playback.open(playback.plan(), "s1"))
        val nextUp = assertIs<RouteOpening.Opened>(playback.open(playback.plan(), "s1"))
        assertEquals(nextUp.route, SiloDirect.playing)
        playback.close(nextUp.route)
        assertEquals(playing.route, SiloDirect.playing)
    }

    @Test
    fun `a route whose client is gone leaves the cleartext allowlist`() = runTest {
        val (playback, _, _) = setUp()
        val opened = assertIs<RouteOpening.Opened>(playback.open(playback.plan(), "s1"))
        assertTrue(DirectGatewayRoutes.approves(opened.plan.stream.url))
        coordinator!!.update(account.copy(baseUrl = "https://other.example"))
        runCurrent()
        assertFalse(DirectGatewayRoutes.approves(opened.plan.stream.url))
        assertNull(DirectGatewayRoutes.routeFor(opened.plan.stream.url))
        // Gone, not replaced: nothing about it is ignored.
        assertFalse(DirectGatewayRoutes.isRetired(opened.plan.stream.url))
    }
}

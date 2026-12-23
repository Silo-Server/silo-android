package org.siloserver.silo.common.direct

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.direct.ConnectionPath
import org.siloserver.direct.ErrorCode
import org.siloserver.direct.FailureReason
import org.siloserver.direct.Intent
import org.siloserver.direct.MediaTransport
import org.siloserver.direct.SiloDirectException
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.AuthRepository
import org.siloserver.silo.repository.MediaTransportAdvice
import org.siloserver.silo.repository.SignOutTarget

class SiloDirectCoordinatorTest {

    private val events = mutableListOf<String>()
    private val logs = mutableListOf<String>()
    private val clients = mutableListOf<FakeClient>()
    private val server = FakeServer()
    /** Thrown by the next creations, in order; an empty queue creates. */
    private val createFailures = ArrayDeque<Throwable>()
    private var creates = 0
    /** The client calls (`path`, `local`, `capability`) that throw. */
    private val failingCalls = mutableSetOf<String>()

    private val account = DirectAccount(
        entryId = "entry-1",
        localAccountId = "local-1",
        baseUrl = "https://silo.example/base",
        deviceId = "device-1",
        serverId = "server-1",
        userId = "user-1",
        profileId = "profile-1",
        signedIn = true,
    )

    private fun TestScope.coordinator(awaitsConnectionPath: Boolean = false) = SiloDirectCoordinator(
        scope = backgroundScope,
        clients = DirectClientFactory { key ->
            creates++
            createFailures.removeFirstOrNull()?.let { throw it }
            FakeClient(key).also {
                clients += it
                events += "create ${key.baseUrl}"
            }
        },
        server = server,
        log = { logs += it },
        awaitsConnectionPath = awaitsConnectionPath,
    )

    private fun TestScope.started(with: DirectAccount = account): SiloDirectCoordinator = coordinator().also {
        it.update(with)
        runCurrent()
    }

    private fun status(vararg actions: DirectAction, engine: String = "off") =
        DirectStatus(engine, "regular", "regular", "not_enrolled", emptyList(), actions.toList())

    private val enroll = DirectAction.Enroll("a1", "e1", "missing", "nodekey:" + "1".repeat(64), ConnectionPath.AUTOMATIC)
    private val replan = DirectPlanAction.Replan("p1", "plan-1", MediaTransport.REGULAR, true, FailureReason.PATH_LOST)

    // Client identity

    @Test
    fun `a signed-in account with every ID gets one client, set up and handed the document as fetched`() = runTest {
        val direct = coordinator()
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        direct.localRoute("entry-1")
        direct.update(account)
        runCurrent()

        val client = clients.single()
        assertEquals(DirectClientKey("https://silo.example/base", "device-1", directStorageKey("server-1", "user-1")), client.key)
        assertEquals(listOf("path direct_only", "local true", "capability $AVAILABLE"), client.calls)
        assertTrue(direct.state.value.hasClient)

        // Later changes reach the client that already exists.
        client.calls.clear()
        direct.connectionPath(ConnectionPath.AUTOMATIC, "local-1")
        direct.localRoute("entry-2")
        runCurrent()
        assertEquals(listOf("path ${ConnectionPath.AUTOMATIC.wire}", "local false"), client.calls)
    }

    @Test
    fun `a new device ID, server ID or account ID at the same address makes a new client`() = runTest {
        for (changed in listOf(account.copy(deviceId = "device-2"), account.copy(serverId = "server-2"), account.copy(userId = "user-2"))) {
            clients.clear()
            val direct = started()
            direct.update(changed)
            runCurrent()
            assertEquals(2, clients.size, "$changed")
            assertTrue(clients.first().closed)
            assertEquals(changed.deviceId, clients.last().key.deviceId)
            assertEquals(directStorageKey(changed.serverId!!, changed.userId!!), clients.last().key.storageKey)
        }
    }

    // Creation failures

    @Test
    fun `a native library that will not load turns Direct off for the process`() = runTest {
        createFailures += UnsatisfiedLinkError("libgojni.so")
        val direct = started()
        assertEquals("unsupported_abi", direct.state.value.reason)
        assertEquals(1, creates)

        // No account, foreground or capability event asks again, nor the server.
        val fetched = server.capabilityCalls
        direct.update(account.copy(deviceId = "device-2", serverId = "server-2"))
        direct.foreground()
        direct.invalidateCapability()
        runCurrent()
        assertEquals(1, creates)
        assertEquals(fetched, server.capabilityCalls)
        assertEquals("unsupported_abi", direct.state.value.reason)
    }

    // What makes a client

    @Test
    fun `a plain-HTTP server gets no client and no capability request`() = runTest {
        val direct = started(account.copy(baseUrl = "http://silo.lan"))
        direct.foreground()
        direct.networkAvailable()
        direct.noteIntent(Intent.PLAY)
        runCurrent()

        assertEquals(0, server.capabilityCalls)
        assertEquals(0, creates)
        assertEquals("not_https", direct.state.value.reason)
    }

    // Capability

    @Test
    fun `a document whose host is not ready is fetched again until the host is`() = runTest {
        server.capabilityAnswers += listOf(hostState("unavailable"), hostState("draining"), hostState("available"))
        started()
        assertEquals(1, server.capabilityCalls)
        assertEquals(1, creates)

        repeat(2) { read ->
            advanceTimeBy(SiloDirectCoordinator.HOST_READ_DELAY_MS)
            runCurrent()
            assertEquals(2 + read, server.capabilityCalls)
        }
        advanceTimeBy(10 * SiloDirectCoordinator.HOST_READ_DELAY_MS)
        runCurrent()
        assertEquals(3, server.capabilityCalls)
        assertEquals(1, creates)
    }

    @Test
    fun `a bundle call that throws costs that call only`() = runTest {
        failingCalls += listOf("path", "local", "capability")
        val direct = started()
        val client = clients.single()
        assertTrue(direct.state.value.hasClient)

        // The client is still observed and answered.
        server.enrollAnswer = EnrollAnswer.Ticket("ticket-1", 1L)
        client.out.emit(status(enroll))
        runCurrent()
        assertEquals("ticket e1 ticket-1 1", client.calls.last())
    }

    @Test
    fun `no ticket, node key, document or address reaches the log`() = runTest {
        val direct = started()
        val client = clients.single()
        server.enrollAnswer = EnrollAnswer.Ticket("ticket-secret", 1L)
        client.out.emit(status(enroll))
        runCurrent()
        server.enrollAnswer = EnrollAnswer.Problem("direct_device_limit")
        client.out.emit(status(enroll.copy(id = "a2", enrollId = "e2")))
        runCurrent()
        server.enrollFailure = IllegalStateException("https://silo.example/base refused nodekey:1")
        client.out.emit(status(enroll.copy(id = "a3", enrollId = "e3"), DirectAction.RefreshCapability("r1", "netmap", 409)))
        runCurrent()
        direct.signingOut("entry-1", "local-1") { true }

        assertTrue(logs.any { it.startsWith("enrolled") } && logs.any { it.startsWith("capability handed over") }, "$logs")
        for (secret in listOf("ticket-secret", "nodekey:", "silo.example", "available", "allowed")) {
            assertTrue(logs.none { secret in it }, "$secret in $logs")
        }
    }

    @Test
    fun `refresh_capability fetches the document again and hands the open client a refusing one as fetched`() = runTest {
        val direct = started()
        server.capabilityAnswers += CapabilityAnswer.Document("""{"state":"disabled","allowed":false}""")
        clients.single().out.emit(status(DirectAction.RefreshCapability("r1", "register", 409)))
        runCurrent()
        assertEquals(2, server.capabilityCalls)
        assertTrue(direct.state.value.hasClient)
        assertEquals("capability {\"state\":\"disabled\",\"allowed\":false}", clients.single().calls.last())
    }

    // Enroll

    @Test
    fun `an action is started once however many statuses list it`() = runTest {
        started()
        val client = clients.single()
        client.out.emit(status(enroll))
        runCurrent()
        client.out.emit(status(enroll, engine = "starting"))
        runCurrent()
        assertEquals(1, server.enrolls.size)

        // An ID that left the status is forgotten.
        client.out.emit(status())
        client.out.emit(status(enroll))
        runCurrent()
        assertEquals(2, server.enrolls.size)
    }

    @Test
    fun `a ticket is handed over with its enroll ID`() = runTest {
        server.enrollAnswer = EnrollAnswer.Ticket("ticket-1", 1_796_983_200_000L)
        started()
        clients.single().out.emit(status(enroll))
        runCurrent()

        assertEquals(listOf(enroll.nodeKey to ConnectionPath.AUTOMATIC), server.enrolls)
        assertEquals("ticket e1 ticket-1 1796983200000", clients.single().calls.last())
    }

    @Test
    fun `every enroll failure answers enrollFailed`() = runTest {
        for ((setup, expected) in listOf<Pair<(FakeServer) -> Unit, String>>(
            { it: FakeServer -> it.enrollAnswer = EnrollAnswer.Problem("direct_device_limit") } to "failed e1 direct_device_limit",
            { it: FakeServer -> it.enrollAnswer = EnrollAnswer.NoResponse } to "failed e1 ",
            // The server call or the login snapshot under it throws.
            { it: FakeServer -> it.enrollFailure = IllegalStateException("no login") } to "failed e1 ",
        )) {
            clients.clear()
            server.enrollFailure = null
            setup(server)
            started()
            clients.single().out.emit(status(enroll))
            runCurrent()
            assertEquals(expected, clients.single().calls.last())
        }
    }

    @Test
    fun `a refused ticket answers the enrollment once and the next action can enroll`() = runTest {
        server.enrollAnswer = EnrollAnswer.Ticket("ticket-1", 1L)
        started()
        val client = clients.single()
        client.ticketFailure = SiloDirectException(ErrorCode.INTERNAL)
        client.out.emit(status(enroll))
        runCurrent()
        client.out.emit(status(enroll, engine = "starting"))
        runCurrent()
        assertEquals(listOf("failed e1 "), client.calls.filter { it.startsWith("failed") })
        assertEquals(1, server.enrolls.size)

        client.ticketFailure = null
        client.out.emit(status(enroll.copy(id = "a2", enrollId = "e2")))
        runCurrent()
        assertEquals("ticket e2 ticket-1 1", client.calls.last())
    }

    @Test
    fun `an enrollment without the account's login waits for it`() = runTest {
        server.enrollAnswer = EnrollAnswer.NoLogin
        val direct = started()
        clients.single().out.emit(status(enroll))
        runCurrent()
        assertEquals(1, server.enrolls.size)

        server.enrollAnswer = EnrollAnswer.Ticket("ticket-1", 1L)
        direct.update(account.copy())
        runCurrent()
        assertEquals(2, server.enrolls.size)
        assertEquals("ticket e1 ticket-1 1", clients.single().calls.last())
    }

    // Plan actions

    @Test
    fun `a plan action seen before a handler is delivered to it once it registers, once`() = runTest {
        val direct = started()
        val client = clients.single()
        client.out.emit(status(replan, DirectAction.Unknown("u1", "teleport")))
        runCurrent()
        assertEquals(listOf("replan", "teleport"), direct.state.value.status?.actions?.map { it.type })

        val handled = mutableListOf<DirectPlanAction>()
        direct.planActionHandler = DirectPlanActionHandler { it, _ -> handled += it }
        runCurrent()
        assertEquals(listOf<DirectPlanAction>(replan), handled)

        // Neither a later status nor a second registration delivers it again.
        client.out.emit(status(replan, engine = "starting"))
        runCurrent()
        direct.planActionHandler = DirectPlanActionHandler { it, _ -> handled += it }
        runCurrent()
        assertEquals(listOf<DirectPlanAction>(replan), handled)
    }

    @Test
    fun `a plan action that leaves the status does not cancel its handler`() = runTest {
        val direct = started()
        val swapping = CompletableDeferred<Unit>()
        val finished = mutableListOf<String>()
        direct.planActionHandler = DirectPlanActionHandler { it, _ ->
            swapping.await()
            finished += it.id
        }
        val client = clients.single()
        client.out.emit(status(replan))
        runCurrent()

        // Opening the successor plan takes the replan out of the status.
        client.out.emit(status())
        runCurrent()
        swapping.complete(Unit)
        runCurrent()
        assertEquals(listOf("p1"), finished)
    }

    // Intents and identity

    @Test
    fun `intents reach the client only under its account's own login`() = runTest {
        val direct = coordinator()
        direct.noteIntent(Intent.DETAIL) // before any client: dropped
        direct.update(account)
        runCurrent()
        direct.noteIntent(Intent.PLAY)
        runCurrent()
        assertEquals("intent PLAY", clients.single().calls.last())

        // A borrowed identity is playing: the TV's own engine stays asleep.
        server.ownLogin = false
        direct.noteIntent(Intent.DETAIL)
        runCurrent()
        assertEquals("intent PLAY", clients.single().calls.last())
    }

    // Sign-out

    private suspend fun captureSignOutTarget(): SignOutTarget {
        val tokens = object : TokenManager by TokenManagerImpl() {
            override suspend fun snapshotCurrentScope() = own
            override suspend fun loginSessionId(serverId: String) = server.loginId
        }
        val http = HttpClient(MockEngine { error("Capturing a sign-out target sends no request") })
        return try {
            AuthRepository(AuthApi(http, ApiV2Gate.Unrestricted), tokens).captureSignOutTarget()
        } finally {
            http.close()
        }
    }

    @Test
    fun `sign-out withdraws, then closes, then discards the credentials`() = runTest {
        val direct = started()
        val target = captureSignOutTarget()
        val result = direct.signingOut("entry-1", "local-1", target) { events += "discard"; true }

        assertTrue(result)
        assertSame(target, server.withdrawTarget)
        assertEquals(listOf("withdraw", "close https://silo.example/base", "discard"), events.drop(1))
    }

    @Test
    fun `nothing acts for the account between stopping and closing`() = runTest {
        val direct = started()
        val client = clients.single()
        // An enrollment and a fetch are in flight when the sign-out starts.
        val enrolling = CompletableDeferred<EnrollAnswer>()
        server.enrollGate = enrolling
        client.out.emit(status(enroll))
        runCurrent()
        val fetching = CompletableDeferred<CapabilityAnswer>()
        server.capabilityGate = fetching
        direct.invalidateCapability()
        runCurrent()
        val handled = mutableListOf<DirectPlanAction>()
        direct.planActionHandler = DirectPlanActionHandler { it, _ -> handled += it }

        val withdrawing = CompletableDeferred<WithdrawAnswer>()
        server.withdrawGate = withdrawing
        backgroundScope.launch { direct.signingOut("entry-1", "local-1") { events += "discard"; true } }
        runCurrent()
        assertEquals("withdraw", events.last())
        client.calls.clear()

        // Mid-withdraw: the old answers land, a new enroll and a plan action arrive.
        enrolling.complete(EnrollAnswer.Ticket("ticket-1", 1L))
        fetching.complete(CapabilityAnswer.Document(AVAILABLE))
        server.enrollGate = null
        client.out.emit(status(enroll.copy(id = "a2", enrollId = "e2"), replan, DirectAction.RefreshCapability("r1", "netmap", 409)))
        direct.noteIntent(Intent.PLAY)
        direct.update(account.copy())
        runCurrent()

        assertEquals(emptyList(), client.calls)
        assertEquals(1, server.enrolls.size)
        assertEquals(2, server.capabilityCalls)
        assertEquals(emptyList(), handled)
        assertEquals(1, creates)

        withdrawing.complete(WithdrawAnswer.DONE)
        runCurrent()
        assertEquals(listOf("withdraw", "close https://silo.example/base", "discard"), events.drop(1))
    }

    @Test
    fun `a sign-out cancelled during the withdrawal closes its client and resumes the signed-in account`() = runTest {
        val direct = started()
        server.withdrawGate = CompletableDeferred()
        val signOut = backgroundScope.launch { direct.signingOut("entry-1", "local-1") { events += "discard"; true } }
        runCurrent()
        assertEquals("withdraw", events.last())

        signOut.cancel()
        runCurrent()
        assertTrue(clients.first().closed)
        assertFalse("discard" in events)
        assertEquals(2, clients.size)

        // The account is still signed in: its next client is the only one open.
        direct.update(account.copy())
        runCurrent()
        assertEquals(2, clients.size)
        assertEquals(1, clients.count { !it.closed })
    }

    @Test
    fun `a refused or failed credential discard restores Direct for the still signed-in account`() = runTest {
        val direct = started()
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        runCurrent()
        assertFalse(direct.signingOut("entry-1", "local-1") { false })
        runCurrent()
        assertTrue(clients.first().closed)
        assertEquals(2, clients.size)
        assertIs<MediaTransportAdvice.Send>(direct.mediaTransport(own))

        assertFailsWith<IllegalStateException> {
            direct.signingOut("entry-1", "local-1") { error("discard failed") }
        }
        runCurrent()
        assertTrue(clients[1].closed)
        assertEquals(3, clients.size)
        assertIs<MediaTransportAdvice.Send>(direct.mediaTransport(own))
    }

    @Test
    fun `a failed withdrawal and a failed close do not stop the sign-out`() = runTest {
        server.withdrawFailure = IllegalStateException("boom")
        val direct = started()
        clients.single().closeFailure = IllegalStateException("boom")
        direct.signingOut("entry-1", "local-1") { events += "discard"; true }
        assertEquals(listOf("withdraw", "discard"), events.drop(1))
    }

    @Test
    fun `a withdrawal that hangs is given up after the timeout`() = runTest {
        server.withdrawHangs = true
        val direct = started()
        val done = CompletableDeferred<Unit>()
        backgroundScope.launch { direct.signingOut("entry-1", "local-1") { events += "discard"; true }; done.complete(Unit) }
        advanceTimeBy(SiloDirectCoordinator.WITHDRAW_TIMEOUT_MS - 1)
        runCurrent()
        assertFalse(done.isCompleted)
        advanceTimeBy(2)
        runCurrent()
        assertTrue(done.isCompleted)
        assertEquals(listOf("withdraw", "close https://silo.example/base", "discard"), events.drop(1))
    }

    @Test
    fun `no client is made for the account while it signs out`() = runTest {
        val direct = started()
        direct.signingOut("entry-1", "local-1", captureSignOutTarget()) {
            // The registry still names the account until the discard is done.
            direct.update(account.copy())
            runCurrent()
            assertEquals(1, clients.size)
            events += "discard"
            true
        }
        runCurrent()
        assertEquals(1, clients.size)
        // The registry's next word decides.
        direct.update(account.copy(signedIn = false))
        runCurrent()
        assertEquals(1, clients.size)
        direct.update(account.copy())
        runCurrent()
        assertEquals(2, clients.size)
    }

    @Test
    fun `signing out another account leaves the client alone`() = runTest {
        val direct = started()
        direct.signingOut("entry-2", "local-9") { events += "discard"; true }
        assertEquals(listOf("discard"), events.drop(1))
        assertFalse(clients.single().closed)
    }

    private inner class FakeClient(val key: DirectClientKey) : DirectClient {
        val out = MutableSharedFlow<DirectStatus>(replay = 1)
        val calls = mutableListOf<String>()
        var closed = false
        var ticketFailure: Throwable? = null
        var closeFailure: Throwable? = null

        override val statuses: Flow<DirectStatus> get() = out

        private fun record(call: String, detail: String) {
            if (call in failingCalls) throw IllegalStateException("bundle bug")
            calls += "$call $detail"
        }

        override suspend fun setCapability(document: String) = record("capability", document)
        override fun setConnectionPath(path: ConnectionPath) = record("path", path.wire)
        override fun setLocalRoute(active: Boolean) = record("local", "$active")
        override fun setTicket(enrollId: String, ticket: String, expiresAtUnixMs: Long) {
            ticketFailure?.let { throw it }
            calls += "ticket $enrollId $ticket $expiresAtUnixMs"
        }
        override suspend fun enrollFailed(enrollId: String, code: String) { calls += "failed $enrollId $code" }
        override fun noteIntent(intent: Intent) { calls += "intent $intent" }
        var advice = DirectAdvice(MediaTransport.DIRECT, stop = false)
        var adviceFailure: Throwable? = null
        var current = status()
        override suspend fun mediaTransport(): DirectAdvice {
            calls += "transport"
            adviceFailure?.let { throw it }
            return advice
        }
        /**
         * Held open until completed, as a plan that goes live after its caller
         * was cancelled: like the bundle, the route is returned all the same.
         */
        var openGate: CompletableDeferred<Unit>? = null
        override suspend fun openPlan(plan: String, bearer: String): DirectRoute {
            if (closed) throw SiloDirectException(ErrorCode.CLOSED)
            openGate?.let { gate -> kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { gate.await() } }
            calls += "open $plan $bearer"
            return DirectRoute("gateway:$plan", "plan-1", org.siloserver.direct.PlanRoute.Executor.GATEWAY, MediaTransport.DIRECT, false)
        }
        override fun closePlan(route: DirectRoute) { calls += "closePlan ${route.plan}" }
        override fun updateAuthorization(route: DirectRoute, bearer: String) { calls += "authorize ${route.plan} $bearer" }
        /** Answers that reached this client after it closed: the coordinator should send none. */
        var answersAfterClose = 0
        private fun answered(call: String) {
            if (closed) {
                answersAfterClose++
                throw SiloDirectException(ErrorCode.CLOSED)
            }
            calls += call
        }
        override fun dismissAction(actionId: String, planId: String?) = answered("dismiss $actionId" + (planId?.let { " $it" } ?: ""))
        override fun sampleFailed(sampleId: String) = answered("sampleFailed $sampleId")
        override fun recordReading(reading: org.siloserver.direct.Reading) = answered("reading ${reading.sampleId} ${reading.kbps}")

        override suspend fun openProbe(sizeBytes: Long, bearer: String): DirectProbeUrl {
            calls += "openProbe $sizeBytes $bearer"
            return DirectProbeUrl("http://127.0.0.1:9/p/token")
        }
        override fun speedComparison() = DirectSpeedComparison(null, null)
        override fun status(): DirectStatus = current
        override suspend fun close() {
            closeFailure?.let { throw it }
            closed = true
            events += "close ${key.baseUrl}"
        }
    }

    // Playback

    private val own = org.siloserver.silo.network.AuthScopeSnapshot(
        serverId = "entry-1", profileId = "profile-1", serverUrl = "https://silo.example/base", profileToken = null, accountId = "local-1",
    )

    @Test
    fun `only the account's own durable login is advised, by the client that answers`() = runTest {
        val direct = started()
        val advice = direct.mediaTransport(own)
        assertTrue(advice is org.siloserver.silo.repository.MediaTransportAdvice.Send)
        assertEquals("direct", advice.transport)
        assertTrue((advice.binding as DirectBinding).client === clients.single())

        for (other in listOf(own.copy(credentialGenerationId = "borrowed"), own.copy(accountId = "local-2"), own.copy(serverId = "entry-2"))) {
            assertEquals(org.siloserver.silo.repository.MediaTransportAdvice.NotEligible, direct.mediaTransport(other))
        }
        assertEquals(1, clients.single().calls.count { it == "transport" })

        clients.single().advice = DirectAdvice(MediaTransport.REGULAR, stop = true)
        assertEquals(org.siloserver.silo.repository.MediaTransportAdvice.Stop, direct.mediaTransport(own))
        // A bundle failure costs that call: not eligible, and the coordinator carries on.
        clients.single().adviceFailure = SiloDirectException(ErrorCode.INTERNAL)
        assertEquals(org.siloserver.silo.repository.MediaTransportAdvice.NotEligible, direct.mediaTransport(own))
        assertTrue(direct.state.value.hasClient)
    }

    // Silo rule 5 with no usable client

    private val notEligible = org.siloserver.silo.repository.MediaTransportAdvice.NotEligible
    private val stop = org.siloserver.silo.repository.MediaTransportAdvice.Stop
    private val localOnly = org.siloserver.silo.repository.MediaTransportAdvice.LocalOnly

    @Test
    fun `a Direct-only start waits for its client to be decided, and no longer than the limit`() = runTest {
        // Decided while it waits: the client answers.
        val gate = CompletableDeferred<CapabilityAnswer>()
        server.capabilityGate = gate
        val direct = coordinator()
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        direct.update(account)
        runCurrent()
        assertEquals("checking_capability", direct.state.value.reason)
        val answered = async { direct.mediaTransport(own) }
        advanceTimeBy(4_000)
        assertFalse(answered.isCompleted)
        gate.complete(CapabilityAnswer.Document(AVAILABLE))
        runCurrent()
        assertTrue(answered.await() is org.siloserver.silo.repository.MediaTransportAdvice.Send)

        // Never decided: Stop once the limit has passed, and not before.
        server.capabilityGate = CompletableDeferred()
        val stuck = coordinator()
        stuck.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        stuck.update(account.copy(deviceId = "device-2"))
        runCurrent()
        val waited = async { stuck.mediaTransport(own) }
        advanceTimeBy(SiloDirectCoordinator.DECISION_WAIT_MS - 1)
        assertFalse(waited.isCompleted)
        // Then, off its Local route, it waits for that too.
        advanceTimeBy(SiloDirectCoordinator.LOCAL_ROUTE_WAIT_MS)
        assertFalse(waited.isCompleted)
        advanceTimeBy(2)
        assertEquals(stop, waited.await())
    }

    @Test
    fun `a start whose server cannot serve Direct never asks the client, and a Direct-only device follows rule 5`() = runTest {
        // A client exists and would say direct.
        val direct = started()
        fun asked() = clients.single().calls.count { it == "transport" }
        assertEquals(notEligible, direct.mediaTransportWithoutDirect(own))
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        runCurrent()
        assertEquals(stop, direct.mediaTransportWithoutDirect(own))
        direct.localRoute("entry-1")
        runCurrent()
        assertEquals(localOnly, direct.mediaTransportWithoutDirect(own))
        assertEquals(notEligible, direct.mediaTransportWithoutDirect(own.copy(credentialGenerationId = "borrowed")))
        assertEquals(0, asked())
        // The ordinary question does reach it.
        direct.mediaTransport(own)
        assertEquals(1, asked())
    }

    @Test
    fun `a start right after an account switch waits for the new account's own stored path`() = runTest {
        val first = account.copy(baseUrl = "http://silo.lan")
        val second = first.copy(localAccountId = "local-2")
        val asSecond = own.copy(accountId = "local-2")
        for (withoutDirect in listOf(false, true)) {
            val direct = coordinator(awaitsConnectionPath = true)
            suspend fun ask(scope: org.siloserver.silo.network.AuthScopeSnapshot) =
                if (withoutDirect) direct.mediaTransportWithoutDirect(scope) else direct.mediaTransport(scope)
            direct.localRoute("entry-1")
            direct.update(first)
            direct.connectionPath(ConnectionPath.AUTOMATIC, "local-1")
            runCurrent()
            // The account's own value is held: no wait.
            assertEquals(notEligible to 0L, timed { ask(own) }, "without Direct: $withoutDirect")
            // Switched to a Direct-only account: the first account's Automatic is still held.
            direct.update(second)
            runCurrent()
            val switched = async { timed { ask(asSecond) } }
            advanceTimeBy(1_000)
            assertFalse(switched.isCompleted, "without Direct: $withoutDirect")
            direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-2")
            runCurrent()
            // It follows the new account's value, as soon as it comes.
            assertEquals(localOnly to 1_000L, switched.await(), "without Direct: $withoutDirect")
            // The new account's value comes before the account itself: the start waits for both.
            direct.update(first)
            direct.connectionPath(ConnectionPath.AUTOMATIC, "local-1")
            runCurrent()
            direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-2")
            runCurrent()
            val early = async { timed { ask(asSecond) } }
            advanceTimeBy(1_000)
            assertFalse(early.isCompleted, "without Direct: $withoutDirect")
            direct.update(second)
            runCurrent()
            assertEquals(localOnly to 1_000L, early.await(), "without Direct: $withoutDirect")
            // The value never comes for a third account: Stop at the wait's limit.
            direct.update(first.copy(localAccountId = "local-3"))
            runCurrent()
            assertEquals(
                stop to SiloDirectCoordinator.DECISION_WAIT_MS,
                timed { ask(own.copy(accountId = "local-3")) },
                "without Direct: $withoutDirect",
            )
        }
    }

    @Test
    fun `a Direct-only device with no client answers LocalOnly on its account's Local route, else Stop`() = runTest {
        // A plain-HTTP server: decided, with no client.
        val direct = started(account.copy(baseUrl = "http://silo.lan"))
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        runCurrent()
        assertEquals(stop, direct.mediaTransport(own))
        direct.localRoute("entry-1")
        runCurrent()
        assertEquals(localOnly, direct.mediaTransport(own))
        // Another server's route is not this account's.
        direct.localRoute("entry-2")
        runCurrent()
        assertEquals(stop, direct.mediaTransport(own))
        // Another identity, or a borrowed one, is not this account's own login.
        direct.localRoute("entry-1")
        runCurrent()
        for (other in listOf(own.copy(credentialGenerationId = "borrowed"), own.copy(accountId = "local-2"), own.copy(serverId = "entry-2"))) {
            assertEquals(notEligible, direct.mediaTransport(other))
        }
        // An Automatic device plays as before Silo Direct.
        direct.connectionPath(ConnectionPath.AUTOMATIC, "local-1")
        runCurrent()
        assertEquals(notEligible, direct.mediaTransport(own))
        assertTrue(clients.isEmpty())
    }

    /** [answer]'s result and the virtual time it took. */
    private suspend fun TestScope.timed(answer: suspend () -> org.siloserver.silo.repository.MediaTransportAdvice): Pair<org.siloserver.silo.repository.MediaTransportAdvice, Long> {
        val start = currentTime
        return answer() to currentTime - start
    }

    /** Asks [answer] off the Local route, and brings [route] after [afterMs]; the result and when it came. */
    private suspend fun TestScope.routeComes(
        direct: SiloDirectCoordinator,
        route: String?,
        afterMs: Long = 2_000,
        answer: suspend () -> org.siloserver.silo.repository.MediaTransportAdvice,
    ): Pair<org.siloserver.silo.repository.MediaTransportAdvice, Long> {
        direct.localRoute(null)
        runCurrent()
        val start = currentTime
        val answered = async { answer() }
        advanceTimeBy(afterMs)
        assertFalse(answered.isCompleted, "it waits for the route")
        direct.localRoute(route)
        runCurrent()
        val advice = answered.await()
        return advice to currentTime - start
    }

    @Test
    fun `a Direct-only start with no client waits for its account's Local route, at most the limit`() = runTest {
        // A plain-HTTP server, just launched: no client, and no Local route yet.
        val direct = started(account.copy(baseUrl = "http://silo.lan"))
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        runCurrent()
        // The route comes within the limit: LocalOnly at that moment.
        assertEquals(localOnly to 2_000L, routeComes(direct, "entry-1") { direct.mediaTransport(own) })
        // It never comes: Stop at the limit, not before.
        direct.localRoute(null)
        runCurrent()
        val waited = async { direct.mediaTransport(own) }
        advanceTimeBy(SiloDirectCoordinator.LOCAL_ROUTE_WAIT_MS - 1)
        assertFalse(waited.isCompleted)
        advanceTimeBy(2)
        assertEquals(stop, waited.await())
        // Another server's route is not this account's: still Stop at the limit.
        assertEquals(stop to SiloDirectCoordinator.LOCAL_ROUTE_WAIT_MS, routeComes(direct, "entry-2") { direct.mediaTransport(own) })
        // Already on the route: no wait.
        direct.localRoute("entry-1")
        runCurrent()
        assertEquals(localOnly to 0L, timed { direct.mediaTransport(own) })
        // An Automatic device never waits.
        direct.localRoute(null)
        direct.connectionPath(ConnectionPath.AUTOMATIC, "local-1")
        runCurrent()
        assertEquals(notEligible to 0L, timed { direct.mediaTransport(own) })
    }

    @Test
    fun `a Local route wait never takes a different account's setting for the original start`() = runTest {
        val direct = coordinator(awaitsConnectionPath = true)
        direct.update(account.copy(baseUrl = "http://silo.lan"))
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        runCurrent()
        val ordinary = async { timed { direct.mediaTransport(own) } }
        val withoutDirect = async { timed { direct.mediaTransportWithoutDirect(own) } }
        advanceTimeBy(1_000)
        assertFalse(ordinary.isCompleted)
        assertFalse(withoutDirect.isCompleted)
        direct.connectionPath(ConnectionPath.AUTOMATIC, "local-2")
        runCurrent()
        assertEquals(stop to 1_000L, ordinary.await())
        assertEquals(stop to 1_000L, withoutDirect.await())

        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        runCurrent()
        assertEquals(localOnly to 2_000L, routeComes(direct, "entry-1") { direct.mediaTransport(own) })
        assertEquals(localOnly to 2_000L, routeComes(direct, "entry-1") { direct.mediaTransportWithoutDirect(own) })
    }

    @Test
    fun `a Direct-only start after a failed capability fetch fetches it once more, shared by the starts waiting`() = runTest {
        server.capabilityAnswers += CapabilityAnswer.Failed("offline")
        val direct = coordinator()
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        direct.update(account)
        runCurrent()
        assertEquals("capability_failed", direct.state.value.reason)
        assertEquals(1, server.capabilityCalls)
        val gate = CompletableDeferred<CapabilityAnswer>()
        server.capabilityGate = gate
        val first = async { direct.mediaTransport(own) }
        runCurrent()
        assertEquals(2, server.capabilityCalls)
        // A second start while the first waits shares its fetch.
        val second = async { direct.mediaTransport(own) }
        advanceTimeBy(1_000)
        assertEquals(2, server.capabilityCalls)
        assertFalse(first.isCompleted)
        gate.complete(CapabilityAnswer.Document(AVAILABLE))
        runCurrent()
        // A client came, and answers both.
        assertTrue(first.await() is org.siloserver.silo.repository.MediaTransportAdvice.Send)
        assertTrue(second.await() is org.siloserver.silo.repository.MediaTransportAdvice.Send)
        assertEquals(1, clients.size)
    }

    @Test
    fun `a plan opens, re-authorizes and closes on the client that answered and never on a newer one`() = runTest {
        val direct = started()
        val binding = (direct.mediaTransport(own) as org.siloserver.silo.repository.MediaTransportAdvice.Send).binding
        val first = clients.single()
        val handle = direct.openPlan(binding, "plan-json", "bearer-1")
        assertEquals("gateway:plan-json", handle.route.plan)
        assertTrue(direct.updateAuthorization(handle, "bearer-2"))
        direct.closePlan(handle)
        runCurrent()
        assertEquals(listOf("open plan-json bearer-1", "authorize gateway:plan-json bearer-2", "closePlan gateway:plan-json"),
            first.calls.filter { it.startsWith("open") || it.startsWith("authorize") || it.startsWith("closePlan") })

        // A new client for the account: the old binding and handle reach nothing.
        direct.update(account.copy(deviceId = "device-2"))
        runCurrent()
        val second = clients.last()
        assertTrue(first !== second)
        val refused = runCatching { direct.openPlan(binding, "plan-json", "bearer-3") }.exceptionOrNull()
        assertEquals(ErrorCode.CLOSED, (refused as SiloDirectException).code)
        assertFalse(direct.updateAuthorization(handle, "bearer-3"))
        direct.closePlan(handle)
        direct.dismissPlanActions(binding, "plan-1")
        runCurrent()
        assertTrue(second.calls.none { it.startsWith("open") || it.startsWith("authorize") || it.startsWith("closePlan") || it.startsWith("dismiss") })
        assertEquals(1, first.calls.count { it.startsWith("closePlan") })
    }

    @Test
    fun `a route that goes live after its caller was cancelled is closed, never dropped`() = runTest {
        val direct = started()
        val binding = (direct.mediaTransport(own) as org.siloserver.silo.repository.MediaTransportAdvice.Send).binding
        val client = clients.single()
        val gate = CompletableDeferred<Unit>()
        client.openGate = gate
        var outcome: Throwable? = null
        val opening = launch { outcome = runCatching { direct.openPlan(binding, "plan-json", "bearer") }.exceptionOrNull() }
        runCurrent()
        opening.cancel()
        gate.complete(Unit)
        runCurrent()
        // Said so: the plan had gone live, so the bundle closed the route it replaced.
        assertTrue(outcome is org.siloserver.silo.common.player.LiveRouteCancellation)
        assertEquals(listOf("open plan-json bearer", "closePlan gateway:plan-json"),
            client.calls.filter { it.startsWith("open") || it.startsWith("closePlan") })
    }

    @Test
    fun `a route that goes live after its client was replaced is refused`() = runTest {
        val direct = started()
        val binding = (direct.mediaTransport(own) as org.siloserver.silo.repository.MediaTransportAdvice.Send).binding
        val first = clients.single()
        val gate = CompletableDeferred<Unit>()
        first.openGate = gate
        var outcome: Throwable? = null
        launch { outcome = runCatching { direct.openPlan(binding, "plan-json", "bearer") }.exceptionOrNull() }
        runCurrent()
        direct.update(account.copy(serverId = "server-2"))
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(ErrorCode.CLOSED, (outcome as SiloDirectException).code)
    }

    @Test
    fun `waiting for a client to go ends when it is replaced`() = runTest {
        val direct = started()
        val binding = (direct.mediaTransport(own) as org.siloserver.silo.repository.MediaTransportAdvice.Send).binding as DirectBinding
        var gone = false
        val waiting = launch { direct.awaitGone(binding); gone = true }
        runCurrent()
        assertFalse(gone)

        direct.update(account.copy(baseUrl = "https://other.example"))
        runCurrent()
        assertTrue(gone)
        waiting.join()
    }

    @Test
    fun `the recovery actions the bundle raised for a plan are dismissed, read from its status now`() = runTest {
        val direct = started()
        val binding = (direct.mediaTransport(own) as org.siloserver.silo.repository.MediaTransportAdvice.Send).binding
        val client = clients.single()
        client.current = status(
            replan,
            DirectPlanAction.Replan("p2", "plan-2", MediaTransport.REGULAR, false, FailureReason.NO_PATH),
            DirectPlanAction.StopDirectOnly("s1", "plan-1", FailureReason.NO_PATH),
            enroll,
        )
        direct.dismissPlanActions(binding, "plan-1")
        assertEquals(listOf("dismiss p1", "dismiss s1"), client.calls.filter { it.startsWith("dismiss") })
    }

    @Test
    fun `answers to an action reach the client that raised it and never a newer one`() = runTest {
        val direct = started()
        val first = clients.single()
        var origin: DirectBinding? = null
        direct.planActionHandler = DirectPlanActionHandler { _, from -> origin = from }
        first.out.emit(status(replan))
        runCurrent()
        val from = checkNotNull(origin)
        val reading = org.siloserver.direct.Reading(
            org.siloserver.direct.Reading.Transport.REGULAR, 8_000, 1_000_000, 1_000, 1L, 1,
            org.siloserver.direct.Reading.Source.SAMPLE, org.siloserver.direct.Reading.HttpProtocol.H1, false, "sample-1",
        )

        assertTrue(direct.dismissAction(from, "p1"))
        assertTrue(direct.sampleFailed(from, "sample-1"))
        assertTrue(direct.recordReading(from, reading))
        assertEquals(listOf("dismiss p1", "sampleFailed sample-1", "reading sample-1 8000"), first.calls.takeLast(3))

        // A new client for a new address: the old action's answers go nowhere.
        direct.update(account.copy(baseUrl = "https://other.example"))
        runCurrent()
        val second = clients.last()
        assertFalse(direct.dismissAction(from, "p1", "plan-1"))
        assertFalse(direct.sampleFailed(from, "sample-1"))
        assertFalse(direct.recordReading(from, reading))
        assertTrue(second.calls.none { it.startsWith("dismiss") || it.startsWith("sample") || it.startsWith("reading") })
        assertEquals(3, first.calls.count { it.startsWith("dismiss") || it.startsWith("sample") || it.startsWith("reading") })
        // Not even the closed client it came from is called.
        assertEquals(0, first.answersAfterClose)
    }

    private inner class FakeServer : DirectServer {
        val capabilityAnswers = ArrayDeque<CapabilityAnswer>()
        var capabilityGate: CompletableDeferred<CapabilityAnswer>? = null
        var capabilityCalls = 0
        var enrollAnswer: EnrollAnswer = EnrollAnswer.NoResponse
        var enrollGate: CompletableDeferred<EnrollAnswer>? = null
        var enrollFailure: Throwable? = null
        val enrolls = mutableListOf<Pair<String, ConnectionPath>>()
        var withdrawFailure: Exception? = null
        var withdrawHangs = false
        var withdrawGate: CompletableDeferred<WithdrawAnswer>? = null
        var withdrawTarget: SignOutTarget? = null
        var ownLogin = true
        val loginId = "login-1"

        override suspend fun capability(account: DirectAccount): CapabilityAnswer {
            capabilityCalls++
            capabilityGate?.let { gate -> capabilityGate = null; return gate.await() }
            return capabilityAnswers.removeFirstOrNull() ?: CapabilityAnswer.Document(AVAILABLE)
        }

        override suspend fun enroll(account: DirectAccount, nodeKey: String, connectionPath: ConnectionPath): EnrollAnswer {
            enrolls += nodeKey to connectionPath
            enrollFailure?.let { throw it }
            return enrollGate?.await() ?: enrollAnswer
        }

        override suspend fun withdraw(account: DirectAccount, signOutTarget: SignOutTarget?): WithdrawAnswer {
            events += "withdraw"
            withdrawTarget = signOutTarget
            withdrawFailure?.let { throw it }
            if (withdrawHangs) awaitCancellation()
            return withdrawGate?.await() ?: WithdrawAnswer.DONE
        }

        override suspend fun identify(account: DirectAccount) = IdentityAnswer.UNKNOWN

        override suspend fun isOwnLogin(account: DirectAccount): Boolean = ownLogin

        override suspend fun hasReplacementLogin(account: DirectAccount, retired: SignOutTarget): Boolean =
            ownLogin && !retired.isSavedLogin(account.entryId, account.localAccountId, loginId)
    }

    // Speed tests (contract v1 step 10)

    @Test
    fun `a Direct speed leg runs only for the account's own login off the Local route, and asks the bundle nothing otherwise`() = runTest {
        val direct = started()
        assertTrue(direct.runsDirectSpeedLeg(own))
        for (other in listOf(own.copy(credentialGenerationId = "borrowed"), own.copy(accountId = "local-2"))) {
            assertFalse(direct.runsDirectSpeedLeg(other))
            assertEquals(DirectProbeOpening.NoLeg, direct.openSpeedProbe(other, 1, "bearer"))
        }
        direct.localRoute("entry-1")
        runCurrent()
        assertFalse(direct.runsDirectSpeedLeg(own))
        assertEquals(DirectProbeOpening.NoLeg, direct.openSpeedProbe(own, 1, "bearer"))
        assertTrue(clients.single().calls.none { it.startsWith("openProbe") })

        direct.localRoute(null)
        runCurrent()
        val opened = assertIs<DirectProbeOpening.Opened>(direct.openSpeedProbe(own, 500, "bearer"))
        assertEquals("http://127.0.0.1:9/p/token", opened.probe.url)
        assertEquals(listOf("openProbe 500 bearer"), clients.single().calls.filter { it.startsWith("openProbe") })
    }

    private companion object {
        const val AVAILABLE = """{"state":"available","allowed":true,"hosts":[]}"""

        /** What a server offers while its engine lease is not free yet after a restart. */
        fun hostState(state: String) = CapabilityAnswer.Document(
            """{"state":"available","allowed":true,"hosts":[{"host_id":"api","state":"$state"}]}""",
        )
    }
}

package org.siloserver.silo.common.direct

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeTrue
import org.siloserver.direct.ConnectionPath
import org.siloserver.direct.ErrorCode
import org.siloserver.direct.FailureReason
import org.siloserver.direct.Intent
import org.siloserver.direct.MediaTransport
import org.siloserver.direct.SiloDirectException
import org.siloserver.silo.common.BuildConfig
import org.siloserver.silo.common.profiles.InMemoryPrefs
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
    private var handoverGate: CompletableDeferred<Unit>? = null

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
    }

    @Test
    fun `no client while the server ID or account ID is missing`() = runTest {
        val direct = coordinator()
        direct.update(account.copy(serverId = null))
        runCurrent()
        assertTrue(clients.isEmpty())
        assertEquals("missing_server_id", direct.state.value.reason)

        direct.update(account.copy(userId = null))
        runCurrent()
        assertTrue(clients.isEmpty())
        assertEquals("missing_account_id", direct.state.value.reason)

        direct.update(account)
        runCurrent()
        assertEquals(1, clients.size)
    }

    @Test
    fun `a change of address closes the old client before the next is made`() = runTest {
        val direct = started()
        direct.update(account.copy(baseUrl = "https://other.example"))
        runCurrent()

        assertEquals(listOf("create https://silo.example/base", "close https://silo.example/base", "create https://other.example"), events)
        assertEquals(2, clients.size)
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

    @Test
    fun `a profile change keeps the client and fetches the document again`() = runTest {
        val direct = started()
        direct.update(account.copy(profileId = "profile-2"))
        runCurrent()

        assertEquals(1, clients.size)
        assertEquals(2, clients.single().calls.count { it.startsWith("capability") })
    }

    @Test
    fun `the connection path and the local route reach a client that already exists`() = runTest {
        val direct = started()
        val client = clients.single()
        client.calls.clear()

        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        direct.localRoute("entry-1")
        runCurrent()
        direct.localRoute("entry-2")
        runCurrent()

        assertEquals(listOf("path direct_only", "local true", "local false"), client.calls)
    }

    @Test
    fun `signing out or a refused session closes the client`() = runTest {
        val direct = started()
        direct.update(account.copy(signedIn = false))
        runCurrent()

        assertTrue(clients.single().closed)
        assertFalse(direct.state.value.hasClient)
        assertEquals("signed_out", direct.state.value.reason)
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

    @Test
    fun `a failed creation is not tried again until the client identity changes`() = runTest {
        createFailures += listOf(IllegalStateException("boom"), SiloDirectException(ErrorCode.INVALID_ARGUMENT))
        val direct = started()
        assertEquals("create_failed", direct.state.value.reason)

        direct.update(account.copy())
        direct.foreground()
        direct.invalidateCapability()
        runCurrent()
        assertEquals(1, creates)

        direct.update(account.copy(deviceId = "device-2"))
        runCurrent()
        assertEquals(2, creates)
        assertEquals("create_failed_invalid_argument", direct.state.value.reason)

        direct.update(account.copy(deviceId = "device-3"))
        runCurrent()
        assertEquals(3, creates)
        assertTrue(direct.state.value.hasClient)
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

    @Test
    fun `a document that is not available or not allowed makes no client`() = runTest {
        for ((document, reason) in listOf(
            """{"state":"disabled","allowed":false}""" to "capability_unavailable",
            """{"state":"not_configured","allowed":false}""" to "capability_unavailable",
            """{"state":"available","allowed":false}""" to "capability_not_allowed",
            """{"state":"available","allowed":"true"}""" to "capability_not_allowed",
            "not json" to "capability_unreadable",
        )) {
            server.capabilityAnswers += CapabilityAnswer.Document(document)
            val direct = started()
            assertEquals(0, creates, document)
            assertEquals(reason, direct.state.value.reason, document)
        }
    }

    @Test
    fun `once a client exists every document reaches it as fetched`() = runTest {
        val direct = started()
        server.capabilityAnswers += CapabilityAnswer.Document("""{"state":"disabled","allowed":false}""")
        direct.foreground()
        runCurrent()

        assertTrue(direct.state.value.hasClient)
        assertEquals("capability {\"state\":\"disabled\",\"allowed\":false}", clients.single().calls.last())
    }

    @Test
    fun `Direct turned on later is found on the next foreground`() = runTest {
        server.capabilityAnswers += CapabilityAnswer.Document("""{"state":"disabled","allowed":false}""")
        val direct = started()
        assertEquals(0, creates)
        direct.foreground()
        runCurrent()
        assertEquals(1, creates)
    }

    @Test
    fun `a server without the capability operation is asked again on the next foreground only`() = runTest {
        server.capabilityAnswers += CapabilityAnswer.Unsupported
        val direct = started()
        assertEquals("server_unsupported", direct.state.value.reason)

        direct.invalidateCapability()
        direct.networkAvailable()
        direct.update(account.copy(profileId = "profile-2"))
        runCurrent()
        assertEquals(1, server.capabilityCalls)
        assertEquals(0, creates)

        // The 404 was a restarting server's proxy, or the server was updated since.
        direct.foreground()
        runCurrent()
        assertEquals(2, server.capabilityCalls)
        assertEquals(1, creates)
    }

    @Test
    fun `a server without the identity operation is asked again on the next foreground only`() = runTest {
        server.identifyAnswer = IdentityAnswer.UNSUPPORTED
        val direct = started(account.copy(serverId = null))
        assertEquals(1, server.identifyCalls)
        assertEquals("server_unsupported", direct.state.value.reason)

        direct.update(account.copy(serverId = null, profileId = "profile-2"))
        runCurrent()
        assertEquals(1, server.identifyCalls)

        direct.foreground()
        runCurrent()
        assertEquals(2, server.identifyCalls)
        assertEquals("server_unsupported", direct.state.value.reason)
        assertEquals(0, server.capabilityCalls)
    }

    @Test
    fun `an unanswered identity request is made again on the next foreground only`() = runTest {
        server.identifyAnswer = IdentityAnswer.UNKNOWN
        val direct = started(account.copy(serverId = null))
        direct.update(account.copy(serverId = null, profileId = "profile-2"))
        runCurrent()
        assertEquals(1, server.identifyCalls)

        direct.foreground()
        runCurrent()
        assertEquals(2, server.identifyCalls)
        assertEquals("missing_server_id", direct.state.value.reason)
    }

    @Test
    fun `no document is fetched without a profile`() = runTest {
        val direct = started(account.copy(profileId = null))
        assertEquals(0, server.capabilityCalls)
        assertEquals("no_profile", direct.state.value.reason)
    }

    // Capability

    @Test
    fun `a 503 with Retry-After is tried once more after the wait`() = runTest {
        server.capabilityAnswers += listOf(CapabilityAnswer.RetryAfter(5), CapabilityAnswer.RetryAfter(5))
        val direct = coordinator()
        direct.update(account)
        advanceTimeBy(4_000)
        assertEquals(1, server.capabilityCalls)
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(2, server.capabilityCalls)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(2, server.capabilityCalls)
        assertTrue(clients.isEmpty())
    }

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
    fun `a host that stays unavailable is asked for a limited number of times, and again on the next foreground`() = runTest {
        val reads = 1 + SiloDirectCoordinator.MAX_HOST_READS
        repeat(4 * reads) { server.capabilityAnswers += hostState("unavailable") }
        val direct = started()
        advanceTimeBy(20 * SiloDirectCoordinator.HOST_READ_DELAY_MS)
        runCurrent()
        assertEquals(reads, server.capabilityCalls)

        direct.foreground()
        advanceTimeBy(20 * SiloDirectCoordinator.HOST_READ_DELAY_MS)
        runCurrent()
        assertEquals(2 * reads, server.capabilityCalls)
    }

    @Test
    fun `a sign-out ends the wait for a host that is not ready`() = runTest {
        repeat(3) { server.capabilityAnswers += hostState("unavailable") }
        val direct = started()
        direct.update(null)
        advanceTimeBy(5 * SiloDirectCoordinator.HOST_READ_DELAY_MS)
        runCurrent()
        assertEquals(1, server.capabilityCalls)
    }

    @Test
    fun `a network that comes up after a failed fetch fetches again`() = runTest {
        server.capabilityAnswers += CapabilityAnswer.Failed("unreachable")
        val direct = started()
        assertEquals(0, creates)
        assertEquals("capability_failed", direct.state.value.reason)

        direct.networkAvailable()
        runCurrent()
        assertEquals(2, server.capabilityCalls)
        assertEquals(1, creates)

        // After a fetch that was answered, a network change fetches nothing.
        direct.networkAvailable()
        runCurrent()
        assertEquals(2, server.capabilityCalls)
    }

    @Test
    fun `a 503 refused twice is fetched again when the network comes up`() = runTest {
        server.capabilityAnswers += listOf(CapabilityAnswer.RetryAfter(5), CapabilityAnswer.RetryAfter(5))
        val direct = started()
        advanceTimeBy(5_001)
        runCurrent()
        assertEquals(2, server.capabilityCalls)
        assertEquals("capability_failed", direct.state.value.reason)

        direct.networkAvailable()
        runCurrent()
        assertEquals(3, server.capabilityCalls)
        assertTrue(direct.state.value.hasClient)
    }

    @Test
    fun `a foreground return during a fetch starts no second one`() = runTest {
        server.capabilityGate = CompletableDeferred()
        val direct = started()
        direct.foreground()
        runCurrent()
        assertEquals(1, server.capabilityCalls)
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
    fun `refresh_capability fetches the document again`() = runTest {
        started()
        clients.single().out.emit(status(DirectAction.RefreshCapability("r1", "register", 409)))
        runCurrent()
        assertEquals(2, server.capabilityCalls)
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
            { it: FakeServer -> it.enrollAnswer = EnrollAnswer.Problem("direct_node_key_conflict") } to "failed e1 direct_node_key_conflict",
            { it: FakeServer -> it.enrollAnswer = EnrollAnswer.Problem("session_expired") } to "failed e1 session_expired",
            { it: FakeServer -> it.enrollAnswer = EnrollAnswer.NoResponse } to "failed e1 ",
            // The server call or the login snapshot under it throws.
            { it: FakeServer -> it.enrollFailure = IllegalStateException("no login") } to "failed e1 ",
            { it: FakeServer -> it.enrollFailure = SecurityException("keystore") } to "failed e1 ",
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
    fun `an enrollment whose action leaves the status is cancelled`() = runTest {
        val answer = CompletableDeferred<EnrollAnswer>()
        server.enrollGate = answer
        started()
        val client = clients.single()
        client.out.emit(status(enroll))
        runCurrent()
        assertEquals(1, server.enrolls.size)

        client.out.emit(status())
        runCurrent()
        assertTrue(server.enrollCancelled)
        answer.complete(EnrollAnswer.Ticket("ticket-1", 1L))
        runCurrent()
        assertTrue(client.calls.none { it.startsWith("ticket") || it.startsWith("failed") })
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
    fun `a stale answer is dropped`() = runTest {
        server.enrollAnswer = EnrollAnswer.Ticket("ticket-1", 1L)
        started()
        val client = clients.single()
        client.ticketFailure = SiloDirectException(ErrorCode.STALE)
        client.out.emit(status(enroll))
        runCurrent()

        // Nothing more is called for it, and the next action is still answered.
        assertEquals(1, server.enrolls.size)
        assertTrue(client.calls.none { it.startsWith("failed") })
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
    fun `a handler that throws does not stop later actions`() = runTest {
        val direct = started()
        val handled = mutableListOf<String>()
        direct.planActionHandler = DirectPlanActionHandler { it, _ ->
            handled += it.id
            if (it.id == "p1") throw IllegalStateException("player gone")
        }
        val client = clients.single()
        client.out.emit(status(replan))
        runCurrent()
        val sample = DirectPlanAction.RegularSample("s1", "sample-1", "plan-1", 1_000, 2_000, false)
        server.enrollAnswer = EnrollAnswer.Ticket("ticket-1", 1L)
        client.out.emit(status(replan, sample, enroll))
        runCurrent()

        assertEquals(listOf("p1", "s1"), handled)
        assertEquals("ticket e1 ticket-1 1", client.calls.last())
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
    fun `a refused sign-out cannot restore Direct without the account's own login`() = runTest {
        val direct = started()
        assertFalse(direct.signingOut("entry-1", "local-1") {
            server.ownLogin = false
            false
        })
        runCurrent()
        assertTrue(clients.single().closed)
        assertFalse(direct.state.value.hasClient)
    }

    @Test
    fun `a close that fails stops neither the sign-out nor the next account`() = runTest {
        val direct = started()
        clients.single().closeFailure = IllegalStateException("boom")
        direct.update(account.copy(baseUrl = "https://other.example"))
        runCurrent()
        assertEquals("https://other.example", clients.last().key.baseUrl)
        assertTrue(direct.state.value.hasClient)

        clients.last().closeFailure = IllegalStateException("boom")
        direct.signingOut("entry-1", "local-1") { events += "discard"; true }
        assertEquals("discard", events.last())
        assertEquals("signing_out", direct.state.value.reason)
    }

    @Test
    fun `a failed withdrawal does not stop the sign-out`() = runTest {
        server.withdrawFailure = IllegalStateException("boom")
        val direct = started()
        direct.signingOut("entry-1", "local-1") { events += "discard"; true }
        assertEquals(listOf("withdraw", "close https://silo.example/base", "discard"), events.drop(1))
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
    fun `a replacement login published during successful sign-out gets Direct without another update`() = runTest {
        val direct = started()
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, account.localAccountId)
        runCurrent()
        val leaving = captureSignOutTarget()
        val result = direct.signingOut("entry-1", "local-1", leaving) {
            // The old login was cleared and its successor has already published the same saved account.
            server.loginId = "login-2"
            direct.update(account.copy())
            runCurrent()
            assertTrue(clients.single().closed)
            assertFalse(direct.state.value.hasClient)
            true
        }
        runCurrent()
        assertTrue(result)
        assertEquals(2, clients.size)
        val advice = assertIs<MediaTransportAdvice.Send>(direct.mediaTransport(own))
        assertSame(clients.last(), (advice.binding as DirectBinding).client)
        assertTrue(advice.binding.isLive)
    }

    @Test
    fun `an account without a client sends no withdrawal`() = runTest {
        val direct = started(account.copy(baseUrl = "http://silo.lan"))
        direct.signingOut("entry-1", "local-1") { events += "discard"; true }
        assertEquals(listOf("discard"), events)
    }

    @Test
    fun `signing out another account leaves the client alone`() = runTest {
        val direct = started()
        direct.signingOut("entry-2", "local-9") { events += "discard"; true }
        assertEquals(listOf("discard"), events.drop(1))
        assertFalse(clients.single().closed)
    }

    // The device limit in Settings and the Direct-unavailable stop

    @Test
    fun `Settings hears of the device limit, and of no other refusal`() = runTest {
        val direct = started()
        SiloDirect.install(direct)
        try {
            for ((code, reached) in listOf("direct_node_key_conflict" to false, "direct_device_limit" to true)) {
                server.enrollAnswer = EnrollAnswer.Problem(code)
                clients.single().out.emit(status(enroll.copy(id = code, enrollId = code)))
                runCurrent()
                assertEquals(reached, SiloDirect.deviceLimitReached.first(), code)
            }
        } finally {
            SiloDirect.install(null)
        }
    }

    @Test
    fun `an enrollment refusal is remembered for the account until a ticket is accepted`() = runTest {
        val direct = started()
        val client = clients.single()
        server.enrollAnswer = EnrollAnswer.Problem("direct_device_limit")
        client.out.emit(status(enroll))
        runCurrent()
        assertEquals("direct_device_limit", direct.state.value.enrollRefusal)
        // A later failure with no answer keeps it: the server has not said otherwise.
        server.enrollAnswer = EnrollAnswer.NoResponse
        client.out.emit(status(enroll.copy(id = "a2", enrollId = "e2")))
        runCurrent()
        assertEquals("direct_device_limit", direct.state.value.enrollRefusal)
        server.enrollAnswer = EnrollAnswer.Ticket("ticket-1", 1L)
        client.out.emit(status(enroll.copy(id = "a3", enrollId = "e3")))
        runCurrent()
        assertEquals(null, direct.state.value.enrollRefusal)
    }

    @Test
    fun `an enrollment refusal is cleared when the account changes and not shown for another`() = runTest {
        val direct = started()
        server.enrollAnswer = EnrollAnswer.Problem("direct_device_limit")
        clients.single().out.emit(status(enroll))
        runCurrent()
        assertEquals("direct_device_limit", direct.state.value.enrollRefusal)

        direct.update(account.copy(userId = "user-2"))
        runCurrent()
        assertEquals(null, direct.state.value.enrollRefusal)
        // Back to the first account: the refusal was its own, and it went with the change.
        direct.update(account)
        runCurrent()
        assertEquals(null, direct.state.value.enrollRefusal)
    }

    @Test
    fun `Direct is offered with a client, or after a document that allowed it, and not after one that refused`() = runTest {
        val direct = started()
        assertTrue(direct.state.value.offered)

        // A document that allowed it, with no client made (a failed creation): still offered.
        clients.clear()
        createFailures += IllegalStateException("bundle bug")
        val failed = started(account.copy(deviceId = "device-2"))
        assertFalse(failed.state.value.hasClient)
        assertTrue(failed.state.value.offered)

        // A document that refused it: not offered.
        server.capabilityAnswers += CapabilityAnswer.Document("""{"state":"available","allowed":false,"hosts":[]}""")
        val refused = started(account.copy(deviceId = "device-3"))
        assertFalse(refused.state.value.offered)
        // Another account at the same address: not offered on the first one's document.
        server.capabilityAnswers += CapabilityAnswer.Document("""{"state":"unavailable","allowed":false,"hosts":[]}""")
        direct.update(account.copy(userId = "user-2"))
        runCurrent()
        assertFalse(direct.state.value.offered)
    }

    @Test
    fun `the state says whether the connection path is Direct only`() = runTest {
        val direct = started()
        assertFalse(direct.state.value.directOnly)
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        runCurrent()
        assertTrue(direct.state.value.directOnly)
        direct.connectionPath(ConnectionPath.AUTOMATIC, "local-1")
        runCurrent()
        assertFalse(direct.state.value.directOnly)
    }

    private inner class FakeClient(val key: DirectClientKey) : DirectClient {
        val out = MutableSharedFlow<DirectStatus>(replay = 1)
        val calls = mutableListOf<String>()
        var closed = false
        var stale = false
        var ticketFailure: Throwable? = null
        var closeFailure: Throwable? = null

        override val statuses: Flow<DirectStatus> get() = out

        private fun record(call: String, detail: String) {
            if (call in failingCalls) throw IllegalStateException("bundle bug")
            calls += "$call $detail"
        }

        override suspend fun setCapability(document: String) {
            handoverGate?.await()
            record("capability", document)
        }
        override fun setConnectionPath(path: ConnectionPath) = record("path", path.wire)
        override fun setLocalRoute(active: Boolean) = record("local", "$active")
        override fun setTicket(enrollId: String, ticket: String, expiresAtUnixMs: Long) {
            ticketFailure?.let { throw it }
            calls += "ticket $enrollId $ticket $expiresAtUnixMs"
        }
        override suspend fun enrollFailed(enrollId: String, code: String) {
            if (stale) throw SiloDirectException(ErrorCode.STALE)
            calls += "failed $enrollId $code"
        }
        override fun noteIntent(intent: Intent) { calls += "intent $intent" }
        var advice = DirectAdvice(MediaTransport.DIRECT, stop = false)
        var adviceFailure: Throwable? = null
        var adviceGate: CompletableDeferred<Unit>? = null
        var openFailure: Throwable? = null
        var current = status()
        val routes = mutableListOf<DirectRoute>()
        override suspend fun mediaTransport(): DirectAdvice {
            calls += "transport"
            adviceGate?.await()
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
            openFailure?.let { throw it }
            openGate?.let { gate -> kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { gate.await() } }
            calls += "open $plan $bearer"
            return DirectRoute("gateway:$plan", "plan-1", org.siloserver.direct.PlanRoute.Executor.GATEWAY, MediaTransport.DIRECT, false)
                .also { routes += it }
        }
        override fun closePlan(route: DirectRoute) { calls += "closePlan ${route.plan}" }
        override fun updateAuthorization(route: DirectRoute, bearer: String) {
            if (stale) throw SiloDirectException(ErrorCode.STALE)
            calls += "authorize ${route.plan} $bearer"
        }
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

        /** What each `openProbe` answers, in order: a thrown failure, or the URL. */
        val probeAnswers = ArrayDeque<Any>()
        /** Runs inside each `openProbe`, before it answers. */
        var duringProbe: suspend () -> Unit = {}
        override suspend fun openProbe(sizeBytes: Long, bearer: String): DirectProbeUrl {
            calls += "openProbe $sizeBytes $bearer"
            duringProbe()
            return when (val next = probeAnswers.removeFirstOrNull() ?: "http://127.0.0.1:9/p/token") {
                is Throwable -> throw next
                else -> DirectProbeUrl(next as String)
            }
        }
        var comparison = DirectSpeedComparison(null, null)
        /** Thrown by each read of the comparison, when set. */
        var comparisonFailure: Throwable? = null
        override fun speedComparison(): DirectSpeedComparison = comparisonFailure?.let { throw it } ?: comparison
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

        // An Automatic device waits for the first capability read too, as long, and then goes as before Silo Direct.
        server.capabilityGate = CompletableDeferred()
        val automatic = coordinator()
        automatic.update(account.copy(deviceId = "device-3"))
        runCurrent()
        val start = currentTime
        assertEquals(notEligible, automatic.mediaTransport(own))
        assertEquals(start + SiloDirectCoordinator.DECISION_WAIT_MS, currentTime)
        // Another login waits for nothing.
        assertEquals(notEligible to 0L, timed { automatic.mediaTransport(own.copy(credentialGenerationId = "borrowed")) })
    }

    @Test
    fun `Direct-only starts before and during the first capability handover wait for it to finish`() = runTest {
        val document = CompletableDeferred<CapabilityAnswer>()
        val handover = CompletableDeferred<Unit>()
        server.capabilityGate = document
        handoverGate = handover
        val direct = coordinator()
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, account.localAccountId)
        direct.update(account)
        val before = async { direct.mediaTransport(own) }
        runCurrent()
        assertFalse(before.isCompleted)

        document.complete(CapabilityAnswer.Document(AVAILABLE))
        runCurrent()
        val client = clients.single()
        client.out.emit(status())
        val during = async { direct.mediaTransport(own) }
        runCurrent()
        assertEquals("checking_capability", direct.state.value.reason)
        assertFalse(before.isCompleted)
        assertFalse(during.isCompleted)
        assertFalse("transport" in client.calls)

        // The decision timeout can expire during the handover. Both starts can still use
        // a client that becomes ready during the bounded Local-route wait.
        advanceTimeBy(SiloDirectCoordinator.DECISION_WAIT_MS + 1)
        assertFalse("transport" in client.calls)
        handover.complete(Unit)
        runCurrent()
        assertIs<MediaTransportAdvice.Send>(before.await())
        assertIs<MediaTransportAdvice.Send>(during.await())
        assertEquals(listOf("capability $AVAILABLE", "transport", "transport"), client.calls.takeLast(3))
    }

    @Test
    fun `cancelling the first capability handover lets a queued refresh use the same client for playback`() = runTest {
        val handover = CompletableDeferred<Unit>()
        handoverGate = handover
        val direct = coordinator()
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, account.localAccountId)
        direct.update(account)
        runCurrent()
        val client = clients.single()
        assertEquals("checking_capability", direct.state.value.reason)

        direct.invalidateCapability()
        runCurrent()
        assertEquals(1, server.capabilityCalls, "the first handover still holds the lifecycle lock")
        handoverGate = null
        handover.cancel()
        runCurrent()
        assertEquals(2, server.capabilityCalls)
        assertSame(client, clients.single())
        assertTrue(direct.state.value.hasClient)
        assertIs<MediaTransportAdvice.Send>(direct.mediaTransport(own))
        assertEquals(listOf("capability $AVAILABLE", "transport"), client.calls.takeLast(2))
    }

    @Test
    fun `a start before the stored connection path has come waits for it`() = runTest {
        val direct = coordinator(awaitsConnectionPath = true)
        direct.update(account.copy(baseUrl = "http://silo.lan"))
        runCurrent()
        val answered = async { direct.mediaTransport(own) }
        runCurrent()
        assertFalse(answered.isCompleted)
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        runCurrent()
        assertEquals(stop, answered.await())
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
    fun `a start whose server cannot serve Direct waits for the decision like any other`() = runTest {
        // Still checking the capability: a client may come, and with it the device's Local route state.
        server.capabilityGate = CompletableDeferred()
        val direct = coordinator()
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        direct.update(account)
        runCurrent()
        val waited = async { direct.mediaTransportWithoutDirect(own) }
        advanceTimeBy(SiloDirectCoordinator.DECISION_WAIT_MS - 1)
        assertFalse(waited.isCompleted)
        advanceTimeBy(SiloDirectCoordinator.LOCAL_ROUTE_WAIT_MS)
        assertFalse(waited.isCompleted)
        advanceTimeBy(2)
        assertEquals(stop, waited.await())
        // The stored path not read yet: it waits for it.
        val unread = coordinator(awaitsConnectionPath = true)
        unread.update(account.copy(baseUrl = "http://silo.lan", deviceId = "device-2"))
        runCurrent()
        val answered = async { unread.mediaTransportWithoutDirect(own) }
        runCurrent()
        assertFalse(answered.isCompleted)
        unread.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        runCurrent()
        assertEquals(stop, answered.await())
    }

    @Test
    fun `a stored connection path that cannot be read leaves the account's setting unknown, and its start is not sent`() = runTest {
        // Never read (each read failed): Stop once the wait has passed, and not before, never NotEligible.
        val unread = coordinator(awaitsConnectionPath = true)
        unread.update(account.copy(baseUrl = "http://silo.lan"))
        runCurrent()
        val answered = async { unread.mediaTransport(own) }
        advanceTimeBy(SiloDirectCoordinator.DECISION_WAIT_MS - 1)
        assertFalse(answered.isCompleted)
        advanceTimeBy(2)
        assertEquals(stop, answered.await())
        // A borrowed identity is not the account's own login: not eligible, with no wait.
        assertEquals(notEligible to 0L, timed { unread.mediaTransport(own.copy(credentialGenerationId = "borrowed")) })
    }

    @Test
    fun `a failed path read holds only that account's starts until the same value is read again`() = runTest {
        val direct = coordinator(awaitsConnectionPath = true)
        direct.update(account.copy(baseUrl = "http://silo.lan"))
        direct.connectionPath(ConnectionPath.AUTOMATIC, "local-1")
        direct.invalidateConnectionPath("local-2")
        runCurrent()
        assertFalse(direct.followsRuleFive(own))
        assertEquals(notEligible to 0L, timed { direct.mediaTransport(own) })

        direct.invalidateConnectionPath("local-1")
        runCurrent()
        assertTrue(direct.followsRuleFive(own))
        assertEquals(stop to SiloDirectCoordinator.DECISION_WAIT_MS, timed { direct.mediaTransport(own) })
        val waiting = async { direct.mediaTransportWithoutDirect(own) }
        runCurrent()
        assertFalse(waiting.isCompleted)
        direct.connectionPath(ConnectionPath.AUTOMATIC, "local-1")
        runCurrent()
        assertFalse(direct.followsRuleFive(own))
        assertEquals(notEligible, waiting.await())
    }

    @Test
    fun `advice cannot use an account's path invalidated while the client was answering`() = runTest {
        val direct = coordinator(awaitsConnectionPath = true)
        direct.update(account)
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        clients.single().adviceGate = gate
        val waiting = async { direct.mediaTransport(own) }
        runCurrent()
        assertEquals("transport", clients.single().calls.last())
        direct.invalidateConnectionPath("local-1")
        runCurrent()
        gate.complete(Unit)
        assertEquals(stop, waiting.await())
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
    fun `the wait for the Local route holds for a start without Direct and after a client call that throws`() = runTest {
        val plain = started(account.copy(baseUrl = "http://silo.lan"))
        plain.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        runCurrent()
        assertEquals(localOnly to 2_000L, routeComes(plain, "entry-1") { plain.mediaTransportWithoutDirect(own) })
        assertEquals(stop to SiloDirectCoordinator.LOCAL_ROUTE_WAIT_MS, routeComes(plain, null) { plain.mediaTransportWithoutDirect(own) })

        val direct = started(account.copy(deviceId = "device-2"))
        clients.single().adviceFailure = SiloDirectException(ErrorCode.INTERNAL)
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        runCurrent()
        assertEquals(localOnly to 2_000L, routeComes(direct, "entry-1") { direct.mediaTransport(own) })
        assertEquals(stop to SiloDirectCoordinator.LOCAL_ROUTE_WAIT_MS, routeComes(direct, null) { direct.mediaTransport(own) })
    }

    @Test
    fun `a change of setting or account ends the wait for the Local route with the answer read again`() = runTest {
        val plain = account.copy(baseUrl = "http://silo.lan")
        val direct = started(plain)
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        runCurrent()
        // Switched to Automatic while it waits: not eligible, at that moment.
        val switched = async { timed { direct.mediaTransport(own) } }
        advanceTimeBy(1_000)
        direct.connectionPath(ConnectionPath.AUTOMATIC, "local-1")
        runCurrent()
        assertEquals(notEligible to 1_000L, switched.await())
        // Another account became the active one: the start is not its own login.
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        runCurrent()
        val moved = async { timed { direct.mediaTransport(own) } }
        advanceTimeBy(1_000)
        direct.update(plain.copy(localAccountId = "local-2"))
        runCurrent()
        assertEquals(notEligible to 1_000L, moved.await())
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
    fun `a Direct-only start waits for a capability fetch already under way instead of starting another`() = runTest {
        server.capabilityAnswers += CapabilityAnswer.Failed("offline")
        val direct = coordinator()
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        direct.update(account)
        runCurrent()
        // A foreground return fetches again; it publishes nothing until it ends.
        val gate = CompletableDeferred<CapabilityAnswer>()
        server.capabilityGate = gate
        direct.foreground()
        runCurrent()
        assertEquals(2, server.capabilityCalls)
        val start = async { direct.mediaTransport(own) }
        advanceTimeBy(1_000)
        assertFalse(start.isCompleted)
        assertEquals(2, server.capabilityCalls)
        gate.complete(CapabilityAnswer.Document(AVAILABLE))
        runCurrent()
        assertTrue(start.await() is org.siloserver.silo.repository.MediaTransportAdvice.Send)
    }

    @Test
    fun `a capability fetch that fails again ends in the Local route answer, and an Automatic device fetches nothing`() = runTest {
        server.capabilityAnswers += CapabilityAnswer.Failed("offline")
        val direct = coordinator()
        direct.update(account)
        runCurrent()
        assertEquals(1, server.capabilityCalls)
        // Automatic: no fetch, no wait.
        assertEquals(notEligible to 0L, timed { direct.mediaTransport(own) })
        assertEquals(1, server.capabilityCalls)

        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        runCurrent()
        // Off the Local route: Stop, at the latest at the route's limit after the fetch.
        server.capabilityAnswers += CapabilityAnswer.Failed("offline")
        assertEquals(stop to SiloDirectCoordinator.LOCAL_ROUTE_WAIT_MS, timed { direct.mediaTransport(own) })
        assertEquals(2, server.capabilityCalls)
        // On it: LocalOnly once the fetch has failed again.
        direct.localRoute("entry-1")
        runCurrent()
        server.capabilityAnswers += CapabilityAnswer.Failed("offline")
        assertEquals(localOnly to 0L, timed { direct.mediaTransport(own) })
        assertEquals(3, server.capabilityCalls)
        assertTrue(clients.isEmpty())
    }

    @Test
    fun `a client made while a start waits for the Local route answers it`() = runTest {
        // The capability answer outlasts the decision wait, so the start goes on to wait for the route.
        val gate = CompletableDeferred<CapabilityAnswer>()
        server.capabilityGate = gate
        val direct = coordinator()
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, account.localAccountId)
        direct.update(account)
        runCurrent()
        val answered = async { direct.mediaTransport(own) }
        advanceTimeBy(SiloDirectCoordinator.DECISION_WAIT_MS + 1_000)
        assertFalse(answered.isCompleted)
        gate.complete(CapabilityAnswer.Document(AVAILABLE))
        runCurrent()
        // At once, from the client, not Stop at the route wait's end.
        assertTrue(answered.isCompleted)
        assertTrue(answered.await() is org.siloserver.silo.repository.MediaTransportAdvice.Send)
    }

    @Test
    fun `a client whose transport call throws counts as none`() = runTest {
        val direct = started()
        clients.single().adviceFailure = SiloDirectException(ErrorCode.INTERNAL)
        // Automatic: not eligible.
        assertEquals(notEligible, direct.mediaTransport(own))
        // Direct only: Stop off the Local route, LocalOnly on it.
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        runCurrent()
        assertEquals(stop, direct.mediaTransport(own))
        // The client that failed is asked once per start, not again after the wait for the route.
        assertEquals(2, clients.single().calls.count { it == "transport" })
        direct.localRoute("entry-1")
        runCurrent()
        assertEquals(localOnly, direct.mediaTransport(own))
        assertTrue(direct.state.value.hasClient)
    }

    @Test
    fun `the offer follows the last document, with a client open too`() = runTest {
        val direct = started()
        assertTrue(direct.state.value.offered)
        server.capabilityAnswers += CapabilityAnswer.Document("""{"state":"unavailable","allowed":false,"hosts":[]}""")
        direct.foreground()
        runCurrent()
        // The refusal went to the open client, which stays open: no longer offered.
        assertTrue(direct.state.value.hasClient)
        assertFalse(direct.state.value.offered)
        direct.foreground()
        runCurrent()
        assertTrue(direct.state.value.offered)
    }

    @Test
    fun `with no client nothing is eligible and nothing reaches the bundle`() = runTest {
        val direct = started(account.copy(baseUrl = "http://silo.lan"))
        assertEquals(org.siloserver.silo.repository.MediaTransportAdvice.NotEligible, direct.mediaTransport(own))
        assertTrue(clients.isEmpty())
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
    fun `an open cancelled before its plan went live is an ordinary cancellation and closes nothing`() = runTest {
        val direct = started()
        val binding = (direct.mediaTransport(own) as org.siloserver.silo.repository.MediaTransportAdvice.Send).binding
        val client = clients.single()
        // The bundle ends a staged open's wait with a cancellation, changing nothing.
        client.openFailure = kotlinx.coroutines.CancellationException("cancelled while staged")
        val outcome = runCatching { direct.openPlan(binding, "plan-json", "bearer") }.exceptionOrNull()
        assertTrue(outcome is kotlinx.coroutines.CancellationException)
        assertTrue(outcome !is org.siloserver.silo.common.player.LiveRouteCancellation)
        assertEquals(emptyList(), client.calls.filter { it.startsWith("closePlan") })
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
    fun `a binding is live only while its client is the one served`() = runTest {
        val direct = started()
        val binding = (direct.mediaTransport(own) as org.siloserver.silo.repository.MediaTransportAdvice.Send).binding
        assertTrue(binding.isLive)
        direct.update(account.copy(baseUrl = "https://other.example"))
        runCurrent()
        assertFalse(binding.isLive)
        val newer = assertIs<MediaTransportAdvice.Send>(direct.mediaTransport(own.copy(serverUrl = "https://other.example")))
        assertTrue(newer.binding.isLive)
    }

    @Test
    fun `the device's direct-only setting is readable for a start that cannot fall back`() = runTest {
        val direct = started()
        assertFalse(direct.isDirectOnly)
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        runCurrent()
        assertTrue(direct.isDirectOnly)
    }

    @Test
    fun `an open the bundle refuses throws to the caller and a stale authorization is only logged`() = runTest {
        val direct = started()
        val binding = (direct.mediaTransport(own) as org.siloserver.silo.repository.MediaTransportAdvice.Send).binding
        val client = clients.single()
        client.openFailure = SiloDirectException(ErrorCode.PLAN_NOT_RUNNABLE, "no ready path")
        val refused = runCatching { direct.openPlan(binding, "plan-json", "bearer") }.exceptionOrNull()
        assertEquals(ErrorCode.PLAN_NOT_RUNNABLE, (refused as SiloDirectException).code)
        client.openFailure = null
        val handle = direct.openPlan(binding, "plan-json", "bearer")
        client.stale = true
        assertFalse(direct.updateAuthorization(handle, "bearer-2"))
        assertTrue(direct.state.value.hasClient)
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
    fun `each plan action type is handed over once however many statuses list it`() = runTest {
        val direct = started()
        val client = clients.single()
        val handled = mutableListOf<String>()
        direct.planActionHandler = DirectPlanActionHandler { it, _ -> handled += it.id }
        val actions = arrayOf<DirectAction>(
            replan,
            DirectPlanAction.StopDirectOnly("x1", "plan-1", FailureReason.NO_PATH),
            DirectPlanAction.RegularSample("r1", "sample-1", "plan-1", 1_000, 2_000, false),
            DirectPlanAction.ReopenPlans("o1", listOf("plan-1")),
        )
        client.out.emit(status(*actions))
        runCurrent()
        client.out.emit(status(*actions, engine = "active"))
        runCurrent()
        assertEquals(listOf("p1", "x1", "r1", "o1"), handled)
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
        var enrollCancelled = false
        val enrolls = mutableListOf<Pair<String, ConnectionPath>>()
        var withdrawFailure: Exception? = null
        var withdrawHangs = false
        var withdrawGate: CompletableDeferred<WithdrawAnswer>? = null
        var withdrawTarget: SignOutTarget? = null
        var identifyAnswer = IdentityAnswer.UNKNOWN
        var identifyCalls = 0
        var ownLogin = true
        var loginId = "login-1"

        override suspend fun capability(account: DirectAccount): CapabilityAnswer {
            capabilityCalls++
            capabilityGate?.let { gate -> capabilityGate = null; return gate.await() }
            return capabilityAnswers.removeFirstOrNull() ?: CapabilityAnswer.Document(AVAILABLE)
        }

        override suspend fun enroll(account: DirectAccount, nodeKey: String, connectionPath: ConnectionPath): EnrollAnswer {
            enrolls += nodeKey to connectionPath
            enrollFailure?.let { throw it }
            val gate = enrollGate ?: return enrollAnswer
            try {
                return gate.await()
            } catch (e: kotlinx.coroutines.CancellationException) {
                enrollCancelled = true
                throw e
            }
        }

        override suspend fun withdraw(account: DirectAccount, signOutTarget: SignOutTarget?): WithdrawAnswer {
            events += "withdraw"
            withdrawTarget = signOutTarget
            withdrawFailure?.let { throw it }
            if (withdrawHangs) awaitCancellation()
            return withdrawGate?.await() ?: WithdrawAnswer.DONE
        }

        override suspend fun identify(account: DirectAccount): IdentityAnswer {
            identifyCalls++
            return identifyAnswer
        }

        override suspend fun isOwnLogin(account: DirectAccount): Boolean = ownLogin

        override suspend fun hasReplacementLogin(account: DirectAccount, retired: SignOutTarget): Boolean =
            ownLogin && !retired.isSavedLogin(account.entryId, account.localAccountId, loginId)
    }

    // Speed tests (contract v1 step 10)

    private fun directStatus() = DirectStatus("active", "direct", "direct", "", emptyList(), emptyList())

    private val probeReading = org.siloserver.direct.Reading(
        transport = org.siloserver.direct.Reading.Transport.REGULAR, kbps = 80_000, bytes = 10, ms = 1, startedUnixMs = 1, lanes = 1,
        source = org.siloserver.direct.Reading.Source.QUICK, protocol = org.siloserver.direct.Reading.HttpProtocol.H2, lowerBound = false,
    )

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

    @Test
    fun `a first not_ready waits for a direct path and asks once more`() = runTest {
        val direct = started()
        val client = clients.single()
        client.probeAnswers += SiloDirectException(ErrorCode.NOT_READY)
        val opening = async { direct.openSpeedProbe(own, 500, "bearer") }
        advanceTimeBy(SiloDirectCoordinator.PROBE_PATH_WAIT_MS - 1)
        assertEquals(1, client.calls.count { it.startsWith("openProbe") }, "no second call before the path is up")
        client.out.emit(directStatus())
        runCurrent()

        assertIs<DirectProbeOpening.Opened>(opening.await())
        assertEquals(2, client.calls.count { it.startsWith("openProbe") })
    }

    @Test
    fun `no direct path within the wait is Direct unavailable, and a second not_ready too, with one retry only`() = runTest {
        val direct = started()
        val client = clients.single()
        client.probeAnswers += SiloDirectException(ErrorCode.NOT_READY)
        val waited = async { direct.openSpeedProbe(own, 500, "bearer") }
        advanceTimeBy(SiloDirectCoordinator.PROBE_PATH_WAIT_MS + 1)
        assertEquals(direct.speedClientKey(), assertIs<DirectProbeOpening.Unavailable>(waited.await()).clientKey)
        assertEquals(1, client.calls.count { it.startsWith("openProbe") })

        client.calls.clear()
        client.out.emit(directStatus())
        runCurrent()
        client.probeAnswers += SiloDirectException(ErrorCode.NOT_READY)
        client.probeAnswers += SiloDirectException(ErrorCode.NOT_READY)
        client.probeAnswers += "http://127.0.0.1:9/p/never"
        assertIs<DirectProbeOpening.Unavailable>(direct.openSpeedProbe(own, 500, "bearer"))
        assertEquals(2, client.calls.count { it.startsWith("openProbe") })

        // Any other failure is not retried, and is not "no path".
        client.probeAnswers.clear()
        client.calls.clear()
        client.probeAnswers += SiloDirectException(ErrorCode.INTERNAL)
        assertEquals(DirectProbeOpening.Failed, direct.openSpeedProbe(own, 500, "bearer"))
        assertEquals(1, client.calls.count { it.startsWith("openProbe") })
    }

    @Test
    fun `a client replaced while it answers the second try says nothing of the path`() = runTest {
        val direct = started()
        val client = clients.single()
        client.out.emit(directStatus())
        runCurrent()
        client.probeAnswers += SiloDirectException(ErrorCode.NOT_READY)
        client.probeAnswers += SiloDirectException(ErrorCode.NOT_READY)
        var tries = 0
        client.duringProbe = {
            if (++tries == 2) {
                direct.update(account.copy(deviceId = "device-2"))
                delay(1)
            }
        }
        val opening = async { direct.openSpeedProbe(own, 500, "bearer") }
        advanceTimeBy(10)
        assertEquals(DirectProbeOpening.Failed, opening.await())
        assertEquals(2, clients.size)
    }

    @Test
    fun `the speed client's key names its account's client, and there is none without a client`() = runTest {
        val direct = started()
        val key = assertNotNull(direct.speedClientKey())
        assertTrue(key.startsWith("silo-direct-v1:"))
        // Another device id makes a new client for the same account: the same key.
        direct.update(account.copy(deviceId = "device-2"))
        runCurrent()
        assertEquals(key, direct.speedClientKey())
        assertNull(coordinator().speedClientKey())
    }

    @Test
    fun `an opening names the client that answered it, and does not print the name`() = runTest {
        val direct = started()
        val client = clients.single()
        val key = assertNotNull(direct.speedClientKey())
        val opened = assertIs<DirectProbeOpening.Opened>(direct.openSpeedProbe(own, 500, "bearer"))
        assertEquals(key, opened.clientKey)

        client.probeAnswers += SiloDirectException(ErrorCode.NOT_READY)
        val waited = async { direct.openSpeedProbe(own, 500, "bearer") }
        advanceTimeBy(SiloDirectCoordinator.PROBE_PATH_WAIT_MS + 1)
        val noPath = assertIs<DirectProbeOpening.Unavailable>(waited.await())
        assertEquals(key, noPath.clientKey)
        assertNull(noPath.heldStartedUnixMs, "the client holds no direct reading")
        assertTrue(key !in "$opened $noPath")

        // With a reading held, "no path" says when it began: it is the one that no longer stands.
        client.comparison = DirectSpeedComparison(
            direct = DirectSpeedReading(kbps = 90_000, lowerBound = false, startedUnixMs = 4_200, ageSeconds = 60),
            regular = null,
        )
        client.probeAnswers += SiloDirectException(ErrorCode.NOT_READY)
        val again = async { direct.openSpeedProbe(own, 500, "bearer") }
        advanceTimeBy(SiloDirectCoordinator.PROBE_PATH_WAIT_MS + 1)
        val held = assertIs<DirectProbeOpening.Unavailable>(again.await())
        assertEquals(4_200, held.heldStartedUnixMs)
        assertFalse(held.heldUnread)

        // What it holds cannot be read: said so, and not taken for "holds none".
        client.comparisonFailure = SiloDirectException(ErrorCode.INTERNAL)
        client.probeAnswers += SiloDirectException(ErrorCode.NOT_READY)
        val unread = async { direct.openSpeedProbe(own, 500, "bearer") }
        advanceTimeBy(SiloDirectCoordinator.PROBE_PATH_WAIT_MS + 1)
        assertTrue(assertIs<DirectProbeOpening.Unavailable>(unread.await()).heldUnread)
    }

    /** Where the speed tests keep what they compared. */
    private val comparisons = InMemoryPrefs().let { prefs -> DirectRouteComparisonStore(nowEpochMs = { 1_000 }) { prefs } }

    @Test
    fun `an account lacks a comparison until one is recorded for it on that network`() = runTest {
        val direct = started()
        val speedTests = SiloDirectSpeedTests({ direct }, comparisons, bearer = { "bearer" })
        assertTrue(speedTests.lacksRouteComparison(own, "home"))
        speedTests.recordRouteComparison(own, "home", DirectRouteComparison(100, 100, false, 1_000))
        assertFalse(speedTests.lacksRouteComparison(own, "home"))
        assertTrue(speedTests.lacksRouteComparison(own, "office"))
        assertTrue(speedTests.lacksRouteComparison(own.copy(accountId = "local-2"), "home"))
        assertFalse(SiloDirectSpeedTests({ null }, comparisons, bearer = { "bearer" }).lacksRouteComparison(own, "office"), "no Silo Direct")
    }

    @Test
    fun `a speed probe with no media authorization is not opened, and that is not no path`() = runTest {
        val direct = started()
        assertEquals(DirectProbeOpening.Failed, SiloDirectSpeedTests({ direct }, comparisons, bearer = { null }).openProbe(own, 500))
        assertEquals(
            DirectProbeOpening.Failed,
            SiloDirectSpeedTests({ direct }, comparisons, bearer = { error("no token") }).openProbe(own, 500),
        )
        assertTrue(clients.single().calls.none { it.startsWith("openProbe") })
    }

    @Test
    fun `a speed reading reaches only the client of its identity`() = runTest {
        val direct = started()
        assertTrue(direct.recordSpeedReading(own, probeReading))
        assertFalse(direct.recordSpeedReading(own.copy(credentialGenerationId = "borrowed"), probeReading))
        assertFalse(direct.recordSpeedReading(own.copy(accountId = "local-2"), probeReading))
        assertEquals(listOf("reading  80000"), clients.single().calls.filter { it.startsWith("reading") })
        // Recording asks the bundle for no transport and opens no probe: it wakes no engine.
        assertTrue(clients.single().calls.none { it == "transport" || it.startsWith("openProbe") })

        val stopped = coordinator()
        assertFalse(stopped.recordSpeedReading(own, probeReading))
        assertNull(stopped.speedComparison())
    }

    @Test
    fun `a Direct leg's reading goes only to the client that opened its probe`() = runTest {
        val direct = started()
        val speedTests = SiloDirectSpeedTests({ direct }, comparisons, bearer = { "bearer" })
        val directReading = probeReading.copy(transport = org.siloserver.direct.Reading.Transport.DIRECT)
        val first = assertIs<DirectProbeOpening.Opened>(speedTests.openProbe(own, 500))
        assertTrue(speedTests.recordDirect(first.binding, directReading), "the client took it")
        assertFalse(SiloDirectSpeedTests({ null }, comparisons, bearer = { "bearer" }).recordDirect(first.binding, directReading))
        assertEquals(listOf("reading  80000"), clients.single().calls.filter { it.startsWith("reading") })

        // The client is replaced during the leg: the new one serves the same account, and gets nothing.
        val opened = assertIs<DirectProbeOpening.Opened>(speedTests.openProbe(own, 500))
        direct.update(account.copy(deviceId = "device-2"))
        runCurrent()
        assertEquals(2, clients.size)
        assertFalse(speedTests.recordDirect(opened.binding, directReading), "its client is gone")
        assertEquals(1, clients.first().calls.count { it.startsWith("reading") })
        assertEquals(0, clients.first().answersAfterClose)
        assertTrue(clients.last().calls.none { it.startsWith("reading") })

        // Closed with no successor: nothing either.
        val last = assertIs<DirectProbeOpening.Opened>(speedTests.openProbe(own, 500))
        direct.update(account.copy(deviceId = "device-2", signedIn = false))
        runCurrent()
        assertFalse(speedTests.recordDirect(last.binding, directReading))
        assertTrue(clients.last().calls.none { it.startsWith("reading") })
        assertEquals(0, clients.last().answersAfterClose)
    }

    @Test
    fun `the speed comparison is the served client's`() = runTest {
        val direct = started()
        val held = DirectSpeedComparison(DirectSpeedReading(90_000, false, 5, 30), null)
        clients.single().comparison = held
        assertEquals(held, direct.speedComparison())
    }

    // Debug switch: a direct path that never comes up

    @Test
    fun `the unreachable switch off hands over the document as fetched`() = runTest {
        server.capabilityAnswers += CapabilityAnswer.Document(WITH_API_HOST)
        val direct = started()
        assertFalse(direct.unreachable)
        assertEquals(listOf("capability $WITH_API_HOST"), clients.single().calls.filter { it.startsWith("capability") })
        assertTrue(logs.none { it.startsWith("debug:") })
    }

    @Test
    fun `the unreachable switch takes effect in a debug build and does nothing in a release build`() = runTest {
        repeat(2) { server.capabilityAnswers += CapabilityAnswer.Document(WITH_API_HOST) }
        val direct = started()
        direct.debugUnreachable(true)
        runCurrent()
        // A release variant runs these tests too: there the call returns before it changes anything.
        assertEquals(BuildConfig.DEBUG, direct.unreachable)
        assertEquals(BuildConfig.DEBUG, direct.unreachableHandedOver)
        val handed = if (BuildConfig.DEBUG) unreachableCapability(WITH_API_HOST) else WITH_API_HOST
        assertEquals("capability $handed", clients.single().calls.last { it.startsWith("capability") })
        assertEquals(if (BuildConfig.DEBUG) 2 else 1, server.capabilityCalls)
    }

    @Test
    fun `turning the unreachable switch on and off fetches and hands over again`() = runTest {
        assumeTrue(BuildConfig.DEBUG) // the switch is not in a release build
        repeat(3) { server.capabilityAnswers += CapabilityAnswer.Document(WITH_API_HOST) }
        val direct = started()
        val client = clients.single()

        direct.debugUnreachable(true)
        runCurrent()
        assertTrue(direct.unreachable)
        assertEquals(2, server.capabilityCalls)
        assertEquals("capability ${unreachableCapability(WITH_API_HOST)}", client.calls.last())
        assertNotEquals(WITH_API_HOST, unreachableCapability(WITH_API_HOST))
        assertEquals(1, logs.count { it.startsWith("debug:") })
        // The log line names no key.
        assertTrue(logs.none { "nodekey:" in it })

        // The same value again changes nothing.
        direct.debugUnreachable(true)
        runCurrent()
        assertEquals(2, server.capabilityCalls)

        direct.debugUnreachable(false)
        runCurrent()
        assertFalse(direct.unreachable)
        assertEquals(3, server.capabilityCalls)
        assertEquals("capability $WITH_API_HOST", client.calls.last())
        assertEquals(1, clients.size)
    }

    @Test
    fun `the status tells the switch from what the client was handed`() = runTest {
        assumeTrue(BuildConfig.DEBUG) // the switch is not in a release build
        // The first fetch brings the document; the fetch the switch asks for fails.
        server.capabilityAnswers += CapabilityAnswer.Document(WITH_API_HOST)
        server.capabilityAnswers += CapabilityAnswer.Failed("503")
        server.capabilityAnswers += CapabilityAnswer.Document(WITH_API_HOST)
        val direct = started()
        assertFalse(direct.unreachableHandedOver)

        direct.debugUnreachable(true)
        runCurrent()
        assertTrue(direct.unreachable)
        assertFalse(direct.unreachableHandedOver, "the client still holds the document as fetched: $logs")
        assertTrue(logs.none { it.startsWith("debug:") }, "$logs")

        // The next fetch that brings one hands over the rewritten document.
        direct.invalidateCapability()
        runCurrent()
        assertTrue(direct.unreachableHandedOver, "$logs")
        assertEquals(1, logs.count { it.startsWith("debug:") }, "$logs")
    }

    @Test
    fun `with the switch on, a document with nothing to replace is handed over as fetched and logs no rewrite`() = runTest {
        assumeTrue(BuildConfig.DEBUG) // the switch is not in a release build
        val noApiHost = WITH_API_HOST.replace("\"host_id\":\"api\"", "\"host_id\":\"other\"")
        server.capabilityAnswers += CapabilityAnswer.Document(noApiHost)
        server.capabilityAnswers += CapabilityAnswer.Document(noApiHost)
        val direct = started()
        direct.debugUnreachable(true)
        runCurrent()
        assertTrue(direct.unreachable)
        assertFalse(direct.unreachableHandedOver)
        assertEquals("capability $noApiHost", clients.single().calls.last { it.startsWith("capability") })
        assertTrue(logs.none { it.startsWith("debug:") }, "$logs")
    }

    @Test
    fun `what the client was handed is forgotten with the client`() = runTest {
        assumeTrue(BuildConfig.DEBUG) // the switch is not in a release build
        repeat(2) { server.capabilityAnswers += CapabilityAnswer.Document(WITH_API_HOST) }
        val direct = started()
        direct.debugUnreachable(true)
        runCurrent()
        assertTrue(direct.unreachableHandedOver)

        // No account, no client: nothing holds the changed document. The switch itself stays as it was set.
        direct.update(null)
        runCurrent()
        assertFalse(direct.unreachableHandedOver, "$logs")
        assertTrue(direct.unreachable)
    }

    @Test
    fun `with the switch on, a client made later is handed the rewritten document`() = runTest {
        assumeTrue(BuildConfig.DEBUG) // the switch is not in a release build
        server.capabilityAnswers += CapabilityAnswer.Document(WITH_API_HOST)
        val direct = coordinator()
        direct.debugUnreachable(true)
        runCurrent()
        direct.update(account)
        runCurrent()
        assertEquals("capability ${unreachableCapability(WITH_API_HOST)}", clients.single().calls.last())
    }

    private companion object {
        const val AVAILABLE = """{"state":"available","allowed":true,"hosts":[]}"""

        /** What a server offers while its engine lease is not free yet after a restart. */
        fun hostState(state: String) = CapabilityAnswer.Document(
            """{"state":"available","allowed":true,"hosts":[{"host_id":"api","state":"$state"}]}""",
        )
        val WITH_API_HOST = DirectUnreachableTest.DOCUMENT
    }
}

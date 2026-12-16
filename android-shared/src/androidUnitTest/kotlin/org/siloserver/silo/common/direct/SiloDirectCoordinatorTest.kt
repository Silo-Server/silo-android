package org.siloserver.silo.common.direct

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.direct.ConnectionPath
import org.siloserver.direct.ErrorCode
import org.siloserver.direct.Intent
import org.siloserver.direct.SiloDirectException

class SiloDirectCoordinatorTest {

    private val events = mutableListOf<String>()
    private val clients = mutableListOf<FakeClient>()
    private val server = FakeServer()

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

    private fun TestScope.coordinator() = SiloDirectCoordinator(
        scope = backgroundScope,
        clients = DirectClientFactory { key ->
            FakeClient(key).also {
                clients += it
                events += "create ${key.baseUrl}"
            }
        },
        server = server,
        log = {},
    )

    private fun status(vararg actions: DirectAction, engine: String = "off") =
        DirectStatus(engine, "regular", "regular", "not_enrolled", emptyList(), actions.toList())

    private val enroll = DirectAction.Enroll("a1", "e1", "missing", "nodekey:" + "1".repeat(64), ConnectionPath.AUTOMATIC)

    // Client identity

    @Test
    fun `a signed-in account with every ID gets one client, set up and handed the document`() = runTest {
        val direct = coordinator()
        direct.connectionPath(ConnectionPath.DIRECT_ONLY)
        direct.localRoute("entry-1")
        direct.update(account)
        runCurrent()

        val client = clients.single()
        assertEquals(DirectClientKey("https://silo.example/base", "device-1", directStorageKey("server-1", "user-1")), client.key)
        assertEquals(listOf("path direct_only", "local true", "capability {doc}"), client.calls)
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
        val direct = coordinator()
        direct.update(account)
        runCurrent()
        direct.update(account.copy(baseUrl = "https://other.example"))
        runCurrent()

        assertEquals(listOf("create https://silo.example/base", "close https://silo.example/base", "create https://other.example"), events)
        assertEquals(2, clients.size)
    }

    @Test
    fun `a profile change keeps the client and fetches the document again`() = runTest {
        val direct = coordinator()
        direct.update(account)
        runCurrent()
        direct.update(account.copy(profileId = "profile-2"))
        runCurrent()

        assertEquals(1, clients.size)
        assertEquals(2, clients.single().calls.count { it.startsWith("capability") })
    }

    @Test
    fun `signing out or a refused session closes the client`() = runTest {
        val direct = coordinator()
        direct.update(account)
        runCurrent()
        direct.update(account.copy(signedIn = false))
        runCurrent()

        assertTrue(clients.single().closed)
        assertFalse(direct.state.value.hasClient)
        assertEquals("signed_out", direct.state.value.reason)
    }

    @Test
    fun `no document is fetched without a profile`() = runTest {
        val direct = coordinator()
        direct.update(account.copy(profileId = null))
        runCurrent()
        assertEquals(0, server.capabilityCalls)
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
        assertTrue(clients.single().calls.none { it.startsWith("capability") })
    }

    @Test
    fun `refresh_capability fetches the document again`() = runTest {
        val direct = coordinator()
        direct.update(account)
        runCurrent()
        clients.single().out.emit(status(DirectAction.RefreshCapability("r1", "register", 409)))
        runCurrent()
        assertEquals(2, server.capabilityCalls)
    }

    // Actions

    @Test
    fun `an action is started once however many statuses list it`() = runTest {
        val direct = coordinator()
        direct.update(account)
        runCurrent()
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
        val direct = coordinator()
        direct.update(account)
        runCurrent()
        clients.single().out.emit(status(enroll))
        runCurrent()

        assertEquals(listOf(enroll.nodeKey to ConnectionPath.AUTOMATIC), server.enrolls)
        assertEquals("ticket e1 ticket-1 1796983200000", clients.single().calls.last())
    }

    @Test
    fun `a problem or no response answers enrollFailed with the code`() = runTest {
        for ((answer, expected) in listOf(
            EnrollAnswer.Problem("direct_device_limit") to "failed e1 direct_device_limit",
            EnrollAnswer.Problem("direct_node_key_conflict") to "failed e1 direct_node_key_conflict",
            EnrollAnswer.Problem("session_expired") to "failed e1 session_expired",
            EnrollAnswer.NoResponse to "failed e1 ",
        )) {
            clients.clear()
            server.enrollAnswer = answer
            val direct = coordinator()
            direct.update(account)
            runCurrent()
            clients.single().out.emit(status(enroll))
            runCurrent()
            assertEquals(expected, clients.single().calls.last())
        }
    }

    @Test
    fun `a stale answer is dropped`() = runTest {
        server.enrollAnswer = EnrollAnswer.Ticket("ticket-1", 1L)
        val direct = coordinator()
        direct.update(account)
        runCurrent()
        val client = clients.single()
        client.stale = true
        client.out.emit(status(enroll))
        runCurrent()

        // Nothing more is called for it, and the next action is still answered.
        assertEquals(1, server.enrolls.size)
        client.stale = false
        client.out.emit(status(enroll.copy(id = "a2", enrollId = "e2")))
        runCurrent()
        assertEquals("ticket e2 ticket-1 1", client.calls.last())
    }

    @Test
    fun `an enrollment without the account's login waits for it`() = runTest {
        server.enrollAnswer = EnrollAnswer.NoLogin
        val direct = coordinator()
        direct.update(account)
        runCurrent()
        clients.single().out.emit(status(enroll))
        runCurrent()
        assertEquals(1, server.enrolls.size)

        server.enrollAnswer = EnrollAnswer.Ticket("ticket-1", 1L)
        direct.update(account.copy())
        runCurrent()
        assertEquals(2, server.enrolls.size)
        assertEquals("ticket e1 ticket-1 1", clients.single().calls.last())
    }

    @Test
    fun `plan actions with no plan open and unknown actions are left alone`() = runTest {
        val direct = coordinator()
        direct.update(account)
        runCurrent()
        val before = clients.single().calls.toList()
        clients.single().out.emit(status(DirectAction.PlanBound("p1", "replan", null), DirectAction.Unknown("u1", "teleport")))
        runCurrent()
        assertEquals(before, clients.single().calls)
        assertEquals(listOf("replan", "teleport"), direct.state.value.status?.actions?.map { it.type })
    }

    @Test
    fun `intents reach the client`() = runTest {
        val direct = coordinator()
        direct.noteIntent(Intent.DETAIL) // before any client: dropped
        direct.update(account)
        runCurrent()
        direct.noteIntent(Intent.PLAY)
        runCurrent()
        assertEquals("intent PLAY", clients.single().calls.last())
    }

    // Sign-out

    @Test
    fun `sign-out withdraws, then closes, then discards the credentials`() = runTest {
        val direct = coordinator()
        direct.update(account)
        runCurrent()
        val result = direct.signingOut("entry-1", "local-1") { events += "discard"; true }

        assertTrue(result)
        assertEquals(listOf("withdraw", "close https://silo.example/base", "discard"), events.drop(1))
    }

    @Test
    fun `a failed withdrawal does not stop the sign-out`() = runTest {
        server.withdrawFailure = IllegalStateException("boom")
        val direct = coordinator()
        direct.update(account)
        runCurrent()
        direct.signingOut("entry-1", "local-1") { events += "discard" }
        assertEquals(listOf("withdraw", "close https://silo.example/base", "discard"), events.drop(1))
    }

    @Test
    fun `a withdrawal that hangs is given up after the timeout`() = runTest {
        server.withdrawHangs = true
        val direct = coordinator()
        direct.update(account)
        runCurrent()
        val done = CompletableDeferred<Unit>()
        backgroundScope.launch { direct.signingOut("entry-1", "local-1") { events += "discard" }; done.complete(Unit) }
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
        val direct = coordinator()
        direct.update(account)
        runCurrent()
        direct.signingOut("entry-1", "local-1") {
            // The registry still names the account until the discard is done.
            direct.update(account.copy())
            runCurrent()
            assertEquals(1, clients.size)
            events += "discard"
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
    fun `a plain-HTTP server is not asked to withdraw`() = runTest {
        val direct = coordinator()
        direct.update(account.copy(baseUrl = "http://silo.lan"))
        runCurrent()
        direct.signingOut("entry-1", "local-1") { events += "discard" }
        assertEquals(listOf("close http://silo.lan", "discard"), events.drop(1))
    }

    @Test
    fun `signing out another account leaves the client alone`() = runTest {
        val direct = coordinator()
        direct.update(account)
        runCurrent()
        direct.signingOut("entry-2", "local-9") { events += "discard" }
        assertEquals(listOf("discard"), events.drop(1))
        assertFalse(clients.single().closed)
    }

    private inner class FakeClient(val key: DirectClientKey) : DirectClient {
        val out = MutableSharedFlow<DirectStatus>(replay = 1)
        val calls = mutableListOf<String>()
        var closed = false
        var stale = false

        override val statuses: Flow<DirectStatus> get() = out

        override suspend fun setCapability(document: String) { calls += "capability $document" }
        override fun setConnectionPath(path: ConnectionPath) { calls += "path ${path.wire}" }
        override fun setLocalRoute(active: Boolean) { calls += "local $active" }
        override fun setTicket(enrollId: String, ticket: String, expiresAtUnixMs: Long) {
            if (stale) throw SiloDirectException(ErrorCode.STALE)
            calls += "ticket $enrollId $ticket $expiresAtUnixMs"
        }
        override suspend fun enrollFailed(enrollId: String, code: String) {
            if (stale) throw SiloDirectException(ErrorCode.STALE)
            calls += "failed $enrollId $code"
        }
        override fun noteIntent(intent: Intent) { calls += "intent $intent" }
        override suspend fun close() {
            closed = true
            events += "close ${key.baseUrl}"
        }
    }

    private inner class FakeServer : DirectServer {
        val capabilityAnswers = ArrayDeque<CapabilityAnswer>()
        var capabilityCalls = 0
        var enrollAnswer: EnrollAnswer = EnrollAnswer.NoResponse
        val enrolls = mutableListOf<Pair<String, ConnectionPath>>()
        var withdrawFailure: Exception? = null
        var withdrawHangs = false

        override suspend fun capability(account: DirectAccount): CapabilityAnswer {
            capabilityCalls++
            return capabilityAnswers.removeFirstOrNull() ?: CapabilityAnswer.Document("{doc}")
        }

        override suspend fun enroll(account: DirectAccount, nodeKey: String, connectionPath: ConnectionPath): EnrollAnswer {
            enrolls += nodeKey to connectionPath
            return enrollAnswer
        }

        override suspend fun withdraw(account: DirectAccount): Boolean {
            events += "withdraw"
            withdrawFailure?.let { throw it }
            if (withdrawHangs) awaitCancellation()
            return true
        }
    }
}

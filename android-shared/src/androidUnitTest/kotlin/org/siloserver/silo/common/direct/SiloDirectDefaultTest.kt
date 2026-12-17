package org.siloserver.silo.common.direct

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.direct.ConnectionPath
import org.siloserver.direct.Intent
import org.siloserver.direct.MediaTransport
import org.siloserver.direct.Reading
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.repository.MediaTransportAdvice

/**
 * Direct by default on Automatic: the start's wait for a path, its one bound
 * counted from the search, the cases with no wait, and the keep-awake.
 */
class SiloDirectDefaultTest {

    private val logs = mutableListOf<String>()
    private val clients = mutableListOf<Client>()
    private val server = Server()

    private val account = DirectAccount(
        entryId = "entry-1", localAccountId = "local-1", baseUrl = "https://silo.example/base", deviceId = "device-1",
        serverId = "server-1", userId = "user-1", profileId = "profile-1", signedIn = true,
    )
    private val own = AuthScopeSnapshot(
        serverId = "entry-1", profileId = "profile-1", serverUrl = "https://silo.example/base", profileToken = null, accountId = "local-1",
    )
    private val search = SiloDirectCoordinator.DIRECT_SEARCH_MS

    private fun TestScope.coordinator() = SiloDirectCoordinator(
        scope = backgroundScope,
        clients = DirectClientFactory { Client().also { clients += it } },
        server = server,
        log = { logs += it },
        now = { currentTime },
    )

    /** A coordinator with its client made and [first] as the client's status. */
    private fun TestScope.started(first: DirectStatus = idle): SiloDirectCoordinator = coordinator().also {
        it.update(account)
        runCurrent()
        client.emit(first)
    }

    private val client get() = clients.single()

    private fun status(engine: String, path: String, reason: String, lowPower: Boolean = false) = DirectStatus(
        engine = engine, path = path, advice = if (reason.isEmpty()) "direct" else "regular", adviceReason = reason,
        facts = emptyList(), actions = emptyList(), lowPower = lowPower,
    )

    private val idle = status("off", "regular", "path_unconfirmed")
    private val starting = status("starting", "regular", "path_unconfirmed")
    private val searching = status("active", "regular", "path_unconfirmed")
    private val direct = status("active", "direct", "")

    /** The answer and how long it took. */
    private suspend fun TestScope.timed(answer: suspend () -> MediaTransportAdvice): Pair<String, Long> {
        val start = currentTime
        val advice = answer()
        return (if (advice is MediaTransportAdvice.Send) advice.transport else advice.toString()) to currentTime - start
    }

    // The wait

    @Test
    fun `an Automatic start with the engine coming up waits and goes Direct when the path comes`() = runTest {
        val direct = started()
        val answer = async { timed { direct.mediaTransport(own) } }
        runCurrent()
        assertEquals(listOf(Intent.PLAY), client.intents, "the wait wakes the engine itself")
        advanceTimeBy(1_000)
        client.emit(starting)
        advanceTimeBy(2_000)
        assertFalse(answer.isCompleted)
        client.emit(this@SiloDirectDefaultTest.direct)
        assertEquals("direct" to 3_000L, answer.await())
        assertTrue(logs.any { it.startsWith("direct wait: waiting up to 8000 of 8000 ms (path_unconfirmed") }, "$logs")
        assertTrue(logs.any { it == "direct wait: ended after 3000 ms: direct" }, "$logs")
    }

    @Test
    fun `an enrollment still under way is waited for like a path`() = runTest {
        val direct = started(status("off", "regular", "not_enrolled"))
        val answer = async { timed { direct.mediaTransport(own) } }
        advanceTimeBy(2_000)
        client.emit(this@SiloDirectDefaultTest.direct)
        assertEquals("direct" to 2_000L, answer.await())
    }

    @Test
    fun `a start goes regular at the bound and not before`() = runTest {
        val direct = started()
        val answer = async { timed { direct.mediaTransport(own) } }
        runCurrent()
        client.emit(starting)
        advanceTimeBy(search - 1)
        assertFalse(answer.isCompleted)
        advanceTimeBy(1)
        assertEquals("regular" to search, answer.await())
        assertTrue(logs.any { it == "direct wait: ended after $search ms: time ran out" }, "$logs")
        assertTrue(logs.any { it.startsWith("direct search: no path within $search ms (start)") }, "$logs")
    }

    @Test
    fun `the bound counts from when the engine began to look, not from the start`() = runTest {
        val direct = started()
        client.emit(starting) // the keep-awake or a detail page started it
        advanceTimeBy(5_000)
        assertEquals("regular" to search - 5_000, timed { direct.mediaTransport(own) })

        // A path lost begins a new search; a start after its bound waits for nothing.
        val lost = coordinator().also { it.update(account.copy(deviceId = "device-2")); runCurrent() }
        val second = clients.last()
        second.emit(this@SiloDirectDefaultTest.direct)
        second.emit(searching)
        advanceTimeBy(search + 1)
        assertEquals("regular" to 0L, timed { lost.mediaTransport(own) })
        assertTrue(logs.any { it == "direct search: began (path lost)" }, "$logs")
    }

    @Test
    fun `a second start on a network without Direct does not wait, until a path, the network or a changed offer`() = runTest {
        val direct = started()
        assertEquals("regular" to search, timed { direct.mediaTransport(own) })
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        assertEquals(1, client.intents.count { it == Intent.PLAY }, "a start that does not wait wakes nothing")

        direct.networkAvailable()
        runCurrent()
        assertEquals("direct wait: armed again (network change)", logs.last { it.startsWith("direct wait: armed again") })
        client.emit(idle) // the engine parked meanwhile: the start wakes it
        assertEquals("regular" to search, timed { direct.mediaTransport(own) }, "a network change: one more search")
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })

        // A return to the foreground reads the capability again: the same offer arms nothing.
        direct.foreground()
        runCurrent()
        direct.background()
        runCurrent()
        assertTrue(logs.none { it.startsWith("direct wait: armed again (capability") }, "$logs")
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) }, "a capability read that changed nothing")

        // A read that withdraws the offer changed it, and so does one that turns it on again.
        server.capability = CapabilityAnswer.Document("""{"state":"unavailable","allowed":false}""")
        direct.invalidateCapability()
        runCurrent()
        assertEquals("regular" to search, timed { direct.mediaTransport(own) }, "the offer withdrawn: one more search")
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        val armed = logs.count { it == "direct wait: armed again (capability offer changed)" }
        server.capability = CapabilityAnswer.Document(AVAILABLE)
        direct.invalidateCapability()
        runCurrent()
        assertEquals(armed + 1, logs.count { it == "direct wait: armed again (capability offer changed)" })
        assertEquals("regular" to search, timed { direct.mediaTransport(own) }, "the offer turned on: one more search")

        client.emit(this@SiloDirectDefaultTest.direct)
        assertEquals("direct wait: armed again (path direct)", logs.last { it.startsWith("direct wait: armed again") })
    }

    @Test
    fun `an account or client change arms the wait again`() = runTest {
        val direct = started()
        assertEquals("regular" to search, timed { direct.mediaTransport(own) })
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })

        // A replaced client (a new client identity for the same account).
        direct.update(account.copy(deviceId = "device-2"))
        runCurrent()
        assertEquals("regular" to search, timed { direct.mediaTransport(own) }, "a replaced client: one more search")
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })

        // An account switch.
        val other = account.copy(localAccountId = "local-2", userId = "user-2", deviceId = "device-3")
        direct.update(other)
        runCurrent()
        assertEquals("regular" to search, timed { direct.mediaTransport(own.copy(accountId = "local-2")) }, "an account switch: one more search")
    }

    @Test
    fun `no wait at all when the answer is already known`() = runTest {
        for (reason in listOf("direct_unavailable", "udp_slow", "udp_blocked", "capability_unavailable", "device_limit", "session_expired")) {
            clients.clear()
            val direct = started(status("active", "regular", reason))
            assertEquals("regular" to 0L, timed { direct.mediaTransport(own) }, reason)
            assertTrue(Intent.PLAY !in client.intents, reason)
            assertTrue("direct wait: none ($reason)" in logs, "$logs for $reason")
            assertEquals("direct transport: regular after 0 ms ($reason)", logs.last())
        }

        // The advice is direct already.
        clients.clear()
        val ready = started(direct)
        assertEquals("direct" to 0L, timed { ready.mediaTransport(own) })

        // The Local route is active for the server.
        clients.clear()
        val local = started()
        local.localRoute("entry-1")
        runCurrent()
        assertEquals("regular" to 0L, timed { local.mediaTransport(own) })
    }

    @Test
    fun `no client for the account, a borrowed identity or another account never waits and asks nothing`() = runTest {
        server.capability = CapabilityAnswer.Document("""{"state":"unavailable","allowed":false}""")
        val refused = coordinator().also { it.update(account); runCurrent() }
        assertTrue(clients.isEmpty())
        assertEquals("NotEligible" to 0L, timed { refused.mediaTransport(own) })

        server.capability = CapabilityAnswer.Document(AVAILABLE)
        clients.clear()
        val direct = started()
        for (other in listOf(own.copy(credentialGenerationId = "borrowed"), own.copy(accountId = "local-2"))) {
            assertEquals("NotEligible" to 0L, timed { direct.mediaTransport(other) })
        }
        assertTrue(client.intents.isEmpty())
        assertEquals(0, client.asked)
    }

    @Test
    fun `a Direct-only start is unchanged, the bundle waits and the app does not`() = runTest {
        val direct = coordinator()
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        direct.update(account)
        runCurrent()
        client.emit(idle)
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        assertTrue(client.intents.isEmpty(), "no intent from the app")
        assertEquals(1, client.asked)
    }

    @Test
    fun `before the first capability read ends a start waits for it, at most the limit, then for the path`() = runTest {
        val read = CompletableDeferred<CapabilityAnswer>()
        server.gate = read
        val direct = coordinator().also { it.update(account); runCurrent() }
        val answer = async { timed { direct.mediaTransport(own) } }
        advanceTimeBy(2_000)
        assertFalse(answer.isCompleted)
        read.complete(CapabilityAnswer.Document(AVAILABLE))
        runCurrent()
        client.emit(idle)
        advanceTimeBy(1_000)
        client.emit(this@SiloDirectDefaultTest.direct)
        assertEquals("direct" to 3_000L, answer.await())

        // A read that never ends: the start goes as before Silo Direct after the limit.
        server.gate = CompletableDeferred()
        val stuck = coordinator().also { it.update(account.copy(deviceId = "device-2")); runCurrent() }
        assertEquals("NotEligible" to SiloDirectCoordinator.DECISION_WAIT_MS, timed { stuck.mediaTransport(own) })
    }

    @Test
    fun `a retry or a replan asks without waiting and can move to Direct once the path is up`() = runTest {
        val direct = started()
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own, waitForDirect = false) })
        assertTrue(client.intents.isEmpty())
        client.emit(this@SiloDirectDefaultTest.direct)
        assertEquals("direct" to 0L, timed { direct.mediaTransport(own, waitForDirect = false) })
    }

    @Test
    fun `a start with the engine running and no search under way does not begin a search, after the wait is armed again`() = runTest {
        val direct = started(searching) // the keep-up started the engine: its search began then
        advanceTimeBy(search + 1)
        assertTrue(logs.any { it.startsWith("direct search: no path within $search ms (engine start)") }, "$logs")

        // Within a minute the wait is armed again (here by a network change) while the engine never parked.
        direct.networkAvailable()
        runCurrent()
        assertTrue("direct wait: armed again (network change)" in logs, "$logs")
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        assertTrue("direct wait: none (engine running, no search)" in logs, "$logs")
        assertTrue(logs.none { it == "direct search: began (start)" }, "$logs")

        // An engine that parked is woken by the start, and that search is waited for.
        client.emit(idle)
        assertEquals("regular" to search, timed { direct.mediaTransport(own) })
        assertTrue("direct search: began (start)" in logs, "$logs")
    }

    @Test
    fun `a search that ends because the engine stopped found nothing, and ends the starts waiting on it`() = runTest {
        val direct = started(searching)
        advanceTimeBy(1_000)
        val waiting = async { timed { direct.mediaTransport(own) } }
        runCurrent()
        advanceTimeBy(2_000)
        assertFalse(waiting.isCompleted)
        client.emit(idle) // the engine parked before it found a path
        assertEquals("regular" to 2_000L, waiting.await())
        assertTrue(logs.any { it.startsWith("direct search: engine stopped; starts do not wait") }, "$logs")
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) }, "the next start does not wait either")
        assertTrue(client.intents.isEmpty(), "and wakes nothing")
    }

    @Test
    fun `a waiting start that is cancelled answers nothing, and the search it waited on goes on`() = runTest {
        val direct = started(searching)
        val first = async { direct.mediaTransport(own) }
        runCurrent()
        advanceTimeBy(3_000)
        first.cancel()
        runCurrent()
        assertTrue(first.isCancelled)
        assertEquals(0, client.asked, "no advice asked")
        assertTrue(logs.none { it.startsWith("direct transport: regular") || it.startsWith("direct transport: direct") }, "$logs")
        // A second start waits only for what is left of the same search.
        assertEquals("regular" to search - 3_000, timed { direct.mediaTransport(own) })
    }

    @Test
    fun `a waiting start ends when the client changes, and goes regular`() = runTest {
        val direct = started(searching)
        val waiting = async { timed { direct.mediaTransport(own) } }
        runCurrent()
        advanceTimeBy(2_000)
        direct.update(account.copy(deviceId = "device-2")) // a new client identity replaces the client
        runCurrent()
        // No client at that moment: the start goes out on the regular path with no `media_transport`.
        assertEquals("NotEligible" to 2_000L, waiting.await())
        assertTrue(logs.any { it == "direct wait: ended after 2000 ms: client_changed" }, "$logs")
        assertEquals(2, clients.size)
    }

    // Presence

    @Test
    fun `the keep-up starts when the capability read gives the account a client, before any detail page or start`() = runTest {
        val direct = coordinator()
        direct.foreground()
        runCurrent()
        direct.update(account)
        runCurrent()
        assertEquals(listOf(Intent.DETAIL, Intent.PLAY), client.intents, "held as soon as the client is made")
        assertTrue("direct presence: held" in logs, "$logs")
    }

    @Test
    fun `a return to the background while the login is checked is not lost`() = runTest {
        val direct = started(searching)
        val check = CompletableDeferred<Unit>()
        server.loginChecks += check
        direct.foreground() // its login check is held
        runCurrent()
        direct.background()
        runCurrent()
        check.complete(Unit)
        runCurrent()
        client.intents.clear()
        advanceTimeBy(RepeatedIntentPresence.EVERY_MS * 3)
        runCurrent()
        assertEquals(emptyList(), client.intents, "no keep-up in the background")
    }

    @Test
    fun `the keep-up is released by a sign-out, an account switch and a replaced client`() = runTest {
        fun TestScope.keeps(client: Client): Boolean {
            client.intents.clear()
            advanceTimeBy(RepeatedIntentPresence.EVERY_MS)
            runCurrent()
            return client.intents.isNotEmpty()
        }
        val direct = coordinator()
        direct.foreground()
        direct.update(account)
        runCurrent()
        val first = clients.last()
        assertTrue(keeps(first))

        // A replaced client: the hold moves to the new one.
        direct.update(account.copy(deviceId = "device-2"))
        runCurrent()
        val second = clients.last()
        assertFalse(keeps(first), "the replaced client")
        assertTrue(keeps(second))

        // An account switch.
        direct.update(account.copy(localAccountId = "local-2", userId = "user-2", deviceId = "device-3"))
        runCurrent()
        val third = clients.last()
        assertFalse(keeps(second), "the previous account's client")
        assertTrue(keeps(third))

        // A sign-out.
        direct.signingOut("entry-1", "local-2") { }
        runCurrent()
        assertFalse(keeps(third), "signed out")
    }

    @Test
    fun `the path is kept up while the app is open and Direct usable, and released otherwise`() = runTest {
        val direct = started(searching)
        client.intents.clear()
        direct.foreground()
        runCurrent()
        assertEquals(listOf(Intent.DETAIL, Intent.PLAY), client.intents.take(2))
        val after = client.intents.size
        advanceTimeBy(RepeatedIntentPresence.EVERY_MS * 3)
        runCurrent()
        assertEquals(after + 6, client.intents.size, "one detail and one play every round")

        fun kept(): Boolean {
            client.intents.clear()
            advanceTimeBy(RepeatedIntentPresence.EVERY_MS)
            runCurrent()
            return client.intents.isNotEmpty()
        }

        direct.background()
        runCurrent()
        assertFalse(kept(), "background")
        direct.foreground()
        runCurrent()
        assertTrue(kept())

        direct.localRoute("entry-1")
        runCurrent()
        assertFalse(kept(), "Local route")
        direct.localRoute(null)
        runCurrent()
        assertTrue(kept())

        client.emit(status("active", "regular", "path_unconfirmed", lowPower = true))
        assertFalse(kept(), "battery saver")
        client.emit(status("off", "regular", "udp_blocked"))
        assertFalse(kept(), "Direct ruled out")
        client.emit(searching)
        assertTrue(kept())

        server.ownLogin = false
        direct.update(account) // the registry reports the change of login
        runCurrent()
        assertFalse(kept(), "not the account's own login")
        assertTrue(logs.contains("direct presence: released (background)"), "$logs")
    }

    // Fakes

    private inner class Client : DirectClient {
        private val out = MutableSharedFlow<DirectStatus>(replay = 1)
        private var current = idle
        val intents = mutableListOf<Intent>()
        var asked = 0

        fun emit(status: DirectStatus) {
            current = status
            out.tryEmit(status)
            testRunCurrent()
        }

        override val statuses: Flow<DirectStatus> get() = out
        override suspend fun setCapability(document: String) = Unit
        override fun setConnectionPath(path: ConnectionPath) = Unit
        override fun setLocalRoute(active: Boolean) = Unit
        override fun setTicket(enrollId: String, ticket: String, expiresAtUnixMs: Long) = Unit
        override suspend fun enrollFailed(enrollId: String, code: String) = Unit
        override fun noteIntent(intent: Intent) { intents += intent }

        /** As the bundle on Automatic: at once, from the status now. */
        override suspend fun mediaTransport(): DirectAdvice {
            asked++
            val direct = current.advice == "direct"
            return DirectAdvice(if (direct) MediaTransport.DIRECT else MediaTransport.REGULAR, stop = false, reason = current.adviceReason.takeUnless { direct })
        }
        override suspend fun openPlan(plan: String, bearer: String): DirectRoute = error("not used")
        override fun closePlan(route: DirectRoute) = Unit
        override fun updateAuthorization(route: DirectRoute, bearer: String) = Unit
        override fun dismissAction(actionId: String, planId: String?) = Unit
        override fun sampleFailed(sampleId: String) = Unit
        override fun recordReading(reading: Reading) = Unit
        override fun status(): DirectStatus = current
        override suspend fun close() = Unit
    }

    private var testRunCurrent: () -> Unit = {}

    private fun runTest(body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest {
        testRunCurrent = { runCurrent() }
        body()
    }

    private inner class Server : DirectServer {
        var capability: CapabilityAnswer = CapabilityAnswer.Document(AVAILABLE)
        var gate: CompletableDeferred<CapabilityAnswer>? = null
        var ownLogin = true
        /** Each holds one login check, in turn, until completed. */
        val loginChecks = ArrayDeque<CompletableDeferred<Unit>>()

        override suspend fun capability(account: DirectAccount): CapabilityAnswer {
            gate?.let { return it.await() }
            return capability
        }
        override suspend fun enroll(account: DirectAccount, nodeKey: String, connectionPath: ConnectionPath): EnrollAnswer = EnrollAnswer.NoResponse
        override suspend fun withdraw(account: DirectAccount): WithdrawAnswer = WithdrawAnswer.DONE
        override suspend fun identify(account: DirectAccount): IdentityAnswer = IdentityAnswer.UNKNOWN
        override suspend fun isOwnLogin(account: DirectAccount): Boolean {
            loginChecks.removeFirstOrNull()?.await()
            return ownLogin
        }
    }

    private companion object {
        const val AVAILABLE = """{"state":"available","allowed":true,"hosts":[]}"""
    }
}

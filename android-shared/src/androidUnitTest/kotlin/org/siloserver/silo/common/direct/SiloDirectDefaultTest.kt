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
import org.siloserver.silo.repository.SignOutTarget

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
        regularIsMuchFaster = { it in muchFaster },
    )

    /** The saved accounts whose regular path measured much faster on the network in use. */
    private val muchFaster = mutableSetOf<String>()

    /** A coordinator with its client made and [first] as the client's status. */
    private fun TestScope.started(first: DirectStatus = idle): SiloDirectCoordinator = coordinator().also {
        it.update(account)
        runCurrent()
        client.emit(first)
    }

    private val client get() = clients.single()

    private fun status(
        engine: String, path: String, reason: String, lowPower: Boolean = false, actions: List<DirectAction> = emptyList(), facts: List<String> = emptyList(),
    ) = DirectStatus(
        engine = engine, path = path, advice = if (reason.isEmpty()) "direct" else "regular", adviceReason = reason,
        facts = facts, actions = actions, lowPower = lowPower,
    )

    private val enroll = DirectAction.Enroll("e0", "enroll-e0", "demand", "node-key", ConnectionPath.DIRECT_ONLY)

    private val idle = status("off", "regular", "path_unconfirmed")
    private val starting = status("starting", "regular", "path_unconfirmed")
    private val searching = status("active", "regular", "path_unconfirmed")
    private val direct = status("active", "direct", "")
    /** Direct only with no path, as the engine reports it: Direct is advised all the same. */
    private val strictNoPath = status("active", "regular", "")
    /** Just after the switch from Direct only: the ticket stopped counting until the bundle has enrolled again. */
    private val enrolling = status("active", "regular", "not_enrolled")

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
    }

    @Test
    fun `a second start on a network without Direct does not wait, until the network changes`() = runTest {
        val direct = started()
        client.onPlay = searching // a woken engine comes up, enrolled, and looks for the whole bound
        assertEquals("regular" to search, timed { direct.mediaTransport(own) })
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        assertEquals(1, client.intents.count { it == Intent.PLAY }, "a start that does not wait wakes nothing")

        direct.networkAvailable()
        runCurrent()
        client.emit(idle) // the engine parked meanwhile: the start wakes it
        assertEquals("regular" to search, timed { direct.mediaTransport(own) }, "a network change: one more search")
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
    }

    @Test
    fun `no wait at all when the answer is already known`() = runTest {
        for (reason in listOf("direct_unavailable", "udp_slow", "udp_blocked", "capability_unavailable", "device_limit", "session_expired")) {
            clients.clear()
            val direct = started(status("active", "regular", reason))
            assertEquals("regular" to 0L, timed { direct.mediaTransport(own) }, reason)
            assertTrue(Intent.PLAY !in client.intents, reason)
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

    // Leaving Direct only. The fake reports what the engine reports there: Direct only advises Direct
    // whether or not a path is there (reason empty), a refusal turns it regular, and the switch to
    // Automatic reads `not_enrolled` until the bundle has enrolled again, with the facts unchanged.

    /** A coordinator on Direct only with its client made and [first] as the client's status, after the client took a ticket. */
    private fun TestScope.onDirectOnly(first: DirectStatus): SiloDirectCoordinator = coordinator().also {
        it.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        it.update(account)
        runCurrent()
        client.afterTicket = first
        client.emit(first.copy(actions = listOf(enroll)))
        client.afterTicket = null
    }

    /** The viewer picks Automatic (the Switch to Automatic button or Settings); the engine then reports [after]. */
    private fun TestScope.toAutomatic(direct: SiloDirectCoordinator, after: DirectStatus = enrolling) {
        client.afterConnectionPath = after
        direct.connectionPath(ConnectionPath.AUTOMATIC, "local-1")
        runCurrent()
    }

    @Test
    fun `a start stopped on Direct only had its search, and the retry on Automatic does not wait`() = runTest {
        val direct = onDirectOnly(strictNoPath)
        // The bundle's own start wait (10 s) outlasts the bound: the clock ran out on Direct only.
        advanceTimeBy(10_000)

        toAutomatic(direct)
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        // The finding stands once the engine parks: a start wakes nothing.
        client.emit(status("off", "regular", "not_enrolled"))
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        assertTrue(client.intents.isEmpty(), "$logs")
    }

    // A network change. The bundle may notice it later than the app: until it reports without them, the facts
    // it listed at the change are the old network's. They still end the waits; they neither mark nor end the
    // search the change began, so that starts wait on it once the bundle has caught up.

    @Test
    fun `the old network's fact does not mark the search a network change began`() = runTest {
        // After a stop during a play and the switch: the reason reads not_enrolled, the fact is the old network's.
        val direct = onDirectOnly(this@SiloDirectDefaultTest.direct)
        client.emit(strictNoPath)
        val gone = status("active", "regular", "not_enrolled", facts = listOf("direct_unavailable"))
        toAutomatic(direct, gone)
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })

        // The device moves to another network; the bundle reports once more before it has noticed, then without the fact.
        direct.networkAvailable()
        runCurrent()
        advanceTimeBy(1_000)
        client.emit(gone)
        advanceTimeBy(1_000)
        client.emit(enrolling)
        val answer = async { timed { direct.mediaTransport(own) } }
        advanceTimeBy(1_000)
        assertFalse(answer.isCompleted, "$logs")
        client.emit(this@SiloDirectDefaultTest.direct)
        assertEquals("direct" to 1_000L, answer.await())

        // A fact the bundle reports for the new network ends the waits again.
        client.emit(gone)
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
    }

    @Test
    fun `an expired finding renews one confirmation wait on the still active engine`() = runTest {
        val coordinator = started(searching)
        advanceTimeBy(search + DirectPathSearch.FINDING_MS - 1)
        assertEquals("regular" to 0L, timed { coordinator.mediaTransport(own) })
        advanceTimeBy(1)
        val first = async { timed { coordinator.mediaTransport(own) } }
        advanceTimeBy(1_000)
        val second = async { timed { coordinator.mediaTransport(own) } }
        advanceTimeBy(1_000)
        client.emit(direct)
        assertEquals("direct" to 2_000L, first.await())
        assertEquals("direct" to 1_000L, second.await())
        assertTrue(client.intents.isEmpty())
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

    // The much faster path

    @Test
    fun `where regular measured much faster a start names it at once and asks nothing`() = runTest {
        muchFaster += "local-1"
        for (status in listOf(idle, searching, direct)) {
            clients.clear()
            val coordinator = started(status)
            assertEquals("regular" to 0L, timed { coordinator.mediaTransport(own) }, "$status")
            assertEquals("regular" to 0L, timed { coordinator.mediaTransport(own, waitForDirect = false) }, "a replan the viewer asked for")
            assertEquals(0, client.asked)
            assertTrue(client.intents.isEmpty())
        }
    }

    @Test
    fun `a recovery asks the client however the paths measured`() = runTest {
        muchFaster += "local-1"
        val coordinator = started(direct)
        assertEquals("direct" to 0L, timed { coordinator.mediaTransport(own, waitForDirect = false, recovery = true) })
        assertEquals(1, client.asked)
    }

    @Test
    fun `Direct only and another account go by their own rule`() = runTest {
        muchFaster += "local-1"
        val directOnly = onDirectOnly(direct)
        assertEquals("direct" to 0L, timed { directOnly.mediaTransport(own) })

        muchFaster.clear()
        muchFaster += "local-2"
        clients.clear()
        val coordinator = started(direct)
        assertEquals("direct" to 0L, timed { coordinator.mediaTransport(own) })
    }

    // What counts as "found nothing"

    @Test
    fun `an engine that stops during a search found nothing, ends the starts waiting on it, and the next start waits again`() = runTest {
        val direct = started(searching)
        advanceTimeBy(1_000)
        val waiting = async { timed { direct.mediaTransport(own) } }
        runCurrent()
        advanceTimeBy(2_000)
        assertFalse(waiting.isCompleted)
        client.emit(idle) // the hold went (the app left, battery saver) and the engine parked before it found a path
        assertEquals("regular" to 2_000L, waiting.await())

        // The engine could not look: the next start wakes it and waits on its search.
        client.onPlay = starting
        val next = async { timed { direct.mediaTransport(own) } }
        runCurrent()
        assertEquals(listOf(Intent.PLAY), client.intents)
        advanceTimeBy(3_000)
        client.emit(this@SiloDirectDefaultTest.direct)
        assertEquals("direct" to 3_000L, next.await())
    }

    // Presence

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
    }

    // Plans and the hold

    /** A start answered Direct, and its plan opened as [executor]. */
    private suspend fun TestScope.openedPlan(direct: SiloDirectCoordinator, executor: org.siloserver.direct.PlanRoute.Executor): DirectPlanHandle {
        val advice = direct.mediaTransport(own) as MediaTransportAdvice.Send
        client.executor = executor
        val handle = direct.openPlan(advice.binding, "{}", "bearer")
        runCurrent()
        return handle
    }

    private fun TestScope.kept(client: Client): Boolean {
        client.intents.clear()
        advanceTimeBy(RepeatedIntentPresence.EVERY_MS)
        runCurrent()
        return client.intents.isNotEmpty()
    }

    @Test
    fun `the hold stays in the background while a plan is open and goes when the last one closes`() = runTest {
        val direct = started(this@SiloDirectDefaultTest.direct)
        direct.foreground()
        runCurrent()
        val first = openedPlan(direct, org.siloserver.direct.PlanRoute.Executor.GATEWAY)
        val second = openedPlan(direct, org.siloserver.direct.PlanRoute.Executor.APP) // the next episode, regular
        direct.background()
        runCurrent()
        assertTrue(kept(client), "a play goes on in the background: $logs")
        direct.closePlan(first)
        runCurrent()
        assertTrue(kept(client), "one plan still open")
        direct.closePlan(second)
        runCurrent()
        assertFalse(kept(client), "nothing plays")

        // A plan opened in the background (autoplay with the app hidden) holds it again.
        openedPlan(direct, org.siloserver.direct.PlanRoute.Executor.GATEWAY)
        assertTrue(kept(client))
    }

    // A sign-out

    @Test
    fun `after a sign-out the next account's first start waits for its own capability read`() = runTest {
        val direct = started()
        val withdrawal = CompletableDeferred<WithdrawAnswer>()
        server.withdrawal = withdrawal
        val signingOut = async { direct.signingOut("entry-1", "local-1") { true } }
        runCurrent()
        // The next account comes while the sign-out still holds the client's lifecycle.
        val other = account.copy(localAccountId = "local-2", userId = "user-2", deviceId = "device-2")
        direct.update(other)
        runCurrent()
        val answer = async { timed { direct.mediaTransport(own.copy(accountId = "local-2")) } }
        runCurrent()
        assertFalse(answer.isCompleted, "the signed-out account's state is not the new account's: $logs")

        advanceTimeBy(1_000)
        withdrawal.complete(WithdrawAnswer.DONE)
        runCurrent()
        signingOut.await()
        assertEquals(2, clients.size, "the new account's client: $logs")
        clients.last().emit(idle)
        advanceTimeBy(1_000)
        clients.last().emit(this@SiloDirectDefaultTest.direct)
        assertEquals("direct" to 2_000L, answer.await())
    }

    // Fakes

    private inner class Client : DirectClient {
        private val out = MutableSharedFlow<DirectStatus>(replay = 1)
        private var current = idle
        val intents = mutableListOf<Intent>()
        var asked = 0
        private var local = false

        /** What the engine reports when a `play` intent finds it parked: null, it stays parked. */
        var onPlay: DirectStatus? = null
        /** What the engine reports after a ticket. */
        var afterTicket: DirectStatus? = null
        /** The executor of the next plan opened. */
        var executor = org.siloserver.direct.PlanRoute.Executor.GATEWAY

        fun emit(status: DirectStatus) {
            post(status)
            testRunCurrent()
        }

        /** A status reported from inside a call: the coordinator reads it once that call is over. */
        private fun post(status: DirectStatus) {
            current = status
            out.tryEmit(status)
        }

        override val statuses: Flow<DirectStatus> get() = out
        override suspend fun setCapability(document: String) = Unit
        /** What the engine reports when the connection path changes: null, nothing new. */
        var afterConnectionPath: DirectStatus? = null
        override fun setConnectionPath(path: ConnectionPath) { afterConnectionPath?.let(::post) }
        override fun setLocalRoute(active: Boolean) { local = active }
        override fun setTicket(enrollId: String, ticket: String, expiresAtUnixMs: Long) { afterTicket?.let(::post) }
        override suspend fun enrollFailed(enrollId: String, code: String) = Unit
        override fun noteIntent(intent: Intent) {
            intents += intent
            if (intent == Intent.PLAY && current.engine == "off") onPlay?.let(::post)
        }

        /** As the bundle on Automatic: at once, from the status now. */
        override suspend fun mediaTransport(): DirectAdvice {
            asked++
            if (local) return DirectAdvice(MediaTransport.REGULAR, stop = false, reason = "local_route")
            val direct = current.advice == "direct"
            return DirectAdvice(if (direct) MediaTransport.DIRECT else MediaTransport.REGULAR, stop = false, reason = current.adviceReason.takeUnless { direct })
        }
        override suspend fun openPlan(plan: String, bearer: String): DirectRoute =
            DirectRoute(plan, "plan-1", executor, if (executor == org.siloserver.direct.PlanRoute.Executor.GATEWAY) MediaTransport.DIRECT else MediaTransport.REGULAR, requireHttp11 = false)
        override fun closePlan(route: DirectRoute) = Unit
        override fun updateAuthorization(route: DirectRoute, bearer: String) = Unit
        override fun dismissAction(actionId: String, planId: String?) = Unit
        override fun sampleFailed(sampleId: String) = Unit
        override fun recordReading(reading: Reading) = Unit
        // The speed test's calls: nothing here asks for them.
        override suspend fun openProbe(sizeBytes: Long, bearer: String): DirectProbeUrl = error("no probe in these tests")
        override fun speedComparison(): DirectSpeedComparison = DirectSpeedComparison(null, null)
        override fun status(): DirectStatus = current
        override suspend fun close() = Unit
    }

    private var testRunCurrent: () -> Unit = {}

    private fun runTest(body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest {
        testRunCurrent = { runCurrent() }
        body()
    }

    private inner class Server : DirectServer {
        var gate: CompletableDeferred<CapabilityAnswer>? = null
        var ownLogin = true
        /** Each holds one login check, in turn, until completed. */
        val loginChecks = ArrayDeque<CompletableDeferred<Unit>>()
        var withdrawal: CompletableDeferred<WithdrawAnswer>? = null

        override suspend fun capability(account: DirectAccount): CapabilityAnswer = gate?.await() ?: CapabilityAnswer.Document(AVAILABLE)
        override suspend fun enroll(account: DirectAccount, nodeKey: String, connectionPath: ConnectionPath): EnrollAnswer =
            EnrollAnswer.Ticket("ticket", Long.MAX_VALUE)
        override suspend fun withdraw(account: DirectAccount, signOutTarget: SignOutTarget?): WithdrawAnswer = withdrawal?.await() ?: WithdrawAnswer.DONE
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

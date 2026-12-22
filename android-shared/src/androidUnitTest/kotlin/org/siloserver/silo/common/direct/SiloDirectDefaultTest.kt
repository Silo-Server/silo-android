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
import org.junit.Assume.assumeTrue
import org.siloserver.direct.ConnectionPath
import org.siloserver.direct.Intent
import org.siloserver.direct.MediaTransport
import org.siloserver.direct.Reading
import org.siloserver.silo.common.BuildConfig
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

    private fun enroll(id: String, path: ConnectionPath = ConnectionPath.AUTOMATIC) = DirectAction.Enroll(id, "enroll-$id", "demand", "node-key", path)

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
        client.onPlay = searching // a woken engine comes up, enrolled, and looks for the whole bound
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
        client.emit(idle)
        assertEquals("regular" to search, timed { direct.mediaTransport(own) }, "the offer withdrawn: one more search")
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        val armed = logs.count { it == "direct wait: armed again (capability offer changed)" }
        server.capability = CapabilityAnswer.Document(AVAILABLE)
        direct.invalidateCapability()
        runCurrent()
        assertEquals(armed + 1, logs.count { it == "direct wait: armed again (capability offer changed)" })
        client.emit(idle)
        assertEquals("regular" to search, timed { direct.mediaTransport(own) }, "the offer turned on: one more search")

        client.emit(this@SiloDirectDefaultTest.direct)
        assertEquals("direct wait: armed again (path direct)", logs.last { it.startsWith("direct wait: armed again") })
    }

    @Test
    fun `an account or client change arms the wait again`() = runTest {
        val direct = started()
        client.onPlay = searching
        assertEquals("regular" to search, timed { direct.mediaTransport(own) })
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })

        // A replaced client (a new client identity for the same account).
        direct.update(account.copy(deviceId = "device-2"))
        runCurrent()
        clients.last().onPlay = searching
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
        client.emit(status("off", "regular", "")) // parked, and Direct advised all the same
        assertEquals("direct" to 0L, timed { direct.mediaTransport(own) })
        assertTrue(client.intents.isEmpty(), "no intent from the app")
        assertEquals(1, client.asked)
    }

    // Leaving Direct only. The fake reports what the engine reports there: Direct only advises Direct
    // whether or not a path is there (reason empty), a refusal turns it regular, and the switch to
    // Automatic reads `not_enrolled` until the bundle has enrolled again, with the facts unchanged.
    // Direct only reads the same with and without a ticket, so the tests say which it is.

    /** A coordinator on Direct only with its client made and [first] as the client's status, after the client took a ticket unless [ticket] is false. */
    private fun TestScope.onDirectOnly(first: DirectStatus, ticket: Boolean = true): SiloDirectCoordinator = coordinator().also {
        it.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        it.update(account)
        runCurrent()
        if (ticket) {
            server.enrollment = EnrollAnswer.Ticket("ticket", Long.MAX_VALUE)
            client.afterTicket = first
            client.emit(first.copy(actions = listOf(enroll("e0", ConnectionPath.DIRECT_ONLY))))
            client.afterTicket = null
        } else {
            client.emit(first)
        }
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
        assertTrue(logs.any { it.startsWith("direct search: no path within $search ms (engine start); starts do not wait") }, "$logs")

        toAutomatic(direct)
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        assertTrue("direct wait: none (no_path_found)" in logs, "$logs")
        // The finding stands once the engine parks: a start wakes nothing.
        client.emit(status("off", "regular", "not_enrolled"))
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        assertTrue(client.intents.isEmpty(), "$logs")
    }

    @Test
    fun `an engine that restarted on Direct only is waited for on Automatic for what is left of its search`() = runTest {
        for (pathComes in listOf(true, false)) {
            logs.clear()
            clients.clear()
            val direct = onDirectOnly(status("off", "regular", ""))
            client.emit(status("starting", "regular", "")) // the return to the app restarts it
            advanceTimeBy(1_000)
            client.emit(strictNoPath)
            advanceTimeBy(2_000)

            toAutomatic(direct)
            val answer = async { timed { direct.mediaTransport(own) } }
            runCurrent()
            assertTrue(logs.any { it.startsWith("direct wait: waiting up to 5000 of $search ms") }, "$logs")
            if (pathComes) {
                advanceTimeBy(2_000)
                client.emit(this@SiloDirectDefaultTest.direct)
                assertEquals("direct" to 2_000L, answer.await())
            } else {
                assertEquals("regular" to 5_000L, answer.await())
            }
        }
    }

    @Test
    fun `a network change after a stop on Direct only restarts the search, and the switch waits for what is left`() = runTest {
        val direct = onDirectOnly(strictNoPath)
        advanceTimeBy(search + 1) // network A: nothing found
        direct.networkAvailable()
        runCurrent()
        assertTrue("direct wait: armed again (network change)" in logs, "$logs")
        assertTrue("direct search: began (network change)" in logs, "$logs")
        advanceTimeBy(2_000)

        toAutomatic(direct)
        val answer = async { timed { direct.mediaTransport(own) } }
        runCurrent()
        assertTrue(logs.any { it.startsWith("direct wait: waiting up to 6000 of $search ms") }, "$logs")
        advanceTimeBy(1_000)
        client.emit(this@SiloDirectDefaultTest.direct)
        assertEquals("direct" to 1_000L, answer.await())
    }

    @Test
    fun `a round trip through Direct only neither begins nor ends a search`() = runTest {
        val direct = started(searching)
        direct.connectionPath(ConnectionPath.AUTOMATIC, "local-1")
        runCurrent()
        advanceTimeBy(2_000)
        client.afterConnectionPath = strictNoPath
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        runCurrent()
        advanceTimeBy(2_000)
        toAutomatic(direct)
        assertTrue(logs.none { it.startsWith("direct search: ended") || it.startsWith("direct wait: armed again") }, "$logs")

        assertEquals("regular" to 4_000L, timed { direct.mediaTransport(own) })
        assertEquals(1, logs.count { it.startsWith("direct search: began") }, "$logs")
    }

    @Test
    fun `a refusal on Direct only records no finding at the switch`() = runTest {
        server.enrollment = EnrollAnswer.Problem("direct_device_limit")
        val direct = coordinator()
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        direct.update(account)
        runCurrent()
        // The engine runs and asks for a ticket; the server refuses it, and the bundle turns the advice regular.
        client.afterRefusal = status("active", "regular", "device_limit")
        client.emit(status("active", "regular", "", actions = listOf(enroll("e1", ConnectionPath.DIRECT_ONLY))))
        assertEquals("direct_device_limit", direct.state.value.enrollRefusal)
        advanceTimeBy(search + 1)

        // The bundle forgets a refusal at a capability handover and advises Direct again, with no ticket:
        // a search a network change begins there runs out with no finding either.
        client.emit(strictNoPath)
        direct.networkAvailable()
        runCurrent()
        assertTrue("direct search: began (network change)" in logs, "$logs")
        advanceTimeBy(search + 1)

        // The switch clears the refusal in the bundle, which enrolls again.
        toAutomatic(direct)
        assertTrue(logs.none { it.contains("starts do not wait") }, "$logs")

        // The engine parks; later an enrollment succeeds and the refusal is gone. A start wakes the engine and waits.
        client.emit(status("off", "regular", "not_enrolled"))
        server.enrollment = EnrollAnswer.Ticket("ticket", Long.MAX_VALUE)
        client.afterTicket = idle
        client.emit(status("off", "regular", "not_enrolled", actions = listOf(enroll("e2"))))
        assertEquals(null, direct.state.value.enrollRefusal)
        client.onPlay = searching
        val answer = async { timed { direct.mediaTransport(own) } }
        advanceTimeBy(1_000)
        assertFalse(answer.isCompleted, "$logs")
        client.emit(this@SiloDirectDefaultTest.direct)
        assertEquals("direct" to 1_000L, answer.await())
    }

    @Test
    fun `a path lost during a play on Direct only leaves a fact and then a finding, and the retry on Automatic does not wait`() = runTest {
        val stopped = status("active", "regular", "", facts = listOf("direct_unavailable"))
        // The tap comes while the fact holds, and after it has run out (it lasts a minute). The engine reports
        // the lost path and the fact in one status, or the path first and the fact a second later.
        for (tapAfter in listOf(3_000L, 65_000L)) for (together in listOf(true, false)) {
            val case = "tap after $tapAfter ms, fact with the path's loss: $together"
            logs.clear()
            clients.clear()
            val direct = onDirectOnly(this@SiloDirectDefaultTest.direct)
            if (!together) {
                client.emit(strictNoPath)
                advanceTimeBy(1_000)
            }
            client.emit(stopped)
            assertEquals(listOf("direct search: began (path lost)"), logs.filter { it.startsWith("direct search:") }, "the fact does not keep the search from running: $case")
            val since = if (together) 0L else 1_000L

            if (tapAfter < 60_000) {
                advanceTimeBy(tapAfter - since)
                // The reason reads not_enrolled after the switch; the fact is still there.
                toAutomatic(direct, status("active", "regular", "not_enrolled", facts = listOf("direct_unavailable")))
                assertEquals("regular" to 0L, timed { direct.mediaTransport(own) }, case)
                assertTrue("direct wait: none (direct_unavailable)" in logs, "$case: $logs")
            } else {
                // Still on Direct only when the search runs out: this network found nothing.
                advanceTimeBy(60_000 - since)
                assertTrue(logs.any { it.startsWith("direct search: no path within $search ms (path lost); starts do not wait") }, "$case: $logs")
                client.emit(strictNoPath) // the fact ran out
                advanceTimeBy(tapAfter - 60_000)
                toAutomatic(direct)
                assertEquals("regular" to 0L, timed { direct.mediaTransport(own) }, case)
                assertTrue("direct wait: none (no_path_found)" in logs, "$case: $logs")
            }
        }
    }

    @Test
    fun `a search that began while a fact held is not waited on once the fact has run out`() = runTest {
        // A path lost under a play on Direct only; the viewer leaves with the stop on screen, and the engine stops.
        val direct = onDirectOnly(this@SiloDirectDefaultTest.direct)
        val stopped = status("active", "regular", "", facts = listOf("direct_unavailable"))
        client.emit(stopped)
        advanceTimeBy(3_000)
        client.emit(stopped.copy(engine = "off"))
        assertTrue(logs.none { it.contains("starts do not wait") }, "the search did not run out: $logs")

        // Back 55 s after the stop: the engine starts and looks, the fact still there. It runs out at 60 s.
        advanceTimeBy(52_000)
        client.emit(stopped)
        assertEquals(2, logs.count { it.startsWith("direct search: began") }, "$logs")
        advanceTimeBy(5_000)
        client.emit(strictNoPath)

        // The tap a second later, 6 s into that search: the viewer saw Direct fail here, and the start goes out.
        advanceTimeBy(1_000)
        toAutomatic(direct)
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        assertTrue("direct wait: none (the search met a fact)" in logs, "$logs")

        // The engine parks. The search a later start begins has met no fact, and is waited on.
        client.emit(status("off", "regular", "not_enrolled"))
        client.onPlay = enrolling
        val answer = async { timed { direct.mediaTransport(own) } }
        advanceTimeBy(1_000)
        assertFalse(answer.isCompleted, "$logs")
        client.emit(this@SiloDirectDefaultTest.direct)
        assertEquals("direct" to 1_000L, answer.await())
    }

    @Test
    fun `on Automatic a play that fell back leaves no wait behind when its fact runs out`() = runTest {
        val held = status("active", "regular", "direct_unavailable", facts = listOf("direct_unavailable"))
        // The path's loss and the fact in one status, or the path first; and with the engine restarted in that minute.
        for (together in listOf(true, false)) for (restarted in listOf(false, true)) {
            val case = "fact with the path's loss: $together, engine restarted: $restarted"
            logs.clear()
            clients.clear()
            val direct = started(this@SiloDirectDefaultTest.direct)
            if (!together) {
                client.emit(searching)
                advanceTimeBy(1_000)
            }
            client.emit(held)
            assertEquals("regular" to 0L, timed { direct.mediaTransport(own) }, case)
            assertTrue("direct wait: none (direct_unavailable)" in logs, "$case: $logs")
            if (restarted) {
                advanceTimeBy(20_000)
                client.emit(held.copy(engine = "off"))
                advanceTimeBy(10_000)
                client.emit(held.copy(engine = "starting"))
                client.emit(held)
            }

            // The fact lasts a minute. When it is gone the engine is running with no search under way.
            advanceTimeBy(if (restarted) 31_000 else 61_000)
            client.emit(searching)
            assertEquals("regular" to 0L, timed { direct.mediaTransport(own) }, case)
            assertTrue("direct wait: none (engine running, no search)" in logs, "$case: $logs")
            assertTrue(logs.none { it.contains("starts do not wait") }, "$case: $logs")
        }
    }

    @Test
    fun `a start that is waiting ends when its search meets a fact, also one gone again before the start looks`() = runTest {
        val search = DirectPathSearch(backgroundScope, search, { currentTime }, { logs += it }, enrolled = { false })
        search.observe(enrolling)
        val waiting = async { search.await(wake = {}, stillCurrent = { true }) }
        runCurrent()
        advanceTimeBy(1_000)
        assertFalse(waiting.isCompleted, "$logs")
        // Two statuses before the waiting start runs again: the fact, and the fact gone.
        search.observe(enrolling.copy(facts = listOf("direct_unavailable")))
        search.observe(enrolling)
        runCurrent()
        assertTrue(waiting.isCompleted, "$logs")
        assertEquals(DirectPathSearch.Verdict.Searching, waiting.await())
        assertTrue("direct wait: ended after 1000 ms: the search met a fact" in logs, "$logs")
    }

    @Test
    fun `a hold on a path that is there leaves no finding, whenever the engine stops`() = runTest {
        // Automatic: the bundle holds the path unfit (it lost to the regular path) while the path stays up.
        val slow = status("active", "direct", "udp_slow", facts = listOf("udp_slow"))
        started(this@SiloDirectDefaultTest.direct)
        client.emit(slow)
        advanceTimeBy(search + 1)
        client.emit(slow.copy(engine = "off", path = "regular")) // a stopped engine reports no path
        advanceTimeBy(search + 1)
        assertTrue(logs.none { it.startsWith("direct search: began") || it.contains("starts do not wait") }, "$logs")

        // Direct only: the server answered 421 on a working path, which notes the fact with the path still up.
        logs.clear()
        clients.clear()
        val misdirected = status("active", "direct", "", facts = listOf("direct_unavailable"))
        val direct = onDirectOnly(this@SiloDirectDefaultTest.direct)
        client.emit(misdirected)
        advanceTimeBy(search + 1)
        client.emit(misdirected.copy(engine = "off", path = "regular"))
        advanceTimeBy(search + 1)
        assertTrue(logs.none { it.startsWith("direct search: began") || it.contains("starts do not wait") }, "$logs")
        // The switch to Automatic then: the fact ends the wait, and nothing was found missing.
        toAutomatic(direct, status("off", "regular", "not_enrolled", facts = listOf("direct_unavailable")))
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        assertTrue("direct wait: none (direct_unavailable)" in logs, "$logs")
    }

    @Test
    fun `a stop the statuses skipped leaves no finding for the search it ended`() = runTest {
        started(searching)
        advanceTimeBy(5_000)
        client.emit(starting) // stopped and started again; the stop itself was never reported
        advanceTimeBy(3_500) // past where the search the stop ended would have run out
        assertTrue(logs.none { it.contains("starts do not wait") }, "$logs")
        client.emit(searching)
        advanceTimeBy(4_501) // the new search runs out a full bound after it was seen to begin
        assertEquals(1, logs.count { it.startsWith("direct search: no path within $search ms (engine start)") }, "$logs")
    }

    @Test
    fun `an engine seen active and then starting was stopped in between, and its search begins again`() = runTest {
        val direct = started(searching)
        advanceTimeBy(5_000)
        // The stop between the two statuses was never delivered: the client keeps only the newest.
        client.emit(starting)
        assertTrue("direct search: ended (engine stopped)" in logs, "$logs")
        assertEquals(2, logs.count { it == "direct search: began (engine start)" }, "$logs")
        val answer = async { timed { direct.mediaTransport(own) } }
        runCurrent()
        assertTrue(logs.any { it.startsWith("direct wait: waiting up to $search of $search ms") }, "$logs")
        advanceTimeBy(1_000)
        client.emit(this@SiloDirectDefaultTest.direct)
        assertEquals("direct" to 1_000L, answer.await())

        // A start that was waiting on the search the stop ended goes on at once, as after a stop it was told of.
        client.emit(searching)
        val waiting = async { timed { direct.mediaTransport(own) } }
        advanceTimeBy(2_000)
        client.emit(starting)
        assertEquals("regular" to 2_000L, waiting.await())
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
        assertTrue(logs.count { it == "direct wait: none (direct_unavailable)" } == 2, "$logs")
    }

    @Test
    fun `on Automatic the old network's fact as the reason does not end the search a network change began`() = runTest {
        // Enrolled on Automatic, a path lost under a play: the fact is the advice's reason too.
        val held = status("active", "regular", "direct_unavailable", facts = listOf("direct_unavailable"))
        val direct = started(this@SiloDirectDefaultTest.direct)
        client.emit(held)
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })

        direct.networkAvailable()
        runCurrent()
        advanceTimeBy(1_000)
        client.emit(held) // once more, before the bundle has noticed
        advanceTimeBy(1_000)
        client.emit(searching) // it noticed
        val answer = async { timed { direct.mediaTransport(own) } }
        advanceTimeBy(1_000)
        assertFalse(answer.isCompleted, "$logs")
        client.emit(this@SiloDirectDefaultTest.direct)
        assertEquals("direct" to 1_000L, answer.await())
        assertEquals(listOf("direct search: began (network change)", "direct search: path direct"), logs.filter { it.startsWith("direct search:") }, "$logs")
    }

    @Test
    fun `a fact the bundle lists again after it noticed the network change is the new network's`() = runTest {
        val held = status("active", "regular", "direct_unavailable", facts = listOf("direct_unavailable"))
        val direct = started(held)
        logs.clear()
        direct.networkAvailable()
        runCurrent()
        advanceTimeBy(1_000)
        client.emit(searching) // the bundle noticed: nothing is listed
        advanceTimeBy(1_000)
        client.emit(held)
        assertEquals(listOf("direct search: began (network change)", "direct search: ended (direct_unavailable)"), logs.filter { it.startsWith("direct search:") })
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        assertTrue("direct wait: none (direct_unavailable)" in logs, "$logs")
    }

    @Test
    fun `a fact the bundle goes on listing after a network change is this network's, and leaves no finding`() = runTest {
        val held = status("active", "regular", "direct_unavailable", facts = listOf("direct_unavailable"))
        // Two changes in a row and a bundle that goes on listing the fact: starts do not wait, and the
        // search runs out with the engine not looking.
        val direct = started(held)
        direct.networkAvailable()
        runCurrent()
        advanceTimeBy(2_000)
        client.emit(held)
        direct.networkAvailable()
        runCurrent()
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        advanceTimeBy(search + 1)
        assertTrue(logs.any { it.startsWith("direct search: ended (bound passed, direct_unavailable") }, "$logs")
        assertTrue(logs.none { it.contains("starts do not wait") }, "$logs")

        // The engine is stopped and started again during such a search: the fact is not the old network's
        // for the search that begins then, and its reason ends it.
        logs.clear()
        direct.networkAvailable()
        runCurrent()
        advanceTimeBy(2_000)
        client.emit(held.copy(engine = "starting"))
        assertEquals(
            listOf("direct search: began (network change)", "direct search: ended (engine stopped)", "direct search: began (engine start)", "direct search: ended (direct_unavailable)"),
            logs.filter { it.startsWith("direct search:") },
        )
    }

    @Test
    fun `a network change with the engine not running takes no fact for the old network's`() = runTest {
        val held = status("off", "regular", "direct_unavailable", facts = listOf("direct_unavailable"))
        val direct = started(held)
        direct.networkAvailable()
        runCurrent()
        assertTrue(logs.none { it.startsWith("direct search: began (network change)") }, "$logs")
        // The engine starts with the fact still listed: its reason ends the search, and a start does not wait.
        logs.clear()
        client.emit(held.copy(engine = "starting"))
        assertEquals(listOf("direct search: began (engine start)", "direct search: ended (direct_unavailable)"), logs.filter { it.startsWith("direct search:") })
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
    }

    @Test
    fun `a fact found on Automatic ends the wait while a round trip through Direct only hides it from the reason`() = runTest {
        for (fact in listOf("udp_slow", "udp_blocked")) {
            logs.clear()
            clients.clear()
            // A blocked network keeps the engine off for as long as its fact lasts.
            val engine = if (fact == "udp_blocked") "off" else "active"
            val direct = started(status(engine, "regular", fact, facts = listOf(fact)))
            direct.connectionPath(ConnectionPath.AUTOMATIC, "local-1")
            runCurrent()
            client.afterConnectionPath = status(engine, "regular", "", facts = listOf(fact))
            direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
            runCurrent()
            advanceTimeBy(1_000)

            toAutomatic(direct, status(engine, "regular", "not_enrolled", facts = listOf(fact)))
            assertEquals("regular" to 0L, timed { direct.mediaTransport(own) }, fact)
            assertTrue("direct wait: none ($fact)" in logs, "$fact: $logs")
        }
    }

    @Test
    fun `on Direct only an engine with no ticket records no finding, and a later start waits again`() = runTest {
        // The enrollment gets no answer: Direct only advises Direct all the same, with no path.
        val direct = onDirectOnly(strictNoPath, ticket = false)
        client.emit(status("active", "regular", "", actions = listOf(enroll("e1", ConnectionPath.DIRECT_ONLY))))
        advanceTimeBy(10_000)
        assertEquals(1, server.enrollments)
        assertTrue(logs.none { it.contains("starts do not wait") }, "$logs")
        assertTrue(logs.any { it.startsWith("direct search: ended (bound passed") }, "$logs")

        // The stopped start's retry goes out at once all the same: nothing is left of that search.
        toAutomatic(direct)
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        assertTrue("direct wait: none (engine running, no search)" in logs, "$logs")

        // The engine parks, the ticket comes: the next start wakes it and waits for the path.
        client.emit(status("off", "regular", "not_enrolled"))
        server.enrollment = EnrollAnswer.Ticket("ticket", Long.MAX_VALUE)
        client.afterTicket = idle
        client.emit(status("off", "regular", "not_enrolled", actions = listOf(enroll("e2"))))
        client.onPlay = searching
        val answer = async { timed { direct.mediaTransport(own) } }
        advanceTimeBy(1_000)
        assertFalse(answer.isCompleted, "$logs")
        client.emit(this@SiloDirectDefaultTest.direct)
        assertEquals("direct" to 1_000L, answer.await())
    }

    @Test
    fun `the debug switch forgets what the search found under its other state`() = runTest {
        assumeTrue(BuildConfig.DEBUG) // the switch is not in a release build
        val direct = started(searching)
        advanceTimeBy(search + 1)
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        assertTrue("direct wait: none (no_path_found)" in logs, "$logs")

        // Turned off (or on), the next search is waited on again.
        direct.debugUnreachable(true)
        runCurrent()
        assertTrue("direct wait: armed again (debug switch)" in logs, "$logs")
        client.emit(idle)
        client.onPlay = searching
        val answer = async { timed { direct.mediaTransport(own) } }
        advanceTimeBy(1_000)
        assertFalse(answer.isCompleted, "$logs")
        client.emit(this@SiloDirectDefaultTest.direct)
        assertEquals("direct" to 1_000L, answer.await())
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
        assertEquals(1, logs.count { it == "direct search: began (renewed confirmation)" })
        assertTrue(client.intents.isEmpty())
    }

    @Test
    fun `a frozen renewal leaves the next start a full wait before cooldown resumes`() = runTest {
        var frozenMs = 0L
        val paths = DirectPathSearch(backgroundScope, search, { currentTime + frozenMs }, { logs += it }, enrolled = { true })
        paths.observe(searching)
        advanceTimeBy(search + DirectPathSearch.FINDING_MS)

        suspend fun waitForPath() = paths.await(wake = { error("already running") }, stillCurrent = { true })
        val interrupted = async { waitForPath() }
        runCurrent()
        assertFalse(interrupted.isCompleted)
        frozenMs = 5_000
        advanceTimeBy(search + 1)
        assertEquals(DirectPathSearch.Verdict.Searching, interrupted.await())

        val retry = async { waitForPath() }
        advanceTimeBy(search - 1)
        assertFalse(retry.isCompleted)
        advanceTimeBy(2)
        retry.await()
        assertEquals(DirectPathSearch.Verdict.NoPath, paths.verdict())
        assertEquals(DirectPathSearch.Verdict.NoPath, waitForPath())
    }

    @Test
    fun `a cleared finding waits again when the server offers Direct again`() = runTest {
        val coordinator = started(searching)
        advanceTimeBy(search + 1)
        server.capability = CapabilityAnswer.Document("""{"state":"unavailable","allowed":false}""")
        coordinator.invalidateCapability()
        runCurrent()
        assertEquals("regular" to 0L, timed { coordinator.mediaTransport(own) })
        server.capability = CapabilityAnswer.Document(AVAILABLE)
        coordinator.invalidateCapability()
        runCurrent()
        assertEquals("regular" to search, timed { coordinator.mediaTransport(own) })
        assertEquals("regular" to 0L, timed { coordinator.mediaTransport(own) })
    }

    @Test
    fun `a finding lasts ten minutes, then a start waits on the engine's search again`() = runTest {
        val direct = started(searching)
        advanceTimeBy(search + 1)
        assertTrue(logs.any { it.startsWith("direct search: no path within $search ms (engine start); starts do not wait") }, "$logs")
        client.emit(idle) // the engine parks
        client.onPlay = searching

        // Just before the ten minutes are over a start still wakes nothing and does not wait.
        advanceTimeBy(DirectPathSearch.FINDING_MS - 1_000)
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        assertTrue(client.intents.isEmpty(), "$logs")

        // After them the next start wakes the engine and waits for what it finds.
        advanceTimeBy(1_000)
        val answer = async { timed { direct.mediaTransport(own) } }
        advanceTimeBy(1_000)
        assertFalse(answer.isCompleted, "$logs")
        client.emit(this@SiloDirectDefaultTest.direct)
        assertEquals("direct" to 1_000L, answer.await())
    }

    @Test
    fun `a search that runs out while a finding holds stamps the finding again`() = runTest {
        val direct = started(searching)
        advanceTimeBy(search + 1) // the finding
        client.emit(idle)
        // Five minutes on the engine comes up again (the app is opened) and its search runs out again.
        advanceTimeBy(300_000)
        client.emit(searching)
        advanceTimeBy(search + 1)
        assertEquals(2, logs.count { it.contains("starts do not wait") }, "$logs")
        client.emit(idle)
        client.onPlay = searching

        // Ten minutes after the first finding the second still holds: a start wakes nothing.
        advanceTimeBy(DirectPathSearch.FINDING_MS - 300_000)
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        assertTrue(client.intents.isEmpty(), "$logs")

        // Ten minutes after the second a start waits again.
        advanceTimeBy(300_000)
        val answer = async { timed { direct.mediaTransport(own) } }
        advanceTimeBy(1_000)
        assertFalse(answer.isCompleted, "$logs")
        client.emit(this@SiloDirectDefaultTest.direct)
        assertEquals("direct" to 1_000L, answer.await())
    }

    @Test
    fun `a ticket does not count on Direct only once the bundle asks for another, until one is taken`() = runTest {
        // The bundle's ticket stopped counting (the server turned it down) and the new enrollment gets no answer.
        onDirectOnly(strictNoPath)
        advanceTimeBy(2_000)
        server.enrollment = EnrollAnswer.NoResponse
        client.emit(status("active", "regular", "", actions = listOf(enroll("e1", ConnectionPath.DIRECT_ONLY))))
        advanceTimeBy(search)
        assertEquals(2, server.enrollments)
        assertTrue(logs.any { it.startsWith("direct search: ended (bound passed") }, "$logs")
        assertTrue(logs.none { it.contains("starts do not wait") }, "$logs")
    }

    @Test
    fun `a ticket the bundle refuses to take does not count on Direct only`() = runTest {
        onDirectOnly(strictNoPath, ticket = false)
        client.rejectTicket = true
        server.enrollment = EnrollAnswer.Ticket("ticket", Long.MAX_VALUE)
        client.emit(status("active", "regular", "", actions = listOf(enroll("e1", ConnectionPath.DIRECT_ONLY))))
        advanceTimeBy(search + 1)
        assertEquals(1, server.enrollments)
        assertTrue(logs.any { it.startsWith("enroll e1 answer refused") }, "$logs")
        assertTrue(logs.any { it.startsWith("direct search: ended (bound passed") }, "$logs")
        assertTrue(logs.none { it.contains("starts do not wait") }, "$logs")
    }

    @Test
    fun `a ticket does not pass to another account's client on Direct only`() = runTest {
        val direct = onDirectOnly(strictNoPath)
        advanceTimeBy(1_000)
        direct.update(account.copy(localAccountId = "local-2", userId = "user-2", deviceId = "device-2"))
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-2")
        runCurrent()
        assertEquals(2, clients.size, "$logs")
        logs.clear()
        // The new account's client has taken no ticket yet.
        clients.last().emit(strictNoPath)
        advanceTimeBy(search + 1)
        assertTrue(logs.any { it.startsWith("direct search: ended (bound passed") }, "$logs")
        assertTrue(logs.none { it.contains("starts do not wait") }, "$logs")
    }

    @Test
    fun `a ticket taken on Direct only does not count once the connection path has changed`() = runTest {
        val direct = onDirectOnly(strictNoPath)
        advanceTimeBy(2_000)
        // To Automatic and back within the search: the bundle stopped counting the ticket, and Direct only hides that.
        toAutomatic(direct)
        client.afterConnectionPath = strictNoPath
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        runCurrent()
        advanceTimeBy(search)
        assertTrue(logs.none { it.contains("starts do not wait") }, "$logs")
    }

    @Test
    fun `the switch from Direct only with no path and no search under way begins none`() = runTest {
        // No ticket, so the search that ran out left no finding either: nothing is under way at the switch.
        val direct = onDirectOnly(strictNoPath, ticket = false)
        advanceTimeBy(search + 1)
        assertTrue(logs.none { it.contains("starts do not wait") }, "$logs")

        toAutomatic(direct)
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        assertTrue("direct wait: none (engine running, no search)" in logs, "$logs")
        assertTrue(logs.none { it == "direct search: began (path lost)" }, "$logs")
    }

    @Test
    fun `leaving Direct only with its path up, the start waits for the new enrollment`() = runTest {
        val direct = onDirectOnly(this@SiloDirectDefaultTest.direct)
        // The path stays up while the bundle enrolls again; only the advice turns regular for that time.
        toAutomatic(direct, status("active", "direct", "not_enrolled"))
        val answer = async { timed { direct.mediaTransport(own) } }
        advanceTimeBy(300)
        assertFalse(answer.isCompleted, "$logs")
        client.emit(this@SiloDirectDefaultTest.direct)
        assertEquals("direct" to 300L, answer.await())
    }

    @Test
    fun `a Direct-only status that arrives after the switch neither clears a finding nor touches the search`() = runTest {
        // A finding recorded on Direct only stays through a late status of Direct only.
        val found = onDirectOnly(strictNoPath)
        advanceTimeBy(search + 1)
        toAutomatic(found)
        client.emit(strictNoPath)
        client.emit(enrolling)
        assertEquals("regular" to 0L, timed { found.mediaTransport(own) })
        assertTrue("direct wait: none (no_path_found)" in logs, "$logs")

        // A search under way is neither ended nor begun again by one.
        logs.clear()
        clients.clear()
        val running = onDirectOnly(strictNoPath)
        advanceTimeBy(2_000)
        toAutomatic(running)
        advanceTimeBy(1_000)
        client.emit(strictNoPath)
        client.emit(enrolling)
        assertEquals("regular" to 5_000L, timed { running.mediaTransport(own) })
        assertEquals(1, logs.count { it.startsWith("direct search: began") }, "$logs")
    }

    @Test
    fun `a network change with the engine running and no path clears a finding and begins the search again`() = runTest {
        val direct = started(searching)
        advanceTimeBy(search + 1)
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })

        direct.networkAvailable()
        runCurrent()
        assertTrue("direct wait: armed again (network change)" in logs, "$logs")
        advanceTimeBy(3_000)
        assertEquals("regular" to search - 3_000, timed { direct.mediaTransport(own) })

        // A start waiting when the network changes waits on, for the path on the new network, until its own time is up.
        direct.networkAvailable()
        runCurrent()
        for (pathComes in listOf(true, false)) {
            advanceTimeBy(2_000)
            val waiting = async { timed { direct.mediaTransport(own) } }
            runCurrent()
            advanceTimeBy(1_000)
            direct.networkAvailable()
            runCurrent()
            assertFalse(waiting.isCompleted, "$logs")
            if (pathComes) {
                advanceTimeBy(2_000)
                client.emit(this@SiloDirectDefaultTest.direct)
                assertEquals("direct" to 3_000L, waiting.await())
                client.emit(searching)
            } else {
                // 6 s were left of the search it began on; the new one runs on after it.
                assertEquals("regular" to search - 2_000, waiting.await())
                assertTrue("direct wait: ended after ${search - 2_000} ms: time ran out" in logs, "$logs")
                // The change came 5 s ago, and the search began again there: 3 s of it are left for the next start.
                assertEquals("regular" to 3_000L, timed { direct.mediaTransport(own) })
            }
        }

        // With a path there is nothing to look for again.
        client.emit(this@SiloDirectDefaultTest.direct)
        val began = logs.count { it.startsWith("direct search: began") }
        direct.networkAvailable()
        runCurrent()
        assertEquals(began, logs.count { it.startsWith("direct search: began") }, "$logs")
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

        // Within a minute the wait is armed again (here by a changed offer) while the engine never parked.
        server.capability = CapabilityAnswer.Document("""{"state":"unavailable","allowed":false}""")
        direct.invalidateCapability()
        runCurrent()
        assertTrue("direct wait: armed again (capability offer changed)" in logs, "$logs")
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        assertTrue("direct wait: none (engine running, no search)" in logs, "$logs")
        assertTrue(logs.none { it == "direct search: began (start)" }, "$logs")

        // An engine that parked is woken by the start, and that search is waited for.
        client.emit(idle)
        assertEquals("regular" to search, timed { direct.mediaTransport(own) })
        assertTrue("direct search: began (start)" in logs, "$logs")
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
        assertTrue("direct wait: none (regular_much_faster)" in logs, "$logs")
    }

    @Test
    fun `a recovery asks the client however the paths measured`() = runTest {
        muchFaster += "local-1"
        val coordinator = started(direct)
        assertEquals("direct" to 0L, timed { coordinator.mediaTransport(own, waitForDirect = false, recovery = true) })
        assertEquals(1, client.asked)
    }

    @Test
    fun `where regular measured much faster a start does not wait for the first capability read`() = runTest {
        muchFaster += "local-1"
        server.gate = CompletableDeferred()
        val coordinator = coordinator().also { it.update(account); runCurrent() }
        assertEquals("NotEligible" to 0L, timed { coordinator.mediaTransport(own) }, "sent without a transport, which is regular")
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

    @Test
    fun `an automatic test finds a path that is up or still coming, and wakes nothing for it`() = runTest {
        val up = started(direct)
        assertTrue(up.hasDirectPathToMeasure(own, waits = false))
        assertFalse(up.hasDirectPathToMeasure(own.copy(accountId = "local-2"), waits = true))
        up.localRoute("entry-1")
        runCurrent()
        assertFalse(up.hasDirectPathToMeasure(own, waits = true))

        clients.clear()
        val coming = started(starting)
        assertFalse(coming.hasDirectPathToMeasure(own, waits = false))
        val found = async { coming.hasDirectPathToMeasure(own, waits = true) }
        advanceTimeBy(3_000)
        assertFalse(found.isCompleted)
        client.emit(direct)
        assertTrue(found.await())

        clients.clear()
        val parked = started(idle)
        val began = currentTime
        assertFalse(parked.hasDirectPathToMeasure(own, waits = true))
        assertEquals(search, currentTime - began, "the wait a start gets, at most")
        assertTrue(client.intents.isEmpty())
        // It began no search: the next start wakes the engine and waits its full time.
        client.onPlay = searching
        assertEquals("regular" to search, timed { parked.mediaTransport(own) })
        assertEquals(listOf(Intent.PLAY), client.intents)

        clients.clear()
        val blocked = started(status("off", "regular", "udp_blocked", facts = listOf("udp_blocked")))
        val asked = currentTime
        assertFalse(blocked.hasDirectPathToMeasure(own, waits = true))
        assertEquals(asked, currentTime, "nothing to wait for")

        // What is left of a search under way, and nothing once it found nothing.
        clients.clear()
        val looking = started(searching)
        advanceTimeBy(5_000)
        for (left in listOf(search - 5_000, 0L)) {
            val from = currentTime
            assertFalse(looking.hasDirectPathToMeasure(own, waits = true))
            assertEquals(left, currentTime - from)
        }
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
        assertTrue("direct search: ended (engine stopped)" in logs, "$logs")
        assertTrue("direct wait: ended after 2000 ms: search ended" in logs, "$logs")
        assertTrue(logs.none { it.contains("starts do not wait") }, "no finding: $logs")

        // The engine could not look: the next start wakes it and waits on its search.
        client.onPlay = starting
        val next = async { timed { direct.mediaTransport(own) } }
        runCurrent()
        assertEquals(listOf(Intent.PLAY), client.intents)
        advanceTimeBy(3_000)
        client.emit(this@SiloDirectDefaultTest.direct)
        assertEquals("direct" to 3_000L, next.await())
    }

    @Test
    fun `an engine that never got a ticket leaves no finding at the bound`() = runTest {
        val direct = started(status("active", "regular", "not_enrolled")) // the server did not answer its enrollment
        assertEquals("regular" to search, timed { direct.mediaTransport(own) })
        assertTrue(logs.any { it.startsWith("direct search: ended (bound passed, not_enrolled") }, "$logs")
        assertTrue(logs.none { it.contains("starts do not wait") }, "$logs")

        // Once it parks, the next start wakes it and waits again; with a finding it would answer at once.
        client.emit(idle)
        assertEquals("regular" to search, timed { direct.mediaTransport(own) })
    }

    @Test
    fun `an enrolled engine with only its path missing for the whole bound leaves a finding`() = runTest {
        val direct = started(searching)
        assertEquals("regular" to search, timed { direct.mediaTransport(own) })
        assertTrue(logs.any { it.startsWith("direct search: no path within $search ms (engine start); starts do not wait") }, "$logs")
        client.emit(idle)
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        assertTrue(client.intents.isEmpty(), "nothing woken")
    }

    @Test
    fun `a bound that passes long after its time, the process frozen, leaves no finding`() = runTest {
        var frozenMs = 0L
        val direct = SiloDirectCoordinator(
            scope = backgroundScope, clients = DirectClientFactory { Client().also { clients += it } }, server = server,
            log = { logs += it }, now = { currentTime + frozenMs },
        )
        direct.update(account)
        runCurrent()
        client.emit(searching)
        frozenMs = 5_000 // the monotonic clock ran on while nothing here did
        advanceTimeBy(search + 1)
        assertTrue(logs.any { it.startsWith("direct search: ended (bound passed 5000 ms late)") }, "$logs")
        assertTrue(logs.none { it.contains("starts do not wait") }, "$logs")
    }

    @Test
    fun `a path that reads direct while the advice is regular neither ends a search nor clears a finding`() = runTest {
        val renewing = status("active", "direct", "not_enrolled") // a ticket that no longer counts being renewed
        val direct = started(searching)
        val waiting = async { timed { direct.mediaTransport(own) } }
        runCurrent()
        advanceTimeBy(1_000)
        client.emit(renewing)
        assertFalse(waiting.isCompleted, "the search goes on")
        val later = async { timed { direct.mediaTransport(own) } }
        runCurrent()
        assertFalse(later.isCompleted, "a start made now waits on the same search")
        advanceTimeBy(1_000)
        client.emit(this@SiloDirectDefaultTest.direct)
        assertEquals("direct" to 2_000L, waiting.await(), "the advice ends it")
        assertEquals("direct" to 1_000L, later.await())

        // A finding stays through a path that reads direct, and goes with advice that is direct.
        client.emit(searching)
        assertTrue("direct search: began (path lost)" in logs, "$logs")
        advanceTimeBy(search + 1)
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        client.emit(renewing)
        assertTrue(logs.none { it == "direct wait: armed again (path direct)" }, "$logs")
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        client.emit(this@SiloDirectDefaultTest.direct)
        assertTrue("direct wait: armed again (path direct)" in logs, "$logs")

        // Advice that goes from Direct to a renewal begins a search: a start waits for the ticket.
        client.emit(renewing)
        val again = async { timed { direct.mediaTransport(own) } }
        runCurrent()
        advanceTimeBy(500)
        client.emit(this@SiloDirectDefaultTest.direct)
        assertEquals("direct" to 500L, again.await())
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
        direct.signingOut("entry-1", "local-2") { true }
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

    // A refused device

    @Test
    fun `a refused device holds nothing after a capability read and does not wait at a start`() = runTest {
        server.enrollment = EnrollAnswer.Problem("direct_device_limit")
        val direct = coordinator()
        direct.foreground()
        direct.update(account)
        runCurrent()
        client.afterRefusal = status("off", "regular", "device_limit")
        client.emit(status("off", "regular", "not_enrolled", actions = listOf(enroll("e1"))))
        assertEquals("direct_device_limit", direct.state.value.enrollRefusal)
        assertEquals(1, server.enrollments)

        // The bundle forgets the refusal at every capability handover and reads not_enrolled again.
        client.afterCapability = status("off", "regular", "not_enrolled")
        direct.foreground()
        runCurrent()
        direct.invalidateCapability()
        runCurrent()
        assertTrue("direct presence: released (enroll_refused)" in logs, "$logs")
        client.intents.clear()
        advanceTimeBy(RepeatedIntentPresence.EVERY_MS * 3)
        runCurrent()
        assertEquals(emptyList(), client.intents, "no intent from a capability read or a foreground return")

        // A detail page still reports its intent: that is the retry.
        direct.noteIntent(Intent.DETAIL)
        runCurrent()
        assertEquals(listOf(Intent.DETAIL), client.intents)

        // A start does not wait: the refusal is known, whatever the bundle reads after the handover.
        server.enrollMs = 400
        client.intents.clear()
        client.onPlay = status("starting", "regular", "not_enrolled", actions = listOf(enroll("e2")))
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })
        assertEquals(emptyList(), client.intents, "the start itself wakes nothing")
        assertEquals(1, server.enrollments)
        assertTrue("direct wait: none (enroll_refused)" in logs, "$logs")

        // The play's own intent is the retry, as before the change, and the server refuses it again.
        direct.noteIntent(Intent.PLAY)
        advanceTimeBy(400)
        runCurrent()
        assertEquals(listOf(Intent.PLAY), client.intents)
        assertEquals(2, server.enrollments)

        // An enrollment that succeeds brings the hold back.
        client.afterCapability = null
        client.emit(status("off", "regular", "not_enrolled"))
        server.enrollment = EnrollAnswer.Ticket("ticket", Long.MAX_VALUE)
        server.enrollMs = 0
        client.afterTicket = searching
        client.emit(status("starting", "regular", "not_enrolled", actions = listOf(enroll("e3"))))
        assertEquals(null, direct.state.value.enrollRefusal)
        client.intents.clear()
        advanceTimeBy(RepeatedIntentPresence.EVERY_MS)
        runCurrent()
        assertTrue(client.intents.isNotEmpty(), "held again: $logs")
    }

    @Test
    fun `a reason this build does not know rules Direct out, the path is not kept up and a start does not wait`() = runTest {
        val direct = coordinator()
        direct.foreground()
        direct.update(account)
        runCurrent()
        client.emit(status("off", "regular", "something_new"))
        runCurrent()
        assertTrue("direct presence: released (something_new)" in logs, "$logs")
        client.intents.clear()
        advanceTimeBy(RepeatedIntentPresence.EVERY_MS * 3)
        runCurrent()
        assertEquals(emptyList(), client.intents)
        assertEquals("regular" to 0L, timed { direct.mediaTransport(own) })

        // The two reasons a search can still change keep it up.
        client.emit(status("off", "regular", "path_unconfirmed"))
        runCurrent()
        assertTrue("direct presence: held" in logs.takeLastWhile { "something_new" !in it }, "$logs")
    }

    @Test
    fun `a refusal the bundle does not hold keeps the path held`() = runTest {
        server.enrollment = EnrollAnswer.Problem("rate_limited")
        val direct = coordinator()
        direct.foreground()
        direct.update(account)
        runCurrent()
        client.emit(status("off", "regular", "not_enrolled", actions = listOf(enroll("e1"))))
        client.intents.clear()
        advanceTimeBy(RepeatedIntentPresence.EVERY_MS)
        runCurrent()
        assertTrue(client.intents.isNotEmpty(), "$logs")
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
        assertEquals("direct presence: released (background)", logs.last { it.startsWith("direct presence:") })

        // A plan opened in the background (autoplay with the app hidden) holds it again.
        openedPlan(direct, org.siloserver.direct.PlanRoute.Executor.GATEWAY)
        assertTrue(kept(client))
    }

    @Test
    fun `a regular plan that opens while the path is held reports again at once`() = runTest {
        val direct = started(this@SiloDirectDefaultTest.direct)
        direct.foreground()
        runCurrent()
        advanceTimeBy(RepeatedIntentPresence.EVERY_MS / 2)
        client.intents.clear()
        openedPlan(direct, org.siloserver.direct.PlanRoute.Executor.APP)
        assertEquals(listOf(Intent.DETAIL, Intent.PLAY), client.intents, "at once, not at the next round")

        // A Direct plan keeps the bundle's hold by its route: nothing to report.
        client.intents.clear()
        openedPlan(direct, org.siloserver.direct.PlanRoute.Executor.GATEWAY)
        assertEquals(emptyList(), client.intents)
    }

    // The Local route, a sign-out

    @Test
    fun `a Local route that comes up before a start is asked reaches the client first, and one during the wait ends it`() = runTest {
        val direct = started()
        // Published in the same moment as the start: the client is told before it is asked.
        direct.localRoute("entry-1")
        val answer = async { timed { direct.mediaTransport(own) } }
        runCurrent()
        assertEquals("regular" to 0L, answer.await())
        assertEquals(listOf("local route false", "local route true", "asked"), client.calls)

        direct.localRoute(null)
        runCurrent()
        val waiting = async { timed { direct.mediaTransport(own) } }
        runCurrent()
        advanceTimeBy(1_000)
        direct.localRoute("entry-1")
        runCurrent()
        assertEquals("regular" to 1_000L, waiting.await())
        assertTrue("direct search: ended (local_route)" in logs, "$logs")
    }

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
        /** The calls that reach the bundle, in order, for the ones whose order matters. */
        val calls = mutableListOf<String>()
        private var local = false

        /** What the engine reports when a `play` intent finds it parked: null, it stays parked. */
        var onPlay: DirectStatus? = null
        /** What the engine reports after a refused enrollment's answer, and after a ticket. */
        var afterRefusal: DirectStatus? = null
        var afterTicket: DirectStatus? = null
        /** What the engine reports when a capability is handed over: null, nothing new. */
        var afterCapability: DirectStatus? = null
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
        override suspend fun setCapability(document: String) { afterCapability?.let(::post) }
        /** What the engine reports when the connection path changes: null, nothing new. */
        var afterConnectionPath: DirectStatus? = null
        override fun setConnectionPath(path: ConnectionPath) { afterConnectionPath?.let(::post) }
        override fun setLocalRoute(active: Boolean) {
            calls += "local route $active"
            local = active
        }
        /** The bundle turns the next ticket down (one that has run out by the device's clock, say). */
        var rejectTicket = false
        override fun setTicket(enrollId: String, ticket: String, expiresAtUnixMs: Long) {
            if (rejectTicket) throw org.siloserver.direct.SiloDirectException(org.siloserver.direct.ErrorCode.INVALID_ARGUMENT)
            afterTicket?.let(::post)
        }
        override suspend fun enrollFailed(enrollId: String, code: String) { afterRefusal?.let(::post) }
        override fun noteIntent(intent: Intent) {
            intents += intent
            if (intent == Intent.PLAY && current.engine == "off") onPlay?.let(::post)
        }

        /** As the bundle on Automatic: at once, from the status now. */
        override suspend fun mediaTransport(): DirectAdvice {
            asked++
            calls += "asked"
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
        var capability: CapabilityAnswer = CapabilityAnswer.Document(AVAILABLE)
        var gate: CompletableDeferred<CapabilityAnswer>? = null
        var ownLogin = true
        /** Each holds one login check, in turn, until completed. */
        val loginChecks = ArrayDeque<CompletableDeferred<Unit>>()
        var enrollment: EnrollAnswer = EnrollAnswer.NoResponse
        var enrollMs = 0L
        var enrollments = 0
        var withdrawal: CompletableDeferred<WithdrawAnswer>? = null

        override suspend fun capability(account: DirectAccount): CapabilityAnswer {
            gate?.let { return it.await() }
            return capability
        }
        override suspend fun enroll(account: DirectAccount, nodeKey: String, connectionPath: ConnectionPath): EnrollAnswer {
            enrollments++
            kotlinx.coroutines.delay(enrollMs)
            return enrollment
        }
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

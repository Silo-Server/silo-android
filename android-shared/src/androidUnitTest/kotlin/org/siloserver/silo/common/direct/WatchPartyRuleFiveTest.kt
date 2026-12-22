package org.siloserver.silo.common.direct

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import org.siloserver.direct.ConnectionPath
import org.siloserver.direct.Intent
import org.siloserver.direct.MediaTransport
import org.siloserver.silo.common.player.DirectGatewayRoutes
import org.siloserver.silo.model.playback.ClientCodecCapabilities
import org.siloserver.silo.model.playback.ClientPlaybackContext
import org.siloserver.silo.model.playback.HEADER_AUTHENTICATED_MEDIA_V1_FEATURE
import org.siloserver.silo.model.playback.PLAYBACK_START_CLIENT_FEATURES_V3
import org.siloserver.silo.model.playback.PlaybackDecisionResponseV3
import org.siloserver.silo.model.playback.PlaybackStartRequestV3
import org.siloserver.silo.model.playback.SubtitleFidelityPreference
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.PlaybackV2Api
import org.siloserver.silo.network.localroute.LocalRouteHeaders
import org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR
import org.siloserver.silo.repository.MediaTransportAdvice
import org.siloserver.silo.repository.PlaybackJournalEntry
import org.siloserver.silo.repository.PlaybackJournalStore
import org.siloserver.silo.repository.PlaybackMediaTransport
import org.siloserver.silo.repository.SequencedPlayback
import org.siloserver.silo.repository.SignOutTarget

/**
 * Silo rule 5 for a Watch Party start, on the real coordinator: the stored
 * setting it reads, the one wait it makes for that setting before the journal
 * lock, and the route its start request takes.
 */
class WatchPartyRuleFiveTest {
    private val own = AuthScopeSnapshot(
        serverId = "entry-1", profileId = "profile-1", serverUrl = "https://silo.example/base", profileToken = "proof",
        accountId = "local-1", identityGeneration = 1, isIdentityGenerationStamped = true, credentialEpoch = 1,
    )
    private val account = DirectAccount("entry-1", "local-1", "https://silo.example/base", "device-1", "server-1", "user-1", "profile-1", true)

    /** A client that says [advice] (or fails, [fails]) and counts how often it was asked. */
    private class Client : DirectClient {
        var asked = 0
        var advice = DirectAdvice(MediaTransport.DIRECT, false)
        /** The bundle's call fails: no answer from Silo Direct. */
        var fails = false
        /** Runs as the coordinator hands the client a new connection path, half way through taking it. */
        var onConnectionPath: (ConnectionPath) -> Unit = {}
        override val statuses = emptyFlow<DirectStatus>()
        override suspend fun setCapability(document: String) = Unit
        override fun setConnectionPath(path: ConnectionPath) = onConnectionPath(path)
        override fun setLocalRoute(active: Boolean) = Unit
        override fun setTicket(enrollId: String, ticket: String, expiresAtUnixMs: Long) = Unit
        override suspend fun enrollFailed(enrollId: String, code: String) = Unit
        override fun noteIntent(intent: Intent) = Unit
        override suspend fun mediaTransport(): DirectAdvice {
            asked++
            if (fails) throw IllegalStateException("bundle call failed")
            return advice
        }
        override suspend fun openPlan(plan: String, bearer: String): DirectRoute = error("no plan opens here")
        override fun closePlan(route: DirectRoute) = Unit
        override fun updateAuthorization(route: DirectRoute, bearer: String) = Unit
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

    private val client = Client()
    private val logs = Collections.synchronizedList(mutableListOf<String>())

    @AfterTest
    fun tearDown() {
        DirectGatewayRoutes.clearForTest()
        SiloDirect.clearForTest()
    }

    /** The starter's coordinator, with the account's client made; its stored path is not read yet. */
    private fun TestScope.coordinator(): SiloDirectCoordinator =
        SiloDirectCoordinator(backgroundScope, { client }, server, log = { logs += it }, awaitsConnectionPath = true).also {
            it.update(account)
            runCurrent()
        }

    private suspend fun TestScope.timed(block: suspend () -> Unit): Long {
        val start = currentTime
        block()
        return currentTime - start
    }

    // The coordinator's own check of the stored setting

    @Test
    fun `an Automatic device whose path is held does not follow rule 5, and its party start asks and waits for nothing`() = runTest {
        val direct = coordinator()
        direct.connectionPath(ConnectionPath.AUTOMATIC, "local-1")
        runCurrent()
        assertFalse(direct.followsRuleFive(own))
        assertEquals(0L, timed { direct.awaitRuleFive(own) })
        assertEquals(0, client.asked)
        assertTrue(logs.none { "Watch Party start" in it })
    }

    @Test
    fun `a Direct-only device whose path is held follows rule 5`() = runTest {
        val direct = coordinator()
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        runCurrent()
        assertTrue(direct.followsRuleFive(own))
        // Its client is made and decided: nothing to wait for, and the wait asks nothing.
        assertEquals(0L, timed { direct.awaitRuleFive(own) })
        assertEquals(0, client.asked)
    }

    @Test
    fun `a path not held follows rule 5 at once, and the party start waits for it once, the usual wait`() = runTest {
        val direct = coordinator()
        // Read without waiting: unknown may be Direct only.
        assertEquals(0L, timed { assertTrue(direct.followsRuleFive(own)) })
        assertEquals(SiloDirectCoordinator.DECISION_WAIT_MS, timed { direct.awaitRuleFive(own) })
        assertTrue(direct.followsRuleFive(own), "still not held")
        // Another account's stored value is not this account's.
        direct.connectionPath(ConnectionPath.AUTOMATIC, "local-2")
        runCurrent()
        assertTrue(direct.followsRuleFive(own))
        assertEquals(0, client.asked)
    }

    @Test
    fun `a path read during the wait ends it, and the party start follows what was read`() = runTest {
        for (path in listOf(ConnectionPath.AUTOMATIC, ConnectionPath.DIRECT_ONLY)) {
            val direct = coordinator()
            val waited = async { timed { direct.awaitRuleFive(own) } }
            advanceTimeBy(1_000)
            assertFalse(waited.isCompleted, "$path")
            direct.connectionPath(path, "local-1")
            runCurrent()
            assertEquals(1_000L, waited.await(), "$path")
            assertEquals(path == ConnectionPath.DIRECT_ONLY, direct.followsRuleFive(own), "$path")
        }
        assertEquals(0, client.asked)
    }

    // The start, through the journal

    /** Each call the journal makes to Silo Direct, and each request it sends, in order, with what a call took. */
    private val events = Collections.synchronizedList(mutableListOf<String>())
    private val starts = Collections.synchronizedList(mutableListOf<JsonObject>())
    /** Per start: whether its request was kept on the saved address. */
    private val startsOnSavedAddress = Collections.synchronizedList(mutableListOf<Boolean>())

    private open class Identity(val scope: AuthScopeSnapshot) : TokenManager by TokenManagerImpl(), DurableLoginAuthorityProvider {
        /** The scope current now; a token refresh changes it. */
        open fun current() = scope
        override suspend fun snapshotCurrentScope() = current()
        override suspend fun snapshotDurableLoginAuthority() =
            if (scope.credentialGenerationId != null) null else DurableLoginAuthority("login-1", current())
    }

    private val decision = """{"protocol_version":3,"server_features":["playback_plan_v3","neutral_playback_v3_contract_v1","sequenced_progress_v1"],"outcome":"playable","session_id":"session-1","playback_plan":{"plan_id":"plan-0001","plan_attempt_key":"plan-key-0001","session_id":"session-1","media_transport":"regular","delivery":"original_http","stream":{"url":"/api/v2/stream/session-1","protocol":"http_progressive"},"decision_reason":"direct","requested_media_file_id":"42","effective_media_file_id":"42","source":{"media_file_id":"42"}}}"""

    private fun TestScope.journal(
        direct: SiloDirectCoordinator, scope: AuthScopeSnapshot = own, headerAuthenticatedMedia: Boolean = true,
        identity: Identity = Identity(scope),
        /** Runs as the advice under the journal lock is asked for. */
        onAdvice: suspend () -> Unit = {},
    ): SequencedPlayback {
        val features = if (headerAuthenticatedMedia) """"sequenced_progress_v1","header_authenticated_media_v1"""" else """"sequenced_progress_v1""""
        val http = HttpClient(MockEngine { request ->
            fun reply(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
                respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
            val path = request.url.encodedPath
            events += path.removePrefix("/api/v2/")
            when (path) {
                "/api/v2/playback/capabilities" -> reply("""{"installation_id":"11111111-1111-4111-8111-111111111111","revision":"1","state":"available","allowed":true,"protocol_versions":[3],"features":[$features],"deliveries":["direct"]}""")
                "/api/v2/account/me" -> reply("""{"id":"account-1","username":"test","email":"","role":"user"}""")
                "/api/v2/playback/start" -> {
                    starts += SiloJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    startsOnSavedAddress += request.headers[LocalRouteHeaders.SAVED_ADDRESS] == "1"
                    reply(decision, HttpStatusCode.Created)
                }
                else -> error("Unexpected request $path")
            }
        }) { install(ContentNegotiation) { json(SiloJson) } }
        val playback = SiloDirectPlayback(Identity(scope), { direct }, backgroundScope, log = {})
        // The real advice and check, each call written down with the virtual time it took.
        val recorded = object : PlaybackMediaTransport {
            suspend fun <T> record(name: String, call: suspend () -> T): T {
                val start = currentTime
                return call().also { events += "$name ${currentTime - start}ms" }
            }
            override suspend fun awaitDirect(scope: AuthScopeSnapshot) = record("awaitDirect") { playback.awaitDirect(scope) }
            override suspend fun awaitRuleFive(scope: AuthScopeSnapshot) = record("awaitRuleFive") { playback.awaitRuleFive(scope) }
            override fun followsRuleFive(scope: AuthScopeSnapshot) = playback.followsRuleFive(scope).also { events += "followsRuleFive 0ms" }
            override suspend fun advise(scope: AuthScopeSnapshot) = record("advise") { onAdvice(); playback.advise(scope) }
            override suspend fun adviseWithoutWait(scope: AuthScopeSnapshot, recovery: Boolean) = record("adviseWithoutWait") { onAdvice(); playback.adviseWithoutWait(scope, recovery) }
            override suspend fun adviseWithoutDirect(scope: AuthScopeSnapshot, decided: Boolean) =
                record("adviseWithoutDirect") { onAdvice(); playback.adviseWithoutDirect(scope, decided) }
        }
        val store = object : PlaybackJournalStore {
            var entries = emptyList<PlaybackJournalEntry>()
            override suspend fun read() = entries
            override suspend fun write(entries: List<PlaybackJournalEntry>) { this.entries = entries }
        }
        return SequencedPlayback(PlaybackV2Api(http, ApiV2Gate.Unrestricted), identity, identity, store, mediaTransport = recorded) {
            "22222222-2222-4222-8222-222222222222"
        }
    }

    private fun request(watchParty: Boolean) = PlaybackStartRequestV3(
        clientFeatures = PLAYBACK_START_CLIENT_FEATURES_V3 + HEADER_AUTHENTICATED_MEDIA_V1_FEATURE,
        fileId = 42, profileId = "profile-1", playbackAttemptId = "attempt-1",
        subtitleFidelityPreference = SubtitleFidelityPreference.PRESERVE,
        capabilities = ClientCodecCapabilities(), clientPlaybackContext = ClientPlaybackContext(formFactor = "tv", appVersion = "test"),
        watchParty = watchParty,
    )

    private fun JsonObject.transport() = (this["media_transport"] as? JsonPrimitive)?.contentOrNull

    @Test
    fun `a party start waits for an unread path once, before the journal lock, and no longer than any start`() = runTest {
        // An ordinary start in the same state: one wait, then the stop.
        var ordinary = 0L
        run {
            val journal = journal(coordinator())
            ordinary = timed { assertEquals(DIRECT_UNAVAILABLE_ERROR, assertIs<ApiResult.Error>(journal.start(request(watchParty = false))).error) }
            events.clear()
        }
        val journal = journal(coordinator())
        val party = timed {
            // As the starters send it: admission kept on the saved address unless the attempt asks.
            assertEquals(DIRECT_UNAVAILABLE_ERROR, assertIs<ApiResult.Error>(journal.start(request(watchParty = true))).error)
        }
        assertEquals(SiloDirectCoordinator.DECISION_WAIT_MS, ordinary)
        assertEquals(ordinary, party)
        // The one wait comes before anything the journal does under its lock (its capability read
        // first). Even a refusal rechecks the setting after advice, without another wait.
        assertEquals(
            listOf(
                "awaitRuleFive ${SiloDirectCoordinator.DECISION_WAIT_MS}ms",
                "playback/capabilities", "account/me",
                "followsRuleFive 0ms", "advise 0ms", "followsRuleFive 0ms",
            ),
            events,
        )
        assertEquals(emptyList(), starts)
        assertEquals(0, client.asked)
    }

    @Test
    fun `a party start whose path is read during the wait goes out under what was read`() = runTest {
        // Automatic, as at app start: no ask, no wait for Direct, no transport, the saved address.
        val automatic = journal(coordinator().also { direct ->
            backgroundScope.launchAfter(1_000) { direct.connectionPath(ConnectionPath.AUTOMATIC, "local-1") }
        })
        val plan = assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(automatic.start(request(watchParty = true))).data.playbackPlan!!
        assertEquals(listOf("awaitRuleFive 1000ms", "playback/capabilities", "account/me", "followsRuleFive 0ms", "followsRuleFive 0ms", "playback/start"), events)
        assertNull(starts.single().transport())
        assertEquals(listOf(true), startsOnSavedAddress)
        assertNull(plan.directSource)
        assertNull(plan.localOnlyScope)
        assertEquals(own, plan.unansweredScope, "rule 5 judges it once the device is Direct only")
        assertEquals(0, client.asked)

        // Direct only: the client is asked once, under the lock, at once, and the request may take the Local route.
        events.clear()
        starts.clear()
        startsOnSavedAddress.clear()
        val directOnly = journal(coordinator().also { direct ->
            backgroundScope.launchAfter(1_000) { direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1") }
        })
        val direct = assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(directOnly.start(request(watchParty = true))).data.playbackPlan!!
        assertEquals(listOf("awaitRuleFive 1000ms", "playback/capabilities", "account/me", "followsRuleFive 0ms", "advise 0ms", "followsRuleFive 0ms", "playback/start"), events)
        assertEquals("direct", starts.single().transport())
        assertEquals(listOf(false), startsOnSavedAddress)
        assertEquals(own, direct.directSource?.scope)
        assertNull(direct.unansweredScope)
        assertEquals(1, client.asked)
    }

    @Test
    fun `a party start's request takes the Local route exactly when its plans are marked to`() = runTest {
        fun PlaybackDecisionResponseV3.asked() = playbackPlan!!.let { it.directSource != null || it.localOnlyScope != null }
        // A Direct-only device whose start asks: its request and its stream may take the route.
        run {
            val direct = coordinator().also { it.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1"); runCurrent() }
            val decided = assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(journal(direct).start(request(watchParty = true))).data
            assertTrue(decided.asked())
            assertEquals(listOf(false), startsOnSavedAddress)
        }
        // On a borrowed identity: it asks nothing, so both stay on the saved address.
        startsOnSavedAddress.clear()
        run {
            val direct = coordinator().also { it.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1"); runCurrent() }
            val borrowed = own.copy(credentialGenerationId = "borrowed")
            val decided = assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(journal(direct, scope = borrowed).start(request(watchParty = true))).data
            assertFalse(decided.asked())
            assertNull(decided.playbackPlan!!.unansweredScope, "a borrowed identity's play is never judged")
            assertEquals(listOf(true), startsOnSavedAddress)
        }
        // A server without header-authenticated media, on the Local route: a Local-only start, marked, on the route.
        startsOnSavedAddress.clear()
        run {
            val direct = coordinator().also {
                it.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
                it.localRoute("entry-1")
                runCurrent()
            }
            val decided = assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(
                journal(direct, headerAuthenticatedMedia = false).start(request(watchParty = true)),
            ).data
            assertEquals(own, decided.playbackPlan!!.localOnlyScope)
            assertEquals(listOf(false), startsOnSavedAddress)
        }
        // Right after a switch from a Direct-only account to an Automatic one, while the device still
        // holds the first account's Direct only: the new account's own setting decides, once read.
        startsOnSavedAddress.clear()
        run {
            val second = own.copy(accountId = "local-2")
            val direct = coordinator().also {
                it.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
                it.update(account.copy(localAccountId = "local-2"))
                runCurrent()
            }
            assertTrue(direct.isDirectOnly, "what the starters used to read")
            backgroundScope.launchAfter(1_000) { direct.connectionPath(ConnectionPath.AUTOMATIC, "local-2") }
            val decided = assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(journal(direct, scope = second).start(request(watchParty = true))).data
            assertFalse(decided.asked())
            assertEquals(second, decided.playbackPlan!!.unansweredScope)
            assertEquals(listOf(true), startsOnSavedAddress)
        }
    }

    private fun kotlinx.coroutines.CoroutineScope.launchAfter(ms: Long, block: () -> Unit) =
        launch { delay(ms); block() }

    /** The read of the setting every start makes before its advice: whether a party start asks, and the mark. */
    private val readBefore = listOf("followsRuleFive 0ms")

    // Item 3: after the wait made before the lock, the advice under it does not wait for the decision again

    /**
     * One start on a server without header-authenticated media, as [watchParty] or not, with the
     * stored path [set] before the start ([readAt] null) or [readAt] ms into its wait (never with
     * [set] null): the calls the journal made, with their virtual times, and the start's result.
     */
    private suspend fun TestScope.startWithoutDirect(
        watchParty: Boolean, set: ConnectionPath?, readAt: Long? = null, localRoute: Boolean = false,
    ): Pair<List<String>, ApiResult<PlaybackDecisionResponseV3>> {
        events.clear()
        val direct = coordinator()
        if (localRoute) direct.localRoute("entry-1")
        if (set != null && readAt == null) direct.connectionPath(set, "local-1")
        runCurrent()
        if (set != null && readAt != null) backgroundScope.launchAfter(readAt) { direct.connectionPath(set, "local-1") }
        val result = journal(direct, headerAuthenticatedMedia = false).start(request(watchParty).copy(playbackAttemptId = java.util.UUID.randomUUID().toString()))
        return events.toList() to result
    }

    @Test
    fun `a path never read is waited for once, before the lock, by a party start and an ordinary one`() = runTest {
        for (watchParty in listOf(true, false)) {
            val wait = if (watchParty) "awaitRuleFive" else "awaitDirect"
            var events: List<String> = emptyList()
            val took = timed {
                val (calls, result) = startWithoutDirect(watchParty, set = null)
                events = calls
                assertEquals(DIRECT_UNAVAILABLE_ERROR, assertIs<ApiResult.Error>(result).error)
            }
            assertEquals(
                listOf("$wait ${SiloDirectCoordinator.DECISION_WAIT_MS}ms", "playback/capabilities", "account/me") + readBefore +
                    listOf("adviseWithoutDirect 0ms", "followsRuleFive 0ms"),
                events, "party: $watchParty",
            )
            assertEquals(SiloDirectCoordinator.DECISION_WAIT_MS, took, "party: $watchParty")
        }
    }

    @Test
    fun `a path read during the wait is not waited for again under the lock`() = runTest {
        for (watchParty in listOf(true, false)) {
            val wait = if (watchParty) "awaitRuleFive" else "awaitDirect"
            val (calls, result) = startWithoutDirect(watchParty, set = ConnectionPath.DIRECT_ONLY, readAt = 1_000, localRoute = true)
            // Every start reads the setting before the advice and after it (whether a party start asks, and the mark).
            assertEquals(
                listOf("$wait 1000ms", "playback/capabilities", "account/me") + readBefore +
                    listOf("adviseWithoutDirect 0ms", "followsRuleFive 0ms", "playback/start"),
                calls, "party: $watchParty",
            )
            assertEquals(own, assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(result).data.playbackPlan!!.localOnlyScope)
        }
    }

    @Test
    fun `with the path held, the one wait under the lock is a Direct-only start's for its Local route`() = runTest {
        for (watchParty in listOf(true, false)) {
            val wait = if (watchParty) "awaitRuleFive" else "awaitDirect"
            // Direct only, no client usable on this server, the route not up: the route wait, at most its bound.
            val (calls, result) = startWithoutDirect(watchParty, set = ConnectionPath.DIRECT_ONLY)
            assertEquals(
                listOf("$wait 0ms", "playback/capabilities", "account/me") + readBefore +
                    listOf("adviseWithoutDirect ${SiloDirectCoordinator.LOCAL_ROUTE_WAIT_MS}ms", "followsRuleFive 0ms"),
                calls, "party: $watchParty",
            )
            assertEquals(DIRECT_UNAVAILABLE_ERROR, assertIs<ApiResult.Error>(result).error)
        }
        // Automatic, held: a party start waits for nothing and asks nothing; an ordinary one's advice under the lock waits for nothing.
        val (party, _) = startWithoutDirect(watchParty = true, set = ConnectionPath.AUTOMATIC)
        assertEquals(listOf("awaitRuleFive 0ms", "playback/capabilities", "account/me", "followsRuleFive 0ms", "followsRuleFive 0ms", "playback/start"), party)
        val (ordinary, _) = startWithoutDirect(watchParty = false, set = ConnectionPath.AUTOMATIC)
        assertEquals(listOf("playback/capabilities", "account/me", "followsRuleFive 0ms", "adviseWithoutDirect 0ms", "followsRuleFive 0ms", "playback/start"), ordinary.drop(1))
    }

    // Item 2: an ordinary start an Automatic device sent with no answer from Silo Direct carries the mark

    @Test
    fun `an Automatic device's ordinary start Silo Direct gave no answer to is marked, and nothing else is`() = runTest {
        fun plan(result: ApiResult<PlaybackDecisionResponseV3>) = assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(result).data.playbackPlan!!
        suspend fun start(direct: SiloDirectCoordinator, headerAuthenticatedMedia: Boolean = true) =
            journal(direct, headerAuthenticatedMedia = headerAuthenticatedMedia)
                .start(request(watchParty = false).copy(playbackAttemptId = java.util.UUID.randomUUID().toString()))
        fun automatic() = coordinator().also { it.connectionPath(ConnectionPath.AUTOMATIC, "local-1") }
        // The client's call failed.
        client.fails = true
        val failed = plan(start(automatic().also { runCurrent() }))
        assertEquals(own, failed.unansweredScope)
        // A server without header-authenticated media.
        client.fails = false
        assertEquals(own, plan(start(automatic().also { runCurrent() }, headerAuthenticatedMedia = false)).unansweredScope)
        // Answered (regular): the answer's own source marks it, not this.
        client.advice = DirectAdvice(MediaTransport.REGULAR, false)
        val answered = plan(start(automatic().also { runCurrent() }))
        assertNull(answered.unansweredScope)
        assertEquals(own, answered.directSource?.scope)
        // A Direct-only device: answered as before, no mark.
        client.fails = true
        val directOnly = coordinator().also {
            it.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
            it.localRoute("entry-1")
            runCurrent()
        }
        val local = plan(start(directOnly))
        assertNull(local.unansweredScope)
        assertEquals(own, local.localOnlyScope)
        // Every start sent the same bytes it sent before: no transport where no answer came.
        assertEquals(listOf(null, null, "regular", null), starts.map { it.transport() })
    }

    // Item 4: the coordinator's order, and an account switch half way

    @Test
    fun `the stored path and its account are written before the state the session manager follows says it changed`() = runTest {
        val direct = coordinator()
        direct.connectionPath(ConnectionPath.AUTOMATIC, "local-1")
        runCurrent()
        // Published, the path the manager's check reads, and what a start of the account reads (followsRuleFive).
        val seen = Collections.synchronizedList(mutableListOf<Triple<Boolean, Boolean, Boolean>>())
        // Run where the state is set, as soon as it is: what each reader reads at that moment.
        backgroundScope.launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
            direct.state.collect { seen += Triple(it.directOnly, direct.isDirectOnly, direct.followsRuleFive(own)) }
        }
        for (path in listOf(ConnectionPath.DIRECT_ONLY, ConnectionPath.AUTOMATIC, ConnectionPath.DIRECT_ONLY)) {
            direct.connectionPath(path, "local-1")
            runCurrent()
        }
        assertTrue(seen.count { it.first } >= 2, "$seen")
        assertTrue(seen.all { (published, path, ruleFive) -> published == path && published == ruleFive }, "$seen")
    }

    @Test
    fun `half way through an account switch the new account's path is never read for the old account's start`() = runTest {
        val direct = coordinator()
        direct.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
        runCurrent()
        val read = mutableListOf<Boolean>()
        // The bundle call sits between the device's path and the state that says it changed.
        client.onConnectionPath = { read += direct.followsRuleFive(own) }
        direct.connectionPath(ConnectionPath.AUTOMATIC, "local-2")
        runCurrent()
        // Never local-2's Automatic for local-1: its own value (Direct only), or not held (unknown).
        assertEquals(listOf(true), read)
        assertTrue(direct.followsRuleFive(own), "once local-2 is held, local-1's path is not held: unknown")
        assertFalse(direct.followsRuleFive(own.copy(accountId = "local-2")))
    }

    @Test
    fun `an Automatic party start whose path is held never queues on the coordinator's thread`() = runTest {
        val busy = kotlinx.coroutines.test.TestCoroutineScheduler()
        val direct = SiloDirectCoordinator(
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.test.StandardTestDispatcher(busy)), { client }, server,
            log = { logs += it }, awaitsConnectionPath = true,
        )
        direct.update(account)
        direct.connectionPath(ConnectionPath.AUTOMATIC, "local-1")
        busy.runCurrent()
        // From here its thread runs nothing (a synchronous bundle call holds it).
        kotlin.test.assertNotNull(kotlinx.coroutines.withTimeoutOrNull(1_000) { direct.awaitRuleFive(own) })
    }

    // Round 4, item 3: the mark follows the setting as it stands once the advice has answered

    @Test
    fun `a start whose setting moves to Automatic while its advice waits for the Local route is marked`() = runTest {
        for (headerAuthenticatedMedia in listOf(true, false)) for (watchParty in listOf(false, true)) {
            val case = "header media: $headerAuthenticatedMedia, party: $watchParty"
            events.clear()
            starts.clear()
            // Direct only and held, no usable client (its call fails), the Local route not up: the advice waits for the route.
            client.fails = true
            val direct = coordinator().also { it.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1"); runCurrent() }
            // Automatic 1 s into the advice's wait.
            val result = journal(direct, headerAuthenticatedMedia = headerAuthenticatedMedia, onAdvice = {
                backgroundScope.launchAfter(1_000) { direct.connectionPath(ConnectionPath.AUTOMATIC, "local-1") }
            }).start(request(watchParty).copy(playbackAttemptId = java.util.UUID.randomUUID().toString()))
            val plan = assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(result, case).data.playbackPlan!!
            val advice = if (headerAuthenticatedMedia) "advise" else "adviseWithoutDirect"
            assertTrue("$advice 1000ms" in events, "$case: $events")
            // Not eligible once Automatic: sent regular, with no transport, and marked.
            assertNull(starts.single().transport(), case)
            assertEquals(own, plan.unansweredScope, case)
            assertNull(plan.localOnlyScope, case)
        }
    }

    // Round 4, item 4: the identity waited for is the same identity across a token refresh

    @Test
    fun `a token refreshed between the wait and the journal lock is the identity waited for`() = runTest {
        for (watchParty in listOf(false, true)) {
            events.clear()
            val direct = coordinator().also { it.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1"); runCurrent() }
            var reads = 0
            val refreshing = object : Identity(own) {
                override fun current() = if (reads++ == 0) own else own.copy(profileToken = "refreshed")
            }
            assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(
                journal(direct, identity = refreshing).start(request(watchParty).copy(playbackAttemptId = java.util.UUID.randomUUID().toString())),
            )
            // The advice for the identity already waited for, which waits for nothing: not the one for an identity that changed.
            assertTrue("advise 0ms" in events, "party: $watchParty: $events")
            assertTrue(events.none { it.startsWith("adviseWithoutWait") }, "party: $watchParty: $events")
        }
    }

    // Round 6: awaitRuleFive answers whether it made the wait

    @Test
    fun `awaitRuleFive answers true only when it made the wait`() = runTest {
        val automatic = coordinator().also { it.connectionPath(ConnectionPath.AUTOMATIC, "local-1"); runCurrent() }
        assertFalse(automatic.awaitRuleFive(own), "Automatic, held: no wait")
        val directOnly = coordinator().also { it.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1"); runCurrent() }
        assertTrue(directOnly.awaitRuleFive(own))
        assertTrue(coordinator().awaitRuleFive(own), "not held: the usual wait")
    }

    // Round 6, item 1: the path read as Automatic between the read before the advice and the advice itself

    @Test
    fun `a party start whose path is read as Automatic just before its advice goes out as an Automatic party start`() = runTest {
        for (headerAuthenticatedMedia in listOf(true, false)) {
            val case = "header media: $headerAuthenticatedMedia"
            events.clear()
            starts.clear()
            startsOnSavedAddress.clear()
            client.asked = 0
            client.advice = DirectAdvice(MediaTransport.DIRECT, false)
            // The path is not held: the start follows rule 5 at its wait and at the read before the advice.
            val direct = coordinator()
            // Read as Automatic on the coordinator's thread just before the advice runs there.
            val result = journal(direct, headerAuthenticatedMedia = headerAuthenticatedMedia, onAdvice = {
                direct.connectionPath(ConnectionPath.AUTOMATIC, "local-1")
                // Taken in on the coordinator's thread before the advice runs there.
                kotlinx.coroutines.yield()
            }).start(request(watchParty = true).copy(playbackAttemptId = java.util.UUID.randomUUID().toString()))
            val plan = assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(result, case).data.playbackPlan!!
            if (headerAuthenticatedMedia) assertEquals(1, client.asked, "$case: the client answered Send")
            // Sent as an Automatic party start: no transport, on the saved address, the unanswered mark only.
            assertNull(starts.single().transport(), case)
            assertEquals(listOf(true), startsOnSavedAddress, case)
            assertNull(plan.directSource, case)
            assertNull(plan.localOnlyScope, case)
            assertEquals(own, plan.unansweredScope, case)
        }
    }

    // Round 6, item 2: a Direct-only start the coordinator has no account for yet is Local-only

    @Test
    fun `a Direct-only start of an account the coordinator does not serve yet is Local-only`() = runTest {
        for (watchParty in listOf(false, true)) {
            events.clear()
            starts.clear()
            startsOnSavedAddress.clear()
            // This account's path is held as Direct only, but the latest account is another one's (an
            // account switch under way): no client serves this start, and no route is its account's.
            val direct = coordinator().also {
                it.connectionPath(ConnectionPath.DIRECT_ONLY, "local-1")
                runCurrent()
                it.update(account.copy(localAccountId = "local-2"))
                runCurrent()
            }
            assertTrue(direct.followsRuleFive(own))
            val result = journal(direct).start(request(watchParty).copy(playbackAttemptId = java.util.UUID.randomUUID().toString()))
            val plan = assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(result, "party: $watchParty").data.playbackPlan!!
            assertTrue(events.any { it.startsWith("advise") }, "party: $watchParty: $events")
            assertNull(starts.single().transport(), "party: $watchParty")
            assertEquals(own, plan.localOnlyScope, "party: $watchParty")
            assertNull(plan.unansweredScope, "party: $watchParty")
            assertEquals(listOf(false), startsOnSavedAddress, "party: $watchParty")
        }
    }
}

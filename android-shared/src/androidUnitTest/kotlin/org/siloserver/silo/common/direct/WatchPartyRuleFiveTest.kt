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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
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

    /** A client that says direct and counts how often it was asked. */
    private class Client : DirectClient {
        var asked = 0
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
            return DirectAdvice(MediaTransport.DIRECT, false)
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

    @AfterTest
    fun tearDown() {
        DirectGatewayRoutes.clearForTest()
        SiloDirect.clearForTest()
    }

    /** The starter's coordinator, with the account's client made; its stored path is not read yet. */
    private fun TestScope.coordinator(): SiloDirectCoordinator =
        SiloDirectCoordinator(backgroundScope, { client }, server, log = {}, awaitsConnectionPath = true).also {
            it.update(account)
            runCurrent()
        }

    private suspend fun TestScope.timed(block: suspend () -> Unit): Long {
        val start = currentTime
        block()
        return currentTime - start
    }

    // The start, through the journal

    /** The party start's wait, with what it took, and each request the journal sends, in order. */
    private val events = Collections.synchronizedList(mutableListOf<String>())
    private val starts = Collections.synchronizedList(mutableListOf<JsonObject>())
    /** Per start: whether its request was kept on the saved address. */
    private val startsOnSavedAddress = Collections.synchronizedList(mutableListOf<Boolean>())

    private class Identity(val scope: AuthScopeSnapshot) : TokenManager by TokenManagerImpl(), DurableLoginAuthorityProvider {
        override suspend fun snapshotCurrentScope() = scope
        override suspend fun snapshotDurableLoginAuthority() =
            if (scope.credentialGenerationId != null) null else DurableLoginAuthority("login-1", scope)
    }

    private val decision = """{"protocol_version":3,"server_features":["playback_plan_v3","neutral_playback_v3_contract_v1","sequenced_progress_v1"],"outcome":"playable","session_id":"session-1","playback_plan":{"plan_id":"plan-0001","plan_attempt_key":"plan-key-0001","session_id":"session-1","media_transport":"regular","delivery":"original_http","stream":{"url":"/api/v2/stream/session-1","protocol":"http_progressive"},"decision_reason":"direct","requested_media_file_id":"42","effective_media_file_id":"42","source":{"media_file_id":"42"}}}"""

    private fun TestScope.journal(
        direct: SiloDirectCoordinator, scope: AuthScopeSnapshot = own, headerAuthenticatedMedia: Boolean = true,
    ): SequencedPlayback {
        val identity = Identity(scope)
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
        val playback = SiloDirectPlayback(identity, { direct }, backgroundScope, log = {})
        // The real advice and check, the party start's wait written down with the virtual time it took.
        val recorded = object : PlaybackMediaTransport by playback {
            override suspend fun awaitRuleFive(scope: AuthScopeSnapshot): Boolean {
                val start = currentTime
                return playback.awaitRuleFive(scope).also { events += "awaitRuleFive ${currentTime - start}ms" }
            }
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
        // The one wait comes before anything the journal does under its lock: its capability read is first.
        assertEquals("awaitRuleFive ${SiloDirectCoordinator.DECISION_WAIT_MS}ms", events.first())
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
        assertEquals("awaitRuleFive 1000ms", events.first())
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
        assertEquals("awaitRuleFive 1000ms", events.first())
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

    // An account switch half way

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
    fun `a Direct-only start of an account the coordinator does not serve yet is Local-only`() = runTest {
        for (watchParty in listOf(false, true)) {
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
            assertNull(starts.single().transport(), "party: $watchParty")
            assertEquals(own, plan.localOnlyScope, "party: $watchParty")
            assertNull(plan.unansweredScope, "party: $watchParty")
            assertEquals(listOf(false), startsOnSavedAddress, "party: $watchParty")
        }
    }
}

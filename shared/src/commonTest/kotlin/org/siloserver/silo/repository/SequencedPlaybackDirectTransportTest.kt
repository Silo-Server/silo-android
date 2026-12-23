package org.siloserver.silo.repository

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.siloserver.silo.model.playback.*
import org.siloserver.silo.network.*
import org.siloserver.silo.network.apiv2.*
import kotlin.test.*

/** Contract v1 step 6: the transport chosen where the body is encoded, and the plan JSON kept for step 7. */
class SequencedPlaybackDirectTransportTest {
    private class Store : PlaybackJournalStore {
        var entries = emptyList<PlaybackJournalEntry>()
        var failWrites = false
        override suspend fun read() = entries
        override suspend fun write(entries: List<PlaybackJournalEntry>) {
            check(!failWrites) { "Journal unavailable" }
            this.entries = SiloJson.decodeFromString(SiloJson.encodeToString(entries))
        }
    }

    private class Identity : TokenManager by TokenManagerImpl(), DurableLoginAuthorityProvider {
        var scope = AuthScopeSnapshot("server", "profile", "https://example.invalid", "proof",
            identityGeneration = 1, isIdentityGenerationStamped = true, credentialEpoch = 1)
        override suspend fun snapshotCurrentScope() = scope
        override suspend fun snapshotDurableLoginAuthority() =
            if (scope.credentialGenerationId != null) null else DurableLoginAuthority("login-1", scope)
    }

    /** A client's binding; [isLive] goes false once that client is replaced. */
    private class Binding(val name: String, override var isLive: Boolean = true) : MediaTransportBinding

    private class Advisor(var answer: MediaTransportAdvice, var withoutDirect: MediaTransportAdvice = MediaTransportAdvice.NotEligible) : PlaybackMediaTransport {
        val asked = mutableListOf<AuthScopeSnapshot>()
        val askedWithoutDirect = mutableListOf<AuthScopeSnapshot>()
        /** The starts that waited for Silo Direct before the journal's lock. */
        val awaited = mutableListOf<AuthScopeSnapshot>()
        /** Holds the next wait for Silo Direct until completed, as an engine still looking for a path. */
        var waitGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        override suspend fun awaitDirect(scope: AuthScopeSnapshot) {
            awaited += scope
            waitGate?.also { waitGate = null }?.await()
        }
        override suspend fun advise(scope: AuthScopeSnapshot): MediaTransportAdvice {
            asked += scope
            return answer
        }
        override suspend fun adviseWithoutDirect(scope: AuthScopeSnapshot, decided: Boolean): MediaTransportAdvice {
            askedWithoutDirect += scope
            return withoutDirect
        }
        /** The device's connection path is Direct only. */
        var directOnly = false
        /** Answered in turn, one per read, before [directOnly]: the setting changing between two reads. */
        val ruleFiveReads = ArrayDeque<Boolean>()
        override fun followsRuleFive(scope: AuthScopeSnapshot): Boolean = ruleFiveReads.removeFirstOrNull() ?: directOnly
        /** As the coordinator's: a party start waits only while it follows rule 5, and the wait counts in [awaited]. */
        override suspend fun awaitRuleFive(scope: AuthScopeSnapshot): Boolean {
            if (!followsRuleFive(scope)) return false
            awaitDirect(scope)
            return true
        }
    }

    private val installation = "11111111-1111-4111-8111-111111111111"
    private val mediaAuthentication = listOf(HEADER_AUTHENTICATED_MEDIA_V1_FEATURE, AUTHORIZED_MEDIA_ORIGINS_V1_FEATURE)
    private val caps = """{"installation_id":"$installation","revision":"1","state":"available","allowed":true,"protocol_versions":[3],"features":["sequenced_progress_v1","buffering_quality_v1","header_authenticated_media_v1","authorized_media_origins_v1"],"deliveries":["direct"]}"""
    private val account = """{"id":"account-1","username":"test","email":"","role":"user"}"""
    private fun decision(transport: String) =
        """{"protocol_version":3,"server_features":["playback_plan_v3","neutral_playback_v3_contract_v1","sequenced_progress_v1"],"outcome":"playable","session_id":"session-1","playback_plan":{"plan_id":"plan-0001","plan_attempt_key":"plan-key-0001","session_id":"session-1","media_transport":"$transport","delivery":"original_http","stream":{"url":"/api/v2/stream/session-1","protocol":"http_progressive"},"decision_reason":"direct","requested_media_file_id":"42","effective_media_file_id":"42","source":{"media_file_id":"42"}}}"""

    private fun request() = PlaybackStartRequestV3(
        clientFeatures = PLAYBACK_START_CLIENT_FEATURES_V3 + mediaAuthentication,
        fileId = 42, profileId = "profile", playbackAttemptId = "attempt-1",
        subtitleFidelityPreference = SubtitleFidelityPreference.PRESERVE,
        bandwidthEstimateKbps = 25_000, bandwidthEstimateSource = BANDWIDTH_ESTIMATE_SOURCE_PROBE,
        capabilities = ClientCodecCapabilities(), clientPlaybackContext = ClientPlaybackContext(formFactor = "tv", appVersion = "test"),
    )

    private fun replanRequest(id: String, operation: String) = PlaybackReplanRequestV3(
        clientFeatures = PLAYBACK_START_CLIENT_FEATURES_V3, operation = operation,
        playbackAttemptId = "attempt-1", replanRequestId = id, failedPlanId = "plan-0001",
        planAttemptId = "plan-attempt-0001", planAttemptKey = "plan-key-0001", attemptedPlanKeys = emptyList(),
        attemptCount = 1, positionSeconds = 42.0, selectedTracks = SelectedPlaybackTracksV3(),
        capabilities = ClientCodecCapabilities(), clientPlaybackContext = request().clientPlaybackContext,
    )

    /** What the server answers, and the bodies it received. */
    private class Server {
        /** The capability document, when not the default one. */
        var capabilities: String? = null
        var startDecision = ""
        var replanDecision = ""
        var dropReplan = false
        /** Answered first, in turn, before [startDecision] and [replanDecision]: a status and its `Retry-After`, or null for none. */
        val startRefusals = ArrayDeque<Pair<HttpStatusCode, String?>>()
        val replanRefusals = ArrayDeque<Pair<HttpStatusCode, String?>>()
        val starts = mutableListOf<JsonObject>()
        val replans = mutableListOf<JsonObject>()
        var progress = 0
    }

    private fun MockRequestHandleScope.reply(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))

    private suspend fun MockRequestHandleScope.handle(server: Server, req: HttpRequestData): HttpResponseData {
        suspend fun body() = SiloJson.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject
        return when (req.url.encodedPath) {
            "/api/v2/playback/capabilities" -> reply(server.capabilities ?: caps)
            "/api/v2/account/me" -> reply(account)
            "/api/v2/playback/start" -> {
                server.starts += body()
                server.startRefusals.removeFirstOrNull()?.let { (status, after) -> return refuse(status, after) }
                reply(server.startDecision, HttpStatusCode.Created)
            }
            "/api/v2/playback/session-1/progress" -> {
                server.progress++
                reply("""{"outcome":"accepted"}""")
            }
            "/api/v2/playback/session-1/replan" -> {
                server.replans += body()
                server.replanRefusals.removeFirstOrNull()?.let { (status, after) -> return refuse(status, after) }
                if (server.dropReplan) throw IllegalStateException("lost replan reply")
                reply(server.replanDecision)
            }
            else -> error("Unexpected request ${req.url}")
        }
    }

    /** The server's `503 dependency_unavailable` problem, with [retryAfter] when given. */
    private fun MockRequestHandleScope.refuse(status: HttpStatusCode, retryAfter: String?) = respond(
        """{"type":"https://siloserver.org/problems/dependency_unavailable","code":"dependency_unavailable","title":"Unavailable","status":${status.value},"detail":"The device's connection state is temporarily unavailable."}""",
        status,
        headersOf(*listOfNotNull(HttpHeaders.ContentType to listOf("application/problem+json"), retryAfter?.let { HttpHeaders.RetryAfter to listOf(it) }).toTypedArray()),
    )

    private fun runtime(server: Server, advisor: Advisor, identity: Identity = Identity(), store: Store = Store()): Pair<SequencedPlayback, HttpClient> {
        val c = HttpClient(MockEngine { handle(server, it) }) { install(ContentNegotiation) { json(SiloJson) } }
        return SequencedPlayback(PlaybackV2Api(c, ApiV2Gate.Unrestricted), identity, identity, store,
            mediaTransport = advisor) { "22222222-2222-4222-8222-222222222222" } to c
    }

    private fun JsonObject.features() = (this["client_features"] as JsonArray).map { it.jsonPrimitive.content }
    private fun JsonObject.mediaFeatures() = features().filter { it in mediaAuthentication }
    private fun JsonObject.transport() = (this["media_transport"] as? JsonPrimitive)?.contentOrNull

    @Test fun aDirectStartDropsProxyOriginsAndTheProbeReadingAndKeepsThePlanJson() = runTest {
        val binding = Binding("a")
        val advisor = Advisor(MediaTransportAdvice.Send(MEDIA_TRANSPORT_DIRECT, binding))
        val server = Server().apply { startDecision = decision("direct") }
        val store = Store()
        val (runtime, c) = runtime(server, advisor, store = store)
        try {
            val plan = assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(runtime.start(request())).data.playbackPlan!!
            val sent = server.starts.single()
            assertEquals("direct", sent.transport())
            assertEquals(listOf(HEADER_AUTHENTICATED_MEDIA_V1_FEATURE), sent.mediaFeatures())
            assertFalse("bandwidth_estimate_kbps" in sent)
            assertFalse("bandwidth_estimate_source" in sent)
            // The journal holds exactly the body that went out.
            assertEquals(sent, store.entries.single().start)
            assertEquals(1, advisor.asked.size)
            assertEquals(MEDIA_TRANSPORT_DIRECT, plan.mediaTransport)
            val source = assertNotNull(plan.directSource)
            assertSame(binding, source.binding)
            // As the server sent it: the file IDs are still strings.
            assertEquals(SiloJson.parseToJsonElement(decision("direct")).jsonObject["playback_plan"], SiloJson.parseToJsonElement(source.json))
            assertFalse(source.toString().contains("/api/v2/stream"))
        } finally { c.close() }
    }

    @Test fun aStartWaitsForDirectOutsideTheJournalLockSoAnotherSessionGoesOn() = runTest {
        val advisor = Advisor(MediaTransportAdvice.Send(MEDIA_TRANSPORT_DIRECT, Binding("a")))
        val server = Server().apply { startDecision = decision("direct") }
        val (runtime, c) = runtime(server, advisor)
        try {
            // The session playing now: the previous episode.
            assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(runtime.start(request()))
            assertEquals(1, advisor.awaited.size)

            // The next episode's start waits for a path.
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            advisor.waitGate = gate
            val next = async { runtime.start(request().copy(playbackAttemptId = "attempt-2")) }
            testScheduler.runCurrent()
            assertEquals(2, advisor.awaited.size)
            assertFalse(next.isCompleted)

            // The previous session's progress and stop go through meanwhile; no advice was asked yet.
            assertNotNull(runtime.progress("session-1", 12.0, paused = false))
            assertEquals(1, server.progress)
            assertIs<ApiResult.Success<Unit>>(runtime.journalStop("session-1", finalPosition = 12.0))
            assertEquals(1, advisor.asked.size)
            assertFalse(next.isCompleted)

            // A start cancelled while it waits sends nothing.
            next.cancel()
            testScheduler.runCurrent()
            assertTrue(next.isCancelled)
            assertEquals(1, server.starts.size)
            assertEquals(1, advisor.asked.size)
        } finally { c.close() }
    }

    @Test fun anAttemptThatCannotUseDirectNeverAsksAndSendsWhatItSentBefore() = runTest {
        val cases = listOf<Pair<String, (PlaybackStartRequestV3, Identity) -> PlaybackStartRequestV3>>(
            // Cast and audiobooks: no header-authenticated media.
            "signed" to { r, _ -> r.copy(clientFeatures = PLAYBACK_START_CLIENT_FEATURES_V3) },
            "watch party" to { r, _ -> r.copy(watchPartyPreparation = WatchPartyPreparation("room", "transition")) },
            // A room member's start without an up-next transition has no preparation.
            "watch party member" to { r, _ -> r.copy(watchParty = true) },
            "borrowed identity" to { r, identity ->
                identity.scope = identity.scope.copy(credentialGenerationId = "phone-generation"); r
            },
        )
        for ((name, shape) in cases) {
            val advisor = Advisor(MediaTransportAdvice.Send(MEDIA_TRANSPORT_DIRECT, Binding("a")))
            val server = Server().apply { startDecision = decision("regular") }
            val identity = Identity()
            val (runtime, c) = runtime(server, advisor, identity)
            try {
                val plan = assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(runtime.start(shape(request(), identity)), name).data.playbackPlan!!
                assertEquals(emptyList(), advisor.asked, name)
                assertNull(server.starts.single().transport(), name)
                assertNull(plan.directSource, name)
            } finally { c.close() }
        }

        // No client for this account: asked, and the body is the one sent before Silo Direct.
        val advisor = Advisor(MediaTransportAdvice.NotEligible)
        val server = Server().apply { startDecision = decision("regular") }
        val (runtime, c) = runtime(server, advisor)
        try {
            assertNull(assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(runtime.start(request())).data.playbackPlan!!.directSource)
            assertEquals(1, advisor.asked.size)
            assertNull(server.starts.single().transport())
            assertEquals(mediaAuthentication, server.starts.single().mediaFeatures())
            assertEquals(25_000, server.starts.single()["bandwidth_estimate_kbps"]?.jsonPrimitive?.content?.toInt())
        } finally { c.close() }
    }

    @Test fun replansAskAgainOnlyForUserIntentAndAResentBodyKeepsItsChoice() = runTest {
        val first = Binding("first")
        val advisor = Advisor(MediaTransportAdvice.Send(MEDIA_TRANSPORT_DIRECT, first))
        val server = Server().apply { startDecision = decision("direct"); replanDecision = decision("direct") }
        val (runtime, c) = runtime(server, advisor)
        try {
            assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(runtime.start(request()))

            // A recovery the app starts itself sends the current plan's transport without asking.
            for ((index, operation) in listOf(FAILURE_RECOVERY_V3_OPERATION, SEEK_REANCHOR_V3_OPERATION, SEEK_FAILURE_RECOVERY_V3_OPERATION).withIndex()) {
                val replanned = runtime.replan("session-1", replanRequest("replan-$index", operation))
                assertSame(first, assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(replanned).data.playbackPlan!!.directSource!!.binding)
                assertEquals("direct", server.replans.last().transport(), operation)
                // Replans echo the start's list, which a direct start sent without proxy origins.
                assertEquals(listOf(HEADER_AUTHENTICATED_MEDIA_V1_FEATURE), server.replans.last().mediaFeatures())
            }
            assertEquals(1, advisor.asked.size)

            // A user-intent replan asks again; once its plan plays, the app's own replans send its transport.
            val second = Binding("second")
            advisor.answer = MediaTransportAdvice.Send(MEDIA_TRANSPORT_REGULAR, second)
            server.replanDecision = decision("regular")
            val track = runtime.replan("session-1", replanRequest("replan-track", TRACK_CHANGE_V3_OPERATION))
            assertSame(second, assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(track).data.playbackPlan!!.directSource!!.binding)
            assertEquals("regular", server.replans.last().transport())
            assertEquals(2, advisor.asked.size)
            runtime.replan("session-1", replanRequest("replan-after", FAILURE_RECOVERY_V3_OPERATION),
                ReplanTransportContext(userIntent = false, renderedTransport = MEDIA_TRANSPORT_REGULAR))
            assertEquals("regular", server.replans.last().transport())

            // A quality change whose reply is lost goes out again byte for byte, whatever the bundle says now.
            advisor.answer = MediaTransportAdvice.Send(MEDIA_TRANSPORT_DIRECT, first)
            server.dropReplan = true
            assertIsNot<ApiResult.Success<*>>(runtime.replan("session-1", replanRequest("replan-quality", QUALITY_CHANGE_V3_OPERATION)))
            advisor.answer = MediaTransportAdvice.Send(MEDIA_TRANSPORT_REGULAR, second)
            server.dropReplan = false
            assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(runtime.replan("session-1", replanRequest("replan-quality", QUALITY_CHANGE_V3_OPERATION)))
            val (lost, resent) = server.replans.takeLast(2)
            assertEquals(lost, resent)
            assertEquals("direct", resent.transport())
            assertEquals(3, advisor.asked.size)
        } finally { c.close() }
    }

    @Test fun aRefusedReplanCannotRebindAPendingOrCachedDecision() = runTest {
        val advisor = Advisor(MediaTransportAdvice.Send(MEDIA_TRANSPORT_REGULAR, Binding("start")))
        val server = Server().apply { startDecision = decision("regular"); replanDecision = decision("direct") }
        val store = Store()
        val (runtime, c) = runtime(server, advisor, store = store)
        try {
            assertIs<ApiResult.Success<*>>(runtime.start(request()))
            val first = replanRequest("first", TRACK_CHANGE_V3_OPERATION)
            val second = replanRequest("second", QUALITY_CHANGE_V3_OPERATION)
            val binding = Binding("first")
            advisor.answer = MediaTransportAdvice.Send(MEDIA_TRANSPORT_DIRECT, binding)
            server.dropReplan = true
            assertIs<ApiResult.NetworkError>(runtime.replan("session-1", first))
            binding.isLive = false
            advisor.answer = MediaTransportAdvice.Send(MEDIA_TRANSPORT_REGULAR, Binding("second"))
            assertEquals("replan_pending", assertIs<ApiResult.Error>(runtime.replan("session-1", second)).error)
            assertEquals(server.replans.single(), store.entries.single().replans.single().body)

            server.dropReplan = false
            val settled = assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(runtime.settlePendingReplan("session-1"))
            assertSame(binding, settled.data.playbackPlan!!.directSource?.binding)
            assertEquals(server.replans.first(), server.replans.last())

            // A new request that fails before dispatch must leave the cached answer intact too.
            store.failWrites = true
            assertFailsWith<IllegalStateException> { runtime.replan("session-1", second) }
            store.failWrites = false
            val cached = assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(runtime.replan("session-1", first))
            assertSame(binding, cached.data.playbackPlan!!.directSource?.binding)
            assertEquals(2, server.replans.size)
        } finally { c.close() }
    }

    @Test fun aGatewayRoutePlanDecodesWithTheLoopbackUrlsAndKeepsWhatIsNotOnTheWire() {
        val source = DirectPlanSource("{}", Binding("a"), Identity().scope)
        val owner = source.scope.copy(profileToken = null)
        val decoded = decodePlaybackDecisionV2(SiloJson.parseToJsonElement(decision("direct")).jsonObject).playbackPlan!!
        val server = decoded.copy(
            activeQualityReported = true, directSource = source,
            stream = decoded.stream.copy(authorizedMediaOrigins = true, authorizedMediaOwner = owner),
        )
        val gateway = SiloJson.parseToJsonElement(decision("direct")).jsonObject["playback_plan"].toString()
            .replace("/api/v2/stream/session-1", "http://127.0.0.1:41234/d/TOKEN/api/v2/stream/session-1")
        val routed = server.withRoutePlan(gateway)
        assertEquals("http://127.0.0.1:41234/d/TOKEN/api/v2/stream/session-1", routed.stream.url)
        assertEquals(server.planId, routed.planId)
        assertEquals(42, routed.effectiveMediaFileId)
        assertTrue(routed.activeQualityReported)
        assertSame(source, routed.directSource)
        assertTrue(routed.stream.authorizedMediaOrigins)
        assertSame(owner, routed.stream.authorizedMediaOwner)
        // A plan adopted in place keeps the URL mounted; a gateway plan never matches the server's.
        assertNotNull(server.inPlaceMismatch(current = routed, sessionId = "session-1", currentSessionId = "session-1"))
        assertEquals("stream_url", server.inPlaceMismatch(current = routed, sessionId = "session-1", currentSessionId = "session-1"))
    }

    @Test fun aStaleBindingNeverReachesANewerClientAndItsReplanAsksAgain() = runTest {
        val first = Binding("first")
        val advisor = Advisor(MediaTransportAdvice.Send(MEDIA_TRANSPORT_DIRECT, first))
        val server = Server().apply { startDecision = decision("direct"); replanDecision = decision("direct") }
        val (runtime, c) = runtime(server, advisor)
        try {
            assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(runtime.start(request()))
            val appOwn = ReplanTransportContext(userIntent = false, renderedTransport = MEDIA_TRANSPORT_DIRECT)

            // The address changed: a newer client serves this identity, and the first one's routes are gone.
            first.isLive = false
            val second = Binding("second")
            advisor.answer = MediaTransportAdvice.Send(MEDIA_TRANSPORT_DIRECT, second)
            val recovered = runtime.replan("session-1", replanRequest("replan-1", FAILURE_RECOVERY_V3_OPERATION), appOwn)
            assertSame(second, assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(recovered).data.playbackPlan!!.directSource!!.binding)
            assertEquals(2, advisor.asked.size)
            assertEquals("direct", server.replans.last().transport())

            // No client for this identity at all: the recovery still names a transport, regular.
            second.isLive = false
            advisor.answer = MediaTransportAdvice.NotEligible
            runtime.replan("session-1", replanRequest("replan-2", FAILURE_RECOVERY_V3_OPERATION), appOwn)
            assertEquals(3, advisor.asked.size)
            assertEquals("regular", server.replans.last().transport())
        } finally { c.close() }
    }

    // A start or replan whose enrollment could not be read (503 with Retry-After) is sent once more, unchanged.

    @Test fun aSecondRefusalOrAWaitPastTheBoundEndsTheStartWithTheRefusal() = runTest {
        // Refused again after the wait: two sends. A wait past the bound, or none named: one.
        for ((refusals, sends) in listOf(listOf<String?>("5", "5") to 2, listOf<String?>("600") to 1, listOf<String?>(null) to 1)) {
            val server = Server().apply {
                startDecision = decision("direct")
                refusals.forEach { startRefusals += HttpStatusCode.ServiceUnavailable to it }
            }
            val (runtime, c) = runtime(server, Advisor(MediaTransportAdvice.Send(MEDIA_TRANSPORT_DIRECT, Binding("a"))))
            try {
                assertEquals(503, assertIs<ApiResult.Error>(runtime.start(request())).code, "$refusals")
                assertEquals(sends, server.starts.size, "$refusals")
                assertEquals(1, server.starts.distinct().size, "the second send is the same body")
            } finally { c.close() }
        }
    }

    @Test fun repeatedEnrollmentRefusalsAllowTheSameReplanOrANewOne() = runTest {
        for (sameRequest in listOf(true, false)) {
            val advisor = Advisor(MediaTransportAdvice.Send(MEDIA_TRANSPORT_REGULAR, Binding("start")))
            val server = Server().apply {
                startDecision = decision("regular")
                replanDecision = decision("regular")
                repeat(2) { replanRefusals += HttpStatusCode.ServiceUnavailable to "5" }
            }
            val store = Store()
            val (runtime, c) = runtime(server, advisor, store = store)
            try {
                assertIs<ApiResult.Success<*>>(runtime.start(request()))
                val first = replanRequest("first", QUALITY_CHANGE_V3_OPERATION)
                val refusal = assertIs<ApiResult.Error>(runtime.replan("session-1", first))
                assertEquals(503, refusal.code)
                assertEquals("dependency_unavailable", refusal.error)
                assertEquals(2, server.replans.size)
                assertEquals(server.replans.first(), server.replans.last())
                assertEquals(503, store.entries.single().replans.single().rejectedCode)
                assertFalse(runtime.hasPendingReplan("session-1"))
                assertNull(runtime.settlePendingReplan("session-1"))
                val conflict = runtime.replan("session-1", first.copy(positionSeconds = 8.0))
                assertEquals("replan_conflict", assertIs<ApiResult.Error>(conflict).error)

                val next = if (sameRequest) first else replanRequest("second", TRACK_CHANGE_V3_OPERATION)
                assertIs<ApiResult.Success<*>>(runtime.replan("session-1", next))
                assertEquals(3, server.replans.size)
                assertEquals(next.replanRequestId, runtime.latestAcknowledgedReplan("session-1")?.replanRequestId)
                if (sameRequest) {
                    assertEquals(server.replans.first(), server.replans.last())
                    assertNotNull(store.entries.single().replans.single().response)
                } else {
                    assertEquals("stale_replan", assertIs<ApiResult.Error>(runtime.replan("session-1", first)).error)
                }
            } finally { c.close() }
        }
    }

    @Test fun dependencyRefusalsOnReplayCannotSettleALostDecision() = runTest {
        val advisor = Advisor(MediaTransportAdvice.Send(MEDIA_TRANSPORT_REGULAR, Binding("start")))
        val server = Server().apply { startDecision = decision("regular"); replanDecision = decision("regular") }
        val (runtime, c) = runtime(server, advisor)
        try {
            assertIs<ApiResult.Success<*>>(runtime.start(request()))
            server.dropReplan = true
            val request = replanRequest("uncertain", QUALITY_CHANGE_V3_OPERATION)
            assertIs<ApiResult.NetworkError>(runtime.replan("session-1", request))
            server.dropReplan = false
            // A stored proxy decision also gets this response when the replay gate cannot read enrollment.
            repeat(2) { server.replanRefusals += HttpStatusCode.ServiceUnavailable to "5" }
            assertEquals(503, assertIs<ApiResult.Error>(runtime.settlePendingReplan("session-1")).code)
            assertTrue(runtime.hasPendingReplan("session-1"))
            val blocked = runtime.replan("session-1", replanRequest("next", TRACK_CHANGE_V3_OPERATION))
            assertEquals("replan_pending", assertIs<ApiResult.Error>(blocked).error)
            assertIs<ApiResult.Success<*>>(runtime.settlePendingReplan("session-1"))
            assertFalse(runtime.hasPendingReplan("session-1"))
            assertEquals(4, server.replans.size)
            assertTrue(server.replans.all { it == server.replans.first() })
        } finally { c.close() }
    }

    // Silo rule 5 with no client: a Direct-only device on its Local route (MediaTransportAdvice.LocalOnly).

    @Test fun aLocalOnlyStartSendsTheNotEligibleBytesAndMarksEveryPlanOfItsAttempt() = runTest {
        val plain = Server().apply { startDecision = decision("regular") }
        val (before, c1) = runtime(plain, Advisor(MediaTransportAdvice.NotEligible))
        try { assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(before.start(request())) } finally { c1.close() }

        val identity = Identity()
        val advisor = Advisor(MediaTransportAdvice.LocalOnly)
        val server = Server().apply { startDecision = decision("regular"); replanDecision = decision("regular") }
        val (runtime, c) = runtime(server, advisor, identity)
        try {
            val started = assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(runtime.start(request())).data.playbackPlan!!
            // On the wire it is the start an Automatic device with no client sends.
            assertEquals(plain.starts.single().toString(), server.starts.single().toString())
            assertEquals(identity.scope, started.localOnlyScope)
            assertNull(started.directSource)

            fun assertMarked(result: ApiResult<PlaybackDecisionResponseV3>, path: String) {
                val plan = assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(result, path).data.playbackPlan!!
                assertEquals(identity.scope, plan.localOnlyScope, path)
                assertNull(plan.directSource, path)
            }
            for ((index, operation) in listOf(
                FAILURE_RECOVERY_V3_OPERATION, SEEK_REANCHOR_V3_OPERATION, SEEK_FAILURE_RECOVERY_V3_OPERATION, TRACK_CHANGE_V3_OPERATION,
            ).withIndex()) {
                assertMarked(runtime.replan("session-1", replanRequest("replan-$index", operation)), operation)
                // The attempt sent no transport, so none of its replans does, and none asks again.
                assertNull(server.replans.last().transport(), operation)
            }
            // A replayed answer, and a lost one sent again.
            assertMarked(runtime.replan("session-1", replanRequest("replan-3", TRACK_CHANGE_V3_OPERATION)), "replayed")
            server.dropReplan = true
            assertIsNot<ApiResult.Success<*>>(runtime.replan("session-1", replanRequest("replan-lost", QUALITY_CHANGE_V3_OPERATION)))
            server.dropReplan = false
            assertMarked(runtime.replan("session-1", replanRequest("replan-lost", QUALITY_CHANGE_V3_OPERATION)), "resent")
            assertEquals(1, advisor.asked.size)
        } finally { c.close() }
    }

    // Silo rule 5: a Direct-only device's party start asks as any of its starts does.

    /** A start outside a party, a Watch Party member's, and the host's next episode, which carries a preparation. */
    private val directOnlyStarts = listOf<Pair<String, (PlaybackStartRequestV3) -> PlaybackStartRequestV3>>(
        "outside a party" to { it },
        "member" to { it.copy(watchParty = true) },
        "next episode" to { it.copy(watchParty = true, watchPartyPreparation = WatchPartyPreparation("room", "transition")) },
        "preparation only" to { it.copy(watchPartyPreparation = WatchPartyPreparation("room", "transition")) },
    )

    @Test fun aDirectOnlyStartWithNoPathStopsBeforeAnythingIsSent() = runTest {
        for ((name, shape) in directOnlyStarts) {
            val advisor = Advisor(MediaTransportAdvice.Stop).apply { directOnly = true }
            val server = Server().apply { startDecision = decision("regular") }
            val store = Store()
            val (runtime, c) = runtime(server, advisor, store = store)
            try {
                assertEquals(DIRECT_UNAVAILABLE_ERROR, assertIs<ApiResult.Error>(runtime.start(shape(request())), name).error, name)
                assertEquals(emptyList(), server.starts, name)
                assertEquals(emptyList(), store.entries, name)
                assertEquals(1, advisor.awaited.size, name)
            } finally { c.close() }
        }
    }

    @Test fun aDirectOnlyWatchPartyStartOnAServerWithoutHeaderAuthenticatedMediaFollowsRuleFive() = runTest {
        val without = caps.replace("\"header_authenticated_media_v1\",\"authorized_media_origins_v1\"", "\"playback_plan_summary_v1\"")
        val advisor = Advisor(MediaTransportAdvice.Send(MEDIA_TRANSPORT_DIRECT, Binding("a")), withoutDirect = MediaTransportAdvice.Stop)
            .apply { directOnly = true }
        val server = Server().apply { capabilities = without; startDecision = decision("regular") }
        val (runtime, c) = runtime(server, advisor)
        try {
            assertEquals(DIRECT_UNAVAILABLE_ERROR, assertIs<ApiResult.Error>(runtime.start(request().copy(watchParty = true))).error)
            assertEquals(emptyList(), server.starts)
            assertEquals(1, advisor.askedWithoutDirect.size)
            assertEquals(emptyList(), advisor.asked)
        } finally { c.close() }
    }

    // Round 5, item 1: the mark is decided from both reads of the setting, before the advice and after it

    @Test fun aStartIsMarkedWhenTheDeviceWasAutomaticAtEitherReadOfTheSetting() = runTest {
        val without = caps.replace("\"header_authenticated_media_v1\",\"authorized_media_origins_v1\"", "\"playback_plan_summary_v1\"")
        // (Direct only before the advice, Direct only once it has answered) -> marked
        val cases = listOf(false to false, false to true, true to false, true to true)
        for (headerAuthenticatedMedia in listOf(true, false)) for (watchParty in listOf(false, true)) for ((before, after) in cases) {
            val case = "header media: $headerAuthenticatedMedia, party: $watchParty, Direct only before: $before, after: $after"
            // A regular start with no answer from Silo Direct, whatever it asked.
            val advisor = Advisor(MediaTransportAdvice.NotEligible)
            // A party start's wait reads the setting once more, first: as it stood before the lock.
            if (watchParty) advisor.ruleFiveReads += before
            advisor.ruleFiveReads += listOf(before, after)
            val server = Server().apply {
                if (!headerAuthenticatedMedia) capabilities = without
                startDecision = decision("regular")
            }
            val (runtime, c) = runtime(server, advisor)
            try {
                val plan = assertIs<ApiResult.Success<PlaybackDecisionResponseV3>>(
                    runtime.start(request().copy(watchParty = watchParty)), case,
                ).data.playbackPlan!!
                assertEquals(emptyList(), advisor.ruleFiveReads.toList(), "$case: both reads made")
                assertNull(server.starts.single().transport(), case)
                // Rule 5 at both reads, answered not eligible: Local-only (round 6, item 2).
                if (before && after) {
                    assertNull(plan.unansweredScope, case)
                    assertNotNull(plan.localOnlyScope, case)
                } else {
                    assertNotNull(plan.unansweredScope, case)
                    assertNull(plan.localOnlyScope, case)
                }
            } finally { c.close() }
        }
    }
}

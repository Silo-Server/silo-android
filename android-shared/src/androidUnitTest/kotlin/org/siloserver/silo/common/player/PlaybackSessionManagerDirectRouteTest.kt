package org.siloserver.silo.common.player

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.siloserver.silo.common.player.audio.PassthroughSuppressionScope
import org.siloserver.silo.model.playback.AUTHORIZED_MEDIA_ORIGINS_V1_FEATURE
import org.siloserver.silo.model.playback.ClientCodecCapabilities
import org.siloserver.silo.model.playback.ClientPlaybackContext
import org.siloserver.silo.model.playback.MEDIA_TRANSPORT_DIRECT
import org.siloserver.silo.model.playback.MEDIA_TRANSPORT_REGULAR
import org.siloserver.silo.model.playback.MediaTransportBinding
import org.siloserver.silo.model.playback.NEUTRAL_PLAYBACK_V3_CONTRACT_FEATURE
import org.siloserver.silo.model.playback.PLAYBACK_PLAN_V3_FEATURE
import org.siloserver.silo.model.playback.PlaybackDecisionOutcome
import org.siloserver.silo.model.playback.PlaybackDecisionResponseV3
import org.siloserver.silo.model.playback.PlaybackDelivery
import org.siloserver.silo.model.playback.PlaybackEffectiveRecipeV3
import org.siloserver.silo.model.playback.PlaybackOutputContext
import org.siloserver.silo.model.playback.PlaybackPlanV3
import org.siloserver.silo.model.playback.PlaybackStreamProtocol
import org.siloserver.silo.model.playback.PlaybackStreamV3
import org.siloserver.silo.model.playback.SubtitleFidelityPreference
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.PlaybackV2Api
import org.siloserver.silo.network.apiv2.SEQUENCED_PROGRESS_FEATURE
import org.siloserver.silo.repository.MediaTransportAdvice
import org.siloserver.silo.repository.PlaybackJournalEntry
import org.siloserver.silo.repository.PlaybackJournalStore
import org.siloserver.silo.repository.PlaybackMediaTransport
import org.siloserver.silo.repository.PlaybackRepository
import org.siloserver.silo.repository.SequencedPlayback

/**
 * Contract v1 steps 7 and 11 in the session manager: each plan opened where
 * the player adopts it, the route's plan mounted, and each route closed once
 * when its session's playback ends.
 */
class PlaybackSessionManagerDirectRouteTest {
    private object Binding : MediaTransportBinding {
        override val isLive = true
    }

    private class Route(
        val name: String,
        val token: String,
        override val mediaTransport: String,
        override val executor: String,
        override val requireHttp11: Boolean = false,
    ) : PlaybackRoute

    /**
     * Records opens and closes; answers each open from [answers] in turn, else
     * opens a gateway route. Behaves as the bundle does where it matters here:
     * every open returns new URLs (a new token), opening a plan for a
     * session closes that session's previous route at once ([live]), and a
     * cancelled open changes nothing before its plan goes live, while one
     * cancelled after it went live has closed it again ([cancelNext]).
     */
    private class Opener : PlaybackRouteOpener {
        val opened = Collections.synchronizedList(mutableListOf<String>())
        val closed = Collections.synchronizedList(mutableListOf<String>())
        val retired = Collections.synchronizedList(mutableListOf<String>())
        val dismissed = Collections.synchronizedList(mutableListOf<String>())
        val answers = ArrayDeque<Opener.(PlaybackPlanV3) -> RouteOpening>()
        /** The bundle's one live route per session. */
        val live = mutableMapOf<String, Route>()
        /** Held open until completed, as a slow open. */
        var gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        private var opens = 0

        /** The next open is cancelled: [CANCEL_BEFORE_LIVE] or [CANCEL_AFTER_LIVE]. */
        var cancelNext: String? = null

        override suspend fun open(plan: PlaybackPlanV3, sessionId: String): RouteOpening {
            opened += plan.planId
            openedFor += sessionId
            gate?.await()
            when (cancelNext.also { cancelNext = null }) {
                CANCEL_BEFORE_LIVE -> throw kotlinx.coroutines.CancellationException("cancelled while staged")
                CANCEL_AFTER_LIVE -> {
                    // Live: the session's previous route closed; then the coordinator closed this one.
                    goLive(plan, plan.mediaTransport ?: MEDIA_TRANSPORT_REGULAR, "gateway")
                    live.remove(sessionId)
                    throw LiveRouteCancellation()
                }
            }
            answers.removeFirstOrNull()?.let { return it(this, plan) }
            return gateway(plan)
        }

        val openedFor = Collections.synchronizedList(mutableListOf<String>())

        override fun close(route: PlaybackRoute, replaced: Boolean) {
            route as Route
            closed += route.name
            if (replaced) retired += route.name
            live.entries.removeAll { it.value === route }
        }

        override suspend fun dismissPlanActions(plan: PlaybackPlanV3) {
            dismissed += plan.planId
        }

        /** The routes that open next say `require_http11`. */
        var requireHttp11 = false
        /** The device's connection path is `direct_only`. */
        var directOnly = false
        /** Answers for the next reads of [isDirectOnly], before [directOnly]: the setting moving during one call. */
        val directOnlyNext = ArrayDeque<Boolean>()
        override val isDirectOnly: Boolean get() = directOnlyNext.removeFirstOrNull() ?: directOnly
        val replacing = Collections.synchronizedList(mutableListOf<String>())
        val notReplacing = Collections.synchronizedList(mutableListOf<String>())
        override fun replacing(route: PlaybackRoute) { replacing += (route as Route).name }
        override fun notReplacing(route: PlaybackRoute) { notReplacing += (route as Route).name }

        private fun goLive(plan: PlaybackPlanV3, transport: String, executor: String): Route {
            val route = Route(plan.planId, "T${++opens}", transport, executor, requireHttp11)
            live[checkNotNull(plan.sessionId)] = route
            return route
        }

        fun gateway(plan: PlaybackPlanV3): RouteOpening.Opened {
            val route = goLive(plan, plan.mediaTransport ?: MEDIA_TRANSPORT_REGULAR, "gateway")
            return RouteOpening.Opened(
                route,
                // From the server's URL, as the bundle reads the server's plan JSON.
                plan.copy(stream = plan.stream.copy(url = "http://127.0.0.1:41234/d/${route.token}${plan.stream.url.replace(LOOPBACK, "")}")),
            )
        }

        fun app(plan: PlaybackPlanV3) = RouteOpening.Opened(goLive(plan, MEDIA_TRANSPORT_REGULAR, "app"), plan)

        private val LOOPBACK = Regex("^http://127\\.0\\.0\\.1:41234/d/T\\d+")

        /** The URL the session's live route serves, as [gateway] builds it. */
        fun liveUrl(sessionId: String, path: String) = "http://127.0.0.1:41234/d/${live.getValue(sessionId).token}$path"
    }

    private class Identity : TokenManager by org.siloserver.silo.network.TokenManagerImpl(), DurableLoginAuthorityProvider {
        val scope = AuthScopeSnapshot("server-1", "profile-1", "https://example.invalid", "proof",
            identityGeneration = 1, isIdentityGenerationStamped = true, credentialEpoch = 1)
        override suspend fun snapshotCurrentScope() = scope
        override suspend fun snapshotDurableLoginAuthority() = DurableLoginAuthority("login-1", scope)
    }

    private class Harness(
        val starts: ArrayDeque<PlaybackDecisionResponseV3>,
        val replans: ArrayDeque<PlaybackDecisionResponseV3> = ArrayDeque(),
        var advice: MediaTransportAdvice = MediaTransportAdvice.Send(MEDIA_TRANSPORT_DIRECT, Binding),
    ) {
        val opener = Opener()
        var asked = 0
        /** Starts that waited for Silo Direct; [directWait] holds the next one until completed. */
        var awaited = 0
        @Volatile
        var directWait: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        /** The manager's clock. */
        @Volatile
        var nowMs = 1_700_000_000_000L
        val startBodies = Collections.synchronizedList(mutableListOf<JsonObject>())
        /** Per start: whether its request was kept on the saved address. */
        val startsOnSavedAddress = Collections.synchronizedList(mutableListOf<Boolean>())
        val replanBodies = Collections.synchronizedList(mutableListOf<JsonObject>())
        val stopped = Collections.synchronizedList(mutableListOf<String>())
        val routeEvents = Collections.synchronizedList(mutableListOf<JsonObject>())
        /** The stored regular probe reading the next start may send. */
        var probeEstimate: Int? = null
        /** How many replans the server still refuses with a problem and no decision. */
        val replanRefusals = java.util.concurrent.atomic.AtomicInteger(0)
        /** Holds the server's reply to the next start until completed, as a slow server. */
        @Volatile
        var startGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        /** Holds the server's reply to the next replan until completed, as a slow server; a replan cancelled meanwhile got none. */
        @Volatile
        var replanGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        /** Holds the server's reply to the next stop, once it is in [stopped], until completed. */
        @Volatile
        var stopGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        var refuseStops = false
        private val identity = Identity()
        private val journal = object : PlaybackJournalStore {
            var entries = emptyList<PlaybackJournalEntry>()
            override suspend fun read() = entries
            override suspend fun write(entries: List<PlaybackJournalEntry>) {
                this.entries = SiloJson.decodeFromString(SiloJson.encodeToString(entries))
            }
        }
        private val client = HttpClient(
            MockEngine { request ->
                val path = request.url.encodedPath
                fun reply(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
                    respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
                // A request the test queued no answer for gets a server problem, never a thrown
                // error: that reads as a lost network, which the manager resends with no end, and
                // its backoff passes at once in virtual time.
                fun unqueued(kind: String) = reply(
                    """{"type":"https://siloserver.org/problems/test_fixture","title":"No $kind queued","status":500,"detail":"the test queued no $kind answer"}""",
                    HttpStatusCode.InternalServerError,
                )
                suspend fun body() = SiloJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                when {
                    path == "/api/v2/playback/capabilities" -> reply(
                        """{"installation_id":"11111111-1111-4111-8111-111111111111","revision":"1","state":"available","allowed":true,"protocol_versions":[3],"features":["sequenced_progress_v1","header_authenticated_media_v1","authorized_media_origins_v1"],"deliveries":["server_remux_hls"]}""",
                    )
                    path == "/api/v2/account/me" -> reply("""{"id":"account-1","username":"test","email":"","role":"user"}""")
                    path == "/api/v2/playback/start" -> {
                        startBodies += body()
                        startsOnSavedAddress += request.headers[org.siloserver.silo.network.localroute.LocalRouteHeaders.SAVED_ADDRESS] == "1"
                        startGate?.also { startGate = null }?.await()
                        starts.removeFirstOrNull()?.let { reply(wire(it), HttpStatusCode.Created) } ?: unqueued("start")
                    }
                    path.endsWith("/replan") -> {
                        replanBodies += body()
                        replanGate?.also { replanGate = null }?.await()
                        if (replanRefusals.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) {
                            reply(
                                """{"type":"https://siloserver.org/problems/validation_failed","title":"Refused","status":422,"detail":"refused"}""",
                                HttpStatusCode.UnprocessableEntity,
                            )
                        } else {
                            replans.removeFirstOrNull()?.let { reply(wire(it)) } ?: unqueued("replan")
                        }
                    }
                    path == "/api/v2/playback/route-events" -> {
                        val event = body()
                        routeEvents += event
                        reply("""{"event_id":${event["event_id"]},"outcome":"accepted"}""", HttpStatusCode.Accepted)
                    }
                    request.method == HttpMethod.Delete -> {
                        val stop = body()
                        stopped += path.substringAfterLast('/')
                        stopGate?.also { stopGate = null }?.await()
                        if (refuseStops) unqueued("stop") else reply("""{"stop_id":${stop["stop_id"]},"outcome":"stopped"}""")
                    }
                    else -> error("Unexpected request ${request.method.value} $path")
                }
            },
        ) { install(ContentNegotiation) { json(SiloJson) } }
        /** The app's active Local route, as the manager watches it. */
        val localRoutes = kotlinx.coroutines.flow.MutableStateFlow<org.siloserver.silo.network.localroute.LocalRoute?>(null)
        /** The connection path's changes, as the manager watches them ([directOnly]). */
        val directOnlyChanges = kotlinx.coroutines.flow.MutableStateFlow(false)
        private val sequenced = SequencedPlayback(
            PlaybackV2Api(client, ApiV2Gate.Unrestricted), identity, identity, journal,
            mediaTransport = object : PlaybackMediaTransport {
                override suspend fun awaitDirect(scope: AuthScopeSnapshot) {
                    awaited++
                    directWait?.also { directWait = null }?.await()
                }
                override suspend fun advise(scope: AuthScopeSnapshot): MediaTransportAdvice { asked++; return advice }
                // The coordinator's setting, which the session manager reads from the opener.
                override fun followsRuleFive(scope: AuthScopeSnapshot): Boolean = opener.directOnly
                // A party start waits as any start does, only while it follows rule 5.
                override suspend fun awaitRuleFive(scope: AuthScopeSnapshot): Boolean {
                    if (opener.directOnly) awaitDirect(scope)
                    return opener.directOnly
                }
            },
        ) { java.util.UUID.randomUUID().toString() }
        val manager = PlaybackSessionManager(
            playbackRepository = PlaybackRepository(sequenced),
            tokenManager = identity,
            pendingPublicationSettleTimeoutMs = PlaybackSessionManager.NEVER_SELF_HEAL,
            passthroughSuppression = PassthroughSuppressionScope.None,
            bandwidthEstimates = object : org.siloserver.silo.common.player.probe.PlaybackBandwidthEstimates {
                override fun freshEstimateKbps(serverId: String?, allowsLocalRoute: Boolean): Int? = probeEstimate
            },
            routes = opener,
            localRoute = { localRoute },
            localRouteUpdates = localRoutes,
            directOnlyUpdates = directOnlyChanges,
            nowEpochMillis = { nowMs },
        )

        /** Sets the device's connection path, and tells the manager as the app does. */
        fun directOnly(on: Boolean) {
            opener.directOnly = on
            directOnlyChanges.value = on
        }

        /** The app's active Local route. */
        var localRoute: org.siloserver.silo.network.localroute.LocalRoute?
            get() = localRoutes.value
            set(value) { localRoutes.value = value }

        suspend fun start(
            deferPublication: Boolean = false,
            watchParty: Boolean = false,
            preparation: org.siloserver.silo.model.playback.WatchPartyPreparation? = null,
            /** False: an attempt that never asks Silo Direct (as Cast or an audiobook). */
            headerAuthenticatedMedia: Boolean = true,
            remoteAttempt: String? = null,
        ): ApiResult<VideoSessionStartV3> = manager.startVideoSessionV3(
            fileId = 42,
            profileId = "profile-1",
            capabilities = ClientCodecCapabilities(codecsVideo = listOf("hevc"), codecsAudio = listOf("eac3"), containers = listOf("mkv")),
            clientPlaybackContext = ClientPlaybackContext(formFactor = "tv", appVersion = "test", output = PlaybackOutputContext(outputContextId = "7")),
            audioTrackIndex = null,
            subtitleTrackIndex = null,
            qualityPreference = "original",
            startPosition = 0.0,
            subtitleFidelityPreference = SubtitleFidelityPreference.PRESERVE,
            deferPublication = deferPublication,
            headerAuthenticatedMedia = headerAuthenticatedMedia,
            watchPartyPreparation = preparation,
            watchParty = watchParty || preparation != null,
            remoteAttempt = remoteAttempt,
        )

        suspend fun ready(
            deferPublication: Boolean = false,
            watchParty: Boolean = false,
            preparation: org.siloserver.silo.model.playback.WatchPartyPreparation? = null,
            headerAuthenticatedMedia: Boolean = true,
        ) = assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<VideoSessionStartV3>>(
            start(deferPublication, watchParty, preparation, headerAuthenticatedMedia)).data)

        suspend fun stage(classification: String = "video_decoder_failed"): StagedVideoReplan = assertIs<ApiResult.Success<StagedVideoReplan>>(
            manager.stageActiveVideoSessionReplan(
                classification = classification,
                positionSeconds = 10.0,
                audioTrackIndex = null,
                subtitleTrackIndex = null,
            ),
        ).data
    }

    private companion object {
        const val CANCEL_BEFORE_LIVE = "before"
        const val CANCEL_AFTER_LIVE = "after"

        fun plan(sessionId: String, planId: String = "plan-$sessionId", transport: String = MEDIA_TRANSPORT_DIRECT) = PlaybackPlanV3(
            planId = planId,
            planAttemptKey = "v3:test:$planId",
            sessionId = sessionId,
            delivery = PlaybackDelivery.SERVER_REMUX_HLS,
            stream = PlaybackStreamV3(
                url = "/api/v2/playback/transcode/$sessionId/master.m3u8",
                protocol = PlaybackStreamProtocol.HLS,
                container = "mpegts",
                mimeType = "application/x-mpegURL",
            ),
            effectiveRecipe = PlaybackEffectiveRecipeV3(videoCodec = "hevc", audioCodec = "eac3"),
            decisionReason = "test",
            requestedMediaFileId = 42,
            effectiveMediaFileId = 42,
            mediaTransport = transport,
        )

        fun decision(plan: PlaybackPlanV3, seek: Boolean = false) = PlaybackDecisionResponseV3(
            protocolVersion = 3,
            serverFeatures = listOf(
                PLAYBACK_PLAN_V3_FEATURE, NEUTRAL_PLAYBACK_V3_CONTRACT_FEATURE, SEQUENCED_PROGRESS_FEATURE,
                org.siloserver.silo.model.playback.PLAYBACK_PLAN_SUMMARY_V1_FEATURE,
            ) +
                listOfNotNull(org.siloserver.silo.model.playback.SEEK_REANCHOR_V3_FEATURE.takeIf { seek }),
            outcome = PlaybackDecisionOutcome.PLAYABLE,
            sessionId = plan.sessionId,
            playbackPlan = plan,
        )

        fun decisions(vararg plans: PlaybackPlanV3) = ArrayDeque(plans.map(::decision))

        /** A terminal decision that allocated no session. */
        fun terminal(reason: String, retryable: Boolean) = PlaybackDecisionResponseV3(
            protocolVersion = 3,
            serverFeatures = listOf(PLAYBACK_PLAN_V3_FEATURE, NEUTRAL_PLAYBACK_V3_CONTRACT_FEATURE, SEQUENCED_PROGRESS_FEATURE),
            outcome = PlaybackDecisionOutcome.ADAPTATION_UNAVAILABLE,
            terminal = org.siloserver.silo.model.playback.PlaybackTerminalV3(reason, "diagnostic text", retryable),
        )

        /** The server's wire form: file IDs as strings. */
        fun wire(response: PlaybackDecisionResponseV3): String {
            fun wire(value: JsonElement, key: String = ""): JsonElement = when (value) {
                is JsonObject -> JsonObject(value.mapValues { (name, child) -> wire(child, name) })
                is JsonArray -> JsonArray(value.map { wire(it) })
                is JsonPrimitive -> if (key in setOf("requested_media_file_id", "effective_media_file_id", "media_file_id"))
                    JsonPrimitive(value.content) else value
            }
            return wire(SiloJson.parseToJsonElement(SiloJson.encodeToString(response))).toString()
        }
    }

    @Test
    fun `a start cancelled while it waits for Direct sends nothing, and the next start does not queue behind it`() = runTest {
        val harness = Harness(decisions(plan("s1")))
        harness.directWait = kotlinx.coroutines.CompletableDeferred() // never found: the wait would run to its bound
        val first = async { harness.start() }
        runCurrent()
        assertEquals(1, harness.awaited)
        assertFalse(first.isCompleted)

        // Back, a second tap or another title: the screen cancels the start it was making.
        first.cancel()
        val ready = harness.ready()
        assertTrue(first.isCancelled)
        assertEquals(1, harness.startBodies.size, "only the second start went out")
        assertEquals(1, harness.asked, "the cancelled start asked no advice")
        assertEquals("s1", ready.plan.sessionId)
        assertEquals(emptyList(), harness.stopped, "nothing was allocated for the cancelled start")
    }

    @Test
    fun `a start opens its plan once and mounts the route's plan`() = runTest {
        val harness = Harness(decisions(plan("s1")))
        val ready = harness.ready()
        assertEquals(listOf("plan-s1"), harness.opener.opened)
        assertEquals("http://127.0.0.1:41234/d/T1/api/v2/playback/transcode/s1/master.m3u8", ready.plan.stream.url)
        assertEquals(ready.plan.stream.url, ready.session.streamUrl)
        assertEquals(emptyList(), harness.opener.closed)
    }

    @Test
    fun `an attempt that did not ask Silo Direct opens nothing`() = runTest {
        val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), advice = MediaTransportAdvice.NotEligible)
        val ready = harness.ready()
        assertEquals(emptyList(), harness.opener.opened)
        assertEquals("/api/v2/playback/transcode/s1/master.m3u8", ready.plan.stream.url)
        harness.manager.stopSession("s1")
        assertEquals(emptyList(), harness.opener.closed)
    }

    @Test
    fun `only the matching stream and session can use the owner of a deferred start or its visible predecessor`() = runTest {
        val harness = Harness(
            decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR), plan("s2", transport = MEDIA_TRANSPORT_REGULAR)),
            advice = MediaTransportAdvice.NotEligible,
        )
        val first = harness.ready().plan.stream.url
        val next = harness.ready(deferPublication = true).plan.stream.url
        val owner = Identity().scope.copy(profileToken = null)
        assertEquals(owner, harness.manager.mediaOwnerFor(first, "s1"))
        assertEquals(owner, harness.manager.mediaOwnerFor(next, "s2"))
        assertEquals(null, harness.manager.mediaOwnerFor(first, "s2"))
        assertEquals(null, harness.manager.mediaOwnerFor(next, "s1"))
        assertTrue(harness.manager.confirmVideoSessionPublication("s2"))
        assertEquals(null, harness.manager.mediaOwnerFor(first, "s1"))
    }

    @Test
    fun `a staged replan opens at commit, never at the response, and a discarded one never`() = runTest {
        val harness = Harness(
            decisions(plan("s1")),
            replans = decisions(plan("s1", planId = "plan-r1"), plan("s1", planId = "plan-r2")),
        )
        harness.ready()
        val staged = harness.stage()
        assertEquals(listOf("plan-s1"), harness.opener.opened)

        val committed = assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(harness.manager.commitStagedVideoReplan(staged)).data
        assertEquals(listOf("plan-s1", "plan-r1"), harness.opener.opened)
        assertEquals("http://127.0.0.1:41234/d/T2/api/v2/playback/transcode/s1/master.m3u8", committed.plan.stream.url)
        // A gateway plan is never adopted in place, and the replaced route is retired here once.
        assertEquals(false, committed.inPlace)
        assertEquals(listOf("plan-s1"), harness.opener.closed)

        val discarded = harness.stage()
        harness.manager.discardStagedVideoReplan(discarded)
        assertEquals(listOf("plan-s1", "plan-r1"), harness.opener.opened)

        harness.manager.stopSession("s1")
        harness.manager.stopSession("s1")
        assertEquals(listOf("plan-s1", "plan-r1"), harness.opener.closed)
    }

    @Test
    fun `a staged Direct replan the bundle cannot open is asked for once more over regular, and only then fails`() = runTest {
        // Automatic: the same replan goes once more with regular, and its plan plays.
        val harness = Harness(
            decisions(plan("s1")),
            replans = decisions(plan("s1", planId = "plan-r1"), plan("s1", planId = "plan-r2", transport = MEDIA_TRANSPORT_REGULAR)),
        )
        harness.ready()
        harness.opener.answers += { RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable") }
        harness.opener.answers += { app(it) }
        val committed = assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(harness.manager.commitStagedVideoReplan(harness.stage())).data
        assertEquals("plan-r2", committed.plan.planId)
        assertEquals(listOf(MEDIA_TRANSPORT_DIRECT, MEDIA_TRANSPORT_REGULAR), harness.replanBodies.map { it["media_transport"]?.jsonPrimitive?.content })
        assertEquals(listOf("plan-r1"), harness.opener.dismissed)
        assertEquals(emptyList(), harness.stopped)

        // Direct-only: direct_unavailable, never regular, and the playing plan stays.
        val directOnly = Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1")))
        directOnly.ready()
        directOnly.opener.directOnly = true
        directOnly.opener.answers += { RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable") }
        val refused = assertIs<ApiResult.Error>(directOnly.manager.commitStagedVideoReplan(directOnly.stage()))
        assertEquals(org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR, refused.error)
        assertEquals(1, directOnly.replanBodies.size)
        assertEquals("plan-s1", directOnly.opener.live.getValue("s1").name)
    }

    @Test
    fun `a failure recovery whose Direct plan cannot open is asked for once more over regular`() = runTest {
        val harness = Harness(
            decisions(plan("s1")),
            replans = decisions(plan("s1", planId = "plan-r1"), plan("s1", planId = "plan-r2", transport = MEDIA_TRANSPORT_REGULAR)),
        )
        harness.ready()
        harness.opener.answers += { RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable") }
        harness.opener.answers += { app(it) }
        val recovered = harness.manager.replanActiveVideoSession(
            classification = "transport_stall", positionSeconds = 10.0, audioTrackIndex = null, subtitleTrackIndex = null,
        )
        assertEquals("plan-r2", assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<VideoSessionStartV3>>(recovered).data).plan.planId)
        assertEquals(listOf("failure_recovery", "failure_recovery"), harness.replanBodies.map { it["operation"]?.jsonPrimitive?.content })
        assertEquals(listOf(MEDIA_TRANSPORT_DIRECT, MEDIA_TRANSPORT_REGULAR), harness.replanBodies.map { it["media_transport"]?.jsonPrimitive?.content })
    }

    @Test
    fun `each session-ending path closes the session's route exactly once`() = runTest {
        // Stop.
        Harness(decisions(plan("s1"))).run {
            ready()
            manager.stopSession("s1")
            manager.stopSession("s1")
            assertEquals(listOf("plan-s1"), opener.closed)
        }
        // Abandon.
        Harness(decisions(plan("s1"))).run {
            ready()
            manager.abandonActiveVideoSession("s1")
            manager.abandonActiveVideoSession("s1")
            assertEquals(listOf("plan-s1"), opener.closed)
        }
        // Rollback of an unpublished start: its route closes, the predecessor's stays.
        Harness(decisions(plan("s1"), plan("s2"))).run {
            ready()
            ready(deferPublication = true)
            assertTrue(manager.rollbackUnpublishedVideoSession("s2"))
            assertEquals(listOf("plan-s2"), opener.closed)
            manager.stopSession("s1")
            assertEquals(listOf("plan-s2", "plan-s1"), opener.closed)
        }
        // A new title: the earlier one's route closes with its stop, and the new one's stays open until its own.
        Harness(decisions(plan("s1"), plan("s2"))).run {
            ready()
            ready()
            assertEquals(emptyList(), opener.closed)
            manager.stopSession("s1")
            assertEquals(listOf("plan-s1"), opener.closed)
            manager.stopSession("s2")
            manager.stopSession("s1")
            assertEquals(listOf("plan-s1", "plan-s2"), opener.closed)
        }
    }

    @Test
    fun `a Direct start the bundle cannot run stops, dismisses its action and starts once more over regular`() = runTest {
        val harness = Harness(decisions(plan("s1"), plan("s2", transport = MEDIA_TRANSPORT_REGULAR)))
        harness.opener.answers += { RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable") }
        harness.opener.answers += { app(it) }
        val ready = harness.ready()

        assertEquals("s2", ready.session.sessionId)
        assertEquals("/api/v2/playback/transcode/s2/master.m3u8", ready.plan.stream.url)
        assertEquals(listOf("s1"), harness.stopped)
        assertEquals(listOf("plan-s1"), harness.opener.dismissed)
        val (first, retry) = harness.startBodies
        assertEquals("direct", first["media_transport"]!!.jsonPrimitive.content)
        assertEquals("regular", retry["media_transport"]!!.jsonPrimitive.content)
        assertTrue(AUTHORIZED_MEDIA_ORIGINS_V1_FEATURE in retry["client_features"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(first["playback_attempt_id"] != retry["playback_attempt_id"])
        harness.manager.stopSession("s2")
        assertEquals(listOf("plan-s2"), harness.opener.closed)
    }

    @Test
    fun `a Remote start plays Direct, and never leaves the attempt its command assigned`() = runTest {
        val attempt = "9ccb15e1-9437-4a7e-b070-9c8cc3e5042b"
        fun JsonObject.text(name: String) = this[name]?.jsonPrimitive?.content
        fun ApiResult<VideoSessionStartV3>.ready() =
            assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<VideoSessionStartV3>>(this).data)

        val direct = Harness(decisions(plan("s1")))
        assertEquals("plan-s1", direct.start(deferPublication = true, remoteAttempt = attempt).ready().plan.planId)
        assertEquals("direct", direct.startBodies.single().text("media_transport"))
        assertEquals(attempt, direct.startBodies.single().text("playback_attempt_id"))

        // The Direct plan cannot open: the same session and attempt go on over regular.
        for (deferred in listOf(true, false)) {
            val harness = Harness(
                decisions(plan("s1")),
                replans = decisions(plan("s1", planId = "plan-r1", transport = MEDIA_TRANSPORT_REGULAR)),
            )
            harness.opener.answers += { RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable") }
            val ready = harness.start(deferPublication = deferred, remoteAttempt = attempt).ready()
            assertEquals("plan-r1", ready.plan.planId)
            assertEquals(attempt, ready.playbackAttemptId)
            assertEquals(1, harness.startBodies.size)
            assertEquals(attempt, harness.replanBodies.single().text("playback_attempt_id"))
            assertEquals("regular", harness.replanBodies.single().text("media_transport"))
            assertEquals(listOf("plan-s1"), harness.opener.dismissed)
            assertEquals(emptyList(), harness.stopped)
        }

        // A device that may play only Direct stops, and a start that needs a new attempt fails.
        val directOnly = Harness(decisions(plan("s1")))
        directOnly.opener.directOnly = true
        directOnly.opener.answers += { RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable") }
        assertEquals(
            org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR,
            assertIs<ApiResult.Error>(directOnly.start(remoteAttempt = attempt)).error,
        )
        assertEquals(listOf("s1"), directOnly.stopped)
        assertEquals(emptyList(), directOnly.replanBodies)
        val replaced = Harness(ArrayDeque(listOf(terminal("replacement_required", retryable = true), decision(plan("s2")))))
        val refused = assertIs<ApiResult.Success<VideoSessionStartV3>>(replaced.start(remoteAttempt = attempt)).data
        assertEquals("replacement_required", assertIs<VideoSessionStartV3.Terminal>(refused).reason)
        assertEquals(1, replaced.startBodies.size)
    }

    @Test
    fun `a regular plan the bundle cannot open plays as the server sent it`() = runTest {
        val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)))
        harness.opener.answers += { RouteOpening.Failed(notRunnable = false, reason = "closed") }
        val ready = harness.ready()
        assertEquals("/api/v2/playback/transcode/s1/master.m3u8", ready.plan.stream.url)
        assertEquals(emptyList(), harness.stopped)
    }

    private fun path(sessionId: String) = "/api/v2/playback/transcode/$sessionId/master.m3u8"

    @Test
    fun `a rollback to a plan whose route a same-session commit replaced reopens it and mounts the new URLs`() = runTest {
        val harness = Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1")))
        harness.ready()
        assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(harness.manager.commitStagedVideoReplan(harness.stage(), deferPublication = true))
        // The bundle closed plan-s1's route when plan-r1's opened.
        assertEquals("plan-r1", harness.opener.live.getValue("s1").name)

        harness.opener.requireHttp11 = true
        assertEquals(PlaybackSessionManager.VideoRollbackResult.ROLLED_BACK, harness.manager.rollbackUnpublishedVideoSessionResult("s1"))

        assertEquals(listOf("plan-s1", "plan-r1", "plan-s1"), harness.opener.opened)
        val reopened = assertIs<VideoRouteReturn.Reopened>(harness.manager.takeRouteChange("s1"))
        val url = harness.opener.liveUrl("s1", path("s1"))
        assertEquals("http://127.0.0.1:41234/d/T3${path("s1")}", url)
        assertEquals(url, reopened.plan.stream.url)
        assertEquals(url, reopened.session.streamUrl)
        assertEquals(url, harness.manager.activePlanForTest()!!.stream.url)
        assertTrue(harness.manager.requiresHttp11(url))
        // The reopened route is the session's one route: plan-r1's retired, and the stop closes the new one.
        assertEquals("plan-s1", harness.opener.live.getValue("s1").name)
        assertEquals(listOf("plan-s1", "plan-r1"), harness.opener.retired)
        harness.manager.stopSession("s1")
        assertEquals(emptyMap(), harness.opener.live)
    }

    @Test
    fun `a rollback whose plan cannot be opened again lets the commit stand and publishes it as what plays`() = runTest {
        val harness = Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1")))
        harness.ready()
        val committed = assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(
            harness.manager.commitStagedVideoReplan(harness.stage(), deferPublication = true),
        ).data
        harness.opener.answers += { RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable") }

        assertEquals(PlaybackSessionManager.VideoRollbackResult.COMMIT_RETAINED, harness.manager.rollbackUnpublishedVideoSessionResult("s1"))

        // plan-r1's route still serves the session and the player is on it: the manager says so.
        assertEquals("plan-r1", harness.opener.live.getValue("s1").name)
        assertEquals("plan-r1", harness.manager.activePlanForTest()!!.planId)
        val playing = assertIs<VideoRouteReturn.Reopened>(harness.manager.takeRouteChange("s1"))
        assertTrue(playing.commitStood)
        assertEquals(committed.plan.stream.url, playing.plan.stream.url)
        // No recovery replan, and the replacement is not retired or stopped.
        assertEquals(emptyList(), harness.replanBodies.drop(1))
        assertEquals(listOf("plan-s1"), harness.opener.retired)
        assertEquals(emptyList(), harness.stopped)
    }

    @Test
    fun `a failed rollback that loses the replacement route reports unavailable`() = runTest {
        val harness = Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1")))
        harness.ready()
        assertIs<ApiResult.Success<*>>(harness.manager.commitStagedVideoReplan(harness.stage(), deferPublication = true))
        harness.opener.answers += { RouteOpening.Failed(notRunnable = false, reason = "closed", routeLost = true) }

        assertEquals(PlaybackSessionManager.VideoRollbackResult.ROLLED_BACK, harness.manager.rollbackUnpublishedVideoSessionResult("s1"))
        assertIs<VideoRouteReturn.Unavailable>(harness.manager.takeRouteChange("s1"))
        assertEquals(emptyMap(), harness.opener.live)
        assertEquals("plan-s1", harness.manager.activePlanForTest()?.planId)
        assertEquals(PlaybackSessionManager.VideoRollbackResult.NOT_PENDING, harness.manager.rollbackUnpublishedVideoSessionResult("s1"))
    }

    @Test
    fun `a predecessor on a different session that cannot reopen also reports unavailable`() = runTest {
        val harness = Harness(decisions(plan("s1"), plan("s2")))
        harness.ready()
        harness.opener.answers += { RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable") }
        assertFalse(harness.manager.reopenForDirect(harness.opener.live.getValue("s1")))
        assertIs<VideoRouteReturn.Unavailable>(harness.manager.takeRouteChange("s1"))
        harness.ready(deferPublication = true)
        harness.opener.answers += { RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable") }

        assertTrue(harness.manager.rollbackUnpublishedVideoSession("s2"))
        assertIs<VideoRouteReturn.Unavailable>(harness.manager.takeRouteChange("s1"))
        assertEquals(listOf("s2"), harness.stopped)
    }

    @Test
    fun `a commit retires the route it replaced, which the player may still be reading`() = runTest {
        val harness = Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1")))
        harness.ready()
        harness.manager.commitStagedVideoReplan(harness.stage())
        assertEquals(listOf("plan-s1"), harness.opener.retired)
        harness.manager.stopSession("s1")
        assertEquals(listOf("plan-s1"), harness.opener.retired)
    }

    @Test
    fun `a start cancelled while its plan opens stops its server session`() = runTest {
        val harness = Harness(decisions(plan("s1")))
        harness.opener.gate = kotlinx.coroutines.CompletableDeferred()
        val starting = launch { harness.start() }
        while (harness.opener.opened.isEmpty()) kotlinx.coroutines.yield()
        starting.cancel()
        starting.join()
        assertEquals(listOf("s1"), harness.stopped)
    }

    @Test
    fun `a Watch Party member's start never asks Silo Direct and sends no transport`() = runTest {
        val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)))
        val ready = harness.ready(watchParty = true)
        assertEquals(0, harness.asked)
        assertTrue("media_transport" !in harness.startBodies.single())
        assertEquals(emptyList(), harness.opener.opened)
        assertEquals("/api/v2/playback/transcode/s1/master.m3u8", ready.plan.stream.url)
    }

    @Test
    fun `a Direct-only device never falls back to regular and answers with no new text`() = runTest {
        val harness = Harness(decisions(plan("s1"), plan("s2", transport = MEDIA_TRANSPORT_REGULAR)))
        harness.opener.directOnly = true
        harness.opener.answers += { RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable") }
        val refused = assertIs<ApiResult.Error>(harness.start())
        assertEquals(org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR, refused.error)
        // The text the screens already show, translated, for an unavailable playback.
        assertEquals(org.siloserver.silo.common.player.video.SERVER_TERMINAL_FALLBACK_MESSAGE, refused.message)
        assertEquals(listOf("s1"), harness.stopped)
        assertEquals(listOf("plan-s1"), harness.opener.dismissed)
        assertEquals(1, harness.startBodies.size)
    }

    @Test
    fun `an app-started replan sends the transport of the plan the player is on, not a discarded one's`() = runTest {
        val harness = Harness(
            decisions(plan("s1")),
            replans = decisions(
                plan("s1", planId = "plan-r1", transport = MEDIA_TRANSPORT_REGULAR),
                plan("s1", planId = "plan-r2"),
                plan("s1", planId = "plan-r3", transport = MEDIA_TRANSPORT_REGULAR),
            ),
        )
        harness.ready()
        harness.opener.answers += { app(it) }
        assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(harness.manager.commitStagedVideoReplan(harness.stage()))
        // The player is on plan-r1, regular. A direct plan is staged, then discarded.
        harness.manager.discardStagedVideoReplan(harness.stage())

        harness.opener.answers += { app(it) }
        harness.manager.replanActiveVideoSession(
            classification = "video_decoder_failed",
            positionSeconds = 10.0,
            audioTrackIndex = null,
            subtitleTrackIndex = null,
        )
        assertEquals("regular", harness.replanBodies.last()["media_transport"]!!.jsonPrimitive.content)
        assertEquals(1, harness.asked)
    }

    @Test
    fun `a buffering-quality replan does not ask Silo Direct and an output change does`() = runTest {
        val harness = Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1")))
        harness.ready()
        harness.manager.replanActiveVideoSession(
            classification = "quality_changed",
            positionSeconds = 10.0,
            audioTrackIndex = null,
            subtitleTrackIndex = null,
            bufferingQuality = org.siloserver.silo.domain.player.BufferingQualityReplan("720p"),
        )
        assertEquals(1, harness.asked)
        assertEquals("direct", harness.replanBodies.last()["media_transport"]!!.jsonPrimitive.content)
        // An output change the user made asks (on the wire it is failure recovery; see SequencedPlayback's test).
        assertTrue(PlaybackSessionManager.isUserIntentReplan("output_route_changed", bufferingQuality = null))
        assertTrue(!PlaybackSessionManager.isUserIntentReplan("quality_changed", org.siloserver.silo.domain.player.BufferingQualityReplan("720p")))
        assertTrue(!PlaybackSessionManager.isUserIntentReplan("video_decoder_failed", bufferingQuality = null))
    }

    @Test
    fun `a seek result its caller would drop is not opened`() = runTest {
        val harness = Harness(
            ArrayDeque(listOf(decision(plan("s1"), seek = true))),
            replans = ArrayDeque(listOf(decision(plan("s1"), seek = true))),
        )
        harness.ready()
        val superseded = harness.manager.reanchorActiveVideoSession(positionSeconds = 30.0, isCurrent = { false })
        assertIs<ApiResult.Error>(superseded)
        assertEquals(listOf("plan-s1"), harness.opener.opened)
        assertEquals("plan-s1", harness.opener.live.getValue("s1").name)
    }

    @Test
    fun `an output change adopted with no server call keeps the route that plays`() = runTest {
        val harness = Harness(decisions(plan("s1")))
        harness.ready()
        harness.manager.replanActiveVideoSession(
            classification = "output_route_changed",
            positionSeconds = 10.0,
            audioTrackIndex = null,
            subtitleTrackIndex = null,
            clientPlaybackContext = ClientPlaybackContext(formFactor = "tv", appVersion = "test", output = PlaybackOutputContext(outputContextId = "8")),
        )
        assertEquals(emptyList(), harness.replanBodies)
        assertEquals(listOf("plan-s1"), harness.opener.opened)
        assertEquals(emptyList(), harness.opener.closed)
    }

    // Silo Direct plan actions (contract v1 step 8)

    /**
     * The screen: its recovery is the ordinary network-failure replan, off the
     * test's thread as the player's is. As the phone and TV screens do
     * ([directRecoveryDecision]), it starts none while its own runs or while it
     * shows an error, shows the ordinary playback error when its recovery
     * fails, and tells the manager when that recovery ends.
     */
    private class Screen(val manager: PlaybackSessionManager) : DirectRecoveryTarget {
        val recoveries = Collections.synchronizedList(mutableListOf<String>())
        val stops = Collections.synchronizedList(mutableListOf<String>())
        val restarts = Collections.synchronizedList(mutableListOf<String>())
        /** False: the screen does not start one (other work of its own is in flight). */
        var starts = true
        /** True: the screen fails when asked. */
        var throws = false
        var stopThrows = false
        /** The session the screen shows; null for whatever the manager names. */
        @Volatile
        var shows: String? = null
        /** The ordinary playback error is on screen: its recovery failed. */
        @Volatile
        var showsError = false
        @Volatile
        var result: kotlinx.coroutines.Deferred<ApiResult<VideoSessionStartV3>>? = null

        override suspend fun recoverForDirect(sessionId: String): Boolean {
            recoveries += sessionId
            if (throws) throw IllegalStateException("screen gone")
            val decision = directRecoveryDecision(
                showsSession = shows == null || shows == sessionId,
                showsError = showsError,
                recoveryRunning = result?.isActive == true,
                seekInFlight = false,
                loadInFlight = !starts,
            )
            if (decision != DirectRecoveryDecision.START) return false
            val recovery = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).async {
                manager.replanActiveVideoSession(
                    classification = "transport_stall",
                    positionSeconds = 10.0,
                    audioTrackIndex = null,
                    subtitleTrackIndex = null,
                )
            }
            result = recovery
            recovery.invokeOnCompletion { cause ->
                if (cause != null || recovery.getCompleted() !is ApiResult.Success) showsError = true
                manager.directRecoveryMayStart()
            }
            return true
        }

        override suspend fun stopForDirect(sessionId: String): Boolean {
            stops += sessionId
            if (stopThrows) throw IllegalStateException("stop failed")
            return shows == null || shows == sessionId
        }

        /** Takes the restart and leaves the session as it is; the test starts the next one itself. */
        override suspend fun restartForDirect(sessionId: String): Boolean {
            restarts += sessionId
            if (throws) throw IllegalStateException("restart failed")
            return directRestartAccepted(showsSession = shows == null || shows == sessionId, showsError = showsError, hasLoad = true)
        }
    }

    /** A copy of a list the server's replies append to, taken under its lock. */
    private fun <T> List<T>.snapshot(): List<T> = synchronized(this) { toList() }

    /** [block] in real time, off the test's virtual clock, failing rather than hanging past 10 seconds. */
    private suspend fun <T> onDefault(block: suspend () -> T): T =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { kotlinx.coroutines.withTimeout(10_000) { block() } }

    /** Its result, failing rather than hanging when it never comes. */
    private suspend fun <T> kotlinx.coroutines.Deferred<T>.within(): T = onDefault { await() }

    @Test
    fun `a replan action sends a failure recovery with the action's transport and the player remounts on its plan`() = runTest {
        val harness = Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1", transport = MEDIA_TRANSPORT_REGULAR)))
        harness.ready()
        val screen = Screen(harness.manager).also(harness.manager::attachDirectRecoveryTarget)
        val route = harness.opener.live.getValue("s1")

        assertEquals(DirectReplanOutcome.OPENED, onDefault { harness.manager.replanForDirect(route, MEDIA_TRANSPORT_REGULAR, requireHttp11 = false) })

        val body = harness.replanBodies.single()
        assertEquals("failure_recovery", body["operation"]?.jsonPrimitive?.content)
        // The action's transport, though the plan on screen is direct.
        assertEquals(MEDIA_TRANSPORT_REGULAR, body["media_transport"]?.jsonPrimitive?.content)
        assertEquals("transport_stall", body["failure"]?.jsonObject?.get("classification")?.jsonPrimitive?.content)
        val remounted = assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<VideoSessionStartV3>>(screen.result!!.within()).data)
        assertEquals("http://127.0.0.1:41234/d/T2/api/v2/playback/transcode/s1/master.m3u8", remounted.plan.stream.url)
        assertEquals(listOf("plan-s1", "plan-r1"), harness.opener.opened)
        // An ordinary recovery after it sends the plan on screen's transport again.
        assertEquals(listOf("s1"), screen.recoveries)
    }

    @Test
    fun `the fallback plan the server answers under the failed plan's own attempt key is played, not taken for a loop`() = runTest {
        // The server keeps the delivery and so its attempt key; only the transport moved.
        val fallback = plan("s1", planId = "plan-r1", transport = MEDIA_TRANSPORT_REGULAR).copy(planAttemptKey = "v3:test:plan-s1")
        val harness = Harness(decisions(plan("s1")), replans = decisions(fallback))
        harness.ready()
        val screen = Screen(harness.manager).also(harness.manager::attachDirectRecoveryTarget)

        assertEquals(
            DirectReplanOutcome.OPENED,
            onDefault { harness.manager.replanForDirect(harness.opener.live.getValue("s1"), MEDIA_TRANSPORT_REGULAR, requireHttp11 = false) },
        )
        val remounted = assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<VideoSessionStartV3>>(screen.result!!.within()).data)
        assertEquals("plan-r1", remounted.plan.planId)
        assertEquals(MEDIA_TRANSPORT_REGULAR, remounted.plan.mediaTransport)
    }

    @Test
    fun `ordinary and seek recovery reject only a failed pair of delivery and transport`() = runTest {
        val directK = plan("s1", "k")
        val regularJ = plan("s1", "j", MEDIA_TRANSPORT_REGULAR)
        val regularK = directK.copy(planId = "fallback", mediaTransport = MEDIA_TRANSPORT_REGULAR)
        // Servers predating media_transport implicitly plan regular.
        val repeatJ = regularJ.copy(planId = "repeat", mediaTransport = null)
        for (seek in listOf(false, true)) {
            val harness = Harness(
                ArrayDeque(listOf(decision(directK, seek))),
                replans = ArrayDeque(listOf(regularJ, regularK, repeatJ).map { decision(it, seek) }),
            )
            harness.ready()
            suspend fun recover(): VideoSessionStartV3 {
                val answer = if (seek) {
                    harness.manager.recoverActiveVideoSessionAfterSeek(positionSeconds = 30.0, classification = "seek_failure")
                } else {
                    harness.manager.replanActiveVideoSession(
                        classification = "transport_stall", positionSeconds = 30.0, audioTrackIndex = null, subtitleTrackIndex = null,
                    )
                }
                return assertIs<ApiResult.Success<VideoSessionStartV3>>(answer).data
            }

            assertEquals("j", assertIs<VideoSessionStartV3.Ready>(recover()).plan.planId)
            assertEquals("fallback", assertIs<VideoSessionStartV3.Ready>(recover()).plan.planId)
            assertEquals("replan_loop_detected", assertIs<VideoSessionStartV3.Terminal>(recover()).reason)
            assertEquals(
                listOf(directK.planAttemptKey, regularJ.planAttemptKey),
                harness.replanBodies.last().getValue("attempted_plan_keys").jsonArray.map { it.jsonPrimitive.content },
            )
        }
    }

    @Test
    fun `a second replan action while one runs starts no second replan`() = runTest {
        val harness = Harness(decisions(plan("s1")))
        harness.ready()
        val screen = Screen(harness.manager).apply { starts = true }
        // A screen that took the recovery and has not sent it yet.
        val holding = object : DirectRecoveryTarget by screen {
            override suspend fun recoverForDirect(sessionId: String): Boolean {
                screen.recoveries += sessionId
                return true
            }
        }
        harness.manager.attachDirectRecoveryTarget(holding)
        val route = harness.opener.live.getValue("s1")
        val first = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).async {
            harness.manager.replanForDirect(route, MEDIA_TRANSPORT_REGULAR, requireHttp11 = false)
        }
        onDefault { while (screen.recoveries.isEmpty()) kotlinx.coroutines.delay(5) }

        assertEquals(DirectReplanOutcome.BUSY, harness.manager.replanForDirect(route, MEDIA_TRANSPORT_REGULAR, requireHttp11 = false))
        assertEquals(listOf("s1"), screen.recoveries)
        assertEquals(emptyList(), harness.replanBodies)
        first.cancel()
    }

    @Test
    fun `a replan action for a route no session plays is not kept`() = runTest {
        val harness = Harness(decisions(plan("s1")))
        harness.ready()
        val stranger = Route("plan-x", "T9", MEDIA_TRANSPORT_DIRECT, "gateway")
        assertEquals(DirectReplanOutcome.NOT_PLAYING, harness.manager.replanForDirect(stranger, MEDIA_TRANSPORT_REGULAR, false))
        assertEquals(emptyList(), harness.replanBodies)
    }

    private fun kotlinx.coroutines.test.TestScope.waitingReplan(harness: Harness, requireHttp11: Boolean = false) =
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).async {
            harness.manager.replanForDirect(harness.opener.live.getValue("s1"), MEDIA_TRANSPORT_REGULAR, requireHttp11)
        }

    @Test
    fun `a replan action the screen cannot start now waits, with no timeout, and the manager starts it once that work ends`() = runTest {
        val harness = Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1", transport = MEDIA_TRANSPORT_REGULAR)))
        harness.ready()
        // A recovery or a seek is in flight: the screen cannot start one.
        val screen = Screen(harness.manager).apply { starts = false }.also(harness.manager::attachDirectRecoveryTarget)
        val waiting = waitingReplan(harness)
        onDefault { while (screen.recoveries.isEmpty()) kotlinx.coroutines.delay(5) }
        onDefault { kotlinx.coroutines.delay(100) }
        assertFalse(waiting.isCompleted, "kept, not dismissed")
        assertEquals(emptyList(), harness.replanBodies)

        // The work ended: the manager starts the action's recovery, once.
        screen.starts = true
        harness.manager.directRecoveryMayStart()
        assertEquals(DirectReplanOutcome.OPENED, waiting.within())
        assertEquals(listOf("s1", "s1"), screen.recoveries)
        assertEquals(MEDIA_TRANSPORT_REGULAR, harness.replanBodies.single()["media_transport"]?.jsonPrimitive?.content)
        harness.manager.directRecoveryMayStart()
        onDefault { kotlinx.coroutines.delay(50) }
        assertEquals(2, screen.recoveries.size)
    }

    @Test
    fun `readiness during a declined offer is handed to the next offer once`() = runTest {
        val harness = Harness(decisions(plan("s1")), replans = decisions(plan("s1", "fallback", MEDIA_TRANSPORT_REGULAR)))
        harness.ready()
        val screen = Screen(harness.manager)
        val target = object : DirectRecoveryTarget by screen {
            var offers = 0
            override suspend fun recoverForDirect(sessionId: String): Boolean {
                if (++offers == 1) {
                    harness.manager.directRecoveryMayStart()
                    harness.manager.directRecoveryMayStart()
                    return false
                }
                return screen.recoverForDirect(sessionId)
            }
        }
        harness.manager.attachDirectRecoveryTarget(target)
        assertEquals(DirectReplanOutcome.OPENED, waitingReplan(harness).within())
        assertEquals(2, target.offers)
        assertEquals(listOf("s1"), screen.recoveries)
        assertEquals(1, harness.replanBodies.size)
    }

    @Test
    fun `a replan action with no screen waits until one attaches`() = runTest {
        val harness = Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1", transport = MEDIA_TRANSPORT_REGULAR)))
        harness.ready()
        val waiting = waitingReplan(harness)
        onDefault { kotlinx.coroutines.delay(100) }
        assertFalse(waiting.isCompleted)
        val screen = Screen(harness.manager)
        harness.manager.attachDirectRecoveryTarget(screen)
        assertEquals(DirectReplanOutcome.OPENED, waiting.within())
        assertEquals(listOf("s1"), screen.recoveries)
    }

    @Test
    fun `a failure recovery already running takes the waiting order and no second recovery starts`() = runTest {
        val harness = Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1", transport = MEDIA_TRANSPORT_REGULAR)))
        harness.ready()
        val screen = Screen(harness.manager).apply { starts = false }.also(harness.manager::attachDirectRecoveryTarget)
        val waiting = waitingReplan(harness)
        onDefault { while (screen.recoveries.isEmpty()) kotlinx.coroutines.delay(5) }
        // The screen's own failure recovery reaches the manager now.
        harness.manager.replanActiveVideoSession(
            classification = "transport_stall", positionSeconds = 10.0, audioTrackIndex = null, subtitleTrackIndex = null,
        )
        assertEquals(DirectReplanOutcome.OPENED, waiting.within())
        assertEquals(MEDIA_TRANSPORT_REGULAR, harness.replanBodies.single()["media_transport"]?.jsonPrimitive?.content)
        assertEquals(listOf("s1"), screen.recoveries)
    }

    @Test
    fun `only a failure recovery carries the order - a user's pick, the app's track change and a quality lowering do not`() = runTest {
        val others = listOf<Pair<String, org.siloserver.silo.domain.player.BufferingQualityReplan?>>(
            "audio_track_changed" to null,
            "subtitle_inventory_changed" to null,
            "quality_changed" to org.siloserver.silo.domain.player.BufferingQualityReplan("720p"),
        )
        for ((classification, quality) in others) {
            val harness = Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1")))
            harness.ready()
            val screen = Screen(harness.manager).apply { starts = false }.also(harness.manager::attachDirectRecoveryTarget)
            val waiting = waitingReplan(harness)
            onDefault { while (screen.recoveries.isEmpty()) kotlinx.coroutines.delay(5) }
            harness.manager.replanActiveVideoSession(
                classification = classification, positionSeconds = 10.0, audioTrackIndex = null, subtitleTrackIndex = null,
                bufferingQuality = quality,
            )
            // It sends the plan on screen's transport, not the order's.
            assertEquals(MEDIA_TRANSPORT_DIRECT, harness.replanBodies.single()["media_transport"]?.jsonPrimitive?.content, classification)
            waiting.cancel()
        }
        assertTrue(PlaybackSessionManager.carriesDirectReplanOrder("failure_recovery", userIntent = false))
        assertFalse(PlaybackSessionManager.carriesDirectReplanOrder("failure_recovery", userIntent = true))
        assertFalse(PlaybackSessionManager.carriesDirectReplanOrder("track_change", userIntent = false))
        assertFalse(PlaybackSessionManager.carriesDirectReplanOrder("quality_change", userIntent = false))
        assertFalse(PlaybackSessionManager.carriesDirectReplanOrder("seek_failure_recovery", userIntent = false))
    }

    @Test
    fun `a successor plan any replan opens in the failed route's place answers the order, and the manager starts no recovery after it`() = runTest {
        val harness = Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1", transport = MEDIA_TRANSPORT_REGULAR)))
        harness.ready()
        val screen = Screen(harness.manager).apply { starts = false }.also(harness.manager::attachDirectRecoveryTarget)
        val waiting = waitingReplan(harness)
        onDefault { while (screen.recoveries.isEmpty()) kotlinx.coroutines.delay(5) }

        // The app's own track change brings the successor: its open answers the bundle's action.
        harness.manager.replanActiveVideoSession(
            classification = "subtitle_inventory_changed", positionSeconds = 10.0, audioTrackIndex = null, subtitleTrackIndex = null,
        )
        assertEquals(DirectReplanOutcome.OPENED, waiting.within())
        assertEquals(listOf("plan-s1", "plan-r1"), harness.opener.opened)

        // The route that plays now is the bundle's own: no recovery is forced onto it when the screen's work ends.
        screen.starts = true
        harness.manager.directRecoveryMayStart()
        onDefault { kotlinx.coroutines.delay(100) }
        assertEquals(1, screen.recoveries.size)
        assertEquals(1, harness.replanBodies.size)
    }

    @Test
    fun `a recovery that carried the order and got no decision leaves the screen on its error until the session ends`() = runTest {
        val harness = Harness(decisions(plan("s1")))
        harness.replanRefusals.set(1)
        harness.ready()
        val screen = Screen(harness.manager).also(harness.manager::attachDirectRecoveryTarget)
        val waiting = waitingReplan(harness)
        onDefault { while (screen.result == null) kotlinx.coroutines.delay(5) }
        assertIs<ApiResult.Error>(screen.result!!.within())
        assertEquals(MEDIA_TRANSPORT_REGULAR, harness.replanBodies.single()["media_transport"]?.jsonPrimitive?.content)

        // The refused replan's outcome is uncertain, so the journal sends no other. The
        // manager offers the order again, and a screen on its error starts nothing.
        harness.manager.directRecoveryMayStart()
        onDefault { kotlinx.coroutines.delay(100) }
        assertTrue(screen.showsError)
        assertEquals(1, harness.replanBodies.size)
        assertFalse(waiting.isCompleted)

        // The screen's error path stops the session, which ends the order.
        harness.manager.stopSession("s1")
        assertEquals(DirectReplanOutcome.ENDED, waiting.within())
    }

    @Test
    fun `a screen that fails when asked has started nothing - the order waits`() = runTest {
        val harness = Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1", transport = MEDIA_TRANSPORT_REGULAR)))
        harness.ready()
        val screen = Screen(harness.manager).apply { throws = true }.also(harness.manager::attachDirectRecoveryTarget)
        val waiting = waitingReplan(harness)
        onDefault { while (screen.recoveries.isEmpty()) kotlinx.coroutines.delay(5) }
        onDefault { kotlinx.coroutines.delay(100) }
        assertFalse(waiting.isCompleted)

        screen.throws = false
        harness.manager.directRecoveryMayStart()
        assertEquals(DirectReplanOutcome.OPENED, waiting.within())
    }

    @Test
    fun `a waiting order ends with its session, whose route's close answered the action`() = runTest {
        val harness = Harness(decisions(plan("s1")))
        harness.ready()
        val screen = Screen(harness.manager).apply { starts = false }.also(harness.manager::attachDirectRecoveryTarget)
        val waiting = waitingReplan(harness)
        until { screen.recoveries.isNotEmpty() }
        harness.manager.stopSession("s1")
        assertEquals(DirectReplanOutcome.ENDED, waiting.within())
    }

    @Test
    fun `a waiting order is dropped when its caller, the action's client, goes away`() = runTest {
        val harness = Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1", transport = MEDIA_TRANSPORT_REGULAR)))
        harness.ready()
        val screen = Screen(harness.manager).apply { starts = false }.also(harness.manager::attachDirectRecoveryTarget)
        val waiting = waitingReplan(harness)
        onDefault { while (screen.recoveries.isEmpty()) kotlinx.coroutines.delay(5) }
        waiting.cancel()
        onDefault { waiting.join() }
        // A failure recovery after it sends the plan on screen's transport.
        harness.manager.replanActiveVideoSession(
            classification = "transport_stall", positionSeconds = 10.0, audioTrackIndex = null, subtitleTrackIndex = null,
        )
        assertEquals(MEDIA_TRANSPORT_DIRECT, harness.replanBodies.single()["media_transport"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a cancelled open drops the session's route only when its plan had gone live`() = runTest {
        // Cancelled before live: the playing route serves on, and its errors count again.
        Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1"))).run {
            ready()
            opener.cancelNext = CANCEL_BEFORE_LIVE
            kotlin.test.assertFailsWith<kotlinx.coroutines.CancellationException> { manager.commitStagedVideoReplan(stage()) }
            assertEquals("plan-s1", opener.live.getValue("s1").name)
            assertEquals(listOf("plan-s1"), opener.notReplacing)
            assertEquals(emptyList(), opener.closed)
            manager.stopSession("s1")
            assertEquals(listOf("plan-s1"), opener.closed)
        }
        // Cancelled after live: the bundle closed the route it replaced, so the session has none.
        Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1"))).run {
            ready()
            opener.cancelNext = CANCEL_AFTER_LIVE
            kotlin.test.assertFailsWith<LiveRouteCancellation> { manager.commitStagedVideoReplan(stage()) }
            assertEquals(emptyMap(), opener.live)
            assertEquals(listOf("plan-s1"), opener.closed)
            assertEquals(emptyList(), opener.retired)
            manager.stopSession("s1")
            assertEquals(listOf("plan-s1"), opener.closed)
        }
    }

    @Test
    fun `the re-opened plan is written by session and plan, so a copy the playback thread made meanwhile keeps the new URLs`() = runTest {
        val harness = Harness(decisions(plan("s1")))
        harness.ready()
        val route = harness.opener.live.getValue("s1")
        harness.opener.gate = kotlinx.coroutines.CompletableDeferred()
        val reopening = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).async { harness.manager.reopenForDirect(route) }
        onDefault { while (harness.opener.opened.size < 2) kotlinx.coroutines.delay(5) }
        // The playback thread copies the attempt with no lock while the open runs.
        assertTrue(harness.manager.recordTransportReopen())
        harness.opener.gate!!.complete(Unit)
        assertTrue(reopening.within())
        assertEquals(harness.opener.liveUrl("s1", path("s1")), harness.manager.activePlanForTest()!!.stream.url)
    }

    @Test
    fun `a re-open that comes back unavailable does not mark the old route replaced`() = runTest {
        val harness = Harness(decisions(plan("s1")))
        harness.ready()
        harness.opener.answers += { RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable") }
        assertFalse(harness.manager.reopenForDirect(harness.opener.live.getValue("s1")))
        assertEquals(listOf("plan-s1"), harness.opener.closed)
        assertEquals(emptyList(), harness.opener.retired)
        assertIs<VideoRouteReturn.Unavailable>(harness.manager.takeRouteChange("s1"))
    }

    @Test
    fun `a mount ends the grace of its own session's replaced routes only`() = runTest {
        DirectGatewayRoutes.clearForTest()
        try {
            val harness = Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1")))
            val ready = harness.ready()
            val old = DirectGatewayRoutes.register("old-s1", ready.plan.stream.url, sessionId = "s1") { true }
            val other = DirectGatewayRoutes.register("other", "http://127.0.0.1:41234/d/OTHER/api/v2/stream/s9", sessionId = "s9") { true }
            kotlin.test.assertNotNull(old); kotlin.test.assertNotNull(other)
            DirectGatewayRoutes.unregister("old-s1", replaced = true)
            DirectGatewayRoutes.unregister("other", replaced = true)
            // A stream that is not the active attempt's ends nothing.
            harness.manager.streamMounted("/api/v2/stream/unrelated")
            assertTrue(DirectGatewayRoutes.isRetired(ready.plan.stream.url))
            harness.manager.streamMounted(ready.plan.stream.url)
            assertFalse(DirectGatewayRoutes.isRetired(ready.plan.stream.url))
            assertTrue(DirectGatewayRoutes.isRetired("http://127.0.0.1:41234/d/OTHER/api/v2/stream/s9"))
        } finally {
            DirectGatewayRoutes.clearForTest()
        }
    }

    @Test
    fun `a Direct request the server answers with a regular plan reports no stored probe reading`() = runTest {
        suspend fun Harness.summaryEstimate(planId: String): String? {
            manager.emitPlanSummary(
                org.siloserver.silo.domain.player.BufferingPlanSummary(
                    planId = planId, playedMs = 60_000, stallCount = 0, stallTotalMs = 0, stallLongestMs = 0, deliveredKbps = null,
                    mode = org.siloserver.silo.domain.player.BufferingQualityMode.ALWAYS,
                    action = org.siloserver.silo.domain.player.BufferingAction.NONE,
                ),
            )
            val event = onDefault {
                kotlinx.coroutines.withTimeout(5_000) {
                    while (routeEvents.snapshot().none { it["event"]?.jsonPrimitive?.content == "plan_summary" }) kotlinx.coroutines.delay(10)
                    routeEvents.snapshot().first { it["event"]?.jsonPrimitive?.content == "plan_summary" }
                }
            }
            return event["diagnostics"]?.jsonObject?.get("bandwidth_estimate_kbps")?.jsonPrimitive?.content
        }
        // A server that cannot serve the direct request over a confirmed path answers regular.
        val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR))).apply { probeEstimate = 25_000 }
        harness.opener.answers += { app(it) }
        harness.ready()
        assertEquals("direct", harness.startBodies.single()["media_transport"]?.jsonPrimitive?.content)
        assertEquals(null, harness.startBodies.single()["bandwidth_estimate_kbps"])
        assertEquals(null, harness.summaryEstimate("plan-s1"))
    }

    @Test
    fun `a Direct start on a server without buffering_quality_v1 sends no probe reading`() = runTest {
        // The harness's server lists no buffering_quality_v1: its gate drops the estimate's source.
        val harness = Harness(decisions(plan("s1"))).apply { probeEstimate = 25_000 }
        harness.ready()
        val body = harness.startBodies.single()
        assertEquals("direct", body["media_transport"]?.jsonPrimitive?.content)
        assertEquals(null, body["bandwidth_estimate_kbps"])
        assertEquals(null, body["bandwidth_estimate_source"])
    }

    @Test
    fun `require_http11 from the action or the route pins the session's media to HTTP 1_1`() = runTest {
        // From the action.
        Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1", transport = MEDIA_TRANSPORT_REGULAR))).run {
            val ready = ready()
            assertEquals(false, manager.requiresHttp11(ready.plan.stream.url))
            val screen = Screen(manager).also(manager::attachDirectRecoveryTarget)
            onDefault { manager.replanForDirect(opener.live.getValue("s1"), MEDIA_TRANSPORT_REGULAR, requireHttp11 = true) }
            val remounted = assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<VideoSessionStartV3>>(screen.result!!.within()).data)
            assertEquals(true, manager.requiresHttp11(remounted.plan.stream.url))
            // Only the session's own stream.
            assertEquals(false, manager.requiresHttp11("/api/v2/stream/another"))
        }
        // From the opened route.
        Harness(decisions(plan("s1"))).run {
            opener.requireHttp11 = true
            val ready = ready()
            assertEquals(true, manager.requiresHttp11(ready.plan.stream.url))
        }
    }

    @Test
    fun `a reopened route can require HTTP 1_1 for the rest of the attempt even on the same app URL`() = runTest {
        val harness = Harness(
            decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)),
            replans = decisions(plan("s1", "next", MEDIA_TRANSPORT_REGULAR)),
        )
        harness.opener.answers += { app(it) }
        val url = harness.ready().plan.stream.url
        assertFalse(harness.manager.requiresHttp11(url))
        val staged = harness.stage()
        for (requireHttp11 in listOf(true, false)) {
            harness.opener.requireHttp11 = requireHttp11
            harness.opener.answers += { app(it) }
            assertTrue(harness.manager.reopenForDirect(harness.opener.live.getValue("s1")))
            assertEquals(url, assertIs<VideoRouteReturn.Reopened>(harness.manager.takeRouteChange("s1")).plan.stream.url)
            assertTrue(harness.manager.requiresHttp11(url))
        }
        // This plan was staged before the pin and committed after it.
        harness.opener.answers += { app(it) }
        val committed = assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(harness.manager.commitStagedVideoReplan(staged))
        assertTrue(harness.manager.requiresHttp11(committed.data.plan.stream.url))
    }

    @Test
    fun `stop_direct_only with no screen still stops the session and closes its route`() = runTest {
        val harness = Harness(decisions(plan("s1")))
        harness.ready()
        assertEquals(true, harness.manager.stopForDirect(harness.opener.live.getValue("s1")))
        assertEquals(listOf("s1"), harness.stopped)
        assertEquals(listOf("plan-s1"), harness.opener.closed)

        val other = Harness(decisions(plan("s2")))
        other.ready()
        val screen = Screen(other.manager).also(other.manager::attachDirectRecoveryTarget)
        assertEquals(true, other.manager.stopForDirect(other.opener.live.getValue("s2")))
        assertEquals(listOf("s2"), screen.stops)
        assertEquals(emptyList(), screen.restarts, "the action's stop is never a restart")
    }

    // The server's Direct answers

    @Test
    fun `a start answered replacement_required starts a new attempt once`() = runTest {
        val harness = Harness(ArrayDeque(listOf(terminal("replacement_required", retryable = true), decision(plan("s1")))))
        harness.ready()
        assertEquals(2, harness.startBodies.size)
        val attempts = harness.startBodies.map { it["playback_attempt_id"]?.jsonPrimitive?.content }
        assertEquals(2, attempts.toSet().size)

        // Answered again: no third start, the terminal goes to the screen.
        val again = Harness(ArrayDeque(listOf(terminal("replacement_required", true), terminal("replacement_required", true))))
        val result = assertIs<VideoSessionStartV3.Terminal>(assertIs<ApiResult.Success<VideoSessionStartV3>>(again.start()).data)
        assertEquals("replacement_required", result.reason)
        assertEquals(2, again.startBodies.size)
    }

    @Test
    fun `replacement_required stops an allocated session before retrying and retains a failed stop`() = runTest {
        val replaced = terminal("replacement_required", retryable = true).copy(sessionId = "old")
        val harness = Harness(ArrayDeque(listOf(replaced, decision(plan("s1")))))
        val releaseStop = kotlinx.coroutines.CompletableDeferred<Unit>()
        harness.stopGate = releaseStop
        val starting = async(kotlinx.coroutines.Dispatchers.Default) { harness.ready() }
        try {
            until { harness.stopped.isNotEmpty() || starting.isCompleted }
            assertEquals(listOf("old"), harness.stopped)
            assertEquals(1, harness.startBodies.size)
        } finally {
            releaseStop.complete(Unit)
        }
        assertEquals("s1", starting.within().session.sessionId)
        assertEquals(emptySet(), harness.manager.orphanedSessionIdsForTest())

        val refused = Harness(ArrayDeque(listOf(replaced, decision(plan("s2")))))
        refused.refuseStops = true
        assertEquals("s2", refused.ready().session.sessionId)
        assertEquals(setOf("old"), refused.manager.orphanedSessionIdsForTest())
    }

    @Test
    fun `a start answered the final routing_policy_unsatisfied ends with no retry`() = runTest {
        val harness = Harness(ArrayDeque(listOf(terminal("routing_policy_unsatisfied", retryable = false))))
        val result = assertIs<VideoSessionStartV3.Terminal>(assertIs<ApiResult.Success<VideoSessionStartV3>>(harness.start()).data)
        assertEquals("routing_policy_unsatisfied", result.reason)
        assertEquals(false, result.retryable)
        assertEquals(1, harness.startBodies.size)
    }

    // Contract v1 step 6: a Direct session's reports carry no stored regular probe reading.

    @Test
    fun `a Direct session's plan summary carries no stored probe reading and a regular one's does`() = runTest {
        suspend fun Harness.summaryEstimate(planId: String): String? {
            manager.emitPlanSummary(
                org.siloserver.silo.domain.player.BufferingPlanSummary(
                    planId = planId, playedMs = 60_000, stallCount = 0, stallTotalMs = 0, stallLongestMs = 0, deliveredKbps = null,
                    mode = org.siloserver.silo.domain.player.BufferingQualityMode.ALWAYS,
                    action = org.siloserver.silo.domain.player.BufferingAction.NONE,
                ),
            )
            val event = onDefault {
                kotlinx.coroutines.withTimeout(5_000) {
                    while (routeEvents.snapshot().none { it["event"]?.jsonPrimitive?.content == "plan_summary" }) kotlinx.coroutines.delay(10)
                    routeEvents.snapshot().first { it["event"]?.jsonPrimitive?.content == "plan_summary" }
                }
            }
            return event["diagnostics"]?.jsonObject?.get("bandwidth_estimate_kbps")?.jsonPrimitive?.content
        }

        val direct = Harness(decisions(plan("s1"))).apply { probeEstimate = 25_000 }
        direct.ready()
        assertEquals(null, direct.startBodies.single()["bandwidth_estimate_kbps"])
        assertEquals(null, direct.summaryEstimate("plan-s1"))

        val regular = Harness(decisions(plan("s2", transport = MEDIA_TRANSPORT_REGULAR)), advice = MediaTransportAdvice.NotEligible)
            .apply { probeEstimate = 25_000 }
        regular.ready()
        assertEquals("25000", regular.summaryEstimate("plan-s2"))
    }

    // Review fixes to the route table and the open (D, E, G, I)

    @Test
    fun `a Direct-only device answers direct_unavailable for every kind of open failure, and never regular`() = runTest {
        val failures = listOf(
            RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable"),
            RouteOpening.Failed(notRunnable = false, reason = "no_coordinator"),
            RouteOpening.Failed(notRunnable = false, reason = "no_bearer"),
            RouteOpening.Failed(notRunnable = false, reason = "unreadable_route"),
        )
        for (failure in failures) {
            val harness = Harness(decisions(plan("s1"), plan("s2", transport = MEDIA_TRANSPORT_REGULAR)))
            harness.opener.directOnly = true
            harness.opener.answers += { failure }
            val refused = assertIs<ApiResult.Error>(harness.start(), failure.reason)
            assertEquals(org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR, refused.error, failure.reason)
            assertEquals(1, harness.startBodies.size, failure.reason)
            assertEquals(listOf("plan-s1"), harness.opener.dismissed, failure.reason)
        }
        // The same failure on an automatic device goes once more over regular.
        val automatic = Harness(decisions(plan("s1"), plan("s2", transport = MEDIA_TRANSPORT_REGULAR)))
        automatic.opener.answers += { failures[2] }
        automatic.ready()
        assertEquals(2, automatic.startBodies.size)
        assertEquals(listOf("plan-s1"), automatic.opener.dismissed)
    }

    @Test
    fun `a start whose first plan needs a replan follows the same rule when that replan's plan cannot open`() = runTest {
        fun needsReplan() = plan("s1").copy(runtimeCorrections = listOf("future_runtime_fix"))
        // Automatic: the replan goes once more over regular.
        val automatic = Harness(
            ArrayDeque(listOf(decision(needsReplan()))),
            replans = decisions(plan("s1", planId = "plan-r1"), plan("s1", planId = "plan-r2", transport = MEDIA_TRANSPORT_REGULAR)),
        )
        automatic.opener.answers += { RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable") }
        val ready = assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<VideoSessionStartV3>>(automatic.start()).data)
        assertEquals("plan-r2", ready.plan.planId)
        assertEquals(listOf(MEDIA_TRANSPORT_DIRECT, MEDIA_TRANSPORT_REGULAR), automatic.replanBodies.map { it["media_transport"]?.jsonPrimitive?.content })

        // Direct-only: direct_unavailable, and the translated text, never a null network message.
        val directOnly = Harness(ArrayDeque(listOf(decision(needsReplan()))), replans = decisions(plan("s1", planId = "plan-r1")))
        directOnly.opener.directOnly = true
        directOnly.opener.answers += { RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable") }
        val refused = assertIs<ApiResult.Error>(directOnly.start())
        assertEquals(org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR, refused.error)
        assertEquals(org.siloserver.silo.common.player.video.SERVER_TERMINAL_FALLBACK_MESSAGE, refused.message)
        assertEquals(1, directOnly.replanBodies.size)
    }

    @Test
    fun `an open marks the route it replaces first, and one that lost it leaves the session no live route`() = runTest {
        // A refusal before going live: the old route serves on, and counts again.
        Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1"))).run {
            ready()
            opener.directOnly = true
            opener.answers += { RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable") }
            manager.commitStagedVideoReplan(stage())
            assertEquals(listOf("plan-s1"), opener.replacing)
            assertEquals(listOf("plan-s1"), opener.notReplacing)
            assertEquals("plan-s1", opener.live.getValue("s1").name)
        }
        // Its client closed during the open: the old route is gone, closed unreplaced.
        Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1"))).run {
            ready()
            opener.directOnly = true
            opener.answers += { RouteOpening.Failed(notRunnable = false, reason = "closed", routeLost = true) }
            manager.commitStagedVideoReplan(stage())
            assertEquals(listOf("plan-s1"), opener.replacing)
            assertEquals(listOf("plan-s1"), opener.closed)
            assertEquals(emptyList(), opener.retired)
            assertEquals(emptyMap(), opener.live)
            // A later stop has no route left to close.
            manager.stopSession("s1")
            assertEquals(listOf("plan-s1"), opener.closed)
        }
    }

    @Test
    fun `a seek recovery whose plan cannot open is recovered once more over regular, at the position asked`() = runTest {
        val harness = Harness(
            ArrayDeque(listOf(decision(plan("s1"), seek = true))),
            replans = ArrayDeque(
                listOf(
                    decision(plan("s1", planId = "plan-r1"), seek = true),
                    decision(plan("s1", planId = "plan-r2", transport = MEDIA_TRANSPORT_REGULAR), seek = true),
                ),
            ),
        )
        harness.ready()
        harness.opener.answers += { RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable") }
        harness.opener.answers += { app(it) }
        val recovered = harness.manager.recoverActiveVideoSessionAfterSeek(positionSeconds = 30.0, classification = "seek_reanchor_failed")
        assertEquals("plan-r2", assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<VideoSessionStartV3>>(recovered).data).plan.planId)
        assertEquals(listOf("plan-r1"), harness.opener.dismissed)
        assertEquals(listOf(MEDIA_TRANSPORT_DIRECT, MEDIA_TRANSPORT_REGULAR), harness.replanBodies.map { it["media_transport"]?.jsonPrimitive?.content })
        assertEquals(listOf("30.0", "30.0"), harness.replanBodies.map { it["position_seconds"]?.jsonPrimitive?.content })
        assertEquals(emptyList(), harness.stopped)
    }

    @Test
    fun `a seek re-anchor whose plan cannot open falls back to the seek's failure recovery over regular`() = runTest {
        val harness = Harness(
            ArrayDeque(listOf(decision(plan("s1"), seek = true))),
            replans = ArrayDeque(
                listOf(
                    decision(plan("s1"), seek = true),
                    decision(plan("s1", planId = "plan-r2", transport = MEDIA_TRANSPORT_REGULAR), seek = true),
                ),
            ),
        )
        harness.ready()
        harness.opener.answers += { RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable") }
        harness.opener.answers += { app(it) }
        val landed = harness.manager.reanchorActiveVideoSession(positionSeconds = 45.0)
        assertEquals("plan-r2", assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<VideoSessionStartV3>>(landed).data).plan.planId)
        assertEquals(listOf("seek_reanchor", "seek_failure_recovery"), harness.replanBodies.map { it["operation"]?.jsonPrimitive?.content })
        assertEquals(MEDIA_TRANSPORT_REGULAR, harness.replanBodies.last()["media_transport"]?.jsonPrimitive?.content)
        assertEquals("45.0", harness.replanBodies.last()["position_seconds"]?.jsonPrimitive?.content)

        // Direct-only: direct_unavailable, and no fallback is sent.
        val directOnly = Harness(
            ArrayDeque(listOf(decision(plan("s1"), seek = true))),
            replans = ArrayDeque(listOf(decision(plan("s1"), seek = true))),
        )
        directOnly.ready()
        directOnly.opener.directOnly = true
        directOnly.opener.answers += { RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable") }
        val refused = assertIs<ApiResult.Error>(directOnly.manager.reanchorActiveVideoSession(positionSeconds = 45.0))
        assertEquals(org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR, refused.error)
        assertEquals(1, directOnly.replanBodies.size)
    }

    /** A Local route for the harness's saved address, and one for another server's. */
    private val coveringRoute = org.siloserver.silo.network.localroute.LocalRoute(
        serverId = "server-1",
        savedOrigin = checkNotNull(org.siloserver.silo.network.httpOrigin("https://example.invalid")),
        localOrigin = org.siloserver.silo.network.HttpOrigin("https", "192.168.1.10", 443),
        generation = 1,
    )
    private val otherRoute = coveringRoute.copy(savedOrigin = checkNotNull(org.siloserver.silo.network.httpOrigin("https://other.invalid")))

    /**
     * Contract v1 step 7 item 5 on each path that adopts a plan: on a
     * Direct-only device a regular plan the server answered to a Direct
     * attempt plays only on the active Local route, else it is never opened
     * and the call answers direct_unavailable.
     */
    private suspend fun regularPlanOnDirectOnly(
        route: org.siloserver.silo.network.localroute.LocalRoute?,
        path: AdoptionPath,
    ): Pair<Harness, ApiResult<*>> {
        val harness = Harness(
            ArrayDeque(listOf(decision(plan("s1"), seek = true))),
            replans = ArrayDeque(listOf(decision(plan("s1", planId = path.planId, transport = MEDIA_TRANSPORT_REGULAR), seek = true))),
        )
        harness.ready()
        harness.opener.directOnly = true
        harness.localRoute = route
        harness.opener.answers += { app(it) }
        return harness to path.adopt(harness)
    }

    /** One way a plan is adopted after the start; a re-anchor keeps the plan ID, only moving its transport. */
    private class AdoptionPath(val name: String, val planId: String, val adopt: suspend Harness.() -> ApiResult<*>)

    private val adoptionPaths = listOf(
        AdoptionPath("replan", "plan-r1") { manager.commitStagedVideoReplan(stage()) },
        AdoptionPath("seek re-anchor", "plan-s1") { manager.reanchorActiveVideoSession(positionSeconds = 45.0) },
        AdoptionPath("seek recovery", "plan-r1") {
            manager.recoverActiveVideoSessionAfterSeek(positionSeconds = 30.0, classification = "seek_reanchor_failed")
        },
    )

    @Test
    fun `a Direct-only device refuses a regular plan off its Local route on every adoption path`() = runTest {
        // The start.
        for (route in listOf(null, otherRoute)) {
            val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)))
            harness.opener.directOnly = true
            harness.localRoute = route
            val refused = assertIs<ApiResult.Error>(harness.start(), "$route")
            assertEquals(org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR, refused.error)
            assertEquals(emptyList(), harness.opener.opened, "never opened")
            assertEquals(listOf("s1"), harness.stopped, "its session stopped")
            assertEquals(1, harness.startBodies.size, "no second start over regular")
        }
        // The replan and both seeks: refused before opening; the Direct route playing now stays live.
        for (path in adoptionPaths) {
            val name = path.name
            for (route in listOf(null, otherRoute)) {
                val (harness, result) = regularPlanOnDirectOnly(route, path)
                assertEquals(org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR, assertIs<ApiResult.Error>(result, name).error, name)
                assertEquals(listOf("plan-s1"), harness.opener.opened, name)
                assertEquals("plan-s1", harness.opener.live.getValue("s1").name, name)
                assertEquals(1, harness.replanBodies.size, "$name sends nothing more")
            }
        }
    }

    @Test
    fun `a Direct-only device plays a regular plan its Local route covers on every adoption path`() = runTest {
        val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)))
        harness.opener.directOnly = true
        harness.localRoute = coveringRoute
        harness.opener.answers += { app(it) }
        assertEquals("plan-s1", harness.ready().plan.planId)
        for (path in adoptionPaths) {
            val (adopted, result) = regularPlanOnDirectOnly(coveringRoute, path)
            val ready = assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<*>>(result, path.name).data, path.name)
            assertEquals(path.planId, ready.plan.planId, path.name)
            assertEquals(MEDIA_TRANSPORT_REGULAR, ready.plan.mediaTransport, path.name)
            assertEquals(listOf("plan-s1", path.planId), adopted.opener.opened, path.name)
        }
    }

    @Test
    fun `the Direct-only rule refuses only a non-Direct plan whose attempt asked Silo Direct, off the Local route`() {
        val scope = AuthScopeSnapshot("server-1", "profile-1", "https://example.invalid", "proof")
        val asked = org.siloserver.silo.model.playback.DirectPlanSource("{}", Binding, scope, MEDIA_TRANSPORT_DIRECT)
        val regular = plan("s1", transport = MEDIA_TRANSPORT_REGULAR)
        assertTrue(directOnlyRefuses(true, regular.copy(directSource = asked), null))
        assertTrue(directOnlyRefuses(true, regular.copy(directSource = asked, mediaTransport = null), otherRoute))
        assertFalse(directOnlyRefuses(true, regular.copy(directSource = asked), coveringRoute))
        assertFalse(directOnlyRefuses(true, plan("s1").copy(directSource = asked), null), "a Direct plan")
        assertFalse(directOnlyRefuses(false, regular.copy(directSource = asked), null), "an automatic device")
        assertFalse(directOnlyRefuses(true, regular, null), "an attempt that never asked")
        // An absolute URL on another origin, or off /api/, is not the route's.
        assertTrue(directOnlyRefuses(true, regular.copy(directSource = asked, stream = regular.stream.copy(url = "https://cdn.invalid/api/v2/x.m3u8")), coveringRoute))
        assertTrue(directOnlyRefuses(true, regular.copy(directSource = asked, stream = regular.stream.copy(url = "/stream/v3/x.m3u8")), coveringRoute))
    }

    @Test
    fun `an automatic device and an attempt that never asked Silo Direct play a regular plan anywhere`() = runTest {
        // Automatic: no Local route needed.
        val automatic = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)))
        automatic.opener.answers += { app(it) }
        automatic.ready()
        // Direct-only, but the attempt never reached Silo Direct (no header-authenticated media, as Cast).
        val unasked = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), advice = MediaTransportAdvice.NotEligible)
        unasked.opener.directOnly = true
        val plan = unasked.ready(headerAuthenticatedMedia = false).plan
        kotlin.test.assertNull(plan.localOnlyScope)
        kotlin.test.assertNull(plan.unansweredScope)
        assertEquals(emptyList(), unasked.opener.opened)
    }

    @Test
    fun `a subtitle inventory change is not the user's and sends the plan on screen's transport`() {
        assertEquals(false, PlaybackSessionManager.isUserIntentReplan("subtitle_inventory_changed", null))
        assertEquals(true, PlaybackSessionManager.isUserIntentReplan("subtitle_track_changed", null))
    }

    @Test
    fun `a subtitle pick the server answers on the same URL is never adopted in place once its plan goes through the gateway`() = runTest {
        fun original(planId: String, transport: String) = plan("s1", planId = planId, transport = transport).copy(
            delivery = PlaybackDelivery.ORIGINAL_HTTP,
            stream = PlaybackStreamV3(url = "/api/v2/stream/s1", protocol = PlaybackStreamProtocol.HTTP_PROGRESSIVE, container = "mkv"),
        )
        val harness = Harness(
            decisions(original("plan-s1", MEDIA_TRANSPORT_REGULAR)),
            replans = decisions(original("plan-r1", MEDIA_TRANSPORT_DIRECT), original("plan-r2", MEDIA_TRANSPORT_DIRECT)),
        )
        // The first plan plays on the app's own stack, as the server sent it.
        harness.opener.answers += { app(it) }
        harness.ready()
        // A fix the player made to the plan that plays; one adopted in place would carry it on.
        harness.manager.trySingleLocalPcmRetry("audio/eac3", 6)
        val staged = harness.stage(classification = "subtitle_track_changed")
        assertEquals(true, staged.candidate.inPlace, "the candidate matches what plays")
        val committed = assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(harness.manager.commitStagedVideoReplan(staged)).data
        // Its open gave it new URLs: it remounts.
        assertEquals(false, committed.inPlace)
        assertEquals("http://127.0.0.1:41234/d/T2/api/v2/stream/s1", committed.plan.stream.url)
        // Remounted, so the old plan's fixes went with it.
        harness.stage()
        assertEquals(JsonArray(emptyList()), harness.replanBodies.last()["local_mutations"] ?: JsonArray(emptyList()))
    }

    // The four fallback races (contract v1 step 7 items 8 and 9, step 8)

    /** Waits until [condition] holds, failing rather than hanging when it never does. */
    private suspend fun until(condition: () -> Boolean) =
        onDefault { kotlinx.coroutines.withTimeout(10_000) { while (!condition()) kotlinx.coroutines.delay(5) } }

    @Test
    fun `each re-open leaves the session's route, the plan the manager holds and the URLs the player mounts on the newest open`() = runTest {
        val harness = Harness(decisions(plan("s1")))
        harness.ready()
        var route: PlaybackRoute = harness.opener.live.getValue("s1")
        for (token in listOf("T2", "T3")) {
            val replaced = route
            assertTrue(harness.manager.reopenForDirect(replaced))
            route = harness.opener.live.getValue("s1")
            val url = "http://127.0.0.1:41234/d/$token${path("s1")}"
            assertEquals(url, harness.opener.liveUrl("s1", path("s1")))
            // The table: the new open is the session's route, and the one it replaced is no longer.
            assertTrue(harness.manager.isPlaying(route))
            assertFalse(harness.manager.isPlaying(replaced))
            // The plan the manager holds, and the URLs the player mounts.
            assertEquals(url, harness.manager.activePlanForTest()!!.stream.url)
            val change = assertIs<VideoRouteReturn.Reopened>(harness.manager.takeRouteChange("s1"))
            assertEquals(url, change.plan.stream.url)
            assertEquals(url, change.session.streamUrl)
        }
        assertEquals(listOf("plan-s1", "plan-s1"), harness.opener.retired)

        // A plan that cannot be opened again: no route of the session stays registered, and the player recovers.
        harness.opener.answers += { RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable") }
        assertFalse(harness.manager.reopenForDirect(route))
        assertFalse(harness.manager.isPlaying(route))
        assertEquals(emptyMap(), harness.opener.live)
        assertIs<VideoRouteReturn.Unavailable>(harness.manager.takeRouteChange("s1"))
        harness.manager.stopSession("s1")
        assertEquals(3, harness.opener.closed.size)
    }

    @Test
    fun `a re-open after a rollback's return to its plan replaces the route the rollback registered`() = runTest {
        val harness = Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1")))
        harness.ready()
        assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(harness.manager.commitStagedVideoReplan(harness.stage(), deferPublication = true))
        assertTrue(harness.manager.rollbackUnpublishedVideoSession("s1"))
        assertIs<VideoRouteReturn.Reopened>(harness.manager.takeRouteChange("s1"))
        val returned = harness.opener.live.getValue("s1")
        assertTrue(harness.manager.isPlaying(returned))

        assertTrue(harness.manager.reopenForDirect(returned))
        val url = harness.opener.liveUrl("s1", path("s1"))
        assertEquals("http://127.0.0.1:41234/d/T4${path("s1")}", url)
        assertFalse(harness.manager.isPlaying(returned))
        assertTrue(harness.manager.isPlaying(harness.opener.live.getValue("s1")))
        assertEquals(url, harness.manager.activePlanForTest()!!.stream.url)
        assertEquals(url, assertIs<VideoRouteReturn.Reopened>(harness.manager.takeRouteChange("s1")).plan.stream.url)
    }

    @Test
    fun `a re-open whose caller goes away while the plan opens still leaves the session on its new route`() = runTest {
        val harness = Harness(decisions(plan("s1")))
        harness.ready()
        val route = harness.opener.live.getValue("s1")
        harness.opener.gate = kotlinx.coroutines.CompletableDeferred()
        val reopening = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch { harness.manager.reopenForDirect(route) }
        until { harness.opener.opened.size == 2 }
        // The action's client went away: its handler is cancelled mid-open.
        reopening.cancel()
        harness.opener.gate!!.complete(Unit)
        onDefault { reopening.join() }

        val live = harness.opener.live.getValue("s1")
        assertTrue(harness.manager.isPlaying(live), "the open that went live is the session's route")
        assertEquals(harness.opener.liveUrl("s1", path("s1")), harness.manager.activePlanForTest()!!.stream.url)
        assertIs<VideoRouteReturn.Reopened>(harness.manager.takeRouteChange("s1"))
        assertEquals(listOf("plan-s1"), harness.opener.closed)
        harness.manager.stopSession("s1")
        assertEquals(emptyMap(), harness.opener.live)
        assertEquals(2, harness.opener.closed.size)
    }

    @Test
    fun `a re-open in the failed route's place answers its order, and the manager starts no recovery after it`() = runTest {
        val harness = Harness(decisions(plan("s1")))
        harness.ready()
        val screen = Screen(harness.manager).apply { starts = false }.also(harness.manager::attachDirectRecoveryTarget)
        val failed = harness.opener.live.getValue("s1")
        val waiting = waitingReplan(harness)
        until { screen.recoveries.isNotEmpty() }

        assertTrue(harness.manager.reopenForDirect(failed))
        assertEquals(DirectReplanOutcome.OPENED, waiting.within())

        // The screen's work ends: the session plays the bundle's new route, and nothing is replanned onto it.
        screen.starts = true
        harness.manager.directRecoveryMayStart()
        onDefault { kotlinx.coroutines.delay(100) }
        assertEquals(1, screen.recoveries.size)
        assertEquals(emptyList(), harness.replanBodies)
    }

    @Test
    fun `a seek's successor plan answers the order, by re-anchor and by seek recovery`() = runTest {
        for (recovery in listOf(false, true)) {
            // A re-anchor keeps the plan; its open still gives the session a new route. A seek recovery brings another plan.
            val successor = if (recovery) "plan-r1" else "plan-s1"
            val harness = Harness(
                ArrayDeque(listOf(decision(plan("s1"), seek = true))),
                replans = ArrayDeque(listOf(decision(plan("s1", planId = successor), seek = true))),
            )
            assertFalse(harness.manager.requiresHttp11(harness.ready().plan.stream.url))
            harness.opener.requireHttp11 = true
            val screen = Screen(harness.manager).apply { starts = false }.also(harness.manager::attachDirectRecoveryTarget)
            val waiting = waitingReplan(harness)
            until { screen.recoveries.isNotEmpty() }

            val landed = if (recovery) {
                harness.manager.recoverActiveVideoSessionAfterSeek(positionSeconds = 30.0, classification = "seek_reanchor_failed")
            } else {
                harness.manager.reanchorActiveVideoSession(positionSeconds = 30.0)
            }
            val ready = assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<VideoSessionStartV3>>(landed, "$landed").data)
            assertEquals(successor, ready.plan.planId)
            assertTrue(harness.manager.requiresHttp11(ready.plan.stream.url), "recovery=$recovery")
            assertEquals(listOf("plan-s1", successor), harness.opener.opened)
            assertEquals(DirectReplanOutcome.OPENED, waiting.within(), "recovery=$recovery")

            screen.starts = true
            harness.manager.directRecoveryMayStart()
            onDefault { kotlinx.coroutines.delay(100) }
            assertEquals(1, screen.recoveries.size, "recovery=$recovery")
            assertEquals(1, harness.replanBodies.size, "recovery=$recovery")
        }
    }

    @Test
    fun `a replan that carried the order and ended with no decision gives the order back, and its recovery surfaces the screen's error`() = runTest {
        val harness = Harness(decisions(plan("s1")))
        harness.ready()
        // The screen's seek is in flight: the order waits.
        val screen = Screen(harness.manager).apply { starts = false }.also(harness.manager::attachDirectRecoveryTarget)
        val waiting = waitingReplan(harness)
        until { screen.recoveries.isNotEmpty() }

        // The seek ends, and the screen's queued subtitle retry runs first: a failure recovery, so it
        // carries the order. The server refuses it with no decision, which the screen only notes.
        screen.starts = true
        harness.replanRefusals.set(1)
        assertIs<ApiResult.Error>(
            harness.manager.replanActiveVideoSession(
                classification = org.siloserver.silo.model.playback.SUBTITLE_EMBEDDED_FAILED_CLASSIFICATION,
                positionSeconds = 10.0, audioTrackIndex = null, subtitleTrackIndex = null,
            ),
        )
        assertEquals(MEDIA_TRANSPORT_REGULAR, harness.replanBodies.single()["media_transport"]?.jsonPrimitive?.content)

        // The order's own recovery starts. The journal holds the refused replan's outcome as
        // uncertain and sends nothing, so the screen shows its ordinary playback error.
        until { screen.result != null }
        assertEquals("replan_pending", assertIs<ApiResult.Error>(screen.result!!.within()).error)
        until { screen.showsError }
        assertEquals(1, harness.replanBodies.size)
        assertFalse(waiting.isCompleted)
        harness.manager.stopSession("s1")
        assertEquals(DirectReplanOutcome.ENDED, waiting.within())
    }

    @Test
    fun `a replan of the screen's refused while an order waits ends with the order's recovery and the screen's error`() = runTest {
        // None carries the order: a buffering lowering, the viewer's audio pick and a staged subtitle pick.
        val replans = mapOf<String, suspend (PlaybackSessionManager) -> ApiResult<*>>(
            "buffering" to {
                it.replanActiveVideoSession(
                    classification = "quality_changed", positionSeconds = 10.0, audioTrackIndex = null, subtitleTrackIndex = null,
                    bufferingQuality = org.siloserver.silo.domain.player.BufferingQualityReplan("720p"),
                )
            },
            "audio" to {
                it.replanActiveVideoSession(classification = "audio_track_changed", positionSeconds = 10.0, audioTrackIndex = 2, subtitleTrackIndex = null)
            },
            "staged subtitle" to {
                it.stageActiveVideoSessionReplan(classification = "subtitle_track_changed", positionSeconds = 10.0, audioTrackIndex = null, subtitleTrackIndex = 3)
            },
        )
        for ((name, replan) in replans) {
            val harness = Harness(decisions(plan("s1")))
            harness.ready()
            val screen = Screen(harness.manager).apply { starts = false }.also(harness.manager::attachDirectRecoveryTarget)
            val waiting = waitingReplan(harness)
            until { screen.recoveries.isNotEmpty() }

            harness.replanRefusals.set(1)
            assertIs<ApiResult.Error>(replan(harness.manager), name)
            assertFalse(waiting.isCompleted, name)

            // That work ended: the order's recovery cannot be sent, and the screen shows its error.
            screen.starts = true
            harness.manager.directRecoveryMayStart()
            until { screen.showsError }
            assertEquals("replan_pending", assertIs<ApiResult.Error>(screen.result!!.within()).error, name)
            assertEquals(1, harness.replanBodies.size, name)
            harness.manager.stopSession("s1")
            assertEquals(DirectReplanOutcome.ENDED, waiting.within(), name)
        }
    }

    @Test
    fun `a quiet replan cancelled with no reply while an order waits is settled first, and the order's recovery opens the successor`() = runTest {
        val harness = Harness(
            decisions(plan("s1")),
            replans = decisions(plan("s1", planId = "plan-r1"), plan("s1", planId = "plan-r2", transport = MEDIA_TRANSPORT_REGULAR)),
        )
        harness.ready()
        val screen = Screen(harness.manager).apply { starts = false }.also(harness.manager::attachDirectRecoveryTarget)
        val waiting = waitingReplan(harness)
        until { screen.recoveries.isNotEmpty() }

        // The buffering lowering is cancelled before the server replies: its outcome is uncertain.
        harness.replanGate = kotlinx.coroutines.CompletableDeferred()
        val lowering = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
            harness.manager.replanActiveVideoSession(
                classification = "quality_changed", positionSeconds = 10.0, audioTrackIndex = null, subtitleTrackIndex = null,
                bufferingQuality = org.siloserver.silo.domain.player.BufferingQualityReplan("720p"),
            )
        }
        until { harness.replanBodies.size == 1 }
        lowering.cancel()
        onDefault { lowering.join() }

        // That work ended: the order's recovery settles the uncertain replan, then sends its own.
        screen.starts = true
        harness.manager.directRecoveryMayStart()
        assertEquals(DirectReplanOutcome.OPENED, waiting.within())
        val recovered = assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<VideoSessionStartV3>>(screen.result!!.within()).data)
        assertEquals("plan-r2", recovered.plan.planId)
        assertEquals(harness.replanBodies[0], harness.replanBodies[1], "the uncertain replan resent as it was")
        assertEquals(MEDIA_TRANSPORT_REGULAR, harness.replanBodies[2]["media_transport"]?.jsonPrimitive?.content)
        assertTrue(harness.manager.isPlaying(harness.opener.live.getValue("s1")))
        assertEquals(harness.opener.liveUrl("s1", path("s1")), recovered.plan.stream.url)
    }

    @Test
    fun `an order's recovery that runs between a subtitle pick's staging and its commit leaves the session on a live route`() = runTest {
        val harness = Harness(
            decisions(plan("s1")),
            replans = decisions(plan("s1", planId = "plan-r1"), plan("s1", planId = "plan-r2", transport = MEDIA_TRANSPORT_REGULAR)),
        )
        harness.ready()
        val staged = harness.stage(classification = "subtitle_track_changed")
        val screen = Screen(harness.manager).also(harness.manager::attachDirectRecoveryTarget)
        assertEquals(DirectReplanOutcome.OPENED, waitingReplan(harness).within())
        assertIs<ApiResult.Success<VideoSessionStartV3>>(screen.result!!.within())

        // The subtitle pick commits after the recovery: whatever it does, the session plays a registered route.
        harness.manager.commitStagedVideoReplan(staged)
        val live = harness.opener.live.getValue("s1")
        assertTrue(harness.manager.isPlaying(live))
        assertEquals(harness.opener.liveUrl("s1", path("s1")), harness.manager.activePlanForTest()!!.stream.url)
    }

    @Test
    fun `an order for a session the screen has not committed waits, and starts once the screen shows it`() = runTest {
        val harness = Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1", transport = MEDIA_TRANSPORT_REGULAR)))
        harness.ready()
        // The plan is open, and the screen still shows the previous title.
        val screen = Screen(harness.manager).apply { shows = "s0" }.also(harness.manager::attachDirectRecoveryTarget)
        val waiting = waitingReplan(harness)
        until { screen.recoveries.isNotEmpty() }
        onDefault { kotlinx.coroutines.delay(100) }
        assertEquals(emptyList(), harness.replanBodies, "no replan beside the load")

        // The load commits on the screen, which says so as its load ends.
        screen.shows = "s1"
        harness.manager.directRecoveryMayStart()
        assertEquals(DirectReplanOutcome.OPENED, waiting.within())
        assertEquals(MEDIA_TRANSPORT_REGULAR, harness.replanBodies.single()["media_transport"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a stop ends the session's order and its recovery in flight, and nothing of it acts on the next session`() = runTest {
        // The order waits on the screen's work.
        Harness(decisions(plan("s1"), plan("s2"))).run {
            ready()
            val screen = Screen(manager).apply { starts = false }.also(manager::attachDirectRecoveryTarget)
            val waiting = waitingReplan(this)
            until { screen.recoveries.isNotEmpty() }
            // A new title: its start, then the old session's stop.
            ready()
            manager.stopSession("s1")
            assertEquals(DirectReplanOutcome.ENDED, waiting.within())
            screen.starts = true
            manager.directRecoveryMayStart()
            onDefault { kotlinx.coroutines.delay(100) }
            assertEquals(listOf("s1"), screen.recoveries)
            assertEquals(emptyList(), replanBodies)
            assertTrue(manager.isPlaying(opener.live.getValue("s2")))
        }
        // The order's recovery is in flight, waiting for the server.
        Harness(decisions(plan("s1"), plan("s2")), replans = decisions(plan("s1", planId = "plan-r1"))).run {
            ready()
            replanGate = kotlinx.coroutines.CompletableDeferred()
            val gate = replanGate!!
            val screen = Screen(manager).also(manager::attachDirectRecoveryTarget)
            val waiting = waitingReplan(this)
            until { replanBodies.size == 1 }
            onDefault { manager.stopSession("s1") }
            gate.complete(Unit)
            assertEquals(DirectReplanOutcome.ENDED, waiting.within())
            assertFalse(screen.result!!.within() is ApiResult.Success, "the stop interrupted the recovery")
            ready()
            manager.directRecoveryMayStart()
            onDefault { kotlinx.coroutines.delay(100) }
            assertEquals(1, replanBodies.size)
            assertFalse("s2" in screen.recoveries)
            assertTrue(manager.isPlaying(opener.live.getValue("s2")))
            assertEquals(listOf("plan-s1"), opener.closed)
        }
    }

    // Silo rule 5 with no client: a Direct-only device's Local-only attempt (MediaTransportAdvice.LocalOnly).

    /** A Local-only attempt that started on the Local route, which then becomes [route], adopting one of [path]'s plans. */
    private suspend fun localOnlyPlan(
        route: org.siloserver.silo.network.localroute.LocalRoute?,
        path: AdoptionPath,
    ): Pair<Harness, ApiResult<*>> {
        val harness = Harness(
            ArrayDeque(listOf(decision(plan("s1", transport = MEDIA_TRANSPORT_REGULAR), seek = true))),
            replans = ArrayDeque(listOf(decision(plan("s1", planId = path.planId, transport = MEDIA_TRANSPORT_REGULAR), seek = true))),
            advice = MediaTransportAdvice.LocalOnly,
        )
        harness.opener.directOnly = true
        harness.localRoute = coveringRoute
        harness.ready()
        // The screen takes the restart the route's change asks for and leaves the session as it is,
        // so the adoption that follows is judged on its own.
        Screen(harness.manager).also(harness.manager::attachDirectRecoveryTarget)
        harness.localRoute = route
        return harness to path.adopt(harness)
    }

    @Test
    fun `a Local-only plan off the Local route is refused on every adoption path, and plays on it`() = runTest {
        // The start.
        for (route in listOf(null, otherRoute)) {
            val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), advice = MediaTransportAdvice.LocalOnly)
            harness.opener.directOnly = true
            harness.localRoute = route
            val refused = assertIs<ApiResult.Error>(harness.start(), "$route")
            assertEquals(org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR, refused.error)
            assertEquals(listOf("s1"), harness.stopped, "its session stopped")
            assertEquals(1, harness.startBodies.size, "no second start")
            // Nothing is asked of a bundle that has no client.
            assertEquals(emptyList(), harness.opener.opened)
            assertEquals(emptyList(), harness.opener.dismissed)
        }
        val playing = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), advice = MediaTransportAdvice.LocalOnly)
        playing.opener.directOnly = true
        playing.localRoute = coveringRoute
        assertEquals("plan-s1", playing.ready().plan.planId)
        assertEquals(emptyList(), playing.opener.opened)

        // The replan and both seeks.
        for (path in adoptionPaths) {
            for (route in listOf(null, otherRoute)) {
                val (harness, result) = localOnlyPlan(route, path)
                assertEquals(org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR, assertIs<ApiResult.Error>(result, path.name).error, path.name)
                assertEquals(1, harness.replanBodies.size, "${path.name} sends nothing more")
                assertEquals(emptyList(), harness.opener.opened, path.name)
                assertEquals(emptyList(), harness.opener.dismissed, path.name)
            }
            val (adopted, result) = localOnlyPlan(coveringRoute, path)
            val ready = assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<*>>(result, path.name).data, path.name)
            assertEquals(path.planId, ready.plan.planId, path.name)
            assertEquals(emptyList(), adopted.opener.opened, path.name)
        }
    }

    // The Local route under a playing regular plan (contract v1 step 7 item 5 after adoption).

    /** A Direct-only device playing a regular plan on [coveringRoute]: a Local-only one, or one its Direct attempt got. */
    private suspend fun playingOnLocalRoute(localOnly: Boolean, directOnly: Boolean = true): Harness {
        val harness = Harness(
            decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)),
            advice = if (localOnly) MediaTransportAdvice.LocalOnly else MediaTransportAdvice.Send(MEDIA_TRANSPORT_DIRECT, Binding),
        )
        harness.opener.directOnly = directOnly
        harness.localRoute = coveringRoute
        harness.opener.answers += { app(it) }
        harness.ready()
        return harness
    }

    @Test
    fun `a Direct-only session whose Local route goes away is restarted once, through its screen, and not stopped`() = runTest {
        for (localOnly in listOf(true, false)) {
            val harness = playingOnLocalRoute(localOnly)
            val screen = Screen(harness.manager).also(harness.manager::attachDirectRecoveryTarget)
            harness.localRoute = null
            until { screen.restarts.isNotEmpty() }
            // Another change: the session is not restarted again.
            harness.localRoute = otherRoute
            onDefault { kotlinx.coroutines.delay(100) }
            assertEquals(listOf("s1"), screen.restarts, "local only: $localOnly")
            assertEquals(emptyList(), screen.stops, "local only: $localOnly")
            assertEquals(emptyList(), harness.stopped, "the screen stops it, not the manager")
        }
    }

    @Test
    fun `a restart the screen does not take stops the session instead`() = runTest {
        // An error on screen, or another session shown: the screen answers false.
        for (refusal in listOf("error", "other session")) {
            val harness = playingOnLocalRoute(localOnly = true)
            val screen = Screen(harness.manager).also(harness.manager::attachDirectRecoveryTarget)
            if (refusal == "error") screen.showsError = true else screen.shows = "s0"
            harness.localRoute = null
            until { screen.stops.isNotEmpty() || harness.stopped.isNotEmpty() }
            assertEquals(listOf("s1"), screen.restarts, refusal)
            // Stopped as before the restart existed: through the screen, which stops a session it shows,
            // else by the manager itself.
            if (refusal == "error") assertEquals(listOf("s1"), screen.stops, refusal)
            else until { harness.stopped == listOf("s1") }
        }
    }

    @Test
    fun `a throwing Local restart falls back to the screen stop or closes the unclaimed route`() = runTest {
        for (screenOwnsStop in listOf(true, false)) {
            val harness = playingOnLocalRoute(localOnly = false)
            val screen = Screen(harness.manager).apply {
                throws = true
                stopThrows = !screenOwnsStop
            }
            harness.manager.attachDirectRecoveryTarget(screen)
            harness.localRoute = null
            until { if (screenOwnsStop) screen.stops.isNotEmpty() else harness.stopped.isNotEmpty() }
            assertEquals(listOf("s1"), screen.restarts)
            assertEquals(listOf("s1"), screen.stops)
            if (screenOwnsStop) {
                assertEquals(emptyList(), harness.stopped)
            } else {
                assertEquals(listOf("s1"), harness.stopped)
                assertEquals(listOf("plan-s1"), harness.opener.closed)
            }
        }
    }

    @Test
    fun `a Local route that fails again within 30 seconds of a restart gets the stop, and after them a restart again`() = runTest {
        val harness = Harness(
            decisions(*(1..3).map { plan("s$it", transport = MEDIA_TRANSPORT_REGULAR) }.toTypedArray()),
            advice = MediaTransportAdvice.LocalOnly,
        )
        harness.opener.directOnly = true
        val screen = Screen(harness.manager).also(harness.manager::attachDirectRecoveryTarget)
        /** The restart's new session plays on the route, which then goes away [after] ms after the last restart. */
        suspend fun dropAfter(after: Long) {
            harness.localRoute = coveringRoute
            onDefault { kotlinx.coroutines.delay(100) }
            harness.ready()
            harness.nowMs += after
            harness.localRoute = null
        }
        dropAfter(0)
        until { screen.restarts.size == 1 }
        dropAfter(PlaybackSessionManager.OFF_LOCAL_ROUTE_RESTART_INTERVAL_MS - 1)
        until { screen.stops.isNotEmpty() }
        assertEquals(listOf("s1"), screen.restarts)
        assertEquals(listOf("s2"), screen.stops)
        // 30 seconds after the last restart (the stop asked for none).
        dropAfter(1)
        until { screen.restarts.size == 2 }
        assertEquals(listOf("s1", "s3"), screen.restarts)
        assertEquals(listOf("s2"), screen.stops)
    }

    @Test
    fun `a Direct-only session whose Local route goes away with no screen stops and closes its route`() = runTest {
        val harness = playingOnLocalRoute(localOnly = false)
        harness.localRoute = null
        until { harness.stopped.isNotEmpty() }
        assertEquals(listOf("s1"), harness.stopped)
        assertEquals(listOf("plan-s1"), harness.opener.closed)
    }

    @Test
    fun `the Local route going away restarts nothing on an Automatic device or under a Direct plan`() = runTest {
        val automatic = playingOnLocalRoute(localOnly = false, directOnly = false)
        val direct = Harness(decisions(plan("s1")))
        direct.opener.directOnly = true
        direct.localRoute = coveringRoute
        direct.ready()
        val screens = listOf(automatic, direct).map { harness -> Screen(harness.manager).also(harness.manager::attachDirectRecoveryTarget) }
        automatic.localRoute = null
        direct.localRoute = null
        onDefault { kotlinx.coroutines.delay(200) }
        assertEquals(listOf(emptyList<String>(), emptyList()), screens.map { it.stops })
        assertEquals(listOf(emptyList<String>(), emptyList()), screens.map { it.restarts })
        assertEquals(emptyList(), automatic.stopped + direct.stopped)
    }

    @Test
    fun `a Local route that goes away between a plan's check and its mount restarts the session when the player mounts it`() = runTest {
        val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)))
        harness.opener.directOnly = true
        harness.localRoute = coveringRoute
        val screen = Screen(harness.manager).also(harness.manager::attachDirectRecoveryTarget)
        // The plan was checked on the route and is opening.
        val opening = kotlinx.coroutines.CompletableDeferred<Unit>()
        harness.opener.gate = opening
        harness.opener.answers += { app(it) }
        val started = async { harness.start() }
        until { harness.opener.opened.isNotEmpty() }
        harness.localRoute = null
        onDefault { kotlinx.coroutines.delay(100) }
        assertEquals(emptyList(), screen.restarts, "nothing to restart before the adoption")
        opening.complete(Unit)
        val ready = assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<VideoSessionStartV3>>(started.await()).data)
        // The player mounts it with no Local route to start on.
        harness.manager.streamMounted(ready.plan.stream.url, localRouteGeneration = null)
        until { screen.restarts.isNotEmpty() }
        assertEquals(listOf("s1"), screen.restarts)
        assertEquals(emptyList(), screen.stops)
    }

    @Test
    fun `a Local route that comes back as another generation restarts a Direct-only session mounted on the old one`() = runTest {
        for (localOnly in listOf(true, false)) {
            val harness = playingOnLocalRoute(localOnly)
            val screen = Screen(harness.manager).also(harness.manager::attachDirectRecoveryTarget)
            val url = harness.manager.activePlanForTest()!!.stream.url
            // Mounted on the active generation: it plays on.
            harness.manager.streamMounted(url, coveringRoute.generation)
            onDefault { kotlinx.coroutines.delay(100) }
            assertEquals(emptyList(), screen.restarts, "local only: $localOnly")
            // The same address under a new generation still carries the plan's URL, and the player
            // sends the stream it mounted on the old one to the saved address from now on.
            harness.localRoute = coveringRoute.copy(generation = 2)
            until { screen.restarts.isNotEmpty() }
            assertEquals(listOf("s1"), screen.restarts, "local only: $localOnly")
            assertEquals(emptyList(), screen.stops, "local only: $localOnly")
        }
    }

    @Test
    fun `a plan not mounted yet is checked against the route generation when it mounts`() = runTest {
        val newer = coveringRoute.copy(generation = 2)
        // The route changed generation before the mount: the mount starts on the new one, and plays.
        val onNew = playingOnLocalRoute(localOnly = true)
        val playing = Screen(onNew.manager).also(onNew.manager::attachDirectRecoveryTarget)
        onNew.localRoute = newer
        onDefault { kotlinx.coroutines.delay(100) }
        onNew.manager.streamMounted(onNew.manager.activePlanForTest()!!.stream.url, newer.generation)
        onDefault { kotlinx.coroutines.delay(100) }
        assertEquals(emptyList(), playing.restarts)
        // A mount that kept an older generation, or started on none, is off the route.
        for (mounted in listOf(coveringRoute.generation, null)) {
            val stale = playingOnLocalRoute(localOnly = true)
            val screen = Screen(stale.manager).also(stale.manager::attachDirectRecoveryTarget)
            stale.localRoute = newer
            stale.manager.streamMounted(stale.manager.activePlanForTest()!!.stream.url, mounted)
            until { screen.restarts.isNotEmpty() }
            assertEquals(listOf("s1"), screen.restarts, "mounted on $mounted")
        }
        // An Automatic device's mount is never judged.
        val automatic = playingOnLocalRoute(localOnly = false, directOnly = false)
        val untouched = Screen(automatic.manager).also(automatic.manager::attachDirectRecoveryTarget)
        automatic.localRoute = newer
        automatic.manager.streamMounted(automatic.manager.activePlanForTest()!!.stream.url, coveringRoute.generation)
        onDefault { kotlinx.coroutines.delay(200) }
        assertEquals(emptyList(), untouched.restarts + untouched.stops)
    }

    @Test
    fun `the manager says whether the device is Direct only, as the player asks it for sidecar subtitles`() = runTest {
        val harness = Harness(decisions(plan("s1")))
        assertFalse(harness.manager.isDirectOnly)
        harness.opener.directOnly = true
        assertTrue(harness.manager.isDirectOnly)
    }

    @Test
    fun `a mount reported before its attempt is the active one is still the one judged`() = runTest {
        val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), advice = MediaTransportAdvice.LocalOnly)
        harness.opener.directOnly = true
        harness.localRoute = coveringRoute
        // The player mounts as the start returns, before anything else of the session.
        harness.manager.streamMounted(path("s1"), coveringRoute.generation)
        harness.ready()
        val screen = Screen(harness.manager).also(harness.manager::attachDirectRecoveryTarget)
        harness.localRoute = coveringRoute.copy(generation = 2)
        until { screen.restarts.isNotEmpty() }
        assertEquals(listOf("s1"), screen.restarts)
    }

    @Test
    fun `a rollback to a plan whose mount left the Local route meanwhile restarts the session`() = runTest {
        // The replacement mounts another stream, so nothing judges the predecessor's mount while it is staged.
        val replacement = plan("s1", planId = "plan-r1", transport = MEDIA_TRANSPORT_REGULAR)
            .let { it.copy(stream = it.stream.copy(url = "/api/v2/playback/transcode/s1-r1/master.m3u8")) }
        val harness = Harness(
            decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)),
            replans = decisions(replacement),
            advice = MediaTransportAdvice.LocalOnly,
        )
        harness.opener.directOnly = true
        harness.localRoute = coveringRoute
        val ready = harness.ready()
        harness.manager.streamMounted(ready.plan.stream.url, coveringRoute.generation)
        val screen = Screen(harness.manager).also(harness.manager::attachDirectRecoveryTarget)
        assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(harness.manager.commitStagedVideoReplan(harness.stage(), deferPublication = true))
        harness.localRoute = coveringRoute.copy(generation = 2)
        // The predecessor is what the screen shows while the replacement is staged: it is the one judged.
        until { screen.restarts.isNotEmpty() }
        assertEquals(listOf("s1"), screen.restarts)

        assertTrue(harness.manager.rollbackUnpublishedVideoSession("s1"))
        onDefault { kotlinx.coroutines.delay(100) }
        assertEquals(listOf("s1"), screen.restarts, "acted on once")
    }

    @Test
    fun `the Local route going away restarts the playing session while another start is still in flight`() = runTest {
        val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR), plan("s2", transport = MEDIA_TRANSPORT_REGULAR)))
        harness.opener.directOnly = true
        harness.localRoute = coveringRoute
        harness.opener.answers += { app(it) }
        harness.opener.answers += { app(it) }
        harness.ready()
        val screen = Screen(harness.manager).also(harness.manager::attachDirectRecoveryTarget)
        // The next start holds the start lock while its plan opens.
        val opening = kotlinx.coroutines.CompletableDeferred<Unit>()
        harness.opener.gate = opening
        val next = async { harness.start() }
        until { harness.opener.opened.size == 2 }
        assertEquals("s1", harness.manager.activeSessionIdForTest(), "the first session still plays")
        harness.localRoute = null
        until { screen.restarts.isNotEmpty() }
        assertEquals(listOf("s1"), screen.restarts)
        opening.complete(Unit)
        next.await()
    }

    @Test
    fun `a plan refused on a Direct-only device is never retried over regular, even when the setting moves right after`() = runTest {
        val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR), plan("s2", transport = MEDIA_TRANSPORT_REGULAR)))
        // Direct only when the plan is judged, Automatic by the time its answer is decided.
        harness.opener.directOnlyNext += true
        harness.localRoute = null
        val refused = assertIs<ApiResult.Error>(harness.start())
        assertEquals(org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR, refused.error)
        assertEquals(1, harness.startBodies.size, "no second start over regular")
    }

    // Silo rule 5 in a Watch Party: a Direct-only member's start, plans and Local route.

    @Test
    fun `a Direct-only Watch Party start with a path waits, sends direct and opens its plan over Direct`() = runTest {
        val next = org.siloserver.silo.model.playback.WatchPartyPreparation("room", "transition")
        for (preparation in listOf(null, next)) {
            val harness = Harness(decisions(plan("s1")))
            harness.opener.directOnly = true
            val ready = harness.ready(watchParty = true, preparation = preparation)
            assertEquals(1, harness.awaited, "$preparation")
            assertEquals(1, harness.asked, "$preparation")
            assertEquals("direct", harness.startBodies.single()["media_transport"]!!.jsonPrimitive.content)
            assertEquals(listOf("plan-s1"), harness.opener.opened)
            assertEquals("http://127.0.0.1:41234/d/T1/api/v2/playback/transcode/s1/master.m3u8", ready.plan.stream.url)
        }
    }

    @Test
    fun `a Direct-only Watch Party start with no path gets the stop before anything is sent`() = runTest {
        val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), advice = MediaTransportAdvice.Stop)
        harness.opener.directOnly = true
        val refused = assertIs<ApiResult.Error>(harness.start(watchParty = true))
        assertEquals(org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR, refused.error)
        assertEquals(emptyList(), harness.startBodies)
        assertEquals(emptyList(), harness.stopped, "nothing was allocated")
        assertEquals(emptyList(), harness.opener.opened)
    }

    @Test
    fun `a Direct-only Watch Party start on the Local route plays its regular plan there`() = runTest {
        for (advice in listOf(MediaTransportAdvice.LocalOnly, MediaTransportAdvice.Send(MEDIA_TRANSPORT_REGULAR, Binding))) {
            val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), advice = advice)
            harness.opener.directOnly = true
            harness.localRoute = coveringRoute
            harness.opener.answers += { app(it) }
            val ready = harness.ready(watchParty = true)
            assertEquals("/api/v2/playback/transcode/s1/master.m3u8", ready.plan.stream.url, "$advice")
            // The screens mount it on the route, and mounted there it plays on.
            assertTrue(streamMayTakeLocalRoute(inWatchParty = true, ready.session.playbackPlan), "$advice")
            val screen = Screen(harness.manager).also(harness.manager::attachDirectRecoveryTarget)
            harness.manager.streamMounted(ready.plan.stream.url, coveringRoute.generation)
            onDefault { kotlinx.coroutines.delay(100) }
            assertEquals(emptyList(), screen.restarts + screen.stops, "$advice")
        }
    }

    @Test
    fun `a Direct-only Watch Party member's regular plan off the Local route is refused with the stop`() = runTest {
        for (advice in listOf(MediaTransportAdvice.LocalOnly, MediaTransportAdvice.Send(MEDIA_TRANSPORT_REGULAR, Binding))) {
            for (route in listOf(null, otherRoute)) {
                val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), advice = advice)
                harness.opener.directOnly = true
                harness.localRoute = route
                val refused = assertIs<ApiResult.Error>(harness.start(watchParty = true), "$advice $route")
                assertEquals(org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR, refused.error, "$advice $route")
                assertEquals(listOf("s1"), harness.stopped, "$advice $route")
                assertEquals(1, harness.startBodies.size, "no second start over regular")
            }
        }
    }

    @Test
    fun `a Direct-only Watch Party member whose Local route drops is restarted once, then stopped`() = runTest {
        val harness = Harness(
            decisions(*(1..2).map { plan("s$it", transport = MEDIA_TRANSPORT_REGULAR) }.toTypedArray()),
            advice = MediaTransportAdvice.LocalOnly,
        )
        harness.opener.directOnly = true
        val screen = Screen(harness.manager).also(harness.manager::attachDirectRecoveryTarget)
        suspend fun playThenDrop(after: Long) {
            harness.localRoute = coveringRoute
            onDefault { kotlinx.coroutines.delay(100) }
            val ready = harness.ready(watchParty = true)
            harness.manager.streamMounted(ready.plan.stream.url, coveringRoute.generation)
            harness.nowMs += after
            harness.localRoute = null
        }
        playThenDrop(0)
        until { screen.restarts.size == 1 }
        // The restart's party start plays on the route again, which fails again within 30 seconds.
        playThenDrop(PlaybackSessionManager.OFF_LOCAL_ROUTE_RESTART_INTERVAL_MS - 1)
        until { screen.stops.isNotEmpty() }
        assertEquals(listOf("s1"), screen.restarts)
        assertEquals(listOf("s2"), screen.stops)
    }

    @Test
    fun `Retry and Switch to Automatic in a room start through the party path under the setting as it is then`() = runTest {
        val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), advice = MediaTransportAdvice.Stop)
        harness.opener.directOnly = true
        assertIs<ApiResult.Error>(harness.start(watchParty = true))
        // Retry (TV): asked again, and the stop again.
        assertEquals(org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR, assertIs<ApiResult.Error>(harness.start(watchParty = true)).error)
        assertEquals(2, harness.asked)
        assertEquals(emptyList(), harness.startBodies)
        // Switch to Automatic: an Automatic party start, as today.
        harness.opener.directOnly = false
        harness.localRoute = coveringRoute
        val ready = harness.ready(watchParty = true)
        assertEquals(2, harness.asked)
        assertEquals(2, harness.awaited)
        assertTrue("media_transport" !in harness.startBodies.single())
        assertEquals(emptyList(), harness.opener.opened)
        assertFalse(streamMayTakeLocalRoute(inWatchParty = true, ready.session.playbackPlan), "an Automatic member stays on the saved address")
    }

    @Test
    fun `only a plan Silo rule 5 judges takes the Local route in a room`() {
        val regular = plan("s1", transport = MEDIA_TRANSPORT_REGULAR)
        val scope = Identity().scope
        /** The plan as the screens get it. */
        fun PlaybackPlanV3.onScreen() = toSessionResponse(sessionId = "s1", profileId = "profile-1", mediaFileId = 42).playbackPlan
        assertTrue(streamMayTakeLocalRoute(inWatchParty = false, regular.onScreen()))
        assertTrue(streamMayTakeLocalRoute(inWatchParty = false, null))
        assertFalse(streamMayTakeLocalRoute(inWatchParty = true, regular.onScreen()), "an attempt that did not ask")
        assertFalse(streamMayTakeLocalRoute(inWatchParty = true, null))
        assertTrue(streamMayTakeLocalRoute(inWatchParty = true, regular.copy(localOnlyScope = scope).onScreen()))
        assertTrue(streamMayTakeLocalRoute(inWatchParty = true, regular.copy(directSource = org.siloserver.silo.model.playback.DirectPlanSource("{}", Binding, scope)).onScreen()))
    }

    // An Automatic member whose device is switched to Direct only while it plays (Silo rule 5)

    /** An Automatic member's party play of a regular plan, mounted on the saved address as the screens mount it. */
    private suspend fun Harness.automaticPartyPlay(): VideoSessionStartV3.Ready {
        val ready = ready(watchParty = true)
        assertFalse(streamMayTakeLocalRoute(inWatchParty = true, ready.session.playbackPlan), "an Automatic member stays on the saved address")
        manager.streamMounted(ready.plan.stream.url, null)
        // The mount's own check runs and finds nothing while the device is Automatic: only the switch can act.
        onDefault { kotlinx.coroutines.delay(100) }
        return ready
    }

    @Test
    fun `an Automatic member switched to Direct only is restarted through the party path and then plays over Direct`() = runTest {
        val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR), plan("s2")))
        val screen = Screen(harness.manager).also(harness.manager::attachDirectRecoveryTarget)
        harness.automaticPartyPlay()
        assertEquals(0, harness.asked)
        harness.directOnly(true)
        until { screen.restarts.isNotEmpty() }
        assertEquals(listOf("s1"), screen.restarts)
        // The restart is the room's Retry, a party start, which asks now.
        val ready = harness.ready(watchParty = true)
        assertEquals(1, harness.awaited)
        assertEquals(1, harness.asked)
        assertEquals("direct", harness.startBodies.last()["media_transport"]!!.jsonPrimitive.content)
        assertEquals(listOf("plan-s2"), harness.opener.opened)
        assertEquals("http://127.0.0.1:41234/d/T1/api/v2/playback/transcode/s2/master.m3u8", ready.plan.stream.url)
        assertEquals(emptyList(), screen.stops)
    }

    @Test
    fun `an Automatic member switched to Direct only with no path gets the stop on its restart`() = runTest {
        val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), advice = MediaTransportAdvice.Stop)
        val screen = Screen(harness.manager).also(harness.manager::attachDirectRecoveryTarget)
        harness.automaticPartyPlay()
        harness.directOnly(true)
        until { screen.restarts.isNotEmpty() }
        val refused = assertIs<ApiResult.Error>(harness.start(watchParty = true))
        assertEquals(org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR, refused.error)
        assertEquals(1, harness.startBodies.size, "nothing sent over regular")
    }

    @Test
    fun `an Automatic member switched to Direct only on the Local route plays on there after one restart`() = runTest {
        val harness = Harness(
            decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR), plan("s2", transport = MEDIA_TRANSPORT_REGULAR)),
            advice = MediaTransportAdvice.LocalOnly,
        )
        harness.localRoute = coveringRoute
        val screen = Screen(harness.manager).also(harness.manager::attachDirectRecoveryTarget)
        harness.automaticPartyPlay()
        // Its stream was mounted on the saved address, which rule 5 does not allow: once restarted, it takes the route.
        harness.directOnly(true)
        until { screen.restarts.isNotEmpty() }
        val ready = harness.ready(watchParty = true)
        assertTrue(streamMayTakeLocalRoute(inWatchParty = true, ready.session.playbackPlan))
        harness.manager.streamMounted(ready.plan.stream.url, coveringRoute.generation)
        onDefault { kotlinx.coroutines.delay(100) }
        assertEquals(listOf("s1"), screen.restarts)
        assertEquals(emptyList(), screen.stops)
        assertEquals(listOf(true, false), harness.startsOnSavedAddress, "the restart's admission takes the route with its stream")
    }

    @Test
    fun `an Automatic member that stays Automatic is never judged, asks nothing and stays on the saved address`() = runTest {
        val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)))
        harness.localRoute = coveringRoute
        val screen = Screen(harness.manager).also(harness.manager::attachDirectRecoveryTarget)
        harness.automaticPartyPlay()
        harness.localRoute = null
        harness.localRoute = otherRoute
        harness.directOnly(false)
        onDefault { kotlinx.coroutines.delay(100) }
        assertEquals(emptyList(), screen.restarts + screen.stops)
        assertEquals(0, harness.asked)
        assertEquals(0, harness.awaited)
        assertTrue("media_transport" !in harness.startBodies.single())
        assertEquals(listOf(true), harness.startsOnSavedAddress)
        assertEquals(emptyList(), harness.opener.opened)
    }

    @Test
    fun `a next episode prepared while Automatic is judged once the device is Direct only`() = runTest {
        val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR), plan("s2", transport = MEDIA_TRANSPORT_REGULAR)))
        // As the real screens: it shows s1, and takes a restart for s1 alone.
        val screen = Screen(harness.manager).apply { shows = "s1" }.also(harness.manager::attachDirectRecoveryTarget)
        harness.automaticPartyPlay()
        val next = harness.ready(deferPublication = true, preparation = org.siloserver.silo.model.playback.WatchPartyPreparation("room", "transition"))
        assertEquals(0, harness.asked)
        harness.directOnly(true)
        // The episode on screen is restarted through its screen; the staged one is left as it is.
        until { screen.restarts.isNotEmpty() }
        onDefault { kotlinx.coroutines.delay(100) }
        assertEquals(listOf("s1"), screen.restarts)
        assertEquals(emptyList(), screen.stops)
        assertEquals(emptyList(), harness.stopped, "nothing stopped by the manager, the staged session least of all")
        assertEquals("s2", harness.manager.activeSessionIdForTest())
        // Committed after the switch, the next episode is judged at the commit and where the player mounts it.
        screen.shows = "s2"
        assertTrue(harness.manager.confirmVideoSessionPublication("s2"))
        harness.manager.streamMounted(next.plan.stream.url, null)
        until { screen.restarts.size == 2 }
        onDefault { kotlinx.coroutines.delay(100) }
        assertEquals(listOf("s1", "s2"), screen.restarts, "each acted on once")
        assertEquals(emptyList(), screen.stops)
    }

    // A next episode staged (deferred publication) when rule 5 judges the play: the episode on screen is judged

    @Test
    fun `a Local route that drops while a next episode is staged restarts the episode on screen, and the next is judged at its commit and mount`() = runTest {
        val harness = Harness(
            decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR), plan("s2", transport = MEDIA_TRANSPORT_REGULAR)),
            advice = MediaTransportAdvice.LocalOnly,
        )
        harness.opener.directOnly = true
        harness.localRoute = coveringRoute
        val playing = harness.ready()
        harness.manager.streamMounted(playing.plan.stream.url, coveringRoute.generation)
        // As the real screens: it shows s1, and takes a restart for s1 alone.
        val screen = Screen(harness.manager).apply { shows = "s1" }.also(harness.manager::attachDirectRecoveryTarget)
        val next = harness.ready(deferPublication = true)
        assertEquals("s2", harness.manager.activeSessionIdForTest(), "the next episode is the active attempt, not yet on screen")
        harness.localRoute = null
        until { screen.restarts.isNotEmpty() }
        onDefault { kotlinx.coroutines.delay(100) }
        assertEquals(listOf("s1"), screen.restarts)
        assertEquals(emptyList(), screen.stops)
        assertEquals(emptyList(), harness.stopped, "the staged session is not stopped")
        // The next episode is committed and mounted: judged then, off the route, so restarted in turn.
        harness.nowMs += PlaybackSessionManager.OFF_LOCAL_ROUTE_RESTART_INTERVAL_MS
        screen.shows = "s2"
        assertTrue(harness.manager.confirmVideoSessionPublication("s2"))
        harness.manager.streamMounted(next.plan.stream.url, coveringRoute.generation)
        until { screen.restarts.size == 2 }
        assertEquals(listOf("s1", "s2"), screen.restarts)
        assertEquals(emptyList(), screen.stops)
    }

    @Test
    fun `with a next episode staged and nothing of the manager's on screen, only the commit judges it`() = runTest {
        val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), advice = MediaTransportAdvice.LocalOnly)
        harness.opener.directOnly = true
        harness.localRoute = coveringRoute
        val screen = Screen(harness.manager).apply { shows = "s1" }.also(harness.manager::attachDirectRecoveryTarget)
        harness.ready(deferPublication = true)
        harness.localRoute = null
        onDefault { kotlinx.coroutines.delay(100) }
        assertEquals(emptyList(), screen.restarts + screen.stops, "not stopped for being staged")
        assertEquals(emptyList(), harness.stopped)
        assertTrue(harness.manager.confirmVideoSessionPublication("s1"))
        until { screen.restarts.isNotEmpty() }
        assertEquals(listOf("s1"), screen.restarts)
    }

    // Item 2: every regular start an Automatic device sent with no answer from Silo Direct is marked

    @Test
    fun `an ordinary Automatic start answered not eligible is judged once the device is Direct only`() = runTest {
        val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), advice = MediaTransportAdvice.NotEligible)
        val screen = Screen(harness.manager).apply { shows = "s1" }.also(harness.manager::attachDirectRecoveryTarget)
        val ready = harness.ready()
        kotlin.test.assertNotNull(ready.plan.unansweredScope)
        assertFalse(streamMayTakeLocalRoute(inWatchParty = true, ready.session.playbackPlan), "the mark is no ask")
        harness.manager.streamMounted(ready.plan.stream.url, null)
        onDefault { kotlinx.coroutines.delay(100) }
        assertEquals(emptyList(), screen.restarts)
        harness.directOnly(true)
        until { screen.restarts.isNotEmpty() }
        assertEquals(listOf("s1"), screen.restarts)
        // The restart's start gets what a Direct-only start with no client gets off the Local route: the stop.
        harness.advice = MediaTransportAdvice.Stop
        assertEquals(org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR, assertIs<ApiResult.Error>(harness.start()).error)
        assertEquals(1, harness.startBodies.size, "nothing sent over regular")
        assertEquals(emptyList(), screen.stops)
    }

    @Test
    fun `the same play on a device that stays Automatic is untouched, and a Direct-only start is answered as before`() = runTest {
        val automatic = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), advice = MediaTransportAdvice.NotEligible)
        val screen = Screen(automatic.manager).apply { shows = "s1" }.also(automatic.manager::attachDirectRecoveryTarget)
        val ready = automatic.ready()
        automatic.manager.streamMounted(ready.plan.stream.url, null)
        automatic.localRoute = coveringRoute
        automatic.localRoute = null
        onDefault { kotlinx.coroutines.delay(100) }
        assertEquals(emptyList(), screen.restarts + screen.stops)
        assertTrue("media_transport" !in automatic.startBodies.single())
        // Direct only from the start, not eligible: Local-only (round 6, item 2), so refused off the
        // Local route and played on it, never with the unanswered mark.
        val offRoute = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), advice = MediaTransportAdvice.NotEligible)
        offRoute.directOnly(true)
        assertEquals(org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR, assertIs<ApiResult.Error>(offRoute.start()).error)
        val directOnly = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), advice = MediaTransportAdvice.NotEligible)
        directOnly.directOnly(true)
        directOnly.localRoute = coveringRoute
        val local = directOnly.ready()
        kotlin.test.assertNull(local.plan.unansweredScope)
        kotlin.test.assertNotNull(local.plan.localOnlyScope)
    }

    // Item 4: the setting's own changes

    @Test
    fun `flips back and forth within 30 seconds restart each time, and never stop`() = runTest {
        val harness = Harness(
            decisions(*(1..3).map { plan("s$it", transport = MEDIA_TRANSPORT_REGULAR) }.toTypedArray()),
            advice = MediaTransportAdvice.NotEligible,
        )
        val screen = Screen(harness.manager).also(harness.manager::attachDirectRecoveryTarget)
        for ((i, id) in listOf("s1", "s2", "s3").withIndex()) {
            // Back to Automatic: the restart's start goes out as an Automatic start, marked.
            harness.directOnly(false)
            screen.shows = id
            val ready = harness.ready()
            harness.manager.streamMounted(ready.plan.stream.url, null)
            harness.nowMs += 1_000
            harness.directOnly(true)
            until { screen.restarts.size == i + 1 }
        }
        onDefault { kotlinx.coroutines.delay(100) }
        assertEquals(listOf("s1", "s2", "s3"), screen.restarts)
        assertEquals(emptyList(), screen.stops)
    }

    @Test
    fun `a Local route that fails right after a restart the setting caused is restarted, not stopped`() = runTest {
        val harness = Harness(
            decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR), plan("s2", transport = MEDIA_TRANSPORT_REGULAR)),
            advice = MediaTransportAdvice.NotEligible,
        )
        val screen = Screen(harness.manager).apply { shows = "s1" }.also(harness.manager::attachDirectRecoveryTarget)
        harness.manager.streamMounted(harness.ready().plan.stream.url, null)
        harness.directOnly(true)
        until { screen.restarts.isNotEmpty() }
        // The restart's start plays on the Local route, which fails within 30 seconds: no restart was the route's.
        harness.advice = MediaTransportAdvice.LocalOnly
        harness.localRoute = coveringRoute
        onDefault { kotlinx.coroutines.delay(100) }
        screen.shows = "s2"
        harness.manager.streamMounted(harness.ready().plan.stream.url, coveringRoute.generation)
        harness.nowMs += 1_000
        harness.localRoute = null
        until { screen.restarts.size == 2 }
        assertEquals(listOf("s1", "s2"), screen.restarts)
        assertEquals(emptyList(), screen.stops)
    }

    @Test
    fun `Direct only to Automatic restarts nothing, on regular, Direct or the Local route`() = runTest {
        // The last: an Automatic device's marked play on the Local route, which Direct only lets play on there.
        for (kind in listOf("regular", "direct", "local route", "marked, on the local route")) {
            val onRoute = kind.endsWith("local route")
            val harness = when (kind) {
                "regular", "marked, on the local route" ->
                    Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), advice = MediaTransportAdvice.NotEligible)
                "direct" -> Harness(decisions(plan("s1")))
                else -> Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), advice = MediaTransportAdvice.LocalOnly)
            }
            if (onRoute) harness.localRoute = coveringRoute
            val marked = kind.startsWith("marked")
            if (!marked) harness.directOnly(true)
            onDefault { kotlinx.coroutines.delay(50) }
            val screen = Screen(harness.manager).apply { shows = "s1" }.also(harness.manager::attachDirectRecoveryTarget)
            // "regular": an attempt that never asked Silo Direct, which a Direct-only device does not judge.
            val ready = harness.ready(headerAuthenticatedMedia = kind != "regular")
            assertEquals(marked, ready.plan.unansweredScope != null, kind)
            harness.manager.streamMounted(ready.plan.stream.url, coveringRoute.generation.takeIf { onRoute })
            if (marked) harness.directOnly(true)
            onDefault { kotlinx.coroutines.delay(100) }
            assertEquals(emptyList(), screen.restarts + screen.stops, "$kind plays under Direct only")
            // A change of the setting, through the flow the manager follows.
            harness.directOnly(false)
            onDefault { kotlinx.coroutines.delay(100) }
            assertEquals(emptyList(), screen.restarts + screen.stops, kind)
            assertEquals(emptyList(), harness.stopped, kind)
        }
    }

    // The setting changed while other work of the session is in flight: the adopted plan is judged

    @Test
    fun `the setting changing while a start is in flight leaves its plan judged at adoption`() = runTest {
        val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), advice = MediaTransportAdvice.NotEligible)
        val screen = Screen(harness.manager).apply { shows = "s1" }.also(harness.manager::attachDirectRecoveryTarget)
        val reply = kotlinx.coroutines.CompletableDeferred<Unit>()
        harness.startGate = reply
        val start = async { harness.start() }
        until { harness.startBodies.size == 1 }
        assertTrue("media_transport" !in harness.startBodies.single(), "sent as an Automatic start")
        harness.directOnly(true)
        onDefault { kotlinx.coroutines.delay(100) }
        reply.complete(Unit)
        // Marked as sent: refused where it is adopted, never played over the regular path.
        assertEquals(org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR, assertIs<ApiResult.Error>(start.within()).error)
        assertEquals(listOf("s1"), harness.stopped)
        assertEquals(emptyList(), screen.restarts)
    }

    /** An Automatic play of s1, marked and mounted, whose next replan the server holds until the returned gate opens. */
    private suspend fun Harness.automaticPlayWithReplanHeld(): kotlinx.coroutines.CompletableDeferred<Unit> {
        manager.streamMounted(ready().plan.stream.url, null)
        return kotlinx.coroutines.CompletableDeferred<Unit>().also { replanGate = it }
    }

    @Test
    fun `the setting changing while the viewer's replan or a recovery is in flight restarts the play, and the replan's plan is refused where it is adopted`() = runTest {
        // A re-anchor's plan keeps the plan ID; the others get a new one.
        val operations: List<Pair<String, suspend PlaybackSessionManager.() -> ApiResult<*>>> = listOf(
            "quality pick" to {
                replanActiveVideoSession(classification = "quality_changed", positionSeconds = 10.0, audioTrackIndex = null, subtitleTrackIndex = null, qualityPreference = "1080p")
            },
            "audio pick" to {
                replanActiveVideoSession(classification = "audio_track_changed", positionSeconds = 10.0, audioTrackIndex = 1, subtitleTrackIndex = null)
            },
            "re-anchor" to { reanchorActiveVideoSession(positionSeconds = 45.0) },
            "reload after an error" to {
                replanActiveVideoSession(classification = "transport_stall", positionSeconds = 10.0, audioTrackIndex = null, subtitleTrackIndex = null)
            },
        )
        for ((name, operation) in operations) {
            val harness = Harness(
                ArrayDeque(listOf(decision(plan("s1", transport = MEDIA_TRANSPORT_REGULAR), seek = true))),
                replans = ArrayDeque(listOf(decision(plan("s1", planId = if (name == "re-anchor") "plan-s1" else "plan-r1", transport = MEDIA_TRANSPORT_REGULAR), seek = true))),
                advice = MediaTransportAdvice.NotEligible,
            )
            val screen = Screen(harness.manager).apply { shows = "s1" }.also(harness.manager::attachDirectRecoveryTarget)
            val reply = harness.automaticPlayWithReplanHeld()
            val inFlight = async { harness.manager.operation() }
            until { harness.replanBodies.size == 1 }
            harness.directOnly(true)
            // The plan on screen is judged at once, while the replan waits.
            until { screen.restarts.isNotEmpty() }
            reply.complete(Unit)
            // The replan's plan, of the same marked attempt, is refused where it would be adopted.
            assertEquals(org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR, assertIs<ApiResult.Error>(inFlight.within(), name).error, name)
            assertEquals(listOf("s1"), screen.restarts, name)
        }
    }

    // Round 4, item 1: the pair a check reads names the episode on screen at every moment

    @Test
    fun `every state a check can read between two writes names the episode on screen`() = runTest {
        val harness = Harness(
            decisions(*(1..3).map { plan("s$it", transport = MEDIA_TRANSPORT_REGULAR) }.toTypedArray()),
            replans = decisions(plan("s1", planId = "plan-r1", transport = MEDIA_TRANSPORT_REGULAR)),
            advice = MediaTransportAdvice.NotEligible,
        )
        harness.ready()
        // The plan on screen, read by the check as each write lands.
        val seen = Collections.synchronizedList(mutableListOf<String?>())
        harness.manager.betweenScreenWritesForTest = { seen += harness.manager.onScreenPlanIdForTest() }
        // A replan committed with its publication deferred, then rolled back.
        assertIs<ApiResult.Success<*>>(harness.manager.commitStagedVideoReplan(harness.stage(), deferPublication = true))
        assertEquals("plan-r1", harness.manager.activePlanForTest()?.planId)
        assertEquals(listOf("plan-s1"), seen.snapshot(), "commit")
        assertTrue(harness.manager.rollbackUnpublishedVideoSession("s1"))
        assertEquals(listOf("plan-s1", "plan-s1"), seen.snapshot(), "rollback of the commit")
        // A next item staged (the start's install), then rolled back.
        harness.ready(deferPublication = true)
        assertEquals("s2", harness.manager.activeSessionIdForTest())
        assertTrue(harness.manager.rollbackUnpublishedVideoSession("s2"))
        assertEquals(List(4) { "plan-s1" }, seen.snapshot(), "install and rollback")
        // Another staged, and the episode on screen stopped meanwhile: nothing on screen, never the staged one.
        harness.ready(deferPublication = true)
        harness.manager.stopSession("s1")
        assertEquals(List(5) { "plan-s1" } + listOf(null), seen.snapshot(), "stop of the episode on screen")
        assertEquals(null, harness.manager.onScreenPlanIdForTest())
    }

    @Test
    fun `a start whose first plan is replanned before its publication is deferred leaves the episode on screen the one judged`() = runTest {
        val needsReplan = plan("s2", transport = MEDIA_TRANSPORT_REGULAR).copy(runtimeCorrections = listOf("future_runtime_fix"))
        val harness = Harness(
            ArrayDeque(listOf(decision(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), decision(needsReplan))),
            replans = decisions(plan("s2", planId = "plan-r2", transport = MEDIA_TRANSPORT_REGULAR)),
            advice = MediaTransportAdvice.LocalOnly,
        )
        harness.opener.directOnly = true
        harness.localRoute = coveringRoute
        val playing = harness.ready()
        harness.manager.streamMounted(playing.plan.stream.url, coveringRoute.generation)
        // As the TV screen: it shows s1 while the next is staged, and takes a restart for s1 alone.
        val screen = Screen(harness.manager).apply { shows = "s1" }.also(harness.manager::attachDirectRecoveryTarget)
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        harness.replanGate = held
        val next = async { harness.start(deferPublication = true) }
        // s2 is the active attempt while its first plan's replan waits on the server.
        until { harness.replanBodies.size == 1 }
        assertEquals("s2", harness.manager.activeSessionIdForTest())
        assertEquals("plan-s1", harness.manager.onScreenPlanIdForTest())
        harness.localRoute = null
        until { screen.restarts.isNotEmpty() }
        onDefault { kotlinx.coroutines.delay(100) }
        assertEquals(listOf("s1"), screen.restarts)
        assertEquals(emptyList(), screen.stops)
        assertEquals(emptyList(), harness.stopped.snapshot(), "the staged session is not stopped for being staged")
        held.complete(Unit)
        next.within()
    }

    // Round 4, item 2: the episode on screen ended while another is staged, or after the screen moved on

    @Test
    fun `a screen that has moved on to the staged successor gets it judged on its own plan, and a fine one plays on`() = runTest {
        val harness = Harness(
            decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR), plan("s2")),
            advice = MediaTransportAdvice.NotEligible,
        )
        // As the TV screen once the successor is published and before the manager's confirmation:
        // it shows s2 and refuses a restart or a stop for s1.
        val screen = Screen(harness.manager).apply { shows = "s1" }.also(harness.manager::attachDirectRecoveryTarget)
        val playing = harness.ready()
        assertTrue(playing.plan.unansweredScope != null)
        harness.manager.streamMounted(playing.plan.stream.url, null)
        harness.advice = MediaTransportAdvice.Send(MEDIA_TRANSPORT_DIRECT, Binding)
        val next = harness.ready(deferPublication = true)
        screen.shows = "s2"
        // s1 is off the rule once Direct only; s2 is Direct.
        harness.directOnly(true)
        until { screen.stops.isNotEmpty() }
        onDefault { kotlinx.coroutines.delay(100) }
        assertEquals(listOf("s1"), screen.restarts)
        assertEquals(listOf("s1"), screen.stops)
        assertEquals(emptyList(), harness.stopped.snapshot(), "neither the successor nor, yet, its predecessor")
        // The confirmation goes through, judges s2 (fine), and ends s1 with it.
        assertTrue(harness.manager.confirmVideoSessionPublication("s2"))
        harness.manager.streamMounted(next.plan.stream.url, null)
        until { "s1" in harness.stopped.snapshot() }
        onDefault { kotlinx.coroutines.delay(100) }
        assertEquals(listOf("s1"), screen.restarts)
        assertEquals(listOf("s1"), screen.stops)
        assertEquals(listOf("s1"), harness.stopped.snapshot())
        assertEquals("s2", harness.manager.activeSessionIdForTest())
    }

    @Test
    fun `a screen that moved on to a successor off the rule gets it restarted once it is confirmed, and a rollback has its predecessor judged again`() = runTest {
        for (settle in listOf("confirm", "rollback")) {
            val harness = Harness(
                decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR), plan("s2", transport = MEDIA_TRANSPORT_REGULAR)),
                advice = MediaTransportAdvice.NotEligible,
            )
            val screen = Screen(harness.manager).apply { shows = "s1" }.also(harness.manager::attachDirectRecoveryTarget)
            harness.manager.streamMounted(harness.ready().plan.stream.url, null)
            harness.ready(deferPublication = true)
            screen.shows = "s2"
            harness.directOnly(true)
            until { screen.stops.isNotEmpty() }
            onDefault { kotlinx.coroutines.delay(100) }
            assertEquals(emptyList(), harness.stopped.snapshot(), settle)
            if (settle == "confirm") {
                assertTrue(harness.manager.confirmVideoSessionPublication("s2"))
                until { screen.restarts.size == 2 }
                assertEquals(listOf("s1", "s2"), screen.restarts, settle)
            } else {
                // The screen goes back to s1, whose plan is judged again.
                screen.shows = "s1"
                assertTrue(harness.manager.rollbackUnpublishedVideoSession("s2"))
                until { screen.restarts.size == 2 }
                assertEquals(listOf("s1", "s1"), screen.restarts, settle)
            }
        }
    }

    @Test
    fun `with no screen the episode on screen and what is staged over it are both stopped`() = runTest {
        val harness = Harness(
            decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR), plan("s2", transport = MEDIA_TRANSPORT_REGULAR)),
            advice = MediaTransportAdvice.NotEligible,
        )
        harness.manager.streamMounted(harness.ready().plan.stream.url, null)
        harness.ready(deferPublication = true)
        harness.directOnly(true)
        until { harness.stopped.snapshot().toSet() == setOf("s1", "s2") }
        assertFalse(harness.manager.confirmVideoSessionPublication("s2"))
    }

    // Round 4, item 5: a plan an Automatic device's start asked for, and Direct only to Automatic as the route drops

    @Test
    fun `a plan an Automatic device's start was answered regular for is restarted, not stopped, within 30 seconds of a route's restart`() = runTest {
        val harness = Harness(
            decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR), plan("s2", transport = MEDIA_TRANSPORT_REGULAR)),
            advice = MediaTransportAdvice.LocalOnly,
        )
        val screen = Screen(harness.manager).apply { shows = "s1" }.also(harness.manager::attachDirectRecoveryTarget)
        // A Direct-only play on the Local route, restarted when the route drops: the route's restart.
        harness.directOnly(true)
        harness.localRoute = coveringRoute
        onDefault { kotlinx.coroutines.delay(100) }
        harness.manager.streamMounted(harness.ready().plan.stream.url, coveringRoute.generation)
        harness.localRoute = null
        until { screen.restarts.isNotEmpty() }
        // Back to Automatic: a start the client answers regular, so its plan carries the answer, not the mark.
        harness.directOnly(false)
        harness.advice = MediaTransportAdvice.Send(MEDIA_TRANSPORT_REGULAR, Binding)
        screen.shows = "s2"
        val automatic = harness.ready()
        assertEquals(true, automatic.plan.directSource?.sentAutomatic)
        harness.manager.streamMounted(automatic.plan.stream.url, null)
        onDefault { kotlinx.coroutines.delay(100) }
        // Direct only again, 1 s after the route's restart; a route change's check reaches it first.
        harness.nowMs += 1_000
        harness.opener.directOnly = true
        harness.localRoute = otherRoute
        until { screen.restarts.size == 2 }
        onDefault { kotlinx.coroutines.delay(100) }
        assertEquals(listOf("s1", "s2"), screen.restarts)
        assertEquals(emptyList(), screen.stops)
    }

    @Test
    fun `Direct only to Automatic at the moment the Local route drops under a Local-only play restarts, stops and refuses nothing`() = runTest {
        val harness = playingOnLocalRoute(localOnly = true)
        val screen = Screen(harness.manager).apply { shows = "s1" }.also(harness.manager::attachDirectRecoveryTarget)
        harness.directOnlyChanges.value = true
        onDefault { kotlinx.coroutines.delay(100) }
        harness.manager.streamMounted(assertIs<PlaybackPlanV3>(harness.manager.activePlanForTest()).stream.url, coveringRoute.generation)
        onDefault { kotlinx.coroutines.delay(100) }
        // The setting and the route move together.
        harness.opener.directOnly = false
        harness.localRoute = null
        harness.directOnlyChanges.value = false
        onDefault { kotlinx.coroutines.delay(200) }
        assertEquals(emptyList(), screen.restarts + screen.stops)
        assertEquals(emptyList(), harness.stopped.snapshot())
        assertEquals("s1", harness.manager.activeSessionIdForTest())
    }

    // Round 5, item 4: a change while a deferred start's replan has failed at once

    @Test
    fun `a change while a deferred start's first replan fails at once is judged once the episode on screen is back`() = runTest {
        val needsReplan = plan("s2", transport = MEDIA_TRANSPORT_REGULAR).copy(runtimeCorrections = listOf("future_runtime_fix"))
        val harness = Harness(
            ArrayDeque(listOf(decision(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), decision(needsReplan))),
            replans = ArrayDeque(listOf(terminal("adaptation_unavailable", retryable = false))),
            advice = MediaTransportAdvice.NotEligible,
        )
        val screen = Screen(harness.manager).apply { shows = "s1" }.also(harness.manager::attachDirectRecoveryTarget)
        val playing = harness.ready()
        assertTrue(playing.plan.unansweredScope != null)
        harness.manager.streamMounted(playing.plan.stream.url, null)
        // The failed replan's stop of s2 waits on the server: no attempt is active meanwhile.
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        harness.stopGate = held
        val next = async { harness.start(deferPublication = true) }
        until { "s2" in harness.stopped.snapshot() }
        assertEquals(null, harness.manager.onScreenPlanIdForTest(), "the window")
        // Direct only inside the window: s1, off the Local route, is not judged yet.
        harness.directOnly(true)
        onDefault { kotlinx.coroutines.delay(100) }
        assertEquals(emptyList(), screen.restarts + screen.stops)
        held.complete(Unit)
        next.within()
        // s1 is the one on screen again, and judged.
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        until { screen.restarts.isNotEmpty() }
        assertEquals(listOf("s1"), screen.restarts)
    }

    // Round 5, item 5: a deferred start cancelled inside its replan leaves no hold

    @Test
    fun `a deferred start cancelled inside its replan puts the episode on screen back and ends its hold`() = runTest {
        val needsReplan = plan("s2", transport = MEDIA_TRANSPORT_REGULAR).copy(runtimeCorrections = listOf("future_runtime_fix"))
        val harness = Harness(
            ArrayDeque(listOf(decision(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), decision(needsReplan))),
            replans = decisions(plan("s2", planId = "plan-r2", transport = MEDIA_TRANSPORT_REGULAR)),
            advice = MediaTransportAdvice.NotEligible,
        )
        val playing = harness.ready()
        harness.manager.streamMounted(playing.plan.stream.url, null)
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        harness.replanGate = held
        val next = async { harness.start(deferPublication = true) }
        until { harness.replanBodies.size == 1 }
        assertEquals("s2", harness.manager.activeSessionIdForTest())
        // As TV at a Direct stop or restart: the start in flight is cancelled.
        next.cancel()
        onDefault { next.join() }
        held.complete(Unit)
        // The pair a reader sees: s1 is the active attempt again, on screen and not staged.
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals("plan-s1", harness.manager.onScreenPlanIdForTest())
        // So a screen that refuses s1 has it stopped here, as for any plan not staged over.
        val screen = Screen(harness.manager).apply { shows = "other" }.also(harness.manager::attachDirectRecoveryTarget)
        harness.directOnly(true)
        until { "s1" in harness.stopped.snapshot() }
        assertEquals(listOf("s1"), screen.stops)
    }

    @Test
    fun `a deferred start whose first plan is replanned keeps its replacement staged once it returns`() = runTest {
        val needsReplan = plan("s2", transport = MEDIA_TRANSPORT_REGULAR).copy(runtimeCorrections = listOf("future_runtime_fix"))
        val harness = Harness(
            ArrayDeque(listOf(decision(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), decision(needsReplan))),
            replans = decisions(plan("s2", planId = "plan-r2", transport = MEDIA_TRANSPORT_REGULAR)),
            advice = MediaTransportAdvice.NotEligible,
        )
        harness.ready()
        assertIs<ApiResult.Success<VideoSessionStartV3>>(harness.start(deferPublication = true))
        // The start's end leaves its hold: the replacement is the active attempt, s1 is on screen.
        assertEquals("s2", harness.manager.activeSessionIdForTest())
        assertEquals("plan-s1", harness.manager.onScreenPlanIdForTest())
        assertTrue(harness.manager.confirmVideoSessionPublication("s2"))
        assertEquals("plan-r2", harness.manager.onScreenPlanIdForTest())
    }

    // Round 6: a deferred start cancelled while no attempt is active. The stop it waits on there runs
    // to its end (NonCancellable), so the replan's own revert and check run before the hold's end:
    // this does not single out the check endHoldWithoutPublication makes, which no deterministic
    // cancellation point here reaches with a change still unjudged.

    @Test
    fun `a change while no attempt is active is judged when a deferred start is cancelled in that window`() = runTest {
        val needsReplan = plan("s2", transport = MEDIA_TRANSPORT_REGULAR).copy(runtimeCorrections = listOf("future_runtime_fix"))
        val harness = Harness(
            ArrayDeque(listOf(decision(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), decision(needsReplan))),
            replans = ArrayDeque(listOf(terminal("adaptation_unavailable", retryable = false))),
            advice = MediaTransportAdvice.NotEligible,
        )
        val screen = Screen(harness.manager).apply { shows = "s1" }.also(harness.manager::attachDirectRecoveryTarget)
        val playing = harness.ready()
        harness.manager.streamMounted(playing.plan.stream.url, null)
        // The failed replan's stop of s2 waits on the server: no attempt is active meanwhile.
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        harness.stopGate = held
        val next = async { harness.start(deferPublication = true) }
        until { "s2" in harness.stopped.snapshot() }
        assertEquals(null, harness.manager.onScreenPlanIdForTest(), "the window")
        // Direct only inside the window: s1, off the Local route, is not judged yet.
        harness.directOnly(true)
        onDefault { kotlinx.coroutines.delay(100) }
        assertEquals(emptyList(), screen.restarts + screen.stops)
        // As TV at a Direct stop or restart: the start is cancelled there, so only its hold's end runs.
        next.cancel()
        held.complete(Unit)
        onDefault { next.join() }
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        until { screen.restarts.isNotEmpty() }
        assertEquals(listOf("s1"), screen.restarts)
    }

    // Round 6, item 2: a Direct-only device's start Silo Direct gave no answer to is judged by rule 5

    @Test
    fun `a Direct-only start Silo Direct gave no answer to is refused off the Local route`() = runTest {
        for (watchParty in listOf(false, true)) for (route in listOf(null, otherRoute)) {
            val case = "party: $watchParty, route: $route"
            val harness = Harness(decisions(plan("s1", transport = MEDIA_TRANSPORT_REGULAR)), advice = MediaTransportAdvice.NotEligible)
            harness.opener.directOnly = true
            harness.localRoute = route
            val refused = assertIs<ApiResult.Error>(harness.start(watchParty = watchParty), case)
            assertEquals(org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR, refused.error, case)
            assertEquals(listOf("s1"), harness.stopped, case)
            assertEquals(1, harness.startBodies.size, "$case: no second start over regular")
        }
    }

    @Test
    fun `a Direct-only start Silo Direct gave no answer to plays on the Local route, and its restart follows the interval`() = runTest {
        for (watchParty in listOf(false, true)) {
            val case = "party: $watchParty"
            val harness = Harness(
                decisions(*(1..2).map { plan("s$it", transport = MEDIA_TRANSPORT_REGULAR) }.toTypedArray()),
                advice = MediaTransportAdvice.NotEligible,
            )
            harness.opener.directOnly = true
            val screen = Screen(harness.manager).also(harness.manager::attachDirectRecoveryTarget)
            suspend fun playThenDrop(after: Long) {
                harness.localRoute = coveringRoute
                onDefault { kotlinx.coroutines.delay(100) }
                val ready = harness.ready(watchParty = watchParty)
                kotlin.test.assertNotNull(ready.plan.localOnlyScope, case)
                kotlin.test.assertNull(ready.plan.unansweredScope, case)
                // Its stream may take the route, in a room too.
                assertTrue(streamMayTakeLocalRoute(inWatchParty = watchParty, ready.session.playbackPlan), case)
                harness.manager.streamMounted(ready.plan.stream.url, coveringRoute.generation)
                // Kept while the route carries it.
                onDefault { kotlinx.coroutines.delay(100) }
                harness.nowMs += after
                harness.localRoute = null
            }
            playThenDrop(0)
            until { screen.restarts.size == 1 }
            // Not a change of the setting: a route that fails again within the interval gets the stop.
            playThenDrop(PlaybackSessionManager.OFF_LOCAL_ROUTE_RESTART_INTERVAL_MS - 1)
            until { screen.stops.isNotEmpty() }
            assertEquals(listOf("s1"), screen.restarts, case)
            assertEquals(listOf("s2"), screen.stops, case)
        }
    }
}

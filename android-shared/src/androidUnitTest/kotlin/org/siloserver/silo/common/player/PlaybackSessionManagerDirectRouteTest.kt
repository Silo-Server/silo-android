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
     * every open returns new URLs (a new token), and opening a plan for a
     * session closes that session's previous route at once ([live]).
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

        override suspend fun open(plan: PlaybackPlanV3): RouteOpening {
            opened += plan.planId
            gate?.await()
            answers.removeFirstOrNull()?.let { return it(this, plan) }
            return gateway(plan)
        }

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
        override val isDirectOnly: Boolean get() = directOnly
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
        val startBodies = Collections.synchronizedList(mutableListOf<JsonObject>())
        val replanBodies = Collections.synchronizedList(mutableListOf<JsonObject>())
        val stopped = Collections.synchronizedList(mutableListOf<String>())
        val routeEvents = Collections.synchronizedList(mutableListOf<JsonObject>())
        /** The stored regular probe reading the next start may send. */
        var probeEstimate: Int? = null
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
                suspend fun body() = SiloJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                when {
                    path == "/api/v2/playback/capabilities" -> reply(
                        """{"installation_id":"11111111-1111-4111-8111-111111111111","revision":"1","state":"available","allowed":true,"protocol_versions":[3],"features":["sequenced_progress_v1","header_authenticated_media_v1","authorized_media_origins_v1"],"deliveries":["server_remux_hls"]}""",
                    )
                    path == "/api/v2/account/me" -> reply("""{"id":"account-1","username":"test","email":"","role":"user"}""")
                    path == "/api/v2/playback/start" -> { startBodies += body(); reply(wire(starts.removeFirst()), HttpStatusCode.Created) }
                    path.endsWith("/replan") -> { replanBodies += body(); reply(wire(replans.removeFirst())) }
                    path == "/api/v2/playback/route-events" -> {
                        val event = body()
                        routeEvents += event
                        reply("""{"event_id":${event["event_id"]},"outcome":"accepted"}""", HttpStatusCode.Accepted)
                    }
                    request.method == HttpMethod.Delete -> {
                        val stop = body()
                        stopped += path.substringAfterLast('/')
                        reply("""{"stop_id":${stop["stop_id"]},"outcome":"stopped"}""")
                    }
                    else -> error("Unexpected request ${request.method.value} $path")
                }
            },
        ) { install(ContentNegotiation) { json(SiloJson) } }
        private val sequenced = SequencedPlayback(
            PlaybackV2Api(client, ApiV2Gate.Unrestricted), identity, identity, journal,
            mediaTransport = PlaybackMediaTransport { asked++; advice },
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
        )

        suspend fun start(deferPublication: Boolean = false, watchParty: Boolean = false): ApiResult<VideoSessionStartV3> = manager.startVideoSessionV3(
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
            headerAuthenticatedMedia = true,
            watchParty = watchParty,
        )

        suspend fun ready(deferPublication: Boolean = false, watchParty: Boolean = false) =
            assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<VideoSessionStartV3>>(start(deferPublication, watchParty)).data)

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
    fun `a Direct replan the bundle cannot open fails like a lost network and leaves the playing plan`() = runTest {
        val harness = Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1")))
        harness.ready()
        harness.opener.answers += { RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable") }
        val staged = harness.stage()
        val failed = assertIs<ApiResult.NetworkError>(harness.manager.commitStagedVideoReplan(staged))
        // No message: whatever shows a network failure's detail shows nothing new.
        kotlin.test.assertNull(failed.exception.message)
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(emptyList(), harness.opener.closed)
        assertEquals(emptyList(), harness.stopped)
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

        assertTrue(harness.manager.rollbackUnpublishedVideoSession("s1"))

        assertEquals(listOf("plan-s1", "plan-r1", "plan-s1"), harness.opener.opened)
        val reopened = assertIs<VideoRouteReturn.Reopened>(harness.manager.takeRouteChange("s1"))
        val url = harness.opener.liveUrl("s1", path("s1"))
        assertEquals("http://127.0.0.1:41234/d/T3${path("s1")}", url)
        assertEquals(url, reopened.plan.stream.url)
        assertEquals(url, reopened.session.streamUrl)
        assertEquals(url, harness.manager.activePlanForTest()!!.stream.url)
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

        harness.manager.rollbackUnpublishedVideoSession("s1")

        // plan-r1's route still serves the session and the player is on it: the manager says so.
        assertEquals("plan-r1", harness.opener.live.getValue("s1").name)
        assertEquals("plan-r1", harness.manager.activePlanForTest()!!.planId)
        val playing = assertIs<VideoRouteReturn.Reopened>(harness.manager.takeRouteChange("s1"))
        assertEquals(committed.plan.stream.url, playing.plan.stream.url)
        // No recovery replan, and the replacement is not retired or stopped.
        assertEquals(emptyList(), harness.replanBodies.drop(1))
        assertEquals(listOf("plan-s1"), harness.opener.retired)
        assertEquals(emptyList(), harness.stopped)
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

    /** The screen: its recovery is the ordinary network-failure replan, off the test's thread as the player's is. */
    private class Screen(val manager: PlaybackSessionManager) : DirectRecoveryTarget {
        val recoveries = Collections.synchronizedList(mutableListOf<String>())
        val stops = Collections.synchronizedList(mutableListOf<String>())
        /** False: the screen does not start one (a recovery already runs). */
        var starts = true
        var result: kotlinx.coroutines.Deferred<ApiResult<VideoSessionStartV3>>? = null

        override suspend fun recoverForDirect(sessionId: String): Boolean {
            recoveries += sessionId
            if (!starts) return false
            result = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).async {
                manager.replanActiveVideoSession(
                    classification = "transport_stall",
                    positionSeconds = 10.0,
                    audioTrackIndex = null,
                    subtitleTrackIndex = null,
                )
            }
            return true
        }

        override suspend fun stopForDirect(sessionId: String): Boolean {
            stops += sessionId
            return true
        }
    }

    private suspend fun <T> onDefault(block: suspend () -> T): T =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { block() }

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
        val remounted = assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<VideoSessionStartV3>>(screen.result!!.await()).data)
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
        val remounted = assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<VideoSessionStartV3>>(screen.result!!.await()).data)
        assertEquals("plan-r1", remounted.plan.planId)
        assertEquals(MEDIA_TRANSPORT_REGULAR, remounted.plan.mediaTransport)
    }

    @Test
    fun `an attempt key that comes back is a loop only on the transport that failed`() {
        val attempted = listOf("v3:a", "v3:b")
        assertTrue(isReplanLoop("v3:a", attempted, MEDIA_TRANSPORT_DIRECT, MEDIA_TRANSPORT_DIRECT))
        assertTrue(isReplanLoop("v3:a", attempted, MEDIA_TRANSPORT_REGULAR, MEDIA_TRANSPORT_REGULAR))
        // A server that predates the field plans regular.
        assertTrue(isReplanLoop("v3:a", attempted, null, MEDIA_TRANSPORT_REGULAR))
        assertFalse(isReplanLoop("v3:a", attempted, MEDIA_TRANSPORT_REGULAR, MEDIA_TRANSPORT_DIRECT))
        assertFalse(isReplanLoop("v3:a", attempted, MEDIA_TRANSPORT_DIRECT, null))
        assertFalse(isReplanLoop("v3:c", attempted, MEDIA_TRANSPORT_DIRECT, MEDIA_TRANSPORT_DIRECT))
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
    fun `a replan action for a route no session plays, or with no screen, sends nothing`() = runTest {
        val harness = Harness(decisions(plan("s1")))
        harness.ready()
        val stranger = Route("plan-x", "T9", MEDIA_TRANSPORT_DIRECT, "gateway")
        assertEquals(DirectReplanOutcome.NOT_PLAYING, harness.manager.replanForDirect(stranger, MEDIA_TRANSPORT_REGULAR, false))
        assertEquals(DirectReplanOutcome.DECLINED, harness.manager.replanForDirect(harness.opener.live.getValue("s1"), MEDIA_TRANSPORT_REGULAR, false))
        val declining = Screen(harness.manager).apply { starts = false }
        harness.manager.attachDirectRecoveryTarget(declining)
        assertEquals(DirectReplanOutcome.DECLINED, harness.manager.replanForDirect(harness.opener.live.getValue("s1"), MEDIA_TRANSPORT_REGULAR, false))
        assertEquals(emptyList(), harness.replanBodies)
    }

    @Test
    fun `require_http11 from the action or the route pins the session's media to HTTP 1_1`() = runTest {
        // From the action.
        Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1", transport = MEDIA_TRANSPORT_REGULAR))).run {
            val ready = ready()
            assertEquals(false, manager.requiresHttp11(ready.plan.stream.url))
            val screen = Screen(manager).also(manager::attachDirectRecoveryTarget)
            onDefault { manager.replanForDirect(opener.live.getValue("s1"), MEDIA_TRANSPORT_REGULAR, requireHttp11 = true) }
            val remounted = assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<VideoSessionStartV3>>(screen.result!!.await()).data)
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
                    while (routeEvents.none { it["event"]?.jsonPrimitive?.content == "plan_summary" }) kotlinx.coroutines.delay(10)
                    routeEvents.first { it["event"]?.jsonPrimitive?.content == "plan_summary" }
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
            opener.answers += { RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable") }
            manager.commitStagedVideoReplan(stage())
            assertEquals(listOf("plan-s1"), opener.replacing)
            assertEquals(listOf("plan-s1"), opener.notReplacing)
            assertEquals("plan-s1", opener.live.getValue("s1").name)
        }
        // Its client closed during the open: the old route is gone, closed unreplaced.
        Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1"))).run {
            ready()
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
    fun `a seek recovery whose plan cannot open keeps the playing session and its route`() = runTest {
        val harness = Harness(
            ArrayDeque(listOf(decision(plan("s1"), seek = true))),
            replans = ArrayDeque(listOf(decision(plan("s1", planId = "plan-r1"), seek = true))),
        )
        harness.ready()
        harness.opener.answers += { RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable") }
        val failed = harness.manager.recoverActiveVideoSessionAfterSeek(positionSeconds = 30.0, classification = "seek_reanchor_failed")
        // As a lost network on an automatic device, with its action answered.
        assertIs<DirectPlanNotOpenedException>(assertIs<ApiResult.NetworkError>(failed).exception)
        assertEquals(listOf("plan-r1"), harness.opener.dismissed)
        assertEquals(emptyList(), harness.stopped)
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals("plan-s1", harness.opener.live.getValue("s1").name)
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
}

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
import kotlin.test.assertIs
import kotlin.test.assertTrue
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

    private class Route(val name: String, val token: String, override val mediaTransport: String, override val executor: String) : PlaybackRoute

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

        private fun goLive(plan: PlaybackPlanV3, transport: String, executor: String): Route {
            val route = Route(plan.planId, "T${++opens}", transport, executor)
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
                    path == "/api/v2/playback/route-events" ->
                        reply("""{"event_id":${body()["event_id"]},"outcome":"accepted"}""", HttpStatusCode.Accepted)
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
            serverFeatures = listOf(PLAYBACK_PLAN_V3_FEATURE, NEUTRAL_PLAYBACK_V3_CONTRACT_FEATURE, SEQUENCED_PROGRESS_FEATURE) +
                listOfNotNull(org.siloserver.silo.model.playback.SEEK_REANCHOR_V3_FEATURE.takeIf { seek }),
            outcome = PlaybackDecisionOutcome.PLAYABLE,
            sessionId = plan.sessionId,
            playbackPlan = plan,
        )

        fun decisions(vararg plans: PlaybackPlanV3) = ArrayDeque(plans.map(::decision))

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
        val reopened = assertIs<VideoRouteReturn.Reopened>(harness.manager.takeReturnedRoute("s1"))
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
    fun `a rollback whose plan cannot be opened again says so and hands out no dead URLs`() = runTest {
        val harness = Harness(decisions(plan("s1")), replans = decisions(plan("s1", planId = "plan-r1")))
        harness.ready()
        assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(harness.manager.commitStagedVideoReplan(harness.stage(), deferPublication = true))
        harness.opener.answers += { RouteOpening.Failed(notRunnable = false, reason = "closed") }

        assertTrue(harness.manager.rollbackUnpublishedVideoSession("s1"))

        assertEquals(VideoRouteReturn.Unavailable, harness.manager.takeReturnedRoute("s1"))
        // Nothing changed in the bundle: plan-r1's route still serves the session.
        assertEquals("plan-r1", harness.opener.live.getValue("s1").name)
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
        harness.opener.answers += { RouteOpening.Failed(notRunnable = true, reason = "plan_not_runnable", directOnly = true) }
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
}

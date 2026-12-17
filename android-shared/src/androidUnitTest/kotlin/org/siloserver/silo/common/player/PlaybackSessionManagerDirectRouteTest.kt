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
    private object Binding : MediaTransportBinding

    private class Route(val name: String, override val mediaTransport: String, override val executor: String) : PlaybackRoute

    /** Records opens and closes; answers each open from [answers] in turn, else opens a gateway route. */
    private class Opener : PlaybackRouteOpener {
        val opened = Collections.synchronizedList(mutableListOf<String>())
        val closed = Collections.synchronizedList(mutableListOf<String>())
        val dismissed = Collections.synchronizedList(mutableListOf<String>())
        val answers = ArrayDeque<(PlaybackPlanV3) -> RouteOpening>()

        override suspend fun open(plan: PlaybackPlanV3): RouteOpening {
            opened += plan.planId
            answers.removeFirstOrNull()?.let { return it(plan) }
            return gateway(plan)
        }

        override fun close(route: PlaybackRoute) {
            closed += (route as Route).name
        }

        override suspend fun dismissPlanActions(plan: PlaybackPlanV3) {
            dismissed += plan.planId
        }

        companion object {
            fun gateway(plan: PlaybackPlanV3) = RouteOpening.Opened(
                Route(plan.planId, plan.mediaTransport ?: MEDIA_TRANSPORT_REGULAR, "gateway"),
                plan.copy(stream = plan.stream.copy(url = "http://127.0.0.1:41234/d/T-${plan.planId}${plan.stream.url}")),
            )

            fun app(plan: PlaybackPlanV3) = RouteOpening.Opened(Route(plan.planId, MEDIA_TRANSPORT_REGULAR, "app"), plan)
        }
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
        advice: MediaTransportAdvice = MediaTransportAdvice.Send(MEDIA_TRANSPORT_DIRECT, Binding),
    ) {
        val opener = Opener()
        val startBodies = Collections.synchronizedList(mutableListOf<JsonObject>())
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
                    path.endsWith("/replan") -> reply(wire(replans.removeFirst()))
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
            mediaTransport = PlaybackMediaTransport { advice },
        ) { java.util.UUID.randomUUID().toString() }
        val manager = PlaybackSessionManager(
            playbackRepository = PlaybackRepository(sequenced),
            tokenManager = identity,
            pendingPublicationSettleTimeoutMs = PlaybackSessionManager.NEVER_SELF_HEAL,
            passthroughSuppression = PassthroughSuppressionScope.None,
            routes = opener,
        )

        suspend fun start(deferPublication: Boolean = false): ApiResult<VideoSessionStartV3> = manager.startVideoSessionV3(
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
        )

        suspend fun ready(deferPublication: Boolean = false) =
            assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<VideoSessionStartV3>>(start(deferPublication)).data)

        suspend fun stage(): StagedVideoReplan = assertIs<ApiResult.Success<StagedVideoReplan>>(
            manager.stageActiveVideoSessionReplan(
                classification = "video_decoder_failed",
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

        fun decision(plan: PlaybackPlanV3) = PlaybackDecisionResponseV3(
            protocolVersion = 3,
            serverFeatures = listOf(PLAYBACK_PLAN_V3_FEATURE, NEUTRAL_PLAYBACK_V3_CONTRACT_FEATURE, SEQUENCED_PROGRESS_FEATURE),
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
        assertEquals("http://127.0.0.1:41234/d/T-plan-s1/api/v2/playback/transcode/s1/master.m3u8", ready.plan.stream.url)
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
        assertEquals("http://127.0.0.1:41234/d/T-plan-r1/api/v2/playback/transcode/s1/master.m3u8", committed.plan.stream.url)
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
        assertIs<ApiResult.NetworkError>(harness.manager.commitStagedVideoReplan(staged))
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
        harness.opener.answers += { Opener.app(it) }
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
}

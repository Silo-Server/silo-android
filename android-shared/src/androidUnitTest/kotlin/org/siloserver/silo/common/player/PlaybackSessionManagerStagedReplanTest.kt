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
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.siloserver.silo.common.player.audio.PassthroughSuppressionRegistry
import org.siloserver.silo.common.player.audio.PassthroughSuppressionScope
import org.siloserver.silo.model.playback.AudioPassthroughCapabilities
import org.siloserver.silo.model.playback.ClientCodecCapabilities
import org.siloserver.silo.model.playback.ClientPlaybackContext
import org.siloserver.silo.model.playback.NEUTRAL_PLAYBACK_V3_CONTRACT_FEATURE
import org.siloserver.silo.model.playback.PLAYBACK_PLAN_V3_FEATURE
import org.siloserver.silo.model.playback.PlaybackDecisionOutcome
import org.siloserver.silo.model.playback.PlaybackDecisionResponseV3
import org.siloserver.silo.model.playback.PlaybackDelivery
import org.siloserver.silo.model.playback.PlaybackEffectiveRecipeV3
import org.siloserver.silo.model.playback.PlaybackEmbeddedSubtitleV3
import org.siloserver.silo.model.playback.PlaybackOutputContext
import org.siloserver.silo.model.playback.PlaybackPlanV3
import org.siloserver.silo.model.playback.PlaybackSourceDescriptorV3
import org.siloserver.silo.model.playback.PlaybackStreamProtocol
import org.siloserver.silo.model.playback.PlaybackStreamV3
import org.siloserver.silo.model.playback.PlaybackSubtitleArtifactV3
import org.siloserver.silo.model.playback.PlaybackSubtitleDecisionV3
import org.siloserver.silo.model.playback.PlaybackSubtitleHlsRenditionV3
import org.siloserver.silo.model.playback.PlaybackSubtitleInventoryHlsRenditionV3
import org.siloserver.silo.model.playback.PlaybackSubtitleInventoryItemV3
import org.siloserver.silo.model.playback.PlaybackSubtitleModeV3
import org.siloserver.silo.model.playback.PlaybackTerminalV3
import org.siloserver.silo.model.playback.PlaybackTrackIdentityV3
import org.siloserver.silo.model.playback.SUBTITLE_HLS_RENDITION_FAILED_CLASSIFICATION
import org.siloserver.silo.model.playback.SelectedPlaybackTracksV3
import org.siloserver.silo.model.playback.SubtitleFidelityPreference
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.AuthScopeAttributeKey
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.apiv2.PlaybackV2Api
import org.siloserver.silo.network.apiv2.SEQUENCED_PROGRESS_FEATURE
import org.siloserver.silo.repository.PlaybackJournalEntry
import org.siloserver.silo.repository.PlaybackJournalStore
import org.siloserver.silo.repository.PlaybackRepository
import org.siloserver.silo.repository.SequencedPlayback

class PlaybackSessionManagerStagedReplanTest {
    @Test
    fun `deferred confirmation registers predecessor orphan before releasing reset waiter`() {
        val source = File(
            "src/androidMain/kotlin/org/siloserver/silo/common/player/PlaybackSessionManager.kt",
        ).readText()
        val confirmation = source
            .substringAfter("suspend fun confirmVideoSessionPublication(")
            .substringBefore("suspend fun rollbackUnpublishedVideoSession(")

        // Every insertion goes through the bounded helper now, so the ledger
        // cannot grow without limit when stops keep failing.
        val orphanRegistration = confirmation.indexOf("rememberOrphanedSessionLocked(")
        val waiterRelease = confirmation.indexOf("pending.settled.complete(Unit)")
        val registeredCleanup = confirmation.indexOf(
            "scheduleRegisteredCommittedSessionCleanup(",
        )

        assertTrue(orphanRegistration >= 0)
        assertTrue(orphanRegistration < waiterRelease)
        assertTrue(registeredCleanup > waiterRelease)
    }

    @Test
    fun `deferred confirm cleanup concurrent with orphan drain loses no ledger entry`() =
        runTest {
            val firstCleanupEntered = CompletableDeferred<Unit>()
            val releaseFirstCleanup = CompletableDeferred<Unit>()
            val oldAttempts = AtomicInteger()
            val harness = Harness(
                startResponses = listOf(response(basePlan()), response(basePlan(sessionId = "s2", fileId = 84))),
                replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
                stopBehavior = { sessionId ->
                    if (sessionId == "s1" && oldAttempts.incrementAndGet() == 1) {
                        firstCleanupEntered.complete(Unit)
                        releaseFirstCleanup.await()
                    }
                },
            )
            harness.start()
            val replacement = harness.startReady(fileId = 84, deferPublication = true)
            assertEquals("s2", replacement.session.sessionId)

            assertTrue(harness.manager.confirmVideoSessionPublication("s2"))
            firstCleanupEntered.await()
            assertEquals(setOf("s1"), harness.manager.orphanedSessionIdsForTest())

            // stopSession drains the same orphan ledger while confirmation's
            // asynchronous cleanup still owns its first network attempt.
            val stop = async(start = CoroutineStart.UNDISPATCHED) { harness.manager.stopSession("s2") }
            assertFalse(stop.isCompleted)
            assertEquals(listOf("s1"), harness.stopAttempts)
            releaseFirstCleanup.complete(Unit)
            stop.await()
            withWallClockAwaitTimeout {
                while (harness.manager.orphanedSessionIdsForTest().isNotEmpty()) {
                    yield()
                }
            }

            assertEquals(1, oldAttempts.get())
            assertEquals(emptySet(), harness.manager.orphanedSessionIdsForTest())
            assertTrue("s1" in harness.stoppedSessions)
            assertTrue("s2" in harness.stoppedSessions)
        }

    @Test
    fun `staging replacement does not swap attempt or stop old session`() = runTest {
        val harness = Harness(
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
        )
        val original = harness.startReady()

        val staged = harness.manager.stageActiveVideoSessionReplan(
            classification = "subtitle_track_changed",
            positionSeconds = 42.0,
            audioTrackIndex = 0,
            subtitleTrackIndex = 4,
        )

        val candidate = assertIs<ApiResult.Success<StagedVideoReplan>>(staged).data
        assertEquals("s1", candidate.candidateSessionId)
        assertEquals("plan-s2", candidate.candidate.plan.planId)
        assertEquals(candidate.basePlaybackAttemptId, candidate.candidate.playbackAttemptId)
        assertEquals(original.playbackAttemptId, candidate.basePlaybackAttemptId)
        assertEquals(original.planAttemptId, candidate.basePlanAttemptId)
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(emptyList(), harness.stoppedSessions)
    }

    @Test
    fun stagedReplacementExposesTheOutputContextTheCandidateWasPlannedAgainst() = runTest {
        val harness = Harness(
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
        )
        harness.start()

        val staged = assertIs<ApiResult.Success<StagedVideoReplan>>(
            harness.manager.stageActiveVideoSessionReplan(
                classification = "output_route_changed",
                positionSeconds = 42.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 4,
                clientPlaybackContext = ClientPlaybackContext(
                    formFactor = "tv",
                    appVersion = "test",
                    output = PlaybackOutputContext(outputContextId = "11"),
                ),
            ),
        ).data

        assertEquals("11", staged.outputContextId)
        assertEquals(
            listOf(basePlan().planAttemptKey),
            harness.replanBodies.single()["attempted_plan_keys"]!!.jsonArray
                .map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun materialOutputRouteChangeRestartsFallbackHistory() = runTest {
        val harness = Harness(
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
        )
        harness.start()

        assertIs<ApiResult.Success<StagedVideoReplan>>(
            harness.manager.stageActiveVideoSessionReplan(
                classification = "output_route_changed",
                positionSeconds = 42.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 4,
                clientPlaybackContext = ClientPlaybackContext(
                    formFactor = "tv",
                    appVersion = "test",
                    output = PlaybackOutputContext(
                        outputContextId = "11",
                        sinkType = "hdmi",
                    ),
                ),
            ),
        )

        assertEquals(
            emptyList(),
            harness.replanBodies.single()["attempted_plan_keys"]!!.jsonArray
                .map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun pureNonMaterialOutputRouteChangeAdoptsInPlaceWithoutServerReplanOrSuppressionReset() = runTest {
        val begunAttempts = mutableListOf<String>()
        var suppressed = false
        val suppression = object : PassthroughSuppressionScope {
            override fun beginAttempt(key: String) {
                begunAttempts += key
                suppressed = false
            }

            override fun suppressForSinglePcmRetry(mime: String, channels: Int): Boolean {
                suppressed = true
                return true
            }
        }
        val harness = Harness(
            startResponses = listOf(response(sidecarPlan("s1"))),
            passthroughSuppression = suppression,
            replanResponse = { _, _ -> error("non-material route-only callback must not hit /replan") },
        )
        harness.start()
        assertTrue(harness.manager.trySingleLocalPcmRetry("audio/truehd", 8))
        assertTrue(suppressed)
        val attemptsBefore = begunAttempts.size

        // Same planning route (only outputContextId and spatializerEnabled differ) + same tracks/quality.
        val staged = assertIs<ApiResult.Success<StagedVideoReplan>>(
            harness.manager.stageActiveVideoSessionReplan(
                classification = "output_route_changed",
                positionSeconds = 42.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 4,
                clientPlaybackContext = ClientPlaybackContext(
                    formFactor = "tv",
                    appVersion = "test",
                    output = PlaybackOutputContext(
                        outputContextId = "12",
                        audioPassthrough = null,
                    ),
                ),
            ),
        ).data

        assertTrue(harness.replanBodies.isEmpty())
        assertTrue(staged.candidate.inPlace)
        assertEquals("12", staged.outputContextId)

        // Commit (deferred) and rollback must both keep PassthroughSuppressionScope intact.
        val committed = assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(
            harness.manager.commitStagedVideoReplan(staged, deferPublication = true),
        ).data
        assertTrue(committed.inPlace)
        assertEquals(attemptsBefore, begunAttempts.size)
        assertTrue(suppressed)

        assertTrue(harness.manager.rollbackUnpublishedVideoSession(committed.session.sessionId))
        assertEquals(attemptsBefore, begunAttempts.size)
        assertTrue(suppressed)

        // Immediate replan path (phone) also stays in-place with zero server request.
        val immediate = assertIs<ApiResult.Success<VideoSessionStartV3>>(
            harness.manager.replanActiveVideoSession(
                classification = "output_route_changed",
                positionSeconds = 42.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 4,
                clientPlaybackContext = ClientPlaybackContext(
                    formFactor = "mobile",
                    appVersion = "test",
                    output = PlaybackOutputContext(outputContextId = "13"),
                ),
            ),
        ).data
        val ready = assertIs<VideoSessionStartV3.Ready>(immediate)
        assertTrue(ready.inPlace)
        assertTrue(harness.replanBodies.isEmpty())
        assertEquals(attemptsBefore, begunAttempts.size)
        assertTrue(suppressed)
    }

    @Test
    fun materialOutputRouteChangeResetsPassthroughSuppressionOnCommit() = runTest {
        val begunAttempts = mutableListOf<String>()
        var suppressed = false
        val suppression = object : PassthroughSuppressionScope {
            override fun beginAttempt(key: String) {
                begunAttempts += key
                suppressed = false
            }

            override fun suppressForSinglePcmRetry(mime: String, channels: Int): Boolean {
                suppressed = true
                return true
            }
        }
        val nextPlan = basePlan("s1").copy(planId = "plan-s2", planAttemptKey = "v3:test:s2")
        val harness = Harness(
            passthroughSuppression = suppression,
            replanResponse = { _, _ -> response(nextPlan) },
        )
        harness.start()
        assertTrue(harness.manager.trySingleLocalPcmRetry("audio/truehd", 8))
        assertTrue(suppressed)

        val staged = assertIs<ApiResult.Success<StagedVideoReplan>>(
            harness.manager.stageActiveVideoSessionReplan(
                classification = "output_route_changed",
                positionSeconds = 42.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = null,
                clientPlaybackContext = ClientPlaybackContext(
                    formFactor = "tv",
                    appVersion = "test",
                    output = PlaybackOutputContext(
                        outputContextId = "11",
                        sinkType = "hdmi",
                    ),
                ),
            ),
        ).data
        assertFalse(staged.candidate.inPlace)
        assertEquals(1, harness.replanBodies.size)

        assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(
            harness.manager.commitStagedVideoReplan(staged),
        )
        assertFalse(suppressed)
        assertEquals(nextPlan.planAttemptKey, begunAttempts.last())
    }

    @Test
    fun activeVideoAttemptMatchesOutputRouteRespectsPlanningFieldsSessionAndSettlement() = runTest {
        val harness = Harness(
            startResponses = listOf(response(basePlan("s1")), response(basePlan("s2", fileId = 84))),
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
        )
        harness.start(deferPublication = true)
        val samePlanningOutput = PlaybackOutputContext(
            outputContextId = "99",
            audioPassthrough = null,
        )
        // Unsettled deferred publication must never suppress a route change.
        assertFalse(harness.manager.activeVideoAttemptMatchesOutputRoute(samePlanningOutput, sessionId = "s1"))

        assertTrue(harness.manager.confirmVideoSessionPublication("s1"))
        assertTrue(harness.manager.activeVideoAttemptMatchesOutputRoute(samePlanningOutput, sessionId = "s1"))
        assertFalse(harness.manager.activeVideoAttemptMatchesOutputRoute(samePlanningOutput, sessionId = "other"))
        assertFalse(
            harness.manager.activeVideoAttemptMatchesOutputRoute(
                samePlanningOutput.copy(
                    sinkType = "hdmi",
                    audioPassthrough = AudioPassthroughCapabilities(passthroughCodecs = listOf("ac3"), maxChannels = 6),
                ),
                sessionId = "s1",
            ),
        )
    }

    @Test
    fun `commit replaces plan once without stopping the session`() = runTest {
        val harness = Harness(
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
        )
        harness.start()
        val staged = assertIs<ApiResult.Success<StagedVideoReplan>>(
            harness.manager.stageActiveVideoSessionReplan(
                classification = "subtitle_track_changed",
                positionSeconds = 42.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 4,
            ),
        ).data

        val committed = harness.manager.commitStagedVideoReplan(staged)

        assertEquals(
            "s1",
            assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(committed).data.session.sessionId,
        )
        assertEquals("plan-s2", assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(committed).data.plan.planId)
        assertEquals(staged.basePlaybackAttemptId, committed.data.playbackAttemptId)
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(emptyList(), harness.stoppedSessions)

        val consumed = harness.manager.commitStagedVideoReplan(staged)
        assertEquals(409, assertIs<ApiResult.Error>(consumed).code)
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(emptyList(), harness.stoppedSessions)
    }

    @Test
    fun `native failure retry waits for publication rollback and preserves explicit subtitle index`() = runTest {
        val native = replanPlan("s2").let { plan ->
            plan.copy(
                delivery = PlaybackDelivery.ORIGINAL_HTTP,
                stream = PlaybackStreamV3(
                    url = "/api/v2/stream/s1",
                    protocol = PlaybackStreamProtocol.HTTP_PROGRESSIVE,
                    container = "mp4",
                    mimeType = "video/mp4",
                ),
                source = PlaybackSourceDescriptorV3(mediaFileId = 42, container = "mp4"),
                subtitle = plan.subtitle.copy(
                    mode = PlaybackSubtitleModeV3.RENDER,
                    artifact = null,
                    embedded = PlaybackEmbeddedSubtitleV3(streamIndex = 7, containerTrackId = "19"),
                    inventory = plan.subtitle.inventory.map { it.copy(codec = "mov_text") },
                ),
            )
        }
        val harness = Harness(
            replanResponse = { index, _ ->
                response(if (index == 0) native else replanPlan("s3"))
            },
        )
        harness.start()
        val stagedNative = harness.stageSidecar()
        assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(
            harness.manager.commitStagedVideoReplan(stagedNative, deferPublication = true),
        )

        // Enter the real publication barrier before checking the HTTP count.
        // A TV callback that retries before settling its native owner waits here.
        val retry = async(start = CoroutineStart.UNDISPATCHED) {
            harness.manager.replanActiveVideoSession(
                classification = "subtitle_embedded_failed",
                positionSeconds = 43.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 4,
            )
        }
        assertFalse(retry.isCompleted)
        assertEquals(listOf("s1"), harness.replanBaseSessions)
        assertTrue(harness.manager.rollbackUnpublishedVideoSession("s1"))

        val recovered = assertIs<ApiResult.Success<VideoSessionStartV3>>(retry.await()).data
        assertEquals("s1", assertIs<VideoSessionStartV3.Ready>(recovered).session.sessionId)
        assertEquals(listOf("s1", "s1"), harness.replanBaseSessions)
        val request = harness.replanBodies[1]
        assertEquals("subtitle_embedded_failed", request["failure"]!!.jsonObject["classification"]!!.jsonPrimitive.content)
        val subtitle = request["selected_tracks"]!!.jsonObject["subtitle"]!!.jsonObject
        assertEquals(4, subtitle["index"]!!.jsonPrimitive.int)
        assertEquals("file:42:subtitle:4", subtitle["id"]!!.jsonPrimitive.content)
        assertEquals(emptyList(), harness.stoppedSessions)
    }

    @Test
    fun `deferred staged commit rollback restores base and unblocks replan from base`() = runTest {
        val harness = Harness(
            replanResponse = { index, _ ->
                response(replanPlan(planId = if (index == 0) "s2" else "s3"))
            },
        )
        val renderedBase = harness.startReady()
        val replacement = harness.stageSidecar()

        assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(
            harness.manager.commitStagedVideoReplan(
                staged = replacement,
                deferPublication = true,
            ),
        )
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(emptyList(), harness.stoppedSessions)

        val reverseMutation = async {
            harness.manager.stageActiveVideoSessionReplan(
                classification = "decoder_failure",
                positionSeconds = 43.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 4,
            )
        }
        yield()
        assertFalse(reverseMutation.isCompleted)
        assertEquals(listOf("s1"), harness.replanBaseSessions)

        harness.manager.rollbackUnpublishedVideoSession("s1")
        val stagedFromBase =
            assertIs<ApiResult.Success<StagedVideoReplan>>(reverseMutation.await()).data

        assertEquals("s1", stagedFromBase.candidateSessionId)
        assertEquals(listOf("s1", "s1"), harness.replanBaseSessions)
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(emptyMap(), harness.stoppedSessions.groupingBy { it }.eachCount())

        val serverCursor = replacement.candidate
        val secondRequest = harness.replanBodies[1]
        assertEquals(serverCursor.plan.planId, secondRequest["failed_plan_id"]!!.jsonPrimitive.content)
        assertEquals(serverCursor.planAttemptId, secondRequest["plan_attempt_id"]!!.jsonPrimitive.content)
        assertEquals(serverCursor.planAttemptKey, secondRequest["plan_attempt_key"]!!.jsonPrimitive.content)
        assertEquals(
            listOf(serverCursor.planAttemptKey),
            secondRequest["attempted_plan_keys"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(1, secondRequest["attempt_count"]!!.jsonPrimitive.int)

        val failureEvent = harness.awaitRouteEvent("plan_failed", renderedBase.plan.planId)
        assertEquals(renderedBase.planAttemptId, failureEvent["plan_attempt_id"]!!.jsonPrimitive.content)
        assertEquals(renderedBase.planAttemptKey, failureEvent["plan_attempt_key"]!!.jsonPrimitive.content)
    }

    @Test
    fun `deferred staged confirmation retains replacement without stopping the session`() = runTest {
        val harness = Harness(
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
        )
        harness.start()
        val replacement = harness.stageSidecar()

        assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(
            harness.manager.commitStagedVideoReplan(
                staged = replacement,
                deferPublication = true,
            ),
        )
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(emptyList(), harness.stoppedSessions)

        harness.manager.confirmVideoSessionPublication("s1")
        harness.manager.confirmVideoSessionPublication("s1")

        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(emptyMap(), harness.stoppedSessions.groupingBy { it }.eachCount())
    }

    @Test
    fun `committed predecessor cleanup can be owned and awaited by the caller scope`() = runTest {
        val cleanupEntered = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        val harness = Harness(
            startResponses = listOf(response(basePlan()), response(basePlan(sessionId = "s2", fileId = 84))),
            committedSessionCleanupScope = backgroundScope,
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
            stopBehavior = {
                cleanupEntered.complete(Unit)
                releaseCleanup.await()
            },
        )
        harness.start()
        val replacement = harness.startReady(fileId = 84, deferPublication = true)
        assertEquals("s2", replacement.session.sessionId)

        assertTrue(harness.manager.confirmVideoSessionPublication("s2"))
        assertEquals(emptyList(), harness.stoppedSessions)

        cleanupEntered.await()

        assertEquals(emptyList(), harness.stoppedSessions)
        releaseCleanup.complete(Unit)
        harness.awaitStopped("s1")

        assertEquals(listOf("s1"), harness.stoppedSessions)
        assertEquals("s2", harness.manager.activeSessionIdForTest())
    }

    @Test
    fun `fresh start confirmation returns without waiting for cancellable predecessor cleanup`() = runTest {
        val cleanupEntered = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        val harness = Harness(
            startResponses = listOf(response(basePlan()), response(basePlan(sessionId = "s2", fileId = 84))),
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
            stopBehavior = {
                cleanupEntered.complete(Unit)
                releaseCleanup.await()
            },
        )
        harness.start()
        val replacement = harness.startReady(fileId = 84, deferPublication = true)

        val commit = async { harness.manager.confirmVideoSessionPublication("s2") }
        cleanupEntered.await()

        assertTrue(
            commit.isCompleted,
            "Once the active attempt swaps, old-session cleanup must not keep commit cancellable.",
        )
        assertTrue(commit.await())
        assertEquals("s2", replacement.session.sessionId)
        assertEquals("s2", harness.manager.activeSessionIdForTest())

        releaseCleanup.cancel(CancellationException("cleanup cancelled"))
    }

    @Test
    fun `throwing predecessor cleanup cannot escape fresh start confirmation`() = runTest {
        val cleanupEntered = CompletableDeferred<Unit>()
        val harness = Harness(
            startResponses = listOf(response(basePlan()), response(basePlan(sessionId = "s2", fileId = 84))),
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
            stopBehavior = {
                cleanupEntered.complete(Unit)
                throw AssertionError("old-session cleanup exploded")
            },
        )
        harness.start()
        val replacement = harness.startReady(fileId = 84, deferPublication = true)

        val committed = harness.manager.confirmVideoSessionPublication("s2")

        assertTrue(committed)
        assertEquals("s2", replacement.session.sessionId)
        assertEquals("s2", harness.manager.activeSessionIdForTest())
        cleanupEntered.await()
    }

    @Test
    fun `failed bounded cleanup remains orphaned until later stop drains it`() = runTest {
        val oldAttempts = AtomicInteger()
        val harness = Harness(
            committedSessionCleanupScope = backgroundScope,
            startResponses = listOf(response(basePlan()), response(basePlan(sessionId = "s2", fileId = 84))),
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
            stopBehavior = { sessionId ->
                if (sessionId == "s1" && oldAttempts.incrementAndGet() <= 6) {
                    throw IllegalStateException("transient delete failure")
                }
            },
        )
        harness.start()
        harness.start(fileId = 84, deferPublication = true)

        assertTrue(harness.manager.confirmVideoSessionPublication("s2"))
        backgroundScope.coroutineContext[Job]!!.children.toList().forEach { it.join() }
        assertEquals(6, oldAttempts.get())
        assertEquals(setOf("s1"), harness.manager.orphanedSessionIdsForTest())
        assertEquals(emptyList(), harness.stoppedSessions)

        harness.manager.stopSession("s2")

        assertEquals(7, oldAttempts.get())
        assertEquals(1, harness.stopBodies.filterIndexed { index, _ -> harness.stopAttempts[index] == "s1" }.distinct().size)
        assertTrue("s1" in harness.stoppedSessions)
        assertTrue("s2" in harness.stoppedSessions)
    }

    @Test
    fun `cancelled cleanup is eventually drained by content reset`() = runTest {
        val oldAttempts = AtomicInteger()
        val harness = Harness(
            startResponses = listOf(
                response(basePlan(sessionId = "s1", fileId = 42)),
                response(basePlan(sessionId = "s2", fileId = 63)),
                response(basePlan(sessionId = "s3", fileId = 84)),
            ),
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
            stopBehavior = { sessionId ->
                if (sessionId == "s1" && oldAttempts.incrementAndGet() == 1) {
                    throw CancellationException("cleanup cancelled")
                }
            },
        )
        harness.start(fileId = 42)
        harness.start(fileId = 63, deferPublication = true)
        assertTrue(harness.manager.confirmVideoSessionPublication("s2"))
        harness.awaitStopAttempts("s1", count = 1)

        harness.start(fileId = 84)

        assertTrue(oldAttempts.get() >= 2)
        assertTrue("s1" in harness.stoppedSessions)
        assertEquals("s3", harness.manager.activeSessionIdForTest())
    }

    @Test
    fun `candidate stop exception cannot skip requested stop and is retained for drain`() = runTest {
        val candidateAttempts = AtomicInteger()
        val harness = Harness(
            startResponses = listOf(response(basePlan()), response(basePlan(sessionId = "s2", fileId = 84))),
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
            stopBehavior = { sessionId ->
                if (sessionId == "s2" && candidateAttempts.incrementAndGet() <= 3) {
                    throw IllegalStateException("candidate stop failed")
                }
            },
        )
        harness.start()
        harness.start(fileId = 84, deferPublication = true)

        assertIs<ApiResult.Success<Unit>>(harness.manager.stopSession("s1"))

        assertTrue("s1" in harness.stoppedSessions)
        assertTrue("s2" in harness.stoppedSessions)
        assertEquals(4, candidateAttempts.get())
        assertEquals(listOf("s2", "s2", "s2", "s1", "s2"), harness.stopAttempts)
        assertEquals(1, harness.stopBodies.filterIndexed { index, _ -> harness.stopAttempts[index] == "s2" }.distinct().size)
    }

    @Test
    fun `requested stop failure still drains prior orphan`() = runTest {
        val oldAttempts = AtomicInteger()
        val requestedAttempts = AtomicInteger()
        val harness = Harness(
            committedSessionCleanupScope = backgroundScope,
            startResponses = listOf(response(basePlan()), response(basePlan(sessionId = "s2", fileId = 84))),
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
            stopBehavior = { sessionId ->
                when {
                    sessionId == "s1" && oldAttempts.incrementAndGet() <= 6 ->
                        throw IllegalStateException("old cleanup failed")
                    sessionId == "s2" && requestedAttempts.incrementAndGet() == 1 ->
                        throw CancellationException("requested stop cancelled locally")
                }
            },
        )
        harness.start()
        harness.start(fileId = 84, deferPublication = true)
        assertTrue(harness.manager.confirmVideoSessionPublication("s2"))
        backgroundScope.coroutineContext[Job]!!.children.toList().forEach { it.join() }
        assertEquals(6, oldAttempts.get())
        assertEquals(setOf("s1"), harness.manager.orphanedSessionIdsForTest())
        assertEquals(emptyList(), harness.stoppedSessions)

        assertFailsWith<CancellationException> { harness.manager.stopSession("s2") }

        assertEquals(7, oldAttempts.get())
        assertEquals(1, harness.stopBodies.filterIndexed { index, _ -> harness.stopAttempts[index] == "s1" }.distinct().size)
        assertTrue("s1" in harness.stoppedSessions)
        assertTrue("s2" in harness.stoppedSessions)
    }

    @Test
    fun `caller cancellation waits for contained cleanup then rethrows cancellation`() = runTest {
        val candidateEntered = CompletableDeferred<Unit>()
        val releaseCandidate = CompletableDeferred<Unit>()
        val harness = Harness(
            startResponses = listOf(response(basePlan()), response(basePlan(sessionId = "s2", fileId = 84))),
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
            stopBehavior = { sessionId ->
                if (sessionId == "s2") {
                    candidateEntered.complete(Unit)
                    releaseCandidate.await()
                }
            },
        )
        harness.start()
        harness.start(fileId = 84, deferPublication = true)

        val stopJob = launch {
            harness.manager.stopSession("s1")
        }
        candidateEntered.await()
        stopJob.cancel(CancellationException("caller stopped"))
        releaseCandidate.complete(Unit)
        stopJob.join()

        assertTrue(stopJob.isCancelled)
        assertTrue("s1" in harness.stoppedSessions)
        assertTrue("s2" in harness.stoppedSessions)
    }

    @Test
    fun `discard consumes handle without stopping the shared session`() = runTest {
        val harness = Harness(
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
        )
        harness.start()
        val staged = assertIs<ApiResult.Success<StagedVideoReplan>>(
            harness.manager.stageActiveVideoSessionReplan(
                classification = "subtitle_track_changed",
                positionSeconds = 42.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 4,
            ),
        ).data

        harness.manager.discardStagedVideoReplan(staged)
        harness.manager.discardStagedVideoReplan(staged)

        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(emptyList(), harness.stoppedSessions)
        assertEquals(
            409,
            assertIs<ApiResult.Error>(harness.manager.commitStagedVideoReplan(staged)).code,
        )
        assertEquals(emptyList(), harness.stoppedSessions)
    }

    @Test
    fun `suspended replacement rollback releases publication before serialized cleanup`() = runTest {
        val firstStopStarted = CompletableDeferred<Unit>()
        val releaseFirstStop = CompletableDeferred<Unit>()
        val harness = Harness(
            startResponses = listOf(response(basePlan()), response(basePlan("s2", 84)), response(basePlan("s3", 126))),
            replanResponse = { _, _ -> error("No replan expected") },
            stopBehavior = { sessionId ->
                if (sessionId == "s2") {
                    firstStopStarted.complete(Unit)
                    releaseFirstStop.await()
                }
            },
        )
        harness.start()
        harness.start(84, deferPublication = true)
        val rollback = async { harness.manager.rollbackUnpublishedVideoSession("s2") }
        firstStopStarted.await()
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertFalse(harness.manager.confirmVideoSessionPublication("s2"))
        val next = async(start = CoroutineStart.UNDISPATCHED) { harness.start(126, deferPublication = true) }
        assertFalse(next.isCompleted)
        assertEquals(listOf("s2"), harness.stopAttempts)
        releaseFirstStop.complete(Unit)
        assertTrue(rollback.await())
        next.await()
        assertEquals("s3", harness.manager.activeSessionIdForTest())
        assertEquals(listOf("s2"), harness.stoppedSessions)
        harness.manager.rollbackUnpublishedVideoSession("s3")
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(listOf("s2", "s3"), harness.stoppedSessions)
    }

    @Test
    fun `stale handle cannot replace newer committed candidate`() = runTest {
        val harness = Harness(
            replanResponse = { index, _ ->
                response(replanPlan(planId = if (index == 0) "s2" else "s3"))
            },
        )
        harness.start()
        val first = harness.stageSidecar()
        val second = harness.stageSidecar()

        val committed = assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(
            harness.manager.commitStagedVideoReplan(second),
        ).data
        assertEquals(second.candidate.plan.planId, committed.plan.planId)
        assertEquals(second.candidate.planAttemptId, committed.planAttemptId)
        val stale = harness.manager.commitStagedVideoReplan(first)

        assertEquals(409, assertIs<ApiResult.Error>(stale).code)
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(
            emptyMap(), harness.stoppedSessions.groupingBy { it }.eachCount(),
        )
    }

    @Test
    fun `content reset invalidates staged handle`() = runTest {
        val harness = Harness(
            startResponses = listOf(
                response(basePlan(sessionId = "s1", fileId = 42)),
                response(basePlan(sessionId = "s3", fileId = 84)),
            ),
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
        )
        harness.start(fileId = 42)
        val staged = harness.stageSidecar()

        harness.start(fileId = 84)
        val stale = harness.manager.commitStagedVideoReplan(staged)

        assertEquals(409, assertIs<ApiResult.Error>(stale).code)
        assertEquals("s3", harness.manager.activeSessionIdForTest())
        assertEquals(emptyList(), harness.stoppedSessions)
    }

    @Test
    fun `burn in candidate commits without sidecar artifact`() = runTest {
        val harness = Harness(
            replanResponse = { _, _ ->
                response(
                    replanPlan(planId = "s2").copy(
                        subtitle = PlaybackSubtitleDecisionV3(
                            mode = PlaybackSubtitleModeV3.BURN_IN,
                            trackId = subtitleTrackId(fileId = 42, index = 4),
                            inventory = subtitleInventory(
                                fileId = 42,
                                sessionId = "s1",
                                maxIndex = 4,
                                burnInIndex = 4,
                            ),
                        ),
                    ),
                )
            },
        )
        harness.start()

        val staged = harness.stageSidecar()
        val committed = harness.manager.commitStagedVideoReplan(staged)

        assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(committed)
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(emptyList(), harness.stoppedSessions)
    }

    @Test
    fun `a replan that keeps the playing stream is marked for adoption in place`() = runTest {
        fun everyTrack(selected: Int?) = basePlan("s1").copy(
            planId = "plan-r$selected",
            planAttemptKey = "v3:test:r$selected",
            selectedTracks = SelectedPlaybackTracksV3(
                audio = audioTrack(fileId = 42),
                subtitle = selected?.let { PlaybackTrackIdentityV3(subtitleTrackId(fileId = 42, index = it), it) },
            ),
            subtitle = PlaybackSubtitleDecisionV3(
                mode = if (selected == null) PlaybackSubtitleModeV3.OFF else PlaybackSubtitleModeV3.RENDER,
                trackId = selected?.let { subtitleTrackId(fileId = 42, index = it) },
                hlsRendition = selected?.let {
                    PlaybackSubtitleHlsRenditionV3("subs", "Track $it", "vtt", "text/vtt", index = it + 1)
                },
                inventory = subtitleInventory(fileId = 42, sessionId = "s1", maxIndex = 4).map {
                    it.copy(
                        hlsRendition = PlaybackSubtitleInventoryHlsRenditionV3(
                            "subs",
                            "Track ${it.combinedIndex}",
                            it.combinedIndex + 1,
                        ),
                    )
                },
            ),
        )
        val harness = Harness(
            startResponses = listOf(response(everyTrack(3))),
            replanResponse = { index, _ ->
                response(if (index == 0) everyTrack(4) else replanPlan("sidecar"))
            },
        )
        harness.start()

        val switch = harness.stageSidecar()
        assertTrue(switch.candidate.inPlace, "another rendition of the same stream")
        assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(harness.manager.commitStagedVideoReplan(switch))
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(emptyList(), harness.stoppedSessions)

        // A sidecar answer needs the player to mount it.
        assertFalse(harness.stageSidecar().candidate.inPlace)
    }

    @Test
    fun `only a subtitle pick is adopted in place`() = runTest {
        val harness = Harness(replanResponse = { _, _ -> response(basePlan("s1").copy(planId = "plan-q", planAttemptKey = "v3:test:q")) })
        harness.start()

        // The server answered a quality change on the identical transport.
        val quality = assertIs<ApiResult.Success<StagedVideoReplan>>(
            harness.manager.stageActiveVideoSessionReplan(
                classification = "quality_changed",
                positionSeconds = 42.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = null,
                qualityPreference = "720p-medium",
            ),
        ).data
        assertFalse(quality.candidate.inPlace)
    }

    @Test
    fun `hls rendition candidate commits without sidecar artifact`() = runTest {
        val harness = Harness(
            replanResponse = { _, _ -> response(renditionPlan("s2")) },
        )
        harness.start()

        val staged = harness.stageSidecar()
        val committed = assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(
            harness.manager.commitStagedVideoReplan(staged),
        ).data

        val selected = committed.session.subtitleUrls!!.single { it.index == 4 }
        assertEquals("subs", selected.hlsRendition?.groupId)
        assertEquals("", selected.url)
        assertEquals(emptyList(), harness.stoppedSessions)
    }

    @Test
    fun `copy remux rendition candidate commits without sidecar artifact`() = runTest {
        val harness = Harness(
            replanResponse = { _, _ ->
                response(renditionPlan("s2", delivery = PlaybackDelivery.SERVER_REMUX_HLS))
            },
        )
        harness.start()

        val staged = harness.stageSidecar()
        val committed = assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(
            harness.manager.commitStagedVideoReplan(staged),
        ).data

        assertEquals(PlaybackDelivery.SERVER_REMUX_HLS, committed.plan.delivery)
        val selected = committed.session.subtitleUrls!!.single { it.index == 4 }
        assertEquals("subs", selected.hlsRendition?.groupId)
        assertEquals("", selected.url)
        assertEquals(emptyList(), harness.stoppedSessions)
    }

    @Test
    fun `off candidate that still carries a rendition is rejected`() = runTest {
        val harness = Harness(
            replanResponse = { _, _ ->
                response(
                    renditionPlan("s2").let { plan ->
                        plan.copy(
                            selectedTracks = plan.selectedTracks.copy(subtitle = null),
                            subtitle = plan.subtitle.copy(mode = PlaybackSubtitleModeV3.OFF, trackId = null),
                        )
                    },
                )
            },
        )
        harness.start()

        val staged = harness.manager.stageActiveVideoSessionReplan(
            classification = "subtitle_track_changed",
            positionSeconds = 42.0,
            audioTrackIndex = 0,
            subtitleTrackIndex = null,
        )

        assertIs<ApiResult.Error>(staged)
        assertEquals("s1", harness.manager.activeSessionIdForTest())
    }

    @Test
    fun `rendition failure recovers through failure recovery for the sidecar plan`() = runTest {
        val harness = Harness(
            replanResponse = { index, _ -> response(if (index == 0) renditionPlan("s2") else replanPlan("s3")) },
        )
        harness.start()
        assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(
            harness.manager.commitStagedVideoReplan(harness.stageSidecar()),
        )

        val recovered = assertIs<ApiResult.Success<VideoSessionStartV3>>(
            harness.manager.replanActiveVideoSession(
                classification = SUBTITLE_HLS_RENDITION_FAILED_CLASSIFICATION,
                positionSeconds = 43.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 4,
            ),
        ).data

        val ready = assertIs<VideoSessionStartV3.Ready>(recovered)
        assertEquals(sidecarArtifact("s1", 4), ready.plan.subtitle.artifact)
        val request = harness.replanBodies[1]
        assertEquals("failure_recovery", request["operation"]!!.jsonPrimitive.content)
        assertEquals(
            SUBTITLE_HLS_RENDITION_FAILED_CLASSIFICATION,
            request["failure"]!!.jsonObject["classification"]!!.jsonPrimitive.content,
        )
        assertTrue(
            "v3:test:rendition-s2" in request["attempted_plan_keys"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(4, request["selected_tracks"]!!.jsonObject["subtitle"]!!.jsonObject["index"]!!.jsonPrimitive.int)
        assertEquals(emptyList(), harness.stoppedSessions)
    }

    @Test
    fun `rejected rendition recovery keeps the healthy session`() = runTest {
        val harness = Harness(
            replanResponse = { index, _ ->
                if (index == 0) response(renditionPlan("s2")) else response(renditionPlan("s2"))
            },
        )
        harness.start()
        assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(
            harness.manager.commitStagedVideoReplan(harness.stageSidecar()),
        )

        // The server repeating the failed plan is a loop. A subtitle retry
        // reports it as an error rather than a terminal that ends playback.
        val result = harness.manager.replanActiveVideoSession(
            classification = SUBTITLE_HLS_RENDITION_FAILED_CLASSIFICATION,
            positionSeconds = 43.0,
            audioTrackIndex = 0,
            subtitleTrackIndex = 4,
        )

        assertIs<ApiResult.Error>(result)
        assertEquals("s1", harness.manager.activeSessionIdForTest())
    }

    @Test
    fun `sidecar candidate without artifact is rejected`() = runTest {
        val harness = Harness(
            replanResponse = { _, _ ->
                response(
                    replanPlan(planId = "s2").copy(
                        subtitle = PlaybackSubtitleDecisionV3(
                            mode = PlaybackSubtitleModeV3.CONVERT,
                            trackId = subtitleTrackId(fileId = 42, index = 4),
                            artifact = null,
                            inventory = subtitleInventory(
                                fileId = 42,
                                sessionId = "s1",
                                maxIndex = 4,
                            ),
                        ),
                    ),
                )
            },
        )
        harness.start()

        val staged = harness.manager.stageActiveVideoSessionReplan(
            classification = "subtitle_track_changed",
            positionSeconds = 42.0,
            audioTrackIndex = 0,
            subtitleTrackIndex = 4,
        )

        assertIs<ApiResult.Error>(staged)
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(emptyList(), harness.stoppedSessions)
    }

    @Test
    fun `sidecar candidate for another server index is rejected`() = runTest {
        val harness = Harness(
            replanResponse = { _, _ ->
                response(
                    replanPlan(planId = "s2").copy(
                        selectedTracks = SelectedPlaybackTracksV3(
                            audio = audioTrack(fileId = 42),
                            subtitle = PlaybackTrackIdentityV3(
                                id = subtitleTrackId(fileId = 42, index = 5),
                                index = 5,
                            ),
                        ),
                        subtitle = PlaybackSubtitleDecisionV3(
                            mode = PlaybackSubtitleModeV3.RENDER,
                            trackId = subtitleTrackId(fileId = 42, index = 5),
                            artifact = sidecarArtifact(sessionId = "s1", index = 5),
                            inventory = subtitleInventory(
                                fileId = 42,
                                sessionId = "s1",
                                maxIndex = 5,
                            ),
                        ),
                    ),
                )
            },
        )
        harness.start()

        val staged = harness.manager.stageActiveVideoSessionReplan(
            classification = "subtitle_track_changed",
            positionSeconds = 42.0,
            audioTrackIndex = 0,
            subtitleTrackIndex = 4,
        )

        assertIs<ApiResult.Error>(staged)
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(emptyList(), harness.stoppedSessions)
    }

    @Test
    fun `sidecar identity may be remapped when server adapts to another edition`() = runTest {
        val remapped = replanPlan(planId = "s2").copy(
            requestedMediaFileId = 42,
            effectiveMediaFileId = 84,
            selectedTracks = SelectedPlaybackTracksV3(
                audio = audioTrack(fileId = 84),
                subtitle = PlaybackTrackIdentityV3(
                    id = subtitleTrackId(fileId = 84, index = 1),
                    index = 1,
                ),
            ),
            subtitle = PlaybackSubtitleDecisionV3(
                mode = PlaybackSubtitleModeV3.CONVERT,
                trackId = subtitleTrackId(fileId = 84, index = 1),
                artifact = sidecarArtifact(sessionId = "s1", index = 1),
                inventory = subtitleInventory(
                    fileId = 84,
                    sessionId = "s1",
                    maxIndex = 1,
                ),
            ),
        )
        val harness = Harness(replanResponse = { _, _ -> response(remapped) })
        harness.start()

        val staged = harness.manager.stageActiveVideoSessionReplan(
            classification = "decoder_failure",
            positionSeconds = 42.0,
            audioTrackIndex = 0,
            subtitleTrackIndex = 4,
        )

        val candidate = assertIs<ApiResult.Success<StagedVideoReplan>>(staged).data.candidate
        assertEquals(84, candidate.plan.effectiveMediaFileId)
        assertEquals("file:84:subtitle:1", candidate.plan.selectedTracks.subtitle?.id)
    }

    @Test
    fun `quality change may move to another edition that has no subtitles`() = runTest {
        val noSubtitles = replanPlan(planId = "s2").copy(
            requestedMediaFileId = 42,
            effectiveMediaFileId = 84,
            selectedTracks = SelectedPlaybackTracksV3(audio = audioTrack(fileId = 84)),
            subtitle = PlaybackSubtitleDecisionV3(mode = PlaybackSubtitleModeV3.OFF),
        )
        val harness = Harness(replanResponse = { _, _ -> response(noSubtitles) })
        harness.start()

        val staged = harness.manager.stageActiveVideoSessionReplan(
            classification = "quality_changed",
            positionSeconds = 42.0,
            audioTrackIndex = 0,
            subtitleTrackIndex = 4,
            qualityPair = PlaybackQualityPair("720p-high", 4_000),
        )

        val handle = assertIs<ApiResult.Success<StagedVideoReplan>>(staged).data
        val candidate = handle.candidate
        assertEquals(84, candidate.plan.effectiveMediaFileId)
        assertEquals(null, candidate.plan.selectedTracks.subtitle)

        assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(harness.manager.commitStagedVideoReplan(handle))
        val pick = harness.manager.activeVideoPickedQuality("720p-high")
        assertEquals(4_000, startBandwidthCapKbps("720p-high", fileId = 84, pick, saved = 2_000))
        assertEquals(2_000, startBandwidthCapKbps("720p-high", fileId = 42, pick, saved = 2_000))

        // Retry repeats the original request, unlike an explicit switch back to file 42.
        val retry = requireNotNull(pick).forRetry()
        assertEquals(42, retry.fileId)
        assertEquals(4_000, startBandwidthCapKbps("720p-high", fileId = 42, retry, saved = 2_000))
        assertEquals(2_000, startBandwidthCapKbps("720p-high", fileId = 99, retry, saved = 2_000))
    }

    @Test
    fun `subtitle pick is refused when another edition turns subtitles off`() = runTest {
        val noSubtitles = replanPlan(planId = "s2").copy(
            requestedMediaFileId = 42,
            effectiveMediaFileId = 84,
            selectedTracks = SelectedPlaybackTracksV3(audio = audioTrack(fileId = 84)),
            subtitle = PlaybackSubtitleDecisionV3(mode = PlaybackSubtitleModeV3.OFF),
        )
        val harness = Harness(replanResponse = { _, _ -> response(noSubtitles) })
        harness.start()

        val staged = harness.manager.stageActiveVideoSessionReplan(
            classification = "subtitle_track_changed",
            positionSeconds = 42.0,
            audioTrackIndex = 0,
            subtitleTrackIndex = 4,
        )

        assertIs<ApiResult.Error>(staged)
        assertEquals("s1", harness.manager.activeSessionIdForTest())
    }

    @Test
    fun `immediate replan wrapper stages and commits replacement`() = runTest {
        val harness = Harness(
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
        )
        harness.start()

        val replanned = harness.manager.replanActiveVideoSession(
            classification = "subtitle_track_changed",
            positionSeconds = 42.0,
            audioTrackIndex = 0,
            subtitleTrackIndex = 4,
        )

        assertEquals(
            "s1",
            assertIs<VideoSessionStartV3.Ready>(
                assertIs<ApiResult.Success<VideoSessionStartV3>>(replanned).data,
            ).session.sessionId,
        )
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(emptyList(), harness.stoppedSessions)
    }

    @Test
    fun `content start rejects stage registration until replacement is installed`() = runTest {
        val replacementEntered = CompletableDeferred<Unit>()
        val releaseReplacement = CompletableDeferred<Unit>()
        val starts = listOf(
            response(basePlan(sessionId = "s1", fileId = 42)),
            response(basePlan(sessionId = "s3", fileId = 84)),
        )
        val harness = Harness(
            startResponses = starts,
            startResponseOverride = { index ->
                if (index == 1) {
                    replacementEntered.complete(Unit)
                    releaseReplacement.await()
                }
                starts[index]
            },
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
        )
        harness.start(fileId = 42)

        val replacement = async { harness.start(fileId = 84) }
        replacementEntered.await()
        val duringReset = harness.manager.stageActiveVideoSessionReplan(
            classification = "subtitle_track_changed",
            positionSeconds = 42.0,
            audioTrackIndex = 0,
            subtitleTrackIndex = 4,
        )
        releaseReplacement.complete(Unit)
        replacement.await()

        assertEquals("content_reset_in_progress", assertIs<ApiResult.Error>(duringReset).error)
        assertEquals(emptyList(), harness.replanBodies)
        assertEquals("s3", harness.manager.activeSessionIdForTest())
        assertEquals(emptyList(), harness.stoppedSessions)
    }

    @Test
    fun `unpublished replacement rollback restores predecessor and stops replacement once`() = runTest {
        val harness = Harness(
            startResponses = listOf(
                response(basePlan(sessionId = "s1", fileId = 42)),
                response(basePlan(sessionId = "s3", fileId = 84)),
            ),
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
        )
        harness.start(fileId = 42)
        harness.start(fileId = 84, deferPublication = true)

        harness.manager.rollbackUnpublishedVideoSession("s3")
        harness.manager.rollbackUnpublishedVideoSession("s3")

        assertEquals("s1", harness.manager.activeSessionIdForTest())
        harness.awaitStopped("s3")
        assertEquals(mapOf("s3" to 1), harness.stoppedSessions.groupingBy { it }.eachCount())
    }

    @Test
    fun `default terminal fresh start clears prior active attempt`() = runTest {
        val harness = Harness(
            startResponses = listOf(
                response(basePlan(sessionId = "s1", fileId = 42)),
                terminalResponse(
                    sessionId = "s3",
                    reason = "adaptation_unavailable",
                    message = "No compatible route.",
                ),
            ),
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
        )
        harness.start(fileId = 42)

        harness.start(fileId = 84)

        assertEquals(null, harness.manager.activeSessionIdForTest())
        assertEquals(mapOf("s3" to 1), harness.stoppedSessions.groupingBy { it }.eachCount())
    }

    @Test
    fun `deferred terminal fresh start preserves prior active attempt`() = runTest {
        val harness = Harness(
            startResponses = listOf(
                response(basePlan(sessionId = "s1", fileId = 42)),
                terminalResponse(
                    sessionId = "s3",
                    reason = "adaptation_unavailable",
                    message = "No compatible route.",
                ),
            ),
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
        )
        harness.start(fileId = 42)

        harness.start(fileId = 84, deferPublication = true)

        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(mapOf("s3" to 1), harness.stoppedSessions.groupingBy { it }.eachCount())
        assertFalse(harness.manager.rollbackUnpublishedVideoSession("s3"))
    }

    @Test
    fun deferredUnexecutableFreshStartTerminalReplanRestoresPriorActiveAttempt() = runTest {
        val harness = Harness(
            startResponses = listOf(
                response(basePlan(sessionId = "s1", fileId = 42)),
                response(
                    basePlan(sessionId = "s3", fileId = 84).copy(
                        runtimeCorrections = listOf("future_runtime_fix"),
                    ),
                ),
            ),
            replanResponse = { _, _ ->
                terminalResponse(
                    sessionId = "s3",
                    reason = "adaptation_unavailable",
                    message = "No compatible route.",
                )
            },
        )
        harness.start(fileId = 42)

        harness.start(fileId = 84, deferPublication = true)

        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(
            mapOf("s3" to 1),
            harness.stoppedSessions.groupingBy { it }.eachCount(),
        )
    }

    @Test
    fun `confirming replacement retains it and stops predecessor once`() = runTest {
        val harness = Harness(
            startResponses = listOf(
                response(basePlan(sessionId = "s1", fileId = 42)),
                response(basePlan(sessionId = "s3", fileId = 84)),
            ),
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
        )
        harness.start(fileId = 42)
        harness.start(fileId = 84, deferPublication = true)

        harness.manager.confirmVideoSessionPublication("s3")
        harness.manager.confirmVideoSessionPublication("s3")

        assertEquals("s3", harness.manager.activeSessionIdForTest())
        harness.awaitStopped("s1")
        assertEquals(mapOf("s1" to 1), harness.stoppedSessions.groupingBy { it }.eachCount())
    }

    @Test
    fun `reverse mutation waits for unpublished replacement rollback then stages from predecessor`() = runTest {
        val harness = Harness(
            startResponses = listOf(
                response(basePlan(sessionId = "s1", fileId = 42)),
                response(basePlan(sessionId = "s3", fileId = 84)),
            ),
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
        )
        harness.start(fileId = 42)
        harness.start(fileId = 84, deferPublication = true)

        val reverseMutation = async {
            harness.manager.stageActiveVideoSessionReplan(
                classification = "output_route_changed",
                positionSeconds = 42.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 4,
            )
        }
        yield()

        assertFalse(reverseMutation.isCompleted)
        assertEquals(emptyList(), harness.replanBaseSessions)

        harness.manager.rollbackUnpublishedVideoSession("s3")
        val staged = assertIs<ApiResult.Success<StagedVideoReplan>>(reverseMutation.await()).data

        assertEquals("s1", staged.candidateSessionId)
        assertEquals("plan-s2", staged.candidate.plan.planId)
        assertEquals(listOf("s1"), harness.replanBaseSessions)
        assertEquals("s1", harness.manager.activeSessionIdForTest())
    }

    @Test
    fun `new content start waits for unresolved replacement settlement and preserves predecessor`() =
        runTest {
        val harness = Harness(
            startResponses = listOf(
                response(basePlan(sessionId = "s1", fileId = 42)),
                response(basePlan(sessionId = "s3", fileId = 84)),
                response(basePlan(sessionId = "s4", fileId = 126)),
            ),
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
        )
        harness.start(fileId = 42)
        harness.start(fileId = 84, deferPublication = true)
        val nextStart = async {
            harness.start(fileId = 126, deferPublication = true)
        }
        yield()

        assertFalse(nextStart.isCompleted)
        assertEquals("s3", harness.manager.activeSessionIdForTest())

        assertTrue(harness.manager.rollbackUnpublishedVideoSession("s3"))
        nextStart.await()

        harness.awaitStopped("s3")
        assertEquals("s4", harness.manager.activeSessionIdForTest())

        harness.manager.rollbackUnpublishedVideoSession("s4")
        harness.awaitStopped("s4")

        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(
            mapOf("s3" to 1, "s4" to 1),
            harness.stoppedSessions.groupingBy { it }.eachCount(),
        )
    }

    @Test
    fun `a start still completes when a deferred publication is never settled`() = runTest {
        val harness = Harness(
            startResponses = listOf(
                response(basePlan()),
                response(basePlan(sessionId = "s9", fileId = 43)),
            ),
            pendingPublicationSettleTimeoutMs =
                PlaybackSessionManager.PENDING_PUBLICATION_SETTLE_TIMEOUT_MS,
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
        )
        harness.start()
        val replacement = harness.stageSidecar()
        assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(
            harness.manager.commitStagedVideoReplan(
                staged = replacement,
                deferPublication = true,
            ),
        )

        // Deliberately leave the publication unresolved. Production must
        // eventually roll it back so a later content start cannot wedge.
        harness.start(fileId = 43)

        assertEquals("s9", harness.manager.activeSessionIdForTest())
        assertEquals(
            emptyMap(),
            harness.stoppedSessions.groupingBy { it }.eachCount(),
            "the abandoned publication should be rolled back exactly once",
        )
        assertFalse(harness.manager.rollbackUnpublishedVideoSession("s1"))
        assertFalse(harness.manager.confirmVideoSessionPublication("s1"))
        assertEquals(
            emptyMap(),
            harness.stoppedSessions.groupingBy { it }.eachCount(),
            "late settlement must not issue a second stop",
        )
    }

    @Test
    fun `stopping unpublished replacement is an idempotent rollback to predecessor`() = runTest {
        val harness = Harness(
            startResponses = listOf(
                response(basePlan(sessionId = "s1", fileId = 42)),
                response(basePlan(sessionId = "s3", fileId = 84)),
            ),
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
        )
        harness.start(fileId = 42)
        harness.start(fileId = 84, deferPublication = true)

        harness.manager.stopSession("s3")
        harness.manager.rollbackUnpublishedVideoSession("s3")

        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(mapOf("s3" to 1), harness.stoppedSessions.groupingBy { it }.eachCount())
    }

    @Test
    fun `stopping predecessor clears unresolved replacement and stops both once`() = runTest {
        val harness = Harness(
            startResponses = listOf(
                response(basePlan(sessionId = "s1", fileId = 42)),
                response(basePlan(sessionId = "s3", fileId = 84)),
            ),
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
        )
        harness.start(fileId = 42)
        harness.start(fileId = 84, deferPublication = true)

        harness.manager.stopSession("s1")

        assertEquals(null, harness.manager.activeSessionIdForTest())
        assertEquals(
            mapOf("s1" to 1, "s3" to 1),
            harness.stoppedSessions.groupingBy { it }.eachCount(),
        )
        assertFalse(harness.manager.confirmVideoSessionPublication("s3"))
        assertFalse(harness.manager.rollbackUnpublishedVideoSession("s3"))
        assertEquals(
            mapOf("s1" to 1, "s3" to 1),
            harness.stoppedSessions.groupingBy { it }.eachCount(),
        )
    }

    @Test
    fun `stop invalidates every staged plan and stops their shared session once`() = runTest {
        val harness = Harness(
            replanResponse = { index, _ ->
                response(replanPlan(planId = if (index == 0) "s2" else "s3"))
            },
        )
        harness.start()
        val first = harness.stageSidecar()
        val second = harness.stageSidecar()

        harness.manager.stopSession("s1")

        assertEquals(null, harness.manager.activeSessionIdForTest())
        assertEquals(
            mapOf("s1" to 1),
            harness.stoppedSessions.groupingBy { it }.eachCount(),
        )
        assertEquals(409, assertIs<ApiResult.Error>(harness.manager.commitStagedVideoReplan(first)).code)
        assertEquals(409, assertIs<ApiResult.Error>(harness.manager.commitStagedVideoReplan(second)).code)
        assertEquals(
            mapOf("s1" to 1),
            harness.stoppedSessions.groupingBy { it }.eachCount(),
        )
    }

    @Test
    fun `stopping replacement invalidates a stale older plan handle`() = runTest {
        val harness = Harness(
            replanResponse = { index, _ ->
                response(replanPlan(planId = if (index == 0) "s2" else "s3"))
            },
        )
        harness.start()
        val stale = harness.stageSidecar()
        val replacement = harness.stageSidecar()
        assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(
            harness.manager.commitStagedVideoReplan(replacement),
        )

        harness.manager.stopSession("s1")

        assertEquals(null, harness.manager.activeSessionIdForTest())
        assertEquals(
            mapOf("s1" to 1),
            harness.stoppedSessions.groupingBy { it }.eachCount(),
        )
        assertEquals(
            409,
            assertIs<ApiResult.Error>(harness.manager.commitStagedVideoReplan(stale)).code,
        )
        assertEquals(
            mapOf("s1" to 1),
            harness.stoppedSessions.groupingBy { it }.eachCount(),
        )
    }

    @Test
    fun `delayed stop for stale session leaves active staged transaction untouched`() = runTest {
        val harness = Harness(
            startResponses = listOf(response(basePlan()), response(basePlan("s2", 84))),
            replanResponse = { _, _ -> response(replanPlan("candidate", sessionId = "s2")) },
        )
        harness.start()
        harness.start(84, deferPublication = true)
        assertTrue(harness.manager.confirmVideoSessionPublication("s2"))
        harness.awaitStopped("s1")
        val stagedFromS2 = harness.stageSidecar()

        harness.manager.stopSession("s1")

        assertEquals("s2", harness.manager.activeSessionIdForTest())
        assertEquals(mapOf("s1" to 1), harness.stoppedSessions.groupingBy { it }.eachCount())

        assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(
            harness.manager.commitStagedVideoReplan(stagedFromS2),
        )
        assertEquals("s2", harness.manager.activeSessionIdForTest())
        assertEquals(
            mapOf("s1" to 1),
            harness.stoppedSessions.groupingBy { it }.eachCount(),
        )
    }

    @Test
    fun `stale stop and staged discard preserve the current session`() = runTest {
        val harness = Harness(
            startResponses = listOf(response(basePlan()), response(basePlan("s2", 84))),
            replanResponse = { _, _ -> response(replanPlan("candidate", sessionId = "s2")) },
        )
        harness.start()
        harness.start(84, deferPublication = true)
        assertTrue(harness.manager.confirmVideoSessionPublication("s2"))
        harness.awaitStopped("s1")
        val stagedFromS2 = harness.stageSidecar()

        harness.manager.stopSession("s1")

        assertEquals("s2", harness.manager.activeSessionIdForTest())
        assertEquals(mapOf("s1" to 1), harness.stoppedSessions.groupingBy { it }.eachCount())

        harness.manager.discardStagedVideoReplan(stagedFromS2)

        assertEquals("s2", harness.manager.activeSessionIdForTest())
        assertEquals(
            mapOf("s1" to 1),
            harness.stoppedSessions.groupingBy { it }.eachCount(),
        )
    }

    @Test
    fun `concurrent immediate replans serialize through both stage and commit`() = runTest {
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val harness = Harness(
            replanResponse = { index, _ ->
                if (index == 0) {
                    firstEntered.complete(Unit)
                    releaseFirst.await()
                }
                response(replanPlan(planId = if (index == 0) "s2" else "s3"))
            },
        )
        harness.start()

        val first = async {
            harness.manager.replanActiveVideoSession(
                classification = "subtitle_track_changed",
                positionSeconds = 42.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 4,
            )
        }
        firstEntered.await()
        val second = async {
            harness.manager.replanActiveVideoSession(
                classification = "subtitle_track_changed",
                positionSeconds = 43.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 4,
            )
        }
        repeat(3) { yield() }
        releaseFirst.complete(Unit)

        assertIs<ApiResult.Success<VideoSessionStartV3>>(first.await())
        assertIs<ApiResult.Success<VideoSessionStartV3>>(second.await())
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(
            emptyMap(), harness.stoppedSessions.groupingBy { it }.eachCount(),
        )
    }

    @Test
    fun `native subtitle recovery rejection keeps the active session usable for another retry`() = runTest {
        val rejectedResponses = listOf(
            terminalResponse("s1", "adaptation_unavailable", "No subtitle route."),
            response(replanPlan(planId = "s2")).copy(protocolVersion = 2),
            response(replanPlan(planId = "s2").copy(runtimeCorrections = listOf("future_runtime_fix"))),
        )
        for (rejectedResponse in rejectedResponses) {
            val harness = Harness(
                replanResponse = { index, _ ->
                    if (index == 0) rejectedResponse else response(replanPlan(planId = "s3"))
                },
            )
            harness.start()

            val rejected = harness.manager.replanActiveVideoSession(
                classification = "subtitle_embedded_failed",
                positionSeconds = 42.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 4,
            )

            assertIs<ApiResult.Error>(rejected)
            assertEquals("s1", harness.manager.activeSessionIdForTest())
            assertEquals(emptyList(), harness.stoppedSessions)

            val retried = harness.manager.replanActiveVideoSession(
                classification = "subtitle_embedded_failed",
                positionSeconds = 43.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 4,
            )
            assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<VideoSessionStartV3>>(retried).data)
                assertEquals("s1", harness.manager.activeSessionIdForTest())
            assertEquals(emptyMap(), harness.stoppedSessions.groupingBy { it }.eachCount())
        }
    }

    @Test
    fun `immediate terminal response preserves typed outcome and teardown`() = runTest {
        val harness = Harness(
            replanResponse = { index, _ ->
                if (index == 0) {
                    response(replanPlan(planId = "s2"))
                } else {
                    terminalResponse(
                        sessionId = "s1",
                        reason = "adaptation_unavailable",
                        message = "No compatible route.",
                    )
                }
            },
        )
        harness.start()
        val staged = harness.stageSidecar()

        val result = harness.manager.replanActiveVideoSession(
            classification = "player_failure",
            positionSeconds = 42.0,
            audioTrackIndex = 0,
            subtitleTrackIndex = null,
        )

        val terminal = assertIs<VideoSessionStartV3.Terminal>(
            assertIs<ApiResult.Success<VideoSessionStartV3>>(result).data,
        )
        assertEquals("adaptation_unavailable", terminal.reason)
        assertEquals(null, harness.manager.activeSessionIdForTest())
        assertEquals(
            mapOf("s1" to 1),
            harness.stoppedSessions.groupingBy { it }.eachCount(),
        )

        harness.manager.stopSession("s1")

        assertEquals(
            mapOf("s1" to 1),
            harness.stoppedSessions.groupingBy { it }.eachCount(),
        )
        assertEquals(
            409,
            assertIs<ApiResult.Error>(harness.manager.commitStagedVideoReplan(staged)).code,
        )
        assertEquals(
            mapOf("s1" to 1),
            harness.stoppedSessions.groupingBy { it }.eachCount(),
        )
    }

    @Test
    fun `staged terminal response rejects candidate but keeps active attempt`() = runTest {
        val harness = Harness(
            replanResponse = { _, _ ->
                terminalResponse(
                    sessionId = "s1",
                    reason = "adaptation_unavailable",
                    message = "No compatible route.",
                )
            },
        )
        harness.start()

        val result = harness.manager.stageActiveVideoSessionReplan(
            classification = "subtitle_track_changed",
            positionSeconds = 42.0,
            audioTrackIndex = 0,
            subtitleTrackIndex = 4,
        )

        assertIs<ApiResult.Error>(result)
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(emptyList(), harness.stoppedSessions)
    }

    @Test
    fun `immediate incompatible response preserves server upgrade outcome`() = runTest {
        val harness = Harness(
            replanResponse = { index, _ ->
                val response = response(replanPlan(planId = if (index == 0) "s2" else "s3"))
                if (index == 0) response else response.copy(protocolVersion = 2)
            },
        )
        harness.start()
        val staged = harness.stageSidecar()

        val result = harness.manager.replanActiveVideoSession(
            classification = "player_failure",
            positionSeconds = 42.0,
            audioTrackIndex = 0,
            subtitleTrackIndex = null,
        )

        assertIs<VideoSessionStartV3.ServerUpgradeRequired>(
            assertIs<ApiResult.Success<VideoSessionStartV3>>(result).data,
        )
        assertEquals(null, harness.manager.activeSessionIdForTest())
        assertEquals(emptyList(), harness.stoppedSessions)

        harness.manager.stopSession("s1")

        assertEquals(
            mapOf("s1" to 1),
            harness.stoppedSessions.groupingBy { it }.eachCount(),
        )
        assertEquals(
            409,
            assertIs<ApiResult.Error>(harness.manager.commitStagedVideoReplan(staged)).code,
        )
        assertEquals(
            mapOf("s1" to 1),
            harness.stoppedSessions.groupingBy { it }.eachCount(),
        )
    }

    @Test
    fun immediateUnexecutableRouteResponsePreservesTerminalOutcomeAndCleanup() = runTest {
        val harness = Harness(
            replanResponse = { index, _ ->
                if (index == 0) {
                    response(replanPlan(planId = "s2"))
                } else {
                    response(
                        replanPlan(planId = "s3").copy(
                            runtimeCorrections = listOf("future_runtime_fix"),
                        ),
                    )
                }
            },
        )
        harness.start()
        val staged = harness.stageSidecar()

        val result = harness.manager.replanActiveVideoSession(
            classification = "player_failure",
            positionSeconds = 42.0,
            audioTrackIndex = 0,
            subtitleTrackIndex = 4,
        )

        val terminal = assertIs<VideoSessionStartV3.Terminal>(
            assertIs<ApiResult.Success<VideoSessionStartV3>>(result).data,
        )
        assertEquals(PlaybackSessionManager.UNEXECUTABLE_ROUTE_REASON, terminal.reason)
        assertEquals(null, harness.manager.activeSessionIdForTest())
        assertEquals(
            mapOf("s1" to 1),
            harness.stoppedSessions.groupingBy { it }.eachCount(),
        )

        harness.manager.stopSession("s1")

        assertEquals(
            mapOf("s1" to 1),
            harness.stoppedSessions.groupingBy { it }.eachCount(),
        )
        assertEquals(
            409,
            assertIs<ApiResult.Error>(harness.manager.commitStagedVideoReplan(staged)).code,
        )
        assertEquals(
            mapOf("s1" to 1),
            harness.stoppedSessions.groupingBy { it }.eachCount(),
        )
    }

    @Test
    fun `shared session remains alive after every staged owner discards`() = runTest {
        val harness = Harness(
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
        )
        harness.start()
        val first = harness.stageSidecar()
        val second = harness.stageSidecar()

        harness.manager.discardStagedVideoReplan(first)
        assertEquals(emptyList(), harness.stoppedSessions)

        harness.manager.discardStagedVideoReplan(second)
        assertEquals(emptyList(), harness.stoppedSessions)
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(409, assertIs<ApiResult.Error>(harness.manager.commitStagedVideoReplan(first)).code)
        assertEquals(409, assertIs<ApiResult.Error>(harness.manager.commitStagedVideoReplan(second)).code)
    }

    @Test
    fun `foreign replan session stays unowned and blocks another replan until stop`() = runTest {
        val harness = Harness(replanResponse = { _, _ -> response(replanPlan("foreign", sessionId = "s2")) })
        harness.start()
        val first = harness.manager.stageActiveVideoSessionReplan(
            classification = "subtitle_track_changed", positionSeconds = 42.0,
            audioTrackIndex = 0, subtitleTrackIndex = 4,
        )
        assertEquals("invalid_decision", assertIs<ApiResult.Error>(first).error)
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(emptyList(), harness.stoppedSessions)
        val second = harness.manager.stageActiveVideoSessionReplan(
            classification = "subtitle_track_changed", positionSeconds = 43.0,
            audioTrackIndex = 0, subtitleTrackIndex = 4,
        )
        assertEquals("replan_pending", assertIs<ApiResult.Error>(second).error)
        assertEquals(1, harness.replanBodies.size)
        assertEquals(emptyList(), harness.stoppedSessions)
        harness.manager.stopSession("s1")
        harness.manager.stopSession("s1")
        assertEquals(listOf("s1"), harness.stoppedSessions)
        assertEquals(listOf("s1"), harness.stopAttempts)
        assertEquals(null, harness.manager.activeSessionIdForTest())
    }

    @Test
    fun `repeated in-place subtitle switches keep checking the originally mounted token expiry`() = runTest {
        var nowMs = 1_760_076_000_000L // 2025-10-10T06:00:00Z
        fun directPlan(
            planId: String,
            token: String,
            expiresAt: String,
            subtitleIndex: Int?,
        ): PlaybackPlanV3 = PlaybackPlanV3(
            planId = planId,
            planAttemptKey = "v3:direct:$planId",
            sessionId = "s1",
            expiresAt = expiresAt,
            delivery = PlaybackDelivery.ORIGINAL_HTTP,
            stream = PlaybackStreamV3(
                url = "/api/v2/stream/s1?st=$token",
                protocol = PlaybackStreamProtocol.HTTP_PROGRESSIVE,
                container = "mkv",
                mimeType = "video/x-matroska",
            ),
            source = PlaybackSourceDescriptorV3(mediaFileId = 42, container = "mkv"),
            selectedTracks = SelectedPlaybackTracksV3(
                audio = audioTrack(42),
                subtitle = subtitleIndex?.let { PlaybackTrackIdentityV3(subtitleTrackId(42, it), it) },
            ),
            effectiveRecipe = PlaybackEffectiveRecipeV3(
                videoCodec = "hevc",
                audioCodec = "eac3",
            ),
            subtitle = PlaybackSubtitleDecisionV3(
                mode = if (subtitleIndex == null) PlaybackSubtitleModeV3.OFF else PlaybackSubtitleModeV3.RENDER,
                trackId = subtitleIndex?.let { subtitleTrackId(42, it) },
                embedded = subtitleIndex?.let {
                    PlaybackEmbeddedSubtitleV3(
                        streamIndex = it,
                        containerTrackId = "${it + 10}",
                    )
                },
                inventory = listOf(
                    PlaybackSubtitleInventoryItemV3(
                        trackId = subtitleTrackId(42, 0),
                        combinedIndex = 0,
                        source = "embedded",
                        codec = "subrip",
                        delivery = "sidecar",
                        url = "/api/v2/stream/s1/subtitles/0.vtt",
                        containerTrackId = "10",
                    ),
                    PlaybackSubtitleInventoryItemV3(
                        trackId = subtitleTrackId(42, 1),
                        combinedIndex = 1,
                        source = "embedded",
                        codec = "subrip",
                        delivery = "sidecar",
                        url = "/api/v2/stream/s1/subtitles/1.vtt",
                        containerTrackId = "11",
                    ),
                ),
            ),
            decisionReason = "direct",
            requestedMediaFileId = 42,
            effectiveMediaFileId = 42,
        )

        val replanAnswers = listOf(
            directPlan("plan-1", "tok-1", "2025-10-11T06:00:00Z", subtitleIndex = 0),
            directPlan("plan-2", "tok-2", "2025-10-11T09:30:00Z", subtitleIndex = 1),
            directPlan("plan-3", "tok-3", "2025-10-11T09:31:00Z", subtitleIndex = 0),
        )
        val harness = Harness(
            startResponses = listOf(
                response(directPlan("plan-0", "tok-0", "2025-10-10T10:00:00Z", subtitleIndex = null)),
            ),
            replanResponse = { index, _ -> response(replanAnswers[index]) },
            nowEpochMillis = { nowMs },
        )
        harness.startReady()

        val caps = ClientCodecCapabilities(
            codecsVideo = listOf("hevc"),
            codecsAudio = listOf("eac3"),
            containers = listOf("mkv"),
        )
        val playbackContext = ClientPlaybackContext(
            formFactor = "tv",
            appVersion = "test",
            output = PlaybackOutputContext(outputContextId = "7"),
        )

        // Switch 1 at 06:00Z: originally mounted tok-0 has 4h left -> adopted in place.
        val stage1 = assertIs<ApiResult.Success<StagedVideoReplan>>(
            harness.manager.stageActiveVideoSessionReplan(
                classification = "subtitle_track_changed",
                positionSeconds = 10.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 0,
                qualityPreference = "original",
                capabilities = caps,
                clientPlaybackContext = playbackContext,
            ),
        ).data
        assertTrue(stage1.candidate.inPlace)
        assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(harness.manager.commitStagedVideoReplan(stage1))

        // Advance clock to 09:30Z: tok-0 is now 30m from expiry (<= 1h margin), even though plan-1's unused tok-1 had 20.5h left.
        nowMs = 1_760_088_600_000L // 2025-10-10T09:30:00Z
        val stage2 = assertIs<ApiResult.Success<StagedVideoReplan>>(
            harness.manager.stageActiveVideoSessionReplan(
                classification = "subtitle_track_changed",
                positionSeconds = 20.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 1,
                qualityPreference = "original",
                capabilities = caps,
                clientPlaybackContext = playbackContext,
            ),
        ).data
        assertFalse(stage2.candidate.inPlace)
        assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(harness.manager.commitStagedVideoReplan(stage2))

        // After stage2 remounted with tok-2 (expires 2025-10-11T09:30:00Z), a subsequent switch adopts in place again.
        nowMs = 1_760_088_660_000L // 2025-10-10T09:31:00Z
        val stage3 = assertIs<ApiResult.Success<StagedVideoReplan>>(
            harness.manager.stageActiveVideoSessionReplan(
                classification = "subtitle_track_changed",
                positionSeconds = 30.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 0,
                qualityPreference = "original",
                capabilities = caps,
                clientPlaybackContext = playbackContext,
            ),
        ).data
        assertTrue(stage3.candidate.inPlace)
    }

    @Test
    fun `stopSession interrupts offline replan retry loop without waiting for backoff`() = runTest {
        val offlineUpdates = kotlinx.coroutines.flow.MutableStateFlow(
            PlaybackNetworkSnapshot(transport = "none", metered = false, validated = false, connected = false),
        )
        val replanEntered = CompletableDeferred<Unit>()
        val harness = Harness(
            networkEvidenceProvider = object : PlaybackNetworkEvidenceProvider {
                override fun snapshot() = offlineUpdates.value
                override val updates = offlineUpdates
            },
            replanResponse = { _, _ ->
                replanEntered.complete(Unit)
                throw java.io.IOException("offline")
            },
        )
        harness.start()

        val replanJob = async {
            harness.manager.stageActiveVideoSessionReplan(
                classification = "decoder_failure",
                positionSeconds = 12.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = null,
            )
        }
        replanEntered.await()
        yield()

        val stopResult = harness.manager.stopSession("s1")
        assertIs<ApiResult.Success<Unit>>(stopResult)
        assertIs<ApiResult.NetworkError>(replanJob.await())
        assertEquals(listOf("s1"), harness.stoppedSessions)
        assertEquals(null, harness.manager.activeSessionIdForTest())
    }

    @Test
    fun `stopSession cancels in-flight replan HTTP call before tearing down`() = runTest {
        val httpEntered = CompletableDeferred<Unit>()
        val httpCancelled = CompletableDeferred<Unit>()
        val harness = Harness(
            replanResponse = { _, _ ->
                httpEntered.complete(Unit)
                try {
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    httpCancelled.complete(Unit)
                }
            },
        )
        harness.start()

        val replanJob = async {
            harness.manager.stageActiveVideoSessionReplan(
                classification = "decoder_failure",
                positionSeconds = 12.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = null,
            )
        }
        httpEntered.await()

        val stopResult = harness.manager.stopSession("s1")
        httpCancelled.await()
        assertIs<ApiResult.Success<Unit>>(stopResult)
        assertIs<ApiResult.NetworkError>(replanJob.await())
        assertEquals(listOf("s1"), harness.stoppedSessions)
        assertEquals(null, harness.manager.activeSessionIdForTest())
    }

    @Test
    fun `content reset interrupts offline retry preserves predecessor and reconciles verbatim on rollback`() = runTest {
        val offlineUpdates = kotlinx.coroutines.flow.MutableStateFlow(
            PlaybackNetworkSnapshot(transport = "none", metered = false, validated = false, connected = false),
        )
        val firstReplanFailed = CompletableDeferred<Unit>()
        var qualityMode = org.siloserver.silo.domain.player.BufferingQualityMode.ALWAYS
        val harness = Harness(
            startResponses = listOf(
                response(basePlan(sessionId = "s1", fileId = 42)),
                response(basePlan(sessionId = "s3", fileId = 84)),
            ),
            networkEvidenceProvider = object : PlaybackNetworkEvidenceProvider {
                override fun snapshot() = offlineUpdates.value
                override val updates = offlineUpdates
            },
            bufferingQualityMode = { qualityMode },
            replanResponse = { index, _ ->
                when (index) {
                    0 -> {
                        firstReplanFailed.complete(Unit)
                        throw java.io.IOException("lost response")
                    }
                    1 -> response(replanPlan(planId = "s2"))
                    else -> response(replanPlan(planId = "s4"))
                }
            },
        )
        harness.start(fileId = 42)

        val offlineReplan = async {
            harness.manager.stageActiveVideoSessionReplan(
                classification = "decoder_failure",
                positionSeconds = 10.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = null,
            )
        }
        firstReplanFailed.await()
        yield()
        // Queue a second replan ahead of the replacement start to exercise FIFO lock handoff.
        val queuedReplan = async {
            harness.manager.stageActiveVideoSessionReplan(
                classification = "decoder_failure",
                positionSeconds = 11.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = null,
            )
        }
        yield()

        // Deferred replacement start interrupts the offline retry without stopping s1.
        harness.start(fileId = 84, deferPublication = true)
        assertIs<ApiResult.NetworkError>(offlineReplan.await())
        assertEquals("content_reset_in_progress", assertIs<ApiResult.Error>(queuedReplan.await()).error)
        assertEquals(emptyList(), harness.stoppedSessions)

        // Rollback restores s1; changing buffering quality mode must NOT cause replan_conflict
        // when reconciling the stored pending replan body before issuing the next replan.
        assertTrue(harness.manager.rollbackUnpublishedVideoSession("s3"))
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        qualityMode = org.siloserver.silo.domain.player.BufferingQualityMode.NEVER

        val next = assertIs<ApiResult.Success<StagedVideoReplan>>(
            harness.manager.stageActiveVideoSessionReplan(
                classification = "subtitle_track_changed",
                positionSeconds = 25.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 4,
            ),
        ).data
        assertEquals("plan-s4", next.candidate.plan.planId)
        // Index 0 = initial failed POST, index 1 = verbatim reconciliation POST (same body),
        // index 2 = new replan addressing the reconciled server plan (plan-s2).
        assertEquals(3, harness.replanBodies.size)
        assertEquals(harness.replanBodies[0], harness.replanBodies[1])
        assertEquals("plan-s2", harness.replanBodies[2]["failed_plan_id"]?.jsonPrimitive?.content)
    }

    @Test
    fun `abandonActiveVideoPlanIfCurrent for retired plan does not interrupt live replan for current plan`() = runTest {
        val secondReplanEntered = CompletableDeferred<Unit>()
        val releaseSecondReplan = CompletableDeferred<Unit>()
        val harness = Harness(
            replanResponse = { index, _ ->
                if (index == 0) {
                    response(replanPlan(planId = "s2"))
                } else {
                    secondReplanEntered.complete(Unit)
                    releaseSecondReplan.await()
                    response(replanPlan(planId = "s3"))
                }
            },
        )
        harness.start()
        assertIs<ApiResult.Success<VideoSessionStartV3>>(
            harness.manager.replanActiveVideoSession(
                classification = "subtitle_track_changed",
                positionSeconds = 20.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 4,
            ),
        )

        val liveReplan = async {
            harness.manager.stageActiveVideoSessionReplan(
                classification = "subtitle_track_changed",
                positionSeconds = 25.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 4,
            )
        }
        secondReplanEntered.await()

        val staleAbandon = async {
            harness.manager.abandonActiveVideoPlanIfCurrent(sessionId = "s1", planId = "plan-s1")
        }
        yield()
        assertFalse(liveReplan.isCompleted)
        releaseSecondReplan.complete(Unit)

        assertIs<ApiResult.Success<StagedVideoReplan>>(liveReplan.await())
        assertFalse(staleAbandon.await())
        assertEquals("s1", harness.manager.activeSessionIdForTest())
        assertEquals(emptyList(), harness.stoppedSessions)
    }

    @Test
    fun `committing superseded or pending-fenced staged replan returns 409 and preserves serverPlanCursor`() = runTest {
        val harness = Harness(
            replanResponse = { index, _ ->
                when (index) {
                    0 -> response(replanPlan(planId = "s2"))
                    1 -> response(replanPlan(planId = "s3"))
                    else -> response(replanPlan(planId = "s4"))
                }
            },
        )
        harness.start()
        val p2 = harness.stageSidecar()
        val p3 = harness.stageSidecar()

        // Committing the older P2 handle must fail with 409 instead of clobbering
        // the serverPlanCursor pointing at P3.
        val staleCommit = harness.manager.commitStagedVideoReplan(p2)
        assertEquals(409, assertIs<ApiResult.Error>(staleCommit).code)
        assertEquals("staged_video_replan_unavailable", staleCommit.error)

        // The newer P3 handle still commits cleanly.
        val currentCommit = harness.manager.commitStagedVideoReplan(p3)
        assertEquals("plan-s3", assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(currentCommit).data.plan.planId)

        // And a subsequent replan addresses plan-s3, never the retired plan-s2.
        harness.stageSidecar()
        assertEquals("plan-s3", harness.replanBodies[2]["failed_plan_id"]?.jsonPrimitive?.content)
    }

    @Test
    fun `committing staged replan is rejected while a newer journaled replan is pending`() = runTest {
        val offlineUpdates = kotlinx.coroutines.flow.MutableStateFlow(
            PlaybackNetworkSnapshot(transport = "none", metered = false, validated = false, connected = false),
        )
        val pendingEntered = CompletableDeferred<Unit>()
        val harness = Harness(
            networkEvidenceProvider = object : PlaybackNetworkEvidenceProvider {
                override fun snapshot() = offlineUpdates.value
                override val updates = offlineUpdates
            },
            replanResponse = { index, _ ->
                if (index == 0) {
                    response(replanPlan(planId = "s2"))
                } else {
                    pendingEntered.complete(Unit)
                    throw java.io.IOException("lost response")
                }
            },
        )
        harness.start()
        val p2 = harness.stageSidecar()

        val p3Job = async {
            harness.manager.stageActiveVideoSessionReplan(
                classification = "subtitle_track_changed",
                positionSeconds = 50.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 4,
            )
        }
        pendingEntered.await()
        yield()
        harness.manager.interruptReplanRetriesForSession("s1")
        assertIs<ApiResult.NetworkError>(p3Job.await())

        val staleCommit = harness.manager.commitStagedVideoReplan(p2)
        assertEquals(409, assertIs<ApiResult.Error>(staleCommit).code)
        assertEquals("staged_video_replan_unavailable", staleCommit.error)
    }

    @Test
    fun `concurrent reportFirstVideoFrame does not drop serverPlanCursor update`() = runTest {
        lateinit var harness: Harness
        harness = Harness(
            replanResponse = { index, _ ->
                if (index == 0) {
                    // Mutate activeVideoAttempt concurrently from playback thread while replan succeeds.
                    harness.manager.reportFirstVideoFrame(PlayerStatsSnapshot())
                    response(replanPlan(planId = "s2"))
                } else {
                    response(replanPlan(planId = "s3"))
                }
            },
        )
        harness.start()
        val p2 = harness.stageSidecar()
        assertEquals("plan-s2", p2.candidate.plan.planId)

        // Next replan must address plan-s2 (proving serverPlanCursor was not lost to CAS race).
        val p3 = harness.stageSidecar()
        assertEquals("plan-s3", p3.candidate.plan.planId)
        assertEquals("plan-s2", harness.replanBodies[1]["failed_plan_id"]?.jsonPrimitive?.content)
    }

    @Test
    fun `stopSession journals final exit position before stopping pending replacement candidates`() = runTest {
        var predecessorStopDuringCandidateTeardown: org.siloserver.silo.network.apiv2.PlaybackStopV2? = null
        lateinit var harness: Harness
        harness = Harness(
            startResponses = listOf(
                response(basePlan(sessionId = "s1", fileId = 42)),
                response(basePlan(sessionId = "s3", fileId = 84)),
            ),
            replanResponse = { _, _ -> response(replanPlan(planId = "s2")) },
            stopBehavior = { sessionId ->
                if (sessionId == "s3") {
                    predecessorStopDuringCandidateTeardown = harness.journalStopFor("s1")
                }
            },
        )
        harness.start(fileId = 42)
        harness.start(fileId = 84, deferPublication = true)

        assertIs<ApiResult.Success<Unit>>(
            harness.manager.stopSession(
                sessionId = "s1",
                finalPosition = 77.5,
                finalIsPaused = true,
            ),
        )
        // Candidate s3 was still stopped before s1 on the wire, AND s1's final stop
        // was already durably persisted in the journal before s3's DELETE began.
        assertEquals(listOf("s3", "s1"), harness.stoppedSessions)
        val journaled = kotlin.test.assertNotNull(predecessorStopDuringCandidateTeardown)
        assertEquals(1L, journaled.sequence)
        assertEquals(77.5, journaled.position)
        assertEquals(true, journaled.isPaused)
        val wireStopForS1 = harness.stopBodies.last()
        assertEquals("77.5", wireStopForS1["position"]?.jsonPrimitive?.content)
        assertEquals("true", wireStopForS1["is_paused"]?.jsonPrimitive?.content)
    }

    @Test
    fun `canceled replan restores consumed owed learned-limit clear`() = runTest {
        val replanEntered = CompletableDeferred<Unit>()
        val releaseReplan = CompletableDeferred<Unit>()
        val harness = Harness(
            replanResponse = { _, _ ->
                replanEntered.complete(Unit)
                releaseReplan.await()
                response(replanPlan(planId = "s2"))
            },
        )
        harness.start()
        harness.manager.oweLearnedLimitClear()
        assertTrue(harness.manager.learnedLimitClearOwed)

        val replanJob = async {
            harness.manager.stageActiveVideoSessionReplan(
                classification = "subtitle_track_changed",
                positionSeconds = 30.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 3,
            )
        }
        replanEntered.await()
        // The replan consumed the owed clear before suspending on HTTP.
        assertFalse(harness.manager.learnedLimitClearOwed)

        // Cancel the replan coroutine directly while HTTP is in flight; cancellation
        // must restore the consumed clear obligation without losing it.
        replanJob.cancel()
        runCatching { replanJob.await() }
        assertTrue(harness.manager.learnedLimitClearOwed)
    }

    @Test
    fun `consecutive in-place publication rollbacks preserve latest serverPlanCursor`() = runTest {
        val harness = Harness(
            replanResponse = { index, _ ->
                when (index) {
                    0 -> response(replanPlan(planId = "s2"))
                    1 -> response(replanPlan(planId = "s3"))
                    else -> response(replanPlan(planId = "s4"))
                }
            },
        )
        harness.start()
        val p2 = harness.stageSidecar()
        assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(
            harness.manager.commitStagedVideoReplan(p2, deferPublication = true),
        )
        assertTrue(harness.manager.rollbackUnpublishedVideoSession("s1"))

        val p3 = harness.stageSidecar()
        assertEquals("plan-s2", harness.replanBodies[1]["failed_plan_id"]?.jsonPrimitive?.content)
        assertIs<ApiResult.Success<VideoSessionStartV3.Ready>>(
            harness.manager.commitStagedVideoReplan(p3, deferPublication = true),
        )
        assertTrue(harness.manager.rollbackUnpublishedVideoSession("s1"))

        // Next replan must address plan-s3, never the retired plan-s2.
        harness.stageSidecar()
        assertEquals("plan-s3", harness.replanBodies[2]["failed_plan_id"]?.jsonPrimitive?.content)
    }

    private class Harness(
        startResponses: List<PlaybackDecisionResponseV3> = listOf(response(basePlan())),
        private val startResponseOverride: (suspend (Int) -> PlaybackDecisionResponseV3)? = null,
        pendingPublicationSettleTimeoutMs: Long? = PlaybackSessionManager.NEVER_SELF_HEAL,
        committedSessionCleanupScope: CoroutineScope? = null,
        private val nowEpochMillis: () -> Long = System::currentTimeMillis,
        passthroughSuppression: PassthroughSuppressionScope = PassthroughSuppressionRegistry,
        networkEvidenceProvider: PlaybackNetworkEvidenceProvider = PlaybackNetworkEvidenceProvider.None,
        bufferingQualityMode: suspend () -> org.siloserver.silo.domain.player.BufferingQualityMode = {
            org.siloserver.silo.domain.player.BufferingQualityMode.Default
        },
        private val replanResponse: suspend (Int, JsonObject) -> PlaybackDecisionResponseV3,
        private val stopBehavior: suspend (String) -> Unit = {},
    ) {
        val stoppedSessions: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val stopAttempts: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val replanBodies: MutableList<JsonObject> = Collections.synchronizedList(mutableListOf())
        val replanBaseSessions: MutableList<String> =
            Collections.synchronizedList(mutableListOf())
        val routeEvents: MutableList<JsonObject> = Collections.synchronizedList(mutableListOf())
        private val stoppedEvents = Channel<String>(Channel.UNLIMITED)
        private val stopAttemptEvents = Channel<String>(Channel.UNLIMITED)
        private val routeEventSignals = Channel<Unit>(Channel.UNLIMITED)
        private val startIndex = AtomicInteger()
        private val replanIndex = AtomicInteger()
        private val identity = StagedReplanIdentity()
        private val journal = object : PlaybackJournalStore {
            var entries = emptyList<PlaybackJournalEntry>()
            override suspend fun read() = entries
            override suspend fun write(entries: List<PlaybackJournalEntry>) {
                this.entries = SiloJson.decodeFromString(SiloJson.encodeToString(entries))
            }
        }
        val stopBodies: MutableList<JsonObject> = Collections.synchronizedList(mutableListOf())
        fun journalStopFor(sessionId: String) = journal.entries.find { it.sessionId == sessionId }?.stop
        private val client = HttpClient(
            MockEngine { request ->
                val path = request.url.encodedPath
                assertEquals(identity.scope, request.attributes[AuthScopeAttributeKey])
                fun reply(body: String, status: HttpStatusCode = HttpStatusCode.OK) = respond(
                    body, status, headersOf(HttpHeaders.ContentType, "application/json"),
                )
                when {
                    path == "/api/v2/playback/capabilities" -> reply(
                        """{"installation_id":"11111111-1111-4111-8111-111111111111","revision":"1","state":"available","allowed":true,"protocol_versions":[3],"features":["sequenced_progress_v1"],"deliveries":["server_remux_hls"]}""",
                    )
                    path == "/api/v2/account/me" -> reply(
                        """{"id":"account-1","username":"test","email":"","role":"user"}""",
                    )
                    path == "/api/v2/playback/start" -> {
                        val index = startIndex.getAndIncrement()
                        reply(wireDecision(startResponseOverride?.invoke(index) ?: startResponses[index]), HttpStatusCode.Created)
                    }
                    path.endsWith("/replan") && path.startsWith("/api/v2/playback/") -> {
                        replanBaseSessions += path.substringBeforeLast("/replan").substringAfterLast('/')
                        val body = SiloJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        replanBodies += body
                        reply(wireDecision(replanResponse(replanIndex.getAndIncrement(), body)))
                    }
                    path == "/api/v2/playback/route-events" -> {
                        val body = SiloJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        routeEvents += body
                        routeEventSignals.send(Unit)
                        reply("""{"event_id":${body["event_id"]},"outcome":"accepted"}""", HttpStatusCode.Accepted)
                    }
                    request.method == HttpMethod.Delete && path.startsWith("/api/v2/playback/") -> {
                        val sessionId = path.substringAfterLast('/')
                        val body = SiloJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        stopBodies += body
                        assertEquals(body["stop_id"]!!.jsonPrimitive.content,
                            journal.entries.single { it.sessionId == sessionId }.stop?.stopId)
                        stopAttempts += sessionId
                        stopAttemptEvents.send(sessionId)
                        stopBehavior(sessionId)
                        stoppedSessions += sessionId
                        stoppedEvents.send(sessionId)
                        reply("""{"stop_id":${body["stop_id"]},"outcome":"stopped"}""")
                    }
                    else -> error("Unexpected request ${request.method.value} $path")
                }
            },
        ) { install(ContentNegotiation) { json(SiloJson) } }
        private val sequenced = SequencedPlayback(PlaybackV2Api(client, ApiV2Gate.Unrestricted), identity, identity, journal) {
            java.util.UUID.randomUUID().toString()
        }
        val manager = PlaybackSessionManager(
            playbackRepository = PlaybackRepository(sequenced),
            tokenManager = identity,
            networkEvidenceProvider = networkEvidenceProvider,
            // Unresolved publication tests settle explicitly instead of using virtual-time self healing.
            pendingPublicationSettleTimeoutMs = pendingPublicationSettleTimeoutMs,
            committedSessionCleanupScope = committedSessionCleanupScope,
            nowEpochMillis = nowEpochMillis,
            passthroughSuppression = passthroughSuppression,
            bufferingQualityMode = bufferingQualityMode,
        )

        suspend fun start(
            fileId: Int = 42,
            deferPublication: Boolean = false,
        ) {
            assertIs<ApiResult.Success<VideoSessionStartV3>>(
                startResult(fileId, deferPublication),
            )
        }

        suspend fun startReady(
            fileId: Int = 42,
            deferPublication: Boolean = false,
        ): VideoSessionStartV3.Ready = assertIs(
            assertIs<ApiResult.Success<VideoSessionStartV3>>(
                startResult(fileId, deferPublication),
            ).data,
        )

        private suspend fun startResult(
            fileId: Int,
            deferPublication: Boolean,
        ): ApiResult<VideoSessionStartV3> =
            manager.startVideoSessionV3(
                    fileId = fileId,
                    profileId = "profile-1",
                    capabilities = ClientCodecCapabilities(
                        codecsVideo = listOf("hevc"),
                        codecsAudio = listOf("eac3"),
                        containers = listOf("mkv"),
                    ),
                    clientPlaybackContext = ClientPlaybackContext(
                        formFactor = "tv",
                        appVersion = "test",
                        output = PlaybackOutputContext(outputContextId = "7"),
                    ),
                    audioTrackIndex = 0,
                    subtitleTrackIndex = null,
                    qualityPreference = "original",
                    startPosition = 0.0,
                    subtitleFidelityPreference = SubtitleFidelityPreference.PRESERVE,
                    deferPublication = deferPublication,
                )

        suspend fun stageSidecar(): StagedVideoReplan = assertIs<ApiResult.Success<StagedVideoReplan>>(
            manager.stageActiveVideoSessionReplan(
                classification = "subtitle_track_changed",
                positionSeconds = 42.0,
                audioTrackIndex = 0,
                subtitleTrackIndex = 4,
            ),
        ).data

        suspend fun awaitStopped(sessionId: String) {
            if (sessionId in stoppedSessions) return
            while (stoppedEvents.receive() != sessionId) {
                // Drain unrelated cleanup completions until this owner stops.
            }
        }

        suspend fun awaitStopAttempts(sessionId: String, count: Int) {
            while (stopAttempts.count { it == sessionId } < count) {
                stopAttemptEvents.receive()
            }
        }

        suspend fun awaitRouteEvent(event: String, planId: String): JsonObject =
            withWallClockAwaitTimeout {
                while (true) {
                    routeEvents.firstOrNull { body ->
                        body["event"]?.jsonPrimitive?.content == event &&
                            body["plan_id"]?.jsonPrimitive?.content == planId
                    }?.let { return@withWallClockAwaitTimeout it }
                    routeEventSignals.receive()
                }
                error("unreachable")
            }
    }

    private companion object {
        fun wireDecision(response: PlaybackDecisionResponseV3): String {
            fun wire(value: JsonElement, key: String = ""): JsonElement = when (value) {
                is JsonObject -> JsonObject(value.mapValues { (name, child) -> wire(child, name) })
                is JsonArray -> JsonArray(value.map { wire(it) })
                is JsonPrimitive -> if (key in setOf("requested_media_file_id", "effective_media_file_id", "media_file_id"))
                    JsonPrimitive(value.content) else value
            }
            return wire(SiloJson.parseToJsonElement(SiloJson.encodeToString(response))).toString()
        }

        fun replanPlan(planId: String, sessionId: String = "s1") = sidecarPlan(sessionId).copy(
            planId = "plan-$planId", planAttemptKey = "v3:test:$planId",
        )

        fun renditionPlan(
            planId: String,
            sessionId: String = "s1",
            delivery: PlaybackDelivery = PlaybackDelivery.SERVER_TRANSCODE_HLS,
        ) = replanPlan(planId, sessionId).let { plan ->
            plan.copy(
                planId = "plan-rendition-$planId",
                planAttemptKey = "v3:test:rendition-$planId",
                delivery = delivery,
                stream = plan.stream.copy(url = "/api/v2/playback/transcode/$sessionId/master.m3u8"),
                subtitle = plan.subtitle.copy(
                    mode = PlaybackSubtitleModeV3.RENDER,
                    artifact = null,
                    hlsRendition = PlaybackSubtitleHlsRenditionV3("subs", "Subtitles", "vtt", "text/vtt"),
                ),
            )
        }

        fun basePlan(
            sessionId: String = "s1",
            fileId: Int = 42,
        ): PlaybackPlanV3 = PlaybackPlanV3(
            planId = "plan-$sessionId",
            planAttemptKey = "v3:test:$sessionId",
            sessionId = sessionId,
            delivery = PlaybackDelivery.SERVER_REMUX_HLS,
            stream = PlaybackStreamV3(
                url = "/api/v2/stream/$sessionId/master.m3u8",
                protocol = PlaybackStreamProtocol.HLS,
                container = "mpegts",
                mimeType = "application/x-mpegURL",
            ),
            selectedTracks = SelectedPlaybackTracksV3(audio = audioTrack(fileId)),
            effectiveRecipe = PlaybackEffectiveRecipeV3(
                videoCodec = "hevc",
                audioCodec = "eac3",
            ),
            decisionReason = "test",
            requestedMediaFileId = fileId,
            effectiveMediaFileId = fileId,
        )

        fun sidecarPlan(sessionId: String): PlaybackPlanV3 = basePlan(sessionId).copy(
            selectedTracks = SelectedPlaybackTracksV3(
                audio = audioTrack(fileId = 42),
                subtitle = PlaybackTrackIdentityV3(
                    id = subtitleTrackId(fileId = 42, index = 4),
                    index = 4,
                ),
            ),
            subtitle = PlaybackSubtitleDecisionV3(
                mode = PlaybackSubtitleModeV3.CONVERT,
                trackId = subtitleTrackId(fileId = 42, index = 4),
                artifact = sidecarArtifact(sessionId = sessionId, index = 4),
                inventory = subtitleInventory(
                    fileId = 42,
                    sessionId = sessionId,
                    maxIndex = 4,
                ),
            ),
        )

        fun subtitleInventory(
            fileId: Int,
            sessionId: String,
            maxIndex: Int,
            burnInIndex: Int? = null,
        ): List<PlaybackSubtitleInventoryItemV3> = (0..maxIndex).map { index ->
            val burnIn = index == burnInIndex
            PlaybackSubtitleInventoryItemV3(
                trackId = subtitleTrackId(fileId, index),
                combinedIndex = index,
                source = "embedded",
                delivery = if (burnIn) "burn_in_only" else "sidecar",
                url = if (burnIn) null else "/api/v2/stream/$sessionId/subtitles/$index.vtt",
            )
        }

        fun sidecarArtifact(sessionId: String, index: Int): PlaybackSubtitleArtifactV3 =
            PlaybackSubtitleArtifactV3(
                url = "/api/v2/stream/$sessionId/subtitles/$index.vtt",
                mimeType = "text/vtt",
                format = "webvtt",
            )

        fun audioTrack(fileId: Int): PlaybackTrackIdentityV3 =
            PlaybackTrackIdentityV3("file:$fileId:audio:0", 0)

        fun subtitleTrackId(fileId: Int, index: Int): String =
            "file:$fileId:subtitle:$index"

        fun response(plan: PlaybackPlanV3): PlaybackDecisionResponseV3 =
            PlaybackDecisionResponseV3(
                protocolVersion = 3,
                serverFeatures = listOf(
                    PLAYBACK_PLAN_V3_FEATURE,
                    NEUTRAL_PLAYBACK_V3_CONTRACT_FEATURE,
                    SEQUENCED_PROGRESS_FEATURE,
                ),
                outcome = PlaybackDecisionOutcome.PLAYABLE,
                sessionId = plan.sessionId,
                playbackPlan = plan,
            )

        fun terminalResponse(
            sessionId: String,
            reason: String,
            message: String,
        ): PlaybackDecisionResponseV3 = PlaybackDecisionResponseV3(
            protocolVersion = 3,
            serverFeatures = listOf(
                PLAYBACK_PLAN_V3_FEATURE,
                NEUTRAL_PLAYBACK_V3_CONTRACT_FEATURE,
                SEQUENCED_PROGRESS_FEATURE,
            ),
            outcome = PlaybackDecisionOutcome.ADAPTATION_UNAVAILABLE,
            sessionId = sessionId,
            terminal = PlaybackTerminalV3(
                reason = reason,
                message = message,
                retryable = false,
            ),
        )
    }
}

private class StagedReplanIdentity : TokenManager by org.siloserver.silo.network.TokenManagerImpl(), DurableLoginAuthorityProvider {
    val scope = AuthScopeSnapshot("server-1", "profile-1", "https://example.invalid", "proof",
        identityGeneration = 1, isIdentityGenerationStamped = true, credentialEpoch = 1)
    override suspend fun snapshotCurrentScope() = scope
    override suspend fun snapshotDurableLoginAuthority() = DurableLoginAuthority("login-1", scope)
}

/**
 * Wall-clock backstop for the awaits above.
 *
 * These wait on signals and spins whose progress depends on getting scheduled,
 * while the deadline counts real seconds regardless — so on a loaded CI runner
 * a merely-slow test failed as if it had raced. The deadline exists to turn a
 * hang into a failure, not to police latency.
 */
private suspend fun <T> withWallClockAwaitTimeout(
    block: suspend CoroutineScope.() -> T,
): T = withContext(Dispatchers.IO) {
    withTimeout(AWAIT_POLL_TIMEOUT_MS, block)
}

private const val AWAIT_POLL_TIMEOUT_MS = 30_000L

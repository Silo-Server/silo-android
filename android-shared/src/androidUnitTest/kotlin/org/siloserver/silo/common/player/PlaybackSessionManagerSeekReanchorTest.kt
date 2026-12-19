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
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.siloserver.silo.model.playback.AUTHORIZED_MEDIA_ORIGINS_V1_FEATURE
import org.siloserver.silo.model.playback.ClientCodecCapabilities
import org.siloserver.silo.model.playback.ClientPlaybackContext
import org.siloserver.silo.model.playback.DELIVERY_CLASS_ORIGINAL_HTTP
import org.siloserver.silo.model.playback.HEADER_AUTHENTICATED_MEDIA_V1_FEATURE
import org.siloserver.silo.model.playback.PAUSED_TIMEOUT_V1_FEATURE
import org.siloserver.silo.model.playback.DeliveryCapability
import org.siloserver.silo.model.playback.DeliverySubtitleCapabilities
import org.siloserver.silo.model.playback.PLAYBACK_PLAN_V3_FEATURE
import org.siloserver.silo.model.playback.NEUTRAL_PLAYBACK_V3_CONTRACT_FEATURE
import org.siloserver.silo.model.playback.PlaybackDecisionOutcome
import org.siloserver.silo.model.playback.PlaybackDecisionResponseV3
import org.siloserver.silo.model.playback.PlaybackDelivery
import org.siloserver.silo.model.playback.PlaybackEffectiveRecipeV3
import org.siloserver.silo.model.playback.PlaybackOutputContext
import org.siloserver.silo.model.playback.PlaybackPlanV3
import org.siloserver.silo.model.playback.PlaybackStreamProtocol
import org.siloserver.silo.model.playback.PlaybackStreamV3
import org.siloserver.silo.model.playback.PlaybackSubtitleArtifactV3
import org.siloserver.silo.model.playback.PlaybackSubtitleDecisionV3
import org.siloserver.silo.model.playback.PlaybackSubtitleInventoryItemV3
import org.siloserver.silo.model.playback.PlaybackSubtitleModeV3
import org.siloserver.silo.model.playback.PlaybackTimelineV3
import org.siloserver.silo.model.playback.PlaybackTrackIdentityV3
import org.siloserver.silo.model.playback.SEEK_FAILURE_RECOVERY_V3_OPERATION
import org.siloserver.silo.model.playback.SEEK_REANCHOR_V3_FEATURE
import org.siloserver.silo.model.playback.SelectedPlaybackTracksV3
import org.siloserver.silo.model.playback.SubtitleFidelityPreference
import org.siloserver.silo.model.playback.authorizedMediaOriginSessionId
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.SEQUENCED_PROGRESS_FEATURE
import org.siloserver.silo.network.apiv2.PlaybackV2Api
import org.siloserver.silo.repository.PlaybackJournalEntry
import org.siloserver.silo.repository.PlaybackJournalStore
import org.siloserver.silo.repository.PlaybackRepository
import org.siloserver.silo.repository.SequencedPlayback
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaybackSessionManagerSeekReanchorTest {
    @Test
    fun startRequestCarriesSubtitleSupportOnlyInTheNeutralDeliveryContext() = runTest {
        val capable = Harness(startResponse = response(plan())) { _, _ -> error("unused") }
        capable.manager.startVideoSessionV3(
            fileId = 42,
            profileId = "profile-1",
            capabilities = ClientCodecCapabilities(),
            clientPlaybackContext = ClientPlaybackContext(
                formFactor = "tv",
                appVersion = "test",
                deliveries = mapOf(
                    DELIVERY_CLASS_ORIGINAL_HTTP to DeliveryCapability(
                        enabled = true,
                        supportedOnDevice = true,
                        subtitles = DeliverySubtitleCapabilities(sidecarText = true),
                    ),
                ),
            ),
            audioTrackIndex = null,
            subtitleTrackIndex = null,
            qualityPreference = "original",
            startPosition = 0.0,
        )
        val capableBody = capable.startBodies.single()
        assertFalse(
            "external_text_sidecar_set_v1" in
                capableBody["client_features"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertFalse("features" in capableBody["client_playback_context"]!!.jsonObject)
        assertTrue(
            capableBody["client_playback_context"]!!.jsonObject["deliveries"]!!.jsonObject[
                DELIVERY_CLASS_ORIGINAL_HTTP
            ]!!.jsonObject["subtitles"]!!.jsonObject["sidecar_text"]!!.jsonPrimitive.content.toBoolean(),
        )
    }

    @Test
    fun pausedTimeoutIsAdvertisedOnlyWhenAskedAndRepeatedByEveryReplanOfTheAttempt() = runTest {
        val pausedTimeout = MockResponse(
            HttpStatusCode.Gone,
            """{"type":"https://siloserver.org/docs/api/v2/problems/playback_session_paused_timeout",""" +
                """"title":"Playback session paused too long","status":410,""" +
                """"detail":"Playback stopped because it was paused for too long."}""",
        )
        // 501 settles a replan in the journal, so the next one reaches the server too.
        val unsupported = MockResponse(
            HttpStatusCode.NotImplemented,
            """{"type":"https://siloserver.org/docs/api/v2/problems/capability_unsupported","title":"x","status":501}""",
        )
        val harness = Harness(startResponse = response(plan())) { index, _ ->
            if (index < 2) unsupported else pausedTimeout
        }
        harness.manager.start(pausedTimeout = true)
        harness.manager.recoverActiveVideoSessionAfterSeek(positionSeconds = 30.0, classification = "seek_failure")
        harness.manager.replanActiveVideoSession(
            classification = "transport_stall",
            positionSeconds = 30.0,
            audioTrackIndex = 1,
            subtitleTrackIndex = null,
        )
        val reanchor = harness.manager.reanchorActiveVideoSession(positionSeconds = 90.0)

        val sent = (harness.startBodies + harness.replanBodies).map { body ->
            body.getValue("client_features").jsonArray.map { it.jsonPrimitive.content }
        }
        assertEquals(4, sent.size)
        sent.forEach { assertTrue(PAUSED_TIMEOUT_V1_FEATURE in it, "$it") }
        assertEquals(PlaybackServerEnd.PAUSED_TIMEOUT, reanchor.playbackServerEnd())

        // Cast and audiobook starts take the default.
        val other = Harness(startResponse = response(plan())) { _, _ -> error("unused") }
        other.manager.start()
        assertFalse(
            PAUSED_TIMEOUT_V1_FEATURE in other.startBodies.single().getValue("client_features").jsonArray
                .map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun credentialFreeMediaIsRequestedOnlyByAStartThatAsksAndRepeatedByEveryReplanOfTheAttempt() = runTest {
        val mediaAuthentication = listOf(HEADER_AUTHENTICATED_MEDIA_V1_FEATURE, AUTHORIZED_MEDIA_ORIGINS_V1_FEATURE)
        // 501 settles a replan in the journal, so the next one reaches the server too.
        val unsupported = MockResponse(
            HttpStatusCode.NotImplemented,
            """{"type":"https://siloserver.org/docs/api/v2/problems/capability_unsupported","title":"x","status":501}""",
        )
        suspend fun Harness.startAndReplan(headerAuthenticatedMedia: Boolean): Pair<VideoSessionStartV3.Ready, List<List<String>>> {
            val started = assertIs<VideoSessionStartV3.Ready>(manager.start(headerAuthenticatedMedia = headerAuthenticatedMedia).data)
            manager.recoverActiveVideoSessionAfterSeek(positionSeconds = 30.0, classification = "seek_failure")
            manager.replanActiveVideoSession(
                classification = "transport_stall",
                positionSeconds = 30.0,
                audioTrackIndex = 1,
                subtitleTrackIndex = null,
            )
            manager.reanchorActiveVideoSession(positionSeconds = 90.0)
            val sent = (startBodies + replanBodies).map { body ->
                body.getValue("client_features").jsonArray.map { it.jsonPrimitive.content }
            }
            assertEquals(4, sent.size)
            return started to sent
        }

        // The phone and TV video players ask. The manager's replans never name the
        // features; each one still repeats what the start negotiated.
        val (asked, askedFeatures) = Harness(startResponse = response(plan()), capabilityFeatures = mediaAuthentication) { _, _ -> unsupported }
            .startAndReplan(headerAuthenticatedMedia = true)
        askedFeatures.forEach { assertTrue(it.containsAll(mediaAuthentication), "$it") }
        assertEquals("session-1", asked.plan.authorizedMediaOriginSessionId)

        // Cast and audiobook starts take the default and stay on signed URLs.
        val (signed, signedFeatures) = Harness(startResponse = response(plan()), capabilityFeatures = mediaAuthentication) { _, _ -> unsupported }
            .startAndReplan(headerAuthenticatedMedia = false)
        signedFeatures.forEach { features -> assertTrue(mediaAuthentication.none { it in features }, "$features") }
        assertNull(signed.plan.authorizedMediaOriginSessionId)
        assertNull(signed.plan.stream.authorizedMediaOwner)

        // A server that advertises neither is never asked.
        val (older, olderFeatures) = Harness(startResponse = response(plan())) { _, _ -> unsupported }
            .startAndReplan(headerAuthenticatedMedia = true)
        olderFeatures.forEach { features -> assertTrue(mediaAuthentication.none { it in features }, "$features") }
        assertNull(older.plan.authorizedMediaOriginSessionId)
        assertNull(older.plan.stream.authorizedMediaOwner)
    }

    @Test
    fun negotiatedMediaAuthorizationSurvivesAdoptingAReplacementPlan() = runTest {
        val features = listOf(HEADER_AUTHENTICATED_MEDIA_V1_FEATURE, AUTHORIZED_MEDIA_ORIGINS_V1_FEATURE)
        val initial = plan()
        val replacement = initial.copy(
            planId = "plan-2",
            planAttemptKey = "v3:00000000000000a2",
            stream = initial.stream.copy(url = "/api/v2/stream/session-1/replacement.m3u8"),
        )
        val harness = Harness(startResponse = response(initial), capabilityFeatures = features) { _, _ ->
            success(response(replacement))
        }
        harness.manager.start(headerAuthenticatedMedia = true)
        val owner = SeekIdentity().scope.copy(profileToken = null)
        assertEquals(owner, harness.manager.mediaOwnerFor(initial.stream.url, "session-1"))
        val answer = harness.manager.replanActiveVideoSession(
            classification = "transport_stall",
            positionSeconds = 30.0,
            audioTrackIndex = 1,
            subtitleTrackIndex = null,
        )
        val adopted = assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<VideoSessionStartV3>>(answer).data)
        assertEquals(replacement.planId, adopted.plan.planId)
        assertEquals("session-1", adopted.plan.authorizedMediaOriginSessionId)
        assertEquals(owner, adopted.plan.stream.authorizedMediaOwner)
        assertEquals(owner, harness.manager.mediaOwnerFor(adopted.plan.stream.url, "session-1"))
        assertNull(harness.manager.mediaOwnerFor(initial.stream.url, "session-1"))
    }

    @Test
    fun reanchorRequiresNegotiatedServerFeature() = runTest {
        val harness = Harness(
            startResponse = response(
                plan(),
                features = listOf(
                    PLAYBACK_PLAN_V3_FEATURE,
                    NEUTRAL_PLAYBACK_V3_CONTRACT_FEATURE,
                    SEQUENCED_PROGRESS_FEATURE,
                ),
            ),
        ) { _, _ -> error("A feature-gated reanchor must not reach the server") }
        harness.manager.start()

        val result = harness.manager.reanchorActiveVideoSession(positionSeconds = 90.0)

        assertEquals("seek_reanchor_not_supported", assertIs<ApiResult.Error>(result).error)
        assertEquals(0, harness.replanBodies.size)
    }

    @Test
    fun reanchorRequestComesOnlyFromActiveAttemptAndPreservesLocalHistory() = runTest {
        val initialPlan = plan()
        var network = PlaybackNetworkSnapshot(
            connected = true,
            validated = true,
            metered = false,
            transport = "wifi",
            bandwidthEstimateKbps = 50_000,
        )
        val reanchoredPlan = initialPlan.copy(
            stream = initialPlan.stream.copy(url = "/api/v2/stream/session-1/reanchored.m3u8"),
            timeline = PlaybackTimelineV3(
                sourceStartSeconds = 90.0,
                streamOriginSeconds = 90.0,
                playerStartSeconds = 0.0,
                timelineOffsetSeconds = 90.0,
                canSeekAnywhere = false,
                seekRestoration = "source_position",
            ),
        )
        val harness = Harness(
            startResponse = response(initialPlan),
            networkEvidenceProvider = PlaybackNetworkEvidenceProvider { network },
        ) { _, _ -> success(response(reanchoredPlan)) }
        val started = assertIs<VideoSessionStartV3.Ready>(harness.manager.start().data)
        assertTrue(harness.manager.recordTransportReopen())
        network = PlaybackNetworkSnapshot(
            connected = true,
            validated = true,
            metered = true,
            transport = "cellular",
            bandwidthEstimateKbps = 1_500,
        )

        val result = harness.manager.reanchorActiveVideoSession(
            positionSeconds = 90.0,
            diagnostics = mapOf("reason" to "outside_seek_window"),
        )

        val ready = assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<VideoSessionStartV3>>(result).data)
        val request = harness.replanBodies.single()
        assertEquals("seek_reanchor", request.string("operation"))
        assertNull(request["failure"], "timeline reanchors are not failure recovery")
        assertEquals(90.0, request["position_seconds"]!!.jsonPrimitive.double)
        assertEquals("plan-1", request.string("failed_plan_id"))
        assertEquals("original", request.string("quality_preference"))
        assertEquals(
            "7",
            request["client_playback_context"]!!.jsonObject["output"]!!.jsonObject.string("output_context_id"),
        )
        // No request carries an estimate, even on a measured link: Media3's
        // figure can understate it and make Auto convert. `metered` goes out
        // false even on a metered link: older servers require it on /api/v2
        // and drop Auto to their metered limit on a true one.
        for (body in harness.startBodies + request) {
            assertFalse(body["metered"]!!.jsonPrimitive.content.toBoolean())
            assertNull(body["bandwidth_estimate_kbps"])
        }
        assertEquals("file:42:audio:1", request["selected_tracks"]!!.jsonObject["audio"]!!.jsonObject.string("id"))
        assertEquals(listOf("hevc"), request["client_capabilities"]!!.jsonObject["codecs_video"]!!.jsonArray.map { it.jsonPrimitive.content })
        // Keys are server-owned: a local mutation records itself in
        // `local_mutations` and leaves the key history alone, because only the
        // server can mint the key for a route it has not planned yet.
        assertEquals(
            listOf("transport_reopen"),
            request["local_mutations"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(1, request["attempted_plan_keys"]!!.jsonArray.size)
        assertEquals(
            request.string("plan_attempt_key"),
            request["attempted_plan_keys"]!!.jsonArray.last().jsonPrimitive.content,
        )
        assertEquals(started.planAttemptId, ready.planAttemptId)
        assertEquals(request.string("plan_attempt_key"), ready.planAttemptKey)
        assertEquals(90.0, ready.plan.timeline.sourceStartSeconds)
        assertFalse(harness.manager.recordTransportReopen(), "reanchor must retain local recovery mutations")
    }

    @Test
    fun reanchorTreatsOmittedOptionalMediaIdsAsUnchanged() = runTest {
        val initial = plan()
        val responsePlan = reanchored(initial, 90.0).copy(
            requestedMediaFileId = null,
            effectiveMediaFileId = null,
        )
        val harness = Harness(response(initial)) { _, _ -> success(response(responsePlan)) }
        harness.manager.start()

        val result = harness.manager.reanchorActiveVideoSession(positionSeconds = 90.0)

        assertIs<VideoSessionStartV3.Ready>(
            assertIs<ApiResult.Success<VideoSessionStartV3>>(result).data,
        )
    }

    @Test
    fun exactReanchorRetainsTheDeviceLocalPcmFallback() = runTest {
        val initial = plan().copy(
            claims = org.siloserver.silo.model.playback.PlaybackValidationClaims(
                audio = org.siloserver.silo.model.playback.AudioValidationClaims(
                    codec = "eac3",
                    passthrough = true,
                ),
            ),
        )
        val harness = Harness(response(initial)) { _, _ ->
            success(response(reanchored(initial, 90.0)))
        }
        harness.manager.start()
        assertTrue(harness.manager.trySingleLocalPcmRetry("audio/eac3", 8))

        val ready = assertIs<VideoSessionStartV3.Ready>(
            assertIs<ApiResult.Success<VideoSessionStartV3>>(
                harness.manager.reanchorActiveVideoSession(90.0),
            ).data,
        )

        assertFalse(ready.plan.claims.audio.passthrough)
        assertEquals("client_pcm_retry", ready.plan.claims.audio.reason)
        assertFalse(ready.session.playbackPlan!!.claims.audio.passthrough)
    }

    @Test
    fun transportReopenDoesNotResetTheSinglePcmRetry() = runTest {
        val harness = Harness(response(plan())) { _, _ -> success(response(plan())) }
        harness.manager.start()

        assertTrue(harness.manager.trySingleLocalPcmRetry("audio/eac3", 8))
        assertTrue(harness.manager.recordTransportReopen())
        assertFalse(harness.manager.trySingleLocalPcmRetry("audio/eac3", 8))
    }

    @Test
    fun reanchorRejectsIdentityDriftAndKeepsTheActiveAttemptRetryable() = runTest {
        val initial = plan()
        val cases = listOf<Pair<String, PlaybackDecisionResponseV3>>(
            "response session" to response(initial, sessionId = "session-2"),
            "session" to response(initial.copy(sessionId = "session-2"), sessionId = "session-2"),
            "plan" to response(initial.copy(planId = "plan-2")),
            "file" to response(initial.copy(effectiveMediaFileId = 84)),
            "tracks" to response(
                initial.copy(
                    selectedTracks = SelectedPlaybackTracksV3(
                        audio = PlaybackTrackIdentityV3("file:42:audio:2", 2),
                    ),
                ),
            ),
            "route" to response(
                initial.copy(effectiveRecipe = initial.effectiveRecipe.copy(audioCodec = "aac")),
            ),
        )

        cases.forEach { (name, invalidResponse) ->
            val harness = Harness(response(initial)) { index, _ ->
                success(if (index == 0) invalidResponse else response(reanchored(initial, 120.0)))
            }
            harness.manager.start()

            val invalid = harness.manager.reanchorActiveVideoSession(positionSeconds = 60.0)
            val error = assertIs<ApiResult.Error>(invalid, "$name drift must fail closed").error
            val retry = harness.manager.reanchorActiveVideoSession(positionSeconds = 120.0)
            if (name == "response session" || name == "session") {
                // The sequenced journal refuses a plan for another session before the
                // manager sees it, and keeps that replan intent pending rather than
                // treating the foreign reply as a settled decision.
                assertEquals("invalid_decision", error, name)
                assertEquals("replan_pending", assertIs<ApiResult.Error>(retry, name).error)
            } else {
                assertEquals("invalid_seek_reanchor_response", error, name)
                assertIs<VideoSessionStartV3.Ready>(
                    assertIs<ApiResult.Success<VideoSessionStartV3>>(retry, "$name failure must retain the active attempt").data,
                )
            }
            assertEquals("session-1", harness.manager.activeSessionIdForTest(), "$name must retain the active attempt")
        }
    }

    @Test
    fun transportFailureLeavesTheActiveAttemptRetryable() = runTest {
        val initial = plan()
        val harness = Harness(response(initial)) { index, _ ->
            if (index == 0) {
                MockResponse(
                    HttpStatusCode.InternalServerError,
                    """{"error":"transport_failed","message":"Could not reopen transport"}""",
                )
            } else {
                success(response(reanchored(initial, 120.0)))
            }
        }
        harness.manager.start()

        assertEquals(500, assertIs<ApiResult.Error>(harness.manager.reanchorActiveVideoSession(positionSeconds = 60.0)).code)
        // A generic replan error is uncertain: the journal retains the exact intent and
        // refuses a new one until that session stops, but the active attempt stays owned.
        assertEquals(
            "replan_pending",
            assertIs<ApiResult.Error>(harness.manager.reanchorActiveVideoSession(positionSeconds = 120.0)).error,
        )
        assertEquals("session-1", harness.manager.activeSessionIdForTest())
        assertEquals(1, harness.replanBodies.size)
    }

    @Test
    fun failedImmediateStartupReplanStopsAllocatedSessionAndClearsAttempt() = runTest {
        // An unknown runtime correction is a route this client cannot execute,
        // so the manager replans immediately at startup — and that replan fails.
        val harness = Harness(
            response(plan().copy(runtimeCorrections = listOf("future_runtime_fix"))),
        ) { _, _ ->
            MockResponse(
                HttpStatusCode.InternalServerError,
                """{"error":"replan_failed","message":"Could not replace unexecutable route"}""",
            )
        }

        assertIs<ApiResult.Error>(harness.manager.startResult())
        assertEquals(listOf("session-1"), harness.stoppedSessionIds)

        val retry = harness.manager.replanActiveVideoSession(
            classification = "player_failure",
            positionSeconds = 0.0,
            audioTrackIndex = 1,
            subtitleTrackIndex = null,
        )
        assertEquals("playback_attempt_not_active", assertIs<ApiResult.Error>(retry).error)
    }

    @Test
    fun concurrentReanchorsAreSerialized() = runTest {
        val initial = plan()
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val harness = Harness(response(initial)) { index, body ->
            if (index == 0) {
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
            success(response(reanchored(initial, body["position_seconds"]!!.jsonPrimitive.double)))
        }
        harness.manager.start()

        val first = async { harness.manager.reanchorActiveVideoSession(positionSeconds = 30.0) }
        firstEntered.await()
        val second = async { harness.manager.reanchorActiveVideoSession(positionSeconds = 60.0) }
        repeat(3) { yield() }
        assertEquals(1, harness.replanBodies.size)

        releaseFirst.complete(Unit)
        assertIs<ApiResult.Success<VideoSessionStartV3>>(first.await())
        assertIs<ApiResult.Success<VideoSessionStartV3>>(second.await())
        assertEquals(listOf(30.0, 60.0), harness.replanBodies.map { it["position_seconds"]!!.jsonPrimitive.double })
    }

    @Test
    fun seekFailureRecoveryCanChangeRouteButNotPlaybackIntent() = runTest {
        val initial = plan()
        val fallback = initial.copy(
            planId = "plan-2",
            planAttemptKey = "v3:00000000000000a2",
            delivery = PlaybackDelivery.SERVER_TRANSCODE_HLS,
            stream = initial.stream.copy(url = "/api/v2/stream/session-1/seek-recovery.m3u8"),
            effectiveRecipe = initial.effectiveRecipe.copy(audioCodec = "aac"),
            decisionReason = "seek_transport_fallback",
        )
        val thirdRoute = fallback.copy(
            planId = "plan-3",
            planAttemptKey = "v3:00000000000000a3",
            stream = fallback.stream.copy(container = "fmp4"),
        )
        val harness = Harness(response(initial)) { index, _ ->
            success(response(if (index == 0) fallback else thirdRoute))
        }
        harness.manager.start()
        assertTrue(harness.manager.recordTransportReopen())

        val recovered = harness.manager.recoverActiveVideoSessionAfterSeek(
            positionSeconds = 90.0,
            classification = "seek_parser_failure",
            message = "Extractor could not resume after seek.",
        )

        val ready = assertIs<VideoSessionStartV3.Ready>(
            assertIs<ApiResult.Success<VideoSessionStartV3>>(recovered).data,
        )
        val request = harness.replanBodies.first()
        assertEquals(SEEK_FAILURE_RECOVERY_V3_OPERATION, request.string("operation"))
        assertEquals("original", request.string("quality_preference"))
        assertEquals("seek_parser_failure", request["failure"]!!.jsonObject.string("classification"))
        assertEquals("file:42:audio:1", request["selected_tracks"]!!.jsonObject["audio"]!!.jsonObject.string("id"))
        assertEquals(42, ready.plan.requestedMediaFileId)
        assertEquals(42, ready.plan.effectiveMediaFileId)
        assertEquals("plan-2", ready.plan.planId)

        harness.manager.recoverActiveVideoSessionAfterSeek(
            positionSeconds = 120.0,
            classification = "seek_decoder_failure",
        )
        val history = harness.replanBodies[1]["attempted_plan_keys"]!!.jsonArray
            .map { it.jsonPrimitive.content }
        assertTrue(request["attempted_plan_keys"]!!.jsonArray.all { it.jsonPrimitive.content in history })
        assertTrue(ready.planAttemptKey in history)
    }

    @Test
    fun seekFailureRecoveryTreatsOmittedOptionalMediaIdsAsUnchanged() = runTest {
        val initial = plan()
        val fallback = initial.copy(
            planId = "plan-2",
            planAttemptKey = "v3:00000000000000a2",
            stream = initial.stream.copy(url = "/api/v2/stream/session-1/seek-recovery.m3u8"),
            requestedMediaFileId = null,
            effectiveMediaFileId = null,
        )
        val harness = Harness(response(initial)) { _, _ -> success(response(fallback)) }
        harness.manager.start()

        val result = harness.manager.recoverActiveVideoSessionAfterSeek(
            positionSeconds = 90.0,
            classification = "seek_parser_failure",
        )

        assertIs<VideoSessionStartV3.Ready>(
            assertIs<ApiResult.Success<VideoSessionStartV3>>(result).data,
        )
    }

    @Test
    fun seekFailureRecoveryRejectsFileSwitchAndRetainsAttempt() = runTest {
        val initial = plan()
        val switchedFile = initial.copy(
            planId = "plan-other-file",
            planAttemptKey = "v3:00000000000000b1",
            requestedMediaFileId = 84,
            effectiveMediaFileId = 84,
            selectedTracks = SelectedPlaybackTracksV3(
                audio = PlaybackTrackIdentityV3("file:84:audio:1", 1),
            ),
        )
        val fallback = initial.copy(
            planId = "plan-2",
            planAttemptKey = "v3:00000000000000a2",
            delivery = PlaybackDelivery.SERVER_TRANSCODE_HLS,
            effectiveRecipe = initial.effectiveRecipe.copy(audioCodec = "aac"),
        )
        val harness = Harness(response(initial)) { index, _ ->
            success(response(if (index == 0) switchedFile else fallback))
        }
        harness.manager.start()

        val rejected = harness.manager.recoverActiveVideoSessionAfterSeek(
            positionSeconds = 90.0,
            classification = "seek_parser_failure",
        )
        assertEquals("invalid_seek_recovery_response", assertIs<ApiResult.Error>(rejected).error)

        assertIs<ApiResult.Success<VideoSessionStartV3>>(
            harness.manager.recoverActiveVideoSessionAfterSeek(
                positionSeconds = 90.0,
                classification = "seek_parser_failure",
            ),
        )
    }

    @Test
    fun replanEchoesInventorySubtitleIdAndSynthesizesChangedAudioId() = runTest {
        val initial = plan().copy(
            effectiveMediaFileId = 84,
            selectedTracks = SelectedPlaybackTracksV3(
                audio = PlaybackTrackIdentityV3("file:84:audio:1", 1),
            ),
            subtitle = PlaybackSubtitleDecisionV3(
                inventory = listOf(
                    PlaybackSubtitleInventoryItemV3(
                        trackId = "server-subtitle-0",
                        combinedIndex = 0,
                        source = "external",
                        delivery = "sidecar",
                        url = "/api/v2/stream/session-1/subtitles/0.vtt",
                    ),
                    PlaybackSubtitleInventoryItemV3(
                        trackId = "server-subtitle-1",
                        combinedIndex = 1,
                        source = "embedded",
                        delivery = "sidecar",
                        url = "/api/v2/stream/session-1/subtitles/1.vtt",
                    ),
                    PlaybackSubtitleInventoryItemV3(
                        trackId = "server-subtitle-2",
                        combinedIndex = 2,
                        source = "embedded",
                        delivery = "burn_in_only",
                    ),
                    PlaybackSubtitleInventoryItemV3(
                        trackId = "server-owned-subtitle-id",
                        combinedIndex = 3,
                        source = "embedded",
                        codec = "ass",
                        delivery = "sidecar",
                        url = "/api/v2/stream/session-1/subtitles/3.ass",
                    ),
                ),
            ),
        )
        val replanned = initial.copy(
            planId = "plan-2",
            planAttemptKey = "v3:00000000000000a2",
            selectedTracks = SelectedPlaybackTracksV3(
                audio = PlaybackTrackIdentityV3("file:84:audio:2", 2),
                subtitle = PlaybackTrackIdentityV3("server-owned-subtitle-id", 3),
            ),
            subtitle = PlaybackSubtitleDecisionV3(
                mode = PlaybackSubtitleModeV3.RENDER,
                trackId = "server-owned-subtitle-id",
                artifact = PlaybackSubtitleArtifactV3(
                    url = "/api/v2/stream/session-1/subtitles/3.vtt",
                    mimeType = "text/vtt",
                    format = "webvtt",
                ),
                inventory = initial.subtitle.inventory,
            ),
        )
        val harness = Harness(response(initial)) { _, _ -> success(response(replanned)) }
        harness.manager.start()

        val result = harness.manager.replanActiveVideoSession(
            classification = "audio_track_changed",
            positionSeconds = 15.0,
            audioTrackIndex = 2,
            subtitleTrackIndex = 3,
        )

        assertIs<VideoSessionStartV3.Ready>(
            assertIs<ApiResult.Success<VideoSessionStartV3>>(
                result,
                "track-identity replan failed: $result",
            ).data,
        )
        val selectedTracks = harness.replanBodies.single()["selected_tracks"]!!.jsonObject
        assertEquals("file:84:audio:2", selectedTracks["audio"]!!.jsonObject.string("id"))
        assertEquals("server-owned-subtitle-id", selectedTracks["subtitle"]!!.jsonObject.string("id"))
    }

    @Test
    fun `a network quality pair replaces the quality and cap for this and later replans`() = runTest {
        val initial = plan()
        val harness = Harness(response(initial)) { index, _ ->
            success(response(initial.copy(planId = "plan-${index + 2}", planAttemptKey = "v3:00000000000000b$index")))
        }
        harness.manager.start()
        assertEquals(PlaybackQualityPair("original", null), harness.manager.activeVideoQualityPair())

        val cellular = PlaybackQualityPair("720p", 2_000)
        val moved = harness.manager.replanActiveVideoSession(
            classification = "quality_changed",
            positionSeconds = 30.0,
            audioTrackIndex = 1,
            subtitleTrackIndex = null,
            qualityPair = cellular,
        )

        assertIs<VideoSessionStartV3.Ready>(assertIs<ApiResult.Success<VideoSessionStartV3>>(moved).data)
        val request = harness.replanBodies.single()
        assertEquals("quality_change", request.string("operation"))
        assertEquals("720p", request.string("quality_preference"))
        assertEquals(2_000, request["bandwidth_cap_kbps"]!!.jsonPrimitive.int)
        assertEquals(cellular, harness.manager.activeVideoQualityPair())

        // A later replan that names no pair keeps the new one.
        harness.manager.replanActiveVideoSession(
            classification = "audio_track_changed",
            positionSeconds = 40.0,
            audioTrackIndex = 1,
            subtitleTrackIndex = null,
        )
        assertEquals("720p", harness.replanBodies[1].string("quality_preference"))
        assertEquals(2_000, harness.replanBodies[1]["bandwidth_cap_kbps"]!!.jsonPrimitive.int)

        // An uncapped pair lifts the cap.
        harness.manager.replanActiveVideoSession(
            classification = "quality_changed",
            positionSeconds = 50.0,
            audioTrackIndex = 1,
            subtitleTrackIndex = null,
            qualityPair = PlaybackQualityPair("auto", null),
        )
        assertEquals("auto", harness.replanBodies[2].string("quality_preference"))
        assertTrue(harness.replanBodies[2]["bandwidth_cap_kbps"].let { it == null || it is JsonNull })
        assertEquals(PlaybackQualityPair("auto", null), harness.manager.activeVideoQualityPair())
    }

    @Test
    fun `an Auto picked in the player is staged with the cap it is given`() = runTest {
        val initial = plan()
        val harness = Harness(response(initial)) { index, _ ->
            success(response(initial.copy(planId = "plan-${index + 2}", planAttemptKey = "v3:00000000000000c$index")))
        }
        // The session started under a 40 Mbps cap.
        assertIs<ApiResult.Success<VideoSessionStartV3>>(
            harness.manager.startVideoSessionV3(
                fileId = 42,
                profileId = "profile-1",
                capabilities = ClientCodecCapabilities(),
                clientPlaybackContext = ClientPlaybackContext(formFactor = "mobile", appVersion = "test"),
                audioTrackIndex = 1,
                subtitleTrackIndex = null,
                qualityPreference = "1080p",
                startPosition = 0.0,
                maxBitrateKbps = 40_000,
            ),
        )

        val staged = harness.manager.stageActiveVideoSessionReplan(
            classification = "quality_changed",
            positionSeconds = 30.0,
            audioTrackIndex = 1,
            subtitleTrackIndex = null,
            qualityPreference = "auto",
            qualityPair = PlaybackQualityPair("auto", 2_000),
        )

        assertIs<ApiResult.Success<StagedVideoReplan>>(staged)
        val request = harness.replanBodies.single()
        assertEquals("quality_change", request.string("operation"))
        assertEquals("auto", request.string("quality_preference"))
        assertEquals(2_000, request["bandwidth_cap_kbps"]!!.jsonPrimitive.int)
    }

    private class Harness(
        startResponse: PlaybackDecisionResponseV3,
        networkEvidenceProvider: PlaybackNetworkEvidenceProvider = PlaybackNetworkEvidenceProvider.None,
        /** What the server's playback capabilities advertise beyond sequenced progress. */
        capabilityFeatures: List<String> = emptyList(),
        private val replanResponse: suspend (Int, JsonObject) -> MockResponse,
    ) {
        val startBodies: MutableList<JsonObject> = Collections.synchronizedList(mutableListOf())
        val replanBodies: MutableList<JsonObject> = Collections.synchronizedList(mutableListOf())
        val stoppedSessionIds: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private val replanIndex = AtomicInteger()
        private val identity = SeekIdentity()
        private val journal = SeekPlaybackJournal()
        private val client = HttpClient(
            MockEngine { request ->
                val path = request.url.encodedPath
                val response = when {
                    path == "/api/v2/playback/capabilities" -> MockResponse(HttpStatusCode.OK, """{"installation_id":"11111111-1111-4111-8111-111111111111","revision":"1","state":"available","allowed":true,"protocol_versions":[3],"features":[${(listOf("sequenced_progress_v1") + capabilityFeatures).joinToString(",") { "\"$it\"" }}],"deliveries":["server_remux_hls"]}""")
                    path == "/api/v2/account/me" -> MockResponse(HttpStatusCode.OK, """{"id":"account-1","username":"test","email":"","role":"user"}""")
                    path == "/api/v2/playback/start" -> {
                        startBodies += SiloJson.parseToJsonElement(
                            request.body.toByteArray().decodeToString(),
                        ).jsonObject
                        MockResponse(HttpStatusCode.Created, seekWireDecision(startResponse))
                    }
                    path.endsWith("/replan") -> {
                        val body = SiloJson.parseToJsonElement(
                            request.body.toByteArray().decodeToString(),
                        ).jsonObject
                        replanBodies += body
                        replanResponse(replanIndex.getAndIncrement(), body)
                    }
                    path == "/api/v2/playback/route-events" -> {
                        val body = SiloJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        MockResponse(HttpStatusCode.Accepted, """{"event_id":${body["event_id"]},"outcome":"accepted"}""")
                    }
                    request.method == HttpMethod.Delete && path.startsWith("/api/v2/playback/") -> {
                        stoppedSessionIds += path.substringAfterLast('/')
                        val body = SiloJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        MockResponse(HttpStatusCode.OK, """{"stop_id":${body["stop_id"]},"outcome":"stopped"}""")
                    }
                    else -> error("Unexpected request ${request.method.value} $path")
                }
                respond(
                    content = response.body,
                    status = response.status,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            },
        ) {
            install(ContentNegotiation) { json(SiloJson) }
        }
        private val sequenced = SequencedPlayback(PlaybackV2Api(client, ApiV2Gate.Unrestricted), identity, identity, journal) {
            java.util.UUID.randomUUID().toString()
        }
        val manager = PlaybackSessionManager(
            playbackRepository = PlaybackRepository(sequenced),
            tokenManager = identity,
            networkEvidenceProvider = networkEvidenceProvider,
        )
    }

    private suspend fun PlaybackSessionManager.start(
        pausedTimeout: Boolean = false,
        headerAuthenticatedMedia: Boolean = false,
    ): ApiResult.Success<VideoSessionStartV3> = assertIs(startResult(pausedTimeout, headerAuthenticatedMedia))

    private suspend fun PlaybackSessionManager.startResult(
        pausedTimeout: Boolean = false,
        headerAuthenticatedMedia: Boolean = false,
    ): ApiResult<VideoSessionStartV3> =
        startVideoSessionV3(
                fileId = 42,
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
                audioTrackIndex = 1,
                subtitleTrackIndex = null,
                qualityPreference = "original",
                startPosition = 0.0,
                subtitleFidelityPreference = SubtitleFidelityPreference.PRESERVE,
                pausedTimeout = pausedTimeout,
                headerAuthenticatedMedia = headerAuthenticatedMedia,
        )

    private fun plan(): PlaybackPlanV3 = PlaybackPlanV3(
        planId = "plan-1",
        sessionId = "session-1",
        // Server-minted and opaque. Fixtures use the server's `v3:%016x` shape
        // and give every distinct route its own key, because the client's loop
        // guard compares keys and can no longer derive one to tell routes apart.
        planAttemptKey = "v3:00000000000000a1",
        delivery = PlaybackDelivery.SERVER_REMUX_HLS,
        stream = PlaybackStreamV3(
            url = "/api/v2/stream/session-1/master.m3u8",
            protocol = PlaybackStreamProtocol.HLS,
            container = "mpegts",
            mimeType = "application/x-mpegURL",
        ),
        selectedTracks = SelectedPlaybackTracksV3(
            audio = PlaybackTrackIdentityV3("file:42:audio:1", 1),
        ),
        effectiveRecipe = PlaybackEffectiveRecipeV3(
            videoCodec = "hevc",
            audioCodec = "eac3",
            width = 3840,
            height = 2160,
            frameRate = 23.976,
            bitrateKbps = 45_000,
            dynamicRange = "dolby_vision",
            audioChannels = 8,
            audioLayout = "7.1",
        ),
        decisionReason = "container_requires_hls_remux",
        requestedMediaFileId = 42,
        effectiveMediaFileId = 42,
    )

    private fun reanchored(plan: PlaybackPlanV3, position: Double): PlaybackPlanV3 = plan.copy(
        stream = plan.stream.copy(url = "/api/v2/stream/session-1/reanchored-$position.m3u8"),
        timeline = PlaybackTimelineV3(
            sourceStartSeconds = position,
            streamOriginSeconds = position,
            playerStartSeconds = 0.0,
            timelineOffsetSeconds = position,
            canSeekAnywhere = false,
            seekRestoration = "source_position",
        ),
    )

    private fun response(
        plan: PlaybackPlanV3,
        sessionId: String = "session-1",
        features: List<String> = listOf(
            PLAYBACK_PLAN_V3_FEATURE,
            NEUTRAL_PLAYBACK_V3_CONTRACT_FEATURE,
                    SEQUENCED_PROGRESS_FEATURE,
            SEEK_REANCHOR_V3_FEATURE,
        ),
    ): PlaybackDecisionResponseV3 = PlaybackDecisionResponseV3(
        protocolVersion = 3,
        serverFeatures = features,
        outcome = PlaybackDecisionOutcome.PLAYABLE,
        sessionId = sessionId,
        playbackPlan = plan,
    )

    private fun success(response: PlaybackDecisionResponseV3): MockResponse =
        MockResponse(HttpStatusCode.OK, seekWireDecision(response))

    private fun JsonObject.string(name: String): String = getValue(name).jsonPrimitive.content

    private data class MockResponse(val status: HttpStatusCode, val body: String)
}

private class SeekIdentity : TokenManager by TokenManagerImpl(), DurableLoginAuthorityProvider {
    val scope = AuthScopeSnapshot("server-1", "profile-1", "https://example.invalid", "proof",
        identityGeneration = 1, isIdentityGenerationStamped = true, credentialEpoch = 1)
    override suspend fun snapshotCurrentScope() = scope
    override suspend fun snapshotDurableLoginAuthority() = DurableLoginAuthority("login-1", scope)
}

/** v2 serves file identities as strings; the fixtures above build them as ints. */
private fun seekWireDecision(response: PlaybackDecisionResponseV3): String {
    fun wire(value: JsonElement, key: String = ""): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.mapValues { (name, child) -> wire(child, name) })
        is JsonArray -> JsonArray(value.map { wire(it) })
        is JsonPrimitive -> if (key in setOf("requested_media_file_id", "effective_media_file_id", "media_file_id"))
            JsonPrimitive(value.content) else value
    }
    return wire(SiloJson.parseToJsonElement(SiloJson.encodeToString(response))).toString()
}

private class SeekPlaybackJournal : PlaybackJournalStore {
    var entries = emptyList<PlaybackJournalEntry>()
    override suspend fun read() = entries
    override suspend fun write(entries: List<PlaybackJournalEntry>) {
        this.entries = SiloJson.decodeFromString(SiloJson.encodeToString(entries))
    }
}


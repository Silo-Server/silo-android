package org.siloserver.silo.model.playback

import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import org.siloserver.silo.network.SiloJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PlaybackProtocolV3Test {
    private val neutralServerFeatures = listOf(
        PLAYBACK_PLAN_V3_FEATURE,
        NEUTRAL_PLAYBACK_V3_CONTRACT_FEATURE,
    )
    private val plan = PlaybackPlanV3(
        planId = "plan-1",
        planAttemptKey = "v3:0000000000000001",
        sessionId = "session-1",
        delivery = PlaybackDelivery.ORIGINAL_HTTP,
        stream = PlaybackStreamV3(
            url = "/api/v1/playback/session-1/stream",
            protocol = PlaybackStreamProtocol.HTTP_PROGRESSIVE,
            container = "mkv",
            mimeType = "video/x-matroska",
            headers = mapOf("X-Playback-Token" to "token"),
        ),
        effectiveRecipe = PlaybackEffectiveRecipeV3(
            videoCodec = "hevc",
            audioCodec = "truehd",
            width = 3840,
            height = 2160,
            dynamicRange = "dolby_vision_p8_1",
        ),
        decisionReason = "original_compatible",
        requestedMediaFileId = 42,
        effectiveMediaFileId = 84,
    )

    @Test
    fun preNeutralV3ServerRequiresUpgradeInsteadOfEnteringAnIncompatibleSession() {
        val result = PlaybackDecisionResponseV3(
            protocolVersion = PLAYBACK_PROTOCOL_V3,
            serverFeatures = listOf(PLAYBACK_PLAN_V3_FEATURE),
            sessionId = "draft-v3-session",
        ).validateForMedia3()

        assertEquals(PlaybackV3Validation.Incompatible("draft-v3-session"), result)
    }

    @Test
    fun legacyPlanShapeDecodesTolerantlyBeforeCompatibilityGate() {
        val decoded = SiloJson.decodeFromString<PlaybackDecisionResponseV3>(
            """{"session_id":"legacy-session","playback_plan":{"plan_id":"old","delivery":"original_http","engine":"media3_direct"}}""",
        )
        assertEquals("legacy-session", decoded.sessionId)
        assertEquals(null, decoded.playbackPlan)
        assertEquals(PlaybackV3Validation.Incompatible("legacy-session"), decoded.validateForMedia3())
    }

    @Test
    fun aPlanWithoutAnAttemptKeyOrAConsistentInventoryIsTerminal() {
        fun inventory(combinedIndex: Int, delivery: String) = PlaybackSubtitleDecisionV3(
            inventory = listOf(
                PlaybackSubtitleInventoryItemV3(
                    trackId = "track",
                    combinedIndex = combinedIndex,
                    source = "external",
                    delivery = delivery,
                    url = "/stream/session-1/subtitles/0.vtt",
                ),
            ),
        )
        mapOf(
            "no server-minted attempt key" to plan.copy(planAttemptKey = ""),
            "gapped ordinals" to plan.copy(subtitle = inventory(combinedIndex = 1, delivery = SUBTITLE_DELIVERY_SIDECAR)),
            "unknown delivery" to plan.copy(subtitle = inventory(combinedIndex = 0, delivery = "future_delivery")),
            "selected track not in the inventory" to plan.copy(
                selectedTracks = SelectedPlaybackTracksV3(subtitle = PlaybackTrackIdentityV3("missing-track", 0)),
                subtitle = PlaybackSubtitleDecisionV3(inventory = emptyList()),
            ),
        ).forEach { (defect, candidate) ->
            val result = PlaybackDecisionResponseV3(
                protocolVersion = PLAYBACK_PROTOCOL_V3,
                serverFeatures = neutralServerFeatures,
                outcome = PlaybackDecisionOutcome.PLAYABLE,
                playbackPlan = candidate,
            ).validateForMedia3()

            assertEquals("invalid_playback_plan", assertIs<PlaybackV3Validation.Terminal>(result, defect).reason, defect)
        }
    }

    @Test
    fun subtitleSelectedByTrackIdAloneStaysPlayable() {
        val trackId = "file:42:subtitle:0"
        val result = PlaybackDecisionResponseV3(
            protocolVersion = PLAYBACK_PROTOCOL_V3,
            serverFeatures = neutralServerFeatures,
            outcome = PlaybackDecisionOutcome.PLAYABLE,
            playbackPlan = plan.copy(
                selectedTracks = SelectedPlaybackTracksV3(
                    subtitle = PlaybackTrackIdentityV3(trackId, index = null),
                ),
                subtitle = PlaybackSubtitleDecisionV3(
                    inventory = listOf(
                        PlaybackSubtitleInventoryItemV3(
                            trackId = trackId,
                            combinedIndex = 0,
                            source = "external",
                            delivery = SUBTITLE_DELIVERY_SIDECAR,
                            url = "/stream/session-1/subtitles/0.vtt",
                        ),
                    ),
                ),
            ),
        ).validateForMedia3()

        val playable = assertIs<PlaybackV3Validation.Playable>(result)
        assertEquals(0, playable.plan.resolvedSelectedSubtitleIndex())
    }

    @Test
    fun adaptationUnavailableIsTerminal() {
        val result = PlaybackDecisionResponseV3(
            protocolVersion = 3,
            serverFeatures = neutralServerFeatures,
            outcome = PlaybackDecisionOutcome.ADAPTATION_UNAVAILABLE,
            terminal = PlaybackTerminalV3("transcoding_disabled", "No compatible direct route.", false),
        ).validateForMedia3()
        assertEquals(
            PlaybackV3Validation.Terminal("transcoding_disabled", "No compatible direct route.", false),
            result,
        )
    }

    @Test
    fun unsupportedHeaderRefreshFailsClosed() {
        val result = PlaybackDecisionResponseV3(
            protocolVersion = 3,
            serverFeatures = neutralServerFeatures,
            outcome = PlaybackDecisionOutcome.PLAYABLE,
            playbackPlan = plan.copy(
                stream = plan.stream.copy(
                    headerRefresh = PlaybackHeaderRefreshMode.REFRESH_ENDPOINT,
                    headerRefreshUrl = "/refresh",
                ),
            ),
        ).validateForMedia3()
        assertEquals(
            "unsupported_header_refresh",
            assertIs<PlaybackV3Validation.Terminal>(result).reason,
        )
    }

    @Test
    fun unknownClientTransformationRequestsAReplan() {
        val result = PlaybackDecisionResponseV3(
            protocolVersion = 3,
            serverFeatures = neutralServerFeatures,
            outcome = PlaybackDecisionOutcome.PLAYABLE,
            playbackPlan = plan.copy(
                transformations = listOf(
                    PlaybackTransformationV3(
                        name = "client_future_transform",
                        executor = PlaybackTransformationExecutor.CLIENT,
                        recipeVersion = "99",
                    ),
                ),
            ),
        ).validateForMedia3()

        assertEquals(
            "unsupported_client_transformation:client_future_transform:99",
            assertIs<PlaybackV3Validation.ReplanRequired>(result).reason,
        )
    }

    @Test
    fun clientTransformationRequiresOriginalDelivery() {
        // A client-side Dolby Vision rewrite edits the elementary stream on its
        // way into the decoder, which the client only owns while playing the
        // original file. On a server-produced delivery the server already made
        // the dynamic-range decision.
        val result = PlaybackDecisionResponseV3(
            protocolVersion = 3,
            serverFeatures = neutralServerFeatures,
            outcome = PlaybackDecisionOutcome.PLAYABLE,
            playbackPlan = plan.copy(
                delivery = PlaybackDelivery.SERVER_TRANSCODE_HLS,
                stream = plan.stream.copy(protocol = PlaybackStreamProtocol.HLS),
                transformations = listOf(
                    PlaybackTransformationV3(
                        name = CLIENT_DV7_TO_HDR10,
                        executor = PlaybackTransformationExecutor.CLIENT,
                        recipeVersion = CLIENT_DV_TRANSFORM_RECIPE_VERSION,
                    ),
                ),
            ),
        ).validateForMedia3()

        assertEquals(
            "client_transformation_requires_original_delivery",
            assertIs<PlaybackV3Validation.ReplanRequired>(result).reason,
        )
    }

    @Test
    fun clientTransformationExecutionPreservesOwnershipAndRejectsConflicts() {
        val reservedServerTransform = plan.copy(
            transformations = listOf(
                PlaybackTransformationV3(
                    name = CLIENT_DV7_TO_DV81,
                    executor = PlaybackTransformationExecutor.SERVER,
                ),
            ),
        )
        assertTrue(reservedServerTransform.executableMedia3ClientTransformations().isEmpty())

        val conflicting = PlaybackDecisionResponseV3(
            protocolVersion = 3,
            serverFeatures = neutralServerFeatures,
            outcome = PlaybackDecisionOutcome.PLAYABLE,
            playbackPlan = plan.copy(
                transformations = listOf(
                    PlaybackTransformationV3(
                        CLIENT_DV7_TO_DV81,
                        PlaybackTransformationExecutor.CLIENT,
                    ),
                    PlaybackTransformationV3(
                        CLIENT_DV7_TO_HDR10,
                        PlaybackTransformationExecutor.CLIENT,
                    ),
                ),
            ),
        ).validateForMedia3()
        assertEquals(
            "conflicting_client_video_transformations",
            assertIs<PlaybackV3Validation.ReplanRequired>(conflicting).reason,
        )
    }

    @Test
    fun clientOwnedProgressSerializesAnExplicitZeroFileLocalStart() {
        val encoded = SiloJson.encodeToString(
            PlaybackStartRequestV3(
                clientFeatures = PLAYBACK_START_CLIENT_FEATURES_V3,
                fileId = 12,
                profileId = "profile",
                playbackAttemptId = "audiobook-attempt",
                subtitleFidelityPreference = SubtitleFidelityPreference.PRESERVE,
                startPosition = 0.0,
                progressPersistence = ProgressPersistenceV3.CLIENT,
                capabilities = ClientCodecCapabilities(),
                clientPlaybackContext = ClientPlaybackContext(formFactor = "mobile", appVersion = "test"),
            ),
        )

        assertTrue(encoded.contains("\"start_position\":0.0"))
        assertTrue(encoded.contains("\"progress_persistence\":\"client\""))
    }

    @Test
    fun startAndReplanRequestsCarryTheBitrateCapButNoNetworkEstimate() {
        val start = SiloJson.encodeToString(
            PlaybackStartRequestV3(
                clientFeatures = PLAYBACK_START_CLIENT_FEATURES_V3,
                fileId = 12,
                profileId = "profile",
                playbackAttemptId = "attempt",
                subtitleFidelityPreference = SubtitleFidelityPreference.PRESERVE,
                bandwidthCapKbps = 15_000,
                capabilities = ClientCodecCapabilities(),
                clientPlaybackContext = ClientPlaybackContext(formFactor = "tv", appVersion = "test"),
            ),
        )
        val replan = SiloJson.encodeToString(
            PlaybackReplanRequestV3(
                clientFeatures = PLAYBACK_START_CLIENT_FEATURES_V3,
                playbackAttemptId = "attempt",
                replanRequestId = "request",
                failedPlanId = "plan",
                planAttemptId = "plan-attempt",
                planAttemptKey = "key",
                attemptedPlanKeys = listOf("key"),
                attemptCount = 2,
                positionSeconds = 10.0,
                bandwidthCapKbps = 8_000,
                selectedTracks = SelectedPlaybackTracksV3(),
                failure = PlaybackFailureV3("transport_stall"),
                capabilities = ClientCodecCapabilities(),
                clientPlaybackContext = ClientPlaybackContext(formFactor = "tv", appVersion = "test"),
            ),
        )

        assertTrue(start.contains("\"bandwidth_cap_kbps\":15000"))
        assertTrue(replan.contains("\"bandwidth_cap_kbps\":8000"))
        // No estimate: Media3's figure can understate the link and make Auto
        // convert. `metered` goes out false: older servers require it on
        // /api/v2 and drop Auto to their metered limit on a true one.
        for (body in listOf(start, replan)) {
            assertTrue(body.contains("\"metered\":false"))
            assertFalse(body.contains("\"bandwidth_estimate_kbps\""))
        }
        assertFalse(replan.contains("\"operation\""))
    }

    @Test
    fun layoutAwarePassthroughSerializesExactRouteEvidence() {
        val passthrough = AudioPassthroughCapabilities(
            passthroughCodecs = listOf("truehd"),
            maxChannels = 8,
            entries = listOf(
                AudioPassthroughEntry(
                    codec = "truehd",
                    channelCounts = listOf(2, 6, 8),
                    layouts = listOf("stereo", "5.1(side)", "7.1"),
                ),
            ),
        )
        val context = ClientPlaybackContext(
            formFactor = "tv",
            appVersion = "test",
            output = PlaybackOutputContext(audioPassthrough = passthrough),
        )
        val encoded = SiloJson.encodeToString(context)

        assertTrue(encoded.contains("\"channel_counts\":[2,6,8]"))
        assertTrue(encoded.contains("\"layouts\":[\"stereo\",\"5.1(side)\",\"7.1\"]"))
        // The context itself carries no feature list: feature advertisement
        // lives only in the request's top-level `client_features`, and the
        // layout-aware claim is earned by enumerating real layouts.
        assertFalse(encoded.contains(LAYOUT_AWARE_PASSTHROUGH_FEATURE))
        assertTrue(LAYOUT_AWARE_PASSTHROUGH_FEATURE in playbackClientFeaturesV3(context))
        assertFalse(
            LAYOUT_AWARE_PASSTHROUGH_FEATURE in
                playbackClientFeaturesV3(context.copy(output = PlaybackOutputContext())),
        )
    }

    @Test
    fun `watch party starts pin the file and solo starts leave the field out`() {
        fun encode(allow: Boolean?) = SiloJson.encodeToString(
            PlaybackStartRequestV3(
                clientFeatures = PLAYBACK_START_CLIENT_FEATURES_V3,
                fileId = 12,
                profileId = "profile",
                playbackAttemptId = "attempt",
                subtitleFidelityPreference = SubtitleFidelityPreference.PRESERVE,
                capabilities = ClientCodecCapabilities(),
                clientPlaybackContext = ClientPlaybackContext(formFactor = "mobile", appVersion = "test"),
                allowAlternateVersions = allow,
            ),
        )
        assertFalse(encode(null).contains("allow_alternate_versions"))
        assertTrue(encode(false).contains("\"allow_alternate_versions\":false"))
    }
}

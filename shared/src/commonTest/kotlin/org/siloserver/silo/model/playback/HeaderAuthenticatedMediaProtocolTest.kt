package org.siloserver.silo.model.playback

import org.siloserver.silo.network.SiloJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class HeaderAuthenticatedMediaProtocolTest {
    private val context = ClientPlaybackContext(formFactor = "tv", appVersion = "test")
    private val both = listOf(HEADER_AUTHENTICATED_MEDIA_V1_FEATURE, AUTHORIZED_MEDIA_ORIGINS_V1_FEATURE)

    private fun start(features: List<String>) = PlaybackStartRequestV3(
        clientFeatures = features,
        fileId = 42,
        profileId = "profile",
        playbackAttemptId = "attempt",
        subtitleFidelityPreference = SubtitleFidelityPreference.PRESERVE,
        capabilities = ClientCodecCapabilities(),
        clientPlaybackContext = context,
    )

    private fun replan(features: List<String>) = PlaybackReplanRequestV3(
        clientFeatures = features,
        playbackAttemptId = "attempt",
        replanRequestId = "replan",
        failedPlanId = "plan",
        planAttemptId = "plan-attempt",
        planAttemptKey = "key",
        attemptedPlanKeys = emptyList(),
        attemptCount = 1,
        positionSeconds = 12.0,
        selectedTracks = SelectedPlaybackTracksV3(),
        capabilities = ClientCodecCapabilities(),
        clientPlaybackContext = context,
    )

    @Test
    fun `only a caller that asks lists the two features`() {
        // What Cast and audiobook starts send: the list from before the features existed.
        assertEquals(PLAYBACK_START_CLIENT_FEATURES_V3, playbackClientFeaturesV3(context))
        assertEquals(
            PLAYBACK_START_CLIENT_FEATURES_V3 + PAUSED_TIMEOUT_V1_FEATURE,
            playbackClientFeaturesV3(context, pausedTimeout = true),
        )
        // The paused-timeout answer is a separate choice.
        assertEquals(
            PLAYBACK_START_CLIENT_FEATURES_V3 + both,
            playbackClientFeaturesV3(context, headerAuthenticatedMedia = true),
        )
        assertEquals(
            PLAYBACK_START_CLIENT_FEATURES_V3 + PAUSED_TIMEOUT_V1_FEATURE + both,
            playbackClientFeaturesV3(context, pausedTimeout = true, headerAuthenticatedMedia = true),
        )
    }

    @Test
    fun `a start that did not ask passes the gate untouched`() {
        val signed = start(playbackClientFeaturesV3(context, pausedTimeout = true))
        for (server in listOf(emptyList(), listOf(HEADER_AUTHENTICATED_MEDIA_V1_FEATURE), both)) {
            val gated = signed.gatedForHeaderAuthenticatedMedia(server)
            assertSame(signed.clientFeatures, gated.clientFeatures)
            assertEquals(SiloJson.encodeToString(signed), SiloJson.encodeToString(gated))
        }
    }

    @Test
    fun `a start lists only what the server advertises`() {
        val base = PLAYBACK_START_CLIENT_FEATURES_V3 + PAUSED_TIMEOUT_V1_FEATURE
        val asking = start(playbackClientFeaturesV3(context, pausedTimeout = true, headerAuthenticatedMedia = true))

        assertEquals(base, asking.gatedForHeaderAuthenticatedMedia(emptyList()).clientFeatures)
        assertEquals(
            base + HEADER_AUTHENTICATED_MEDIA_V1_FEATURE,
            asking.gatedForHeaderAuthenticatedMedia(listOf(HEADER_AUTHENTICATED_MEDIA_V1_FEATURE)).clientFeatures,
        )
        assertEquals(base + both, asking.gatedForHeaderAuthenticatedMedia(both).clientFeatures)
        // Proxy origins mean nothing without header authentication.
        assertEquals(
            base,
            asking.gatedForHeaderAuthenticatedMedia(listOf(AUTHORIZED_MEDIA_ORIGINS_V1_FEATURE)).clientFeatures,
        )
        assertEquals(
            base,
            start(base + AUTHORIZED_MEDIA_ORIGINS_V1_FEATURE).gatedForHeaderAuthenticatedMedia(both).clientFeatures,
        )
        // Idempotent, so a request can pass more than once.
        val once = asking.gatedForHeaderAuthenticatedMedia(both)
        assertSame(once.clientFeatures, once.gatedForHeaderAuthenticatedMedia(both).clientFeatures)
    }

    @Test
    fun `a replan lists exactly what its start listed`() {
        val base = PLAYBACK_START_CLIENT_FEATURES_V3 + PAUSED_TIMEOUT_V1_FEATURE
        val listings = listOf(
            base,
            base + HEADER_AUTHENTICATED_MEDIA_V1_FEATURE,
            base + AUTHORIZED_MEDIA_ORIGINS_V1_FEATURE,
            both.reversed() + base,
        )
        for (listed in listings) {
            assertEquals(base + both, replan(listed).echoingStartMediaAuthentication(base + both).clientFeatures)
            assertEquals(
                base + HEADER_AUTHENTICATED_MEDIA_V1_FEATURE,
                replan(listed).echoingStartMediaAuthentication(base + HEADER_AUTHENTICATED_MEDIA_V1_FEATURE).clientFeatures,
            )
            // A signed attempt never gains them.
            assertEquals(base, replan(listed).echoingStartMediaAuthentication(base).clientFeatures)
        }
        val signed = replan(base)
        assertSame(signed.clientFeatures, signed.echoingStartMediaAuthentication(base).clientFeatures)
    }

    @Test
    fun `the negotiated origin mark never reaches the wire`() {
        val plan = PlaybackPlanV3(
            planId = "plan-1",
            sessionId = "session-1",
            delivery = PlaybackDelivery.ORIGINAL_HTTP,
            stream = PlaybackStreamV3(
                url = "https://proxy.example/stream/v3/session-1",
                protocol = PlaybackStreamProtocol.HTTP_PROGRESSIVE,
            ),
            decisionReason = "direct",
        )
        assertNull(plan.authorizedMediaOriginSessionId)

        val marked = plan.copy(stream = plan.stream.copy(authorizedMediaOrigins = true))
        assertEquals("session-1", marked.authorizedMediaOriginSessionId)
        assertNull(marked.copy(sessionId = null).authorizedMediaOriginSessionId)

        val encoded = SiloJson.encodeToString(marked)
        assertFalse(encoded.contains("authorized", ignoreCase = true))
        assertFalse(SiloJson.decodeFromString<PlaybackPlanV3>(encoded).stream.authorizedMediaOrigins)
        assertTrue(marked.stream.authorizedMediaOrigins)
    }
}

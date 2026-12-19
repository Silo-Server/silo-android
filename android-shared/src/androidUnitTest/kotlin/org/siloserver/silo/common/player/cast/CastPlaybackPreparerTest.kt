package org.siloserver.silo.common.player.cast

import org.siloserver.silo.common.network.SiloClientBuildIdentity
import org.siloserver.silo.model.playback.PlaybackDelivery
import org.siloserver.silo.model.playback.PlaybackPlanV3
import org.siloserver.silo.model.playback.PlaybackStreamProtocol
import org.siloserver.silo.model.playback.PlaybackStreamV3
import org.siloserver.silo.model.playback.PlaybackSubtitleDecisionV3
import org.siloserver.silo.model.playback.PlaybackSubtitleInventoryItemV3
import org.siloserver.silo.model.playback.PlaybackTimelineV3
import org.siloserver.silo.model.playback.HLS_SUBTITLE_RENDITIONS_V1_FEATURE
import org.siloserver.silo.model.playback.playbackClientFeaturesV3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CastPlaybackPreparerTest {
    @org.junit.Test
    fun proxyRoutesCannotBecomeTokenizedCastUrls() {
        for (url in listOf("https://proxy.example/stream/v3/session-1", "https://proxy.example/stream/v3/session-1/subtitles/0.vtt?file_id=42")) {
            kotlin.test.assertFailsWith<IllegalArgumentException> { requireCastUrlCredentialCompatibility(url) }
        }
        requireCastUrlCredentialCompatibility("https://proxy.example/stream/subtitles/signed/0.vtt")
        requireCastUrlCredentialCompatibility("https://api.example/api/v2/stream/session/subtitles/0.vtt?st=opaque")
    }

    @Test
    fun signedCastUrlsAllowNumericDnsLabelsButRefuseLoopback() {
        val path = "/stream/subtitles/signed/0.vtt"
        requireCastUrlCredentialCompatibility("https://127.media.example.org$path")
        for (host in listOf("127.0.0.1", "127.3.2.1", "localhost", "[::1]", "[0:0:0:0:0:0:0:1]")) {
            kotlin.test.assertFailsWith<IllegalArgumentException> { requireCastUrlCredentialCompatibility("https://$host$path") }
        }
    }

    @Test
    fun shiftedSubtitleAuthenticationPrecedesFragment() {
        val shifted = castSubtitleUrlForTimeline("https://server/subtitles/2.vtt?file_id=42#cue", 90.5)
        assertEquals(
            "https://server/subtitles/2.vtt?file_id=42&timestamp_offset=-90.5&st=signed%2Btoken#cue",
            appendCastStreamToken(shifted, "signed%2Btoken"),
        )
        assertEquals(
            "https://server/subtitles/2.vtt?st=signed%2Btoken#cue&st=fragment-only",
            appendCastStreamToken("https://server/subtitles/2.vtt#cue&st=fragment-only", "signed%2Btoken"),
        )
        val alreadySigned = "https://server/subtitles/2.vtt?st=existing%2Btoken#cue"
        assertEquals(alreadySigned, appendCastStreamToken(alreadySigned, "replacement"))
    }

    @Test
    fun resumedCastSubtitlesShiftIntoTransportClockWithoutChangingIdentityPins() {
        val url = "https://server/subtitles/2.vtt?file_id=42&provider_id=a%2Fb&st=signed%2Btoken"
        assertEquals("$url&timestamp_offset=-90.5", castSubtitleUrlForTimeline(url, 90.5))
        assertEquals(url, castSubtitleUrlForTimeline(url, 0.0))
        assertEquals(url, castSubtitleUrlForTimeline(url, -0.0))
        assertEquals("$url&timestamp_offset=12.0", castSubtitleUrlForTimeline(url, -12.0))
    }

    @Test
    fun castSubtitleShiftReplacesOldOffsetAndPreservesFragment() {
        assertEquals(
            "/subtitles/2.vtt?file_id=42&timestamp_offset=-120.0#cue",
            castSubtitleUrlForTimeline("/subtitles/2.vtt?timestamp_offset=-60&file_id=42#cue", 120.0),
        )
        assertEquals("/subtitles/2.vtt?timestamp_offset=-15.0", castSubtitleUrlForTimeline("/subtitles/2.vtt", 15.0))
    }

    @Test
    fun castContextDoesNotAdvertiseThePreNeutralSidecarFeature() {
        assertFalse(
            "external_text_sidecar_set_v1" in
                playbackClientFeaturesV3(
                    chromecastPlaybackContext(
                        appVersion = "test",
                        buildIdentity = SiloClientBuildIdentity(buildNumber = "5", channel = "release"),
                    ),
                ),
        )
    }

    @Test
    fun castContextKeepsSidecarsInsteadOfHlsSubtitleRenditions() {
        assertFalse(
            HLS_SUBTITLE_RENDITIONS_V1_FEATURE in
                playbackClientFeaturesV3(
                    chromecastPlaybackContext(
                        appVersion = "test",
                        buildIdentity = SiloClientBuildIdentity(buildNumber = "5", channel = "release"),
                    ),
                ),
        )
    }

    @Test
    fun castUsesPlayerLocalStartInsteadOfSourceTimelinePosition() {
        val plan = plan(
            timeline = PlaybackTimelineV3(
                sourceStartSeconds = 90.0,
                playerStartSeconds = 0.0,
            ),
        )

        assertEquals(0.0, castPlayerStartPosition(plan, requested = 90.0))
    }

    @Test
    fun castUsesAuthoritativeInventoryAndPreservesAnAuthoritativeEmptyList() {
        assertEquals(emptyList(), castSubtitleInventory(plan()))
        val authoritative = PlaybackSubtitleInventoryItemV3(
            trackId = "file:7:subtitle:0",
            combinedIndex = 0,
            source = "embedded",
            codec = "ass",
            delivery = "sidecar",
            url = "/subtitles/0.ass",
        )
        assertEquals(
            listOf(authoritative),
            castSubtitleInventory(
                plan(
                    subtitle = PlaybackSubtitleDecisionV3(
                        inventory = listOf(authoritative),
                    ),
                ),
            ),
        )
    }

    @Test
    fun successfulReceiverLoadResetsTheRecoveryBudget() {
        val budget = CastLoadRecoveryBudget(maxAttempts = 3)

        repeat(5) {
            assertTrue(budget.tryConsume())
            budget.resetAfterSuccess()
        }
    }

    @Test
    fun consecutiveReceiverLoadFailuresExhaustTheRecoveryBudget() {
        val budget = CastLoadRecoveryBudget(maxAttempts = 3)

        repeat(3) { assertTrue(budget.tryConsume()) }
        assertFalse(budget.tryConsume())
    }

    private fun plan(
        timeline: PlaybackTimelineV3 = PlaybackTimelineV3(),
        subtitle: PlaybackSubtitleDecisionV3 = PlaybackSubtitleDecisionV3(),
    ) = PlaybackPlanV3(
        planId = "plan",
        planAttemptKey = "opaque",
        delivery = PlaybackDelivery.SERVER_REMUX_HLS,
        stream = PlaybackStreamV3("/stream.m3u8", PlaybackStreamProtocol.HLS),
        timeline = timeline,
        subtitle = subtitle,
        decisionReason = "test",
    )
}

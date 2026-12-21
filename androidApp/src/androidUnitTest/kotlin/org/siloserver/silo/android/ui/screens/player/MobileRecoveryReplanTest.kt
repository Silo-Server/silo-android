package org.siloserver.silo.android.ui.screens.player

import org.siloserver.silo.common.player.VideoSessionStartV3
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.model.playback.ClientCodecCapabilities
import org.siloserver.silo.model.playback.ClientPlaybackContext
import org.siloserver.silo.model.playback.PlayMethod
import org.siloserver.silo.model.playback.PlaybackDelivery
import org.siloserver.silo.model.playback.PlaybackPlanV3
import org.siloserver.silo.model.playback.PlaybackSessionResponse
import org.siloserver.silo.model.playback.PlaybackStreamProtocol
import org.siloserver.silo.model.playback.PlaybackStreamV3
import org.siloserver.silo.model.playback.PlaybackTimelineV3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class MobileRecoveryReplanTest {
    @Test
    fun openedDirectSeekFollowsTargetsQueuedDuringLifecycleAdoption() = runTest {
        val timeline = PlaybackTimelineV3(sourceStartSeconds = 100.0, timelineOffsetSeconds = 100.0)
        var queued: Double? = null
        val offered = mutableListOf<Double>()
        val mount = timeline.adoptMobileSeekMount(
            plannedSourceSeconds = 100.0,
            openedDirect = true,
            ownsSession = { true },
            isCurrentSeek = { queued == null },
            latestTarget = { queued },
        ) { source, isCurrent ->
            offered += source
            // The lifecycle checks currency only once it gets the lock.
            if (offered.size == 1) queued = 120.0
            if (offered.size == 2) queued = 140.0
            isCurrent()
        }
        assertEquals(listOf(100.0, 120.0, 140.0), offered)
        assertEquals(140.0, mount?.sourcePositionSeconds)
        assertEquals(40.0, mount?.playerPositionSeconds)
    }

    @Test
    fun supersededRegularSeekAndClosedDirectSessionAreNeverAdopted() = runTest {
        for (direct in listOf(false, true)) {
            var ownsSession = true
            var current = true
            var attempts = 0
            val mount = PlaybackTimelineV3().adoptMobileSeekMount(
                plannedSourceSeconds = 10.0,
                openedDirect = direct,
                ownsSession = { ownsSession },
                isCurrentSeek = { current },
                latestTarget = { 20.0 },
            ) { _, isCurrent ->
                attempts++
                current = false
                if (direct) ownsSession = false
                isCurrent()
            }
            assertNull(mount)
            assertEquals(1, attempts)
        }
    }

    @Test
    fun subtitleFallbackErrorsPreserveVideoButOtherRecoveryErrorsRemainFatal() {
        val native = MobileRecoveryReplan("subtitle_embedded_failed", "Retrying", 4)
        val transport = MobileRecoveryReplan("transport_stall", "Retrying")
        val failures: List<ApiResult<VideoSessionStartV3>> = listOf(
            ApiResult.Error(code = 503, error = "unavailable", message = "Unavailable"),
            ApiResult.NetworkError(IllegalStateException("Offline")),
        )
        failures.forEach { failure ->
            assertTrue(native.isNonfatalFailure(failure), "$failure")
            assertFalse(transport.isNonfatalFailure(failure), "$failure")
        }
    }

    @Test
    fun terminalAndUpgradeOutcomesAreNeverMistakenForAStillActiveSession() {
        val native = MobileRecoveryReplan("subtitle_embedded_failed", "Retrying", 4)
        assertFalse(native.isNonfatalFailure(ApiResult.Success(VideoSessionStartV3.Terminal("unsupported", "No subtitles", false))))
        assertFalse(native.isNonfatalFailure(ApiResult.Success(VideoSessionStartV3.ServerUpgradeRequired)))
    }

    @Test
    fun aSessionTheServerEndedIsNeverTreatedAsASubtitleFallback() {
        val native = MobileRecoveryReplan("subtitle_embedded_failed", "Retrying", 4)
        val ended = ApiResult.Error(code = 410, error = "playback_session_ended", message = "Playback session ended")
        assertFalse(native.isNonfatalFailure(ended))
    }

    @Test
    fun successfulSubtitleFallbackStillReachesSessionAdoption() {
        val ready = VideoSessionStartV3.Ready(
            session = PlaybackSessionResponse("s2", 1, mediaFileId = 42, playMethod = PlayMethod.DIRECT, streamUrl = "/stream/s2"),
            plan = PlaybackPlanV3(
                planId = "p2", planAttemptKey = "key", delivery = PlaybackDelivery.ORIGINAL_HTTP,
                stream = PlaybackStreamV3("/stream/s2", PlaybackStreamProtocol.HTTP_PROGRESSIVE),
                decisionReason = "sidecar",
            ),
            playbackAttemptId = "attempt", planAttemptId = "plan-attempt", planAttemptKey = "key",
            capabilities = ClientCodecCapabilities(),
            clientPlaybackContext = ClientPlaybackContext(formFactor = "phone", appVersion = "test"),
        )
        assertFalse(MobileRecoveryReplan("subtitle_embedded_failed", "Retrying", 4).isNonfatalFailure(ApiResult.Success(ready)))
    }

    @Test
    fun nativeFailureQueuesTheUncommittedTrackInsteadOfReusingTheCurrentSelection() {
        val failure = MobileRecoveryReplan("subtitle_embedded_failed", "Retrying", 4)
        assertTrue(failure.shouldQueue)
        assertEquals(4, failure.subtitleTrackIndexOverride)
        assertEquals("subtitle_embedded_failed", failure.classification)
        assertFalse(MobileRecoveryReplan("transport_stall", "Retrying").shouldQueue)
    }
}

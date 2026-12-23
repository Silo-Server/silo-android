package org.siloserver.silo.tv.ui.screens.player

import kotlin.test.Test
import kotlin.test.assertEquals
import org.siloserver.silo.common.player.VideoRouteReturn
import org.siloserver.silo.model.playback.PlaybackTimelineV3

class TvRollbackRouteChangeTest {
    @Test
    fun `reopening resumes at the current source position on the new timeline`() {
        val reopened = reopenedRoute()
        val current = TvPlayerViewModel.UiState(position = 120.0, startPosition = 0.0)
        assertEquals(120.0, current.onReopenedRoute(reopened).startPosition)

        val predecessor = current.copy(position = 135.0)
        val shifted = VideoRouteReturn.Reopened(
            session = reopened.session,
            plan = reopened.plan.copy(timeline = PlaybackTimelineV3(timelineOffsetSeconds = 100.0)),
        )
        val restored = predecessor.onReopenedRoute(shifted)
        assertEquals(35.0, restored.startPosition)
        assertEquals(135.0, restored.position)
        assertEquals(shifted.plan.stream.url, restored.streamUrl)
    }

    private fun reopenedRoute(): VideoRouteReturn.Reopened {
        val plan = org.siloserver.silo.model.playback.PlaybackPlanV3(
            planId = "plan-r1",
            planAttemptKey = "k",
            sessionId = "s1",
            delivery = org.siloserver.silo.model.playback.PlaybackDelivery.ORIGINAL_HTTP,
            stream = org.siloserver.silo.model.playback.PlaybackStreamV3(
                url = "http://127.0.0.1:41234/d/T2/api/v2/stream/s1",
                protocol = org.siloserver.silo.model.playback.PlaybackStreamProtocol.HTTP_PROGRESSIVE,
            ),
            effectiveRecipe = org.siloserver.silo.model.playback.PlaybackEffectiveRecipeV3(),
            decisionReason = "test",
        )
        val session = org.siloserver.silo.model.playback.PlaybackSessionResponse(
            sessionId = "s1", userId = 1, mediaFileId = 42,
            playMethod = org.siloserver.silo.model.playback.PlayMethod.DIRECT, streamUrl = plan.stream.url,
        )
        return VideoRouteReturn.Reopened(session, plan)
    }
}

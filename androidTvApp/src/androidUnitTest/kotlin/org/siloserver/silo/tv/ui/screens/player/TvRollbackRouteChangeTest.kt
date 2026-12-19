package org.siloserver.silo.tv.ui.screens.player

import kotlin.test.Test
import kotlin.test.assertEquals
import org.siloserver.silo.common.player.VideoRouteReturn
import org.siloserver.silo.model.playback.PlaybackTimelineV3

/** A subtitle rollback never takes a route change and drops it. */
class TvRollbackRouteChangeTest {
    @Test
    fun `only a restoring rollback with its snapshot mounts the change itself`() {
        assertEquals(true, rollbackMountsRouteChange(restoreUi = true, hasSnapshot = true, inPlace = false, damagedVideo = false))
        // Adoption Superseded or Failed: no UI restore.
        assertEquals(false, rollbackMountsRouteChange(restoreUi = false, hasSnapshot = true, inPlace = false, damagedVideo = false))
        // A superseded adoption left no snapshot.
        assertEquals(false, rollbackMountsRouteChange(restoreUi = true, hasSnapshot = false, inPlace = false, damagedVideo = false))
        // A damaged video never remounts the predecessor.
        assertEquals(false, rollbackMountsRouteChange(restoreUi = true, hasSnapshot = true, inPlace = false, damagedVideo = true))
        // In place: the MediaItem never changed, so the change is applied apart.
        assertEquals(false, rollbackMountsRouteChange(restoreUi = true, hasSnapshot = true, inPlace = true, damagedVideo = false))
    }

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

    @Test
    fun `a rollback that let the commit stand keeps the screen on the plan that plays`() {
        val reopened = reopenedRoute()
        // The predecessor reopened: its snapshot goes back over its new URLs.
        assertEquals(true, rollbackRestoresSnapshot(restoreUiRequested = true, returnedRoute = reopened))
        assertEquals(true, rollbackRestoresSnapshot(restoreUiRequested = true, returnedRoute = null))
        // It could not: the replacement plays on, and the screen keeps describing it.
        val stood = VideoRouteReturn.Reopened(reopened.session, reopened.plan, commitStood = true)
        assertEquals(false, rollbackRestoresSnapshot(restoreUiRequested = true, returnedRoute = stood))
        assertEquals(false, rollbackMountsRouteChange(rollbackRestoresSnapshot(true, stood), hasSnapshot = true, inPlace = false, damagedVideo = false))
        assertEquals(false, rollbackRestoresSnapshot(restoreUiRequested = false, returnedRoute = reopened))
    }
}

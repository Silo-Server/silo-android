package org.siloserver.silo.android.ui.screens.player

import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals

class PlayerProgressBarTest {
    @Test
    fun captionsClearTheLiftedPlayDiscWhenTwoLinesDoNotFitAboveTheTimeline() {
        // In a 280 dp window the transport center is 160 dp above the bottom.
        assertEquals(192.dp, captionReach(timeline = 156.dp, transportCenter = 160.dp))
        assertEquals(156.dp, captionReach(timeline = 156.dp, transportCenter = 320.dp))
    }

    @Test
    fun unknownDurationDoesNotRenderFalseRemainingTime() {
        assertEquals("−−:−−", remainingTimeLabel(position = 300.0, duration = 0.0))
    }

    @Test
    fun knownDurationRendersRemainingTime() {
        assertEquals("−5:00", remainingTimeLabel(position = 300.0, duration = 600.0))
    }

    @Test
    fun changingScrubSpeedAnchorsAtThePreviewInsteadOfJumpingToTheFinger() {
        val drag = MobileScrubDrag(startX = 250f, width = 1000f)
        drag.move(x = 400f, heightDp = 0f)
        drag.move(x = 420f, heightDp = 50f)
        assertEquals(0.4, drag.fraction, 0.0001)
        drag.move(x = 620f, heightDp = 60f)
        assertEquals(0.5, drag.fraction, 0.0001)
        drag.move(x = 620f, heightDp = 100f)
        drag.move(x = 820f, heightDp = 120f)
        assertEquals(0.55, drag.fraction, 0.0001)
        drag.move(x = 830f, heightDp = 0f)
        assertEquals(0.55, drag.fraction, 0.0001)
    }

    @Test
    fun fineScrubReversesImmediatelyAfterPassingAnEnd() {
        val drag = MobileScrubDrag(startX = 980f, width = 1000f)
        drag.move(x = 980f, heightDp = 150f)
        drag.move(x = 1300f, heightDp = 160f)
        assertEquals(1.0, drag.fraction)
        drag.move(x = 1200f, heightDp = 160f)
        assertEquals(0.99, drag.fraction, 0.0001)
    }
}

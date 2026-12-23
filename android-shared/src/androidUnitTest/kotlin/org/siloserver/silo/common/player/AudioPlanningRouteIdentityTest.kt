package org.siloserver.silo.common.player

import org.siloserver.silo.model.playback.AudioPassthroughCapabilities
import org.siloserver.silo.model.playback.PlaybackOutputContext
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AudioPlanningRouteIdentityTest {
    @Test
    fun generationOnlyOutputChangePreservesFallbackHistoryIdentity() {
        val original = PlaybackOutputContext(
            sinkType = "bluetooth",
            outputContextId = "68",
            audioPassthrough = AudioPassthroughCapabilities(
                spatializerEnabled = true,
                maxChannels = 10,
            ),
        )

        assertTrue(
            original.hasSamePlanningRouteAs(
                original.copy(
                    outputContextId = "69",
                    audioPassthrough = original.audioPassthrough?.copy(spatializerEnabled = false),
                ),
            ),
        )
        assertFalse(original.hasSamePlanningRouteAs(original.copy(sinkType = "built_in")))
    }
}

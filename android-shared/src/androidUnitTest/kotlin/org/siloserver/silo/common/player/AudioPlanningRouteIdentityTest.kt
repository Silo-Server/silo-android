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
        // Outputs that only play decoded audio share a plan; one that takes passthrough doesn't.
        assertTrue(original.hasSamePlanningRouteAs(original.copy(sinkType = "built_in")))
        val receiver = original.copy(
            sinkType = "hdmi",
            audioPassthrough = original.audioPassthrough?.copy(passthroughCodecs = listOf("ac3")),
        )
        assertFalse(original.hasSamePlanningRouteAs(receiver))
        assertFalse(receiver.hasSamePlanningRouteAs(receiver.copy(sinkType = "hdmi_arc")))
    }
}

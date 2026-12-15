package org.siloserver.silo.common.player

import org.siloserver.silo.model.playback.AudioPassthroughCapabilities
import org.siloserver.silo.model.playback.AudioPassthroughEntry
import org.siloserver.silo.model.playback.PlaybackOutputContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AudioPlanningRouteIdentityTest {
    @Test
    fun spatializerCallbacksDoNotCreateANewPhysicalRoute() {
        val base = AudioPassthroughCapabilities(
            passthroughCodecs = emptyList(),
            spatializerEnabled = false,
            maxChannels = 10,
        )

        assertEquals(
            audioPlanningRouteIdentity("bluetooth", base),
            audioPlanningRouteIdentity(
                "bluetooth",
                base.copy(spatializerEnabled = true),
            ),
        )
    }

    @Test
    fun sinkCategoryOrPlanningCapabilityChangesCreateANewRoute() {
        val base = AudioPassthroughCapabilities(maxChannels = 2)
        val original = audioPlanningRouteIdentity("bluetooth", base)

        assertFalse(original == audioPlanningRouteIdentity("hdmi", base))
        assertFalse(
            original == audioPlanningRouteIdentity(
                "bluetooth",
                base.copy(maxChannels = 6),
            ),
        )
        assertFalse(
            original == audioPlanningRouteIdentity(
                "bluetooth",
                base.copy(passthroughCodecs = listOf("ac3")),
            ),
        )
        assertFalse(
            original == audioPlanningRouteIdentity(
                "bluetooth",
                base.copy(entries = listOf(AudioPassthroughEntry("ac3", listOf(2, 6), listOf("stereo", "5.1")))),
            ),
        )
    }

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

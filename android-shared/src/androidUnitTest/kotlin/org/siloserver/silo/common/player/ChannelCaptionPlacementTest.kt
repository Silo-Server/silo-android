package org.siloserver.silo.common.player

import org.siloserver.silo.common.livetv.CAPTION_LIFT
import org.siloserver.silo.common.livetv.TV_CAPTION_LIFT
import org.siloserver.silo.model.settings.SubtitlePositionPreset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Where a channel's captions stand while its controls or its channel list are open. */
class ChannelCaptionPlacementTest {

    @Test
    fun channelControlsLiftBottomCuesOnlyWhileCoveringTheirUsualPosition() {
        fun padding(reach: Int, position: SubtitlePositionPreset = SubtitlePositionPreset.Bottom, maxLift: Float = CAPTION_LIFT) =
            subtitleBottomPaddingFractionForCanvas(
                position = position,
                titleSafeFraction = 0f,
                canvasHeight = 1520,
                canvasBottomInPlayerSpace = 1600,
                playerHeight = 1600,
                controlsReachPx = reach,
                maxLift = maxLift,
            )
        assertEquals(240f, 1520f * padding(240), 0.01f)
        assertEquals(padding(0), padding(30))
        // The rows of a TV reach past the middle. A phone's subtitles stop there.
        assertEquals(padding(800), padding(920))
        assertEquals(920f, 1520f * padding(920, maxLift = TV_CAPTION_LIFT), 0.01f)
        assertTrue(padding(0) < padding(240))
        for (preset in listOf(SubtitlePositionPreset.Top, SubtitlePositionPreset.LowerThird)) {
            assertEquals(padding(0, preset), padding(440, preset))
        }
    }

    @Test
    fun channelDrawerKeepsBottomCaptionsNearThePictureWithoutMovingOtherPresets() {
        // An open Fold has a tall viewport beside Channels. The picture ends at 1254 px.
        fun bottom(drawer: Int?, preset: SubtitlePositionPreset = SubtitlePositionPreset.Bottom): Float {
            val padding = subtitleBottomPaddingFractionForCanvas(
                position = preset,
                titleSafeFraction = 0f,
                canvasHeight = 1254,
                canvasBottomInPlayerSpace = 1838,
                playerHeight = 1838,
                drawerPictureBottom = drawer,
            )
            return 1838 - padding * 1254
        }
        assertTrue(bottom(1254) in 1254f..1400f)
        assertTrue(bottom(null) > 1700f)
        assertEquals(bottom(null), bottom(1838))
        for (preset in listOf(SubtitlePositionPreset.Top, SubtitlePositionPreset.LowerThird)) {
            assertEquals(bottom(null, preset), bottom(1254, preset))
        }
    }
}

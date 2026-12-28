package org.siloserver.silo.common.player

import org.siloserver.silo.common.R
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.model.settings.SubtitlePlacement
import org.siloserver.silo.model.settings.SubtitlePositionPreset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubtitlePositionControlsTest {
    private val moved = SubtitlePlacement(SubtitlePositionPreset.Top, x = 4, y = 30)
    private var placement = moved

    private fun controls(
        height: SubtitleHeight = SubtitleHeight(30),
        offersMove: Boolean = true,
        fixedPlace: FixedSubtitlePlace? = null,
    ) = SubtitlePositionControls(
        placement, height, offersMove, fixedPlace, canReset = true, onPreset = {}, onMove = { placement = it(placement) }, onReset = {},
    )

    @Test
    fun `no preset is chosen while the text is moved`() {
        assertNull(controls().preset)
        placement = moved.unmoved()
        assertEquals(SubtitlePositionPreset.Top, controls().preset)
    }

    @Test
    fun `a subtitle that can't be moved shows its preset and says why`() {
        for ((place, reason) in listOf(
            FixedSubtitlePlace.Image to R.string.player_subtitles_move_unavailableImage,
            FixedSubtitlePlace.Authored to R.string.player_subtitles_move_unavailableTrack,
        )) {
            val controls = controls(fixedPlace = place)
            assertEquals(SubtitlePositionPreset.Top, controls.preset)
            assertEquals(moved.unmoved(), controls.shownPlacement)
            assertFalse(controls.canMove || controls.canMoveUpAndDown)
            assertEquals(reason, controls.fixedReason)
        }
    }

    @Test
    fun `a server without the setting offers presets only`() {
        val controls = controls(offersMove = false)
        assertFalse(controls.canMove)
        assertEquals(SubtitlePositionPreset.Top, controls.preset)
    }

    @Test
    fun `the first step in from outside the frame lands on its edge`() {
        placement = SubtitlePlacement()
        val controls = controls(SubtitleHeight(-120))
        assertEquals(0, controls.shownHeight)
        controls.step(up = -1)
        assertEquals(SubtitlePlacement(), placement)
        controls.step(up = 1)
        assertEquals(0, placement.y)
    }

    @Test
    fun `text that fills the height there is only moves sideways`() {
        val controls = controls(SubtitleHeight(0, canChange = false))
        assertTrue(controls.canMove)
        assertFalse(controls.canMoveUpAndDown)
    }

    @Test
    fun `text that fills the height there is keeps its height`() {
        controls(SubtitleHeight(0, canChange = false)).run { step(right = 1, up = 1); moveToHeight(60) }
        assertEquals(moved.copy(x = 5), placement)
    }

    @Test
    fun `choosing the height the preset has already isn't a move`() {
        placement = SubtitlePlacement()
        controls(SubtitleHeight(1)).moveToHeight(1)
        assertEquals(SubtitlePlacement(), placement)
        controls(SubtitleHeight(1)).moveToHeight(2)
        assertEquals(2, placement.y)
        // Once moved, every height is the viewer's.
        controls(SubtitleHeight(2)).moveToHeight(1)
        assertEquals(1, placement.y)
    }

    @Test
    fun `a burned-in subtitle can't be moved, unless a live one is drawn over it`() {
        val burnedIn = SubtitleIdentity.ServerBurnIn(serverIndex = 0)
        assertEquals(FixedSubtitlePlace.Authored, fixedSubtitlePlace(null, burnedIn, hasLiveTrack = false))
        assertNull(fixedSubtitlePlace(null, burnedIn, hasLiveTrack = true))
        assertNull(fixedSubtitlePlace(null, null, hasLiveTrack = false))
        assertEquals(FixedSubtitlePlace.Image, fixedSubtitlePlace(FixedSubtitlePlace.Image, null, hasLiveTrack = false))
    }
}

package org.siloserver.silo.model.settings

import kotlin.test.Test
import kotlin.test.assertEquals

class SubtitlePlacementTest {

    @Test
    fun `the first move starts from the measured height and leaves the preset alone`() {
        val moved = SubtitlePlacement(SubtitlePositionPreset.LowerThird).movedBy(right = 0, up = 1, currentHeight = 23)

        assertEquals(SubtitlePlacement(SubtitlePositionPreset.LowerThird, x = null, y = 24), moved)
        // Later moves go on from there, whatever was measured.
        assertEquals(64, moved.movedBy(right = 0, up = 40, currentHeight = 3).y)
    }

    @Test
    fun `moving sideways leaves the height to the preset`() {
        val moved = SubtitlePlacement(SubtitlePositionPreset.Top).movedBy(right = -1, up = 0, currentHeight = 90)

        assertEquals(SubtitlePlacement(SubtitlePositionPreset.Top, x = -1), moved)
    }

    @Test
    fun `moves stop at the edges`() {
        val corner = SubtitlePlacement(x = 20, y = 100).movedBy(right = 1, up = 1)
        assertEquals(20 to 100, corner.x to corner.y)
        val other = SubtitlePlacement(x = -20, y = 0).movedBy(right = -1, up = -1)
        assertEquals(-20 to 0, other.x to other.y)
    }

    @Test
    fun `a menu step goes to the next multiple of five`() {
        fun step(from: Int, up: Boolean) = SubtitlePlacement(y = from).heightStep(up).y
        assertEquals(listOf(10, 10, 100, 100), listOf(5, 7, 99, 100).map { step(it, up = true) })
        assertEquals(listOf(5, 5, 0, 0), listOf(10, 7, 5, 0).map { step(it, up = false) })
    }

    @Test
    fun `the first menu step starts from where the text is`() {
        val top = SubtitlePlacement(SubtitlePositionPreset.Top)
        assertEquals(65, top.heightStep(up = true, currentHeight = 62).y)
        assertEquals(35, top.copy(y = 40).heightStep(up = false, currentHeight = 62).y)
    }

    @Test
    fun `a preset from an older app replaces the free position`() {
        val appearance = SubtitleAppearance(fontColor = "#facc15", positionX = 4, positionY = 60)

        val after = appearance.withPlacement(SubtitlePlacement.ofPreset(SubtitlePositionPreset.LowerThird))

        assertEquals(SubtitleAppearance(fontColor = "#facc15", position = SubtitlePositionPreset.LowerThird), after)
    }

    @Test
    fun `reset changes nothing but the position`() {
        val moved = SubtitleAppearance(
            fontColor = "#facc15", position = SubtitlePositionPreset.Top, positionX = 4, positionY = 60,
        )
        assertEquals(SubtitleAppearance(fontColor = "#facc15"), moved.withPlacement(SubtitlePlacement.DEFAULT))
    }
}

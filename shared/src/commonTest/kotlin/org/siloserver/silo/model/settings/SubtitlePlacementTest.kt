package org.siloserver.silo.model.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class SubtitlePlacementTest {

    @Test
    fun `the first move starts from the measured height and leaves the preset alone`() {
        val moved = SubtitlePlacement(SubtitlePositionPreset.LowerThird).movedBy(right = 0, up = 1, measuredHeight = 23)

        assertEquals(SubtitlePlacement(SubtitlePositionPreset.LowerThird, x = null, y = 24), moved)
        // Later moves go on from there, whatever was measured.
        assertEquals(64, moved.movedBy(right = 0, up = 40, measuredHeight = 3).y)
    }

    @Test
    fun `a preset past an edge steps in to that edge and never further out`() {
        val below = SubtitlePlacement(SubtitlePositionPreset.Bottom)
        assertEquals(0, below.movedBy(right = 0, up = 1, measuredHeight = -180).y)
        assertEquals(below, below.movedBy(right = 0, up = -1, measuredHeight = -180))

        val above = SubtitlePlacement(SubtitlePositionPreset.Top)
        assertEquals(100, above.movedBy(right = 0, up = -1, measuredHeight = 240).y)
        assertEquals(above, above.movedBy(right = 0, up = 1, measuredHeight = 240))
        // Already at the end: moving on outwards isn't a move either.
        assertEquals(above, above.movedBy(right = 0, up = 1, measuredHeight = 100))
    }

    @Test
    fun `a preset's height depends on how tall the text is`() {
        val bottom = SubtitlePlacement(SubtitlePositionPreset.Bottom)
        val top = SubtitlePlacement(SubtitlePositionPreset.Top)
        assertEquals(listOf(7, 12), listOf(bottom.shownHeight(), bottom.shownHeight(stackHeight = 0.5f)))
        // A TV keeps the top preset out of its edges; the bottom one is that far in already.
        assertEquals(listOf(99, 93), listOf(top.shownHeight(), top.shownHeight(titleSafe = 0.05f)))
        assertEquals(7, bottom.shownHeight(titleSafe = 0.05f))
        assertEquals(40, bottom.atHeight(40).shownHeight(stackHeight = 0.5f))
    }

    @Test
    fun `moving sideways leaves the height to the preset`() {
        val moved = SubtitlePlacement(SubtitlePositionPreset.Top).movedBy(right = -1, up = 0, measuredHeight = 90)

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
    fun `only what was moved is stored, and nothing once it is back`() {
        assertEquals("""{"positionX":-5,"positionY":0}""", SubtitlePlacement(x = -5, y = 0).placeJson())
        assertEquals("""{"positionY":40}""", SubtitlePlacement(y = 40).placeJson())
        val sideways = SubtitlePlacement(SubtitlePositionPreset.Top).movedBy(right = 1, up = 0)
        assertEquals("""{"positionX":1}""", sideways.placeJson())
        assertEquals("", sideways.movedBy(right = -1, up = 0).placeJson())
    }

    @Test
    fun `a stored value that makes no sense counts as not moved`() {
        val preset = SubtitlePlacement(SubtitlePositionPreset.Top)
        val nonsense = listOf(
            "", "null", "{}", "[]", "40", "not json", """{"positionX":null,"positionY":null}""",
            """{"positionX":"5","positionY":"40"}""", """{"positionX":21,"positionY":101}""",
            """{"positionX":-21,"positionY":-1}""", """{"positionY":4.5}""", """{"positionX":0}""",
        )
        for (json in nonsense) {
            assertEquals(preset, preset.withPlace(json), json)
            assertFalse(preset.withPlace(json).isMoved, json)
        }
        assertEquals(SubtitlePlacement(SubtitlePositionPreset.Top, y = 40), preset.withPlace("""{"positionX":99,"positionY":40}"""))
        assertEquals(preset.copy(x = -20, y = 100), preset.withPlace("""{"positionX":-20,"positionY":100}"""))
    }
}

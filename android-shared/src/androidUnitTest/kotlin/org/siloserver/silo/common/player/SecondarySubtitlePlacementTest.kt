package org.siloserver.silo.common.player

import android.text.SpannableStringBuilder
import androidx.annotation.OptIn
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.siloserver.silo.model.settings.SubtitlePositionPreset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A second subtitle that doesn't fit is drawn over the first by Media3, without any error. */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36]) // Older ones measure text of every size alike.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SecondarySubtitlePlacementTest {
    private val bottomPadding = 0.02f

    private fun lines(count: Int): Cue = Cue.Builder().setText(List(count) { "A line" }.joinToString("\n")).build()

    /** A canvas that is [lines] lines of the first subtitle high. */
    private fun canvas(lines: Float): SubtitleCueCanvas {
        val tall = SubtitleCueCanvas(width = 1600, height = 1000, textSizePx = 40f, typeface = null)
        return SubtitleCueCanvas(1600, (tall.lineHeight * 1000 * lines).toInt(), textSizePx = 40f, typeface = null)
    }

    private fun place(first: Int, second: Int, room: Float, position: SubtitlePositionPreset, freeTop: Float = 0f) {
        val canvas = canvas(room)
        val primary = lines(first).let {
            if (position != SubtitlePositionPreset.Top) it
            else it.buildUpon().setLine(0.01f, Cue.LINE_TYPE_FRACTION).setLineAnchor(Cue.ANCHOR_TYPE_START).build()
        }
        placed = placeSecondaryCue(lines(second), listOf(primary), null, position, bottomPadding, freeTop, canvas)
        val cue = placed ?: return
        val height = canvas.extentOf(cue, bottomPadding).height
        val top = if (cue.lineAnchor == Cue.ANCHOR_TYPE_END) cue.line - height else cue.line
        val one = canvas.extentOf(primary, bottomPadding)
        assertTrue(top >= freeTop && top + height <= 1f, "outside the free area: $top..${top + height}")
        assertTrue(top >= one.bottom || top + height <= one.top, "over the first subtitle")
        scale = height / canvas.extentOf(lines(second), bottomPadding).height
    }

    private var placed: Cue? = null
    private var scale = 0f

    @Test
    fun `the second subtitle shrinks to fit beside the first, or is left out`() {
        for (position in listOf(SubtitlePositionPreset.Bottom, SubtitlePositionPreset.Top)) {
            place(first = 2, second = 2, room = 8f, position)
            assertNotNull(placed)
            assertEquals(1f, scale, 0.02f)

            place(first = 3, second = 3, room = 5.1f, position)
            assertNotNull(placed)
            assertTrue(scale in 0.55f..0.95f, "scale $scale")
            // Media3 puts these marks around right-to-left text before it draws it.
            val marked = SpannableStringBuilder("\u200E").append(placed!!.text).append("\u200E")
            val drawn = canvas(5.1f).extentOf(placed!!.buildUpon().setText(marked).build(), bottomPadding).height
            assertEquals(scale, drawn / canvas(5.1f).extentOf(lines(3), bottomPadding).height, 0.001f)

            place(first = 3, second = 3, room = 4.2f, position)
            assertNull(placed)
        }
    }

    @Test
    fun `the second subtitle stays below the title row`() {
        place(first = 2, second = 2, room = 5f, SubtitlePositionPreset.Bottom, freeTop = 0.28f)
        assertNotNull(placed)
        assertTrue(scale < 0.95f, "scale $scale")
        place(first = 2, second = 2, room = 5f, SubtitlePositionPreset.Bottom, freeTop = 0.5f)
        assertNull(placed)
        place(first = 1, second = 1, room = 8f, SubtitlePositionPreset.Top, freeTop = 0.4f)
        assertNotNull(placed)
    }
}

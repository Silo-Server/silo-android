package org.siloserver.silo.common.livetv

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.annotation.OptIn
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.SubtitleView
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val WIDTH = 960
private const val HEIGHT = 540

/** Broadcast captions, as drawn. */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LiveCaptionsTest {
    private val captions = SubtitleView(ApplicationProvider.getApplicationContext())

    /** A caption as Media3 reads it from a broadcast: its line is counted from the top or, below zero, from the bottom. */
    private fun show(line: Int) = captions.setCues(
        listOf(Cue.Builder().setText("Caption 12").setLine(line.toFloat(), Cue.LINE_TYPE_NUMBER).setPosition(.5f).build()),
    )

    /** The rows of the screen the caption covers. */
    private fun drawn(): IntRange {
        captions.measure(
            View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY),
        )
        captions.layout(0, 0, WIDTH, HEIGHT)
        val picture = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        captions.draw(Canvas(picture))
        val row = IntArray(WIDTH)
        val covered = (0 until HEIGHT).filter { y ->
            picture.getPixels(row, 0, WIDTH, 0, y, WIDTH, 1)
            row.any { it != 0 }
        }
        return covered.first()..covered.last()
    }

    @Test
    fun captionsAtTheBottomStandAboveTheControlsInTheSameSizeAndComeBack() {
        val controls = 180
        show(line = -2)
        val free = drawn()
        assertTrue(free.last >= HEIGHT - controls, "$free is clear of the controls anyway")

        captions.keepAbove(controls)
        val raised = drawn()
        assertTrue(raised.last < HEIGHT - controls, "$raised is behind the controls")
        assertTrue(abs(raised.count() - free.count()) <= 1, "$free became $raised")

        captions.keepAbove(0)
        assertEquals(free, drawn())
    }

    @Test
    fun captionsAtTheTopStayWhereTheyAre() {
        show(line = 1)
        val free = drawn()
        captions.keepAbove(180)
        val raised = drawn()
        assertTrue(abs(raised.first - free.first) <= 1, "$free became $raised")
    }

    @Test
    fun captionsKeepHalfOfThePictureAndOnATvAQuarter() {
        captions.layout(0, 0, WIDTH, HEIGHT)
        captions.keepAbove(HEIGHT)
        assertEquals(HEIGHT / 2, captions.paddingBottom)
        captions.keepAbove(HEIGHT, TV_CAPTION_LIFT)
        assertEquals(HEIGHT * 3 / 4, captions.paddingBottom)
    }
}

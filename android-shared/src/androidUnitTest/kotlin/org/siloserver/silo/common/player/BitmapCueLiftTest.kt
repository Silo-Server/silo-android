package org.siloserver.silo.common.player

import android.graphics.Bitmap
import androidx.annotation.OptIn
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class BitmapCueLiftTest {
    private fun picture(top: Float, height: Float = 0.1f): Cue = Cue.Builder()
        .setBitmap(Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888))
        .setLine(top, Cue.LINE_TYPE_FRACTION)
        .setLineAnchor(Cue.ANCHOR_TYPE_START)
        .setBitmapHeight(height)
        .build()

    @Test
    fun dialogueClearsTheControlsAndASignAtTheTopStays() {
        val sign = picture(top = 0.05f)
        val (firstLine, secondLine, stays) = liftBitmapCues(listOf(picture(0.7f), picture(0.85f), sign), covered = 0.5f)
        assertEquals(0.25f, firstLine.line, 0.001f)
        assertEquals(0.4f, secondLine.line, 0.001f)
        assertSame(sign, stays)
    }

    @Test
    fun aPictureThatIsClearAlreadyDoesNotMove() {
        val cues = listOf(picture(top = 0.55f))
        assertSame(cues, liftBitmapCues(cues, covered = 0.3f))
    }
}

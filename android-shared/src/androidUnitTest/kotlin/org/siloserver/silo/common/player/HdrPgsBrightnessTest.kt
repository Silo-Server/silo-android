package org.siloserver.silo.common.player

import android.graphics.Bitmap
import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HdrPgsBrightnessTest {
    @Test
    fun grayLettersUseTheRequestedWhiteLevelAndKeepTheirOutlineAndAlpha() {
        val letters = Color.rgb(141, 141, 141)
        val pixels = intArrayOf(letters, Color.BLACK, Color.argb(128, 80, 80, 80), Color.TRANSPARENT, 0x01ffffff)
        val source = Bitmap.createBitmap(pixels, pixels.size, 1, Bitmap.Config.ARGB_8888)
        val cache = BitmapCueDimmer()
        val full = cache.dimmed(source, CueBrightness(100, normalizeHdrPgs = true))
        assertEquals(Color.WHITE, full.getPixel(0, 0))
        assertEquals(Color.BLACK, full.getPixel(1, 0))
        assertEquals(128, Color.alpha(full.getPixel(2, 0)))
        assertEquals(Color.TRANSPARENT, full.getPixel(3, 0))

        val half = cache.dimmed(source, CueBrightness(50, normalizeHdrPgs = true))
        assertEquals(128.0, Color.red(half.getPixel(0, 0)).toDouble(), 1.0)
        assertSame(source, cache.dimmed(source, CueBrightness(100)))
        assertEquals(letters, source.getPixel(0, 0))
    }

    @Test
    fun coloredSignsDarkGraphicsAndAlreadyBrightLettersKeepTheirPalette() {
        for (pixel in listOf(Color.rgb(140, 100, 60), Color.DKGRAY, Color.WHITE)) {
            val source = Bitmap.createBitmap(intArrayOf(pixel), 1, 1, Bitmap.Config.ARGB_8888)
            assertSame(source, applyBitmapBrightness(source, CueBrightness(100, normalizeHdrPgs = true)))
        }
    }
}

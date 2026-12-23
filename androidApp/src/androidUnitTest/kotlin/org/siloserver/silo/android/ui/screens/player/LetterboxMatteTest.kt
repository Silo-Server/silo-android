package org.siloserver.silo.android.ui.screens.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A 2.39:1 scope film in a 3840x2160 frame. */
private const val SCOPE_CODED_ASPECT = 3840f / 2160f
private const val SCOPE_MATTE = 277.65f / 2160f

/** A 1.90:1 film in a 1920x1080 frame. */
private const val FLAT_MATTE = 35.25f / 1080f

private fun frame(
    matteFraction: Float,
    width: Int = 8,
    height: Int = 144,
): IntArray {
    val bar = (matteFraction * height).toInt()
    val pixels = IntArray(width * height)
    for (row in 0 until height) {
        val black = row < bar || row >= height - bar
        val value = if (black) 0xFF000000.toInt() else colour(200)
        for (column in 0 until width) pixels[row * width + column] = value
    }
    return pixels
}

private fun colour(channel: Int): Int =
    (0xFF shl 24) or (channel shl 16) or (channel shl 8) or channel

class LetterboxMatteTest {
    @Test
    fun aBrightPixelKeepsItsRowOutOfTheMatte() {
        val pixels = frame(matteFraction = 0.125f)
        pixels[3 * 8 + 4] = colour(240)
        val measured = measureMatte(pixels, width = 8, height = 144)
        assertNotNull(measured)
        assertEquals(3f / 144f, measured.topFraction, 0.001f)
        assertEquals(18f / 144f, measured.bottomFraction, 0.001f)
    }

    private fun feed(
        estimator: LetterboxFillEstimator,
        matte: Float,
        times: Int = 1,
    ): Float {
        var aspect = SCOPE_CODED_ASPECT
        repeat(times) {
            aspect = estimator.onSample(MatteSample(matte, matte), SCOPE_CODED_ASPECT)
        }
        return aspect
    }

    @Test
    fun narrowsOnTheVeryFirstFrameThatDisagreesAndStaysNarrow() {
        val estimator = LetterboxFillEstimator()
        val expanded = feed(estimator, SCOPE_MATTE, times = MATTE_SAMPLES_TO_SETTLE)
        // An IMAX sequence opening up: one frame, and the crop is given back.
        val narrowed = feed(estimator, FLAT_MATTE)
        assertTrue(narrowed < expanded)
        // A monotone minimum cannot oscillate, so the picture never breathes —
        // this is what instant revert and latch-off both reduce to.
        assertEquals(narrowed, feed(estimator, SCOPE_MATTE, times = 40))
    }

    @Test
    fun liveFramesReplaceARememberedMatteEntirely() {
        val estimator = LetterboxFillEstimator()
        estimator.seed(SCOPE_MATTE)
        // A stale entry claiming a thick matte is corrected by measurement
        // rather than governing the session — and never written back.
        val settled = feed(estimator, FLAT_MATTE, times = MATTE_SAMPLES_TO_SETTLE)
        assertEquals(contentAspect(SCOPE_CODED_ASPECT, safeMatteFraction(FLAT_MATTE)), settled, 1e-5f)
        assertEquals(FLAT_MATTE, estimator.observedMatte)
    }
}

package org.siloserver.silo.overlays

import kotlin.test.Test
import kotlin.test.assertEquals

class OverlayReadableTextTest {
    private fun color(hex: String) = requireNotNull(OverlayColor.parse(hex))

    @Test
    fun textOnAnAccentIsWhicheverOfBlackAndWhiteReadsBetter() {
        // TMDB, IMDb and Rotten Tomatoes accents, then two dark fills.
        for (hex in listOf("#01b4e4", "#f5c518", "#fa320a")) {
            assertEquals(OverlayColor.Black, color(hex).readableText, hex)
            assertEquals(OverlayColor.Black, OverlayPresets.basePaint(PresetId.Vibrant, color(hex)).text, hex)
        }
        for (hex in listOf("#1d4ed8", "#7f1d1d")) {
            assertEquals(OverlayColor.White, color(hex).readableText, hex)
            assertEquals(OverlayColor.White, OverlayPresets.basePaint(PresetId.Vibrant, color(hex)).text, hex)
        }
    }
}

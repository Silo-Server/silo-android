package org.siloserver.silo.player

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** DV routing is high-risk (wrong route = black video), so the shared
 *  recognition predicate is covered directly. Mirrors silo-apple's token set. */
class DolbyVisionDetectionTest {

    @Test
    fun hdrFormatMatchesDolbyAndDoviAndBareDv() {
        for (label in listOf("Dolby Vision", "DOLBY", "dovi", "dv", "DV", "4K DV", "DV HDR")) {
            assertTrue(DolbyVisionDetection.isDolbyVision(hdrFormat = label), "expected DV for '$label'")
        }
    }

    @Test
    fun hdrFormatDvOnlyMatchesWholeToken() {
        // The pre-unification PlayerScreen predicate missed a bare "dv"; the
        // MediaSelectors badge only matched exact equality. Neither should
        // false-positive on unrelated substrings.
        assertFalse(DolbyVisionDetection.isDolbyVision(hdrFormat = "advanced"))
        assertFalse(DolbyVisionDetection.isDolbyVision(hdrFormat = "dvd"))
    }

    @Test
    fun videoCodecTokensMatchApple() {
        for (codec in listOf("dvhe", "dvh1", "dva1", "dvav", "DolbyVision", "dvhe.05.06", "dvh1.08.09")) {
            assertTrue(DolbyVisionDetection.isDolbyVision(videoCodec = codec), "expected DV for '$codec'")
        }
    }
}

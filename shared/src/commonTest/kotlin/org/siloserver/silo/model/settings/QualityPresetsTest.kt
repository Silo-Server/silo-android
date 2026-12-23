package org.siloserver.silo.model.settings

import kotlin.test.Test
import kotlin.test.assertEquals

/** Quality values older builds and servers stored must still read as a value the contract accepts. */
class QualityPresetsTest {

    @Test
    fun `legacy compound resolutions decompose to the enum member`() {
        // These are the transcode-ladder spellings older builds stored. The
        // bitrate they encoded is deliberately dropped: it lives on its own
        // axis now, and inventing a cap would throttle playback silently.
        assertEquals("1080p", QualityPresets.normalizeResolution("1080p-high"))
        assertEquals("1080p", QualityPresets.normalizeResolution("1080p-8"))
        assertEquals("720p", QualityPresets.normalizeResolution("720p-high"))
        assertEquals("2160p", QualityPresets.normalizeResolution("4K"))
        assertEquals("auto", QualityPresets.normalizeResolution("328p"))
        assertEquals("auto", QualityPresets.normalizeResolution(""))
        assertEquals("auto", QualityPresets.normalizeResolution(null))
    }

    @Test
    fun `a stored original reads as Auto`() {
        // "original" stays a legal (deprecated) contract member and older
        // servers still hold it, but there is no Original preset: Auto plays
        // the source whenever the device can.
        for (alias in listOf("original", "Original", " source ", "max")) {
            assertEquals("auto", QualityPresets.normalizeResolution(alias))
        }
        assertEquals("auto", QualityPresets.presetFor("original", null)?.id)
    }
}

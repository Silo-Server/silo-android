package org.siloserver.silo.model.navigation

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A server library of type "mixed" holds movies and series in one folder.
 * Leaving it out of the video types did not degrade it — it erased it: the type
 * mapped to no [MediaMode], so the library never reached navigation, search or
 * browse on either platform and nothing indicated anything was missing.
 * silo-apple hit the same thing (#93).
 */
class MixedLibraryModeTest {

    @Test
    fun `a mixed library is a video library on both platforms`() {
        assertEquals(MediaMode.Video, mobileMediaModeForLibraryType("mixed"))
        assertEquals(MediaMode.Video, tvMediaModeForLibraryType("mixed"))
    }
}

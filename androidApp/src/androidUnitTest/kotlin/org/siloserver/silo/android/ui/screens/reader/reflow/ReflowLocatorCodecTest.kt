package org.siloserver.silo.android.ui.screens.reader.reflow

import kotlin.test.Test
import kotlin.test.assertEquals

class ReflowLocatorCodecTest {
    @Test fun `locator clamps stale section and invalid progress values`() {
        val locator = ReflowLocator(sectionIndex = 9, pageProgression = 2.0, bookProgression = -1.0)

        assertEquals(
            ReflowLocator(sectionIndex = 2, pageProgression = 1.0, bookProgression = 0.0),
            locator.coerceForSectionCount(3),
        )
    }
}

package org.siloserver.silo.android.ui.screens.reader.reflow

import kotlin.test.Test
import kotlin.test.assertEquals

class SectionWeightsTest {
    @Test fun `a share of the book leads back to its place`() {
        val weights = SectionWeights(listOf(100, 0, 300, 600))

        assertEquals(ReflowLocator(2, 0.5, 0.25), weights.locatorAt(0.25))
        assertEquals(0.25, weights.bookProgression(2, 0.5))
        assertEquals(ReflowLocator(3, 1.0, 1.0), weights.locatorAt(1.0))
        assertEquals(ReflowLocator(0, 0.0, 0.5), SectionWeights(emptyList()).locatorAt(0.5))
    }
}

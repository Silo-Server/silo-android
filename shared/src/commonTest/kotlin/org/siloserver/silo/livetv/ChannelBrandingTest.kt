package org.siloserver.silo.livetv

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ChannelBrandingTest {
    @Test
    fun aColorNameThisClientDoesNotKnowReadsAsNone() {
        assertEquals(TvChannelColor.Indigo, TvChannelColor.of("indigo"))
        // Names are only ever added on the server; an older client draws the neutral tile.
        assertNull(TvChannelColor.of("chartreuse"))
        assertNull(TvChannelColor.of(null))
        // The three close to a dark page get an edge.
        assertEquals(setOf(TvChannelColor.Indigo, TvChannelColor.Purple, TvChannelColor.Slate), TvChannelColor.entries.filter { it.needsEdgeOnDark }.toSet())
    }

    @Test
    fun theMonogramIsTheNamesInitialsAndTheNumberOnlyWhenTheNameHasNone() {
        assertEquals("BC", channelMonogram("Bench Collection"))
        assertEquals("DR", channelMonogram("Drama"))
        assertEquals("OS", channelMonogram("one series marathon"))
        assertEquals("K2", channelMonogram("Kids - 2"))
        assertEquals("A", channelMonogram("A"))
        assertEquals("", channelMonogram("  "))
        // A name with no letter or digit takes the number; a sign outside the basic plane stays whole.
        assertEquals("12", channelMonogram("★ ★", number = "12"))
        assertEquals("\uD835\uDD4F\uD835\uDD50", channelMonogram("\uD835\uDD4F\uD835\uDD50\uD835\uDD51", number = "7"))
    }
}

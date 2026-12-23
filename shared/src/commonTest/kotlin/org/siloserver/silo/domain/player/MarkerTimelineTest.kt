package org.siloserver.silo.domain.player

import org.siloserver.silo.model.catalog.MarkerSegment
import org.siloserver.silo.model.catalog.TimeRange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MarkerTimelineTest {
    // Game of Thrones S02E03 as TheIntroDB reports it: a mid-credits scene
    // plays between two credits ranges.
    private val segments = listOf(
        MarkerSegment("recap", 20.0, 107.0),
        MarkerSegment("intro", 108.0, 220.0),
        MarkerSegment("credits", 2975.5, 3167.4),
        MarkerSegment("credits", 3189.0, 3300.0),
    )
    private val timeline = MarkerTimeline.resolve(
        segments = segments,
        intro = TimeRange(108.0, 220.0),
        credits = TimeRange(2975.5, 3167.4),
        recap = TimeRange(20.0, 107.0),
        preview = null,
    )

    @Test fun unsortedAndInvalidSegmentsResolveToOrderedValidRanges() {
        val messy = MarkerTimeline.resolve(
            segments = listOf(
                MarkerSegment("credits", 3189.0, 3300.0),
                MarkerSegment("credits", 50.0, 40.0),
                MarkerSegment("credits", -5.0, 10.0),
                MarkerSegment("credits", 2975.5, 3167.4),
                MarkerSegment("credits", 100.0, Double.POSITIVE_INFINITY),
                MarkerSegment("chapter", 0.0, 3300.0),
            ),
            intro = null, credits = null, recap = null, preview = null,
        )
        assertEquals(
            listOf(TimeRange(2975.5, 3167.4), TimeRange(3189.0, 3300.0)),
            messy.ranges(MarkerKind.Credits),
        )
        assertNull(messy.active(MarkerKind.Credits, 5.0))
        assertEquals(TimeRange(3189.0, 3300.0), messy.active(MarkerKind.Credits, 3200.0))
    }

    @Test fun finalCreditsStartSkipsAMidCreditsScene() {
        assertEquals(3189.0, timeline.finalCreditsStart())
        val touching = MarkerTimeline.resolve(
            segments = listOf(MarkerSegment("credits", 1200.0, 1250.0), MarkerSegment("credits", 1250.5, 1300.0)),
            intro = null, credits = null, recap = null, preview = null,
        )
        assertEquals(1200.0, touching.finalCreditsStart())
        val single = MarkerTimeline.resolve(null, intro = null, credits = TimeRange(1200.0, 1260.0), recap = null, preview = null)
        assertEquals(1200.0, single.finalCreditsStart())
        assertNull(MarkerTimeline.EMPTY.finalCreditsStart())
    }
}

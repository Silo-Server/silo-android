package org.siloserver.silo.common.player.video

import kotlin.test.Test
import kotlin.test.assertEquals
import org.siloserver.silo.common.player.DecodedVideoDynamicRange

class DecodedDynamicRangeTrackerTest {
    private val reports = mutableListOf<Pair<Long?, DecodedVideoDynamicRange>>()
    private val tracker = DecodedDynamicRangeTracker { mount, range -> reports += mount to range }

    @Test
    fun reusedDecoderReportsItsRangeForTheNewMount() {
        tracker.onOutputFormatChanged(1L, DecodedVideoDynamicRange.DolbyVision)
        tracker.onActiveMountChanged(2L)

        assertEquals(
            listOf<Pair<Long?, DecodedVideoDynamicRange>>(1L to DecodedVideoDynamicRange.DolbyVision, 2L to DecodedVideoDynamicRange.DolbyVision),
            reports,
        )
    }

    @Test
    fun releasedDecoderReadingIsNotCarriedIntoTheNextMount() {
        tracker.onOutputFormatChanged(1L, DecodedVideoDynamicRange.Hdr10)
        tracker.onCodecReleased()
        tracker.onActiveMountChanged(2L)

        assertEquals(
            listOf<Pair<Long?, DecodedVideoDynamicRange>>(1L to DecodedVideoDynamicRange.Hdr10),
            reports,
        )
    }

    @Test
    fun noReadingOrNoMountReportsNothingOnMountChange() {
        tracker.onActiveMountChanged(1L)
        tracker.onCodecReleased()
        tracker.onOutputFormatChanged(1L, DecodedVideoDynamicRange.Sdr)
        tracker.onActiveMountChanged(null)

        assertEquals(listOf<Pair<Long?, DecodedVideoDynamicRange>>(1L to DecodedVideoDynamicRange.Sdr), reports)
    }
}

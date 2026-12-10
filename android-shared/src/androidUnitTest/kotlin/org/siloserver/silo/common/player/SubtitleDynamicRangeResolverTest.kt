package org.siloserver.silo.common.player

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import org.siloserver.silo.model.playback.HdrCapabilities
import org.siloserver.silo.model.settings.SubtitleDynamicRange
import kotlin.test.Test
import kotlin.test.assertEquals

class SubtitleDynamicRangeResolverTest {

    private val allHdr = DisplayHdrProbeResult.Exact(
        HdrCapabilities(hdr10 = true, hdr10Plus = true, hlg = true, dolbyVisionProfiles = listOf(5, 8)),
        displayId = 0,
    )
    private val hdr10Only = DisplayHdrProbeResult.Exact(HdrCapabilities(hdr10 = true), displayId = 0)

    /** What DisplayHdrProbe reports when Android 14's HDR conversion forces SDR. */
    private val forcedSdr = DisplayHdrProbeResult.Exact(HdrCapabilities(), displayId = 0)
    private val unknown = DisplayHdrProbeResult.Unknown(displayId = 0, reason = "probe_failed")

    private fun resolve(
        decoded: DecodedVideoDynamicRange,
        planned: DecodedVideoDynamicRange = DecodedVideoDynamicRange.Unknown,
        display: DisplayHdrProbeResult? = allHdr,
    ) = SubtitleDynamicRangeResolver.resolve(decoded, planned, display)

    @Test
    fun `each standard maps to its range on a display that shows it`() {
        assertEquals(SubtitleDynamicRange.Sdr, resolve(DecodedVideoDynamicRange.Sdr))
        assertEquals(SubtitleDynamicRange.Hdr, resolve(DecodedVideoDynamicRange.Hdr10))
        assertEquals(SubtitleDynamicRange.Hdr, resolve(DecodedVideoDynamicRange.Hdr10Plus))
        assertEquals(SubtitleDynamicRange.Hdr, resolve(DecodedVideoDynamicRange.Hlg))
        assertEquals(SubtitleDynamicRange.DolbyVision, resolve(DecodedVideoDynamicRange.DolbyVision))
        assertEquals(SubtitleDynamicRange.Sdr, resolve(DecodedVideoDynamicRange.Unknown))
    }

    @Test
    fun `forced SDR output turns every HDR standard into SDR`() {
        DecodedVideoDynamicRange.entries.forEach { standard ->
            assertEquals(SubtitleDynamicRange.Sdr, resolve(standard, display = forcedSdr), standard.name)
        }
    }

    @Test
    fun `HLG on a display without HLG is shown as SDR`() {
        assertEquals(SubtitleDynamicRange.Sdr, resolve(DecodedVideoDynamicRange.Hlg, display = hdr10Only))
    }

    @Test
    fun `Dolby Vision without Dolby Vision on the display falls to its base layer`() {
        assertEquals(SubtitleDynamicRange.Hdr, resolve(DecodedVideoDynamicRange.DolbyVision, display = hdr10Only))
        val hlgOnly = DisplayHdrProbeResult.Exact(HdrCapabilities(hlg = true), displayId = 0)
        assertEquals(SubtitleDynamicRange.Hdr, resolve(DecodedVideoDynamicRange.DolbyVision, display = hlgOnly))
        assertEquals(SubtitleDynamicRange.Sdr, resolve(DecodedVideoDynamicRange.DolbyVision, display = forcedSdr))
    }

    @Test
    fun `HDR10+ needs HDR10+ or HDR10 on the display`() {
        val hdr10PlusOnly = DisplayHdrProbeResult.Exact(HdrCapabilities(hdr10Plus = true), displayId = 0)
        assertEquals(SubtitleDynamicRange.Hdr, resolve(DecodedVideoDynamicRange.Hdr10Plus, display = hdr10PlusOnly))
        assertEquals(SubtitleDynamicRange.Hdr, resolve(DecodedVideoDynamicRange.Hdr10Plus, display = hdr10Only))
        assertEquals(SubtitleDynamicRange.Sdr, resolve(DecodedVideoDynamicRange.Hdr10, display = hdr10PlusOnly))
    }

    @Test
    fun `HDR conversion forced to HDR10 shows every HDR standard as HDR10`() {
        val forcedHdr10 = allHdr.copy(forcedHdrOutput = DecodedVideoDynamicRange.Hdr10)
        assertEquals(SubtitleDynamicRange.Hdr, resolve(DecodedVideoDynamicRange.DolbyVision, display = forcedHdr10))
        assertEquals(
            SubtitleDynamicRange.Hdr,
            resolve(DecodedVideoDynamicRange.Unknown, DecodedVideoDynamicRange.DolbyVision, display = forcedHdr10),
        )
        assertEquals(SubtitleDynamicRange.Hdr, resolve(DecodedVideoDynamicRange.Hlg, display = forcedHdr10))
        assertEquals(SubtitleDynamicRange.Hdr, resolve(DecodedVideoDynamicRange.Hdr10Plus, display = forcedHdr10))
        assertEquals(SubtitleDynamicRange.Sdr, resolve(DecodedVideoDynamicRange.Sdr, display = forcedHdr10))
        assertEquals(SubtitleDynamicRange.Sdr, resolve(DecodedVideoDynamicRange.Unknown, display = forcedHdr10))
    }

    @Test
    fun `HDR conversion forced to Dolby Vision shows HDR10 content as Dolby Vision`() {
        val forcedDv = hdr10Only.copy(forcedHdrOutput = DecodedVideoDynamicRange.DolbyVision)
        assertEquals(SubtitleDynamicRange.DolbyVision, resolve(DecodedVideoDynamicRange.Hdr10, display = forcedDv))
    }

    @Test
    fun `a forced HDR output type maps to the standard it names`() {
        assertEquals(
            DecodedVideoDynamicRange.Hdr10,
            DisplayHdrProbe.forcedHdrOutputStandard(android.view.Display.HdrCapabilities.HDR_TYPE_HDR10),
        )
        assertEquals(
            DecodedVideoDynamicRange.Hdr10Plus,
            DisplayHdrProbe.forcedHdrOutputStandard(android.view.Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS),
        )
        assertEquals(
            DecodedVideoDynamicRange.Hlg,
            DisplayHdrProbe.forcedHdrOutputStandard(android.view.Display.HdrCapabilities.HDR_TYPE_HLG),
        )
        assertEquals(
            DecodedVideoDynamicRange.DolbyVision,
            DisplayHdrProbe.forcedHdrOutputStandard(android.view.Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION),
        )
        assertEquals(null, DisplayHdrProbe.forcedHdrOutputStandard(android.view.Display.HdrCapabilities.HDR_TYPE_INVALID))
    }

    @Test
    fun `an unanswered probe trusts the standard`() {
        assertEquals(SubtitleDynamicRange.DolbyVision, resolve(DecodedVideoDynamicRange.DolbyVision, display = unknown))
        assertEquals(SubtitleDynamicRange.Hdr, resolve(DecodedVideoDynamicRange.Hlg, display = null))
    }

    @Test
    fun `the plan fills in until the decoder reports, then the decoder wins`() {
        assertEquals(
            SubtitleDynamicRange.DolbyVision,
            resolve(DecodedVideoDynamicRange.Unknown, planned = DecodedVideoDynamicRange.DolbyVision),
        )
        // A Profile 8 plan read by an HEVC decoder shows its HDR10 base layer.
        assertEquals(
            SubtitleDynamicRange.Hdr,
            resolve(DecodedVideoDynamicRange.Hdr10, planned = DecodedVideoDynamicRange.DolbyVision),
        )
        // An HDR plan tone-mapped to SDR by the server decodes as SDR.
        assertEquals(SubtitleDynamicRange.Sdr, resolve(DecodedVideoDynamicRange.Sdr, planned = DecodedVideoDynamicRange.Hdr10))
    }

    @Test
    fun `a stale reading from the previous mount does not describe the new one`() {
        // HDR item decoded on mount 1, then an SDR item mounts as 2 before its
        // first output format: the late mount-1 reading must not apply.
        val late = DecodedVideoDynamicRangeSample(mountInstanceId = 1L, range = DecodedVideoDynamicRange.Hdr10)
        val decodedForNewMount = late.rangeFor(activeMountInstanceId = 2L)
        assertEquals(DecodedVideoDynamicRange.Unknown, decodedForNewMount)
        assertEquals(
            SubtitleDynamicRange.Sdr,
            resolve(decodedForNewMount, planned = plannedVideoDynamicRange("sdr")),
        )
        assertEquals(DecodedVideoDynamicRange.Hdr10, late.rangeFor(1L))
        assertEquals(DecodedVideoDynamicRange.Unknown, DecodedVideoDynamicRangeSample.UNKNOWN.rangeFor(null))
    }

    @Test
    fun `decoder output formats map to standards`() {
        assertEquals(
            DecodedVideoDynamicRange.DolbyVision,
            decodedVideoDynamicRange(MimeTypes.VIDEO_DOLBY_VISION, C.COLOR_TRANSFER_ST2084),
        )
        assertEquals(DecodedVideoDynamicRange.Hdr10, decodedVideoDynamicRange(MimeTypes.VIDEO_H265, C.COLOR_TRANSFER_ST2084))
        assertEquals(
            DecodedVideoDynamicRange.Hdr10Plus,
            decodedVideoDynamicRange(MimeTypes.VIDEO_H265, C.COLOR_TRANSFER_ST2084, hasHdr10PlusMetadata = true),
        )
        assertEquals(DecodedVideoDynamicRange.Hlg, decodedVideoDynamicRange(MimeTypes.VIDEO_H265, C.COLOR_TRANSFER_HLG))
        assertEquals(DecodedVideoDynamicRange.Sdr, decodedVideoDynamicRange(MimeTypes.VIDEO_H264, C.COLOR_TRANSFER_SDR))
        assertEquals(DecodedVideoDynamicRange.Unknown, decodedVideoDynamicRange(MimeTypes.VIDEO_H264, null))
    }

    @Test
    fun `planned formats map to standards`() {
        assertEquals(DecodedVideoDynamicRange.DolbyVision, plannedVideoDynamicRange("dolby_vision"))
        assertEquals(DecodedVideoDynamicRange.Hdr10Plus, plannedVideoDynamicRange("hdr10_plus"))
        assertEquals(DecodedVideoDynamicRange.Hdr10Plus, plannedVideoDynamicRange("HDR10+"))
        assertEquals(DecodedVideoDynamicRange.Hdr10, plannedVideoDynamicRange("hdr10"))
        assertEquals(DecodedVideoDynamicRange.Hlg, plannedVideoDynamicRange("hlg"))
        assertEquals(DecodedVideoDynamicRange.Sdr, plannedVideoDynamicRange("sdr"))
        assertEquals(DecodedVideoDynamicRange.Unknown, plannedVideoDynamicRange(null))
        assertEquals(DecodedVideoDynamicRange.Unknown, plannedVideoDynamicRange(""))
    }

    @Test
    fun `system caption styles are never dimmed`() {
        val dim = org.siloserver.silo.model.settings.SubtitleBrightness(sdr = 50, hdr = 40, dolbyVision = 30)
        assertEquals(40, org.siloserver.silo.common.settings.effectiveSubtitleBrightness(dim, false, SubtitleDynamicRange.Hdr))
        assertEquals(100, org.siloserver.silo.common.settings.effectiveSubtitleBrightness(dim, true, SubtitleDynamicRange.Hdr))
    }
}

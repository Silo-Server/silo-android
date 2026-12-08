package org.siloserver.silo.common.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import org.siloserver.silo.model.playback.HdrCapabilities
import org.siloserver.silo.model.settings.SubtitleDynamicRange
import org.siloserver.silo.player.DolbyVisionDetection

/**
 * The dynamic-range standard of the picture being decoded, kept exact until
 * [SubtitleDynamicRangeResolver] has checked it against the display. HDR10+
 * and HLG stay distinct from HDR10 here because a panel can support one and
 * not the others.
 */
enum class DecodedVideoDynamicRange { Unknown, Sdr, Hdr10, Hdr10Plus, Hlg, DolbyVision }

/**
 * What the video renderer last reported for one mount. [mountInstanceId] is
 * the mount the decoder was reading when it reported, so a late callback from
 * a previous mount can be told apart from the current one.
 */
data class DecodedVideoDynamicRangeSample(
    val mountInstanceId: Long?,
    val range: DecodedVideoDynamicRange,
) {
    /** [range] when it describes [activeMountInstanceId], else Unknown. */
    fun rangeFor(activeMountInstanceId: Long?): DecodedVideoDynamicRange =
        if (mountInstanceId != null && mountInstanceId == activeMountInstanceId) range else DecodedVideoDynamicRange.Unknown

    companion object {
        val UNKNOWN = DecodedVideoDynamicRangeSample(null, DecodedVideoDynamicRange.Unknown)
    }
}

/**
 * The standard a decoder's output format describes.
 *
 * [decoderMimeType] is the MIME of the decoder actually opened, not the
 * source's: a Dolby Vision Profile 8 stream read by an ordinary HEVC decoder
 * puts out its HDR10 base layer. [colorTransfer] uses Media3's `C` values,
 * which `MediaFormat.KEY_COLOR_TRANSFER` shares. An absent or unrecognised
 * transfer is Unknown so the plan decides instead.
 */
@OptIn(UnstableApi::class)
fun decodedVideoDynamicRange(
    decoderMimeType: String?,
    colorTransfer: Int?,
    hasHdr10PlusMetadata: Boolean = false,
): DecodedVideoDynamicRange = when {
    decoderMimeType.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true) -> DecodedVideoDynamicRange.DolbyVision
    colorTransfer == C.COLOR_TRANSFER_ST2084 ->
        if (hasHdr10PlusMetadata) DecodedVideoDynamicRange.Hdr10Plus else DecodedVideoDynamicRange.Hdr10
    colorTransfer == C.COLOR_TRANSFER_HLG -> DecodedVideoDynamicRange.Hlg
    colorTransfer == C.COLOR_TRANSFER_SDR -> DecodedVideoDynamicRange.Sdr
    else -> DecodedVideoDynamicRange.Unknown
}

/**
 * The standard a playback plan names in `source.hdr_format` (the server's
 * effective dynamic range: `sdr`, `hdr10`, `hdr10_plus`, `hlg`,
 * `dolby_vision`, or a label spelling one of them).
 */
fun plannedVideoDynamicRange(hdrFormat: String?): DecodedVideoDynamicRange {
    val value = hdrFormat?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return DecodedVideoDynamicRange.Unknown
    return when {
        DolbyVisionDetection.hdrFormatIndicatesDolbyVision(value) -> DecodedVideoDynamicRange.DolbyVision
        "hdr10+" in value || "hdr10_plus" in value || "hdr10plus" in value || "hdr10-plus" in value ->
            DecodedVideoDynamicRange.Hdr10Plus
        "hlg" in value -> DecodedVideoDynamicRange.Hlg
        "hdr" in value || "pq" in value || "st2084" in value -> DecodedVideoDynamicRange.Hdr10
        "sdr" in value -> DecodedVideoDynamicRange.Sdr
        else -> DecodedVideoDynamicRange.Unknown
    }
}

/**
 * Which subtitle brightness applies to the picture on screen.
 *
 * The decoder's report wins over the plan (the plan only fills in before the
 * first output format), and the exact standard is then checked against what
 * the display can show: a panel that cannot show it gets the fallback the
 * compositor actually produces. [DisplayHdrProbe] already reports a confirmed
 * SDR output when Android 14's HDR conversion forces SDR, and every type when
 * the user forces HDR passthrough, so both arrive here as plain capabilities.
 * A conversion forced to an HDR type arrives as
 * [DisplayHdrProbeResult.Exact.forcedHdrOutput], and every HDR picture is
 * shown in that type. An [DisplayHdrProbeResult.Unknown] probe is trusted
 * rather than guessed.
 */
object SubtitleDynamicRangeResolver {

    fun resolve(
        decoded: DecodedVideoDynamicRange,
        planned: DecodedVideoDynamicRange,
        displayProbe: DisplayHdrProbeResult?,
    ): SubtitleDynamicRange {
        val standard = when {
            decoded == DecodedVideoDynamicRange.Unknown -> planned
            // Output formats rarely carry HDR10+ metadata; the plan knows.
            decoded == DecodedVideoDynamicRange.Hdr10 && planned == DecodedVideoDynamicRange.Hdr10Plus -> planned
            else -> decoded
        }
        val shown = (displayProbe as? DisplayHdrProbeResult.Exact)?.let { probe ->
            probe.forcedHdrOutput?.takeIf { standard.isHdr } ?: clampToDisplay(standard, probe.hdr)
        } ?: standard
        return subtitleRangeFor(shown)
    }

    /** [standard] as a display with [caps] presents it. */
    fun clampToDisplay(standard: DecodedVideoDynamicRange, caps: HdrCapabilities): DecodedVideoDynamicRange = when (standard) {
        DecodedVideoDynamicRange.DolbyVision -> when {
            caps.dolbyVisionProfiles.isNotEmpty() -> DecodedVideoDynamicRange.DolbyVision
            caps.hdr10 -> DecodedVideoDynamicRange.Hdr10
            caps.hlg -> DecodedVideoDynamicRange.Hlg
            else -> DecodedVideoDynamicRange.Sdr
        }
        DecodedVideoDynamicRange.Hlg -> if (caps.hlg) standard else DecodedVideoDynamicRange.Sdr
        DecodedVideoDynamicRange.Hdr10Plus -> if (caps.hdr10Plus || caps.hdr10) standard else DecodedVideoDynamicRange.Sdr
        DecodedVideoDynamicRange.Hdr10 -> if (caps.hdr10) standard else DecodedVideoDynamicRange.Sdr
        DecodedVideoDynamicRange.Sdr, DecodedVideoDynamicRange.Unknown -> standard
    }

    private val DecodedVideoDynamicRange.isHdr: Boolean
        get() = this != DecodedVideoDynamicRange.Sdr && this != DecodedVideoDynamicRange.Unknown

    fun subtitleRangeFor(standard: DecodedVideoDynamicRange): SubtitleDynamicRange = when (standard) {
        DecodedVideoDynamicRange.DolbyVision -> SubtitleDynamicRange.DolbyVision
        DecodedVideoDynamicRange.Hdr10,
        DecodedVideoDynamicRange.Hdr10Plus,
        DecodedVideoDynamicRange.Hlg -> SubtitleDynamicRange.Hdr
        DecodedVideoDynamicRange.Sdr,
        DecodedVideoDynamicRange.Unknown -> SubtitleDynamicRange.Sdr
    }
}

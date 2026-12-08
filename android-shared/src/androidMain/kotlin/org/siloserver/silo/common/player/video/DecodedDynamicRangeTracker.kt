package org.siloserver.silo.common.player.video

import org.siloserver.silo.common.player.DecodedVideoDynamicRange

/**
 * Keeps the open decoder's output dynamic range and reports it, tagged with
 * the mount it describes.
 *
 * A seamless mount change can keep the same codec. Media3 only reuses a codec
 * when the MIME type and color info match, so the output stays the same and
 * the codec does not put out another output format. The tracker reports the
 * reading again under the new mount instead of leaving it Unknown. Once the
 * codec is released the tracker forgets the reading, so it is never repeated
 * for a mount the next decoder hasn't reported on yet.
 */
internal class DecodedDynamicRangeTracker(
    private val report: (Long?, DecodedVideoDynamicRange) -> Unit,
) {
    private var range = DecodedVideoDynamicRange.Unknown

    fun onOutputFormatChanged(mountInstanceId: Long?, range: DecodedVideoDynamicRange) {
        this.range = range
        report(mountInstanceId, range)
    }

    /** Call after the listener heard about the new mount. */
    fun onActiveMountChanged(mountInstanceId: Long?) {
        if (mountInstanceId != null && range != DecodedVideoDynamicRange.Unknown) {
            report(mountInstanceId, range)
        }
    }

    fun onCodecReleased() {
        range = DecodedVideoDynamicRange.Unknown
    }
}

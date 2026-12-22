package org.siloserver.silo.common.player.video

import org.siloserver.silo.common.player.VideoSessionStartV3
import org.siloserver.silo.model.playback.ClientCodecCapabilities
import org.siloserver.silo.network.ApiResult

/** Refusals that reporting HDR can't change: nothing about them depends on converting the video. */
private val REFUSALS_HDR_CANNOT_CHANGE = setOf("stream_limit_reached", "source_unavailable", "source_unreadable")

/**
 * Starts a video, falling back to HDR when the HDR setting is off and the
 * server can't play it without HDR.
 *
 * With HDR off, [capabilities] report no HDR output, so an HDR video needs
 * the server to convert it to SDR. A server without tone mapping, or with
 * transcoding off, refuses. Playing in HDR beats not playing, so a refused
 * start is asked for once more with [hdrCapabilities]. [videoMayBeHdr] says
 * whether that can help: any version the server may play for this start is HDR.
 *
 * The refusal stands on a device with no HDR output, when it has nothing to
 * do with converting, or when the second request itself fails.
 */
suspend fun startWithHdrFallback(
    capabilities: ClientCodecCapabilities,
    videoMayBeHdr: Boolean,
    hdrCapabilities: suspend () -> ClientCodecCapabilities,
    start: suspend (ClientCodecCapabilities) -> ApiResult<VideoSessionStartV3>,
): ApiResult<VideoSessionStartV3> {
    val first = start(capabilities)
    if (!videoMayBeHdr || capabilities.hdr) return first
    val refusal = (first as? ApiResult.Success)?.data as? VideoSessionStartV3.Terminal ?: return first
    if (refusal.reason in REFUSALS_HDR_CANNOT_CHANGE) return first
    val withHdr = hdrCapabilities()
    if (!withHdr.hdr) return first
    val second = start(withHdr)
    return if (second is ApiResult.Success) second else first
}

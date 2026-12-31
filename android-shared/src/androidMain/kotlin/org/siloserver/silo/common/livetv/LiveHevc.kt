package org.siloserver.silo.common.livetv

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.siloserver.silo.common.player.DisplayHdrProbe
import org.siloserver.silo.common.player.MediaCodecCapabilitiesProbe
import org.siloserver.silo.common.player.PlaybackNetworkEvidenceProvider
import org.siloserver.silo.common.player.TvPlaybackOutputPolicy
import org.siloserver.silo.common.player.networkTier
import org.siloserver.silo.common.player.qualityPair
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.model.playback.HdrCapabilities
import org.siloserver.silo.network.apiv2.TvHevc

internal suspend fun liveHevc(
    context: Context,
    settings: PlayerSettingsStore,
    network: PlaybackNetworkEvidenceProvider,
): TvHevc? = withContext(Dispatchers.Default) {
    val codec = MediaCodecCapabilitiesProbe.probe()
    if (codec.liveHevcSize == null) return@withContext null
    val force = settings.forceHdrPassthroughFlow.first()
    val display = DisplayHdrProbe.probeDetailed(context, forcePassthrough = force)
    val cap = settings.qualityPair(network.snapshot().networkTier).bandwidthCapKbps
    liveLimits(codec, display.hdr, cap)
}

internal fun liveLimits(codec: MediaCodecCapabilitiesProbe.ProbeResult, display: HdrCapabilities, kbps: Int?): TvHevc? {
    val (width, height) = codec.liveHevcSize ?: return null
    val hdr = TvPlaybackOutputPolicy.effectiveHdrCapabilities(codec.hdr, display)
    val ranges = buildList {
        if (codec.hevcHdr10Decoder && hdr.hdr10) add("hdr10")
        if (codec.hevcHdr10Decoder && hdr.hlg) add("hlg")
    }
    return TvHevc(width, height, ranges, kbps?.takeIf { it > 0 }?.times(1_000L))
}

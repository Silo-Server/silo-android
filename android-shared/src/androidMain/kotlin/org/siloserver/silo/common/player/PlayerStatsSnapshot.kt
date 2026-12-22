package org.siloserver.silo.common.player

import androidx.annotation.StringRes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import org.siloserver.silo.common.R
import org.siloserver.silo.network.localroute.LocalRoute

/**
 * Snapshot of player statistics surfaced in playback diagnostics UI.
 * Built by [reducePlayerStats] from a stream of [PlaybackAnalyticsListener.Event]s.
 *
 * All fields nullable except counters. Fields populate as events arrive; UIs
 * should tolerate any subset being null. `droppedFrames` and `audioUnderruns`
 * are cumulative counters since the snapshot was created.
 */
data class PlayerStatsSnapshot(
    val backendKind: String? = null,
    val backendDisplayName: String? = null,
    val backendRoute: String? = null,
    val subtitleRendering: String? = null,
    val hardContainers: String? = null,
    val videoDecoderName: String? = null,
    val videoDecoderInitializationMs: Long? = null,
    val audioDecoderName: String? = null,
    val videoCodec: String? = null,
    val videoMimeType: String? = null,
    val videoWidth: Int? = null,
    val videoHeight: Int? = null,
    val colorTransfer: String? = null,
    val colorRange: String? = null,
    val audioCodec: String? = null,
    val audioChannels: Int? = null,
    val resolution: String? = null,
    val frameRate: Float? = null,
    val hdrMode: String? = null,
    val bitrateBps: Long? = null,
    val droppedFrames: Int = 0,
    val audioUnderruns: Int = 0,
    val startupStartedAtMs: Long? = null,
    val startupReadyMs: Long? = null,
    val firstFrameMs: Long? = null,
    val bufferedDurationMs: Long? = null,
    val rebufferStartedAtMs: Long? = null,
    val rebufferCount: Int = 0,
    val rebufferTotalMs: Long = 0,
    val rebufferMaxMs: Long = 0,
    val seekStartedAtMs: Long? = null,
    val seekCount: Int = 0,
    val lastSeekDurationMs: Long? = null,
    val seekTotalMs: Long = 0,
    val seekMaxMs: Long = 0,
    /** The network path of the mounted stream (contract v1 step 11); null until a stream mounts. */
    val connectionPath: ConnectionPathLabel? = null,
)

/** What the stats call the path the mounted stream travels (contract v1 step 11, Silo rule 7). */
enum class ConnectionPathLabel(@StringRes val label: Int) {
    DIRECT(R.string.player_stats_connectionPathDirect),
    LOCAL(R.string.player_stats_connectionPathLocal),
    REGULAR(R.string.player_stats_connectionPathRegular),
}

/**
 * The path of a mounted stream: Direct when it plays through a Silo Direct
 * gateway ([gateway], a loopback URL), Local while it travels the Local route
 * it started on ([mountedRouteGeneration]) and that route is still the active
 * one ([activeRouteGeneration]), else Regular. A Local route that fails
 * mid-stream sends the stream's requests to the saved address, so it reads
 * Regular from then on.
 */
/**
 * One mount of the video stream: [gateway] when its URL is a Silo Direct
 * gateway's, [routeGeneration] the Local route it started on, or null.
 * [mountInstanceId] makes each mount a new value.
 */
data class MountedStreamPath(val mountInstanceId: Long, val gateway: Boolean, val routeGeneration: Long?)

/**
 * The stats' Connection path of each [mounts] value, again whenever the
 * active Local route ([activeRoutes]) changes under it: a Silo Direct
 * fallback remounts on the regular path, so its row reads Regular from that
 * mount on. Null before the first mount.
 */
fun connectionPathLabels(mounts: Flow<MountedStreamPath?>, activeRoutes: Flow<LocalRoute?>): Flow<ConnectionPathLabel?> =
    combine(mounts, activeRoutes) { mounted, active ->
        mounted?.let { connectionPathLabelOf(it.gateway, it.routeGeneration, active?.generation) }
    }

fun connectionPathLabelOf(gateway: Boolean, mountedRouteGeneration: Long?, activeRouteGeneration: Long?): ConnectionPathLabel =
    when {
        gateway -> ConnectionPathLabel.DIRECT
        mountedRouteGeneration != null && mountedRouteGeneration == activeRouteGeneration -> ConnectionPathLabel.LOCAL
        else -> ConnectionPathLabel.REGULAR
    }

/**
 * Pure event-to-snapshot reducer. It never clears state on unrelated events,
 * so a dropped-frame event leaves the last format/decoder details intact.
 */
fun reducePlayerStats(
    current: PlayerStatsSnapshot,
    event: PlaybackAnalyticsListener.Event,
): PlayerStatsSnapshot = when (event) {
    is PlaybackAnalyticsListener.Event.VideoDecoderInitialized ->
        current.copy(
            videoDecoderName = event.decoderName,
            videoDecoderInitializationMs = event.initializationDurationMs,
        )
    is PlaybackAnalyticsListener.Event.AudioDecoderInitialized ->
        current.copy(audioDecoderName = event.decoderName)
    is PlaybackAnalyticsListener.Event.VideoFormatChanged -> current.copy(
        videoCodec = event.format.codecs ?: event.format.sampleMimeType,
        videoMimeType = event.format.sampleMimeType,
        videoWidth = event.format.width.takeIf { it > 0 } ?: current.videoWidth,
        videoHeight = event.format.height.takeIf { it > 0 } ?: current.videoHeight,
        resolution = if (event.format.width > 0 && event.format.height > 0) {
            "${event.format.width}x${event.format.height}"
        } else {
            current.resolution
        },
        frameRate = if (event.format.frameRate > 0f) event.format.frameRate else current.frameRate,
        hdrMode = null, // Wait for the decoder output, including after format changes.
        colorTransfer = describeColorTransfer(event.format) ?: current.colorTransfer,
        colorRange = describeColorRange(event.format) ?: current.colorRange,
    )
    is PlaybackAnalyticsListener.Event.VideoOutputFormatChanged -> current.copy(
        hdrMode = describeHdrMode(event.format, event.decoderMimeType),
    )
    is PlaybackAnalyticsListener.Event.AudioFormatChanged ->
        current.copy(
            audioCodec = event.format.codecs ?: event.format.sampleMimeType,
            audioChannels = event.format.channelCount.takeIf { it > 0 } ?: current.audioChannels,
        )
    is PlaybackAnalyticsListener.Event.DroppedFrames ->
        current.copy(droppedFrames = current.droppedFrames + event.count)
    is PlaybackAnalyticsListener.Event.AudioUnderrun ->
        current.copy(audioUnderruns = current.audioUnderruns + 1)
    is PlaybackAnalyticsListener.Event.BandwidthEstimate ->
        current.copy(bitrateBps = event.bitrateBps)
    is PlaybackAnalyticsListener.Event.FirstFrameRendered -> current.copy(
        firstFrameMs = current.firstFrameMs ?: current.startupStartedAtMs?.let {
            (event.realtimeMs - it).coerceAtLeast(0)
        },
    )
    is PlaybackAnalyticsListener.Event.SeekStarted -> current.copy(seekStartedAtMs = event.realtimeMs)
    is PlaybackAnalyticsListener.Event.PlaybackStateChanged -> current.reducePlaybackState(event)
    is PlaybackAnalyticsListener.Event.LoadError,
    is PlaybackAnalyticsListener.Event.PlayerError,
    is PlaybackAnalyticsListener.Event.TrackSnapshot,
    -> current
}

private fun PlayerStatsSnapshot.reducePlaybackState(
    event: PlaybackAnalyticsListener.Event.PlaybackStateChanged,
): PlayerStatsSnapshot {
    val withBuffer = copy(bufferedDurationMs = event.totalBufferedDurationMs.coerceAtLeast(0))
    return when (event.state) {
        Player.STATE_BUFFERING -> when {
            withBuffer.startupStartedAtMs == null && withBuffer.firstFrameMs == null ->
                withBuffer.copy(startupStartedAtMs = event.realtimeMs)
            withBuffer.firstFrameMs != null && event.playWhenReady && withBuffer.rebufferStartedAtMs == null ->
                withBuffer.copy(rebufferStartedAtMs = event.realtimeMs)
            else -> withBuffer
        }
        Player.STATE_READY -> {
            val startupReady = withBuffer.startupReadyMs ?: withBuffer.startupStartedAtMs?.let {
                (event.realtimeMs - it).coerceAtLeast(0)
            }
            val rebufferDuration = withBuffer.rebufferStartedAtMs?.let {
                (event.realtimeMs - it).coerceAtLeast(0)
            }
            val seekDuration = withBuffer.seekStartedAtMs?.let {
                (event.realtimeMs - it).coerceAtLeast(0)
            }
            withBuffer.copy(
                startupReadyMs = startupReady,
                rebufferStartedAtMs = null,
                rebufferCount = withBuffer.rebufferCount + if (rebufferDuration != null) 1 else 0,
                rebufferTotalMs = withBuffer.rebufferTotalMs + (rebufferDuration ?: 0),
                rebufferMaxMs = maxOf(withBuffer.rebufferMaxMs, rebufferDuration ?: 0),
                seekStartedAtMs = null,
                seekCount = withBuffer.seekCount + if (seekDuration != null) 1 else 0,
                lastSeekDurationMs = seekDuration ?: withBuffer.lastSeekDurationMs,
                seekTotalMs = withBuffer.seekTotalMs + (seekDuration ?: 0),
                seekMaxMs = maxOf(withBuffer.seekMaxMs, seekDuration ?: 0),
            )
        }
        else -> withBuffer
    }
}

fun PlayerStatsSnapshot.hasPerformanceEvidence(): Boolean =
    startupReadyMs != null || firstFrameMs != null || rebufferCount > 0 || seekCount > 0 ||
        droppedFrames > 0 || audioUnderruns > 0

data class FinishedPlayerStats(
    val next: PlayerStatsSnapshot,
    val finalSnapshot: PlayerStatsSnapshot?,
)

fun finishPlayerStats(current: PlayerStatsSnapshot, detailedCapture: Boolean): FinishedPlayerStats =
    FinishedPlayerStats(
        next = PlayerStatsSnapshot(),
        finalSnapshot = current.takeIf { detailedCapture && it.hasPerformanceEvidence() },
    )

fun PlayerStatsSnapshot.firstFrameDiagnostics(firstFrameMs: Long): Map<String, String> = buildMap {
    videoDecoderName?.let { put("decoder_name", it) }
    videoDecoderInitializationMs?.let { put("decoder_init_ms", it.toString()) }
    put("first_frame_ms", firstFrameMs.coerceAtLeast(0).toString())
    videoMimeType?.let { put("video_mime", it) }
    videoCodec?.let { put("video_codecs", it) }
    videoWidth?.let { put("video_width", it.toString()) }
    videoHeight?.let { put("video_height", it.toString()) }
    colorTransfer?.let { put("color_transfer", it) }
    colorRange?.let { put("color_range", it) }
}

private fun describeColorTransfer(format: Format): String? = when (format.colorInfo?.colorTransfer) {
    C.COLOR_TRANSFER_ST2084 -> "st2084"
    C.COLOR_TRANSFER_HLG -> "hlg"
    C.COLOR_TRANSFER_SDR -> "sdr"
    else -> null
}

private fun describeColorRange(format: Format): String? = when (format.colorInfo?.colorRange) {
    C.COLOR_RANGE_FULL -> "full"
    C.COLOR_RANGE_LIMITED -> "limited"
    else -> null
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun describeHdrMode(format: Format, decoderMimeType: String?): String? {
    if (decoderMimeType == null) return null
    if (decoderMimeType.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true)) {
        return "Dolby Vision"
    }
    val colorInfo = format.colorInfo ?: return null
    return when (colorInfo.colorTransfer) {
        C.COLOR_TRANSFER_ST2084 -> "HDR10"
        C.COLOR_TRANSFER_HLG -> "HLG"
        C.COLOR_TRANSFER_SDR -> "SDR"
        else -> null
    }
}

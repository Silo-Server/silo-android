package org.siloserver.silo.common.player.video

import android.content.Context
import android.media.MediaFormat
import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import org.siloserver.silo.common.player.BaseLayerDecoderMismatch
import org.siloserver.silo.common.player.MediaCodecCapabilitiesProbe
import org.siloserver.silo.common.player.DecodedVideoDynamicRange
import org.siloserver.silo.common.player.decodedVideoDynamicRange
import org.siloserver.silo.common.player.SiloMediaTransformTag
import org.siloserver.silo.model.playback.CLIENT_DV10_BASE_LAYER_FALLBACK_V1_CLAIM
import org.siloserver.silo.model.playback.CLIENT_DV8_BASE_LAYER_FALLBACK_V1_CLAIM
import org.siloserver.silo.model.playback.CLIENT_DV8_HDR10_PLUS_SANITIZER

internal sealed interface TransformTagLookup {
    data class Found(val tag: SiloMediaTransformTag?) : TransformTagLookup
    data object PeriodMissing : TransformTagLookup
}

@UnstableApi
internal fun resolveSiloMediaTransformTag(
    timeline: Timeline,
    periodUid: Any,
    period: Timeline.Period = Timeline.Period(),
    window: Timeline.Window = Timeline.Window(),
): TransformTagLookup {
    val periodIndex = timeline.getIndexOfPeriod(periodUid)
    if (periodIndex == C.INDEX_UNSET) return TransformTagLookup.PeriodMissing
    val windowIndex = timeline.getPeriod(periodIndex, period).windowIndex
    if (windowIndex < 0 || windowIndex >= timeline.windowCount) return TransformTagLookup.PeriodMissing
    val tag = timeline.getWindow(windowIndex, window).mediaItem.localConfiguration?.tag as? SiloMediaTransformTag
    return TransformTagLookup.Found(tag)
}

/**
 * A Dolby Vision profile whose base layer an ordinary decoder can present, the
 * claim that authorises that route, and the decoder type it promises.
 */
@UnstableApi
internal enum class DolbyVisionBaseLayer(
    val profile: Int,
    val claim: String,
    val decoderMimeType: String,
    private val codecs: Regex,
) {
    PROFILE_8(
        profile = 8,
        claim = CLIENT_DV8_BASE_LAYER_FALLBACK_V1_CLAIM,
        decoderMimeType = MimeTypes.VIDEO_H265,
        codecs = Regex("""(?:dvhe|dvh1)\.08(?:\.|$)""", RegexOption.IGNORE_CASE),
    ),
    PROFILE_10(
        profile = 10,
        claim = CLIENT_DV10_BASE_LAYER_FALLBACK_V1_CLAIM,
        decoderMimeType = MimeTypes.VIDEO_AV1,
        codecs = Regex("""dav1\.10(?:\.|$)""", RegexOption.IGNORE_CASE),
    ),
    ;

    fun accepts(decoder: MediaCodecInfo): Boolean {
        if (!decoder.hardwareAccelerated || !decoder.codecMimeType.equals(decoderMimeType, ignoreCase = true)) {
            return false
        }
        return this != PROFILE_10 || decoder.profileLevels.any {
            MediaCodecCapabilitiesProbe.profileBitDepth("av1", it.profile) == 10
        }
    }

    companion object {
        fun of(format: Format): DolbyVisionBaseLayer? {
            if (!format.sampleMimeType.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true)) return null
            return entries.firstOrNull { it.codecs.containsMatchIn(format.codecs.orEmpty()) }
        }
    }
}

/**
 * Prevents Media3 from reusing an incompatible video decoder across a Dolby
 * Vision mount boundary (both entering and leaving the forced base-layer
 * route). [newBaseLayer] is null for a format that has no such route.
 */
@UnstableApi
internal fun shouldVetoCodecReuseForDolbyVisionBaseLayerRoute(
    codecInfo: MediaCodecInfo,
    newBaseLayer: DolbyVisionBaseLayer?,
    baseLayerRouteActive: Boolean,
    codecOpenedForBaseLayerRoute: Boolean,
): Boolean {
    if (newBaseLayer == null) return false
    val isBaseLayerDecoder = newBaseLayer.accepts(codecInfo)
    if (baseLayerRouteActive && !isBaseLayerDecoder) return true
    if (!baseLayerRouteActive && codecOpenedForBaseLayerRoute && isBaseLayerDecoder) return true
    return false
}

/** Media3 video renderer with narrowly gated, independently tested fixes. */
@UnstableApi
internal class SiloMediaCodecVideoRenderer(
    private val context: Context,
    codecAdapterFactory: MediaCodecAdapter.Factory,
    mediaCodecSelector: MediaCodecSelector,
    allowedJoiningTimeMs: Long,
    enableDecoderFallback: Boolean,
    eventHandler: Handler,
    eventListener: VideoRendererEventListener,
    /**
     * Invoked with the mount-tagged decoder mismatch when a plan that promised
     * a base-layer route ended up on a decoder that cannot honour it. The
     * player turns this into a typed `dv8_` or `dv10_base_layer_decoder_unavailable`
     * replan instead of playing with an unverified presentation.
     */
    private val onBaseLayerDecoderMismatch: (BaseLayerDecoderMismatch) -> Unit = {},
    /**
     * Invoked whenever the renderer switches to a different mounted period (or
     * disables/resets), passing the active period's `mountInstanceId` or null.
     */
    private val onActiveMountChanged: (Long?) -> Unit = {},
    private val onVideoOutputFormatChanged: (Format, String?) -> Unit = { _, _ -> },
    /**
     * Invoked on the playback thread with the active mount's id and the
     * dynamic range of the decoder's output, each time the output format
     * changes, and again when a reused decoder crosses into another mount.
     * Subtitle brightness follows it.
     */
    private val onDecodedDynamicRange: (Long?, DecodedVideoDynamicRange) -> Unit = { _, _ -> },
) : MediaCodecVideoRenderer(
    MediaCodecVideoRenderer.Builder(context)
        .setCodecAdapterFactory(codecAdapterFactory)
        .setMediaCodecSelector(mediaCodecSelector)
        .setAllowedJoiningTimeMs(allowedJoiningTimeMs)
        .setEnableDecoderFallback(enableDecoderFallback)
        .setEventHandler(eventHandler)
        .setEventListener(eventListener)
        .setMaxDroppedFramesToNotify(MAX_DROPPED_FRAMES_TO_NOTIFY),
) {
    private val timelinePeriod = Timeline.Period()
    private val timelineWindow = Timeline.Window()
    private var activeMediaPeriodId: MediaSource.MediaPeriodId? = null
    private var activeTransformTag: SiloMediaTransformTag? = null
    private var nativeDolbyVisionDecoder = false
    private var profile8Input = false
    private var codecOpenedForBaseLayerRoute = false
    private val decodedDynamicRange = DecodedDynamicRangeTracker(onDecodedDynamicRange)

    private fun isRuntimeCorrectionEnabled(correctionId: String): Boolean =
        activeTransformTag?.runtimeCorrections?.contains(correctionId) == true

    // A Profile 10 file exposed as plain AV1 still needs the promised hardware decoder.
    private fun baseLayerFor(format: Format): DolbyVisionBaseLayer? =
        if (format.sampleMimeType == MimeTypes.VIDEO_AV1 &&
            isRuntimeCorrectionEnabled(CLIENT_DV10_BASE_LAYER_FALLBACK_V1_CLAIM)
        ) {
            DolbyVisionBaseLayer.PROFILE_10
        } else {
            DolbyVisionBaseLayer.of(format)
        }

    /** Whether the active plan authorised the base-layer route for this format's own profile. */
    private fun isBaseLayerRouteActive(baseLayer: DolbyVisionBaseLayer?): Boolean =
        baseLayer != null && isRuntimeCorrectionEnabled(baseLayer.claim)

    override fun onStreamChanged(
        formats: Array<Format>,
        startPositionUs: Long,
        offsetUs: Long,
        mediaPeriodId: MediaSource.MediaPeriodId,
    ) {
        activeMediaPeriodId = mediaPeriodId
        val previousMountInstanceId = activeTransformTag?.mountInstanceId
        activeTransformTag = when (
            val lookup = resolveSiloMediaTransformTag(
                getTimeline(),
                mediaPeriodId.periodUid,
                timelinePeriod,
                timelineWindow,
            )
        ) {
            is TransformTagLookup.Found -> lookup.tag
            TransformTagLookup.PeriodMissing -> null
        }
        val nextMountInstanceId = activeTransformTag?.mountInstanceId
        if (nextMountInstanceId != previousMountInstanceId) {
            notifyActiveMountChanged(nextMountInstanceId)
        }
        super.onStreamChanged(formats, startPositionUs, offsetUs, mediaPeriodId)
    }

    override fun onTimelineChanged(timeline: Timeline) {
        super.onTimelineChanged(timeline)
        val periodId = activeMediaPeriodId ?: return
        when (
            val lookup = resolveSiloMediaTransformTag(
                timeline,
                periodId.periodUid,
                timelinePeriod,
                timelineWindow,
            )
        ) {
            is TransformTagLookup.Found -> {
                val previousMountInstanceId = activeTransformTag?.mountInstanceId
                activeTransformTag = lookup.tag
                val nextMountInstanceId = activeTransformTag?.mountInstanceId
                if (nextMountInstanceId != previousMountInstanceId) {
                    notifyActiveMountChanged(nextMountInstanceId)
                }
            }
            TransformTagLookup.PeriodMissing -> {
                // Preserve the draining period's tag across playlist transitions
                // where Media3 publishes the replacement timeline before
                // replaceStream hands the renderer the next period.
            }
        }
    }

    /**
     * Tells the listener about the new mount, then repeats the open decoder's
     * dynamic range for it: a codec reused across the boundary does not put
     * out another output format.
     */
    private fun notifyActiveMountChanged(mountInstanceId: Long?) {
        onActiveMountChanged(mountInstanceId)
        decodedDynamicRange.onActiveMountChanged(mountInstanceId)
    }

    override fun onDisabled() {
        activeMediaPeriodId = null
        activeTransformTag = null
        onActiveMountChanged(null)
        super.onDisabled()
    }

    override fun onReset() {
        activeMediaPeriodId = null
        activeTransformTag = null
        onActiveMountChanged(null)
        super.onReset()
    }

    override fun canReuseCodec(
        codecInfo: MediaCodecInfo,
        oldFormat: Format,
        newFormat: Format,
        isAdaptiveFormatChange: Boolean,
    ): DecoderReuseEvaluation {
        val newBaseLayer = baseLayerFor(newFormat)
        if (shouldVetoCodecReuseForDolbyVisionBaseLayerRoute(
                codecInfo = codecInfo,
                newBaseLayer = newBaseLayer,
                baseLayerRouteActive = isBaseLayerRouteActive(newBaseLayer),
                codecOpenedForBaseLayerRoute = codecOpenedForBaseLayerRoute,
            )
        ) {
            return DecoderReuseEvaluation(
                codecInfo.name,
                oldFormat,
                newFormat,
                DecoderReuseEvaluation.REUSE_RESULT_NO,
                DecoderReuseEvaluation.DISCARD_REASON_APP_OVERRIDE,
            )
        }
        return super.canReuseCodec(codecInfo, oldFormat, newFormat, isAdaptiveFormatChange)
    }

    /**
     * Media3 only swaps a Dolby Vision format onto an ordinary HEVC/AVC/AV1
     * decoder when the *default* display lacks Dolby Vision. That private
     * decision is what the server's base-layer plan depends on, so when the
     * plan named that route the renderer makes the choice explicitly: for a
     * single-layer Profile 8 or 10 stream the alternative (base-layer) decoders
     * are offered first, and the Dolby Vision decoder is not offered at all. The
     * bytes are untouched; only the decoder that reads them changes.
     */
    override fun getDecoderInfos(
        mediaCodecSelector: MediaCodecSelector,
        format: Format,
        requiresSecureDecoder: Boolean,
    ): List<MediaCodecInfo> {
        val layer = baseLayerFor(format)
        if (layer != null && isBaseLayerRouteActive(layer)) {
            val candidates = if (format.sampleMimeType == MimeTypes.VIDEO_AV1) {
                mediaCodecSelector.getDecoderInfos(MimeTypes.VIDEO_AV1, requiresSecureDecoder, false)
            } else {
                MediaCodecUtil.getAlternativeDecoderInfos(mediaCodecSelector, format, requiresSecureDecoder, false)
            }
            val alternatives = candidates.filter(layer::accepts)
            if (alternatives.isNotEmpty() || layer == DolbyVisionBaseLayer.PROFILE_10) {
                return MediaCodecUtil.getDecoderInfosSortedByFormatSupport(context, alternatives, format)
            }
        }
        return super.getDecoderInfos(mediaCodecSelector, format, requiresSecureDecoder)
    }

    override fun onCodecInitialized(
        name: String,
        configuration: MediaCodecAdapter.Configuration,
        initializedTimestampMs: Long,
        initializationDurationMs: Long,
    ) {
        nativeDolbyVisionDecoder = configuration.codecInfo.codecMimeType.equals(
            MimeTypes.VIDEO_DOLBY_VISION,
            ignoreCase = true,
        ) && configuration.codecInfo.hardwareAccelerated
        val baseLayer = baseLayerFor(configuration.format)
        profile8Input = baseLayer == DolbyVisionBaseLayer.PROFILE_8
        val tag = activeTransformTag
        val routeActive = isBaseLayerRouteActive(baseLayer)
        val honoursBaseLayer = baseLayer?.accepts(configuration.codecInfo) == true
        codecOpenedForBaseLayerRoute = routeActive && honoursBaseLayer
        if (tag != null && baseLayer != null && routeActive && !honoursBaseLayer) {
            onBaseLayerDecoderMismatch(
                BaseLayerDecoderMismatch(
                    mountInstanceId = tag.mountInstanceId,
                    mountToken = tag.mountToken,
                    decoderName = name,
                    profile = baseLayer.profile,
                ),
            )
        }
        super.onCodecInitialized(name, configuration, initializedTimestampMs, initializationDurationMs)
    }

    override fun onInputFormatChanged(formatHolder: FormatHolder): DecoderReuseEvaluation? {
        val result = super.onInputFormatChanged(formatHolder)
        profile8Input = formatHolder.format?.let { DolbyVisionBaseLayer.of(it) } == DolbyVisionBaseLayer.PROFILE_8
        return result
    }

    override fun onOutputFormatChanged(format: Format, mediaFormat: MediaFormat?) {
        super.onOutputFormatChanged(format, mediaFormat)
        // The input can remain dvhe.08 even when Media3 opens an HEVC decoder.
        // Report the selected decoder MIME, not the source codec identity.
        onVideoOutputFormatChanged(format, codecInfo?.codecMimeType)
        decodedDynamicRange.onOutputFormatChanged(
            activeTransformTag?.mountInstanceId,
            decodedVideoDynamicRange(
                decoderMimeType = codecInfo?.codecMimeType,
                colorTransfer = mediaFormat.colorTransferOrNull() ?: format.colorInfo?.colorTransfer,
                hasHdr10PlusMetadata = mediaFormat.hasHdr10PlusInfo(),
            ),
        )
    }

    private fun MediaFormat?.colorTransferOrNull(): Int? =
        this?.takeIf { it.containsKey(MediaFormat.KEY_COLOR_TRANSFER) }
            ?.let { runCatching { it.getInteger(MediaFormat.KEY_COLOR_TRANSFER) }.getOrNull() }

    private fun MediaFormat?.hasHdr10PlusInfo(): Boolean =
        this != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q &&
            containsKey(MediaFormat.KEY_HDR10_PLUS_INFO)

    override fun onQueueInputBuffer(buffer: DecoderInputBuffer) {
        val data = buffer.data
        if (isRuntimeCorrectionEnabled(CLIENT_DV8_HDR10_PLUS_SANITIZER) &&
            nativeDolbyVisionDecoder && profile8Input && !buffer.isEncrypted && data != null &&
            DolbyVisionHdr10PlusSanitizer.sanitize(data)
        ) {
            PlaybackRuntimeCorrectionMetrics.recordDolbyVisionHdr10PlusSample()
        }
        super.onQueueInputBuffer(buffer)
    }

    override fun onCodecReleased(name: String) {
        nativeDolbyVisionDecoder = false
        profile8Input = false
        codecOpenedForBaseLayerRoute = false
        decodedDynamicRange.onCodecReleased()
        super.onCodecReleased(name)
    }

    private companion object {
        const val MAX_DROPPED_FRAMES_TO_NOTIFY = 50
    }
}

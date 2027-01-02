package org.siloserver.silo.common.player

import android.app.ActivityManager
import android.content.Context
import android.media.AudioManager
import android.os.Handler
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.SingleSampleMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleExtractor
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import kotlinx.coroutines.flow.Flow
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.apiv2.AuthorizedMediaOrigin
import org.siloserver.silo.network.httpOrigin
import org.siloserver.silo.network.localroute.LocalRoute
import org.siloserver.silo.network.localroute.LocalRouteHeaders
import org.siloserver.silo.network.localroute.LocalRoutes
import org.siloserver.silo.common.player.audio.AppPackedAudioOutputProvider
import org.siloserver.silo.common.player.audio.AppPackedPassthroughSwitch
import org.siloserver.silo.common.player.audio.DelayAudioProcessor
import org.siloserver.silo.common.player.audio.DirectPassthroughAudioOutputProvider
import org.siloserver.silo.common.player.audio.DtsCoreAudioSink
import org.siloserver.silo.common.player.audio.HdmiSinkDtsSupport
import org.siloserver.silo.common.player.audio.PassthroughSuppressingAudioSink
import org.siloserver.silo.common.player.audio.SurroundPassthroughLimit
import org.siloserver.silo.model.settings.SurroundPassthroughMode
import org.siloserver.silo.common.player.subtitle.OffsetSubtitleParserFactory
import org.siloserver.silo.common.player.subtitle.PgsSupExtractor
import org.siloserver.silo.common.player.subtitle.SecondarySubtitleLoader
import org.siloserver.silo.common.player.subtitle.SidecarPlaybackFloor
import org.siloserver.silo.common.player.subtitle.SidecarSubtitleMediaSource
import org.siloserver.silo.common.player.subtitle.SubtitleFontBundleLoader
import org.siloserver.silo.common.player.subtitle.SubtitleOffsetHolder
import org.siloserver.silo.common.player.subtitle.fileUrl
import org.siloserver.silo.common.player.subtitle.StreamingWebvttExtractor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.siloserver.silo.common.player.video.SiloMediaCodecVideoRenderer
import org.siloserver.silo.libass.LibassBridge
import org.siloserver.silo.model.playback.AudioPassthroughCapabilities
import org.siloserver.silo.model.playback.HdrCapabilities
import org.siloserver.silo.model.playback.PlayMethod
import org.siloserver.silo.model.playback.PlaybackDelivery
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.network.TokenManager
import java.util.ArrayList
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Identifies a Dolby Vision base-layer decoder mismatch for one
 * specific mounted [MediaItem]. Callers verify [mountInstanceId] (and
 * [mountToken] when set) against the currently mounted stream before
 * triggering a replan so a stale emission from a replaced mount or another
 * player instance cannot affect the active stream.
 */
data class BaseLayerDecoderMismatch(
    val mountInstanceId: Long,
    val mountToken: Long?,
    val decoderName: String,
    /** The Dolby Vision profile (8 or 10) whose base layer the plan promised. */
    val profile: Int,
)

/**
 * Factory for ExoPlayer instances. Each factory owns exactly one
 * [AuthenticatedDataSourceFactory], which in turn reuses the pooled HTTP
 * backend injected via Koin — so TLS sessions and HTTP/2 connections survive
 * across playback sessions while the backend remains replaceable.
 *
 * Form-factor (TV vs. phone) is resolved lazily from the [Context] via
 * [TvModeDetector] — callers never pass an `isTv` flag.
 *
 * Track-selection presets are applied via [applyTrackSelectionPresets]
 * so callers can re-apply them on capability changes (HDMI hot-plug,
 * Bluetooth pair, profile language change) without rebuilding the player.
 */
@UnstableApi
class SiloPlayerFactory(
    private val context: Context,
    private val tokenManager: TokenManager,
    private val subtitleManager: SubtitleManager,
    httpDataSourceFactory: HttpDataSource.Factory,
    private val mediaAuthSession: MediaAuthSession,
    private val bandwidthMeter: DefaultBandwidthMeter,
    private val delayProcessor: DelayAudioProcessor,
    private val subtitleOffsetHolder: SubtitleOffsetHolder,
    private val libassBridge: LibassBridge,
    private val playbackAnalytics: PlaybackAnalyticsListener,
    /** Times the video's requests for each plan's `throughput_kbps`. */
    throughputMeter: PlaybackThroughputMeter,
    /**
     * Transport for sidecar subtitles, which waits longer for data than the
     * video's ([withSidecarSubtitleTimeouts]): a cold server extraction is
     * slow to send its first cue.
     */
    sidecarSubtitleHttpDataSourceFactory: HttpDataSource.Factory = httpDataSourceFactory,
    /** Opt-in app-packed IEC 61937 passthrough for TrueHD and DTS (#823). */
    private val appPackedPassthrough: AppPackedPassthroughSwitch = AppPackedPassthroughSwitch(),
    /** The viewer's Surround Passthrough choice, which the capability manager also applies. */
    private val surroundPassthrough: SurroundPassthroughLimit = SurroundPassthroughLimit(),
    /**
     * Builds the transport that reads remote original video over parallel
     * ranges ([parallelRangeFactory]). Each open supplies its own credential binding.
     */
    rangeFactory: (() -> RangeDataSourceFactory)? = null,
    /**
     * HTTP/1.1-only twins of [httpDataSourceFactory] and
     * [sidecarSubtitleHttpDataSourceFactory], for a stream [requiresHttp11]
     * names: Silo Direct moved its session to the regular path with
     * `require_http11`. Without them every stream keeps the default transport.
     */
    http11DataSourceFactory: HttpDataSource.Factory? = null,
    sidecarSubtitleHttp11DataSourceFactory: HttpDataSource.Factory? = null,
    private val requiresHttp11: (streamUrl: String) -> Boolean = { false },
    /**
     * A stream is being mounted: the session it belongs to ends the grace
     * of its replaced Silo Direct routes ([PlaybackSessionManager.streamMounted]).
     */
    private val streamMounted: (streamUrl: String, localRouteGeneration: Long?) -> Unit = { _, _ -> },
    /** This device's connection path is `direct_only` ([PlaybackSessionManager.isDirectOnly]). */
    private val directOnly: () -> Boolean = { false },
    /** The identity that requested this plan, even if its first media read happens after a switch. */
    private val mediaOwnerFor: (streamUrl: String, sessionId: String) -> AuthScopeSnapshot? = { _, _ -> null },
) {
    val isTv: Boolean = TvModeDetector.isTv(context)

    private var serverUrl: String = ""
    private data class RequestHeaderScope(
        val streamUri: android.net.Uri,
        val headers: Map<String, String>,
    )

    @Volatile private var requestHeaderScope: RequestHeaderScope? = null

    /**
     * The proxy origin the stream on screen may send the session's bearer to,
     * when its attempt negotiated one and the plan put the stream there. Like
     * [requestHeaderScope], it belongs to one stream and is replaced, or
     * cleared, by the next.
     */
    @Volatile private var authorizedMediaOrigin: AuthorizedMediaOrigin? = null

    /**
     * The stream on screen, its playlists, segments and sidecar subtitles go
     * over HTTP/1.1 only. Decided as each stream is mounted, like
     * [authorizedMediaOrigin].
     */
    @Volatile private var http11Only: Boolean = false

    /**
     * Whether the stream on screen travels over the active server's local
     * route, decided when the stream starts and kept for its whole life: a
     * remount of the same stream (a subtitle change, a refresh) keeps the
     * decision, so a stream that started on the saved address never moves onto
     * a route. If the route goes away, only Automatic may use the saved address.
     * [generation] is the route it started on, or null for the saved address.
     */
    private data class MediaRouteScope(
        val streamUri: android.net.Uri,
        val generation: Long?,
        val isPlaylist: Boolean,
        val gateway: Boolean,
        /** A gateway video may still have a sidecar on the saved server. */
        val sidecarRoute: LocalRoute?,
    )

    @Volatile private var mediaRouteScope: MediaRouteScope? = null

    private val mountedPath = MutableStateFlow<MountedStreamPath?>(null)

    /** The path the mounted video stream travels, for the stats (contract v1 step 11): see [connectionPathLabels]. */
    val connectionPath: Flow<ConnectionPathLabel?> = connectionPathLabels(mountedPath, LocalRoutes.state.active)

    /** Set while solo video plays at a speed other than 1x; see [PlaybackSpeedAudioPolicy]. */
    @Volatile private var decodedAudioForSpeed: Boolean = false

    /** Whether the last player built carries the FFmpeg audio renderer. */
    @Volatile private var ffmpegAudioEnabled: Boolean = false
    private val ffmpegAudioMimeTypes: Set<String> by lazy { FfmpegAudioSupport.supportedMimeTypes() }
    @Volatile private var resumableDirectPlayUri: android.net.Uri? = null
    private val nextMountInstanceId = AtomicLong(0L)
    private val playerMismatchLock = Any()
    private val playerBaseLayerMismatches =
        WeakHashMap<Player, MutableStateFlow<BaseLayerDecoderMismatch?>>()

    /**
     * Per-player mismatch stream emitted when a plan promised a
     * base-layer route and that player's video renderer opened a decoder that
     * cannot produce it. Scoped to [player] and tagged with the active mount's
     * identity so concurrent players or prebuilt items never clobber one another.
     */
    fun baseLayerDecoderMismatch(player: Player): StateFlow<BaseLayerDecoderMismatch?> =
        synchronized(playerMismatchLock) {
            playerBaseLayerMismatches[player] ?: NO_BASE_LAYER_MISMATCH
        }

    private val playerDecodedDynamicRanges =
        WeakHashMap<Player, MutableStateFlow<DecodedVideoDynamicRangeSample>>()

    /**
     * The dynamic range [player]'s video decoder last put out, tagged with the
     * mount it was reading. Starts Unknown and goes back to Unknown whenever
     * the renderer moves to another mount, so a reading from a previous item
     * never describes the next one. When the decoder is reused across the
     * mount change, the renderer reports its reading again for the new mount.
     */
    fun decodedDynamicRange(player: Player): StateFlow<DecodedVideoDynamicRangeSample> =
        synchronized(playerMismatchLock) {
            playerDecodedDynamicRanges[player] ?: NO_DECODED_DYNAMIC_RANGE
        }

    /** Sidecar subtitles: the address their URL names, or on a Direct-only device the Local route their stream started on. */
    internal val sidecarDataSourceFactory = AuthenticatedDataSourceFactory(
        context = context,
        httpDataSourceFactory = Http11SwitchingDataSourceFactory(sidecarSubtitleHttpDataSourceFactory, sidecarSubtitleHttp11DataSourceFactory) { http11Only },
        authSession = mediaAuthSession,
        serverUrlProvider = { serverUrl },
        requestHeadersProvider = ::requestHeadersFor,
        routeHeadersProvider = ::sidecarRouteHeadersFor,
        isResumableDirectPlayUri = ::isResumableDirectPlayUri,
    )

    private val subtitleFonts = SubtitleFontBundleLoader(sidecarDataSourceFactory)

    /** Whether the mounted subtitle is waiting for the fonts attached to its video. */
    val loadingSubtitleFonts: Flow<Boolean> = subtitleFonts.loading

    /** Reads a second subtitle track the way the player reads a sidecar it mounts. */
    val secondarySubtitleLoader = SecondarySubtitleLoader(sidecarDataSourceFactory) { row ->
        val url = resolveSubtitleUrl(serverUrl, row.fileUrl.orEmpty())
        SecondarySubtitleLoader.Source(url, subtitleManager.subtitleMimeType(row.codec, url))
    }

    private val bufferPolicy = PlaybackBufferPolicy.forConditions(playbackBufferDeviceProfile())
    private val videoRanges = rangeFactory?.takeIf { bufferPolicy.canBufferParallelRanges() }?.invoke()

    private val contentHttpDataSourceFactory =
        Http11SwitchingDataSourceFactory(httpDataSourceFactory, http11DataSourceFactory) { http11Only }

    /** The video itself (manifest, segments, progressive bytes): may take the local route. */
    internal val contentDataSourceFactory = newContentDataSourceFactory(throughputMeter)

    /** Parts of a film, read beside it. They get only some of the link, which says nothing about its speed. */
    private val filmPartsDataSourceFactory = newContentDataSourceFactory(throughputMeter.activityOnly())

    private fun newContentDataSourceFactory(transferListener: TransferListener) = AuthenticatedDataSourceFactory(
        context = context,
        httpDataSourceFactory = contentHttpDataSourceFactory,
        authSession = mediaAuthSession,
        serverUrlProvider = { serverUrl },
        requestHeadersProvider = ::requestHeadersFor,
        routeHeadersProvider = ::localRouteHeadersFor,
        isResumableDirectPlayUri = ::isResumableDirectPlayUri,
        transferListener = transferListener,
        rangeFactory = videoRanges,
        authorizedMediaOrigin = { authorizedMediaOrigin },
    )

    private fun embeddedSubtitleParserFactory(delegate: SubtitleParser.Factory) = OffsetSubtitleParserFactory(
        offsetUsProvider = subtitleOffsetHolder::getUserOffsetUs,
        delegate = delegate,
        signedSampleRelativeStarts = true,
    )

    /** Each sidecar gets its own; see [LibassBridge.newParserFactory]. */
    private fun sidecarSubtitleParserFactory(film: LibassBridge.Film) = OffsetSubtitleParserFactory(
        offsetUsProvider = subtitleOffsetHolder::getOffsetUs,
        delegate = BitmapAwareSubtitleParserFactory(libassBridge.newParserFactory(film)),
    )

    private class BitmapAwareSubtitleParserFactory(
        private val delegate: SubtitleParser.Factory,
        private val media3: SubtitleParser.Factory = DefaultSubtitleParserFactory(),
    ) : SubtitleParser.Factory {
        private fun factoryFor(format: androidx.media3.common.Format): SubtitleParser.Factory =
            when (format.sampleMimeType) {
                MimeTypes.APPLICATION_PGS,
                MimeTypes.APPLICATION_VOBSUB,
                MimeTypes.APPLICATION_DVBSUBS,
                -> media3
                else -> delegate
            }

        override fun supportsFormat(format: androidx.media3.common.Format): Boolean =
            factoryFor(format).supportsFormat(format)

        override fun getCueReplacementBehavior(format: androidx.media3.common.Format): Int =
            factoryFor(format).getCueReplacementBehavior(format)

        override fun create(format: androidx.media3.common.Format): SubtitleParser =
            factoryFor(format).create(format)
    }

    private fun configuredExtractorsFactory(
        film: LibassBridge.Film,
        embeddedSubtitleParserFactory: SubtitleParser.Factory,
    ) = libassBridge.wrapExtractors(
        film,
        DefaultExtractorsFactory()
            // Media3 1.10 expects parsed cue samples by default. Forcing raw
            // subtitle payloads here makes SRT/ASS tracks crash the text renderer
            // on Android TV with "Legacy decoding is disabled". The offset wrapper
            // delegates to libass for ASS/SSA and Media3 for other text formats.
            .setSubtitleParserFactory(embeddedSubtitleParserFactory)
            // HDMV DTS streams (Blu-ray-sourced M2TS) use a stream type the TS
            // payload reader skips by default, so DTS tracks vanish from
            // Blu-ray-remux transport streams without this flag.
            .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS)
            // The default PCR search window is too small for high-bitrate 4K
            // remux/transcode TS segments with sparse PTS — startup then fails
            // with "timestamp not found" (androidx/media #8571-class failures).
            // 1500 packets matches what battle-tested players ship.
            .setTsExtractorTimestampSearchBytes(1500 * TsExtractor.TS_PACKET_SIZE),
        embeddedSubtitleParserFactory,
    )

    /** HLS carries no ASS, so its parsers need no film. */
    private val hlsSubtitleParserFactory = embeddedSubtitleParserFactory(DefaultSubtitleParserFactory())

    private val hlsExtractorFactory = DefaultHlsExtractorFactory(
        // HLS uses a separate extractor path from progressive TS. Keep the DTS
        // payload-reader flag in both places so Blu-ray-sourced HLS remuxes do
        // not lose DTS tracks. Media3 does not expose the TS timestamp-search
        // byte window on DefaultHlsExtractorFactory, so that tuning remains
        // progressive-TS only.
        DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS,
        /* exposeCea608WhenMissingDeclarations = */ true,
    ).setSubtitleParserFactory(hlsSubtitleParserFactory)

    fun createPlayer(
        preferFfmpegAudio: Boolean = FfmpegAudioSupport.isAvailable(),
    ): ExoPlayer {
        // When the build flag is on and the current ABI's JNI library loads,
        // extension renderers (FFmpeg audio) follow the platform renderers and
        // fill codec gaps. This keeps native passthrough/MediaCodec paths
        // preferred while retaining a last-resort local decoder for
        // forced-original and recovery cases. On HDMI, DTS and Dolby tracks can require
        // FFmpeg even when the platform advertises a decoder.
        //
        // When the flag is off (compile-time bisect), we set _MODE_OFF
        // rather than _MODE_ON so extension renderers are *not even
        // instantiated* — that's the clean kill switch. With _MODE_ON,
        // FFmpeg would still fill gaps where the platform has no decoder,
        // making it impossible to cleanly bisect an FFmpeg-specific
        // regression against a pre-FFmpeg baseline.
        val extensionMode = if (preferFfmpegAudio) {
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
        } else {
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
        }

        ffmpegAudioEnabled = preferFfmpegAudio

        // Build a single-processor chain that hosts the per-profile audio
        // delay processor. The chain is owned by the factory and shared
        // across players because Koin gives us a single DelayAudioProcessor
        // instance; in practice SiloPlaybackService creates exactly
        // one ExoPlayer per process so there's no contention.
        // Seek-safe direct passthrough output (#1132), behind the app-packed
        // one: with app packing off (the default) every format reaches it
        // unchanged.
        val audioOutputProvider = DirectPassthroughAudioOutputProvider(context, primeTrueHd = isTv)
        val defaultAudioSink = DefaultAudioSink.Builder(context)
            .setAudioProcessorChain(
                DefaultAudioSink.DefaultAudioProcessorChain(delayProcessor),
            )
            .setAudioOutputProvider(
                AppPackedAudioOutputProvider(
                    delegate = audioOutputProvider,
                    allows = appPackedPassthrough::allowsPacking,
                    passthroughSwitch = appPackedPassthrough,
                    generateSessionId = {
                        (context.getSystemService(Context.AUDIO_SERVICE) as AudioManager).generateAudioSessionId()
                    },
                ),
            )
            .build()

        val audioSink: AudioSink = PassthroughSuppressingAudioSink(
            DtsCoreAudioSink(defaultAudioSink) { surroundPassthrough.mode == SurroundPassthroughMode.DtsCore },
            audioCapabilities = { audioOutputProvider.audioCapabilities },
            forceDecode = { format ->
                val decodeWithFfmpeg = preferFfmpegAudio &&
                    HdmiSinkDtsSupport.shouldDecodeWithFfmpeg(context, format.sampleMimeType)
                // A format nothing here can decode stays selectable, so the
                // preflight check sees it and asks the server for another route.
                decodeWithFfmpeg ||
                    limitForcesDecode(format.sampleMimeType) && canDecodeAudioLocally(format) ||
                    PlaybackSpeedAudioPolicy.shouldDecode(format, decodedAudioForSpeed, ::canDecodeAudioLocally)
            },
        )

        val playerBaseLayerMismatch = MutableStateFlow<BaseLayerDecoderMismatch?>(null)
        val playerDecodedDynamicRange = MutableStateFlow(DecodedVideoDynamicRangeSample.UNKNOWN)

        val media3RenderersFactory = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink = audioSink

            override fun buildVideoRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                eventHandler: Handler,
                eventListener: VideoRendererEventListener,
                allowedVideoJoiningTimeMs: Long,
                out: ArrayList<Renderer>,
            ) {
                val firstNewRenderer = out.size
                super.buildVideoRenderers(
                    context,
                    extensionRendererMode,
                    mediaCodecSelector,
                    enableDecoderFallback,
                    eventHandler,
                    eventListener,
                    allowedVideoJoiningTimeMs,
                    out,
                )
                val platformRenderer = (firstNewRenderer until out.size)
                    .firstOrNull { out[it] is MediaCodecVideoRenderer }
                    ?: return
                out[platformRenderer] = SiloMediaCodecVideoRenderer(
                    context = context,
                    codecAdapterFactory = codecAdapterFactory,
                    mediaCodecSelector = mediaCodecSelector,
                    allowedJoiningTimeMs = allowedVideoJoiningTimeMs,
                    enableDecoderFallback = enableDecoderFallback,
                    eventHandler = eventHandler,
                    eventListener = eventListener,
                    onVideoOutputFormatChanged = { format, decoderMimeType ->
                        eventHandler.post {
                            playbackAnalytics.onVideoOutputFormatChanged(format, decoderMimeType)
                        }
                    },
                    onBaseLayerDecoderMismatch = { mismatch ->
                        playerBaseLayerMismatch.value = mismatch
                    },
                    onDecodedDynamicRange = { mountInstanceId, range ->
                        playerDecodedDynamicRange.value = DecodedVideoDynamicRangeSample(mountInstanceId, range)
                    },
                    onActiveMountChanged = { activeMountInstanceId ->
                        playerDecodedDynamicRange.value =
                            DecodedVideoDynamicRangeSample(activeMountInstanceId, DecodedVideoDynamicRange.Unknown)
                        playerBaseLayerMismatch.update { current ->
                            if (current != null && current.mountInstanceId != activeMountInstanceId) {
                                null
                            } else {
                                current
                            }
                        }
                    },
                )
            }
        }.apply {
            setExtensionRendererMode(extensionMode)
            setEnableDecoderFallback(true)
            // Force the HARDWARE HEVC decoder even when it reports "NoSupport" for
            // an unusual profile/level. Some encodes (e.g. an odd-resolution 4K
            // Main10 title) are rejected by the capability check yet decode fine in
            // hardware — an NVIDIA Shield plays them, and so does the Pixel's Tensor
            // decoder (`c2.google.hevc.decoder`, hardware-accelerated) once it's
            // actually handed the stream. Without this, Media3 avoids the hardware
            // decoder and falls to Android's software HEVC path, whose 10-bit HDR
            // output is undisplayable (black). Handing the video renderer only the
            // hardware-accelerated HEVC decoders makes it use that instead;
            // decoder fallback stays on, and if no hardware decoder exists we hand
            // back the full list so nothing regresses.
            setMediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
                val infos = MediaCodecSelector.DEFAULT
                    .getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
                when {
                    mimeType == MimeTypes.VIDEO_H265 ->
                        infos.filter { it.hardwareAccelerated }.ifEmpty { infos }
                    // Amlogic decoders can play DTS or Dolby silently when
                    // the HDMI output cannot take the bitstream. Hiding them
                    // hands the track to FFmpeg, which outputs multichannel PCM.
                    // A DTS:X track also queries plain DTS as its alternative
                    // MIME, so on such a sink it is left without a local
                    // decoder and goes back to the server, which beats silence.
                    preferFfmpegAudio && !requiresSecureDecoder &&
                        (HdmiSinkDtsSupport.shouldDecodeWithFfmpeg(context, mimeType) ||
                            // The viewer says the sink's report is wrong, so it
                            // can't vouch for these decoders either.
                            limitForcesDecode(mimeType) &&
                            HdmiSinkDtsSupport.shouldDecodeWithFfmpeg(
                                mimeType, FfmpegAudioSupport::supportsMimeType, keepPlatform = { false },
                            )) -> emptyList()
                    else -> infos
                }
            }
        }
        val renderersFactory = libassBridge.wrapRenderers(
            media3RenderersFactory,
            subtitleOffsetHolder::getOffsetUs,
        )

        val trackSelector = DefaultTrackSelector(context).apply {
            parameters = buildUponParameters()
                .setAllowInvalidateSelectionsOnRendererCapabilitiesChange(true)
                .build()
        }

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        val mediaLoadErrorHandlingPolicy = SiloMediaLoadErrorHandlingPolicy(
            isResumableProgressiveDirectPlay = ::isResumableDirectPlayUri,
        )
        val progressiveDataSources = mediaLoadErrorHandlingPolicy.trackDirectPlayReads(contentDataSourceFactory)
        fun correctedMediaSourceFactory(
            film: LibassBridge.Film,
            mode: DolbyVisionTransformMode,
            expectedDynamicRange: String?,
            expectedColorRange: String?,
            dolbyVisionBaseLayerRoute: Boolean,
            originalMatroska: Boolean,
        ): MediaSource.Factory {
            val subtitleParserFactory = embeddedSubtitleParserFactory(libassBridge.newParserFactory(film))
            val earlyStart = EarlyStart(
                parts = filmPartsDataSourceFactory,
                indexAtEnd = originalMatroska,
            )
            return DefaultMediaSourceFactory(
                context,
                DolbyVisionColorInfoExtractorsFactory(
                    earlyStart.extractors(configuredExtractorsFactory(film, subtitleParserFactory)),
                    mode,
                    expectedDynamicRange = expectedDynamicRange,
                    expectedColorRange = expectedColorRange,
                    dolbyVisionBaseLayerRoute = dolbyVisionBaseLayerRoute,
                ),
            )
                .setDataSourceFactory(earlyStart.dataSources(progressiveDataSources))
                .setSubtitleParserFactory(subtitleParserFactory)
        }
        val hlsMediaSourceFactory = HlsMediaSource.Factory(contentDataSourceFactory)
            .setExtractorFactory(hlsExtractorFactory)
            .setSubtitleParserFactory(hlsSubtitleParserFactory)
            .setLoadErrorHandlingPolicy(mediaLoadErrorHandlingPolicy)
        val mediaSourceFactory = SiloMediaSourceFactory(
            libassBridge = libassBridge,
            defaultFactory = DefaultMediaSourceFactory(context),
            correctedFactory = ::correctedMediaSourceFactory,
            isOriginalFile = ::isResumableDirectPlayUri,
            hlsFactory = hlsMediaSourceFactory,
            dataSourceFactory = sidecarDataSourceFactory,
            subtitleFonts = subtitleFonts,
            newSubtitleParserFactory = ::sidecarSubtitleParserFactory,
            subtitleOffsetProvider = subtitleOffsetHolder::getOffsetUs,
            loadErrorHandlingPolicy = mediaLoadErrorHandlingPolicy,
            newSubtitleLoadErrorHandlingPolicy = ::SidecarSubtitleLoadErrorHandlingPolicy,
        )

        // Start on a small cushion and keep filling in the background. Depth is
        // bounded by the device's memory budget in SiloLoadControl; the gap
        // between min and max is fixed so the connection is never idle long
        // enough for an upstream proxy to close it.
        val loadControl = SiloLoadControl(bufferPolicy, audioOutputProvider::waitingForTrueHd)

        val builder = ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setBandwidthMeter(bandwidthMeter)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(30_000)

        // Form-factor-gated output guards. On phones/tablets these are the
        // right defaults, but both misfire on Android TV during HDMI/eARC
        // audio-route renegotiation (e.g. a soundbar power-cycle):
        //  - handleAudioBecomingNoisy pauses on ACTION_AUDIO_BECOMING_NOISY,
        //    which is really the phone "headphones unplugged" behavior applied
        //    to the wrong form factor — a transient ARC route change would
        //    such handling, so gating it also keeps the two engines aligned).
        //  - suppressPlaybackOnUnsuitableOutput is a Media3 no-op on TV below
        //    API 35 (Wear-gated), but on API 35+ TVs a transient "no suitable
        //    output" during the same renegotiation could suppress playback.
        // Keep both on phone/tablet; skip both on TV.
        if (!isTv) {
            builder
                .setHandleAudioBecomingNoisy(true)
                .setSuppressPlaybackOnUnsuitableOutput(true)
        }

        // Always prefer seamless frame-rate changes. Non-seamless mode
        // switches cause a short black frame and are jarring on both TVs
        // (HDMI renegotiation) and phones (panel reset); seamless-only
        // stays safe everywhere and is a strict subset of the previous
        // default.
        builder.setVideoChangeFrameRateStrategy(
            C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS,
        )

        return builder.build().also { player ->
            synchronized(playerMismatchLock) {
                playerBaseLayerMismatches[player] = playerBaseLayerMismatch
                playerDecodedDynamicRanges[player] = playerDecodedDynamicRange
            }
            libassBridge.initialize(player)
            player.addListener(loadControl.playingListener)
        }
    }

    /** Releases the player first so render/loader threads stop before native libass teardown. */
    fun releasePlayer(player: Player) {
        // This factory outlives the screen: the next one must not start on this player's path.
        mountedPath.value = null
        synchronized(playerMismatchLock) {
            playerBaseLayerMismatches.remove(player)?.value = null
            playerDecodedDynamicRanges.remove(player)?.value = DecodedVideoDynamicRangeSample.UNKNOWN
        }
        player.release()
        (player as? ExoPlayer)?.let(libassBridge::releasePlayer)
    }

    private fun playbackBufferDeviceProfile(): PlaybackBufferDeviceProfile {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val totalRamBytes = activityManager?.let { manager ->
            runCatching {
                ActivityManager.MemoryInfo().also(manager::getMemoryInfo).totalMem
            }.getOrDefault(0L)
        } ?: 0L
        return resolvePlaybackBufferDeviceProfile(
            runtimeMaxMemoryBytes = Runtime.getRuntime().maxMemory(),
            memoryClassMb = activityManager?.memoryClass ?: 0,
            isLowRamDevice = activityManager?.isLowRamDevice == true,
            totalRamBytes = totalRamBytes,
        )
    }

    /**
     * Apply capability-aware track selection presets to [player]. Call at
     * player construction and again whenever [AudioPassthroughCapabilities]
     * changes (HDMI hot-plug, BT pair, user-toggled "force Atmos" setting).
     *
     * Returns whether parameters were actually assigned. A skip — teardown
     * guard or no-op parameters — must be visible to callers that track
     * "presets have been applied once", or a skipped first run silently
     * reclassifies the real first application as a later change.
     */
    fun applyTrackSelectionPresets(
        player: Player,
        audioCaps: AudioPassthroughCapabilities,
        displayHdr: HdrCapabilities = HdrCapabilities(),
        preferredAudioLanguage: String? = null,
        preferredTextLanguage: String? = null,
        hdrEnabled: Boolean = true,
        decodedAudioForSpeed: Boolean = false,
    ): Boolean {
        // Set even when the reselection below is skipped: the sink reads it
        // whenever it is next asked about a format, including the next mount.
        this.decodedAudioForSpeed = decodedAudioForSpeed
        // ExoPlayer resolves a track reselection by seeking the current media
        // period. With no media period — idle, empty timeline, or torn down
        // while this was in flight — that path dereferences a null holder and
        // kills playback outright:
        //
        //   NullPointerException: MediaPeriodHolder.info
        //     at ExoPlayerImplInternal.seekToCurrentPosition
        //     at ExoPlayerImplInternal.reselectTracksInternalAndSeek
        //
        // Capability changes are exactly what lands here at the wrong moment:
        // an HDMI route drop fires this while the screen is being left, so the
        // player is already past the point of having anything to reselect.
        // Presets are re-applied on the next construction anyway, so skipping
        // costs nothing.
        if (shouldSkipTrackReselection(player.playbackState, player.currentTimeline.isEmpty)) return false

        val base = player.trackSelectionParameters
        val next = if (isTv) {
            // preferredTextLanguage is deliberately NOT forwarded on TV: the
            // subtitle transaction adapter is the only authority that may
            // enable a text track there (see TrackSelectionPresets.buildTvParameters).
            TrackSelectionPresets.buildTvParameters(
                context = context,
                base = base,
                audioCaps = audioCaps,
                displayHdr = displayHdr,
                preferredAudioLanguage = preferredAudioLanguage,
                allowHdr = hdrEnabled,
                decodedAudioForSpeed = decodedAudioForSpeed,
                appPackedPassthrough = appPackedPassthrough.enabled,
            )
        } else {
            TrackSelectionPresets.buildPhoneParameters(
                context = context,
                base = base,
                audioCaps = audioCaps,
                spatializerOn = audioCaps.spatializerEnabled,
                preferredAudioLanguage = preferredAudioLanguage,
                preferredTextLanguage = preferredTextLanguage,
            )
        }
        player.trackSelectionParameters = next
        return true
    }

    /**
     * Whether the mounted stream has to mount again before the speed set with
     * `decodedAudioForSpeed` can apply; see [PlaybackSpeedAudioPolicy.needsRemount].
     */
    fun needsRemountForDecodedAudio(): Boolean =
        decodedAudioForSpeed &&
            PlaybackSpeedAudioPolicy.needsRemount(
                output = playbackAnalytics.audioOutput.value,
                inputFormat = playbackAnalytics.audioInputFormat,
                canDecodeLocally = ::canDecodeAudioLocally,
            )

    /** Whether the viewer's Surround Passthrough choice keeps [mimeType] from going out undecoded. */
    private fun limitForcesDecode(mimeType: String?): Boolean = when (surroundPassthrough.mode) {
        SurroundPassthroughMode.Automatic -> false
        // Neither has a core to send: Media3 sends DTS Express as DTS-HD, and DTS:X Profile 2 whole.
        SurroundPassthroughMode.DtsCore ->
            mimeType == MimeTypes.AUDIO_DTS_EXPRESS || mimeType == MimeTypes.AUDIO_DTS_UHD_P2
        // Every DTS type, DTS:X included, starts with the plain one.
        SurroundPassthroughMode.DolbyOnly -> mimeType?.startsWith(MimeTypes.AUDIO_DTS) == true
        // PCM is what the decoder hands back, so it always passes.
        SurroundPassthroughMode.Off -> mimeType != MimeTypes.AUDIO_RAW
    }

    /**
     * Whether a platform decoder or the FFmpeg renderer can turn [format] into
     * PCM. A platform decoder must handle the stream's profile, sample rate,
     * and channel count, the test MediaCodecAudioRenderer applies; a decoder
     * that only matches the MIME type could fail where passthrough played.
     */
    private fun canDecodeAudioLocally(format: Format): Boolean {
        val mimeType = format.sampleMimeType ?: return false
        if (ffmpegAudioEnabled && mimeType in ffmpegAudioMimeTypes) return true
        return runCatching {
            MediaCodecUtil.getDecoderInfosSoftMatch(
                MediaCodecSelector.DEFAULT,
                format,
                /* requiresSecureDecoder = */ false,
                /* requiresTunnelingDecoder = */ false,
            ).any { it.isFormatSupported(context, format) }
        }.getOrDefault(false)
    }

    /**
     * Build a [MediaItem] the player can consume directly via `setMediaItem`.
     * The MIME type hint on the item is what lets [DefaultMediaSourceFactory]
     * pick HLS vs. progressive without requiring the stream URL to carry the
     * right extension — Silo's transcode URLs don't always end in .m3u8.
     *
     * Sidecar subtitles are attached via `setSubtitleConfigurations`; the
     * selected media source factory wires them through a merging source.
     */
    fun buildMediaItem(
        contentId: String? = null,
        mountToken: Long? = null,
        streamUrl: String,
        playMethod: PlayMethod,
        delivery: PlaybackDelivery? = null,
        serverUrl: String,
        container: String? = null,
        subtitles: List<PlayerSubtitleInfo> = emptyList(),
        title: String? = null,
        subtitle: String? = null,
        artworkUrl: String? = null,
        durationMs: Long? = null,
        timelineOffsetSeconds: Double = 0.0,
        requestHeaders: Map<String, String> = emptyMap(),
        expectedDynamicRange: String? = null,
        expectedColorRange: String? = null,
        transformations: List<String> = emptyList(),
        runtimeCorrections: List<String> = emptyList(),
        activeClaims: List<String> = emptyList(),
        allowsLocalRoute: Boolean = false,
        plannedBitrateBps: Long? = null,
        /**
         * The plan's session when its attempt negotiated
         * `authorized_media_origins_v1`
         * ([org.siloserver.silo.model.playback.authorizedMediaOriginSessionId]),
         * else null. A proxy-origin [streamUrl] of that session then gets the
         * session's `Authorization` header.
         */
        authorizedMediaOriginSessionId: String? = null,
    ): MediaItem {
        this.serverUrl = serverUrl
        // Runtime corrections and plan-scoped claims travel immutably on this
        // MediaItem's tag so prebuilt or secondary items never mutate another
        // player's live video renderer state.
        val mountInstanceId = nextMountInstanceId.incrementAndGet()
        playerFetchLog.mounted(mountInstanceId)
        val effectiveRuntimeCorrections = (runtimeCorrections + activeClaims).toSet()
        subtitleOffsetHolder.setTimelineOffsetSeconds(timelineOffsetSeconds)
        val absoluteUrl = buildAbsoluteUrl(serverUrl, streamUrl)
        val streamUri = android.net.Uri.parse(absoluteUrl)
        resumableDirectPlayUri = streamUri.takeIf { delivery == PlaybackDelivery.ORIGINAL_HTTP }
        requestHeaderScope = requestHeaders.takeIf { it.isNotEmpty() }?.let {
            RequestHeaderScope(streamUri, it)
        }
        authorizedMediaOrigin = AuthorizedMediaOrigin.of(
            absoluteUrl, authorizedMediaOriginSessionId, serverUrl,
            issuer = authorizedMediaOriginSessionId?.let { mediaOwnerFor(streamUrl, it) },
            mounted = authorizedMediaOrigin,
        )
        http11Only = requiresHttp11(streamUrl)
        val mimeType = mediaItemMimeType(playMethod, container, delivery)
        mediaRouteScope = mediaRouteScopeFor(
            streamUri = streamUri,
            serverUrl = serverUrl,
            allowsLocalRoute = allowsLocalRoute,
            isPlaylist = mimeType == MimeTypes.APPLICATION_M3U8,
        )
        // The mount a replaced Silo Direct route of this stream's session waited for has come,
        // on the Local route generation it starts on, if any.
        streamMounted(streamUrl, mediaRouteScope?.generation)
        mountedPath.value = MountedStreamPath(mountInstanceId, isLoopbackMediaUrl(absoluteUrl), mediaRouteScope?.generation)
        val subtitleConfigurations =
            subtitleManager.buildSubtitleConfigurations(subtitles, serverUrl)

        val builder = MediaItem.Builder()
            .setUri(absoluteUrl)
            .apply { contentId?.takeIf(String::isNotBlank)?.let(::setMediaId) }
            .setSubtitleConfigurations(subtitleConfigurations)
            .setTag(
                SiloMediaTransformTag(
                    dolbyVisionMode = when {
                        org.siloserver.silo.model.playback.CLIENT_DV7_TO_DV81 in transformations ->
                            DolbyVisionTransformMode.PROFILE7_TO_PROFILE81
                        org.siloserver.silo.model.playback.CLIENT_DV7_TO_HDR10 in transformations ->
                            DolbyVisionTransformMode.PROFILE7_TO_HDR10
                        else -> DolbyVisionTransformMode.DISABLED
                    },
                    mountInstanceId = mountInstanceId,
                    mountToken = mountToken,
                    expectedDynamicRange = expectedDynamicRange,
                    expectedColorRange = expectedColorRange,
                    dolbyVisionBaseLayerRoute =
                        org.siloserver.silo.model.playback.CLIENT_DV8_BASE_LAYER_FALLBACK_V1_CLAIM in activeClaims ||
                            org.siloserver.silo.model.playback.CLIENT_DV10_BASE_LAYER_FALLBACK_V1_CLAIM in activeClaims,
                    plannedBitrateBps = plannedBitrateBps?.takeIf { it > 0L },
                    isServerTranscode = playMethod == PlayMethod.TRANSCODE,
                    parallelRanges = videoRanges != null && delivery == PlaybackDelivery.ORIGINAL_HTTP &&
                        mediaRouteScope?.generation == null && streamUri.isRemoteMediaUri(),
                    runtimeCorrections = effectiveRuntimeCorrections,
                    subtitleFontBundles = if (libassBridge.isRenderingSupported) {
                        subtitleFontBundles(subtitles, serverUrl)
                    } else {
                        emptyMap()
                    },
                ),
            )

        // Now Playing metadata — drives the system media notification + lock
        // screen via MediaSession. Title/subtitle/artwork are all optional so
        // existing callers compile unchanged; when provided, the OS surfaces
        // them on lock screen, Bluetooth devices, and Wear watchfaces. Mirrors
        // iOS's NowPlayingController (iosApp/Screens/Player/NowPlayingController.swift).
        val timelineOffsetExtras = timelineOffsetExtras((timelineOffsetSeconds * 1000).toLong())
        if (title != null || subtitle != null || artworkUrl != null || durationMs != null ||
            timelineOffsetExtras != null
        ) {
            val metadataBuilder = androidx.media3.common.MediaMetadata.Builder()
            title?.let { metadataBuilder.setTitle(it) }
            subtitle?.let {
                metadataBuilder.setSubtitle(it)
                metadataBuilder.setArtist(it)
            }
            artworkUrl?.takeIf { it.isNotBlank() }
                ?.let { metadataBuilder.setArtworkUri(android.net.Uri.parse(it)) }
            durationMs?.let { metadataBuilder.setDurationMs(it) }
            timelineOffsetExtras?.let { metadataBuilder.setExtras(it) }
            builder.setMediaMetadata(metadataBuilder.build())
        }

        mimeType?.let { builder.setMimeType(it) }

        return builder.build()
    }

    /**
     * Plan headers are scoped to the issued stream/session path. The factory is
     * process-wide and also serves audiobook/offline MediaItems, so blindly
     * retaining the last video's headers would leak them into unrelated media.
     * HLS child playlists and segments are allowed within the same directory.
     */
    private fun requestHeadersFor(uri: android.net.Uri): Map<String, String> {
        val scope = requestHeaderScope ?: return emptyMap()
        val captured = scope.headers as? org.siloserver.silo.network.apiv2.ProxyAuxiliaryRequestHeaders
        if (captured != null) return scopedProxyRequestHeaders(uri.toString(), captured, authorizedMediaOrigin)
        return if (uri.isWithinIssued(scope.streamUri, includeDirectory = true)) scope.headers else emptyMap()
    }

    /**
     * The route decision for [streamUri]: the one it already has when this is a
     * remount of the stream on screen, else the active local route when the
     * stream may take it. Only video on the saved address under `/api/` moves:
     * its requests carry fresh session credentials each time, which a node or
     * signed URL does not.
     */
    private fun mediaRouteScopeFor(
        streamUri: android.net.Uri,
        serverUrl: String,
        allowsLocalRoute: Boolean,
        isPlaylist: Boolean,
    ): MediaRouteScope {
        mediaRouteScope
            ?.takeIf { it.streamUri == streamUri && (it.sidecarRoute == null ||
                (allowsLocalRoute && httpOrigin(serverUrl) == it.sidecarRoute.savedOrigin)) }
            ?.let { return it }
        val route = LocalRoutes.state.active.value?.takeIf { route ->
            allowsLocalRoute && httpOrigin(serverUrl) == route.savedOrigin
        }
        val generation = route?.takeIf { localRouteCarries(it, streamUri.toString()) }?.generation
        val gateway = isLoopbackMediaUrl(streamUri.toString()) && streamUri.encodedPath?.startsWith("/d/") == true
        return MediaRouteScope(streamUri, generation, isPlaylist, gateway, sidecarRoute = route)
    }

    /**
     * Marks the stream's own requests for the route it started on: the stream
     * URL itself, and for HLS the playlists and segments beside it.
     */
    internal fun localRouteHeadersFor(uri: android.net.Uri): Map<String, String> {
        val scope = mediaRouteScope ?: return emptyMap()
        if (scope.gateway || !uri.isWithinIssued(scope.streamUri, includeDirectory = scope.isPlaylist)) return emptyMap()
        return routeHeaders(scope.generation, directOnly())
    }

    // No mounted generation means the route cannot carry this request. Mark
    // Automatic requests too: queued ranges can outlive a setting change.
    private fun routeHeaders(generation: Long?, required: Boolean): Map<String, String> =
        buildMap {
            generation?.let { put(LocalRouteHeaders.MEDIA, it.toString()) }
            put(LocalRouteHeaders.REQUIRE_LOCAL, if (required) "1" else "0")
        }

    /**
     * The headers of a sidecar subtitle request. A subtitle file is media as
     * its stream is (Silo rule 4), and a Direct-only device fetches a regular
     * plan's media only over its Local route (rule 5). Only a sidecar served
     * by the mounted gateway shares its exemption. A saved-server subtitle
     * can take the Local route available at mount, even for gateway video.
     * Without that route the transport must refuse every off-gateway sidecar.
     */
    internal fun sidecarRouteHeadersFor(uri: android.net.Uri): Map<String, String> {
        val scope = mediaRouteScope ?: return emptyMap()
        val url = uri.toString()
        if (scope.gateway) {
            val route = DirectGatewayRoutes.routeFor(scope.streamUri.toString())
            if (route != null && DirectGatewayRoutes.routeFor(url) === route) return emptyMap()
        }
        val required = directOnly()
        val local = scope.sidecarRoute?.takeIf { required && localRouteCarries(it, url) }
        return routeHeaders(local?.generation, required)
    }

    private fun isResumableDirectPlayUri(uri: android.net.Uri): Boolean =
        uri == resumableDirectPlayUri

    private fun buildAbsoluteUrl(serverUrl: String, streamUrl: String): String =
        resolvePlaybackStreamUrl(serverUrl, streamUrl)

    private class SiloMediaSourceFactory(
        private val libassBridge: LibassBridge,
        private val defaultFactory: MediaSource.Factory,
        private val correctedFactory: (
            LibassBridge.Film,
            DolbyVisionTransformMode,
            String?,
            String?,
            Boolean,
            Boolean,
        ) -> MediaSource.Factory,
        private val isOriginalFile: (android.net.Uri) -> Boolean,
        private val hlsFactory: MediaSource.Factory,
        private val dataSourceFactory: DataSource.Factory,
        private val subtitleFonts: SubtitleFontBundleLoader,
        private val newSubtitleParserFactory: (LibassBridge.Film) -> SubtitleParser.Factory,
        private val subtitleOffsetProvider: () -> Long,
        private var loadErrorHandlingPolicy: LoadErrorHandlingPolicy,
        /**
         * Sidecars keep their own bounded retries (#458), whatever the media
         * policy is: one policy per sidecar, since it holds that sidecar's budget.
         */
        private val newSubtitleLoadErrorHandlingPolicy: () -> SidecarSubtitleLoadErrorHandlingPolicy,
    ) : MediaSource.Factory {
        private var drmSessionManagerProvider: DrmSessionManagerProvider? = null

        override fun setDrmSessionManagerProvider(
            drmSessionManagerProvider: DrmSessionManagerProvider,
        ): MediaSource.Factory {
            this.drmSessionManagerProvider = drmSessionManagerProvider
            defaultFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
            hlsFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
            return this
        }

        override fun setLoadErrorHandlingPolicy(
            loadErrorHandlingPolicy: LoadErrorHandlingPolicy,
        ): MediaSource.Factory {
            this.loadErrorHandlingPolicy = loadErrorHandlingPolicy
            defaultFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
            hlsFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
            return this
        }

        override fun getSupportedTypes(): IntArray = defaultFactory.supportedTypes

        override fun createMediaSource(mediaItem: MediaItem): MediaSource =
            libassBridge.mount { film -> createMediaSource(mediaItem, film) }

        private fun createMediaSource(mediaItem: MediaItem, film: LibassBridge.Film): MediaSource {
            val localConfiguration = mediaItem.localConfiguration
                ?: return defaultFactory.createMediaSource(mediaItem)
            val subtitleConfigurations = localConfiguration.subtitleConfigurations
            val contentItem = if (subtitleConfigurations.isEmpty()) {
                mediaItem
            } else {
                mediaItem.buildUpon()
                    .setSubtitleConfigurations(emptyList())
                    .build()
            }
            val contentType = Util.inferContentTypeForUriAndMimeType(
                localConfiguration.uri,
                localConfiguration.mimeType,
            )
            val contentSource = if (contentType == C.CONTENT_TYPE_HLS) {
                hlsFactory.createMediaSource(contentItem)
            } else {
                val tag = localConfiguration.tag as? SiloMediaTransformTag
                val originalMatroska = localConfiguration.mimeType == VIDEO_MATROSKA &&
                    isOriginalFile(localConfiguration.uri)
                mediaSourceFactory(film, tag, originalMatroska).createMediaSource(contentItem)
            }
            if (subtitleConfigurations.isEmpty()) return contentSource

            // Sidecars carry source-timeline cue times, while server-reanchored
            // content and its embedded tracks use a local player timeline.
            // Split every sidecar explicitly so only it receives that delta.
            val sources = mutableListOf(contentSource)
            val fontBundles = (localConfiguration.tag as? SiloMediaTransformTag)?.subtitleFontBundles.orEmpty()
            subtitleConfigurations.mapTo(sources) { configuration ->
                createSubtitleMediaSource(film, configuration, fontBundles[configuration.uri.toString()])
            }
            return FullMediaItemSource(MergingMediaSource(*sources.toTypedArray()), mediaItem)
        }

        private fun mediaSourceFactory(
            film: LibassBridge.Film,
            tag: SiloMediaTransformTag?,
            originalMatroska: Boolean,
        ): MediaSource.Factory =
            correctedFactory(
                film,
                tag?.dolbyVisionMode ?: DolbyVisionTransformMode.DISABLED,
                tag?.expectedDynamicRange,
                tag?.expectedColorRange,
                tag?.dolbyVisionBaseLayerRoute ?: false,
                originalMatroska,
            ).also { factory ->
                drmSessionManagerProvider?.let(factory::setDrmSessionManagerProvider)
                factory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
            }

        private fun createSubtitleMediaSource(
            film: LibassBridge.Film,
            configuration: MediaItem.SubtitleConfiguration,
            fontBundle: String?,
        ): MediaSource {
            val subtitleParserFactory = newSubtitleParserFactory(film)
            val baseFormat = androidx.media3.common.Format.Builder()
                .setId(configuration.id)
                .setSampleMimeType(configuration.mimeType)
                .setLanguage(configuration.language)
                .setSelectionFlags(configuration.selectionFlags)
                .setRoleFlags(configuration.roleFlags)
                .setLabel(configuration.label)
                .build()
            val retryPolicy = newSubtitleLoadErrorHandlingPolicy()
            if (!subtitleParserFactory.supportsFormat(baseFormat)) {
                return SingleSampleMediaSource.Factory(dataSourceFactory)
                    .setLoadErrorHandlingPolicy(retryPolicy)
                    .createMediaSource(configuration, C.TIME_UNSET)
            }
            val outputFormat = baseFormat.buildUpon()
                .setCueReplacementBehavior(
                    subtitleParserFactory.getCueReplacementBehavior(baseFormat),
                )
                .build()
            // Shared with the non-gating wrapper below: it publishes the live
            // position, the extractor treats anything before it as history.
            val playbackFloor = SidecarPlaybackFloor()
            val extractorsFactory = when (configuration.mimeType) {
                MimeTypes.APPLICATION_PGS -> ExtractorsFactory {
                    arrayOf(
                        PgsSupExtractor(
                            subtitleParserFactory,
                            subtitleOffsetProvider,
                            outputFormat,
                            playbackFloor::get,
                        ),
                    )
                }
                MimeTypes.TEXT_VTT -> ExtractorsFactory {
                    arrayOf(
                        StreamingWebvttExtractor(
                            subtitleParserFactory.create(outputFormat),
                            outputFormat,
                            MAX_SUBTITLE_BYTES,
                        ),
                    )
                }
                else -> ExtractorsFactory {
                    arrayOf(
                        SubtitleExtractor(
                            subtitleParserFactory.create(outputFormat),
                            outputFormat,
                        ),
                    )
                }
            }
            val fileDataSourceFactory = if (configuration.mimeType in replayableTextSubtitleMimeTypes) {
                ReplayableSubtitleDataSourceFactory(dataSourceFactory)
            } else {
                dataSourceFactory
            }
            val subtitleDataSourceFactory = if (fontBundle != null && configuration.mimeType == MimeTypes.TEXT_SSA) {
                subtitleFonts.withFonts(
                    fileDataSourceFactory,
                    android.net.Uri.parse(fontBundle),
                    libassBridge.fontReceiver(film)::addFont,
                )
            } else {
                fileDataSourceFactory
            }
            val progressive = ProgressiveMediaSource.Factory(subtitleDataSourceFactory, extractorsFactory)
                .setLoadErrorHandlingPolicy(retryPolicy)
                .createMediaSource(
                    MediaItem.Builder()
                        .setUri(configuration.uri)
                        .setMimeType(configuration.mimeType)
                        .build(),
                )
            // A sidecar must not decide when playback starts or what loads
            // next — left as a plain merged child it starves the video until
            // its own download reaches the resume point. See the wrapper.
            // A PGS sidecar also reads only a bounded stretch ahead: each of
            // its cues carries a caption image, and a whole film of them does
            // not fit in a phone's heap.
            return SidecarSubtitleMediaSource(
                progressive,
                playbackFloor,
                maxLookaheadUs = if (configuration.mimeType == MimeTypes.APPLICATION_PGS) {
                    PGS_SIDECAR_LOOKAHEAD_US
                } else {
                    C.TIME_UNSET
                },
                // The track every one of the extractors above declares, known
                // now: the period publishes it at once, so a sidecar whose
                // response is slow (a cold `.sup` extract sends no headers
                // before its first packet) never holds back the video.
                trackFormat = outputFormat.buildUpon()
                    .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
                    .setCodecs(configuration.mimeType)
                    .build(),
                onFreshLoad = retryPolicy::startFresh,
            )
        }
    }

    private companion object {
        val NO_BASE_LAYER_MISMATCH: StateFlow<BaseLayerDecoderMismatch?> = MutableStateFlow(null)
        val NO_DECODED_DYNAMIC_RANGE: StateFlow<DecodedVideoDynamicRangeSample> =
            MutableStateFlow(DecodedVideoDynamicRangeSample.UNKNOWN)

        /**
         * Two minutes of captions ahead of the playhead. The loader can read
         * one check interval (1 MiB of the file) past that before it parks,
         * so a PGS sidecar holds a few MB instead of the whole film.
         */
        const val PGS_SIDECAR_LOOKAHEAD_US = 120_000_000L

        val replayableTextSubtitleMimeTypes = setOf(
            MimeTypes.TEXT_SSA,
            MimeTypes.APPLICATION_SUBRIP,
            MimeTypes.APPLICATION_TTML,
        )
    }
}

/**
 * Resolves a server stream URL to an absolute, loadable URL.
 *
 * Already-absolute URLs (`http`/`https`) and local offline URIs
 * (`file`/`content`) are returned unchanged. API-relative URLs are only
 * prefixed with the server base URL. Other relative paths are rejected: the
 * v2 decision owns the delivery mount, so the client must not infer one.
 *
 * Shared by [SiloPlayerFactory] (video) and the audiobook player so both
 * resolve identically. Players that hand a relative URI straight to Media3 hit
 * OkHttp's "Malformed URL" because [RoutedDataSource] only prefixes the base
 * when the factory's serverUrl is set — which the audiobook path never did.
 */
fun resolvePlaybackStreamUrl(serverUrl: String, streamUrl: String): String {
    val base = serverUrl.trimEnd('/')
    return when {
        streamUrl.startsWith("http://") ||
            streamUrl.startsWith("https://") ||
            streamUrl.startsWith("file://") ||
            streamUrl.startsWith("content://") -> streamUrl // Already absolute / local offline: nothing to prefix.
        // v2 already mounts relative delivery paths under /api/v2; any other
        // server-relative path is resolved against the origin so an unexpected
        // shape surfaces as a handled playback error, not a crash in preparation.
        streamUrl.startsWith("/") -> "$base$streamUrl"
        else -> "$base/$streamUrl"
    }
}

private const val VIDEO_MATROSKA = "video/x-matroska"

/** The font bundle of each row that has one, by the URI its sidecar is mounted with. */
internal fun subtitleFontBundles(subtitles: List<PlayerSubtitleInfo>, serverUrl: String): Map<String, String> =
    subtitles.mapNotNull { row ->
        val bundle = row.fontBundleUrl?.takeIf { it.isNotBlank() && row.url.isNotBlank() } ?: return@mapNotNull null
        resolveSubtitleUrl(serverUrl, row.url) to resolveSubtitleUrl(serverUrl, bundle)
    }.toMap()

internal fun videoContainerMimeType(container: String?): String? {
    val normalized = container
        ?.trim()
        ?.trimStart('.')
        ?.lowercase()
        .orEmpty()
    return when (normalized) {
        "mkv", "matroska" -> VIDEO_MATROSKA
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "mov", "qt" -> "video/quicktime"
        "ts", "mpegts", "mpeg-ts", "m2ts", "mts" -> "video/mp2t"
        "avi" -> "video/x-msvideo"
        else -> null
    }
}

internal fun mediaItemMimeType(
    playMethod: PlayMethod,
    container: String?,
    delivery: PlaybackDelivery? = null,
): String? {
    if (delivery != null) {
        return when (delivery) {
            PlaybackDelivery.ORIGINAL_HTTP,
            PlaybackDelivery.CLIENT_LOCAL_NORMALIZATION,
            -> videoContainerMimeType(container)
            // The server's progressive remux path currently remuxes into MP4
            // even when the source container was MKV/AVI/etc.
            PlaybackDelivery.SERVER_REMUX_PROGRESSIVE -> MimeTypes.VIDEO_MP4
            PlaybackDelivery.SERVER_REMUX_HLS,
            PlaybackDelivery.SERVER_TRANSCODE_HLS,
            -> MimeTypes.APPLICATION_M3U8
        }
    }
    return when (playMethod) {
        PlayMethod.TRANSCODE,
        PlayMethod.REMUX,
        -> MimeTypes.APPLICATION_M3U8
        PlayMethod.DIRECT -> videoContainerMimeType(container)
    }
}

/**
 * Whether a track reselection must be withheld from the player.
 *
 * ExoPlayer applies a reselection by seeking the current media period. With no
 * media period — idle, or an empty timeline — that seek dereferences a null
 * holder and ends playback with an ExoPlaybackException rather than being a
 * no-op. Capability changes (HDMI hot-plug, audio route loss) can fire while a
 * player is being torn down, which is exactly that window.
 *
 * Kept separate from the player so the rule can be tested without a Context.
 */
internal fun shouldSkipTrackReselection(playbackState: Int, timelineEmpty: Boolean): Boolean =
    playbackState == Player.STATE_IDLE || timelineEmpty

/**
 * Whether [this] is the [issued] stream URL or, with [includeDirectory], a
 * playlist or segment beside it, on the same origin.
 */
private fun android.net.Uri.isWithinIssued(issued: android.net.Uri, includeDirectory: Boolean): Boolean {
    if (!scheme.equals(issued.scheme, ignoreCase = true) ||
        !host.equals(issued.host, ignoreCase = true) ||
        port != issued.port
    ) return false
    val issuedPath = issued.path.orEmpty()
    val candidatePath = path.orEmpty()
    if (candidatePath == issuedPath) return true
    val issuedDirectory = issuedPath.substringBeforeLast('/', missingDelimiterValue = issuedPath).trimEnd('/') + "/"
    return includeDirectory && candidatePath.startsWith(issuedDirectory)
}

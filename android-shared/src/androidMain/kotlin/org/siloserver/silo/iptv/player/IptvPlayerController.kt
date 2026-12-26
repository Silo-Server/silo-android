@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package org.siloserver.silo.iptv.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.siloserver.silo.iptv.IptvBufferSize
import org.siloserver.silo.iptv.IptvChannel
import org.siloserver.silo.iptv.IptvPlaybackStats
import org.siloserver.silo.iptv.IptvProgram
import org.siloserver.silo.iptv.IptvStreamFormat
import org.siloserver.silo.iptv.repository.IptvRepository
import org.siloserver.silo.iptv.repository.ResolvedStreamRequest
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

data class IptvTrackOption(
    val id: String,
    val label: String,
    val language: String?,
    val groupIndex: Int,
    val trackIndex: Int,
    val isSelected: Boolean,
)

enum class IptvSleepTimerMode(val label: String, val minutes: Int?) {
    OFF("Off", null),
    MIN_30("30 minutes", 30),
    MIN_60("60 minutes", 60),
    MIN_90("90 minutes", 90),
    END_OF_PROGRAM("End of programme", null),
}

enum class IptvPlaybackPhase {
    IDLE,
    CONNECTING,
    BUFFERING,
    PLAYING,
    PAUSED,
    RECONNECTING,
    ERROR,
}

data class IptvPlayerUiState(
    val channel: IptvChannel? = null,
    val previousChannel: IptvChannel? = null,
    val categoryChannels: List<IptvChannel> = emptyList(),
    val currentProgram: IptvProgram? = null,
    val nextProgram: IptvProgram? = null,
    val isLiveMode: Boolean = true,
    val phase: IptvPlaybackPhase = IptvPlaybackPhase.IDLE,
    val isPlaying: Boolean = false,
    val isAtLiveEdge: Boolean = true,
    val behindLiveMs: Long = 0L,
    val playheadClockMs: Long = System.currentTimeMillis(),
    val catchUpPositionMs: Long = 0L,
    val catchUpDurationMs: Long = 0L,
    val audioTracks: List<IptvTrackOption> = emptyList(),
    val subtitleTracks: List<IptvTrackOption> = emptyList(),
    val sleepTimerMode: IptvSleepTimerMode = IptvSleepTimerMode.OFF,
    val sleepTimerRemainingSec: Long? = null,
    val errorMessage: String? = null,
    val stats: IptvPlaybackStats = IptvPlaybackStats(),
)

/**
 * Isolated Media3 / ExoPlayer controller for Live TV & Catch-Up IPTV streams.
 *
 * - Never touches Silo Server VOD playback (`PlaybackSessionManager` / `TvPlayerScreen`).
 * - Uses an unauthenticated OkHttp data source with per-channel custom headers.
 * - Reuses Silo's bundled FFmpeg audio decoder extension (`EXTENSION_RENDERER_MODE_ON`).
 * - Closes the active connection before opening the next channel (respecting `max_connections`).
 * - Auto-falls back from MPEG-TS to HLS when an Xtream channel refuses `.ts`.
 * - Publishes 1-second live telemetry for the Playback Stats HUD.
 */
class IptvPlayerController(
    private val context: Context,
    private val repository: IptvRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val bandwidthMeter = DefaultBandwidthMeter.Builder(context.applicationContext).build()
    private val trackSelector = DefaultTrackSelector(context.applicationContext)

    private var _exoPlayer: ExoPlayer? = null
    val player: ExoPlayer
        get() = _exoPlayer ?: buildPlayer(IptvBufferSize.NORMAL).also { _exoPlayer = it }

    private val _state = MutableStateFlow(IptvPlayerUiState())
    val state: StateFlow<IptvPlayerUiState> = _state.asStateFlow()

    private var tickerJob: Job? = null
    private var reconnectJob: Job? = null
    private var currentStreamRequest: ResolvedStreamRequest? = null
    private var activeCatchUpProgram: IptvProgram? = null
    private var startedAtMs: Long = 0L
    private var triedHlsFallback = false
    private var reconnectAttempts = 0
    private var sleepDeadlineMs: Long? = null

    // Telemetry accumulators (written on player callbacks, read on 1s ticker)
    private val bitrateHistory = ArrayDeque<Double>(64)
    private val intervalBytes = AtomicLong(0L)
    private val droppedFramesCounter = AtomicInteger(0)
    private val errorCounter = AtomicInteger(0)
    private var reconnectCounter = 0
    private var videoCodecName: String? = null
    private var videoDecoderName: String? = null
    private var videoResolution: String? = null
    private var videoFps: Float = 0f
    private var videoColorLabel: String? = null
    private var audioCodecName: String? = null
    private var audioChannelsLabel: String? = null
    private var audioSampleRateLabel: String? = null
    private var audioBitrateLabel: String? = null
    private var lastBufferSize: IptvBufferSize = IptvBufferSize.NORMAL

    private fun buildPlayer(bufferSize: IptvBufferSize): ExoPlayer {
        lastBufferSize = bufferSize
        val renderersFactory = DefaultRenderersFactory(context.applicationContext)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                bufferSize.minBufferMs,
                bufferSize.maxBufferMs,
                bufferSize.playbackStartMs,
                bufferSize.rebufferMs,
            )
            .build()

        val audioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .setUsage(C.USAGE_MEDIA)
            .build()

        return ExoPlayer.Builder(context.applicationContext, renderersFactory)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .setBandwidthMeter(bandwidthMeter)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
            .also { exo ->
                exo.addListener(playerListener)
                exo.addAnalyticsListener(analyticsListener)
            }
    }

    private fun ensurePlayerForSettings(bufferSize: IptvBufferSize): ExoPlayer {
        val existing = _exoPlayer
        if (existing != null && lastBufferSize == bufferSize) return existing
        existing?.let {
            it.removeListener(playerListener)
            it.removeAnalyticsListener(analyticsListener)
            it.release()
        }
        return buildPlayer(bufferSize).also { _exoPlayer = it }
    }

    fun openLive(
        channel: IptvChannel,
        categoryChannels: List<IptvChannel>,
        currentProgram: IptvProgram? = null,
        nextProgram: IptvProgram? = null,
    ) {
        scope.launch {
            val prev = _state.value.channel?.takeIf { it.channelKey != channel.channelKey || it.accountId != channel.accountId }
            activeCatchUpProgram = null
            triedHlsFallback = false
            reconnectAttempts = 0
            reconnectJob?.cancel()

            _state.update {
                it.copy(
                    channel = channel,
                    previousChannel = prev ?: it.previousChannel,
                    categoryChannels = categoryChannels.ifEmpty { listOf(channel) },
                    currentProgram = currentProgram,
                    nextProgram = nextProgram,
                    isLiveMode = true,
                    phase = IptvPlaybackPhase.CONNECTING,
                    isAtLiveEdge = true,
                    behindLiveMs = 0L,
                    errorMessage = null,
                )
            }

            val settings = repository.settingsStore.current()
            val req = repository.resolveLiveStream(channel)
            if (req == null) {
                _state.update {
                    it.copy(
                        phase = IptvPlaybackPhase.ERROR,
                        errorMessage = "Could not resolve stream URL for ${channel.name}.",
                    )
                }
                return@launch
            }
            mountStream(channel, req, settings.bufferSize)
            repository.markChannelWatched(channel)
            refreshProgramsForChannel(channel)
        }
    }

    fun openCatchUp(
        channel: IptvChannel,
        program: IptvProgram,
        categoryChannels: List<IptvChannel>,
    ) {
        scope.launch {
            val prev = _state.value.channel?.takeIf { it.channelKey != channel.channelKey || it.accountId != channel.accountId }
            activeCatchUpProgram = program
            triedHlsFallback = false
            reconnectAttempts = 0
            reconnectJob?.cancel()

            _state.update {
                it.copy(
                    channel = channel,
                    previousChannel = prev ?: it.previousChannel,
                    categoryChannels = categoryChannels.ifEmpty { listOf(channel) },
                    currentProgram = program,
                    nextProgram = null,
                    isLiveMode = false,
                    phase = IptvPlaybackPhase.CONNECTING,
                    isAtLiveEdge = false,
                    behindLiveMs = (System.currentTimeMillis() - program.startUtcMs).coerceAtLeast(0L),
                    catchUpDurationMs = program.durationMs,
                    catchUpPositionMs = 0L,
                    errorMessage = null,
                )
            }

            val settings = repository.settingsStore.current()
            val req = repository.resolveCatchUpStream(channel, program)
            if (req == null) {
                _state.update {
                    it.copy(
                        phase = IptvPlaybackPhase.ERROR,
                        errorMessage = "Catch-up is not available for ${channel.name}.",
                    )
                }
                return@launch
            }
            mountStream(channel, req, settings.bufferSize)
        }
    }

    private fun mountStream(
        channel: IptvChannel,
        req: ResolvedStreamRequest,
        bufferSize: IptvBufferSize,
    ) {
        val exo = ensurePlayerForSettings(bufferSize)
        // Strictly release the prior stream before opening the next (max_connections hygiene).
        exo.stop()
        exo.clearMediaItems()

        resetTelemetry(channel, req)
        currentStreamRequest = req
        startedAtMs = System.currentTimeMillis()

        val httpFactory = OkHttpDataSource.Factory(okHttpClient)
            .setDefaultRequestProperties(req.headers)

        val mediaItem = MediaItem.Builder()
            .setUri(Uri.parse(req.url))
            .apply {
                if (req.url.contains(".m3u8", ignoreCase = true)) {
                    setMimeType(MimeTypes.APPLICATION_M3U8)
                }
            }
            .build()

        val mediaSource = if (req.url.contains(".m3u8", ignoreCase = true)) {
            val hlsExtractors = DefaultHlsExtractorFactory(
                DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS,
                true,
            )
            HlsMediaSource.Factory(httpFactory)
                .setExtractorFactory(hlsExtractors)
                .setAllowChunklessPreparation(true)
                .createMediaSource(mediaItem)
        } else {
            val extractors = DefaultExtractorsFactory()
                .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS)
                .setTsExtractorTimestampSearchBytes(1500 * TsExtractor.TS_PACKET_SIZE)
            ProgressiveMediaSource.Factory(httpFactory, extractors)
                .createMediaSource(mediaItem)
        }

        exo.setMediaSource(mediaSource)
        exo.playWhenReady = true
        exo.prepare()
        startTicker()
    }

    fun zapNext() {
        val st = _state.value
        val list = st.categoryChannels
        val cur = st.channel ?: return
        if (list.size <= 1) return
        val idx = list.indexOfFirst { it.accountId == cur.accountId && it.channelKey == cur.channelKey }
        val next = list[(idx + 1).mod(list.size)]
        openLive(next, list)
    }

    fun zapPrevious() {
        val st = _state.value
        val list = st.categoryChannels
        val cur = st.channel ?: return
        if (list.size <= 1) return
        val idx = list.indexOfFirst { it.accountId == cur.accountId && it.channelKey == cur.channelKey }
        val prev = list[(idx - 1).mod(list.size)]
        openLive(prev, list)
    }

    fun zapLastChannel() {
        val prev = _state.value.previousChannel ?: return
        openLive(prev, _state.value.categoryChannels)
    }

    fun zapToChannelNumber(number: Int): Boolean {
        val match = _state.value.categoryChannels.firstOrNull { it.number == number } ?: return false
        openLive(match, _state.value.categoryChannels)
        return true
    }

    fun togglePlayPause() {
        val exo = _exoPlayer ?: return
        if (exo.isPlaying) {
            exo.pause()
        } else {
            exo.play()
        }
    }

    fun seekRelative(deltaMs: Long) {
        val exo = _exoPlayer ?: return
        val st = _state.value
        if (st.isLiveMode && deltaMs > 0 && st.isAtLiveEdge) return
        if (exo.isCurrentMediaItemSeekable) {
            val target = (exo.currentPosition + deltaMs).coerceAtLeast(0L)
            val dur = exo.duration.takeIf { it != C.TIME_UNSET && it > 0L }
            exo.seekTo(if (dur != null) target.coerceAtMost(dur) else target)
        }
    }

    fun goLive() {
        val exo = _exoPlayer ?: return
        val st = _state.value
        if (!st.isLiveMode) {
            st.channel?.let { openLive(it, st.categoryChannels) }
            return
        }
        if (exo.isCurrentMediaItemLive) {
            exo.seekToDefaultPosition()
            exo.play()
        } else {
            // Re-join live stream cleanly for non-seekable raw MPEG-TS
            st.channel?.let { openLive(it, st.categoryChannels) }
        }
    }

    fun retryNow() {
        val st = _state.value
        val ch = st.channel ?: return
        val catchUp = activeCatchUpProgram
        if (catchUp != null && !st.isLiveMode) {
            openCatchUp(ch, catchUp, st.categoryChannels)
        } else {
            openLive(ch, st.categoryChannels, st.currentProgram, st.nextProgram)
        }
    }

    fun selectAudioTrack(option: IptvTrackOption) {
        val exo = _exoPlayer ?: return
        val groups = exo.currentTracks.groups
        val group = groups.getOrNull(option.groupIndex) ?: return
        exo.trackSelectionParameters = exo.trackSelectionParameters
            .buildUpon()
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, listOf(option.trackIndex)))
            .build()
        updateTrackLists(exo.currentTracks)
    }

    fun selectSubtitleTrack(option: IptvTrackOption?) {
        val exo = _exoPlayer ?: return
        val builder = exo.trackSelectionParameters.buildUpon()
        if (option == null) {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
        } else {
            val group = exo.currentTracks.groups.getOrNull(option.groupIndex) ?: return
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, listOf(option.trackIndex)))
        }
        exo.trackSelectionParameters = builder.build()
        updateTrackLists(exo.currentTracks)
    }

    fun setSleepTimer(mode: IptvSleepTimerMode) {
        val now = System.currentTimeMillis()
        sleepDeadlineMs = when (mode) {
            IptvSleepTimerMode.OFF -> null
            IptvSleepTimerMode.MIN_30 -> now + 30L * 60_000L
            IptvSleepTimerMode.MIN_60 -> now + 60L * 60_000L
            IptvSleepTimerMode.MIN_90 -> now + 90L * 60_000L
            IptvSleepTimerMode.END_OF_PROGRAM -> _state.value.currentProgram?.endUtcMs
        }
        _state.update {
            it.copy(
                sleepTimerMode = mode,
                sleepTimerRemainingSec = sleepDeadlineMs?.let { d -> ((d - now) / 1000L).coerceAtLeast(0L) },
            )
        }
    }

    fun stopAndRelease() {
        tickerJob?.cancel()
        reconnectJob?.cancel()
        _exoPlayer?.let {
            it.stop()
            it.clearMediaItems()
            it.removeListener(playerListener)
            it.removeAnalyticsListener(analyticsListener)
            it.release()
        }
        _exoPlayer = null
        currentStreamRequest = null
        activeCatchUpProgram = null
        sleepDeadlineMs = null
        _state.update { it.copy(phase = IptvPlaybackPhase.IDLE, isPlaying = false) }
    }

    private fun refreshProgramsForChannel(channel: IptvChannel) {
        scope.launch {
            val now = System.currentTimeMillis()
            val map = repository.getProgramsForChannels(
                channels = listOf(channel),
                windowStartMs = now - 3_600_000L,
                windowEndMs = now + 6L * 3_600_000L,
            )
            val progs = map["${channel.accountId}|${channel.channelKey}"].orEmpty()
            val current = progs.firstOrNull { it.isLiveAt(now) }
            val next = progs.firstOrNull { it.startUtcMs >= (current?.endUtcMs ?: now) }
            if (_state.value.channel?.channelKey == channel.channelKey && _state.value.isLiveMode) {
                _state.update { it.copy(currentProgram = current, nextProgram = next) }
            }
        }
    }

    private fun resetTelemetry(channel: IptvChannel, req: ResolvedStreamRequest) {
        bitrateHistory.clear()
        intervalBytes.set(0L)
        droppedFramesCounter.set(0)
        errorCounter.set(0)
        videoCodecName = null
        videoDecoderName = null
        videoResolution = null
        videoFps = 0f
        videoColorLabel = null
        audioCodecName = null
        audioChannelsLabel = null
        audioSampleRateLabel = null
        audioBitrateLabel = null

        _state.update {
            it.copy(
                stats = IptvPlaybackStats(
                    protocol = req.protocolLabel,
                    container = req.containerLabel,
                    providerLabel = req.providerLabel,
                    streamIdLabel = channel.streamId.toString(),
                    reconnectCount = reconnectCounter,
                ),
            )
        }
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                delay(1_000L)
                tickTelemetry()
            }
        }
    }

    private fun tickTelemetry() {
        val exo = _exoPlayer ?: return
        val now = System.currentTimeMillis()

        // Sleep timer check
        val deadline = sleepDeadlineMs
        if (deadline != null && now >= deadline) {
            sleepDeadlineMs = null
            exo.pause()
            _state.update { it.copy(sleepTimerMode = IptvSleepTimerMode.OFF, sleepTimerRemainingSec = null) }
            return
        }

        val bytesInSec = intervalBytes.getAndSet(0L)
        val measuredMbps = (bytesInSec * 8.0) / 1_000_000.0
        val sampleMbps = if (measuredMbps > 0.05) {
            measuredMbps
        } else {
            val est = bandwidthMeter.bitrateEstimate
            if (est > 0 && exo.isPlaying) (est / 1_000_000.0).coerceAtMost(50.0) else 0.0
        }
        if (sampleMbps > 0.0) {
            if (bitrateHistory.size >= 60) bitrateHistory.removeFirst()
            bitrateHistory.addLast(sampleMbps)
        }

        val history = bitrateHistory.toList()
        val avg = history.takeIf { it.isNotEmpty() }?.average()
        val peak = history.maxOrNull()
        val low = history.minOrNull()

        val bufferedMs = (exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0L)
        val bufferSec = bufferedMs / 1000.0
        val liveOffsetMs = exo.currentLiveOffset.takeIf { it != C.TIME_UNSET && it >= 0L } ?: 0L
        val isAtEdge = if (_state.value.isLiveMode) liveOffsetMs < 8_000L else false
        val playheadClock = if (_state.value.isLiveMode) {
            now - liveOffsetMs
        } else {
            (activeCatchUpProgram?.startUtcMs ?: now) + exo.currentPosition.coerceAtLeast(0L)
        }
        val throughputMbps = (bandwidthMeter.bitrateEstimate / 1_000_000.0).takeIf { it > 0.0 }
        val uptimeSec = if (startedAtMs > 0L) ((now - startedAtMs) / 1000L).coerceAtLeast(0L) else 0L

        val resParts = videoResolution?.split("×")
        val height = resParts?.getOrNull(1)?.toIntOrNull()
        val formatBadge = when {
            height == null -> null
            height >= 2160 -> if (videoColorLabel?.contains("HDR") == true) "4K HDR" else "2160P"
            height >= 1080 -> "FHD"
            height >= 720 -> "HD"
            else -> "${height}P"
        }
        val fpsBadge = videoFps.takeIf { it > 1f }?.let { "${it.roundToInt()} FPS" }
        val req = currentStreamRequest

        _state.update { cur ->
            // Refresh current/next programme boundary if programme rolled over
            val prog = cur.currentProgram
            if (cur.isLiveMode && prog != null && now >= prog.endUtcMs) {
                cur.channel?.let { refreshProgramsForChannel(it) }
            }
            cur.copy(
                isPlaying = exo.isPlaying,
                isAtLiveEdge = isAtEdge,
                behindLiveMs = if (cur.isLiveMode) liveOffsetMs else (now - playheadClock).coerceAtLeast(0L),
                playheadClockMs = playheadClock,
                catchUpPositionMs = if (!cur.isLiveMode) exo.currentPosition.coerceAtLeast(0L) else 0L,
                catchUpDurationMs = if (!cur.isLiveMode) {
                    exo.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: cur.catchUpDurationMs
                } else {
                    0L
                },
                sleepTimerRemainingSec = deadline?.let { ((it - now) / 1000L).coerceAtLeast(0L) },
                stats = cur.stats.copy(
                    instantBitrateMbps = sampleMbps.takeIf { it > 0.0 },
                    avgBitrateMbps = avg,
                    peakBitrateMbps = peak,
                    lowBitrateMbps = low,
                    bitrateHistoryMbps = history,
                    forwardBufferSeconds = bufferSec,
                    liveLatencySeconds = liveOffsetMs / 1000.0,
                    droppedFrames = droppedFramesCounter.get(),
                    videoCodec = videoCodecName,
                    resolution = videoResolution,
                    frameRate = videoFps.takeIf { it > 1f }?.let { String.format(Locale.US, "%.1f fps", it) },
                    colorInfo = videoColorLabel,
                    videoDecoder = videoDecoderName,
                    audioCodec = audioCodecName,
                    audioChannels = audioChannelsLabel,
                    audioSampleRate = audioSampleRateLabel,
                    audioBitrate = audioBitrateLabel,
                    protocol = req?.protocolLabel ?: cur.stats.protocol,
                    container = req?.containerLabel ?: cur.stats.container,
                    throughputMbps = throughputMbps,
                    errorCount = errorCounter.get(),
                    reconnectCount = reconnectCounter,
                    uptimeSeconds = uptimeSec,
                    formatBadge = formatBadge,
                    fpsBadge = fpsBadge,
                    audioBadge = audioChannelsLabel,
                ),
            )
        }
    }

    private fun updateTrackLists(tracks: Tracks) {
        val audios = mutableListOf<IptvTrackOption>()
        val subs = mutableListOf<IptvTrackOption>()

        tracks.groups.forEachIndexed { gIdx, group ->
            when (group.type) {
                C.TRACK_TYPE_AUDIO -> {
                    for (tIdx in 0 until group.length) {
                        if (!group.isTrackSupported(tIdx)) continue
                        val fmt = group.getTrackFormat(tIdx)
                        val label = buildTrackLabel(fmt, "Audio ${audios.size + 1}")
                        audios.add(
                            IptvTrackOption(
                                id = "a_${gIdx}_$tIdx",
                                label = label,
                                language = fmt.language,
                                groupIndex = gIdx,
                                trackIndex = tIdx,
                                isSelected = group.isTrackSelected(tIdx),
                            ),
                        )
                    }
                }
                C.TRACK_TYPE_TEXT -> {
                    for (tIdx in 0 until group.length) {
                        if (!group.isTrackSupported(tIdx)) continue
                        val fmt = group.getTrackFormat(tIdx)
                        val label = buildTrackLabel(fmt, "Subtitles ${subs.size + 1}")
                        subs.add(
                            IptvTrackOption(
                                id = "s_${gIdx}_$tIdx",
                                label = label,
                                language = fmt.language,
                                groupIndex = gIdx,
                                trackIndex = tIdx,
                                isSelected = group.isTrackSelected(tIdx),
                            ),
                        )
                    }
                }
            }
        }
        _state.update { it.copy(audioTracks = audios, subtitleTracks = subs) }
    }

    private fun buildTrackLabel(format: Format, fallback: String): String {
        val parts = mutableListOf<String>()
        format.label?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        if (parts.isEmpty()) {
            format.language?.takeIf { it.isNotBlank() && it != C.LANGUAGE_UNDETERMINED }?.let {
                parts.add(Locale(it).displayLanguage.replaceFirstChar { c -> c.uppercase() })
            }
        }
        formatCodecShort(format.sampleMimeType)?.let { parts.add(it) }
        if (format.channelCount > 0) {
            parts.add(formatChannelsShort(format.channelCount))
        }
        return if (parts.isEmpty()) fallback else parts.distinct().joinToString(" · ")
    }

    private fun handlePlaybackError(error: PlaybackException) {
        errorCounter.incrementAndGet()
        val channel = _state.value.channel ?: return

        // Auto-switch Xtream MPEG-TS -> HLS once if TS fails
        if (_state.value.isLiveMode && !triedHlsFallback && currentStreamRequest?.containerLabel == "MPEG-TS") {
            triedHlsFallback = true
            scope.launch {
                val hlsReq = repository.resolveLiveStream(channel, formatOverride = IptvStreamFormat.HLS)
                if (hlsReq != null && hlsReq.url != currentStreamRequest?.url) {
                    val settings = repository.settingsStore.current()
                    _state.update { it.copy(phase = IptvPlaybackPhase.RECONNECTING, errorMessage = null) }
                    mountStream(channel, hlsReq, settings.bufferSize)
                    return@launch
                }
                scheduleReconnectOrFail(error)
            }
            return
        }
        scheduleReconnectOrFail(error)
    }

    private fun scheduleReconnectOrFail(error: PlaybackException) {
        scope.launch {
            val settings = repository.settingsStore.current()
            val backoff = longArrayOf(2_000L, 5_000L, 10_000L)
            if (settings.autoReconnect && reconnectAttempts < backoff.size) {
                val waitMs = backoff[reconnectAttempts]
                reconnectAttempts++
                reconnectCounter++
                _state.update {
                    it.copy(
                        phase = IptvPlaybackPhase.RECONNECTING,
                        errorMessage = "Stream interrupted — reconnecting ($reconnectAttempts/${backoff.size})…",
                    )
                }
                reconnectJob?.cancel()
                reconnectJob = scope.launch {
                    delay(waitMs)
                    val req = currentStreamRequest ?: return@launch
                    val ch = _state.value.channel ?: return@launch
                    mountStream(ch, req, settings.bufferSize)
                }
            } else {
                _state.update {
                    it.copy(
                        phase = IptvPlaybackPhase.ERROR,
                        isPlaying = false,
                        errorMessage = error.localizedMessage ?: "Stream playback failed (${error.errorCodeName})",
                    )
                }
            }
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            val exo = _exoPlayer ?: return
            val nextPhase = when (playbackState) {
                Player.STATE_IDLE -> IptvPlaybackPhase.IDLE
                Player.STATE_BUFFERING -> IptvPlaybackPhase.BUFFERING
                Player.STATE_READY -> {
                    reconnectAttempts = 0
                    if (exo.playWhenReady) IptvPlaybackPhase.PLAYING else IptvPlaybackPhase.PAUSED
                }
                Player.STATE_ENDED -> {
                    if (_state.value.isLiveMode) IptvPlaybackPhase.RECONNECTING else IptvPlaybackPhase.PAUSED
                }
                else -> _state.value.phase
            }
            _state.update {
                it.copy(
                    phase = nextPhase,
                    isPlaying = exo.isPlaying,
                    errorMessage = if (playbackState == Player.STATE_READY) null else it.errorMessage,
                )
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _state.update {
                it.copy(
                    isPlaying = isPlaying,
                    phase = when {
                        isPlaying -> IptvPlaybackPhase.PLAYING
                        it.phase == IptvPlaybackPhase.PLAYING -> IptvPlaybackPhase.PAUSED
                        else -> it.phase
                    },
                )
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            updateTrackLists(tracks)
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                videoResolution = "${videoSize.width}×${videoSize.height}"
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            handlePlaybackError(error)
        }
    }

    private val analyticsListener = object : AnalyticsListener {
        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?,
        ) {
            videoCodecName = formatCodecLong(format.sampleMimeType, format.codecs)
            if (format.width > 0 && format.height > 0) {
                videoResolution = "${format.width}×${format.height}"
            }
            if (format.frameRate != Format.NO_VALUE.toFloat() && format.frameRate > 0f) {
                videoFps = format.frameRate
            }
            videoColorLabel = formatColorInfo(format.colorInfo)
        }

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            videoDecoderName = decoderName.substringAfterLast('.')
        }

        override fun onDroppedVideoFrames(
            eventTime: AnalyticsListener.EventTime,
            droppedFrames: Int,
            elapsedMs: Long,
        ) {
            droppedFramesCounter.addAndGet(droppedFrames)
        }

        override fun onAudioInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?,
        ) {
            audioCodecName = formatCodecLong(format.sampleMimeType, format.codecs)
            if (format.channelCount > 0) {
                audioChannelsLabel = formatChannelsLong(format.channelCount)
            }
            if (format.sampleRate > 0) {
                audioSampleRateLabel = "${format.sampleRate / 1000} kHz"
            }
            if (format.bitrate > 0) {
                audioBitrateLabel = "${format.bitrate / 1000} kbps"
            }
        }

        override fun onLoadCompleted(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData,
        ) {
            if (loadEventInfo.bytesLoaded > 0L) {
                intervalBytes.addAndGet(loadEventInfo.bytesLoaded)
            }
        }

        override fun onLoadError(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData,
            error: IOException,
            wasCanceled: Boolean,
        ) {
            if (!wasCanceled) errorCounter.incrementAndGet()
        }
    }

    private fun formatCodecShort(mime: String?): String? = when (mime) {
        MimeTypes.VIDEO_H264 -> "H.264"
        MimeTypes.VIDEO_H265 -> "HEVC"
        MimeTypes.VIDEO_AV1 -> "AV1"
        MimeTypes.VIDEO_VP9 -> "VP9"
        MimeTypes.VIDEO_MPEG2 -> "MPEG-2"
        MimeTypes.AUDIO_AAC -> "AAC"
        MimeTypes.AUDIO_AC3 -> "AC-3"
        MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "E-AC-3"
        MimeTypes.AUDIO_MPEG, MimeTypes.AUDIO_MPEG_L2 -> "MP2/MP3"
        MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD -> "DTS"
        MimeTypes.AUDIO_TRUEHD -> "TrueHD"
        MimeTypes.AUDIO_OPUS -> "Opus"
        else -> mime?.substringAfter('/')?.uppercase()
    }

    private fun formatCodecLong(mime: String?, codecs: String?): String {
        val base = formatCodecShort(mime) ?: "Unknown"
        return if (!codecs.isNullOrBlank() && base == "H.264" && codecs.startsWith("avc1.64", true)) {
            "H.264 High"
        } else {
            base
        }
    }

    private fun formatChannelsShort(count: Int): String = when (count) {
        1 -> "1.0"
        2 -> "2.0"
        6 -> "5.1"
        8 -> "7.1"
        else -> "${count}ch"
    }

    private fun formatChannelsLong(count: Int): String = when (count) {
        1 -> "Mono 1.0"
        2 -> "Stereo 2.0"
        6 -> "Surround 5.1"
        8 -> "Surround 7.1"
        else -> "$count ch"
    }

    private fun formatColorInfo(color: ColorInfo?): String {
        if (color == null) return "SDR · BT.709"
        val transfer = when (color.colorTransfer) {
            C.COLOR_TRANSFER_ST2084 -> "HDR10"
            C.COLOR_TRANSFER_HLG -> "HLG"
            else -> "SDR"
        }
        val space = when (color.colorSpace) {
            C.COLOR_SPACE_BT2020 -> "BT.2020"
            C.COLOR_SPACE_BT601 -> "BT.601"
            else -> "BT.709"
        }
        return "$transfer · $space"
    }
}

package org.siloserver.silo.common.player.audio

import android.content.Context
import android.media.AudioAttributes as PlatformAudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Build
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioCapabilitiesReceiver
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutput
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.ForwardingAudioOutput
import org.siloserver.silo.common.diagnostics.SiloLog
import org.siloserver.silo.model.diagnostics.DiagnosticsLogCategory
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.abs

/**
 * A Shield starts consuming direct TrueHD only once the compressed track fills.
 * Media3's 500 ms of buffered media can be much less than that byte count.
 * Let the renderer keep writing before play(), stopping on backpressure or a
 * bounded wait if a short stream or decoder cannot supply a full track.
 */
internal class TrueHdPreroll(private val capacity: () -> Int) {
    private var queued = 0
    private var backpressured = false
    private var startMs: Long? = null

    fun wrote(bytes: Int, consumed: Boolean) {
        queued += bytes
        if (!consumed) backpressured = true
    }

    fun shouldWait(nowMs: Long): Boolean {
        if (backpressured || queued >= capacity()) return false
        val start = startMs ?: nowMs.also { startMs = it }
        return nowMs - start < 2_000
    }
}

/** Primitive-returning nanosecond clock to avoid boxing `Long` on Media3's 5 ms poll path. */
internal fun interface NanoClock {
    fun nanoTime(): Long
}

/**
 * Wraps Media3's [AudioTrackAudioOutputProvider] so direct passthrough (non-PCM, non-offload,
 * local-device) [AudioTrack] instances—including tunneled passthrough—filter stale or retrograde
 * playback-head positions after an in-buffer seek.
 *
 * When a seek lands inside the forward buffer on a direct passthrough track (DTS-HD, DTS, E-AC3,
 * AC-3, TrueHD), Media3 releases the old track asynchronously while immediately constructing a
 * replacement track on the same audio session. Android's `AudioPolicyManager` can reuse the active
 * `DirectOutputThread`, causing the new track's `getPlaybackHeadPosition()` to report a stale high
 * frame counter or drop backwards when AudioFlinger/HAL flushes the shared output. In Media3
 * 1.11.0, `AudioTrackPositionTracker` interprets any backward drop (other than `0` on API <= 29)
 * as a 32-bit wrap (+2^32 frames; upstream `androidx/media#3407`), and a stale counter above
 * `writtenFrames` collapses `hasPendingData()`, stranding playback in `STATE_BUFFERING`.
 *
 * Implementing [AudioOutputProvider] rather than deprecated `DefaultAudioSink.AudioTrackProvider`
 * keeps `AudioTrackAudioOutputProvider.getOutputConfig()` on its default `audioTrackProvider == null`
 * path so explicit `Format.channelMask` layouts for PCM and offload tracks remain untouched.
 */
@UnstableApi
internal class DirectPassthroughAudioOutputProvider(
    context: Context,
    private val primeTrueHd: Boolean = false,
) : AudioOutputProvider {
    private var preroll: TrueHdPreroll? = null

    fun waitingForTrueHd(): Boolean = preroll?.shouldWait(clock.elapsedRealtime()) == true

    private val appContext = context.applicationContext ?: context
    private val delegate = AudioTrackAudioOutputProvider.Builder(appContext).build()
    private val listeners = CopyOnWriteArraySet<AudioOutputProvider.Listener>()
    private val delegateListener = AudioOutputProvider.Listener {
        fallbackToDefaultCapabilities = false
        notifyFormatSupportChanged()
    }
    @Volatile private var fallbackToDefaultCapabilities = false
    private var capabilitiesReceiver: AudioCapabilitiesReceiver? = null
    private var suppressingOverrideCallback = false
    private var delegateListenerRegistered = false
    private var lastAudioAttributes: AudioAttributes = AudioAttributes.DEFAULT
    private var lastRoutedDevice: AudioDeviceInfo? = null
    private var clock: Clock = Clock.DEFAULT

    /**
     * The capabilities `DefaultAudioSink.getAudioCapabilities()` would report with the stock
     * provider, which it only reads from `AudioTrackAudioOutputProvider` directly. Media3 uses them
     * to pick the IAMF output layout.
     */
    val audioCapabilities: AudioCapabilities?
        get() = if (fallbackToDefaultCapabilities) {
            AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES
        } else {
            delegate.audioCapabilities
        }

    private val capabilityChangeListener = object : AudioTrackAudioOutput.CapabilityChangeListener {
        override fun onRoutedDeviceChanged(routedDevice: AudioDeviceInfo) {
            lastRoutedDevice = routedDevice
            // Feed the actual routed AudioDeviceInfo into delegate's AudioCapabilitiesReceiver
            // via FormatConfig.preferredDevice (Media3's public route-forwarding seam) first so
            // delegate recalculates capabilities for this device—including the first route
            // reported by a new track—before our mirror receiver observes the same route.
            delegate.getFormatSupport(
                AudioOutputProvider.FormatConfig.Builder(PCM_PROBE_FORMAT)
                    .setAudioAttributes(lastAudioAttributes)
                    .setPreferredDevice(routedDevice)
                    .build(),
            )
            capabilitiesReceiver?.setRoutedDevice(routedDevice)
        }

        override fun onRecoverableWriteError() {
            enterDefaultCapabilitiesFallback()
        }
    }

    override fun getFormatSupport(
        formatConfig: AudioOutputProvider.FormatConfig,
    ): AudioOutputProvider.FormatSupport {
        val support = delegate.getFormatSupport(formatConfig)
        val isNonRaw = formatConfig.format.sampleMimeType != MimeTypes.AUDIO_RAW
        trackFormatConfig(
            formatConfig,
            ensureReceiver = isNonRaw && support.supportLevel != AudioOutputProvider.FORMAT_UNSUPPORTED,
        )
        if (fallbackToDefaultCapabilities && isNonRaw) {
            return support.buildUpon()
                .setFormatSupportLevel(AudioOutputProvider.FORMAT_UNSUPPORTED)
                .build()
        }
        return support
    }

    override fun getOutputConfig(
        formatConfig: AudioOutputProvider.FormatConfig,
    ): AudioOutputProvider.OutputConfig {
        val isNonRaw = formatConfig.format.sampleMimeType != MimeTypes.AUDIO_RAW
        if (fallbackToDefaultCapabilities && isNonRaw) {
            val support = delegate.getFormatSupport(formatConfig)
            trackFormatConfig(formatConfig, ensureReceiver = false)
            val allowOffload = formatConfig.enableOffload && support.isFormatSupportedForOffload
            if (fallbackToDefaultCapabilities && !allowOffload) {
                throw AudioOutputProvider.ConfigurationException(
                    "Passthrough temporarily disabled after recoverable write error",
                )
            }
        }
        val outputConfig = delegate.getOutputConfig(formatConfig)
        trackFormatConfig(formatConfig, ensureReceiver = isNonRaw)
        return outputConfig
    }

    override fun getAudioOutput(outputConfig: AudioOutputProvider.OutputConfig): AudioOutput {
        preroll = null
        if (!shouldWrap(outputConfig)) {
            // Always route PCM/offload/virtual-device outputs through the live delegate so
            // replacement PCM tracks stay attached to delegate's live AudioCapabilitiesReceiver.
            return delegate.getAudioOutput(outputConfig)
        }
        val track = try {
            DirectPassthroughAudioTrack(outputConfig)
        } catch (e: UnsupportedOperationException) {
            throw AudioOutputProvider.InitializationException(e)
        } catch (e: IllegalArgumentException) {
            throw AudioOutputProvider.InitializationException(e)
        }
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { track.release() }
            throw AudioOutputProvider.InitializationException()
        }
        val output = AudioTrackAudioOutput(
            track,
            outputConfig,
            capabilityChangeListener,
            DEFAULT_MAX_PLAYBACK_SPEED,
            clock,
        )
        if (!primeTrueHd || outputConfig.encoding != C.ENCODING_DOLBY_TRUEHD || outputConfig.isTunneling) {
            return output
        }
        // For compressed tracks a frame is one byte. Routing can enlarge
        // the buffer after construction, so read the current size at readiness.
        val fill = TrueHdPreroll {
            track.bufferSizeInFrames.takeIf { it > 0 } ?: outputConfig.bufferSize
        }
        preroll = fill
        return object : ForwardingAudioOutput(output) {
            override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
                val before = buffer.position()
                val consumed = super.write(buffer, encodedAccessUnitCount, presentationTimeUs)
                if (preroll === fill) fill.wrote(buffer.position() - before, consumed)
                return consumed
            }

            override fun play() {
                if (preroll === fill) preroll = null
                super.play()
            }

            override fun release() {
                if (preroll === fill) preroll = null
                super.release()
            }
        }
    }

    override fun addListener(listener: AudioOutputProvider.Listener) {
        listeners.add(listener)
        if (!delegateListenerRegistered) {
            delegateListenerRegistered = true
            delegate.addListener(delegateListener)
        }
    }

    override fun removeListener(listener: AudioOutputProvider.Listener) {
        listeners.remove(listener)
        if (listeners.isEmpty() && delegateListenerRegistered) {
            delegateListenerRegistered = false
            delegate.removeListener(delegateListener)
        }
    }

    override fun setClock(clock: Clock) {
        this.clock = clock
        delegate.setClock(clock)
    }

    override fun release() {
        listeners.clear()
        if (delegateListenerRegistered) {
            delegateListenerRegistered = false
            delegate.removeListener(delegateListener)
        }
        fallbackToDefaultCapabilities = false
        capabilitiesReceiver?.unregister()
        capabilitiesReceiver = null
        lastRoutedDevice = null
        delegate.release()
    }

    private fun trackFormatConfig(
        formatConfig: AudioOutputProvider.FormatConfig,
        ensureReceiver: Boolean,
    ) {
        lastAudioAttributes = formatConfig.audioAttributes
        val explicitDevice = formatConfig.preferredDevice
        if (explicitDevice != null) {
            lastRoutedDevice = explicitDevice
        }
        if (ensureReceiver) {
            ensureCapabilitiesReceiver()
        }
        capabilitiesReceiver?.let { receiver ->
            if (explicitDevice != null) {
                receiver.setRoutedDevice(explicitDevice)
            }
            receiver.setAudioAttributes(formatConfig.audioAttributes)
        }
    }

    /**
     * Keeps one persistent mirror [AudioCapabilitiesReceiver] registered after `delegate`'s own
     * receiver whenever non-RAW passthrough is supported. Registering it once up front (rather
     * than inside [enterDefaultCapabilitiesFallback]) mirrors Media3's own receiver lifecycle
     * and avoids `AudioManager.registerAudioDeviceCallback`'s initial async callback immediately
     * clearing a fresh write-error fallback.
     */
    private fun ensureCapabilitiesReceiver(): AudioCapabilitiesReceiver {
        capabilitiesReceiver?.let { return it }
        val receiver = AudioCapabilitiesReceiver(
            appContext,
            { newCapabilities ->
                if (!suppressingOverrideCallback &&
                    fallbackToDefaultCapabilities &&
                    newCapabilities != AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES
                ) {
                    fallbackToDefaultCapabilities = false
                    notifyFormatSupportChanged()
                }
            },
            lastAudioAttributes,
            lastRoutedDevice,
        )
        receiver.register()
        capabilitiesReceiver = receiver
        return receiver
    }

    /**
     * Temporarily falls back to PCM-only capabilities after a recoverable write error (e.g.
     * `ERROR_DEAD_OBJECT`), overriding our mirror [AudioCapabilitiesReceiver] with
     * [AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES] so the next HDMI/device capability refresh
     * restores passthrough even when the recovered capabilities equal `delegate`'s cached
     * pre-error state (which `delegate` itself suppresses as unchanged).
     */
    private fun enterDefaultCapabilitiesFallback() {
        fallbackToDefaultCapabilities = true
        val receiver = ensureCapabilitiesReceiver()
        suppressingOverrideCallback = true
        try {
            receiver.overrideCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)
        } finally {
            suppressingOverrideCallback = false
        }
        // Like stock Media3, don't notify here: ExoPlayer's renderer-error recovery reselects
        // tracks, and that reselection already sees the fallback through getFormatSupport.
    }

    private fun notifyFormatSupportChanged() {
        listeners.forEach { it.onFormatSupportChanged() }
    }

    internal companion object {
        private const val DEFAULT_MAX_PLAYBACK_SPEED = 8f
        private val PCM_PROBE_FORMAT = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setPcmEncoding(C.ENCODING_PCM_16BIT)
            .setChannelCount(2)
            .setSampleRate(48_000)
            .build()

        fun shouldWrap(outputConfig: AudioOutputProvider.OutputConfig): Boolean =
            !Util.isEncodingLinearPcm(outputConfig.encoding) &&
                !outputConfig.isOffload &&
                outputConfig.virtualDeviceId == C.INDEX_UNSET

        fun audioTrackAttributes(
            outputConfig: AudioOutputProvider.OutputConfig,
        ): PlatformAudioAttributes = if (outputConfig.isTunneling) {
            PlatformAudioAttributes.Builder()
                .setContentType(PlatformAudioAttributes.CONTENT_TYPE_MOVIE)
                .setFlags(PlatformAudioAttributes.FLAG_HW_AV_SYNC)
                .setUsage(PlatformAudioAttributes.USAGE_MEDIA)
                .build()
        } else {
            outputConfig.audioAttributes.platformAudioAttributes
        }
    }
}

/**
 * A direct passthrough [AudioTrack] whose head position and timestamps go through
 * [DirectPassthroughHeadPositionFilter]. [trackEncoding] is the platform encoding the track
 * opens with; app-packed passthrough passes `AudioFormat.ENCODING_IEC61937` while
 * [outputConfig] describes its carrier as 16-bit PCM, since its bursts open the same kind of
 * direct HDMI output on the reused session.
 */
@UnstableApi
internal class DirectPassthroughAudioTrack(
    outputConfig: AudioOutputProvider.OutputConfig,
    trackEncoding: Int = outputConfig.encoding,
) : AudioTrack(
    DirectPassthroughAudioOutputProvider.audioTrackAttributes(outputConfig),
    Util.getAudioFormat(
        outputConfig.sampleRate,
        outputConfig.channelMask,
        trackEncoding,
    ),
    outputConfig.bufferSize,
    MODE_STREAM,
    outputConfig.audioSessionId,
) {
    private val filterLock = Any()
    private val passThroughZeroWhilePlaying = Build.VERSION.SDK_INT <= 29
    private val encoding = trackEncoding
    private val configuredSampleRate = outputConfig.sampleRate
    private val filter = DirectPassthroughHeadPositionFilter(
        sampleRate = super.getSampleRate().takeIf { it > 0 } ?: outputConfig.sampleRate,
        passThroughZeroWhilePlaying = passThroughZeroWhilePlaying,
    )

    override fun play() {
        synchronized(filterLock) {
            super.play()
            filter.onPlay()
        }
    }

    override fun pause() {
        synchronized(filterLock) {
            super.pause()
            filter.onPauseOrStop()
        }
    }

    override fun stop() {
        synchronized(filterLock) {
            super.stop()
            filter.onPauseOrStop()
        }
    }

    override fun flush() {
        synchronized(filterLock) {
            // Android's AudioTrack.flush() is a no-op while playing or uninitialized;
            // only reset filter state when the native track actually flushes its head.
            val willFlush = super.getState() == STATE_INITIALIZED &&
                super.getPlayState() != PLAYSTATE_PLAYING
            super.flush()
            if (willFlush) {
                filter.reset()
            }
        }
    }

    override fun getPlaybackHeadPosition(): Int {
        var anomaly: String? = null
        val filtered = synchronized(filterLock) {
            val rawHead = super.getPlaybackHeadPosition()
            val isPlaying = isPlayingForZeroPassThrough(rawHead)
            val result = filter.filterHeadPosition(rawHead, isPlaying = isPlaying)
            anomaly = filter.consumePendingAnomaly()
            result
        }
        anomaly?.let(::logAnomaly)
        return filtered
    }

    override fun getTimestamp(timestamp: AudioTimestamp): Boolean {
        if (!super.getTimestamp(timestamp)) {
            return false
        }
        var anomaly: String? = null
        val adjustedFramePosition = synchronized(filterLock) {
            // Sync the head filter first so a HAL reset between head polls is observed
            // before shifting the hardware timestamp into the reported epoch.
            val rawHead = super.getPlaybackHeadPosition()
            val isPlaying = isPlayingForZeroPassThrough(rawHead)
            filter.filterHeadPosition(rawHead, isPlaying = isPlaying)
            anomaly = filter.consumePendingAnomaly()
            filter.filterTimestamp(timestamp.framePosition)
        }
        anomaly?.let(::logAnomaly)
        if (adjustedFramePosition == null) {
            return false
        }
        timestamp.framePosition = adjustedFramePosition
        return true
    }

    private fun isPlayingForZeroPassThrough(rawHead: Int): Boolean =
        passThroughZeroWhilePlaying && rawHead == 0 && super.getPlayState() == PLAYSTATE_PLAYING

    private fun logAnomaly(message: String) {
        SiloLog.w(
            DiagnosticsLogCategory.PLAYBACK,
            TAG,
            "Direct passthrough head anomaly (encoding=$encoding, rate=$configuredSampleRate): $message",
        )
    }

    private companion object {
        const val TAG = "DirectPassthroughTrack"
    }
}

/**
 * Pure monotonic head-position and timestamp filter for direct passthrough `AudioTrack`s.
 *
 * Maintains `reportedFrames == lastRaw + epochOffsetFrames` whenever no reset is pending:
 * - Tracks active play time via [onPlay]/[onPauseOrStop] so paused/rebuffering intervals never
 *   inflate the plausible forward advance bound.
 * - Absorbs stale initial counters above `min(activePlay + 100 ms, 200 ms)` (always below Media3's
 *   250 ms minimum passthrough buffer) and implausible forward spikes (> activeDelta + 200 ms).
 * - Holds the reported head on retrograde drops (including genuine 32-bit unsigned wraps, which
 *   re-anchor smoothly across one poll) until either the pre-drop counter rebounds (preventing
 *   double-counting on direct or staged rebounds) or a new counter epoch advances monotonically.
 * - On API <= 29, passes `0` through while playing so Media3's 200 ms stall workaround stays live.
 * - Shifts [AudioTimestamp.framePosition] by `epochOffsetFrames`, keeps timestamps non-decreasing so
 *   Media3's `AudioTimestampWrapper` cannot permanently wrap by `+2^32`, and validates 64-bit
 *   agreement against `reportedFrames`.
 */
internal class DirectPassthroughHeadPositionFilter(
    private val sampleRate: Int,
    private val passThroughZeroWhilePlaying: Boolean,
    private val nanoClock: NanoClock = NanoClock(System::nanoTime),
) {
    private var isPlayingState: Boolean = false
    private var playResumedNs: Long = 0L
    private var accumulatedPlayNs: Long = 0L

    private var hasBaseline: Boolean = false
    private var lastRaw: Long = 0L
    private var lastRawPlayNs: Long = 0L
    private var reportedFrames: Long = 0L
    private var epochOffsetFrames: Long = 0L
    private var pendingResetRaw: Long = NO_PENDING_RESET
    private var pendingResetPlayNs: Long = 0L
    private var reboundRaw: Long = NO_REBOUND
    private var reboundReported: Long = 0L
    private var reboundPlayNs: Long = 0L
    private var newEpochStartPlayNs: Long = 0L
    private var lastReportedTimestampFrames: Long = NO_TIMESTAMP
    private var loggedAnomalyCount: Int = 0
    private var pendingAnomaly: String? = null

    fun onPlay() {
        if (!isPlayingState) {
            isPlayingState = true
            playResumedNs = nanoClock.nanoTime()
        }
    }

    fun onPauseOrStop() {
        if (isPlayingState) {
            accumulatedPlayNs += (nanoClock.nanoTime() - playResumedNs).coerceAtLeast(0L)
            isPlayingState = false
        }
    }

    fun filterHeadPosition(rawHeadPosition: Int, isPlaying: Boolean): Int {
        val raw = rawHeadPosition.toLong() and UNSIGNED_INT_MASK
        val playNs = activePlayTimeNs(nanoClock.nanoTime())

        if (!hasBaseline) {
            hasBaseline = true
            lastRaw = raw
            lastRawPlayNs = playNs
            val maxInitialCap = (safeSampleRate() * MAX_INITIAL_HEAD_MS) / 1_000L
            val maxInitial = minOf(
                maxPlausibleFrames(playNs, toleranceMs = INITIAL_TOLERANCE_MS),
                maxInitialCap,
            )
            if (raw <= maxInitial) {
                reportedFrames = raw
                epochOffsetFrames = 0L
            } else {
                reportedFrames = 0L
                epochOffsetFrames = -raw
                recordAnomaly("absorbed stale initial head raw=$raw maxInitial=$maxInitial")
            }
            return toUnsignedInt(reportedFrames)
        }

        if (raw >= lastRaw) {
            val context = if (pendingResetRaw != NO_PENDING_RESET) "post-drop forward jump" else "forward jump"
            pendingResetRaw = NO_PENDING_RESET
            return advanceFromLastRaw(raw, playNs, anomalyContext = context)
        }

        if (pendingResetRaw != NO_PENDING_RESET) {
            return handlePendingReset(raw, playNs, isPlaying)
        }

        pendingResetRaw = raw
        pendingResetPlayNs = playNs
        recordAnomaly("held retrograde drop lastRaw=$lastRaw raw=$raw reported=$reportedFrames")
        return zeroOrReported(raw, isPlaying)
    }

    fun filterTimestamp(rawFramePosition: Long): Long? {
        if (!hasBaseline ||
            pendingResetRaw != NO_PENDING_RESET ||
            reboundRaw != NO_REBOUND ||
            rawFramePosition < 0L
        ) {
            return null
        }
        val adjusted = rawFramePosition + epochOffsetFrames
        if (adjusted < 0L) {
            return null
        }
        val maxSkewFrames = (safeSampleRate() * MAX_TIMESTAMP_SKEW_MS) / 1_000L
        if (abs(adjusted - reportedFrames) > maxSkewFrames) {
            return null
        }
        if (lastReportedTimestampFrames != NO_TIMESTAMP && adjusted < lastReportedTimestampFrames) {
            return null
        }
        lastReportedTimestampFrames = adjusted
        return adjusted
    }

    fun consumePendingAnomaly(): String? {
        val message = pendingAnomaly
        pendingAnomaly = null
        return message
    }

    fun reset() {
        isPlayingState = false
        playResumedNs = 0L
        accumulatedPlayNs = 0L
        hasBaseline = false
        lastRaw = 0L
        lastRawPlayNs = 0L
        reportedFrames = 0L
        epochOffsetFrames = 0L
        pendingResetRaw = NO_PENDING_RESET
        pendingResetPlayNs = 0L
        reboundRaw = NO_REBOUND
        reboundReported = 0L
        reboundPlayNs = 0L
        newEpochStartPlayNs = 0L
        lastReportedTimestampFrames = NO_TIMESTAMP
        loggedAnomalyCount = 0
        pendingAnomaly = null
    }

    private fun handlePendingReset(raw: Long, playNs: Long, isPlaying: Boolean): Int {
        if (raw <= pendingResetRaw) {
            pendingResetRaw = raw
            pendingResetPlayNs = playNs
            return zeroOrReported(raw, isPlaying)
        }

        val advance = raw - pendingResetRaw
        val maxAdvance = maxPlausibleFrames(playNs - pendingResetPlayNs, toleranceMs = STEP_TOLERANCE_MS)
        if (advance <= maxAdvance) {
            // Keep the highest pre-reset anchor while a staged rebound (e.g. 4800 -> 0 -> 240 -> 5040)
            // is still plausible; timestamps stay withheld until the selected epoch is confirmed.
            if (reboundRaw == NO_REBOUND || lastRaw > reboundRaw) {
                reboundRaw = lastRaw
                reboundReported = reportedFrames
                reboundPlayNs = lastRawPlayNs
            }
            newEpochStartPlayNs = pendingResetPlayNs
            reportedFrames += advance
            lastRaw = raw
            lastRawPlayNs = playNs
            epochOffsetFrames = reportedFrames - raw
            pendingResetRaw = NO_PENDING_RESET
            return toUnsignedInt(reportedFrames)
        }

        val previousPending = pendingResetRaw
        pendingResetRaw = raw
        pendingResetPlayNs = playNs
        recordAnomaly("held implausible post-drop jump pending=$previousPending raw=$raw maxAdvance=$maxAdvance")
        return toUnsignedInt(reportedFrames)
    }

    private fun advanceFromLastRaw(raw: Long, playNs: Long, anomalyContext: String): Int {
        val delta = raw - lastRaw
        val stepPlayNs = playNs - lastRawPlayNs
        if (reboundRaw != NO_REBOUND) {
            if (raw >= reboundRaw) {
                val stagedJumpThreshold = maxPlausibleFrames(stepPlayNs, toleranceMs = STAGED_REBOUND_JUMP_MS)
                val reboundDelta = raw - reboundRaw
                val maxReboundDelta = maxPlausibleFrames(playNs - reboundPlayNs, toleranceMs = STEP_TOLERANCE_MS)
                if (delta > stagedJumpThreshold &&
                    reboundDelta <= maxReboundDelta &&
                    (reportedFrames - reboundReported) < reboundRaw
                ) {
                    reportedFrames = maxOf(reportedFrames, reboundReported + reboundDelta)
                    epochOffsetFrames = reportedFrames - raw
                    reboundRaw = NO_REBOUND
                    lastRaw = raw
                    lastRawPlayNs = playNs
                    return toUnsignedInt(reportedFrames)
                }
                reboundRaw = NO_REBOUND
            } else if (delta > 0L &&
                playNs - newEpochStartPlayNs >= NEW_EPOCH_CONFIRM_NS &&
                (reportedFrames - reboundReported) + delta >= (safeSampleRate() * NEW_EPOCH_CONFIRM_FRAMES_MS) / 1_000L
            ) {
                // New epoch advanced monotonically past the rebound window; confirm it so
                // hardware timestamps resume cleanly.
                reboundRaw = NO_REBOUND
            }
        }

        val maxDelta = maxPlausibleFrames(stepPlayNs, toleranceMs = STEP_TOLERANCE_MS)
        if (delta <= maxDelta) {
            reportedFrames += delta
        } else {
            epochOffsetFrames = reportedFrames - raw
            reboundRaw = NO_REBOUND
            recordAnomaly("absorbed $anomalyContext lastRaw=$lastRaw raw=$raw maxDelta=$maxDelta")
        }
        lastRaw = raw
        lastRawPlayNs = playNs
        return toUnsignedInt(reportedFrames)
    }

    private fun zeroOrReported(raw: Long, isPlaying: Boolean): Int =
        if (passThroughZeroWhilePlaying &&
            isPlaying &&
            raw == 0L &&
            (reportedFrames and UNSIGNED_INT_MASK) != 0L
        ) {
            0
        } else {
            toUnsignedInt(reportedFrames)
        }

    private fun activePlayTimeNs(nowNs: Long): Long =
        accumulatedPlayNs + if (isPlayingState) (nowNs - playResumedNs).coerceAtLeast(0L) else 0L

    private fun maxPlausibleFrames(elapsedPlayNs: Long, toleranceMs: Long): Long {
        val safeElapsedNs = elapsedPlayNs.coerceAtLeast(0L)
        val rate = safeSampleRate()
        val toleranceFrames = (rate * toleranceMs) / 1_000L
        val elapsedSeconds = safeElapsedNs / NANOS_PER_SECOND
        val remNanos = safeElapsedNs % NANOS_PER_SECOND
        val elapsedFrames = elapsedSeconds * rate + (remNanos * rate) / NANOS_PER_SECOND
        val driftFrames = elapsedFrames / DRIFT_DIVISOR
        return elapsedFrames + driftFrames + toleranceFrames
    }

    private fun safeSampleRate(): Long =
        if (sampleRate > 0) sampleRate.toLong() else DEFAULT_SAMPLE_RATE_HZ

    private fun toUnsignedInt(frames: Long): Int = (frames and UNSIGNED_INT_MASK).toInt()

    private fun recordAnomaly(message: String) {
        if (loggedAnomalyCount < MAX_ANOMALY_LOGS_PER_TRACK) {
            loggedAnomalyCount++
            pendingAnomaly = message
        }
    }

    private companion object {
        const val UNSIGNED_INT_MASK = 0xFFFFFFFFL
        const val NO_PENDING_RESET = -1L
        const val NO_REBOUND = -1L
        const val NO_TIMESTAMP = -1L
        const val DEFAULT_SAMPLE_RATE_HZ = 48_000L
        const val INITIAL_TOLERANCE_MS = 100L
        const val MAX_INITIAL_HEAD_MS = 200L
        const val STEP_TOLERANCE_MS = 200L
        const val STAGED_REBOUND_JUMP_MS = 20L
        const val NEW_EPOCH_CONFIRM_MS = 200L
        const val NEW_EPOCH_CONFIRM_NS = NEW_EPOCH_CONFIRM_MS * 1_000_000L
        const val NEW_EPOCH_CONFIRM_FRAMES_MS = 100L
        const val MAX_TIMESTAMP_SKEW_MS = 2_000L
        const val NANOS_PER_SECOND = 1_000_000_000L
        const val DRIFT_DIVISOR = 200L // +0.5% clock drift margin
        const val MAX_ANOMALY_LOGS_PER_TRACK = 8
    }
}

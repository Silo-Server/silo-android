package org.siloserver.silo.common.player.audio

import android.content.Context
import android.media.AudioAttributes as PlatformAudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Build
import androidx.media3.common.C
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutput
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import org.siloserver.silo.common.diagnostics.SiloLog
import org.siloserver.silo.model.diagnostics.DiagnosticsLogCategory
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.abs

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
) : AudioOutputProvider {
    private val delegate = AudioTrackAudioOutputProvider.Builder(context).build()
    private var defaultCapabilitiesProvider: AudioTrackAudioOutputProvider? = null
    private val listeners = CopyOnWriteArraySet<AudioOutputProvider.Listener>()
    private val delegateListener = AudioOutputProvider.Listener {
        forceDefaultCapabilities = false
        notifyFormatSupportChanged()
    }
    @Volatile private var forceDefaultCapabilities = false
    private var delegateListenerRegistered = false
    private var lastRoutedDeviceId: Int? = null
    private var clock: Clock = Clock.DEFAULT

    private val capabilityChangeListener = object : AudioTrackAudioOutput.CapabilityChangeListener {
        override fun onRoutedDeviceChanged(routedDevice: AudioDeviceInfo) {
            val previousId = lastRoutedDeviceId
            lastRoutedDeviceId = routedDevice.id
            // Ignore the initial routing callback fired when a new track attaches; only
            // notify on an actual mid-playback route change to another audio device.
            if (previousId != null && previousId != routedDevice.id) {
                notifyFormatSupportChanged()
            }
        }

        override fun onRecoverableWriteError() {
            forceDefaultCapabilities = true
            notifyFormatSupportChanged()
        }
    }

    override fun getFormatSupport(
        formatConfig: AudioOutputProvider.FormatConfig,
    ): AudioOutputProvider.FormatSupport = activeProvider().getFormatSupport(formatConfig)

    override fun getOutputConfig(
        formatConfig: AudioOutputProvider.FormatConfig,
    ): AudioOutputProvider.OutputConfig = activeProvider().getOutputConfig(formatConfig)

    override fun getAudioOutput(outputConfig: AudioOutputProvider.OutputConfig): AudioOutput {
        if (!shouldWrap(outputConfig)) {
            return activeProvider().getAudioOutput(outputConfig)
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
        return AudioTrackAudioOutput(
            track,
            outputConfig,
            capabilityChangeListener,
            DEFAULT_MAX_PLAYBACK_SPEED,
            clock,
        )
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
        defaultCapabilitiesProvider?.setClock(clock)
    }

    override fun release() {
        listeners.clear()
        if (delegateListenerRegistered) {
            delegateListenerRegistered = false
            delegate.removeListener(delegateListener)
        }
        lastRoutedDeviceId = null
        delegate.release()
        defaultCapabilitiesProvider?.release()
        defaultCapabilitiesProvider = null
    }

    private fun activeProvider(): AudioTrackAudioOutputProvider {
        if (!forceDefaultCapabilities) {
            return delegate
        }
        return defaultCapabilitiesProvider ?: AudioTrackAudioOutputProvider.Builder(/* context= */ null)
            .build()
            .also {
                it.setClock(clock)
                defaultCapabilitiesProvider = it
            }
    }

    private fun notifyFormatSupportChanged() {
        listeners.forEach { it.onFormatSupportChanged() }
    }

    internal companion object {
        private const val DEFAULT_MAX_PLAYBACK_SPEED = 8f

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

@UnstableApi
private class DirectPassthroughAudioTrack(
    outputConfig: AudioOutputProvider.OutputConfig,
) : AudioTrack(
    DirectPassthroughAudioOutputProvider.audioTrackAttributes(outputConfig),
    Util.getAudioFormat(
        outputConfig.sampleRate,
        outputConfig.channelMask,
        outputConfig.encoding,
    ),
    outputConfig.bufferSize,
    MODE_STREAM,
    outputConfig.audioSessionId,
) {
    private val filterLock = Any()
    private val passThroughZeroWhilePlaying = Build.VERSION.SDK_INT <= 29
    private val encoding = outputConfig.encoding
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
 * Maintains `reportedFrames == unwrappedRaw + epochOffsetFrames` whenever no reset is pending:
 * - Tracks active play time via [onPlay]/[onPauseOrStop] so paused/rebuffering intervals never
 *   inflate the plausible forward advance bound.
 * - Absorbs stale initial counters (> activePlay + 100 ms, below Media3's 250 ms minimum
 *   passthrough buffer) and implausible forward spikes (> activeDelta + 200 ms) as baseline shifts.
 * - Holds the reported head on retrograde drops until either the pre-drop counter rebounds (no
 *   double-counting of transient zero glitches) or a new counter epoch advances monotonically.
 * - Preserves genuine 32-bit unsigned wraps once playback has progressed past `2^31` frames, and
 *   passes `0` through while playing on API <= 29 so Media3's 200 ms stall workaround stays live.
 * - Shifts [AudioTimestamp.framePosition] by `epochOffsetFrames`, enforces strict monotonicity so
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
    private var wrapCount: Long = 0L
    private var reportedFrames: Long = 0L
    private var epochOffsetFrames: Long = 0L
    private var pendingResetRaw: Long = NO_PENDING_RESET
    private var pendingResetPlayNs: Long = 0L
    private var lastReportedTimestampFrames: Long = NO_TIMESTAMP
    private var timestampsDisabled: Boolean = false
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
            val maxInitial = maxPlausibleFrames(playNs, toleranceMs = INITIAL_TOLERANCE_MS)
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

        val backward = lastRaw - raw
        val wrapDelta = (raw + WRAP_INCREMENT) - lastRaw
        if (reportedFrames >= HALF_WRAP_RANGE &&
            backward >= HALF_WRAP_RANGE &&
            wrapDelta <= maxPlausibleFrames(playNs - lastRawPlayNs, toleranceMs = STEP_TOLERANCE_MS)
        ) {
            wrapCount++
            reportedFrames += wrapDelta
            lastRaw = raw
            lastRawPlayNs = playNs
            return toUnsignedInt(reportedFrames)
        }

        pendingResetRaw = raw
        pendingResetPlayNs = playNs
        recordAnomaly("held retrograde drop lastRaw=$lastRaw raw=$raw reported=$reportedFrames")
        return zeroOrReported(raw, isPlaying)
    }

    fun filterTimestamp(rawFramePosition: Long): Long? {
        if (!hasBaseline ||
            pendingResetRaw != NO_PENDING_RESET ||
            timestampsDisabled ||
            rawFramePosition < 0L
        ) {
            return null
        }
        val adjusted = rawFramePosition + epochOffsetFrames
        if (adjusted < 0L) {
            return null
        }
        val maxSkewFrames = (safeSampleRate() * MAX_TIMESTAMP_SKEW_MS) / 1_000L
        val matches64Bit = abs(adjusted - reportedFrames) <= maxSkewFrames
        val matches32BitWrapped = wrapCount > 0L &&
            adjusted < WRAP_INCREMENT &&
            abs((adjusted + (wrapCount shl 32)) - reportedFrames) <= maxSkewFrames
        if (!matches64Bit && !matches32BitWrapped) {
            return null
        }
        if (lastReportedTimestampFrames != NO_TIMESTAMP && adjusted < lastReportedTimestampFrames) {
            val isGenuine32BitTimestampWrap = matches32BitWrapped &&
                (lastReportedTimestampFrames - adjusted) >= HALF_WRAP_RANGE
            if (!isGenuine32BitTimestampWrap) {
                return null
            }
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
        wrapCount = 0L
        reportedFrames = 0L
        epochOffsetFrames = 0L
        pendingResetRaw = NO_PENDING_RESET
        pendingResetPlayNs = 0L
        lastReportedTimestampFrames = NO_TIMESTAMP
        timestampsDisabled = false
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
            if (wrapCount > 0L) {
                // Avoid double-counting +2^32 inside Media3's AudioTimestampWrapper after a
                // post-wrap reset; getPlaybackHeadPosition() remains monotonic and accurate.
                timestampsDisabled = true
            }
            reportedFrames += advance
            lastRaw = raw
            lastRawPlayNs = playNs
            wrapCount = 0L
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
        val maxDelta = maxPlausibleFrames(playNs - lastRawPlayNs, toleranceMs = STEP_TOLERANCE_MS)
        if (delta <= maxDelta) {
            reportedFrames += delta
        } else {
            epochOffsetFrames = reportedFrames - unwrappedRaw(wrapCount, raw)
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

    private fun unwrappedRaw(wraps: Long, raw: Long): Long = (wraps shl 32) + raw

    private fun toUnsignedInt(frames: Long): Int = (frames and UNSIGNED_INT_MASK).toInt()

    private fun recordAnomaly(message: String) {
        if (loggedAnomalyCount < MAX_ANOMALY_LOGS_PER_TRACK) {
            loggedAnomalyCount++
            pendingAnomaly = message
        }
    }

    private companion object {
        const val UNSIGNED_INT_MASK = 0xFFFFFFFFL
        const val WRAP_INCREMENT = 1L shl 32
        const val HALF_WRAP_RANGE = 1L shl 31
        const val NO_PENDING_RESET = -1L
        const val NO_TIMESTAMP = -1L
        const val DEFAULT_SAMPLE_RATE_HZ = 48_000L
        const val INITIAL_TOLERANCE_MS = 100L
        const val STEP_TOLERANCE_MS = 200L
        const val MAX_TIMESTAMP_SKEW_MS = 2_000L
        const val NANOS_PER_SECOND = 1_000_000_000L
        const val DRIFT_DIVISOR = 200L // +0.5% clock drift margin
        const val MAX_ANOMALY_LOGS_PER_TRACK = 8
    }
}

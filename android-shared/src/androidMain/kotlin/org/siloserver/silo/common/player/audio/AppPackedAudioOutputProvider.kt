package org.siloserver.silo.common.player.audio

import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioOutputProvider.FormatConfig
import androidx.media3.exoplayer.audio.AudioOutputProvider.FormatSupport
import androidx.media3.exoplayer.audio.AudioOutputProvider.OutputConfig
import androidx.media3.exoplayer.audio.AudioTrackAudioOutput
import androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider
import org.siloserver.silo.common.player.audio.iec61937.BurstBuffer
import org.siloserver.silo.common.player.audio.iec61937.DtsPacker
import org.siloserver.silo.common.player.audio.iec61937.Iec61937Carrier
import org.siloserver.silo.common.player.audio.iec61937.Iec61937Exception
import org.siloserver.silo.common.player.audio.iec61937.Iec61937Packer
import org.siloserver.silo.common.player.audio.iec61937.TrueHdMatPacker
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The streams app-packed passthrough can carry, and how each is timed and
 * carried. Media3 keeps counting in the stream's own frames and sample rate;
 * only the AudioTrack underneath runs at the IEC 61937 carrier rate.
 */
@UnstableApi
internal object AppPackedStreams {
    enum class Kind { TRUEHD, DTS, DTS_HD }

    /**
     * The 48 kHz family only. The 44.1 kHz family (44.1, 88.2 and 176.4 kHz)
     * would need a 176.4 kHz carrier that has not been validated on any
     * device; film and TV soundtracks are 48 kHz-family in practice, and a
     * declined stream falls back to in-app decoding rather than failing.
     * The packers still frame 44.1 kHz streams byte for byte, so widening
     * this later is a routing change only.
     */
    private val TRUEHD_RATES = setOf(48_000, 96_000, 192_000)

    /**
     * DTS only at its core rates. A DTS-HD track can declare its extension's
     * 96 or 192 kHz while its frames count 48 kHz core samples; Media3's sink
     * times submitted frames at the declared rate, so that stream would drift
     * until the sink reports a discontinuity. Those tracks are decoded in the
     * app instead.
     */
    private val DTS_RATES = setOf(32_000, 48_000)

    /** The one 8-channel carrier rate used; see [TRUEHD_RATES]. */
    const val HIGH_BIT_RATE_CARRIER_HZ = 192_000

    /** DTS-HD repetition rates by core rate, limited to the 48 kHz family. */
    private val DTS_HD_RATES = mapOf(48_000 to DtsPacker.HD_RATES.getValue(48_000))

    /**
     * Only what the packers can frame and this build routes. DTS Express has
     * no core and DTS:X (UHD) is a different bitstream, so both stay with the
     * platform path.
     */
    fun kindOf(format: Format): Kind? = when (format.sampleMimeType) {
        MimeTypes.AUDIO_TRUEHD -> Kind.TRUEHD.takeIf { format.sampleRate in TRUEHD_RATES }
        MimeTypes.AUDIO_DTS -> Kind.DTS.takeIf { format.sampleRate in DTS_RATES }
        MimeTypes.AUDIO_DTS_HD -> Kind.DTS_HD.takeIf { format.sampleRate in DTS_RATES }
        else -> null
    }

    /**
     * The kind a stream of [mimeType] would be at a rate this build packs.
     * [kindOf] adds the rate check.
     */
    fun kindOfMimeType(mimeType: String?): Kind? = when (mimeType) {
        MimeTypes.AUDIO_TRUEHD -> Kind.TRUEHD
        MimeTypes.AUDIO_DTS -> Kind.DTS
        MimeTypes.AUDIO_DTS_HD -> Kind.DTS_HD
        else -> null
    }

    fun kindOf(encoding: Int): Kind? = when (encoding) {
        C.ENCODING_DOLBY_TRUEHD -> Kind.TRUEHD
        C.ENCODING_DTS -> Kind.DTS
        C.ENCODING_DTS_HD -> Kind.DTS_HD
        else -> null
    }

    fun newPacker(kind: Kind, timingSampleRate: Int): Iec61937Packer = when (kind) {
        Kind.TRUEHD -> TrueHdMatPacker()
        // A core-labelled track can contain extension bytes. Never upgrade
        // its carrier behind the route check for DTS-HD.
        Kind.DTS -> DtsPacker(streamSampleRate = timingSampleRate, hdRates = emptyMap())
        Kind.DTS_HD -> DtsPacker(streamSampleRate = timingSampleRate, hdRates = DTS_HD_RATES)
    }

    /** Buffer sizing only for DTS. The first frame selects the actual carrier. */
    fun initialCarrier(kind: Kind, timingSampleRate: Int): Iec61937Carrier = when {
        kind == Kind.TRUEHD || (kind == Kind.DTS_HD && timingSampleRate == 48_000) ->
            Iec61937Carrier.highBitRate(HIGH_BIT_RATE_CARRIER_HZ)
        else -> Iec61937Carrier.stereo(timingSampleRate)
    }

    fun channelMask(carrier: Iec61937Carrier): Int =
        if (carrier.channelCount == 8) AudioFormat.CHANNEL_OUT_7POINT1_SURROUND else AudioFormat.CHANNEL_OUT_STEREO

    fun carrierOf(channelMask: Int, sampleRate: Int): Iec61937Carrier =
        Iec61937Carrier(sampleRate, Integer.bitCount(channelMask))
}

/**
 * Plays TrueHD, DTS and DTS-HD by packing them into IEC 61937 bursts in the
 * app and writing the bursts to an `ENCODING_IEC61937` AudioTrack, so the
 * audio HAL passes them through untouched (silo-android#823). Every other
 * format goes to [delegate] unchanged. Unsupported DTS variants decode locally.
 *
 * Deliberately not gated on the platform's capability answer for the IEC
 * 61937 carrier: a Fire TV Cube (3rd gen) says no to eight channels at
 * 192 kHz and plays it. The user's opt-in is the evidence.
 *
 * If a device then refuses to open the track, that kind of stream is
 * reported unsupported from then on ([AppPackedFallback]) and the player is
 * told to choose again, so it decodes the stream in the app instead of
 * stopping with an error.
 */
@UnstableApi
internal class AppPackedAudioOutputProvider(
    private val delegate: AudioOutputProvider,
    /**
     * Whether [kind] may be packed: app packing is on and, when the route last
     * settled, HDMI owned it and, for DTS, the sink decoded DTS. The same verdict decides
     * what Silo advertises, so the output packs only what was claimed.
     */
    private val allows: (AppPackedStreams.Kind) -> Boolean,
    private val generateSessionId: () -> Int,
    /** Calls [onRefusalsCleared]. Without it the player is not told to choose again. */
    private val passthroughSwitch: AppPackedPassthroughSwitch? = null,
) : ForwardingAudioOutputProvider(delegate) {
    @Volatile private var clock: Clock = Clock.DEFAULT

    /** The sinks listening for format support changes, told when a kind falls back. */
    private val listeners = CopyOnWriteArrayList<AudioOutputProvider.Listener>()

    /** The playback thread's looper. Sinks add their listener there and expect calls on it. */
    @Volatile private var playbackLooper: Looper? = null
    private val onRefusalsCleared: () -> Unit = {
        val notify = Runnable { listeners.forEach { it.onFormatSupportChanged() } }
        val looper = playbackLooper
        if (looper == null || looper == Looper.myLooper()) notify.run() else Handler(looper).post(notify)
    }

    // Media3 copies OutputConfig when retrying with a smaller buffer or
    // assigning a session. The copies keep the same AudioAttributes instance.
    // Give each packed config a private copy so an equal platform config
    // can never be mistaken for ours, including after a route change.
    private class PackedSource(val attributes: WeakReference<AudioAttributes>, val format: Format)
    private val packedSources = mutableListOf<PackedSource>()

    // An unframeable source says nothing about the receiver. Keep this
    // decision local to the player and the format that failed.
    @Volatile private var unpackableFormat: Format? = null

    private fun packedCopy(config: FormatConfig): AudioAttributes = synchronized(packedSources) {
        packedSources.removeAll { it.attributes.get() == null }
        config.audioAttributes.buildUpon().build().also {
            packedSources.add(PackedSource(WeakReference(it), config.format))
        }
    }

    private fun packedKind(config: FormatConfig): AppPackedStreams.Kind? {
        if (config.enableTunneling || config.format == unpackableFormat) return null
        val kind = AppPackedStreams.kindOf(config.format) ?: return null
        return kind.takeIf { allows(it) && !AppPackedFallback.isDecodedInstead(it) }
    }

    override fun getFormatSupport(formatConfig: FormatConfig): FormatSupport {
        val platform = super.getFormatSupport(formatConfig)
        if (formatConfig.enableTunneling) return platform
        AppPackedStreams.kindOfMimeType(formatConfig.format.sampleMimeType) ?: return platform
        // Every eligible packed route accepts TrueHD. On that route a
        // declined codec or rate must decode locally even if the platform
        // claims direct support under a forced surround policy.
        if (!allows(AppPackedStreams.Kind.TRUEHD)) return platform
        return platform.withLevel(
            if (packedKind(formatConfig) != null) AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY
            else AudioOutputProvider.FORMAT_UNSUPPORTED,
        )
    }

    private fun FormatSupport.withLevel(level: Int): FormatSupport =
        buildUpon().setFormatSupportLevel(level).build()

    override fun addListener(listener: AudioOutputProvider.Listener) {
        playbackLooper = Looper.myLooper()
        if (listeners.isEmpty()) passthroughSwitch?.addRetryListener(onRefusalsCleared)
        listeners += listener
        super.addListener(listener)
    }

    override fun removeListener(listener: AudioOutputProvider.Listener) {
        listeners -= listener
        if (listeners.isEmpty()) passthroughSwitch?.removeRetryListener(onRefusalsCleared)
        super.removeListener(listener)
    }

    override fun release() {
        // The switch outlives every player.
        listeners.clear()
        passthroughSwitch?.removeRetryListener(onRefusalsCleared)
        super.release()
    }

    /**
     * Called on the playback thread when an IEC 61937 track for [kind] would
     * not open: decode [kind] from now on and have the player choose again.
     */
    private fun fallBackToDecoding(kind: AppPackedStreams.Kind, openedOn: Long) {
        if (allows(kind) && AppPackedFallback.decodeInstead(kind, openedOn)) {
            Log.w(
                APP_PACKED_PASSTHROUGH_LOG_TAG,
                "IEC 61937 track refused, decoding $kind until HDMI reconnects, the setting changes or Silo restarts",
            )
        }
        listeners.forEach { it.onFormatSupportChanged() }
    }

    override fun getOutputConfig(formatConfig: FormatConfig): OutputConfig {
        val kind = packedKind(formatConfig) ?: return super.getOutputConfig(formatConfig)
        val format = formatConfig.format
        val timingRate = format.sampleRate
        val carrier = AppPackedStreams.initialCarrier(kind, timingRate)
        val config = OutputConfig.Builder()
            .setEncoding(MimeTypes.getEncoding(format.sampleMimeType!!, format.codecs))
            .setSampleRate(timingRate)
            .setChannelMask(AppPackedStreams.channelMask(carrier))
            .setBufferSize(AppPackedAudioOutput.bufferSizeFor(carrier))
            .setAudioAttributes(packedCopy(formatConfig))
            .setAudioSessionId(formatConfig.audioSessionId)
            .setVirtualDeviceId(formatConfig.virtualDeviceId)
            .setIsTunneling(false)
            .setIsOffload(false)
            .setUsePlaybackParameters(false)
            .build()
        Log.i(
            APP_PACKED_PASSTHROUGH_LOG_TAG,
            "Packing ${format.sampleMimeType} ${format.channelCount}ch ${format.sampleRate}Hz " +
                "as IEC 61937, timed at ${timingRate}Hz, initial carrier $carrier",
        )
        return config
    }

    override fun getAudioOutput(config: OutputConfig): AudioOutput {
        val kind = AppPackedStreams.kindOf(config.encoding) ?: return super.getAudioOutput(config)
        val source = synchronized(packedSources) {
            packedSources.firstOrNull { it.attributes.get() === config.audioAttributes }
        } ?: return super.getAudioOutput(config)
        val openedOn = AppPackedFallback.generation
        if (!allows(kind)) {
            // The route changed after configuration. Ask the sink to reselect
            // without marking the receiver as having refused an IEC track.
            listeners.forEach { it.onFormatSupportChanged() }
            throw AudioOutputProvider.InitializationException()
        }
        // Already refused on this device: fail fast rather than open again
        // when the sink retries with a smaller buffer before it reselects.
        if (source.format == unpackableFormat || AppPackedFallback.isDecodedInstead(kind)) {
            throw AudioOutputProvider.InitializationException()
        }
        // Media3 reads the session before the first write. Allocate it
        // separately so a guessed DTS carrier can never trigger fallback.
        val outputConfig = if (kind != AppPackedStreams.Kind.TRUEHD && config.audioSessionId == C.AUDIO_SESSION_ID_UNSET) {
            val id = generateSessionId()
            if (id <= 0) {
                decodeFormat(source.format)
                throw AudioOutputProvider.InitializationException()
            }
            config.buildUpon().setAudioSessionId(id).build()
        } else config
        val packer = AppPackedStreams.newPacker(kind, config.sampleRate)
        return try {
            AppPackedAudioOutput(
                config = outputConfig,
                packer = packer,
                initialCarrier = AppPackedStreams.carrierOf(config.channelMask, carrierRateOf(config)),
                clock = clock,
                canOpen = { allows(kind) && openedOn == AppPackedFallback.generation },
                onOpenFailed = { fallBackToDecoding(kind, openedOn) },
                onUnpackable = { decodeFormat(source.format) },
            )
        } catch (e: AudioOutputProvider.InitializationException) {
            // Opened up front (no session id to keep) and refused.
            fallBackToDecoding(kind, openedOn)
            throw e
        }
    }

    private fun decodeFormat(format: Format) {
        unpackableFormat = format
        listeners.forEach { it.onFormatSupportChanged() }
    }

    override fun setClock(clock: Clock) {
        this.clock = clock
        super.setClock(clock)
    }

    private companion object {
        /** The carrier rate the config's channel mask implies for its timing rate. */
        fun carrierRateOf(config: OutputConfig): Int =
            if (Integer.bitCount(config.channelMask) == 8) {
                AppPackedStreams.HIGH_BIT_RATE_CARRIER_HZ
            } else {
                config.sampleRate
            }
    }
}

/**
 * An [AudioOutput] that packs each Media3 buffer into IEC 61937 bursts and
 * plays them through an `ENCODING_IEC61937` AudioTrack.
 *
 * The AudioTrack is wrapped in Media3's own [AudioTrackAudioOutput] configured
 * as 16-bit PCM at the carrier's rate and channel count, which is exactly what
 * an IEC 61937 stream is frame for frame. That keeps Media3's position
 * tracking, underrun and stall detection. Positions are real time, so they
 * need no conversion; only the sample rate reported back is the stream's,
 * because the sink counts written frames in the stream's samples.
 *
 * Must be used on the playback thread, like every [AudioOutput].
 */
@UnstableApi
internal class AppPackedAudioOutput(
    private val config: OutputConfig,
    private val packer: Iec61937Packer,
    initialCarrier: Iec61937Carrier,
    private val clock: Clock,
    /**
     * Opens the `ENCODING_IEC61937` AudioTrack from the carrier's PCM config, which already
     * holds its rate, channel mask, buffer size and session. A [DirectPassthroughAudioTrack]:
     * a seek releases the old output asynchronously and opens this one on the same session,
     * where a reused direct HDMI output can report the stale playback head #1132 filters.
     */
    private val audioTrackFactory: (OutputConfig, Iec61937Carrier, Int) -> AudioTrack = { innerConfig, _, _ ->
        DirectPassthroughAudioTrack(innerConfig, trackEncoding = AudioFormat.ENCODING_IEC61937)
    },
    // With an assigned session, the first write can be much later than configuration.
    private val canOpen: () -> Boolean = { true },
    /** Told once, on the playback thread, when the IEC 61937 track would not open. */
    private val onOpenFailed: () -> Unit = {},
    private val onUnpackable: () -> Unit = {},
) : AudioOutput {
    private var carrier: Iec61937Carrier = initialCarrier

    /**
     * The session the track opens under: the config's, or, after [switchCarrier],
     * the one the platform gave the track opened up front, which the sink has
     * already read back.
     */
    private var sessionId: Int = config.audioSessionId

    /**
     * Opened on the first write that has bursts, once the stream's first
     * frame has chosen the carrier, so a second direct HDMI output is never
     * opened while a first is still closing. Only TrueHD without a session
     * opens up front. Its carrier is known before the first write.
     */
    private var inner: AudioTrackAudioOutput? =
        if (config.audioSessionId == C.AUDIO_SESSION_ID_UNSET) buildInner(initialCarrier, config.audioSessionId) else null

    private val listeners = mutableListOf<AudioOutput.Listener>()
    private val logListener = UnderrunLogger()

    private val bursts = BurstBuffer(INITIAL_BURST_CAPACITY)
    private var scratch = ByteArray(0)
    private var pending: ByteBuffer = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder())

    /** The Media3 buffer whose bursts are in [pending], by identity. */
    private var packedInput: ByteBuffer? = null
    private var innerHasData = false
    private var innerWrittenBytes = 0L
    private var stopped = false
    private var consecutiveDrops = 0

    /** When the player was asked to switch to local decoding. */
    private var fallbackRequestedAtMs: Long? = null
    private var playing = false
    private var volume = 1f
    private var playerId: PlayerId? = null
    private var preferredDevice: AudioDeviceInfo? = null
    private var auxEffectId: Int? = null
    private var auxEffectSendLevel: Float? = null

    init {
        inner?.addListener(logListener)
    }

    override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
        if (!canOpen() || (fallbackRequestedAtMs != null && presentationTimeUs == C.TIME_END_OF_SOURCE)) {
            // handleBuffer checks isStalled after a partial write. During a
            // drain there is no such check, so discard the obsolete tail.
            if (presentationTimeUs != C.TIME_END_OF_SOURCE) return false
            pending.clear().limit(0)
            packedInput = null
            buffer.position(buffer.limit())
            return true
        }
        fallbackRequestedAtMs?.let { since ->
            if (clock.elapsedRealtime() - since >= FALLBACK_TIMEOUT_MS) {
                throw AudioOutput.WriteException(ERROR_OPEN_FAILED, /* isRecoverable= */ false)
            }
            return false
        }
        if (buffer !== packedInput) {
            check(!pending.hasRemaining()) { "New input before the previous bursts were written" }
            pack(buffer)
            if (fallbackRequestedAtMs != null) return false
            packedInput = buffer
        }
        writePending(presentationTimeUs)
        if (pending.hasRemaining()) return false
        buffer.position(buffer.limit())
        packedInput = null
        return true
    }

    private fun writePending(presentationTimeUs: Long) {
        if (!pending.hasRemaining()) return
        val track = inner ?: openInner() ?: return
        val before = pending.position()
        // The inner output is PCM, so one "access unit" per call.
        track.write(pending, 1, presentationTimeUs)
        val written = pending.position() - before
        innerWrittenBytes += written
        if (written > 0) innerHasData = true
    }

    private fun pack(buffer: ByteBuffer) {
        val length = buffer.remaining()
        if (scratch.size < length) scratch = ByteArray(length)
        buffer.duplicate().get(scratch, 0, length)
        bursts.clear()
        try {
            packer.packSample(scratch, 0, length, bursts)
            consecutiveDrops = 0
        } catch (e: Iec61937Exception) {
            bursts.clear()
            consecutiveDrops++
            Log.w(APP_PACKED_PASSTHROUGH_LOG_TAG, "Dropped a $length-byte sample (#$consecutiveDrops): ${e.message}")
            if (consecutiveDrops >= MAX_CONSECUTIVE_DROPS) {
                // A few stray substreams are common. A sustained run before
                // the first core needs a decoder, not another IEC track.
                if (config.encoding == C.ENCODING_DTS_HD && inner == null) {
                    fallbackRequestedAtMs = clock.elapsedRealtime()
                    onUnpackable()
                    return
                }
                throw AudioOutput.WriteException(ERROR_UNPACKABLE, /* isRecoverable= */ false)
            }
            // The sink counted the frame, so the carrier must still carry its
            // time: zeros are no burst, which receivers treat as a gap.
            bursts.writeZeros(packer.droppedFrameStuffing)
        }
        packer.carrier?.takeIf { it != carrier }?.let { next ->
            if (inner == null) carrier = next else switchCarrier(next)
        }
        stage(bursts)
    }

    private fun stage(bursts: BurstBuffer) {
        if (pending.capacity() < bursts.size) {
            pending = ByteBuffer.allocateDirect(bursts.size).order(ByteOrder.nativeOrder())
        }
        pending.clear()
        pending.put(bursts.bytes, 0, bursts.size)
        pending.flip()
    }

    private fun openInner(): AudioTrackAudioOutput? {
        if (fallbackRequestedAtMs != null) return null
        val opened = try {
            buildInner(carrier, sessionId)
        } catch (e: AudioOutputProvider.InitializationException) {
            fallbackRequestedAtMs = clock.elapsedRealtime()
            onOpenFailed()
            return null
        }
        opened.addListener(logListener)
        listeners.forEach(opened::addListener)
        playerId?.let(opened::setPlayerId)
        preferredDevice?.let(opened::setPreferredDevice)
        auxEffectId?.let(opened::attachAuxEffect)
        auxEffectSendLevel?.let(opened::setAuxEffectSendLevel)
        opened.setVolume(volume)
        if (playing) opened.play()
        inner = opened
        return opened
    }

    /**
     * Only for an output opened up front: before anything is written its
     * AudioTrack is swapped for one at the right rate, under the same session.
     * Once audio has played the timeline cannot be rebased here, so the sink
     * is asked to recreate the output, which starts again from the first frame.
     */
    private fun switchCarrier(next: Iec61937Carrier) {
        val old = checkNotNull(inner)
        if (innerHasData) {
            Log.w(APP_PACKED_PASSTHROUGH_LOG_TAG, "Carrier changed mid-stream from $carrier to $next")
            throw AudioOutput.WriteException(ERROR_CARRIER_CHANGED, /* isRecoverable= */ true)
        }
        Log.i(APP_PACKED_PASSTHROUGH_LOG_TAG, "Carrier $carrier -> $next before the first write")
        sessionId = old.audioSessionId
        listeners.forEach(old::removeListener)
        old.removeListener(logListener)
        old.release()
        inner = null
        carrier = next
    }

    private fun buildInner(carrier: Iec61937Carrier, sessionId: Int): AudioTrackAudioOutput {
        val innerConfig = config.buildUpon()
            .setEncoding(C.ENCODING_PCM_16BIT)
            .setSampleRate(carrier.sampleRate)
            .setChannelMask(AppPackedStreams.channelMask(carrier))
            .setBufferSize(bufferSizeFor(carrier))
            .setAudioSessionId(sessionId)
            .build()
        if (!canOpen()) throw AudioOutputProvider.InitializationException()
        if (AppPackedFallback.forceOpenFailure) {
            Log.w(APP_PACKED_PASSTHROUGH_LOG_TAG, "IEC 61937 AudioTrack for $carrier refused (forced over adb)")
            throw AudioOutputProvider.InitializationException()
        }
        val track = try {
            audioTrackFactory(innerConfig, carrier, sessionId)
        } catch (e: RuntimeException) {
            Log.w(APP_PACKED_PASSTHROUGH_LOG_TAG, "IEC 61937 AudioTrack for $carrier failed", e)
            throw AudioOutputProvider.InitializationException(e)
        }
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { track.release() }
            Log.w(APP_PACKED_PASSTHROUGH_LOG_TAG, "IEC 61937 AudioTrack for $carrier did not initialize")
            throw AudioOutputProvider.InitializationException()
        }
        Log.i(
            APP_PACKED_PASSTHROUGH_LOG_TAG,
            "IEC 61937 AudioTrack ${carrier.channelCount}ch ${carrier.sampleRate}Hz " +
                "buffer=${innerConfig.bufferSize}B session=${track.audioSessionId}",
        )
        return AudioTrackAudioOutput(
            track,
            innerConfig,
            /* capabilityChangeListener= */ null,
            /* maxPlaybackSpeed= */ 1f,
            clock,
        )
    }

    override fun play() {
        playing = true
        inner?.play()
    }

    override fun pause() {
        playing = false
        inner?.pause()
    }

    /** Seeks, track switches and reconfiguration land here: no burst may straddle them. */
    override fun flush() {
        packer.reset()
        pending.clear().limit(0)
        packedInput = null
        innerHasData = false
        innerWrittenBytes = 0
        stopped = false
        consecutiveDrops = 0
        inner?.flush()
    }

    override fun stop() {
        // The last completed bursts the packer held back, best effort: the
        // stream is ending, so a short tail is all that can be lost.
        bursts.clear()
        packer.drain(bursts)
        if (bursts.size > 0 && !pending.hasRemaining() && canOpen()) {
            stage(bursts)
            runCatching { writePending(C.TIME_END_OF_SOURCE) }
        }
        stopped = true
        inner?.stop()
    }

    override fun release() {
        val track = inner
        if (track != null) {
            track.removeListener(logListener)
            track.release()
        } else {
            // Nothing was opened, but the sink counts this release until told.
            listeners.toList().forEach { it.onReleased() }
        }
    }

    /** Forwarded as Media3 does for its own passthrough tracks; IEC 61937 outputs don't mix. */
    override fun setVolume(volume: Float) {
        this.volume = volume
        inner?.setVolume(volume)
    }

    override fun isOffloadedPlayback(): Boolean = false

    override fun getAudioSessionId(): Int = inner?.audioSessionId ?: sessionId

    /** The stream's rate: the sink converts its own frame counts with this. */
    override fun getSampleRate(): Int = config.sampleRate

    /** In bytes, which is how the sink reads it for an encoded stream. */
    override fun getBufferSizeInFrames(): Long =
        inner?.let { it.bufferSizeInFrames * carrier.frameSize } ?: bufferSizeFor(carrier).toLong()

    /**
     * Real time played. Once stopped and played out, the position steps past
     * the end: the sink counts every frame it handed over, including the tail
     * of a TrueHD stream too short to fill a last MAT frame, and would
     * otherwise wait for that tail forever. It clamps the position to what it
     * wrote, so overshooting is harmless.
     */
    override fun getPositionUs(): Long {
        val position = inner?.positionUs ?: 0L
        if (!stopped) return position
        val writtenUs = innerWrittenBytes / carrier.frameSize * 1_000_000L / carrier.sampleRate
        return if (position >= writtenUs - END_OF_STREAM_TOLERANCE_US) position + END_OF_STREAM_TAIL_US else position
    }

    override fun getPlaybackParameters(): PlaybackParameters = PlaybackParameters.DEFAULT

    // DefaultAudioSink flushes a stalled output after an incomplete write.
    // Once the verdict or [AppPackedFallback.generation] has moved on, nothing
    // else may trigger reselection, so discard the output instead of timing out.
    override fun isStalled(): Boolean = !canOpen() || inner?.isStalled == true

    override fun addListener(listener: AudioOutput.Listener) {
        listeners += listener
        inner?.addListener(listener)
    }

    override fun removeListener(listener: AudioOutput.Listener) {
        listeners -= listener
        inner?.removeListener(listener)
    }

    /** A bitstream plays at 1x; speed changes are decoded upstream ([PlaybackSpeedAudioPolicy]). */
    override fun setPlaybackParameters(playbackParams: PlaybackParameters) = Unit

    override fun setOffloadDelayPadding(delayInFrames: Int, paddingInFrames: Int) = Unit

    override fun setOffloadEndOfStream() = Unit

    override fun setPlayerId(playerId: PlayerId) {
        this.playerId = playerId
        inner?.setPlayerId(playerId)
    }

    override fun canReuseAudioOutput(
        currentConfig: OutputConfig,
        newFormat: FormatConfig,
        newConfig: OutputConfig,
    ): Boolean = false

    override fun attachAuxEffect(effectId: Int) {
        auxEffectId = effectId
        inner?.attachAuxEffect(effectId)
    }

    override fun setAuxEffectSendLevel(level: Float) {
        auxEffectSendLevel = level
        inner?.setAuxEffectSendLevel(level)
    }

    override fun setPreferredDevice(preferredDevice: AudioDeviceInfo?) {
        this.preferredDevice = preferredDevice
        inner?.setPreferredDevice(preferredDevice)
    }

    /** Underruns on a bitstream are audible dropouts on the receiver, so log each one. */
    private inner class UnderrunLogger : AudioOutput.Listener {
        private var count = 0

        override fun onUnderrun() {
            count++
            Log.w(APP_PACKED_PASSTHROUGH_LOG_TAG, "IEC 61937 AudioTrack underrun #$count on $carrier")
        }

        override fun onPositionAdvancing(playoutStartSystemTimeMs: Long) = Unit
        override fun onOffloadDataRequest() = Unit
        override fun onOffloadPresentationEnded() = Unit
        override fun onReleased() = Unit
    }

    companion object {
        /** Not an AudioTrack error code: the stream needs a different carrier. */
        const val ERROR_CARRIER_CHANGED = -61937

        /** Not an AudioTrack error code: no sample of the stream could be packed. */
        const val ERROR_UNPACKABLE = -61938

        /** Not an AudioTrack error code: the IEC 61937 AudioTrack would not open. */
        const val ERROR_OPEN_FAILED = -61939

        /** How long to wait for the player to switch to decoding before failing. */
        private const val FALLBACK_TIMEOUT_MS = 3_000L

        private const val MAX_CONSECUTIVE_DROPS = 32
        private const val END_OF_STREAM_TOLERANCE_US = 1_000L
        private const val END_OF_STREAM_TAIL_US = 100_000L

        private const val INITIAL_BURST_CAPACITY = 64 * 1024

        /**
         * About 200 ms of carrier: enough to ride out scheduling jitter on a
         * busy TV without a long start-up delay. Never below what the platform
         * asks for, when it answers at all (the Cube answers an error for its
         * eight-channel carrier and plays it anyway).
         */
        fun bufferSizeFor(carrier: Iec61937Carrier): Int {
            val target = carrier.bytesPerSecond / 5
            val platformMinimum = runCatching {
                AudioTrack.getMinBufferSize(
                    carrier.sampleRate,
                    AppPackedStreams.channelMask(carrier),
                    AudioFormat.ENCODING_IEC61937,
                )
            }.getOrDefault(0)
            val size = maxOf(target, platformMinimum)
            return size - size % carrier.frameSize
        }
    }
}

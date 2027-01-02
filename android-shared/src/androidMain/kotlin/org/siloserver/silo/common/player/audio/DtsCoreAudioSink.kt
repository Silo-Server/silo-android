package org.siloserver.silo.common.player.audio

import android.media.AudioTrack
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.extractor.DtsUtil
import java.nio.ByteBuffer

/**
 * While [coreOnly], sends a DTS-HD stream as standard DTS: [delegate] is
 * offered a DTS format and gets only the core of each frame, which every
 * DTS-HD Master Audio and High Resolution frame starts with. Media3 can open a
 * DTS output for a DTS-HD stream too, but writes the whole frames to it.
 *
 * A rare DTS-HD stream has no core at all. Its first frame fails as an output
 * error would, so the player falls back to decoding the stream.
 *
 * With [coreOnly] off, or no DTS output, nothing changes: the player decodes
 * the stream as before.
 */
@UnstableApi
internal class DtsCoreAudioSink(
    private val delegate: AudioSink,
    private val coreOnly: () -> Boolean,
) : ForwardingAudioSink(delegate) {
    private var strips = false
    private var received: Format? = null
    private var coreSeen = false

    /** The frame being written. The sink may take it over several calls, with the same buffer each time. */
    private var frame: ByteBuffer? = null
    private var core: ByteBuffer? = null

    override fun supportsFormat(format: Format): Boolean = delegate.supportsFormat(sentFormat(format))

    override fun getFormatSupport(format: Format): Int = delegate.getFormatSupport(sentFormat(format))

    override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport =
        delegate.getFormatOffloadSupport(sentFormat(format))

    override fun configure(config: AudioSink.AudioSinkConfig) {
        val sent = sentFormat(config.format)
        strips = coreOnly() && sent.sampleMimeType == MimeTypes.AUDIO_DTS
        received = config.format
        coreSeen = false
        forgetFrame()
        delegate.configure(
            if (sent === config.format) {
                config
            } else {
                AudioSink.AudioSinkConfig.Builder(sent)
                    .setPreferredBufferSizeOverride(config.preferredBufferSizeOverride)
                    .setOutputChannelMapping(config.outputChannelMapping)
                    .setTimeline(config.timeline)
                    .setMediaPeriodId(config.mediaPeriodId)
                    .build()
            },
        )
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        // Media3 hands over DTS one frame at a time.
        if (!strips) return delegate.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        if (frame !== buffer) {
            val found = coreOf(buffer)
            if (found == null && !coreSeen) throw noCore()
            coreSeen = true
            frame = buffer
            core = found
        }
        // One damaged frame among good ones is left out.
        val written = core?.let { delegate.handleBuffer(it, presentationTimeUs, encodedAccessUnitCount) } ?: true
        if (written) {
            buffer.position(buffer.limit())
            forgetFrame()
        }
        return written
    }

    override fun flush() {
        forgetFrame()
        delegate.flush()
    }

    override fun reset() {
        forgetFrame()
        delegate.reset()
    }

    private fun noCore() =
        AudioSink.WriteException(AudioTrack.ERROR_BAD_VALUE, checkNotNull(received), /* isRecoverable= */ false)

    private fun forgetFrame() {
        frame = null
        core = null
    }

    private fun sentFormat(format: Format): Format {
        if (format.sampleMimeType != MimeTypes.AUDIO_DTS_HD || !coreOnly()) return format
        return format.buildUpon()
            .setSampleMimeType(MimeTypes.AUDIO_DTS)
            .setChannelCount(minOf(format.channelCount, MAX_CORE_CHANNELS))
            .setSampleRate(coreSampleRate(format.sampleRate))
            .build()
    }

    private companion object {
        const val MAX_CORE_CHANNELS = 6
        const val HEADER_BYTES = 10

        /** The extension raises 44.1 or 48 kHz to a multiple; the core keeps the base rate. */
        fun coreSampleRate(rate: Int): Int = when (rate) {
            88_200, 176_400 -> 44_100
            96_000, 192_000 -> 48_000
            else -> rate
        }

        fun coreOf(frame: ByteBuffer): ByteBuffer? {
            if (frame.remaining() < HEADER_BYTES) return null
            val header = ByteArray(HEADER_BYTES).also { frame.duplicate().get(it) }
            val syncWord = ByteBuffer.wrap(header).getInt()
            if (DtsUtil.getFrameType(syncWord) != DtsUtil.FRAME_TYPE_CORE) return null
            val size = minOf(DtsUtil.getDtsFrameSize(header), frame.remaining())
            return frame.duplicate().order(frame.order()).apply { limit(position() + size) }
        }
    }
}

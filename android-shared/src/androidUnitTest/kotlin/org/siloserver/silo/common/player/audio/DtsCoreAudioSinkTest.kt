package org.siloserver.silo.common.player.audio

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.audio.AudioSink
import org.siloserver.silo.common.player.audio.iec61937.ReferenceVectors
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DtsCoreAudioSinkTest {
    private val dtsHd = Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_DTS_HD).setChannelCount(8).setSampleRate(96_000).build()

    private val configured = mutableListOf<Format>()
    private val written = ByteArrayOutputStream()

    /** How many times the output turns a frame away before it takes it. */
    private var refusals = 0
    private val output = Proxy.newProxyInstance(
        AudioSink::class.java.classLoader,
        arrayOf(AudioSink::class.java),
    ) { _, method, args ->
        when (method.name) {
            "getFormatSupport" ->
                if ((args[0] as Format).sampleMimeType == MimeTypes.AUDIO_DTS) AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
                else AudioSink.SINK_FORMAT_UNSUPPORTED
            "configure" -> configured += (args[0] as AudioSink.AudioSinkConfig).format
            "handleBuffer" -> if (refusals > 0) {
                refusals--
                false
            } else {
                val frame = args[0] as ByteBuffer
                written.write(ByteArray(frame.remaining()).also(frame::get))
                true
            }
            else -> null
        }
    } as AudioSink

    @Test
    fun sendsDtsHdAsTheCoreOfEachFrame() {
        val sink = DtsCoreAudioSink(output) { true }
        assertEquals(AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY, sink.getFormatSupport(dtsHd))
        sink.configure(AudioSink.AudioSinkConfig.Builder(dtsHd).build())
        with(configured.single()) {
            assertEquals(listOf<Any?>(MimeTypes.AUDIO_DTS, 6, 48_000), listOf(sampleMimeType, channelCount, sampleRate))
        }

        // The renderer offers a frame again, unchanged, until the output takes it.
        refusals = 1
        for (frame in frames(ReferenceVectors.read("dtshd_48k.dts"))) {
            while (!sink.handleBuffer(frame, 0L, 1)) assertTrue(frame.hasRemaining())
            assertFalse(frame.hasRemaining())
        }
        ReferenceVectors.assertBytesEqual(ReferenceVectors.read("dts_48k.dts"), written.toByteArray())
    }

    @Test
    fun aFlushedFrameIsNotMixedUpWithTheNextOneInTheSameBuffer() {
        val sink = DtsCoreAudioSink(output) { true }
        sink.configure(AudioSink.AudioSinkConfig.Builder(dtsHd).build())
        val (first, second) = frames(ReferenceVectors.read("dtshd_48k.dts"))
        val reused = ByteBuffer.allocate(maxOf(first.remaining(), second.remaining()))
        reused.put(first).flip()
        refusals = 1
        assertFalse(sink.handleBuffer(reused, 0L, 1))
        sink.flush()
        reused.clear()
        reused.put(second.duplicate()).flip()
        assertTrue(sink.handleBuffer(reused, 0L, 1))
        ReferenceVectors.assertBytesEqual(second.array().copyOf(extensionStart(second)), written.toByteArray())
    }

    @Test
    fun aStreamWithoutCoresIsDecodedInstead() {
        val sink = PassthroughSuppressingAudioSink(DtsCoreAudioSink(output) { true })
        PassthroughSuppressionRegistry.beginAttempt("coreless")
        assertEquals(AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY, sink.getFormatSupport(dtsHd))
        sink.configure(AudioSink.AudioSinkConfig.Builder(dtsHd).build())
        val failure = assertFailsWith<AudioSink.WriteException> {
            sink.handleBuffer(withoutCore(frames(ReferenceVectors.read("dtshd_48k.dts")).first()), 0L, 1)
        }
        assertEquals(dtsHd, failure.format)
        assertEquals(0, written.size())

        // What the player does with that failure: the renderer then has to decode.
        assertTrue(PassthroughSuppressionRegistry.suppressForSinglePcmRetry(MimeTypes.AUDIO_DTS_HD, dtsHd.channelCount))
        assertEquals(AudioSink.SINK_FORMAT_UNSUPPORTED, sink.getFormatSupport(dtsHd))
        PassthroughSuppressionRegistry.beginAttempt("done")
    }

    @Test
    fun oneFrameWithoutACoreIsLeftOutOfAStreamThatHasThem() {
        val sink = DtsCoreAudioSink(output) { true }
        sink.configure(AudioSink.AudioSinkConfig.Builder(dtsHd).build())
        val frame = frames(ReferenceVectors.read("dtshd_48k.dts")).first()
        assertTrue(sink.handleBuffer(frame.duplicate(), 0L, 1))
        val before = written.size()
        assertTrue(sink.handleBuffer(withoutCore(frame), 0L, 1))
        assertEquals(before, written.size())
    }

    @Test
    fun leavesEverythingAloneWhenOff() {
        val sink = DtsCoreAudioSink(output) { false }
        assertEquals(AudioSink.SINK_FORMAT_UNSUPPORTED, sink.getFormatSupport(dtsHd))
        sink.configure(AudioSink.AudioSinkConfig.Builder(dtsHd).build())
        assertEquals(dtsHd, configured.single())
        val stream = ReferenceVectors.read("dtshd_48k.dts")
        frames(stream).forEach { sink.handleBuffer(it, 0L, 1) }
        ReferenceVectors.assertBytesEqual(stream, written.toByteArray())
    }

    /** What follows the core: a frame that starts with the DTS-HD extension sync word. */
    private fun withoutCore(frame: ByteBuffer): ByteBuffer =
        ByteBuffer.wrap(frame.array().copyOfRange(extensionStart(frame), frame.limit()))

    private fun extensionStart(frame: ByteBuffer): Int =
        (0..frame.limit() - 4).first { frame.getInt(it) == 0x64582025 }

    /** Splits a big-endian DTS stream at each core sync word. */
    private fun frames(stream: ByteArray): List<ByteBuffer> {
        val starts = (0..stream.size - 4).filter { ByteBuffer.wrap(stream, it, 4).getInt() == 0x7FFE8001 }
        return starts.mapIndexed { i, start ->
            ByteBuffer.wrap(stream.copyOfRange(start, starts.getOrElse(i + 1) { stream.size }))
        }
    }
}

package org.siloserver.silo.common.player

import androidx.media3.common.MimeTypes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.siloserver.silo.model.playback.AudioPassthroughCapabilities
import org.siloserver.silo.model.playback.AudioPassthroughEntry

class PlaybackCapabilityDetectorAudioSupportTest {

    private fun decoder(mime: String, codec: String, maxChannels: Int?, name: String = "c2.test") =
        PlatformAudioDecodeCapability(mime, codec, name, maxChannels)

    private val sixChannelEac3 = listOf(decoder(MimeTypes.AUDIO_E_AC3, "eac3", 6))
    private val stereoOnlyEac3 = listOf(decoder(MimeTypes.AUDIO_E_AC3, "eac3", 2))

    /**
     * The live failure: four ERROR_CODE_DECODING_FAILED on Pixel 7 Pro and
     * Pixel 10 Pro XL, every one a six-channel track, because the codec list
     * claimed E-AC3 was decodable without ever asking how many channels the
     * decoder took.
     *
     * EXTENSION_RENDERER_MODE_ON puts the platform renderer first, but order is
     * only the tie-break: the track selector takes whichever renderer reports
     * the greatest format support. MediaCodecAudioRenderer answers
     * FORMAT_EXCEEDS_CAPABILITIES for a channel count its decoder will not
     * take, and FfmpegAudioRenderer answers FORMAT_HANDLED — so FFmpeg wins
     * this one and the track really does play.
     */
    @Test
    fun `six channel E-AC3 on a stereo-only decoder is refused unless FFmpeg takes it`() {
        assertFalse(
            canDecodeAudio(MimeTypes.AUDIO_E_AC3, 6, stereoOnlyEac3, ffmpegAvailable = false),
        )
        assertTrue(
            canDecodeAudio(MimeTypes.AUDIO_E_AC3, 2, stereoOnlyEac3, ffmpegAvailable = false),
        )
        assertTrue(
            canDecodeAudio(MimeTypes.AUDIO_E_AC3, 6, stereoOnlyEac3, ffmpegAvailable = true),
        )
    }

    /**
     * Media3 1.11.0 still soft-matches JOC onto a plain E-AC3 decoder
     * (`MediaCodecUtil.getAlternativeCodecMimeType`) everywhere except on
     * Google-manufactured devices, so the preflight must agree with it.
     */
    @Test
    fun `JOC is accepted by a plain E-AC3 decoder only where Media3 soft-matches`() {
        assertTrue(
            platformCanDecodeAudio(
                MimeTypes.AUDIO_E_AC3_JOC,
                6,
                sixChannelEac3,
                jocFallsBackToEac3 = true,
            ),
        )
        assertFalse(
            platformCanDecodeAudio(
                MimeTypes.AUDIO_E_AC3_JOC,
                6,
                stereoOnlyEac3,
                jocFallsBackToEac3 = true,
            ),
            "the borrowed decoder's channel limit still applies",
        )
        assertFalse(
            platformCanDecodeAudio(
                MimeTypes.AUDIO_E_AC3_JOC,
                6,
                sixChannelEac3,
                jocFallsBackToEac3 = false,
            ),
            "Google devices do not soft-match",
        )
    }

    /**
     * A WAV audiobook's track is `pcm_s16le` on the server (ffmpeg's name), and
     * the audio-only planner direct-plays it only when the client lists that
     * exact name. The platform raw decoder is what Media3 plays PCM through.
     */
    @Test
    fun `the raw PCM decoder advertises the PCM codecs Media3 plays from WAV`() {
        val raw = platformAudioCodecNames(MimeTypes.AUDIO_RAW)
        assertTrue("pcm_s16le" in raw, "raw PCM names: $raw")
        assertEquals(listOf("aac"), platformAudioCodecNames(MimeTypes.AUDIO_AAC))
        assertEquals(emptyList(), platformAudioCodecNames("audio/x-unknown"))
    }
}

/**
 * The sink carrying a codec says nothing about it carrying that many channels
 * of it. maxChannels is a maximum across ALL codecs, so a receiver taking
 * 8-channel TrueHD but only 6-channel E-AC-3 reports 8 — and would wave through
 * an 8-channel E-AC-3 track its own entry excludes.
 */
class SinkPassthroughLayoutTest {

    private val receiver = AudioPassthroughCapabilities(
        passthroughCodecs = listOf("truehd", "eac3"),
        maxChannels = 8,
        entries = listOf(
            AudioPassthroughEntry("truehd", channelCounts = listOf(2, 6, 8)),
            AudioPassthroughEntry("eac3", channelCounts = listOf(2, 6)),
        ),
    )

    /**
     * Entries record what was PROBED, not everything the sink accepts — only
     * 2/6/8 are ever tried, so an unprobed layout is judged by this codec's
     * own ceiling, never by the aggregate another codec earned.
     */
    @Test
    fun `a layout above the codec's own entry is refused even under the aggregate maximum`() {
        assertFalse(
            sinkCanPassthrough("eac3", 8, receiver),
            "8 <= maxChannels of 8, but this receiver's E-AC-3 entry stops at 6",
        )
        assertFalse(
            sinkCanPassthrough("eac3", 7, receiver),
            "7 would only pass by borrowing another codec's limit",
        )
        assertTrue(
            sinkCanPassthrough("eac3", 5, receiver),
            "5 channels is never probed and sits under the 6 this codec proved",
        )
        assertTrue(sinkCanPassthrough("truehd", 8, receiver))
    }

    /**
     * Pre-API-29 routes cannot be probed per format. Refusing everything there
     * would be worse than the imprecision, so the aggregate still decides.
     */
    @Test
    fun `without entries the aggregate maximum decides`() {
        val old = AudioPassthroughCapabilities(
            passthroughCodecs = listOf("eac3"),
            maxChannels = 6,
            entries = emptyList(),
        )
        assertTrue(sinkCanPassthrough("eac3", 6, old))
        assertFalse(sinkCanPassthrough("eac3", 8, old))
    }
}

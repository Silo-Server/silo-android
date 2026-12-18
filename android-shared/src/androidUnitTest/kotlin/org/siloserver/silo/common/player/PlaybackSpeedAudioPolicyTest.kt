package org.siloserver.silo.common.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackSpeedAudioPolicyTest {
    private val eac3 = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_E_AC3).build()
    private val pcm = Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_RAW)
        .setPcmEncoding(C.ENCODING_PCM_16BIT)
        .build()
    private val decodable: (Format) -> Boolean = { true }
    private val undecodable: (Format) -> Boolean = { false }

    @Test
    fun `only a speed other than 1x needs decoded audio`() {
        assertFalse(PlaybackSpeedAudioPolicy.needsDecodedAudio(1.0))
        assertTrue(PlaybackSpeedAudioPolicy.needsDecodedAudio(1.5))
        assertTrue(PlaybackSpeedAudioPolicy.needsDecodedAudio(0.75))
        assertFalse(PlaybackSpeedAudioPolicy.needsDecodedAudio(Double.NaN))
    }

    @Test
    fun `the sink decodes a bitstream only while speed needs it and a decoder exists`() {
        assertTrue(PlaybackSpeedAudioPolicy.shouldDecode(eac3, decodedAudioNeeded = true, decodable))
        assertFalse(PlaybackSpeedAudioPolicy.shouldDecode(eac3, decodedAudioNeeded = false, decodable))
        // No local decoder: passing it through at 1x beats losing the track.
        assertFalse(PlaybackSpeedAudioPolicy.shouldDecode(eac3, decodedAudioNeeded = true, undecodable))
        // PCM is already decoded; refusing it would leave nothing to play.
        assertFalse(PlaybackSpeedAudioPolicy.shouldDecode(pcm, decodedAudioNeeded = true, decodable))
    }

    @Test
    fun `an untunneled bitstream needs a remount`() {
        assertTrue(
            PlaybackSpeedAudioPolicy.needsRemount(
                AudioOutput(AudioOutputPath.Passthrough, tunneled = false),
                eac3,
                decodable,
            ),
        )
    }

    @Test
    fun `tunneled, decoded, undecodable, or unknown output needs no remount`() {
        // Turning tunneling off already resets the audio renderer.
        assertFalse(
            PlaybackSpeedAudioPolicy.needsRemount(
                AudioOutput(AudioOutputPath.Passthrough, tunneled = true),
                eac3,
                decodable,
            ),
        )
        assertFalse(
            PlaybackSpeedAudioPolicy.needsRemount(AudioOutput(AudioOutputPath.Pcm, tunneled = false), pcm, decodable),
        )
        assertFalse(
            PlaybackSpeedAudioPolicy.needsRemount(
                AudioOutput(AudioOutputPath.Passthrough, tunneled = false),
                eac3,
                undecodable,
            ),
        )
        assertFalse(PlaybackSpeedAudioPolicy.needsRemount(null, eac3, decodable))
    }
}

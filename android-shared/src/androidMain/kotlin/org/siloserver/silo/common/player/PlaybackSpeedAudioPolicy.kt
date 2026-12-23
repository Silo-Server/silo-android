package org.siloserver.silo.common.player

import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import kotlin.math.abs

/**
 * What the audio path needs for a playback speed other than 1x to take effect.
 *
 * Media3 changes speed only on decoded, untunneled PCM. Its DefaultAudioSink
 * holds a bitstream (HDMI passthrough, offload) and tunneled audio at 1x, and
 * because the audio renderer is the playback clock the video falls back to 1x
 * with it. A TV that sends Dolby to a receiver, or one that tunnels, therefore
 * ignored every speed change (silo-android#1089).
 *
 * So while the viewer picks another speed, the sink refuses a bitstream it can
 * decode locally and the TV presets turn tunneling off; at 1x both return.
 * Audio no local decoder can handle stays a bitstream at 1x, as before.
 */
object PlaybackSpeedAudioPolicy {
    /** Whether playing at [speed] needs decoded, untunneled audio. */
    fun needsDecodedAudio(speed: Double): Boolean =
        speed.isFinite() && abs(speed - 1.0) > SPEED_TOLERANCE

    /** Whether the sink should refuse [format] as a bitstream so the renderer decodes it. */
    fun shouldDecode(
        format: Format,
        decodedAudioNeeded: Boolean,
        canDecodeLocally: (Format) -> Boolean,
    ): Boolean = decodedAudioNeeded && isBitstream(format) && canDecodeLocally(format)

    /**
     * Whether the mounted stream must mount again before decoded audio takes
     * over. Turning tunneling off makes Media3 reset the audio renderer, which
     * then asks the sink again; an untunneled bitstream gets no such reset, so
     * its renderer keeps passing [inputFormat] through until the next mount.
     */
    fun needsRemount(
        output: AudioOutput?,
        inputFormat: Format?,
        canDecodeLocally: (Format) -> Boolean,
    ): Boolean {
        if (output == null || output.path == AudioOutputPath.Pcm || output.tunneled) return false
        val format = inputFormat ?: return false
        return isBitstream(format) && canDecodeLocally(format)
    }

    @OptIn(UnstableApi::class)
    private fun isBitstream(format: Format): Boolean {
        val mime = format.sampleMimeType ?: return false
        return MimeTypes.isAudio(mime) && mime != MimeTypes.AUDIO_RAW
    }

    private const val SPEED_TOLERANCE = 0.001
}

@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package org.siloserver.silo.common.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.extractor.TrackOutput
import java.nio.ByteBuffer

/**
 * Without DefaultDuration, Media3 timestamps every sample in a Matroska lace
 * at the block time. The audio clock then jumps backwards on each ALAC packet
 * and the video renderer drops frames trying to catch up. Space duplicates by
 * the ALAC frame length. A new block timestamp always takes precedence.
 */
internal class MatroskaAlacTrackOutput(private val output: TrackOutput) : TrackOutput by output {
    private var frameLength = 0
    private var sampleRate = 0
    private var blockTimeUs = C.TIME_UNSET
    private var laceIndex = 0

    override fun format(format: Format) {
        reset()
        frameLength = format.alacFrameLength()
        sampleRate = format.sampleRate
        output.format(format)
    }

    fun reset() {
        blockTimeUs = C.TIME_UNSET
        laceIndex = 0
    }

    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        var presentationTimeUs = timeUs
        if (frameLength > 0 && timeUs != C.TIME_UNSET) {
            if (timeUs != blockTimeUs) {
                blockTimeUs = timeUs
                laceIndex = 0
            } else if (laceIndex < 255) {
                // Matroska stores the lace count minus one in a single byte.
                laceIndex++
                presentationTimeUs += laceIndex * frameLength.toLong() * C.MICROS_PER_SECOND / sampleRate
            }
        }
        output.sampleMetadata(presentationTimeUs, flags, size, offset, cryptoData)
    }

    private fun Format.alacFrameLength(): Int {
        if (sampleMimeType != MimeTypes.AUDIO_ALAC || containerMimeType != MimeTypes.VIDEO_MATROSKA || sampleRate <= 0) return 0
        val config = initializationData.singleOrNull()?.let { ByteBuffer.wrap(it) } ?: return 0
        // ALACSpecificConfig is either bare or preceded by an 'alac' full box header.
        val start = when {
            config.limit() == 24 -> 0
            config.limit() >= 36 && config.getInt(4) == 0x616c6163 -> 12
            else -> return 0
        }
        if (config.getInt(start + 20) != sampleRate) return 0
        return config.getInt(start).takeIf { it in 1..65536 } ?: 0
    }
}

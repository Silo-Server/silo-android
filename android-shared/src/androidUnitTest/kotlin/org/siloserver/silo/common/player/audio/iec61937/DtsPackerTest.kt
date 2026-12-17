package org.siloserver.silo.common.player.audio.iec61937

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The packer's bursts must match FFmpeg's IEC 61937 muxer byte for byte:
 * `ffmpeg -i <name>.dts -c:a copy -f spdif <name>.spdif` for a core-only
 * stream, plus `-dtshd_rate 768000` (48 kHz) or `705600` (44.1 kHz) for one
 * with an extension substream. `scripts/iec61937/make-test-vectors.sh` makes
 * every vector.
 */
class DtsPackerTest {
    @Test
    fun coreMatchesFfmpegAt48kHz() {
        assertMatchesFfmpeg("dts_48k", "dts_48k", 48_000, Iec61937Carrier(48_000, 2))
    }

    /** 44.1 kHz DTS keeps a 44.1 kHz carrier; framing it at 48 kHz breaks it on receivers. */
    @Test
    fun coreMatchesFfmpegAt44kHz() {
        assertMatchesFfmpeg("dts_44k1", "dts_44k1", 44_100, Iec61937Carrier(44_100, 2))
    }

    /** Frames that fill the repetition period exactly go without a preamble. */
    @Test
    fun coreThatFillsTheBurstMatchesFfmpeg() {
        assertMatchesFfmpeg("dts_44k1_full", "dts_44k1_full", 44_100, Iec61937Carrier(44_100, 2))
    }

    @Test
    fun littleEndianCoreFramesAsTheBigEndianStreamDoes() {
        assertMatchesFfmpeg("dts_48k_le", "dts_48k", 48_000, Iec61937Carrier(48_000, 2))
    }

    /** Without type IV, the extension substream is dropped and the core sent as type I. */
    @Test
    fun coreOnlyModeDropsTheExtensionAsFfmpegDoes() {
        assertMatchesFfmpeg("dtshd_48k", "dts_48k", 48_000, Iec61937Carrier(48_000, 2), hdRates = emptyMap())
    }

    @Test
    fun dtsHdMatchesFfmpegTypeIvAt48kHz() {
        assertMatchesFfmpeg("dtshd_48k", "dtshd_48k", 48_000, Iec61937Carrier(192_000, 8))
    }

    @Test
    fun dtsHdMatchesFfmpegTypeIvAt44kHz() {
        assertMatchesFfmpeg("dtshd_44k1", "dtshd_44k1", 44_100, Iec61937Carrier(176_400, 8))
    }

    /** A frame too big for its burst strips the stream to its core, as FFmpeg does. */
    @Test
    fun dtsHdOverflowFallsBackToTheCoreAsFfmpegDoes() {
        val packer = assertMatchesFfmpeg(
            "dtshd_48k_overflow",
            "dtshd_48k_overflow",
            48_000,
            Iec61937Carrier(192_000, 8),
        )
        assertTrue(packer.hdFramesStripped > 0)
    }

    private fun assertMatchesFfmpeg(
        input: String,
        reference: String,
        sampleRate: Int,
        carrier: Iec61937Carrier,
        hdRates: Map<Int, Int> = DtsPacker.HD_RATES,
    ): DtsPacker {
        val stream = ReferenceVectors.read("$input.dts")
        val packer = DtsPacker(streamSampleRate = sampleRate, hdRates = hdRates)
        val out = BurstBuffer()
        forEachFrame(stream) { offset, length -> packer.packSample(stream, offset, length, out) }
        ReferenceVectors.assertBytesEqual(ReferenceVectors.read("$reference.spdif"), out.toByteArray())
        assertEquals(carrier, packer.carrier)
        return packer
    }

    /**
     * One DTS frame per sample, as Media3's extractors deliver them: the core,
     * then any extension substream, for 16-bit big- or little-endian streams.
     */
    private fun forEachFrame(stream: ByteArray, block: (Int, Int) -> Unit) {
        var position = 0
        while (position < stream.size) {
            val littleEndian = stream.be32(position) == 0xFE7F0180.toInt()
            val header = if (littleEndian) {
                ByteArray(8) { stream[position + (it xor 1)] }
            } else {
                stream.copyOfRange(position, position + 8)
            }
            var length = ((header.be24(5) shr 4) and 0x3FFF) + 1
            if (littleEndian) length += length and 1
            if (!littleEndian && position + length + 12 <= stream.size &&
                stream.be32(position + length) == 0x64582025
            ) {
                // Extension substream header: user bits (8), index (2), header
                // size type (1) = 1, header size (12), then a 20-bit FSIZE.
                val bits = ((stream.be32(position + length + 4).toLong() and 0xFFFFFFFFL) shl 16) or
                    stream.be16(position + length + 8).toLong()
                length += ((bits shr 5) and 0xFFFFF).toInt() + 1
            }
            block(position, length)
            position += length
        }
    }
}

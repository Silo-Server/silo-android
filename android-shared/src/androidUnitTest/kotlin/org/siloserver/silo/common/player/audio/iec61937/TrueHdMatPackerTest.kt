package org.siloserver.silo.common.player.audio.iec61937

import org.junit.Test
import kotlin.test.assertEquals

/**
 * The packer's bursts must match FFmpeg's IEC 61937 muxer byte for byte. The
 * references are `ffmpeg -i <name>.thd -c:a copy -f spdif <name>.spdif` from
 * FFmpeg trunk; `scripts/iec61937/make-test-vectors.sh` makes every vector.
 */
class TrueHdMatPackerTest {
    @Test
    fun matchesFfmpegAt48kHz() = assertMatchesFfmpeg("truehd_48k", Iec61937Carrier(192_000, 8))

    @Test
    fun matchesFfmpegAt96kHz() = assertMatchesFfmpeg("truehd_96k", Iec61937Carrier(192_000, 8))

    @Test
    fun matchesFfmpegAt44kHzOnA176kHzCarrier() = assertMatchesFfmpeg("truehd_44k1", Iec61937Carrier(176_400, 8))

    /** Sixty-four access units cut out: the output-timing discontinuity padding path. */
    @Test
    fun matchesFfmpegAcrossATimingDiscontinuity() =
        assertMatchesFfmpeg("truehd_48k_cut", Iec61937Carrier(192_000, 8))

    /** A seek flushes the packer; the stream after it must frame as if it were new. */
    @Test
    fun resetStartsTheStreamOver() {
        val input = ReferenceVectors.read("truehd_48k.thd")
        val packer = TrueHdMatPacker()
        packer.packSample(input, 0, input.size / 2, BurstBuffer())
        packer.reset()
        val out = BurstBuffer()
        packInMedia3Samples(packer, input, out)
        ReferenceVectors.assertBytesEqual(ReferenceVectors.read("truehd_48k.spdif"), out.toByteArray())
    }

    /**
     * After a seek Media3 can hand over access units before the next major
     * sync. They are skipped but keep their nominal 2560 bytes each, so the
     * carrier keeps the time the sink counted for them.
     */
    @Test
    fun unitsBeforeTheFirstMajorSyncKeepTheirSpace() {
        val input = ReferenceVectors.read("truehd_48k.thd")
        val skipped = 3
        var start = 0
        repeat(16 - skipped) { start += (input.be16(start) and 0x0FFF) * 2 }
        var sync = start
        repeat(skipped) { sync += (input.be16(sync) and 0x0FFF) * 2 }
        val packer = TrueHdMatPacker()
        val out = BurstBuffer()
        packInMedia3Samples(packer, input.copyOfRange(start, input.size), out)
        // After the preamble, the skipped units' space, which as in FFmpeg's
        // padding includes the MAT start code.
        val syncAt = Iec61937.BURST_HEADER_SIZE + skipped * 2560
        val bursts = out.toByteArray()
        for (i in 0 until 16 step 2) {
            assertEquals(input[sync + i], bursts[syncAt + i + 1])
            assertEquals(input[sync + i + 1], bursts[syncAt + i])
        }
    }

    private fun assertMatchesFfmpeg(name: String, carrier: Iec61937Carrier) {
        val packer = TrueHdMatPacker()
        val out = BurstBuffer()
        packInMedia3Samples(packer, ReferenceVectors.read("$name.thd"), out)
        ReferenceVectors.assertBytesEqual(ReferenceVectors.read("$name.spdif"), out.toByteArray())
        assertEquals(carrier, packer.carrier)
    }

    /** As Media3 delivers TrueHD: sixteen access units per sample. */
    private fun packInMedia3Samples(packer: TrueHdMatPacker, stream: ByteArray, out: BurstBuffer) {
        var position = 0
        while (position < stream.size) {
            var end = position
            repeat(16) {
                if (end < stream.size) end += (stream.be16(end) and 0x0FFF) * 2
            }
            packer.packSample(stream, position, end - position, out)
            position = end
        }
    }
}

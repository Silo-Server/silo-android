/*
 * DTS and DTS-HD to IEC 61937 for app-packed passthrough (silo-android#823).
 *
 * Ported to Kotlin from FFmpeg's IEC 61937 muxer, libavformat/spdifenc.c
 * (FFmpeg trunk, commit dba2c91b68b4): spdif_dts4_subtype(),
 * spdif_header_dts4() and spdif_header_dts(), with the start code, the
 * repetition periods, the length-code alignment and the overflow fallback all
 * taken from spdif_header_dts4(). That file is licensed under the GNU Lesser
 * General Public License version 2.1 or later:
 *
 *   Copyright (c) 2009 Bartlomiej Wolowiec
 *   Copyright (c) 2010, 2020 Anssi Hannula
 *   Copyright (c) 2010 Carl Eugen Hoyos
 *
 * The sample-rate table is ff_dca_sample_rates (libavcodec/dca_sample_rate_tab.h)
 * and the sync words are libavcodec/dca_syncwords.h, both LGPL-2.1-or-later.
 * The upstream copyright notices and license are kept here; THIRD_PARTY_NOTICES.md
 * covers this port. The output is byte-identical to
 * `ffmpeg -i input -c:a copy -f spdif [-dtshd_rate N]` for the same frames
 * (DtsPackerTest).
 */
package org.siloserver.silo.common.player.audio.iec61937

/**
 * Packs DTS frames (a core, optionally followed by a DTS-HD extension
 * substream) into IEC 61937 bursts.
 *
 * The first frame decides the mode for the whole stream, because the carrier
 * cannot change once audio plays:
 * - A core with an extension substream, at 44.1 or 48 kHz, goes as DTS type
 *   IV (IEC 61937-5) on the high-bit-rate carrier: eight channels at four
 *   times the core rate, which is FFmpeg's `-dtshd_rate` of 705600 or 768000.
 *   That carries DTS-HD Master Audio whole; a frame too big for it falls back
 *   to its core for [hdFallbackSeconds], as FFmpeg's `dtshd_fallback_time`.
 * - Anything else goes as DTS type I, II or III with the core only, on a
 *   two-channel carrier at the stream's own rate, 44.1 kHz included.
 *
 * @param streamSampleRate the rate the core-only carrier runs at when the
 *   core's own rate cannot be read (14-bit and little-endian streams).
 */
class DtsPacker(
    private val streamSampleRate: Int,
    private val hdFallbackSeconds: Int = 60,
    /** Core rate to `-dtshd_rate`; a rate missing here sends the core only. */
    private val hdRates: Map<Int, Int> = HD_RATES,
) : Iec61937Packer {
    private var hdRate: Int? = null
    private var hdSkip = 0
    private val hdBuf = BurstBuffer()

    override var carrier: Iec61937Carrier? = null
        private set

    private var lastRepetitionPeriod = 0

    /** One repetition period: a DTS frame's whole share of the carrier. */
    override val droppedFrameStuffing: Int get() = lastRepetitionPeriod

    /** Frames sent as core only because the full frame overflowed the burst. */
    var hdFramesStripped: Int = 0
        private set

    override fun reset() {
        // The mode and carrier describe the stream; only the fallback restarts.
        hdSkip = 0
    }

    override fun pack(frame: ByteArray, offset: Int, length: Int, out: BurstBuffer) {
        if (length < 9) throw Iec61937Exception("DTS frame of $length bytes")

        var lengthCode = (length + 1 and 1.inv()) shl 3
        var payload = frame
        var payloadOffset = offset
        var payloadLength = length
        var usePreamble = true
        var littleEndian = false
        var coreSize = 0
        var sampleRate = 0
        var blocks: Int
        when (frame.be32(offset)) {
            DCA_SYNCWORD_CORE_BE -> {
                blocks = (frame.be16(offset + 4) shr 2) and 0x7F
                coreSize = ((frame.be24(offset + 5) shr 4) and 0x3FFF) + 1
                sampleRate = DCA_SAMPLE_RATES[(frame.u8(offset + 8) shr 2) and 0x0F]
            }
            DCA_SYNCWORD_CORE_LE -> {
                blocks = (frame.le16(offset + 4) shr 2) and 0x7F
                littleEndian = true
            }
            DCA_SYNCWORD_CORE_14B_BE -> {
                blocks = ((frame.u8(offset + 5) and 0x07) shl 4) or ((frame.u8(offset + 6) and 0x3F) shr 2)
            }
            DCA_SYNCWORD_CORE_14B_LE -> {
                blocks = ((frame.u8(offset + 4) and 0x07) shl 4) or ((frame.u8(offset + 7) and 0x3F) shr 2)
                littleEndian = true
            }
            // Only HD frames paired with a core are handled; some streams
            // carry a stray HD frame without one at the start.
            DCA_SYNCWORD_SUBSTREAM -> throw Iec61937Exception("Stray DTS-HD frame")
            else -> throw Iec61937Exception("Bad DTS sync word 0x%08x".format(frame.be32(offset)))
        }
        blocks++

        val hdRate = hdRate ?: chooseMode(frame, offset, length, coreSize, sampleRate)

        val dataType: Int
        val repetitionPeriod: Int
        if (hdRate != 0) {
            // spdif_header_dts4()
            if (coreSize == 0) throw Iec61937Exception("HD mode not supported for this format")
            if (sampleRate == 0) throw Iec61937Exception("Unknown DTS sample rate for HD")
            val period = (hdRate.toLong() * (blocks shl 5) / sampleRate).toInt()
            val subtype = dts4Subtype(period)
                ?: throw Iec61937Exception("DTS-HD rate $hdRate needs an impossible repetition period of $period")
            repetitionPeriod = period * 4
            dataType = Iec61937.DATA_TYPE_DTSHD or (subtype shl 8)

            var pktSize = length
            // Too big for the repetition period: strip to the core until
            // enough consecutive frames fit again.
            if (DTSHD_START_CODE.size + 2 + pktSize > repetitionPeriod - Iec61937.BURST_HEADER_SIZE) {
                hdSkip = if (hdFallbackSeconds > 0) sampleRate * hdFallbackSeconds / (blocks shl 5) else 1
            }
            if (hdSkip != 0 && coreSize <= length) {
                pktSize = coreSize
                hdFramesStripped++
                if (hdFallbackSeconds >= 0) hdSkip--
            }

            payloadLength = DTSHD_START_CODE.size + 2 + pktSize
            // Aligned so that (length_code & 0xf) == 0x8, which some receivers
            // reportedly need.
            lengthCode = (payloadLength + 0x8 + 0xF and 0xF.inv()) - 0x8
            hdBuf.clear()
            hdBuf.write(DTSHD_START_CODE, 0, DTSHD_START_CODE.size)
            hdBuf.writeBe16(pktSize)
            hdBuf.write(frame, offset, pktSize)
            payload = hdBuf.bytes
            payloadOffset = 0
        } else {
            dataType = when (blocks) {
                512 shr 5 -> Iec61937.DATA_TYPE_DTS1
                1024 shr 5 -> Iec61937.DATA_TYPE_DTS2
                2048 shr 5 -> Iec61937.DATA_TYPE_DTS3
                else -> throw Iec61937Exception("${blocks shl 5} samples in DTS frame not supported")
            }
            // Extraneous data (an extension substream) is discarded.
            if (coreSize != 0 && coreSize < length) {
                payloadLength = coreSize
                lengthCode = coreSize shl 3
            }
            repetitionPeriod = blocks shl 7
            // A stream that fits the repetition period exactly (DTS discs,
            // DTS-in-WAV) leaves no room for the preamble and goes without it.
            if (payloadLength == repetitionPeriod) usePreamble = false
        }

        val written = out.writeBurst(
            dataType = dataType,
            lengthCode = lengthCode,
            payload = payload,
            payloadOffset = payloadOffset,
            payloadLength = payloadLength,
            repetitionPeriod = repetitionPeriod,
            usePreamble = usePreamble,
            payloadIsLittleEndian16 = littleEndian,
        )
        if (!written) throw Iec61937Exception("DTS bitrate too high for a $repetitionPeriod-byte burst")
        lastRepetitionPeriod = repetitionPeriod
    }

    /** First frame: HD for a 44.1 or 48 kHz core with an extension substream. */
    private fun chooseMode(frame: ByteArray, offset: Int, length: Int, coreSize: Int, sampleRate: Int): Int {
        val hasExtension = coreSize != 0 && length >= coreSize + 4 &&
            frame.be32(offset + coreSize) == DCA_SYNCWORD_SUBSTREAM
        val rate = if (hasExtension) hdRates[sampleRate] ?: 0 else 0
        hdRate = rate
        carrier = if (rate != 0) {
            Iec61937Carrier.highBitRate(rate / 4)
        } else {
            Iec61937Carrier.stereo(if (sampleRate != 0) sampleRate else streamSampleRate)
        }
        return rate
    }

    companion object {
        private const val DCA_SYNCWORD_CORE_BE = 0x7FFE8001
        private const val DCA_SYNCWORD_CORE_LE = 0xFE7F0180.toInt()
        private const val DCA_SYNCWORD_CORE_14B_BE = 0x1FFFE800
        private const val DCA_SYNCWORD_CORE_14B_LE = 0xFF1F00E8.toInt()
        private const val DCA_SYNCWORD_SUBSTREAM = 0x64582025

        /** ff_dca_sample_rates. */
        private val DCA_SAMPLE_RATES = intArrayOf(
            0, 8000, 16000, 32000, 0, 0, 11025, 22050, 44100, 0, 0,
            12000, 24000, 48000, 96000, 192000,
        )

        private val DTSHD_START_CODE = byteArrayOf(0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xFE.toByte(), 0xFE.toByte())

        /**
         * The `-dtshd_rate` (IEC 60958 frames per second) used per core rate:
         * HDMI's eight-channel high-bit-rate carrier at 192 or 176.4 kHz.
         * Each gives a repetition period of 8192 frames for a 512-sample frame.
         */
        val HD_RATES: Map<Int, Int> = mapOf(48_000 to 768_000, 44_100 to 705_600)

        /** spdif_dts4_subtype(): the repetition period in IEC 60958 frames. */
        private fun dts4Subtype(period: Int): Int? = when (period) {
            512 -> 0x0
            1024 -> 0x1
            2048 -> 0x2
            4096 -> 0x3
            8192 -> 0x4
            16384 -> 0x5
            else -> null
        }
    }
}

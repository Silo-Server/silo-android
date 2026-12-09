/*
 * Dolby TrueHD to IEC 61937 (MAT frames) for app-packed passthrough
 * (silo-android#823).
 *
 * Ported to Kotlin from FFmpeg's IEC 61937 muxer, libavformat/spdifenc.c
 * (FFmpeg trunk, commit dba2c91b68b4): truehd_parse_access_unit(),
 * spdif_header_truehd(), the MAT buffer ring and the TrueHD branch of
 * spdif_write_packet(). That file is licensed under the GNU Lesser General
 * Public License version 2.1 or later:
 *
 *   Copyright (c) 2009 Bartlomiej Wolowiec
 *   Copyright (c) 2010, 2020 Anssi Hannula
 *   Copyright (c) 2010 Carl Eugen Hoyos
 *
 * The upstream copyright notices and license are kept here; THIRD_PARTY_NOTICES.md
 * covers this port. The output is byte-identical to
 * `ffmpeg -i input -c:a copy -f spdif` for the same access units
 * (TrueHdMatPackerTest).
 */
package org.siloserver.silo.common.player.audio.iec61937

/**
 * Packs TrueHD (or MLP) access units into MAT frames, one 61440-byte IEC
 * 61937 burst per 24 access units at 48 kHz-family rates, carried at eight
 * channels and 192 kHz (176.4 kHz for the 44.1 kHz family).
 *
 * Each access unit is placed at its nominal position in the MAT frame, padding
 * by its input timing, so the receiver's buffer model holds. Like FFmpeg, at
 * most one completed MAT frame is emitted per access unit; [drain] emits any
 * left over at the end of a stream.
 */
class TrueHdMatPacker : Iec61937Packer {
    private val hdBuf = Array(HD_BUF_COUNT) { ByteArray(MAT_FRAME_SIZE) }
    private var hdBufFilled = 0
    private var hdBufIdx = 0
    private var hdBufNextReadyIdx = 0
    private var hdBufReadyCount = 0

    private var prevTime = 0
    private var prevSize = 0
    private var samplesPerFrame = 0
    private var outputTiming = 0
    private var outputTimingValid = false
    private var oiDelta = 0

    /** Access units skipped while waiting for the first major sync after a reset. */
    private var unitsAwaitingSync = 0

    override var carrier: Iec61937Carrier? = null
        private set

    /**
     * Unusual timing the packer ignored, as FFmpeg's request-sample paths do;
     * exposed for logging.
     */
    var ignoredTimingAnomalies: Int = 0
        private set

    override fun reset() {
        hdBufFilled = 0
        hdBufIdx = 0
        hdBufNextReadyIdx = 0
        hdBufReadyCount = 0
        prevTime = 0
        prevSize = 0
        samplesPerFrame = 0
        outputTiming = 0
        outputTimingValid = false
        oiDelta = 0
        unitsAwaitingSync = 0
        // The carrier describes the stream, not the position in it.
    }

    /**
     * Splits a sample into access units by their 12-bit length field and packs
     * each. An access unit that cannot be parsed is skipped, as long as some
     * other access unit in the sample could be.
     */
    override fun packSample(sample: ByteArray, offset: Int, length: Int, out: BurstBuffer) {
        var position = offset
        val end = offset + length
        var packed = 0
        var firstFailure: Iec61937Exception? = null
        while (end - position >= 4) {
            val auLength = (sample.be16(position) and 0x0FFF) * 2
            if (auLength < 4 || auLength > end - position) {
                firstFailure = firstFailure ?: Iec61937Exception("TrueHD access unit length $auLength overruns the sample")
                break
            }
            try {
                pack(sample, position, auLength, out)
                packed++
            } catch (e: Iec61937Exception) {
                firstFailure = firstFailure ?: e
            }
            position += auLength
        }
        if (packed == 0 && firstFailure != null) throw firstFailure
    }

    override fun pack(frame: ByteArray, offset: Int, length: Int, out: BurstBuffer) {
        if (packHeader(frame, offset, length)) writeReadyMat(out)
    }

    override fun drain(out: BurstBuffer) {
        while (hdBufReadyCount > 0) writeReadyMat(out)
    }

    /** spdif_write_packet(), TrueHD branch: at most one completed MAT frame. */
    private fun writeReadyMat(out: BurstBuffer) {
        if (hdBufReadyCount == 0) return
        val readyIdx = hdBufNextReadyIdx
        hdBufNextReadyIdx = nextMatBuffer(hdBufNextReadyIdx)
        hdBufReadyCount--
        out.writeBurst(
            dataType = Iec61937.DATA_TYPE_TRUEHD,
            lengthCode = MAT_FRAME_SIZE,
            payload = hdBuf[readyIdx],
            payloadOffset = 0,
            payloadLength = MAT_FRAME_SIZE,
            repetitionPeriod = MAT_PKT_OFFSET,
        )
    }

    private class AccessUnitInfo(
        val inputTiming: Int,
        val samplesPerFrame: Int = 0,
        val ratebits: Int = -1,
        val outputTiming: Int = 0,
        val hasOutputTiming: Boolean = false,
    )

    /** truehd_parse_access_unit(). */
    private fun parseAccessUnit(au: ByteArray, offset: Int, auSize: Int): AccessUnitInfo {
        if (auSize < 4) throw Iec61937Exception("TrueHD access unit of $auSize bytes")
        val data = offset + 4
        val size = auSize - 4
        val inputTiming = au.be16(offset + 2)

        if (size < 6 || au.be24(data) != 0xF8726F) return AccessUnitInfo(inputTiming)

        // Major sync unit: fetch the sample rate.
        val ratebits = when (au.u8(data + 3)) {
            0xBA -> au.u8(data + 4) shr 4
            0xBB -> au.u8(data + 5) shr 4
            else -> throw Iec61937Exception("Bad TrueHD major sync format")
        }
        val samplesPerFrame = 40 shl (ratebits and 3)
        val withRate = AccessUnitInfo(inputTiming, samplesPerFrame, ratebits)

        if (size < 27) return withRate

        var majorSyncSize = 28
        if (au.u8(data + 3) == 0xBA && au.u8(data + 25) and 1 != 0) {
            val extSize = au.u8(data + 26) shr 4
            majorSyncSize += 2 + extSize * 2
        }
        if (majorSyncSize > size) return withRate

        val bits = BitReader(au, data + majorSyncSize, size - majorSyncSize)
        val numSubstreams = au.u8(data + 16) shr 4
        if (numSubstreams <= 0) return withRate

        repeat(numSubstreams) {
            if (bits.left < 16) return withRate
            val extraWord = bits.read(1)
            bits.skip(15)
            if (extraWord != 0) {
                if (bits.left < 16) return withRate
                bits.skip(16)
            }
        }

        // Output timing is always at least in the first substream if it is
        // present at all, so only the first substream is walked.
        if (bits.left < 1) return withRate
        if (bits.read(1) == 0) return withRate // no block header
        if (bits.left < 1) return withRate
        if (bits.read(1) == 0) return withRate // no restart header
        if (bits.left < 13 + 1 + 16) return withRate

        if (bits.read(13) != (0x31EA shr 1)) return withRate
        bits.skip(1) // noise_type
        return AccessUnitInfo(inputTiming, samplesPerFrame, ratebits, bits.read(16), hasOutputTiming = true)
    }

    /**
     * spdif_header_truehd(): places one access unit, with any padding its
     * timing calls for, into the MAT ring. Returns whether a MAT frame is
     * ready to write.
     */
    private fun packHeader(frame: ByteArray, offset: Int, length: Int): Boolean {
        if (length < 10) throw Iec61937Exception("TrueHD access unit of $length bytes")

        val au = parseAccessUnit(frame, offset, length)
        if (au.samplesPerFrame != 0) {
            samplesPerFrame = au.samplesPerFrame
            if (carrier == null) {
                // Bit 3 of ratebits selects the 44.1 kHz family.
                carrier = Iec61937Carrier.highBitRate(if (au.ratebits and 8 != 0) 176_400 else 192_000)
            }
        }
        // No major sync seen yet (a seek landed between them): nothing to time
        // this access unit against, so it is skipped, as FFmpeg rejects it.
        if (samplesPerFrame == 0) {
            unitsAwaitingSync++
            return false
        }

        var matBuf = hdBuf[hdBufIdx]
        var paddingRemaining = 0
        val maxPaddingPerPacket = MAT_FRAME_SIZE * 2
        var outputDiscontinuity = false
        val inputTiming = au.inputTiming
        var totalFrameSize = length
        var dataPtr = offset
        var dataRemaining = length

        outputTiming = (outputTiming + samplesPerFrame) and 0xFFFF
        if (au.hasOutputTiming) {
            if (outputTimingValid && au.outputTiming != outputTiming) {
                // At a discontinuity input_timing may have fallen behind
                // output_timing; pad by the change in their delta. Output
                // timing is one frame ahead, so one frame is subtracted.
                val bytesPerSample = TRUEHD_NOMINAL_AU_SPACING / samplesPerFrame
                val outputTimingMinusSpf = (au.outputTiming - samplesPerFrame) and 0xFFFF
                val previousOiDelta = oiDelta
                val currentOiDelta = ((outputTimingMinusSpf - inputTiming) and 0xFFFF).toShort().toInt()
                outputDiscontinuity = true
                val discontinuityPadding = (previousOiDelta - currentOiDelta) * bytesPerSample
                val prevPadding = if (prevSize != 0) TRUEHD_NOMINAL_AU_SPACING - prevSize else 0
                paddingRemaining = prevPadding + discontinuityPadding
                if (paddingRemaining < 0 || paddingRemaining > maxPaddingPerPacket) {
                    ignoredTimingAnomalies++
                    paddingRemaining = 0
                }
            }
            outputTiming = au.outputTiming
            outputTimingValid = true
        }

        if (prevSize != 0 && !outputDiscontinuity) {
            // One 48 kHz-family frame is 1/1200 s and the carrier moves
            // 768000 * 4 bytes/s, so an access unit nominally takes 2560 bytes
            // (also 1/1102.5 s at 705.6 kHz for the 44.1 kHz family).
            val deltaSamples = (inputTiming - prevTime) and 0xFFFF
            val deltaBytes = deltaSamples * TRUEHD_NOMINAL_AU_SPACING / samplesPerFrame
            paddingRemaining = deltaBytes - prevSize
            if (paddingRemaining < 0 || paddingRemaining > maxPaddingPerPacket) {
                ignoredTimingAnomalies++
                paddingRemaining = 0
            }
        }

        // Not in FFmpeg, which never sees these units: the sink counted the
        // access units skipped before the first major sync, so their nominal
        // space is left empty and the carrier keeps the stream's time.
        if (unitsAwaitingSync > 0 && prevSize == 0) {
            paddingRemaining = minOf(unitsAwaitingSync * TRUEHD_NOMINAL_AU_SPACING, maxPaddingPerPacket)
            unitsAwaitingSync = 0
        }

        if (outputTimingValid) {
            val outputTimingMinusSpf = (outputTiming - samplesPerFrame) and 0xFFFF
            oiDelta = ((outputTimingMinusSpf - inputTiming) and 0xFFFF).toShort().toInt()
        }

        var nextCodeIdx = MAT_CODES.indexOfFirst { hdBufFilled <= it.pos }
        if (nextCodeIdx < 0) {
            reset()
            throw Iec61937Exception("MAT buffer overran its last code")
        }

        while (paddingRemaining != 0 || dataRemaining != 0 || MAT_CODES[nextCodeIdx].pos == hdBufFilled) {
            if (MAT_CODES[nextCodeIdx].pos == hdBufFilled) {
                // Time to insert a MAT code.
                val code = MAT_CODES[nextCodeIdx]
                var codeLenRemaining = code.bytes.size
                System.arraycopy(code.bytes, 0, matBuf, code.pos, code.bytes.size)
                hdBufFilled += code.bytes.size

                nextCodeIdx++
                if (nextCodeIdx == MAT_CODES.size) {
                    nextCodeIdx = 0
                    // That was the last code: move to the next MAT frame.
                    enqueueMat()
                    matBuf = hdBuf[hdBufIdx]
                    hdBufFilled = 0
                    // The inter-frame gap counts as well.
                    codeLenRemaining += MAT_PKT_OFFSET - MAT_FRAME_SIZE
                }

                if (paddingRemaining != 0) {
                    // Consider the MAT code as padding.
                    val countedAsPadding = minOf(paddingRemaining, codeLenRemaining)
                    paddingRemaining -= countedAsPadding
                    codeLenRemaining -= countedAsPadding
                }
                // Count the rest of the code as part of the frame size.
                if (codeLenRemaining != 0) totalFrameSize += codeLenRemaining
            }

            if (paddingRemaining != 0) {
                val paddingToInsert = minOf(MAT_CODES[nextCodeIdx].pos - hdBufFilled, paddingRemaining)
                matBuf.fill(0, hdBufFilled, hdBufFilled + paddingToInsert)
                hdBufFilled += paddingToInsert
                paddingRemaining -= paddingToInsert
                if (paddingRemaining != 0) continue // time to insert a MAT code
            }

            if (dataRemaining != 0) {
                val dataToInsert = minOf(MAT_CODES[nextCodeIdx].pos - hdBufFilled, dataRemaining)
                System.arraycopy(frame, dataPtr, matBuf, hdBufFilled, dataToInsert)
                hdBufFilled += dataToInsert
                dataPtr += dataToInsert
                dataRemaining -= dataToInsert
            }
        }

        prevSize = totalFrameSize
        prevTime = inputTiming
        return hdBufReadyCount > 0
    }

    /** truehd_enqueue_mat(): mark the current MAT frame ready and move on. */
    private fun enqueueMat() {
        if (hdBufReadyCount >= HD_BUF_COUNT - 1) {
            // FFmpeg stops here; restarting the stream at the next major sync
            // costs a short gap instead of the whole playback.
            reset()
            throw Iec61937Exception("Too many completed TrueHD MAT frames pending")
        }
        hdBufReadyCount++
        hdBufIdx = nextMatBuffer(hdBufIdx)
    }

    private fun nextMatBuffer(idx: Int) = (idx + 1) % HD_BUF_COUNT

    private class MatCode(val pos: Int, val bytes: ByteArray)

    /** MSB-first reader over a byte range (FFmpeg's GetBitContext, as far as used here). */
    private class BitReader(private val data: ByteArray, private val offset: Int, length: Int) {
        private val totalBits = length * 8
        private var position = 0
        val left: Int get() = totalBits - position

        fun read(count: Int): Int {
            var value = 0
            repeat(count) {
                val bit = position++
                val byte = data[offset + (bit ushr 3)].toInt()
                value = (value shl 1) or ((byte ushr (7 - (bit and 7))) and 1)
            }
            return value
        }

        fun skip(count: Int) {
            position += count
        }
    }

    companion object {
        /**
         * With padding of up to two MAT frames per access unit, one access
         * unit can complete two MAT frames; a third is the active one. More
         * give headroom, since no more than one is written per access unit.
         */
        private const val HD_BUF_COUNT = 6

        const val MAT_PKT_OFFSET = 61440
        const val MAT_FRAME_SIZE = 61424
        private const val TRUEHD_NOMINAL_AU_SPACING = 2560

        private val MAT_START_CODE = bytes(
            0x07, 0x9E, 0x00, 0x03, 0x84, 0x01, 0x01, 0x01, 0x80, 0x00, 0x56, 0xA5, 0x3B, 0xF4, 0x81, 0x83,
            0x49, 0x80, 0x77, 0xE0,
        )
        private val MAT_MIDDLE_CODE = bytes(
            0xC3, 0xC1, 0x42, 0x49, 0x3B, 0xFA, 0x82, 0x83, 0x49, 0x80, 0x77, 0xE0,
        )
        private val MAT_END_CODE = bytes(
            0xC3, 0xC2, 0xC0, 0xC4, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x97, 0x11,
        )

        private val MAT_CODES = listOf(
            MatCode(0, MAT_START_CODE),
            MatCode(30708, MAT_MIDDLE_CODE),
            MatCode(MAT_FRAME_SIZE - MAT_END_CODE.size, MAT_END_CODE),
        )

        private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    }
}

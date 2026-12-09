/*
 * IEC 61937 burst framing for app-packed passthrough (silo-android#823).
 *
 * Ported to Kotlin from FFmpeg's IEC 61937 muxer, libavformat/spdifenc.c and
 * libavformat/spdif.h (FFmpeg trunk, commit dba2c91b68b4), which are licensed
 * under the GNU Lesser General Public License version 2.1 or later:
 *
 *   Copyright (c) 2009 Bartlomiej Wolowiec
 *   Copyright (c) 2010, 2020 Anssi Hannula
 *   Copyright (c) 2010 Carl Eugen Hoyos
 *
 * and checked against IEC 61937-1 (burst preamble) and IEC 61937-5 (DTS).
 * The upstream copyright notices and license are kept here; THIRD_PARTY_NOTICES.md
 * covers this port.
 *
 * Pure Kotlin with no Android dependencies, so the packers can be tested on
 * the JVM against bursts FFmpeg produced.
 */
package org.siloserver.silo.common.player.audio.iec61937

/** IEC 61937 constants (spdif.h). */
object Iec61937 {
    /** Pa, burst preamble sync word 1. */
    const val SYNCWORD1 = 0xF872

    /** Pb, burst preamble sync word 2. */
    const val SYNCWORD2 = 0x4E1F

    /** Pa, Pb, Pc and Pd: four 16-bit words. */
    const val BURST_HEADER_SIZE = 8

    /** DTS type I, 512 samples per frame. */
    const val DATA_TYPE_DTS1 = 0x0B

    /** DTS type II, 1024 samples per frame. */
    const val DATA_TYPE_DTS2 = 0x0C

    /** DTS type III, 2048 samples per frame. */
    const val DATA_TYPE_DTS3 = 0x0D

    /** DTS type IV (DTS-HD); the repetition-period subtype goes in bits 8-10. */
    const val DATA_TYPE_DTSHD = 0x11

    /** Dolby TrueHD in MAT frames. */
    const val DATA_TYPE_TRUEHD = 0x16
}

/** Bytes the receiver could not have accepted, or a stream the packer cannot frame. */
class Iec61937Exception(message: String) : Exception(message)

/**
 * The PCM carrier an IEC 61937 stream needs: what the `ENCODING_IEC61937`
 * AudioTrack is opened with. One carrier frame is [channelCount] 16-bit words,
 * so [bytesPerSecond] is the IEC 60958 data rate the bursts were sized for.
 */
data class Iec61937Carrier(val sampleRate: Int, val channelCount: Int) {
    val frameSize: Int get() = channelCount * 2
    val bytesPerSecond: Int get() = sampleRate * frameSize

    companion object {
        /** Two channels at the audio rate: AC-3, DTS core (IEC 61937-3/-5). */
        fun stereo(sampleRate: Int) = Iec61937Carrier(sampleRate, 2)

        /** HDMI high-bit-rate audio: eight channels, four IEC 60958 frames per sample. */
        fun highBitRate(sampleRate: Int) = Iec61937Carrier(sampleRate, 8)
    }
}

/**
 * Growable byte sink the packers append complete bursts to. Bursts are written
 * as little-endian 16-bit words, which is what Android's `ENCODING_IEC61937`
 * expects on every device it runs on and what FFmpeg writes by default.
 */
class BurstBuffer(initialCapacity: Int = 0) {
    var bytes: ByteArray = ByteArray(initialCapacity)
        private set
    var size: Int = 0
        private set

    fun clear() {
        size = 0
    }

    fun toByteArray(): ByteArray = bytes.copyOf(size)

    internal fun writeLe16(value: Int) {
        ensure(2)
        bytes[size] = value.toByte()
        bytes[size + 1] = (value ushr 8).toByte()
        size += 2
    }

    internal fun writeBe16(value: Int) {
        ensure(2)
        bytes[size] = (value ushr 8).toByte()
        bytes[size + 1] = value.toByte()
        size += 2
    }

    internal fun write(src: ByteArray, offset: Int, length: Int) {
        ensure(length)
        System.arraycopy(src, offset, bytes, size, length)
        size += length
    }

    /** Writes [length] bytes (even) swapping each 16-bit word (ff_spdif_bswap_buf16). */
    internal fun writeSwapped16(src: ByteArray, offset: Int, length: Int) {
        ensure(length)
        var i = 0
        while (i < length) {
            bytes[size + i] = src[offset + i + 1]
            bytes[size + i + 1] = src[offset + i]
            i += 2
        }
        size += length
    }

    internal fun writeZeros(length: Int) {
        ensure(length)
        bytes.fill(0, size, size + length)
        size += length
    }

    private fun ensure(extra: Int) {
        val needed = size + extra
        if (needed <= bytes.size) return
        bytes = bytes.copyOf(maxOf(needed, bytes.size * 2, 4096))
    }
}

/**
 * Writes one data burst and its stuffing (spdif_write_packet): the preamble,
 * the payload as 16-bit little-endian words, and zeros up to [repetitionPeriod]
 * bytes. Returns false, writing nothing, when the payload does not fit the
 * repetition period ("bitrate is too high").
 *
 * @param dataType Pc, including any data-type-dependent bits.
 * @param lengthCode Pd, in bits or bytes as the data type defines.
 * @param payloadIsLittleEndian16 the payload is already in 16-bit
 *   little-endian words (a little-endian DTS stream), so it is copied as is
 *   rather than byte-swapped from big-endian.
 */
internal fun BurstBuffer.writeBurst(
    dataType: Int,
    lengthCode: Int,
    payload: ByteArray,
    payloadOffset: Int,
    payloadLength: Int,
    repetitionPeriod: Int,
    usePreamble: Boolean = true,
    payloadIsLittleEndian16: Boolean = false,
): Boolean {
    val preambleSize = if (usePreamble) Iec61937.BURST_HEADER_SIZE else 0
    val padding = (repetitionPeriod - preambleSize - payloadLength) and 1.inv()
    if (padding < 0) return false

    if (usePreamble) {
        writeLe16(Iec61937.SYNCWORD1)
        writeLe16(Iec61937.SYNCWORD2)
        writeLe16(dataType and 0xFFFF)
        writeLe16(lengthCode and 0xFFFF)
    }
    val evenLength = payloadLength and 1.inv()
    if (payloadIsLittleEndian16) {
        write(payload, payloadOffset, evenLength)
    } else {
        writeSwapped16(payload, payloadOffset, evenLength)
    }
    // A final lone byte goes in the most significant byte of its word.
    if (payloadLength and 1 != 0) {
        writeLe16((payload[payloadOffset + payloadLength - 1].toInt() and 0xFF) shl 8)
    }
    writeZeros(padding)
    return true
}

/**
 * Turns a codec's frames into complete IEC 61937 bursts. Implementations are
 * stateful (frame timing, fallback counters) and not thread-safe; [reset]
 * after a seek, flush or track change.
 */
interface Iec61937Packer {
    /**
     * The carrier the stream needs, known once a frame has been parsed. It is
     * a function of the stream, not of a single frame, so it does not change
     * while the stream stays the same.
     */
    val carrier: Iec61937Carrier?

    /**
     * Packs one frame (one TrueHD access unit, or one DTS frame with any
     * extension substream) and appends any bursts it completes to [out].
     *
     * @throws Iec61937Exception when the frame cannot be framed.
     */
    fun pack(frame: ByteArray, offset: Int, length: Int, out: BurstBuffer)

    /**
     * Packs one container sample, which for some codecs holds several frames
     * (Media3 hands TrueHD over sixteen access units at a time).
     */
    fun packSample(sample: ByteArray, offset: Int, length: Int, out: BurstBuffer) =
        pack(sample, offset, length, out)

    /**
     * Zero bytes standing in for a frame [pack] rejected, so the carrier keeps
     * the stream's time; 0 when frames have no fixed spacing.
     */
    val droppedFrameStuffing: Int get() = 0

    /** Appends bursts that are complete but held back, at the end of a stream. */
    fun drain(out: BurstBuffer) = Unit

    fun reset()
}

internal fun ByteArray.u8(index: Int): Int = this[index].toInt() and 0xFF

internal fun ByteArray.be16(index: Int): Int = (u8(index) shl 8) or u8(index + 1)

internal fun ByteArray.le16(index: Int): Int = u8(index) or (u8(index + 1) shl 8)

internal fun ByteArray.be24(index: Int): Int = (u8(index) shl 16) or (u8(index + 1) shl 8) or u8(index + 2)

internal fun ByteArray.be32(index: Int): Int = (be16(index) shl 16) or be16(index + 2)

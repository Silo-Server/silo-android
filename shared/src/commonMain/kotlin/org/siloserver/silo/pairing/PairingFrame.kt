package org.siloserver.silo.pairing

/**
 * Length-prefixed framing for the pairing channel: each payload is sent as a
 * 4-byte big-endian unsigned length followed by that many bytes of JSON. Pure
 * and dependency-free (commonMain, no java.*) so it is unit-testable in
 * isolation and byte-compatible with the silo-apple `PairingFrame`.
 */
object PairingFrame {
    /**
     * Largest single frame we will encode or accept (64 KiB). Guards against a
     * peer claiming an absurd length.
     */
    const val maxFrameBytes = 65_536

    /** Prefix [payload] with its big-endian UInt32 length. */
    fun encode(payload: ByteArray, limit: Int = maxFrameBytes): ByteArray {
        if (payload.size > limit) {
            throw PairingFrameTooLargeException(payload.size.toLong(), limit)
        }
        val length = payload.size
        val out = ByteArray(4 + payload.size)
        out[0] = (length ushr 24 and 0xFF).toByte()
        out[1] = (length ushr 16 and 0xFF).toByte()
        out[2] = (length ushr 8 and 0xFF).toByte()
        out[3] = (length and 0xFF).toByte()
        payload.copyInto(out, destinationOffset = 4)
        return out
    }
}

/** Thrown when a frame exceeds the selected protocol limit. */
class PairingFrameTooLargeException(val length: Long, limit: Int = PairingFrame.maxFrameBytes) :
    Exception("Frame too large: $length bytes (max $limit)") {
    constructor(length: Int) : this(length.toLong())
}

/**
 * Accumulates bytes from a stream and yields complete frame payloads as they
 * arrive. Not thread-safe; confine to one connection's receive loop.
 */
class PairingFrameBuffer(private val maxFrameBytes: Int = PairingFrame.maxFrameBytes) {
    init { require(maxFrameBytes in 1..Int.MAX_VALUE - 4) }
    private val header = ByteArray(4)
    private var payload: ByteArray? = null
    private var filled = 0

    /** Each byte goes straight into the header or the final payload, even on a fragmented stream. */
    fun append(bytes: ByteArray): List<ByteArray> {
        val frames = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < bytes.size) {
            val target = payload ?: header
            val count = minOf(bytes.size - offset, target.size - filled)
            bytes.copyInto(target, filled, offset, offset + count)
            offset += count
            filled += count
            if (filled < target.size) break
            filled = 0
            if (target === header) {
                val length = readBigEndianLength(header)
                if (length > maxFrameBytes) throw PairingFrameTooLargeException(length, maxFrameBytes)
                if (length == 0L) frames.add(ByteArray(0)) else payload = ByteArray(length.toInt())
            } else {
                frames.add(target)
                payload = null
            }
        }
        return frames
    }

    private fun readBigEndianLength(src: ByteArray): Long =
        (((src[0].toLong() and 0xFF) shl 24) or
            ((src[1].toLong() and 0xFF) shl 16) or
            ((src[2].toLong() and 0xFF) shl 8) or
            (src[3].toLong() and 0xFF)) and 0xFFFFFFFFL
}

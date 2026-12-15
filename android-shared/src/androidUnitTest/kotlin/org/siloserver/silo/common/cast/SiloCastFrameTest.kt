package org.siloserver.silo.common.cast

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.siloserver.silo.pairing.PairingFrame
import org.siloserver.silo.pairing.PairingFrameBuffer
import org.siloserver.silo.pairing.PairingFrameTooLargeException

class SiloCastFrameTest {
    @Test
    fun castKeepsOneMiBFramesWhilePairingStopsAt64KiB() {
        val payload = ByteArray(1 shl 20) { it.toByte() }
        val frame = SiloCastFrame.encode(payload)
        val buffer = SiloCastFrameBuffer()
        assertTrue(buffer.append(frame.copyOf(3)).isEmpty())
        var offset = 3
        while (frame.size - offset > 8192) {
            assertTrue(buffer.append(frame.copyOfRange(offset, offset + 8192)).isEmpty())
            offset += 8192
        }
        val empty = SiloCastFrame.encode(byteArrayOf())
        val following = byteArrayOf(7)
        val frames = buffer.append(frame.copyOfRange(offset, frame.size) + empty + SiloCastFrame.encode(following))
        assertContentEquals(payload, frames[0])
        assertContentEquals(byteArrayOf(), frames[1])
        assertContentEquals(following, frames.drop(2).single())
        assertFailsWith<PairingFrameTooLargeException> { SiloCastFrame.encode(payload + 1.toByte()) }
        assertFailsWith<PairingFrameTooLargeException> { buffer.append(byteArrayOf(0, 16, 0, 1)) }

        val small = ByteArray(65_536)
        assertContentEquals(small, PairingFrameBuffer().append(PairingFrame.encode(small)).single())
        assertFailsWith<PairingFrameTooLargeException> { PairingFrame.encode(small + 1.toByte()) }
        assertFailsWith<PairingFrameTooLargeException> { PairingFrameBuffer().append(byteArrayOf(0, 1, 0, 1)) }
    }
}

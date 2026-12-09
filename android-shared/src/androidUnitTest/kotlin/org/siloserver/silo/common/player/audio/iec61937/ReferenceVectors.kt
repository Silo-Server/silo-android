package org.siloserver.silo.common.player.audio.iec61937

import java.util.zip.GZIPInputStream
import kotlin.test.assertEquals
import kotlin.test.fail

/** Gzipped streams and FFmpeg reference bursts under `resources/iec61937/`. */
internal object ReferenceVectors {
    fun read(name: String): ByteArray {
        val stream = javaClass.classLoader!!.getResourceAsStream("iec61937/$name.gz")
            ?: fail("Missing test vector iec61937/$name.gz")
        return GZIPInputStream(stream).use { it.readBytes() }
    }

    /** Fails at the first differing byte, with the burst it falls in. */
    fun assertBytesEqual(expected: ByteArray, actual: ByteArray) {
        val shared = minOf(expected.size, actual.size)
        for (i in 0 until shared) {
            if (expected[i] != actual[i]) {
                fail(
                    "First difference at byte $i: expected 0x%02x, was 0x%02x (sizes %d and %d)".format(
                        expected[i].toInt() and 0xFF, actual[i].toInt() and 0xFF, expected.size, actual.size,
                    ),
                )
            }
        }
        assertEquals(expected.size, actual.size, "Output length")
    }
}

package org.siloserver.silo.common.io

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LimitedStreamsTest {
    @Test
    fun `copy rejects limit plus one without writing the overflowing chunk`() {
        val output = ByteArrayOutputStream()

        val error = assertFailsWith<ContentLimitExceeded> {
            ByteArrayInputStream(byteArrayOf(1, 2, 3, 4, 5))
                .copyToLimited(output, maxBytes = 4, bufferSize = 2)
        }

        assertEquals(4, error.maxBytes)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), output.toByteArray())
    }
}

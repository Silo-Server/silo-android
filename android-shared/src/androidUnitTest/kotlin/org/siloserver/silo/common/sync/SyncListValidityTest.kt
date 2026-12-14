package org.siloserver.silo.common.sync

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive

/** silo-sync/vectors/v1/list-validity.json, compressed with gzip -n -9.
 * SHA-256 of the source file f68a51c38666b2c6309ce477f3c6973313997ad518e73a02f665fd50fa1148e2. */
class SyncListValidityTest {
    @Test
    fun sharedValidityVectorsThroughRecordReader() {
        val stream = checkNotNull(javaClass.getResourceAsStream("/silo-sync/list-validity.json.gz"))
        val vectors = GZIPInputStream(stream).use { it.readBytes().json().objects("cases") }
        assertEquals(152, vectors.size)
        val key = ByteArray(32)
        val record = ByteArray(16)
        val failures = mutableListOf<String>()
        for (v in vectors) {
            // The uncompressed envelope preserves the exact input, including repeated fields,
            // malformed JSON and number spellings, before both formats reach the same reader.
            val source = v.str("list").encodeToByteArray()
            val payload = ByteBuffer.allocate(65_508).putInt(source.size).put(source).array()
            val sealed = key.seal(payload, aad("silo-sync-v1.list", record, 1)).b64()
            val expected = when {
                v["read_only"] == JsonPrimitive(true) -> "read_only"
                v["valid"] == JsonPrimitive(true) -> "valid"
                else -> v.str("error")
            }
            val actual = try {
                SyncRecord.open(sealed, key, record, 1)
                "valid"
            } catch (_: UnsupportedListFormat) {
                "read_only"
            } catch (_: IllegalArgumentException) {
                "invalid"
            } catch (_: CharacterCodingException) {
                "invalid"
            } catch (_: NoSuchElementException) {
                "invalid"
            } catch (_: ClassCastException) {
                "invalid"
            }
            if (actual != expected) failures += "${v.str("name")} expected $expected, got $actual"
        }
        assertTrue(failures.isEmpty(), "${failures.size} validity mismatches\n" + failures.joinToString("\n"))
    }
}

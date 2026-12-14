package org.siloserver.silo.common.sync

import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Unmodified silo-sync vectors/v1. SHA-256 before gzip
 * links 61c94cfe91ddbf715a09b0e93cbb76d0b9002e65ab0943d3618214762f4c70cf
 * typed-addresses 842ae10216292f9cb8b3ed495b681c54fd439dfb824a94ab51e4d5aa2c64ce6d */
@RunWith(RobolectricTestRunner::class)
class SyncLinkVectorsTest {
    private fun checkCases(name: String, count: Int, check: (JsonObject) -> Unit) {
        val stream = checkNotNull(javaClass.getResourceAsStream("/silo-sync/$name.json.gz"))
        val cases = GZIPInputStream(stream).use { it.readBytes().json().objects("cases") }
        assertEquals(count, cases.size)
        val failures = mutableListOf<String>()
        for (v in cases) {
            val expected = v.getValue("valid") == JsonPrimitive(true)
            val result = runCatching { check(v) }
            if (result.isSuccess != expected || result.exceptionOrNull() is Error) {
                failures.add(v.str("name") + ": " + (result.exceptionOrNull()?.message ?: "accepted"))
            }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test
    fun typedAddresses() = checkCases("typed-addresses", 80) { v ->
        val actual = normalizedServerAddress(requireNotNull(v.optional("input")), typed = true)
        assertEquals(v.optional("address"), actual)
    }

    @Test
    fun linksAndCodes() = checkCases("links", 221) { v ->
        when (v.str("type")) {
            "origin" -> {
                val actual = syncOrigin(requireNotNull(v.optional("input")))
                assertEquals(v.optional("origin"), actual)
            }
            "server-address" -> {
                val actual = normalizedServerAddress(requireNotNull(v.optional("input")))
                assertEquals(v.optional("address"), actual)
            }
            "join-link", "scan-code" -> {
                val text = v.str("string")
                val parsed = if (v.str("type") == "scan-code") SyncJoin.scan(text) else SyncJoin.parse(text)
                assertEquals(v.optional("address"), parsed.address)
                assertEquals(v.optional("app_code"), parsed.code)
            }
            "pairing-qr" -> {
                val code = PairCode.parse(v.str("string"))
                assertEquals(v.optional("session_id"), code.id.b64())
                assertEquals(v.optional("key"), code.key.b64())
                assertEquals(v.optional("lan"), code.endpoint?.address.orEmpty())
            }
            "allow-link" -> {
                val request = v["request"] as? JsonObject
                val relay = (request?.get("relay") as? JsonObject)?.optional("url") ?: "https://pair.siloserver.org"
                val parsed = parsePageLink(v.str("string"), requireNotNull(v.optional("page_origin")), relay)
                assertEquals(request?.optional("name"), parsed.player.name)
                assertEquals(request?.optional("return"), parsed.callback)
            }
            else -> throw AssertionError("Unknown vector type")
        }
    }
}

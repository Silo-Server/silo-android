package org.siloserver.silo.common.sync

import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Unmodified silo-sync vectors/v2. SHA-256 before gzip
 * links bb335d8d122ba527001e2930a2bf92c67964270816aecd5ca8143ac43b272087
 * typed-addresses 936bdd89f624d03094626931217ce3cee616453547b4d30405e776585d62f494 */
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
        // These two fixed link prefixes use the example host in the published vectors.
        fun hostedLink() = v.str("string").replaceFirst("https://sync-demo.test/", "https://siloserver.org/")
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
                val parsed = if (v.str("type") == "scan-code") SyncJoin.scan(text) else SyncJoin.parse(hostedLink())
                assertEquals(v.optional("address"), parsed.address)
                assertEquals(v.optional("app_code"), parsed.code)
            }
            "pairing-qr" -> {
                val code = PairCode.parse(hostedLink())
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

package org.siloserver.silo.common.onboarding

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SetupCodeTest {

    /** silo-server's scan code vectors (resources/onboarding, see the SOURCE file beside them). */
    private val vectors: List<JsonObject> by lazy {
        val text = javaClass.classLoader!!.getResourceAsStream("onboarding/scanCode.vectors.json")!!
            .bufferedReader().use { it.readText() }
        Json.parseToJsonElement(text).jsonObject["cases"]!!.jsonArray.map { it.jsonObject }
    }

    @Test
    fun scanCodeVectorsReadAsTheServerWritesThem() {
        val valid = vectors.filter { it["valid"]!!.jsonPrimitive.boolean }
        assertTrue(valid.size >= 5)
        for (case in valid) {
            val name = case["name"]!!.jsonPrimitive.content
            val parsed = setupInputOrNull(case["string"]!!.jsonPrimitive.content)
            assertEquals(name, case["address"]!!.jsonPrimitive.content, parsed?.serverAddress)
            assertEquals(name, case["app_code"]!!.jsonPrimitive.content, parsed?.appCode)
        }
    }

    @Test
    fun scanCodeVectorsTheServerRefusesAreRefused() {
        val invalid = vectors.filterNot { it["valid"]!!.jsonPrimitive.boolean }
        assertTrue(invalid.size >= 20)
        for (case in invalid) {
            val text = case["string"]!!.jsonPrimitive.content
            // An invalid scan code may still be some other input (a plain
            // URL vector is a URL); it must never come back as a scan code.
            assertNull(case["name"]!!.jsonPrimitive.content, setupInputOrNull(text)?.appCode)
            assertNull(case["name"]!!.jsonPrimitive.content, ScanCode.parse(text))
        }
    }

    @Test
    fun setupLinksNameTheirServerAndNeverACode() {
        assertEquals(
            SetupInput("https://media.example.com"),
            setupInputOrNull("silo://connect?server=https%3A%2F%2Fmedia.example.com"),
        )
        assertEquals(
            SetupInput("https://example.com/silo"),
            setupInputOrNull("https://connect.example.org/setup?server=https%3A%2F%2Fexample.com%2Fsilo%2F#code=abc"),
        )
        assertEquals(
            SetupInput("http://192.168.1.20:8096"),
            setupInputOrNull("https://media.example.com/setup/?server=http://192.168.1.20:8096"),
        )
    }

    @Test
    fun setupLinksWithABadServerAreRefused() {
        assertNull(setupInputOrNull("silo://connect"))
        assertNull(setupInputOrNull("silo://connect?server=ftp%3A%2F%2Fexample.com"))
        assertNull(setupInputOrNull("silo://connect?server=https%3A%2F%2Fuser%3Apw%40example.com"))
        assertNull(setupInputOrNull("silo://connect?server=https%3A%2F%2Fexample.com%3Fx%3D1"))
        assertNull(setupInputOrNull("silo://device?server=https%3A%2F%2Fexample.com"))
        assertNull(setupInputOrNull("https://example.com/other?server=https%3A%2F%2Fexample.com"))
    }

    @Test
    fun plainAddressesAreNormalized() {
        assertEquals(SetupInput("https://media.example.com"), setupInputOrNull("  HTTPS://Media.Example.com:443/ \n"))
        assertEquals(SetupInput("http://[fd12::20]:8096"), setupInputOrNull("http://[fd12::20]:8096"))
        assertEquals(SetupInput("https://example.com/silo"), setupInputOrNull("https://example.com/silo/"))
    }

    @Test
    fun otherTextIsRefused() {
        assertNull(setupInputOrNull(null))
        assertNull(setupInputOrNull(""))
        assertNull(setupInputOrNull("media.example.com"))
        assertNull(setupInputOrNull("hello world"))
        assertNull(setupInputOrNull("https://user@example.com"))
        assertNull(setupInputOrNull("https://example.com/?q=1"))
        assertNull(setupInputOrNull("https://example.com/#frag"))
        assertNull(setupInputOrNull("https://example.com./"))
        assertNull(setupInputOrNull("https://example.com/a/../b"))
        assertNull(setupInputOrNull("javascript:alert(1)"))
    }

    @Test
    fun anAppCodeNeverPrints() {
        val input = SetupInput("https://media.example.com", appCode = "2t5oNw5THx0tyCc3SnhX0kz2PYJup7MIdr0Mmx9ps0o")
        assertTrue("2t5o" !in input.toString())
    }

    @Test
    fun aSetupReferrerNamesItsServer() {
        assertEquals(
            "https://media.example.com",
            setupReferrerAddressOrNull("code=2t5oNw5THx0tyCc3SnhX0kz2PYJup7MIdr0Mmx9ps0o&server=https%3A%2F%2Fmedia.example.com&v=1"),
        )
        assertEquals("https://example.com/silo", setupReferrerAddressOrNull("v=1&server=https%3A%2F%2Fexample.com%2Fsilo"))
    }

    @Test
    fun otherReferrersAreNotSilos() {
        assertNull(setupReferrerAddressOrNull(null))
        assertNull(setupReferrerAddressOrNull("utm_source=google-play&utm_medium=organic"))
        assertNull(setupReferrerAddressOrNull("server=https%3A%2F%2Fmedia.example.com"))
        assertNull(setupReferrerAddressOrNull("v=2&server=https%3A%2F%2Fmedia.example.com"))
        assertNull(setupReferrerAddressOrNull("v=1"))
        assertNull(setupReferrerAddressOrNull("v=1&server=javascript%3Aalert(1)"))
        assertNull(setupReferrerAddressOrNull("v=1&server=https%3A%2F%2Fu%40example.com"))
    }
}

package org.siloserver.silo.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondOk
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.test.runTest
import okhttp3.Headers.Companion.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals

class SiloUserAgentTest {

    @Test
    fun formatsVersionBuildChannelAndDevice() {
        assertEquals(
            "Silo-Android-TV/1.2.0 (build 14; release; Android 15; NVIDIA SHIELD Android TV)",
            SiloUserAgent.format("Silo-Android-TV", "1.2.0", "14", "release", "15", "NVIDIA SHIELD Android TV"),
        )
        assertEquals(
            "Silo-Android/0.0.0 (dev; Android 14)",
            SiloUserAgent.format("Silo-Android", "0.0.0", null, "dev", "14", " "),
        )
    }

    // OkHttp throws on a header value outside printable ASCII, which would fail
    // every request from a device that reports such a model.
    @Test
    fun reducesDeviceAndVersionToALegalHeaderValue() {
        val agent = SiloUserAgent.format("Silo-Android", "1.2.0 beta/1", null, "dev", "16", "Xiaomi 小米 (Pro; 5G)\n")

        assertEquals("Silo-Android/1.2.0beta1 (dev; Android 16; Xiaomi Pro 5G)", agent)
        headersOf(HttpHeaders.UserAgent, agent)
    }

    @Test
    fun ktorRequestsCarryTheAgentUnlessTheySetTheirOwn() = runTest {
        val sent = mutableListOf<String?>()
        val client = HttpClient(MockEngine { request ->
            sent += request.headers[HttpHeaders.UserAgent]
            respondOk()
        }) {
            install(SiloUserAgentPlugin)
        }

        client.get("https://silo.test/api")
        client.get("https://silo.test/api") { header(HttpHeaders.UserAgent, "custom/1") }

        assertEquals<List<String?>>(listOf(SiloUserAgent.value, "custom/1"), sent)
    }
}

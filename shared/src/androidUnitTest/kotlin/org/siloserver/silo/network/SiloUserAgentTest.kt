package org.siloserver.silo.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondOk
import io.ktor.http.headersOf
import io.ktor.http.HttpStatusCode
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import org.siloserver.silo.network.api.createHostedDiagnosticsClient
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.test.runTest
import okhttp3.Headers.Companion.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals

class SiloUserAgentTest {

    // OkHttp throws on a header value outside printable ASCII, which would fail
    // every request from a device that reports such a model.
    @Test
    fun reducesDeviceAndVersionToALegalHeaderValue() {
        val agent = SiloUserAgent.format("Silo-Android", "1.2.0 beta/1", null, "dev", "16", "Xiaomi 小米 (Pro; 5G)\n")

        assertEquals("Silo-Android/1.2.0beta1 (dev; Android 16; Xiaomi Pro 5G)", agent)
        headersOf(HttpHeaders.UserAgent, agent)
    }

    // The user's server gets the full agent; an address that has not proven it
    // is that server does not. Ktor follows redirects itself, so each hop goes
    // through the auth plugin's send checks rather than an OkHttp interceptor.
    @Test
    fun redirectAwayFromTheServerCarriesOnlyTheProductName() = runTest {
        SiloUserAgent.installValue(FULL_AGENT)
        val tokenManager = TokenManagerImpl().apply {
            setServerUrl("https://silo.test")
            saveTokens("access", "refresh", 3600)
        }
        val sent = mutableMapOf<String, String?>()
        val client = HttpClient(MockEngine { request ->
            sent[request.url.host + request.url.encodedPath] = request.headers[HttpHeaders.UserAgent]
            if (request.url.host == "silo.test") {
                respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://elsewhere.test" + request.url.encodedPath))
            } else {
                respondOk("{}")
            }
        }) {
            install(SiloUserAgentPlugin)
            install(SiloAuthPlugin) { this.tokenManager = tokenManager }
        }

        client.get("https://silo.test/api/v2/downloads/1/file")
        client.get("https://silo.test/api/v2/system/identity") { skipSiloAuth() }
        client.get("https://peer.test/api/v2/system/identity") { skipSiloAuth() }
        client.get("https://peer.test/poster.jpg")

        assertEquals<Map<String, String?>>(
            mapOf(
                "silo.test/api/v2/downloads/1/file" to FULL_AGENT,
                "elsewhere.test/api/v2/downloads/1/file" to ANONYMOUS_USER_AGENT,
                "silo.test/api/v2/system/identity" to FULL_AGENT,
                "elsewhere.test/api/v2/system/identity" to ANONYMOUS_USER_AGENT,
                "peer.test/api/v2/system/identity" to ANONYMOUS_USER_AGENT,
                "peer.test/poster.jpg" to ANONYMOUS_USER_AGENT,
            ),
            sent,
        )
    }

    // Capability lookups run before upload consent is checked.
    @Test
    fun hostedDiagnosticsSendsOnlyTheProductName() = runTest {
        SiloUserAgent.installValue(FULL_AGENT)
        var sent: String? = null
        val platform = HttpClient(MockEngine { request ->
            sent = request.headers[HttpHeaders.UserAgent]
            respondOk("{}")
        }) {
            install(SiloUserAgentPlugin)
        }

        createHostedDiagnosticsClient("http://127.0.0.1", platform).get("/v1/capabilities")

        assertEquals(ANONYMOUS_USER_AGENT, sent)
    }

    private companion object {
        const val FULL_AGENT = "Silo-Android/9.9.9 (build 42; release; Android 16; Test Device)"
    }
}

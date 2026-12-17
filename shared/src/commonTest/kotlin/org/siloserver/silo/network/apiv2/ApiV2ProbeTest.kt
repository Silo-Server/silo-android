package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.takeFrom
import io.ktor.http.encodedPath
import io.ktor.serialization.kotlinx.json.json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.network.SiloJson

/**
 * The compatibility rule, case by case. Only a 404 whose body is exactly what
 * the v1 alpha listener's `http.NotFound` emits for an unknown `/api/v2` path
 * (`404 page not found`, at most one trailing newline) is the update-server
 * state; everything else stays its own failure kind.
 */
class ApiV2ProbeTest {

    private val infoBody = ApiV2Fixtures.body("get_system_info_ok")

    private fun client(
        handler: suspend io.ktor.client.engine.mock.MockRequestHandleScope.(io.ktor.client.request.HttpRequestData) -> io.ktor.client.request.HttpResponseData,
    ) = HttpClient(MockEngine { request -> handler(request) }) {
        install(ContentNegotiation) { json(SiloJson) }
    }

    private suspend fun probe(
        status: HttpStatusCode,
        body: String,
        contentType: String,
        brandingStatus: HttpStatusCode = HttpStatusCode.NotFound,
        brandingBody: String = "404 page not found\n",
        brandingContentType: String = "text/plain; charset=utf-8",
    ): ApiV2ProbeResult {
        val recorded = mutableListOf<String>()
        val client = client { request ->
            recorded += request.url.toString()
            if (request.url.toString().endsWith(ApiV2Probe.BRANDING_CONFIGURATION_PATH)) {
                respond(brandingBody, brandingStatus, headersOf(HttpHeaders.ContentType, brandingContentType))
            } else {
                respond(body, status, headersOf(HttpHeaders.ContentType, contentType))
            }
        }
        val result = ApiV2Probe(client).probe("https://silo.example/")
        val expected = if (status == HttpStatusCode.NotFound && !ApiV2Probe.isJellyfinCompatProblem(body)) {
            listOf(
                "https://silo.example/api/v2/system/info",
                "https://silo.example/Branding/Configuration",
            )
        } else {
            listOf("https://silo.example/api/v2/system/info")
        }
        assertEquals(expected, recorded)
        return result
    }

    @Test
    fun jellyfinCompatProblem404IsDetectedInOneRequest() = runTest {
        val problem = """{"type":"https://siloserver.org/docs/api/v2/problems/jellyfin_compat_endpoint","title":"Jellyfin compatibility address","status":404,"detail":"This address is for Jellyfin-compatible apps. Use your main Silo server address instead."}"""
        val result = probe(HttpStatusCode.NotFound, problem, "application/problem+json")
        assertEquals(ApiV2ProbeResult.JellyfinCompatEndpoint, result)
    }

    @Test
    fun legacy404WithSiloJellyfinBrandingIsJellyfinCompatEndpoint() = runTest {
        val branding = """{"LoginDisclaimer":"Silo provides Jellyfin-compatible app support. Silo is not affiliated with or endorsed by the Jellyfin project.","SplashscreenEnabled":false}"""
        val result = probe(
            status = HttpStatusCode.NotFound,
            body = "404 page not found\n",
            contentType = "text/plain; charset=utf-8",
            brandingStatus = HttpStatusCode.OK,
            brandingBody = branding,
            brandingContentType = "application/json",
        )
        assertEquals(ApiV2ProbeResult.JellyfinCompatEndpoint, result)
    }

    @Test
    fun proxyHtml404WithSiloJellyfinBrandingIsJellyfinCompatEndpoint() = runTest {
        val branding = """{"LoginDisclaimer":"Silo provides Jellyfin-compatible app support. Silo is not affiliated with or endorsed by the Jellyfin project.","SplashscreenEnabled":false}"""
        val result = probe(
            status = HttpStatusCode.NotFound,
            body = "<html><body>Not Found</body></html>",
            contentType = "text/html",
            brandingStatus = HttpStatusCode.OK,
            brandingBody = branding,
            brandingContentType = "application/json",
        )
        assertEquals(ApiV2ProbeResult.JellyfinCompatEndpoint, result)
    }

    @Test
    fun stockJellyfinBrandingWithoutSiloDisclaimerIsNotJellyfinCompatEndpoint() = runTest {
        val stockBranding = """{"LoginDisclaimer":"","SplashscreenEnabled":false}"""
        val result = probe(
            status = HttpStatusCode.NotFound,
            body = "",
            contentType = "text/plain",
            brandingStatus = HttpStatusCode.OK,
            brandingBody = stockBranding,
            brandingContentType = "application/json",
        )
        val failure = assertIs<ApiV2ProbeResult.Failure>(result)
        assertEquals(ApiV2ProbeResult.Kind.UNEXPECTED_STATUS, failure.kind)
        assertEquals(404, failure.status)
    }

    @Test
    fun legacy404WithHtml200BrandingIsUpdateServer() = runTest {
        val result = probe(
            status = HttpStatusCode.NotFound,
            body = "404 page not found\n",
            contentType = "text/plain; charset=utf-8",
            brandingStatus = HttpStatusCode.OK,
            brandingBody = "<html><body>Silo</body></html>",
            brandingContentType = "text/html",
        )
        assertEquals(ApiV2ProbeResult.UpdateServer, result)
    }

    @Test
    fun legacy404WithBranding401Or403IsAuthenticationNotUpdateServer() = runTest {
        for (brandingStatus in listOf(HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden)) {
            val result = probe(
                status = HttpStatusCode.NotFound,
                body = "404 page not found\n",
                contentType = "text/plain; charset=utf-8",
                brandingStatus = brandingStatus,
                brandingBody = "Auth required",
                brandingContentType = "text/plain",
            )
            val failure = assertIs<ApiV2ProbeResult.Failure>(result)
            assertEquals(ApiV2ProbeResult.Kind.AUTHENTICATION, failure.kind)
            assertEquals(brandingStatus.value, failure.status)
        }
    }

    @Test
    fun legacy404WithBranding503IsServerErrorNotUpdateServer() = runTest {
        val result = probe(
            status = HttpStatusCode.NotFound,
            body = "404 page not found\n",
            contentType = "text/plain; charset=utf-8",
            brandingStatus = HttpStatusCode.ServiceUnavailable,
            brandingBody = "Service Unavailable",
            brandingContentType = "text/plain",
        )
        val failure = assertIs<ApiV2ProbeResult.Failure>(result)
        assertEquals(ApiV2ProbeResult.Kind.SERVER_ERROR, failure.kind)
        assertEquals(503, failure.status)
    }

    @Test
    fun legacy404WithBrandingTimeoutIsTimeoutNotUpdateServer() = runTest {
        val client = client { request ->
            if (request.url.encodedPath == ApiV2Probe.BRANDING_CONFIGURATION_PATH) {
                throw HttpRequestTimeoutException(request.url.toString(), 6_000L)
            }
            respond("404 page not found\n", HttpStatusCode.NotFound, headersOf(HttpHeaders.ContentType, "text/plain"))
        }
        val result = ApiV2Probe(client).probe("https://silo.example/")
        assertEquals(ApiV2ProbeResult.Kind.TIMEOUT, assertIs<ApiV2ProbeResult.Failure>(result).kind)
    }

    @Test
    fun relativeProbeReusesResolvedOriginForBrandingCheck() = runTest {
        val recorded = mutableListOf<String>()
        val rebaseApiOnly = createClientPlugin("RebaseApiOnly") {
            onRequest { request, _ ->
                if (request.url.encodedPath.startsWith("/api/") && (request.url.host.isBlank() || request.url.host == "localhost")) {
                    val originalPath = request.url.encodedPath
                    request.url.takeFrom("https://compat.example:8096")
                    request.url.encodedPath = originalPath
                }
            }
        }
        val branding = """{"LoginDisclaimer":"Silo provides Jellyfin-compatible app support. Silo is not affiliated with or endorsed by the Jellyfin project."}"""
        val client = HttpClient(MockEngine { request ->
            recorded += request.url.toString()
            if (request.url.encodedPath == ApiV2Probe.BRANDING_CONFIGURATION_PATH) {
                respond(branding, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            } else {
                respond("404 page not found\n", HttpStatusCode.NotFound, headersOf(HttpHeaders.ContentType, "text/plain"))
            }
        }) {
            install(ContentNegotiation) { json(SiloJson) }
            install(rebaseApiOnly)
        }

        val result = ApiV2Probe(client).probe(serverUrl = null)
        assertEquals(ApiV2ProbeResult.JellyfinCompatEndpoint, result)
        assertEquals(
            listOf(
                "https://compat.example:8096/api/v2/system/info",
                "https://compat.example:8096/Branding/Configuration",
            ),
            recorded,
        )
    }

    @Test
    fun validInfoIsV2() = runTest {
        val result = probe(HttpStatusCode.OK, infoBody, "application/json")
        val v2 = assertIs<ApiV2ProbeResult.V2>(result)
        assertEquals(2, v2.info.apiMajor)
        assertEquals("/api/v2/openapi.json", v2.info.links.openapi)
    }

    @Test
    fun legacyNotFoundBodyIsUpdateServer() = runTest {
        val result = probe(HttpStatusCode.NotFound, "404 page not found", "text/plain; charset=utf-8")
        assertEquals(ApiV2ProbeResult.UpdateServer, result)
    }

    @Test
    fun legacyNotFoundBodyWithTrailingNewlineIsUpdateServer() = runTest {
        val result = probe(HttpStatusCode.NotFound, "404 page not found\n", "text/plain; charset=utf-8")
        assertEquals(ApiV2ProbeResult.UpdateServer, result)
    }

    @Test
    fun legacyNotFoundBodyWithLeadingWhitespaceIsNotUpdateServer() = runTest {
        val result = probe(HttpStatusCode.NotFound, " 404 page not found", "text/plain; charset=utf-8")
        val failure = assertIs<ApiV2ProbeResult.Failure>(result)
        assertEquals(ApiV2ProbeResult.Kind.UNEXPECTED_STATUS, failure.kind)
        assertEquals(404, failure.status)
    }

    @Test
    fun legacyNotFoundBodyWithTwoTrailingNewlinesIsNotUpdateServer() = runTest {
        val result = probe(HttpStatusCode.NotFound, "404 page not found\n\n", "text/plain; charset=utf-8")
        val failure = assertIs<ApiV2ProbeResult.Failure>(result)
        assertEquals(ApiV2ProbeResult.Kind.UNEXPECTED_STATUS, failure.kind)
        assertEquals(404, failure.status)
    }

    @Test
    fun otherPlainText404IsNotUpdateServer() = runTest {
        val result = probe(HttpStatusCode.NotFound, "Not Found", "text/plain; charset=utf-8")
        val failure = assertIs<ApiV2ProbeResult.Failure>(result)
        assertEquals(ApiV2ProbeResult.Kind.UNEXPECTED_STATUS, failure.kind)
        assertEquals(404, failure.status)
    }

    @Test
    fun html404IsNotUpdateServer() = runTest {
        val result = probe(HttpStatusCode.NotFound, "<html><body>Not Found</body></html>", "text/html")
        val failure = assertIs<ApiV2ProbeResult.Failure>(result)
        assertEquals(ApiV2ProbeResult.Kind.UNEXPECTED_STATUS, failure.kind)
        assertEquals(404, failure.status)
    }

    @Test
    fun problemJson404IsNotUpdateServer() = runTest {
        val result = probe(HttpStatusCode.NotFound, ApiV2Fixtures.body("not_found"), "application/problem+json")
        val failure = assertIs<ApiV2ProbeResult.Failure>(result)
        assertEquals(ApiV2ProbeResult.Kind.UNEXPECTED_STATUS, failure.kind)
    }

    @Test
    fun html200IsMalformedNotUpdateServer() = runTest {
        val result = probe(HttpStatusCode.OK, "<html><body>Login</body></html>", "text/html")
        val failure = assertIs<ApiV2ProbeResult.Failure>(result)
        assertEquals(ApiV2ProbeResult.Kind.MALFORMED_RESPONSE, failure.kind)
    }

    @Test
    fun malformedJsonIsMalformed() = runTest {
        val result = probe(HttpStatusCode.OK, """{"server_version": "1.0", "api_major": """, "application/json")
        assertEquals(ApiV2ProbeResult.Kind.MALFORMED_RESPONSE, assertIs<ApiV2ProbeResult.Failure>(result).kind)
    }

    @Test
    fun wrongApiMajorIsMalformed() = runTest {
        val body = infoBody.replace("\"api_major\": 2", "\"api_major\": 3")
        val result = probe(HttpStatusCode.OK, body, "application/json")
        assertEquals(ApiV2ProbeResult.Kind.MALFORMED_RESPONSE, assertIs<ApiV2ProbeResult.Failure>(result).kind)
    }

    @Test
    fun unauthorizedIsAuthentication() = runTest {
        val result = probe(HttpStatusCode.Unauthorized, ApiV2Fixtures.body("authentication_required"), "application/problem+json")
        val failure = assertIs<ApiV2ProbeResult.Failure>(result)
        assertEquals(ApiV2ProbeResult.Kind.AUTHENTICATION, failure.kind)
        assertEquals(401, failure.status)
    }

    @Test
    fun rateLimitedIsRateLimited() = runTest {
        val result = probe(HttpStatusCode.TooManyRequests, ApiV2Fixtures.body("rate_limited"), "application/problem+json")
        assertEquals(ApiV2ProbeResult.Kind.RATE_LIMITED, assertIs<ApiV2ProbeResult.Failure>(result).kind)
    }

    @Test
    fun serverErrorIsServerError() = runTest {
        val result = probe(HttpStatusCode.InternalServerError, "boom", "text/plain")
        val failure = assertIs<ApiV2ProbeResult.Failure>(result)
        assertEquals(ApiV2ProbeResult.Kind.SERVER_ERROR, failure.kind)
        assertEquals(500, failure.status)
    }

    @Test
    fun badGatewayHtmlIsServerErrorNotUpdateServer() = runTest {
        val result = probe(HttpStatusCode.BadGateway, "<html>502</html>", "text/html")
        assertEquals(ApiV2ProbeResult.Kind.SERVER_ERROR, assertIs<ApiV2ProbeResult.Failure>(result).kind)
    }

    @Test
    fun timeoutIsTimeout() = runTest {
        val client = client { throw HttpRequestTimeoutException("https://silo.example/api/v2/system/info", 30_000L) }
        val result = ApiV2Probe(client).probe("https://silo.example")
        assertEquals(ApiV2ProbeResult.Kind.TIMEOUT, assertIs<ApiV2ProbeResult.Failure>(result).kind)

        val connect = client { throw ConnectTimeoutException("connect timed out", null) }
        assertEquals(ApiV2ProbeResult.Kind.TIMEOUT, assertIs<ApiV2ProbeResult.Failure>(ApiV2Probe(connect).probe("https://silo.example")).kind)
    }

    @Test
    fun tlsOrConnectFailureIsConnection() = runTest {
        val client = client { throw IllegalStateException("SSL handshake failed: certificate unknown") }
        val result = ApiV2Probe(client).probe("https://silo.example")
        val failure = assertIs<ApiV2ProbeResult.Failure>(result)
        assertEquals(ApiV2ProbeResult.Kind.CONNECTION, failure.kind)
        assertEquals("SSL handshake failed: certificate unknown", failure.cause?.message)
    }
}

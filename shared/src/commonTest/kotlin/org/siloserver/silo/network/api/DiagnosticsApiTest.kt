package org.siloserver.silo.network.api

import org.siloserver.silo.network.apiv2.ApiV2Gate

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.diagnostics.DiagnosticsUploadResult
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.DiagnosticsUploadAuthorization
import org.siloserver.silo.network.SiloAuthPlugin
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManagerImpl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DiagnosticsApiTest {
    @Test
    fun uploadSendsExactlyTwoOrderedParts() = runTest {
        val fixture = fixture()

        val result = fixture.api.upload(
            manifestJson = "manifest-payload".encodeToByteArray(),
            bundleBytes = "bundle-payload".encodeToByteArray(),
            capturedProfileId = "captured-profile",
        )

        val upload = assertIs<DiagnosticsUploadResult.Success>(result)
        assertEquals("ABC123", upload.response.shortId)
        assertEquals(HttpMethod.Post, fixture.request?.method)
        assertEquals("/api/v2/diagnostics/reports", fixture.request?.url?.encodedPath)
        assertTrue(fixture.request?.body?.contentType?.match(ContentType.MultiPart.FormData) == true)

        val body = fixture.requestBody
        val manifestIndex = body.indexOf("name=\"manifest\"")
        val bundleIndex = body.indexOf("name=\"bundle\"")
        assertTrue(manifestIndex >= 0, body)
        assertTrue(bundleIndex > manifestIndex, body)
        assertEquals(1, Regex("Content-Disposition: form-data; name=\"manifest\"").findAll(body).count())
        assertEquals(1, Regex("Content-Disposition: form-data; name=\"bundle\"").findAll(body).count())
        assertTrue(body.contains("filename=manifest.json"), body)
        assertTrue(body.contains("Content-Type: application/json"), body)
        assertTrue(body.contains("filename=bundle.tar.gz"), body)
        assertTrue(body.contains("Content-Type: application/gzip"), body)
        assertTrue(body.contains("manifest-payload"), body)
        assertTrue(body.contains("bundle-payload"), body)
    }

    @Test
    fun uploadUsesCapturedProfileAndSuppressesActiveProfileToken() = runTest {
        val fixture = fixture()

        fixture.api.upload(byteArrayOf(1), byteArrayOf(2), capturedProfileId = "captured-profile")

        assertEquals("captured-profile", fixture.request?.headers?.get("X-Profile-Id"))
        assertNull(fixture.request?.headers?.get("X-Profile-Token"))
        assertEquals("Bearer access-token", fixture.request?.headers?.get(HttpHeaders.Authorization))

        // An unattributed report names no profile at all.
        fixture.api.upload(byteArrayOf(1), byteArrayOf(2), capturedProfileId = null)
        assertNull(fixture.request?.headers?.get("X-Profile-Id"))
        assertNull(fixture.request?.headers?.get("X-Profile-Token"))
    }

    @Test
    fun exactUploadDoesNotProactivelyRefreshWhileIdentityLeaseIsHeld() = runTest {
        val transitions = DefaultIdentityTransitionBarrier()
        val tokenManager = TokenManagerImpl(transitions).apply {
            setServerUrl("https://silo.example")
            saveTokens("expired-active", "refresh-token", 0)
            setProfileIdentity("active-profile", "active-profile-token")
        }
        val requests = mutableListOf<HttpRequestData>()
        val client = exactUploadClient(tokenManager) { request ->
            requests += request
            respond(
                content = if (request.url.encodedPath.endsWith("/auth/refresh")) {
                    """{"access_token":"fresh","refresh_token":"fresh-refresh","expires_in":3600}"""
                } else {
                    """{"report_id":"report-1","short_id":"ABC123"}"""
                },
                status = HttpStatusCode.Created,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val authorization = exactAuthorization(transitions.generation.value, "captured-access")

        val result = withContext(Dispatchers.Default.limitedParallelism(1)) {
            withTimeout(1_000) {
                transitions.withCurrentGeneration(transitions.generation.value) {
                    DefaultDiagnosticsApi(client, gate = ApiV2Gate.Unrestricted).upload(
                        byteArrayOf(1),
                        byteArrayOf(2),
                        capturedProfileId = "captured-profile",
                        authorization = authorization,
                    )
                }
            }
        }

        assertIs<DiagnosticsUploadResult.Success>(result)
        assertEquals(listOf("/api/v2/diagnostics/reports"), requests.map { it.url.encodedPath })
        assertEquals("Bearer captured-access", requests.single().headers[HttpHeaders.Authorization])
        assertEquals("captured-profile", requests.single().headers["X-Profile-Id"])
        assertNull(requests.single().headers["X-Profile-Token"])
    }

    private fun exactUploadClient(
        tokenManager: TokenManagerImpl,
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): HttpClient = HttpClient(MockEngine(handler)) {
        install(ContentNegotiation) { json(SiloJson) }
        install(SiloAuthPlugin) { this.tokenManager = tokenManager }
    }

    private fun exactAuthorization(
        identityGeneration: Long,
        accessToken: String,
    ) = DiagnosticsUploadAuthorization(
        serverId = "server-1",
        serverUrl = "https://silo.example",
        accessToken = accessToken,
        activeProfileId = "active-profile",
        identityGeneration = identityGeneration,
    )

    private suspend fun fixture(): Fixture {
        val tokenManager = TokenManagerImpl().apply {
            setServerUrl("https://silo.example")
            saveTokens("access-token", "refresh-token", 3_600)
            setProfileId("active-profile")
            setProfileToken("active-profile-token")
        }
        var capturedRequest: HttpRequestData? = null
        var capturedBody = ""
        val client = HttpClient(
            MockEngine { request ->
                capturedRequest = request
                capturedBody = request.body.toByteArray().decodeToString()
                respond(
                    content = """{"report_id":"report-1","short_id":"ABC123"}""",
                    status = HttpStatusCode.Created,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            },
        ) {
            install(ContentNegotiation) { json(SiloJson) }
            install(SiloAuthPlugin) { this.tokenManager = tokenManager }
        }
        val api = DefaultDiagnosticsApi(client, gate = ApiV2Gate.Unrestricted)
        return Fixture(
            api = api,
            requestProvider = { capturedRequest },
            bodyProvider = { capturedBody },
        )
    }

    private class Fixture(
        val api: DiagnosticsApi,
        private val requestProvider: () -> HttpRequestData?,
        private val bodyProvider: () -> String,
    ) {
        val request: HttpRequestData? get() = requestProvider()
        val requestBody: String get() = bodyProvider()
    }
}

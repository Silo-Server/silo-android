package org.siloserver.silo.network.api

import org.siloserver.silo.network.apiv2.ApiV2Gate

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.http.content.TextContent
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.auth.LoginRequest
import org.siloserver.silo.network.*
import kotlin.test.*

class AuthV2OperationsTest {
    @Test fun publicNonretryableOperationsSendOnceOn401WithoutCurrentCredentials() = runTest {
        val tokens = TokenManagerImpl().apply { setServerUrl("https://example.test"); saveTokens("old", "refresh", 3600) }
        val paths = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            paths += request.url.encodedPath
            assertNull(request.headers[HttpHeaders.Authorization])
            assertFalse((request.body as TextContent).text.contains(":null"))
            assertEquals(true, request.attributes.getOrNull(SingleAttemptAttributeKey))
            respond("""{"code":"invalid_token","detail":"Rejected"}""", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.ContentType, "application/problem+json"))
        }) {
            install(ContentNegotiation) { json(SiloJson) }
            install(SiloAuthPlugin) { tokenManager = tokens }
        }
        try {
            assertEquals(401, assertIs<ApiResult.Error>(AuthApi(client, ApiV2Gate.Unrestricted).login(LoginRequest("u", "p"))).code)
            val api = DefaultDeviceLoginApi(client, ApiV2Gate.Unrestricted)
            assertEquals(401, assertIs<ApiResult.Error>(api.startDeviceLogin(null, null)).code)
            assertEquals(401, assertIs<ApiResult.Error>(api.pollDeviceLogin("dev")).code)
            assertEquals(listOf("/api/v2/auth/login", "/api/v2/auth/device/start", "/api/v2/auth/device/poll"), paths)
        } finally { client.close() }
    }
}

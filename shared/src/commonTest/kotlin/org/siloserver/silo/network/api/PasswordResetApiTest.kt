package org.siloserver.silo.network.api

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.SiloAuthPlugin
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.AuthRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class PasswordResetApiTest {
    private val requests = mutableListOf<HttpRequestData>()

    /** The repository against a server that answers [status] and [body], with another account signed in. */
    private suspend fun <T> against(status: Int, body: String = "", call: suspend AuthRepository.() -> T): T {
        val tokens = TokenManagerImpl().apply {
            setServerUrl(SERVER)
            saveTokens("access", "refresh", 3600)
        }
        val client = HttpClient(
            MockEngine { request ->
                requests += request
                respond(body, HttpStatusCode.fromValue(status), headersOf(HttpHeaders.ContentType, "application/json"))
            },
        ) {
            install(ContentNegotiation) { json(SiloJson) }
            install(SiloAuthPlugin) { tokenManager = tokens }
        }
        return client.use { AuthRepository(AuthApi(it, ApiV2Gate.Unrestricted), tokens).call() }
    }

    @Test
    fun theLinkIsOfferedOnlyWhileTheServerSaysItIsAvailable() = runTest {
        suspend fun offered(status: Int, body: String) = against(status, body) { passwordResetAvailable(SERVER) }
        assertEquals(true, offered(200, """{"revision":"r","state":"available"}"""))
        assertEquals(false, offered(200, """{"revision":"r","state":"disabled"}"""))
        assertEquals(false, offered(200, """{"revision":"r","state":"not_configured"}"""))
        // An older server doesn't offer it; one that can't answer now hasn't said.
        assertEquals(false, offered(404, ""))
        assertEquals(null, offered(503, ""))
    }

    @Test
    fun aRequestIsSentOnceWithoutCredentials() = runTest {
        assertIs<ApiResult.Success<Unit>>(against(202) { requestPasswordReset("alex", SERVER) })
        val request = requests.single()
        assertEquals(HttpMethod.Post to "$SERVER/api/v2/password-resets", request.method to request.url.toString())
        assertEquals("""{"login":"alex"}""", request.body.toByteArray().decodeToString())
        assertEquals(null, request.headers[HttpHeaders.Authorization])
    }

    @Test
    fun aRefusalKeepsItsStatusAndIsNotRepeated() = runTest {
        for (status in listOf(409, 429, 500)) {
            requests.clear()
            assertEquals(status, assertIs<ApiResult.Error>(against(status) { requestPasswordReset("alex", SERVER) }).code)
            assertEquals(1, requests.size)
        }
        // A captive portal's page is not an accepted request.
        assertIs<ApiResult.NetworkError>(against(200, "<html>") { requestPasswordReset("alex", SERVER) })
    }

    private companion object {
        const val SERVER = "https://home.example.test"
    }
}

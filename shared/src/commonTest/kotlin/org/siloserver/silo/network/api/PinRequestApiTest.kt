package org.siloserver.silo.network.api

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeAttributeKey
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.SingleAttemptAttributeKey
import org.siloserver.silo.network.SkipSiloAuthAttributeKey
import org.siloserver.silo.network.apiv2.ApiV2Gate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PinRequestApiTest {
    private val requests = mutableListOf<HttpRequestData>()
    private val code = "c".repeat(43)
    private val scope = AuthScopeSnapshot("server", "profile-in-use", "https://home.example", "profile-proof")

    private fun api(status: HttpStatusCode, body: String, retryAfter: String? = null) = DefaultPinRequestApi(
        HttpClient(
            MockEngine { request ->
                requests += request
                val headers = if (retryAfter == null) {
                    headersOf(HttpHeaders.ContentType, "application/json")
                } else {
                    headersOf(HttpHeaders.ContentType to listOf("application/problem+json"), HttpHeaders.RetryAfter to listOf(retryAfter))
                }
                respond(body, status, headers)
            },
        ) { install(ContentNegotiation) { json(SiloJson) } },
        ApiV2Gate.Unrestricted,
    )

    @Test
    fun theTvAsksAsItsAccountAndNotAsTheProfileInUse() = runTest {
        val started = api(
            HttpStatusCode.Created,
            """{"id":"i","code":"$code","verification_uri":"https://home.example/unlock#$code",
                "expires_at":"2099-01-01T00:00:00Z","expires_in":300,"poll_after":2}""",
        ).start(scope, "p1", "n".repeat(200), "android-tv")

        val request = assertIs<ApiResult.Success<PinRequestStarted>>(started).data
        assertEquals("https://home.example/unlock#$code", request.verificationUri)
        val pinned = requests.single().attributes[AuthScopeAttributeKey]
        assertNull(pinned.profileId)
        assertNull(pinned.profileToken)
        assertTrue("\"device_name\":\"${"n".repeat(128)}\"" in (requests.single().body as TextContent).text)
    }

    @Test
    fun aPinCheckIsNeverReplayedAndPublicCallsCarryNoAccount() = runTest {
        val api = api(HttpStatusCode.TooManyRequests, """{"code":"rate_limited","detail":"wait"}""", retryAfter = "240")
        assertEquals(240, assertIs<ApiResult.Error>(api.verify(scope, "i", "1234")).retryAfterSeconds)
        assertEquals(240, assertIs<ApiResult.Error>(api.verifyCodeAt("https://home.example/", code, "1234")).retryAfterSeconds)

        assertTrue(requests.all { it.attributes.getOrNull(SingleAttemptAttributeKey) == true })
        val public = requests.last()
        assertEquals(true, public.attributes.getOrNull(SkipSiloAuthAttributeKey))
        assertEquals("https://home.example/api/v2/pin-requests/verify", public.url.toString())
    }

    @Test
    fun secretsStayOutOfPrintedModelsAndUrls() = runTest {
        val started = PinRequestStarted("i", "https://home.example/unlock#$code", 300, 2)
        val poll = PinRequestPoll("approved", 2, "profile-proof")
        assertFalse(code in started.toString())
        assertFalse("profile-proof" in poll.toString())

        val api = api(HttpStatusCode.NotFound, """{"code":"not_found","detail":"gone"}""")
        api.lookupCodeAt("https://home.example", code)
        api.verifyCodeAt("https://home.example", code, "1234")
        assertTrue(requests.none { code in it.url.toString() || "1234" in it.url.toString() })
    }
}

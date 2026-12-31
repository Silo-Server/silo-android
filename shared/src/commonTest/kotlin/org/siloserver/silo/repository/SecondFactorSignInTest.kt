package org.siloserver.silo.repository

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.auth.SECOND_FACTOR_REQUIRED
import org.siloserver.silo.model.auth.SecondFactorAnswer
import org.siloserver.silo.model.auth.WRONG_SECOND_FACTOR_CODE
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.SiloAuthPlugin
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.apiv2.ApiV2Gate

/** Two-step sign-in on the wire, through the real auth plugin and token store. */
@OptIn(ExperimentalCoroutinesApi::class)
class SecondFactorSignInTest {
    private val jsonHeader = headersOf(HttpHeaders.ContentType, "application/json")
    private val tokenPair =
        """{"access_token":"new","refresh_token":"new-r","expires_in":3600,"user":{"id":"1","username":"u","email":"u@example.test","role":"user"}}"""

    private fun MockRequestHandleScope.problem(status: Int, code: String, more: String = "") = respond(
        """{"type":"https://siloserver.org/docs/api/v2/problems/$code","title":"Refused","status":$status,"instance":"urn:test"$more}""",
        HttpStatusCode.fromValue(status), headersOf(HttpHeaders.ContentType, "application/problem+json"),
    )

    private inner class Fixture(scope: TestScope, val answer: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) {
        val sent = mutableListOf<Pair<String, String>>()
        val tokens = TokenManagerImpl()
        private val client = HttpClient(
            MockEngine(
                MockEngineConfig().apply {
                    // The capability's time limit runs on the test's clock, so the answers must too.
                    dispatcher = StandardTestDispatcher(scope.testScheduler)
                    addHandler { request ->
                        sent += request.url.encodedPath.removePrefix("/api/v2") to request.body.toByteArray().decodeToString()
                        answer(request)
                    }
                },
            ),
        ) {
            install(ContentNegotiation) { json(SiloJson) }
            install(SiloAuthPlugin) { tokenManager = tokens }
        }
        val repository = AuthRepository(AuthApi(client, ApiV2Gate.Unrestricted), tokens)

        suspend fun signedIn() = apply {
            tokens.setServerUrl("https://silo.test")
            tokens.saveTokens("old", "old-r", 3600)
        }
    }

    private suspend fun TestScope.loginBody(capability: suspend MockRequestHandleScope.() -> HttpResponseData): String {
        val f = Fixture(this) { if (it.url.encodedPath.endsWith("/capability")) capability() else respond(tokenPair, HttpStatusCode.OK, jsonHeader) }
        f.tokens.setServerUrl("https://silo.test")
        assertIs<ApiResult.Success<*>>(f.repository.login("u", "p"))
        return f.sent.single { it.first == "/auth/login" }.second
    }

    @Test
    fun loginNamesTwoStepSignInOnlyToAServerThatHasIt() = runTest {
        val plain = """{"username":"u","password":"p"}"""
        assertEquals("""{"username":"u","password":"p","second_factor":true}""", loginBody { respond("""{"sign_in":true}""", HttpStatusCode.OK, jsonHeader) })
        assertEquals(plain, loginBody { respond("""{"sign_in":false}""", HttpStatusCode.OK, jsonHeader) })
        assertEquals(plain, loginBody { respond("", HttpStatusCode.NotFound) })
        assertEquals(plain, loginBody { respond("<html>", HttpStatusCode.OK) })
        assertEquals(plain, loginBody { throw Exception("offline") })
        assertEquals(plain, loginBody { awaitCancellation() }, "a server that doesn't answer in time")
    }

    @Test
    fun aChallengeReachesTheCallerAndItsCodeSignsIn() = runTest {
        val f = Fixture(this) {
            when (it.url.encodedPath.removePrefix("/api/v2/auth/")) {
                "second-factor/capability" -> respond("""{"sign_in":true}""", HttpStatusCode.OK, jsonHeader)
                "login" -> problem(403, SECOND_FACTOR_REQUIRED, ""","second_factor":{"challenge":"c1","methods":["totp"],"expires_at":"2030-01-01T00:00:00Z"}""")
                else -> respond(tokenPair, HttpStatusCode.OK, jsonHeader)
            }
        }
        f.tokens.setServerUrl("https://silo.test")
        val refused = assertIs<ApiResult.Error>(f.repository.login("u", "p"))
        assertEquals("c1", refused.secondFactor?.challenge)
        assertNull(f.tokens.getAccessToken())

        assertIs<ApiResult.Success<*>>(f.repository.completeSecondFactor(SecondFactorAnswer("totp", "123456", "c1")))
        assertEquals("/auth/login/second-factor" to """{"method":"totp","code":"123456","challenge":"c1"}""", f.sent.last { "second-factor" in it.first })
        assertEquals("new", f.tokens.getAccessToken())
    }

    @Test
    fun aLateAnswerSavesNothing() = runTest {
        var onStep = true
        val f = Fixture(this) { onStep = false; respond(tokenPair, HttpStatusCode.OK, jsonHeader) }.signedIn()
        assertIs<ApiResult.Error>(f.repository.completeSecondFactor(SecondFactorAnswer("totp", "123456", "c1")) { onStep })
        assertEquals("old", f.tokens.getAccessToken())
    }

    /** A 401 about a code says nothing about the session: no refresh, no second try, no sign-out. */
    @Test
    fun aRefusedCodeLeavesTheOpenAccountAlone() = runTest {
        val f = Fixture(this) { problem(401, "challenge_invalid") }.signedIn()
        val completed = f.repository.completeSecondFactor(SecondFactorAnswer("totp", "123456", "c1"))
        assertEquals("challenge_invalid", assertIs<ApiResult.Error>(completed).error)
        assertEquals(listOf("/auth/login/second-factor"), f.sent.map { it.first })
        assertEquals("old", f.tokens.getAccessToken())
        assertEquals("old-r", f.tokens.getRefreshToken())
    }

    @Test
    fun onlyARefusedCodeFieldMeansAWrongCode() = runTest {
        suspend fun TestScope.codeFor(location: String): String {
            val f = Fixture(this) {
                problem(422, "validation_failed", ""","errors":[{"location":"$location","code":"invalid","detail":"no"}]""")
            }.signedIn()
            return assertIs<ApiResult.Error>(f.repository.completeSecondFactor(SecondFactorAnswer("totp", "123456", "c1"))).error
        }
        assertEquals(WRONG_SECOND_FACTOR_CODE, codeFor("body.code"))
        assertEquals("validation_failed", codeFor("body.method"))
    }
}

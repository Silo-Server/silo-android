package org.siloserver.silo.repository

import kotlin.test.assertTrue
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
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
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.auth.PasswordLoginFailure
import org.siloserver.silo.model.auth.SECOND_FACTOR_REQUIRED
import org.siloserver.silo.model.auth.SecondFactorAnswer
import org.siloserver.silo.model.auth.SecondFactorMethod
import org.siloserver.silo.model.auth.SecondFactorStep
import org.siloserver.silo.model.auth.WRONG_SECOND_FACTOR_CODE
import org.siloserver.silo.network.AccountSessionExpectation
import org.siloserver.silo.network.AccountSignIn
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.SiloAuthPlugin
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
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

    private inner class Fixture(
        scope: TestScope,
        val tokens: TokenManager = TokenManagerImpl(),
        val answer: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ) {
        val sent = mutableListOf<Pair<String, String>>()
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

    /** The sign-in screen read it already, also that an older server has none: a password waits for nothing. */
    @Test
    fun aPasswordUsesWhatTheScreenReadAhead() = runTest {
        for (known in listOf(true, false)) {
            val f = Fixture(this) {
                when {
                    !it.url.encodedPath.endsWith("/capability") -> problem(401, "invalid_credentials")
                    known -> respond("""{"sign_in":true}""", HttpStatusCode.OK, jsonHeader)
                    else -> respond("", HttpStatusCode.NotFound)
                }
            }
            f.tokens.setServerUrl("https://silo.test")
            f.repository.prepareSecondFactor("https://silo.test/")
            repeat(2) { f.repository.login("u", "p") }
            assertEquals(listOf("/auth/second-factor/capability", "/auth/login", "/auth/login"), f.sent.map { it.first })
            assertEquals(known, "second_factor" in f.sent.last().second)
        }
    }

    /** Another server's answer says nothing about this one. */
    @Test
    fun whatWasReadAheadBelongsToItsServer() = runTest {
        val f = Fixture(this) {
            when {
                !it.url.encodedPath.endsWith("/capability") -> respond(tokenPair, HttpStatusCode.OK, jsonHeader)
                it.url.host == "new.test" -> respond("""{"sign_in":true}""", HttpStatusCode.OK, jsonHeader)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        f.repository.prepareSecondFactor("https://new.test")
        f.tokens.setServerUrl("https://silo.test")
        f.repository.login("u", "p")
        assertFalse("second_factor" in f.sent.last().second)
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

    /** The code is spent by then, so this is no lost connection to try the same code on again. */
    @Test
    fun aSessionThatCannotBeSavedSaysSo() = runTest {
        val real = TokenManagerImpl()
        val full = object : TokenManager by real {
            override suspend fun replaceAccountSession(
                serverId: String?,
                serverUrl: String?,
                accessToken: String,
                refreshToken: String,
                expiresIn: Long,
                profileId: String?,
                profileToken: String?,
                expectedIdentity: AccountSessionExpectation?,
                account: AccountSignIn?,
            ): String? = error("storage is full")
        }
        val f = Fixture(this, full) { respond(tokenPair, HttpStatusCode.OK, jsonHeader) }.signedIn()
        val refused = assertIs<ApiResult.Error>(f.repository.completeSecondFactor(SecondFactorAnswer("totp", "123456", "c1")))
        assertEquals(PasswordLoginFailure.NotSaved, PasswordLoginFailure.of(refused.code, refused.error))
        assertNull(SecondFactorStep(listOf(SecondFactorMethod.Totp), SecondFactorMethod.Totp, "c1").after(refused, 0), "back to the password")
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

    /** The read the screen started goes on while the password waits for it; there is no second one. */
    @Test
    fun aPasswordJoinsTheReadThatIsUnderWay() = runTest {
        val f = Fixture(this) {
            if (it.url.encodedPath.endsWith("/capability")) { delay(500); respond("""{"sign_in":true}""", HttpStatusCode.OK, jsonHeader) }
            else respond(tokenPair, HttpStatusCode.OK, jsonHeader)
        }
        f.tokens.setServerUrl("https://silo.test")
        val opened = launch { f.repository.prepareSecondFactor("https://silo.test") }
        runCurrent()
        f.repository.login("u", "p")
        opened.join()
        assertEquals(listOf("/auth/second-factor/capability", "/auth/login"), f.sent.map { it.first })
        assertTrue("second_factor" in f.sent.last().second)
    }

    @Test
    fun aPasswordWaitsAboutASecondForASlowServer() = runTest {
        var loginAt = 0L
        loginTo(onLogin = { loginAt = testScheduler.currentTime }) { awaitCancellation() }
        assertTrue(loginAt in 1..1_000, "$loginAt ms")
    }

    private suspend fun TestScope.loginTo(onLogin: () -> Unit, capability: suspend MockRequestHandleScope.() -> HttpResponseData) {
        val f = Fixture(this) {
            if (it.url.encodedPath.endsWith("/capability")) capability() else { onLogin(); respond(tokenPair, HttpStatusCode.OK, jsonHeader) }
        }
        f.tokens.setServerUrl("https://silo.test")
        f.repository.login("u", "p")
    }

    /**
     * A server that knows two-step sign-in may answer a login without the
     * member with `local_login_disabled`. Unless the app knows better, that
     * says nothing about passwords.
     */
    @Test
    fun aRefusalWithoutAnAnswerAboutTwoStepSignInIsAskedAgain() = runTest {
        suspend fun signIn(vararg capabilities: suspend MockRequestHandleScope.() -> HttpResponseData): Pair<ApiResult<*>, List<String>> {
            val answers = ArrayDeque(capabilities.toList())
            val f = Fixture(this) {
                when {
                    it.url.encodedPath.endsWith("/capability") -> answers.removeFirst()()
                    "second_factor" in it.body.toByteArray().decodeToString() ->
                        problem(403, SECOND_FACTOR_REQUIRED, ""","second_factor":{"challenge":"c1","methods":["totp"]}""")
                    else -> problem(403, "local_login_disabled")
                }
            }
            f.tokens.setServerUrl("https://silo.test")
            return f.repository.login("u", "p") to f.sent.map { it.first.substringAfterLast('/') }
        }
        val failed: suspend MockRequestHandleScope.() -> HttpResponseData = { respond("", HttpStatusCode.InternalServerError) }
        val never: suspend MockRequestHandleScope.() -> HttpResponseData = { awaitCancellation() }
        val yes: suspend MockRequestHandleScope.() -> HttpResponseData = { respond("""{"sign_in":true}""", HttpStatusCode.OK, jsonHeader) }
        val no: suspend MockRequestHandleScope.() -> HttpResponseData = { respond("""{"sign_in":false}""", HttpStatusCode.OK, jsonHeader) }

        val (asked, calls) = signIn(failed, yes)
        assertEquals("c1", assertIs<ApiResult.Error>(asked).secondFactor?.challenge)
        assertEquals(listOf("capability", "login", "capability", "login"), calls)
        assertIs<ApiResult.NetworkError>(signIn(failed, failed).first)
        assertIs<ApiResult.NetworkError>(signIn(never, never).first)
        assertEquals("local_login_disabled", assertIs<ApiResult.Error>(signIn(failed, no).first).error)
        assertEquals("local_login_disabled", assertIs<ApiResult.Error>(signIn(no).first).error)
    }
}

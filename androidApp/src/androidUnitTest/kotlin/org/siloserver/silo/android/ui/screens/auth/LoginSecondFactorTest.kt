package org.siloserver.silo.android.ui.screens.auth

import androidx.lifecycle.viewModelScope
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.siloserver.silo.android.auth.InMemoryAccountChoiceStore
import org.siloserver.silo.android.auth.InMemoryPendingNativeSignInStore
import org.siloserver.silo.android.auth.NativeSignInCompleter
import org.siloserver.silo.android.auth.NativeSignInCoordinator
import org.siloserver.silo.android.auth.PendingNativeSignIn
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.uiText
import org.siloserver.silo.model.auth.SecondFactorMethod
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.api.DefaultExternalSignInApi
import org.siloserver.silo.network.api.DefaultServerIdentityApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.AuthRepository
import org.siloserver.silo.repository.ExternalSignInRepository
import org.siloserver.silo.repository.ServerIdentityRepository

/** The phone's code step after an accepted password. */
@OptIn(ExperimentalCoroutinesApi::class)
class LoginSecondFactorTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private inner class Fixture(scope: TestScope) {
        val tokens = TokenManagerImpl()
        val codes = mutableListOf<CompletableDeferred<Pair<HttpStatusCode, String>>>()
        private var logins = 0
        private val client = HttpClient(MockEngine) {
            engine {
                this.dispatcher = this@LoginSecondFactorTest.dispatcher
                addHandler { request ->
                    val (status, body) = when (request.url.encodedPath.removePrefix("/api/v2/auth/")) {
                        "second-factor/capability" -> HttpStatusCode.OK to """{"sign_in":true}"""
                        "login" -> HttpStatusCode.Forbidden to
                            """{"type":"https://siloserver.org/docs/api/v2/problems/second_factor_required","title":"Refused","status":403,"instance":"urn:test","second_factor":{"challenge":"c${++logins}","methods":["totp","recovery_code"]}}"""
                        "login/second-factor" -> CompletableDeferred<Pair<HttpStatusCode, String>>().also(codes::add).await()
                        else -> HttpStatusCode.NotFound to ""
                    }
                    respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }
            install(ContentNegotiation) { json(SiloJson) }
        }
        val vm = LoginViewModel(
            AuthRepository(AuthApi(client, ApiV2Gate.Unrestricted), tokens),
            ExternalSignInRepository(DefaultExternalSignInApi(client, ApiV2Gate.Unrestricted)),
            NoServers,
            ServerIdentityRepository(NoServers, DefaultServerIdentityApi(client)),
            NativeSignInCoordinator(InMemoryPendingNativeSignInStore(), NoCompleter, scope.backgroundScope, InMemoryAccountChoiceStore()),
            tokens,
        )
        val state get() = vm.uiState.value

        fun close() { vm.viewModelScope.cancel(); client.close() }
    }

    private fun onTheStep(test: suspend TestScope.(Fixture) -> Unit) = runTest(dispatcher) {
        val f = Fixture(this)
        f.tokens.setServerUrl("https://silo.test")
        try { signIn(f); test(f) } finally { f.close() }
    }

    private fun TestScope.signIn(f: Fixture) {
        f.vm.onUsernameChanged("user"); f.vm.onPasswordChanged("password"); f.vm.onLoginClick()
        advanceUntilIdle()
        assertNotNull(f.state.secondFactor)
    }

    private fun TestScope.send(f: Fixture, code: String = "123456") {
        f.vm.onSecondFactorCodeChanged(code); f.vm.onSecondFactorSubmit(); f.vm.onSecondFactorSubmit()
        advanceUntilIdle()
    }

    private val signedIn = HttpStatusCode.OK to
        """{"access_token":"access","refresh_token":"refresh","expires_in":3600,"user":{"id":"1","username":"user","email":"u@example.test","role":"user"}}"""

    @Test
    fun aCodeIsSentOnceAndSignsIn() = onTheStep { f ->
        assertEquals("", f.state.password, "the challenge stands in for the password")
        assertFalse(f.state.loginSuccess)
        send(f)
        assertEquals(1, f.codes.size)
        f.codes.single().complete(signedIn); advanceUntilIdle()
        assertTrue(f.state.loginSuccess)
        assertNull(f.state.secondFactor)
        assertEquals("access", f.tokens.getAccessToken())
    }

    @Test
    fun anAnswerAfterLeavingSignsNobodyIn() = onTheStep { f ->
        send(f)
        f.vm.onSecondFactorLeave()
        f.codes.single().complete(signedIn); advanceUntilIdle()
        assertNull(f.tokens.getAccessToken())
        assertFalse(f.state.loginSuccess)
        assertNull(f.state.error, "leaving was the person's choice")

        // Nor may a late answer touch the step of the next sign-in.
        signIn(f)
        assertNotNull(f.state.secondFactor)
        assertNull(f.tokens.getAccessToken())
    }

    @Test
    fun aSpentChallengeGoesBackToThePasswordForm() = onTheStep { f ->
        send(f)
        f.codes.single().complete(HttpStatusCode.Unauthorized to """{"type":"https://siloserver.org/docs/api/v2/problems/challenge_invalid","title":"Refused","status":401,"instance":"urn:test"}"""); advanceUntilIdle()
        assertNull(f.state.secondFactor)
        assertEquals("user", f.state.username)
        assertEquals(uiText(CommonR.string.signIn_twoStep_startAgain), f.state.error)
    }

    @Test
    fun aRecoveryCodeSaysItIsUsedUpBeforeGoingOn() = onTheStep { f ->
        f.vm.onSecondFactorMethod(SecondFactorMethod.RecoveryCode)
        send(f, "abcd-efgh")
        f.codes.single().complete(signedIn); advanceUntilIdle()
        assertEquals("access", f.tokens.getAccessToken())
        assertTrue(f.state.recoveryCodeUsed)
        assertFalse(f.state.loginSuccess)
        f.vm.onRecoveryCodeUsedSeen(); advanceUntilIdle()
        assertTrue(f.state.loginSuccess)
        assertFalse(f.state.recoveryCodeUsed)
    }

    private object NoCompleter : NativeSignInCompleter {
        override suspend fun signIn(pending: PendingNativeSignIn, code: String) = error("no provider sign-in here")
        override suspend fun link(pending: PendingNativeSignIn, code: String): ApiResult<Unit> = error("no linking here")
    }

    private object NoServers : ServerRegistry {
        override val entries = MutableStateFlow(emptyList<ServerEntry>())
        override val activeServerId = MutableStateFlow<String?>(null)
        override val activeEntry = MutableStateFlow<ServerEntry?>(null)
        override suspend fun addOrUpdate(url: String, fetchedName: String?) = error("unused")
        override suspend fun rename(serverId: String, userOverrideName: String?) = Unit
        override suspend fun setFetchedName(serverId: String, fetchedName: String?) = Unit
        override suspend fun setProfileId(serverId: String, profileId: String?) = Unit
        override suspend fun remove(serverId: String) = Unit
        override suspend fun signOut(serverId: String) = Unit
        override suspend fun switchTo(serverId: String) = Unit
        override suspend fun touchActive() = Unit
    }
}

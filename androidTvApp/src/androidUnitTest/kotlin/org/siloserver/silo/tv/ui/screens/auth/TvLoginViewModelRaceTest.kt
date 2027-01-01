package org.siloserver.silo.tv.ui.screens.auth

import org.siloserver.silo.network.apiv2.ApiV2Gate

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.siloserver.silo.model.auth.DeviceLoginDecisionResponse
import org.siloserver.silo.model.auth.DeviceLoginLookupResponse
import org.siloserver.silo.model.auth.DeviceLoginPollResponse
import org.siloserver.silo.model.auth.DeviceLoginStartResponse
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.uiText
import org.siloserver.silo.model.auth.SecondFactorMethod
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.SiloAuthPlugin
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.api.DeviceLoginApi
import org.siloserver.silo.repository.AuthRepository
import org.siloserver.silo.repository.DeviceLoginRepository
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.AccountSessionExpectation
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class TvLoginViewModelRaceTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDown() {
        createdViewModels.forEach { it.viewModelScope.cancel() }
        createdViewModels.clear()
        Dispatchers.resetMain()
    }

    // Cancel viewModelScope coroutines BEFORE resetting Main: a coroutine
    // still parked on Dispatchers.Main when a later test class calls
    // setMain throws IllegalStateException from TestMainDispatcher — the
    // CI-only cross-class flake that failed the v0.3.4 tag build.
    private val createdViewModels = mutableListOf<androidx.lifecycle.ViewModel>()

    private fun <T : androidx.lifecycle.ViewModel> track(viewModel: T): T {
        createdViewModels += viewModel
        return viewModel
    }

    @Test
    fun credentialCompletionAfterQrApprovalDoesNotOverwriteQrTokens() = runTest(dispatcher) {
        val tokenManager = RecordingTokenStore()
        val releaseCredentialLogin = CompletableDeferred<Unit>()
        val credentialLoginStarted = CompletableDeferred<Unit>()
        val deviceApi = ControlledDeviceLoginApi()
        val viewModel = track(TvLoginViewModel(
            authRepository = AuthRepository(
                authApi = AuthApi(loginClient(tokenManager, releaseCredentialLogin, credentialLoginStarted), ApiV2Gate.Unrestricted),
                tokenManager = tokenManager,
            ),
            tokenManager = tokenManager,
            deviceLogin = DeviceLoginRepository(deviceApi),
        ))
        advanceUntilIdle()

        viewModel.onUsernameChanged("jim")
        viewModel.onPasswordChanged("Amsterdam123!")
        viewModel.onLoginClick()
        advanceUntilIdle()
        awaitCredentialLoginStarted(credentialLoginStarted)

        deviceApi.completePoll(
            DeviceLoginPollResponse(
                status = "approved",
                accessToken = "qr-access",
                refreshToken = "qr-refresh",
                expiresIn = 3600,
            ),
        )
        advanceUntilIdle()
        assertEquals("qr-access", tokenManager.accessToken)

        releaseCredentialLogin.complete(Unit)
        advanceUntilIdle()

        assertEquals("qr-access", tokenManager.accessToken)
        assertEquals(listOf("qr-access"), tokenManager.savedAccessTokens)
    }

    @Test
    fun identityChangeAtCredentialInstallReleasesAttemptAndAllowsRetry() = installRace(false)

    @Test
    fun identityChangeAtQrInstallReleasesAttemptAndAllowsCredentialRetry() = installRace(true)

    private fun installRace(qr: Boolean) = runTest(dispatcher) {
        val actualTokens = TokenManagerImpl()
        actualTokens.setServerUrl("https://silo.test")
        val installing = CompletableDeferred<Unit>()
        val releaseInstall = CompletableDeferred<Unit>()
        var pauseInstall = true
        // Stop at the ViewModel's install call, after loginForTokens accepted its scope.
        // The real store's atomic identity barrier decides whether installation is allowed.
        val tokens = object : TokenManager by actualTokens {
            override suspend fun replaceAccountSession(
                serverId: String?, serverUrl: String?, accessToken: String, refreshToken: String,
                expiresIn: Long, profileId: String?, profileToken: String?,
                expectedIdentity: AccountSessionExpectation?,
                account: org.siloserver.silo.network.AccountSignIn?,
            ): String? {
                if (pauseInstall) {
                    pauseInstall = false
                    installing.complete(Unit)
                    releaseInstall.await()
                }
                return actualTokens.replaceAccountSession(serverId, serverUrl, accessToken, refreshToken,
                    expiresIn, profileId, profileToken, expectedIdentity, account)
            }
        }
        val deviceApi = ControlledDeviceLoginApi()
        val client = loginClient(tokens, CompletableDeferred(Unit), CompletableDeferred())
        val viewModel = track(TvLoginViewModel(
            AuthRepository(AuthApi(client, ApiV2Gate.Unrestricted), tokens), tokens, DeviceLoginRepository(deviceApi),
        ))
        viewModel.onUsernameChanged("jim")
        viewModel.onPasswordChanged("password")
        advanceUntilIdle()
        if (qr) {
            deviceApi.completePoll(DeviceLoginPollResponse(status = "approved",
                accessToken = "qr-access", refreshToken = "qr-refresh", expiresIn = 3600))
        } else {
            viewModel.onLoginClick()
        }
        advanceUntilIdle()
        withContext(Dispatchers.Default) { withTimeout(5_000) { installing.await() } }
        actualTokens.replaceAccountSession(accessToken = "newer-access",
            refreshToken = "newer-refresh", expiresIn = 3600)
        releaseInstall.complete(Unit)
        advanceUntilIdle()
        assertEquals("newer-access", actualTokens.getAccessToken())
        assertEquals("newer-refresh", actualTokens.getRefreshToken())
        assertFalse(viewModel.uiState.value.isLoading)
        assertFalse(viewModel.uiState.value.loginSuccess)
        assertEquals(TvLoginError.IdentityChanged, viewModel.uiState.value.error)
        if (qr) {
            // #422: the QR card must not claim "Signed in" when the install lost the race.
            assertEquals(TvSignInStatus.CouldntFinish, viewModel.deviceSignIn.value.status)
        }

        viewModel.onLoginClick()
        advanceUntilIdle()
        withContext(Dispatchers.Default) { withTimeout(5_000) { viewModel.uiState.first { it.loginSuccess } } }
        assertTrue(viewModel.uiState.value.loginSuccess)
        assertFalse(viewModel.uiState.value.isLoading)
        assertEquals("credential-access", actualTokens.getAccessToken())
        client.close()
    }

    /** The QR poll started by `init` is still waiting when the password goes in. */
    @Test
    fun passwordSignInSucceedsWhileQrPollIsRunning() = runTest(dispatcher) {
        val tokenManager = RecordingTokenStore()
        val client = loginClient(tokenManager, CompletableDeferred(Unit), CompletableDeferred())
        val deviceApi = ControlledDeviceLoginApi()
        val viewModel = track(TvLoginViewModel(
            AuthRepository(AuthApi(client, ApiV2Gate.Unrestricted), tokenManager), tokenManager, DeviceLoginRepository(deviceApi),
        ))
        advanceUntilIdle()
        assertTrue(deviceApi.polling, "the QR device-login poll should be waiting")

        viewModel.onUsernameChanged("jim")
        viewModel.onPasswordChanged("password")
        viewModel.onLoginClick()
        advanceUntilIdle()
        withContext(Dispatchers.Default) {
            withTimeout(5_000) { viewModel.uiState.first { !it.isLoading } }
        }
        client.close()

        assertTrue(viewModel.uiState.value.loginSuccess)
        assertEquals(null, viewModel.uiState.value.error)
        assertEquals(listOf("credential-access"), tokenManager.savedAccessTokens)
    }

    private var codesSent = 0

    private fun codeStep(answer: CompletableDeferred<Pair<HttpStatusCode, String>>, tokens: TokenManager, deviceApi: ControlledDeviceLoginApi): TvLoginViewModel {
        val client = HttpClient(MockEngine) {
            engine {
                dispatcher = this@TvLoginViewModelRaceTest.dispatcher
                addHandler { request ->
                    val (status, body) = when (request.url.encodedPath.removePrefix("/api/v2/auth/")) {
                        "second-factor/capability" -> HttpStatusCode.OK to """{"sign_in":true}"""
                        "login" -> HttpStatusCode.Forbidden to
                            """{"type":"https://siloserver.org/docs/api/v2/problems/second_factor_required","title":"Refused","status":403,"instance":"urn:test","second_factor":{"challenge":"c1","methods":["totp","recovery_code"]}}"""
                        "login/second-factor" -> {
                            codesSent++
                            answer.await()
                        }
                        else -> HttpStatusCode.NotFound to ""
                    }
                    respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }
            install(ContentNegotiation) { json(SiloJson) }
        }
        return track(TvLoginViewModel(AuthRepository(AuthApi(client, ApiV2Gate.Unrestricted), tokens), tokens, DeviceLoginRepository(deviceApi)))
    }

    private fun kotlinx.coroutines.test.TestScope.openCodeStep(viewModel: TvLoginViewModel) {
        advanceUntilIdle()
        viewModel.onUsernameChanged("jim")
        viewModel.onPasswordChanged("password")
        viewModel.onLoginClick()
        advanceUntilIdle()
        assertEquals("", viewModel.uiState.value.password)
    }

    private fun kotlinx.coroutines.test.TestScope.sendCode(viewModel: TvLoginViewModel) {
        openCodeStep(viewModel)
        viewModel.onSecondFactorCodeChanged("123456")
        viewModel.onSecondFactorSubmit()
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.secondFactor!!.submitting)
    }

    @Test
    fun aCodeAnsweredAfterLeavingTheStepSignsNobodyIn() = runTest(dispatcher) {
        val tokens = RecordingTokenStore()
        val answer = CompletableDeferred<Pair<HttpStatusCode, String>>()
        val viewModel = codeStep(answer, tokens, ControlledDeviceLoginApi())
        sendCode(viewModel)
        viewModel.onSecondFactorLeave()
        answer.complete(HttpStatusCode.OK to credentialLoginJson("late", "late-r"))
        advanceUntilIdle()
        assertEquals(emptyList(), tokens.savedAccessTokens)
        assertFalse(viewModel.uiState.value.loginSuccess)
        assertFalse(viewModel.uiState.value.signingIn)
    }

    @Test
    fun aPhoneApprovalWinsOverAWaitingCode() = runTest(dispatcher) {
        val tokens = RecordingTokenStore()
        val answer = CompletableDeferred<Pair<HttpStatusCode, String>>()
        val deviceApi = ControlledDeviceLoginApi()
        val viewModel = codeStep(answer, tokens, deviceApi)
        sendCode(viewModel)
        deviceApi.completePoll(DeviceLoginPollResponse(status = "approved", accessToken = "qr-access", refreshToken = "qr-refresh", expiresIn = 3600))
        advanceUntilIdle()
        answer.complete(HttpStatusCode.OK to credentialLoginJson("late", "late-r"))
        advanceUntilIdle()
        assertEquals(listOf("qr-access"), tokens.savedAccessTokens)
        assertTrue(viewModel.uiState.value.loginSuccess)
    }

    /** The other order: the approval is in before the code is sent, so a recovery code must not be spent. */
    @Test
    fun aCodeIsNotSentOnceAPhoneApproved() = runTest(dispatcher) {
        val saved = RecordingTokenStore()
        val saving = CompletableDeferred<Unit>()
        val tokens = object : TokenManager by saved {
            override suspend fun replaceAccountSession(
                serverId: String?, serverUrl: String?, accessToken: String, refreshToken: String,
                expiresIn: Long, profileId: String?, profileToken: String?,
                expectedIdentity: AccountSessionExpectation?,
                account: org.siloserver.silo.network.AccountSignIn?,
            ): String? {
                saving.await()
                return saved.replaceAccountSession(serverId, serverUrl, accessToken, refreshToken,
                    expiresIn, profileId, profileToken, expectedIdentity, account)
            }
        }
        val deviceApi = ControlledDeviceLoginApi()
        val viewModel = codeStep(CompletableDeferred(HttpStatusCode.OK to credentialLoginJson("late", "late-r")), tokens, deviceApi)
        openCodeStep(viewModel)
        viewModel.onSecondFactorMethod(SecondFactorMethod.RecoveryCode)
        viewModel.onSecondFactorCodeChanged("abcd-efgh")
        deviceApi.completePoll(DeviceLoginPollResponse(status = "approved", accessToken = "qr-access", refreshToken = "qr-refresh", expiresIn = 3600))
        runCurrent()
        viewModel.onSecondFactorSubmit()
        runCurrent()
        assertEquals(0, codesSent, "while the approval is being saved")

        saving.complete(Unit)
        runCurrent()
        assertEquals(TvSignInStatus.SignedIn, viewModel.deviceSignIn.value.status)
        assertFalse(viewModel.uiState.value.loginSuccess, "\"Signed in\" is still showing")
        assertEquals(null, viewModel.uiState.value.secondFactor)
        viewModel.onSecondFactorSubmit()
        advanceUntilIdle()
        assertEquals(0, codesSent)
        assertEquals(listOf("qr-access"), saved.savedAccessTokens)
        assertTrue(viewModel.uiState.value.loginSuccess)
    }

    @Test
    fun aRecoveryCodeSignsInAndSaysItIsUsedUpFirst() = runTest(dispatcher) {
        val tokens = RecordingTokenStore()
        val viewModel = codeStep(CompletableDeferred(HttpStatusCode.OK to credentialLoginJson("access", "refresh")), tokens, ControlledDeviceLoginApi())
        openCodeStep(viewModel)
        viewModel.onSecondFactorMethod(SecondFactorMethod.RecoveryCode)
        viewModel.onSecondFactorCodeChanged("abcd-efgh")
        viewModel.onSecondFactorSubmit()
        advanceUntilIdle()
        assertEquals(listOf("access"), tokens.savedAccessTokens)
        assertTrue(viewModel.uiState.value.recoveryCodeUsed)
        assertFalse(viewModel.uiState.value.loginSuccess)
        viewModel.onRecoveryCodeUsedSeen()
        assertTrue(viewModel.uiState.value.loginSuccess)
    }

    @Test
    fun aSpentChallengeGoesBackToTheForm() = runTest(dispatcher) {
        val answer = CompletableDeferred<Pair<HttpStatusCode, String>>()
        val viewModel = codeStep(answer, RecordingTokenStore(), ControlledDeviceLoginApi())
        sendCode(viewModel)
        answer.complete(HttpStatusCode.Unauthorized to """{"type":"https://siloserver.org/docs/api/v2/problems/challenge_invalid","title":"Refused","status":401,"instance":"urn:test"}""")
        advanceUntilIdle()
        assertEquals(null, viewModel.uiState.value.secondFactor)
        assertEquals("jim", viewModel.uiState.value.username)
        assertEquals(TvLoginError.Server(uiText(CommonR.string.signIn_twoStep_startAgain)), viewModel.uiState.value.error)
    }

    /**
     * The server didn't say in time whether it asks for codes and refused the
     * password, so the TV reads that again: Back during that read ends the password.
     */
    @Test
    fun goingBackToThePhoneCodeTakesThePasswordBack() = runTest(dispatcher) {
        val tokens = RecordingTokenStore()
        val deviceApi = ControlledDeviceLoginApi()
        val secondRead = CompletableDeferred<Unit>()
        var reads = 0
        var logins = 0
        val client = HttpClient(MockEngine) {
            engine {
                dispatcher = this@TvLoginViewModelRaceTest.dispatcher
                addHandler { request ->
                    val (status, body) = when (request.url.encodedPath.removePrefix("/api/v2/auth/")) {
                        "second-factor/capability" -> if (reads++ == 0) {
                            HttpStatusCode.InternalServerError to ""
                        } else {
                            secondRead.await()
                            HttpStatusCode.OK to """{"sign_in":true}"""
                        }
                        "login" -> HttpStatusCode.Forbidden to if (logins++ == 0) {
                            """{"type":"https://siloserver.org/docs/api/v2/problems/local_login_disabled","title":"Refused","status":403,"instance":"urn:test"}"""
                        } else {
                            """{"type":"https://siloserver.org/docs/api/v2/problems/second_factor_required","title":"Refused","status":403,"instance":"urn:test","second_factor":{"challenge":"c1","methods":["totp"]}}"""
                        }
                        else -> HttpStatusCode.NotFound to ""
                    }
                    respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }
            install(ContentNegotiation) { json(SiloJson) }
        }
        val viewModel = track(TvLoginViewModel(AuthRepository(AuthApi(client, ApiV2Gate.Unrestricted), tokens), tokens, DeviceLoginRepository(deviceApi)))
        advanceUntilIdle()
        viewModel.onUsernameChanged("jim")
        viewModel.onPasswordChanged("password")
        viewModel.onLoginClick()
        runCurrent()
        assertEquals(2 to 1, reads to logins, "the password waits for the second read")

        viewModel.restartDeviceLogin()
        secondRead.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, logins, "the password isn't sent again")
        assertEquals(null, viewModel.uiState.value.secondFactor)
        assertEquals(null, viewModel.uiState.value.error)
        assertFalse(viewModel.uiState.value.signingIn)
        deviceApi.completePoll(DeviceLoginPollResponse(status = "approved", accessToken = "qr-access", refreshToken = "qr-refresh", expiresIn = 3600))
        advanceUntilIdle()
        assertEquals(listOf("qr-access"), tokens.savedAccessTokens)
        assertTrue(viewModel.uiState.value.loginSuccess)
    }

    private fun loginClient(
        tokenManager: TokenManager,
        releaseCredentialLogin: CompletableDeferred<Unit>,
        credentialLoginStarted: CompletableDeferred<Unit>,
    ) = HttpClient(MockEngine) {
        engine {
            addHandler { request ->
                if (request.url.encodedPath.endsWith("/second-factor/capability")) return@addHandler respond("", HttpStatusCode.NotFound)
                credentialLoginStarted.complete(Unit)
                releaseCredentialLogin.await()
                respond(
                    content = credentialLoginJson("credential-access", "credential-refresh"),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }
        }
        install(ContentNegotiation) { json(SiloJson) }
        install(SiloAuthPlugin) { this.tokenManager = tokenManager }
    }
}

private suspend fun awaitCredentialLoginStarted(started: CompletableDeferred<Unit>) {
    withContext(Dispatchers.Default) {
        withTimeout(1_000) { started.await() }
    }
}

private class ControlledDeviceLoginApi : DeviceLoginApi {
    override suspend fun startDeviceLoginAt(serverUrl: String, deviceName: String?, devicePlatform: String?) = startDeviceLogin(deviceName, devicePlatform)
    override suspend fun pollDeviceLoginAt(serverUrl: String, deviceCode: String) = pollDeviceLogin(deviceCode)

    private val pollResult = CompletableDeferred<ApiResult<DeviceLoginPollResponse>>()

    override suspend fun startDeviceLogin(
        deviceName: String?,
        devicePlatform: String?,
    ): ApiResult<DeviceLoginStartResponse> = ApiResult.Success(
        DeviceLoginStartResponse(
            deviceCode = "device-code",
            userCode = "USER-CODE",
            matchCode = "1234",
            verificationUri = "https://silo.test/activate",
            verificationUriComplete = "https://silo.test/activate?code=USER-CODE",
            expiresAt = "2030-01-01T00:00:00Z",
            expiresIn = 600,
            interval = 1,
            deviceName = deviceName.orEmpty(),
            devicePlatform = devicePlatform.orEmpty(),
        ),
    )

    var polling = false
        private set

    override suspend fun pollDeviceLogin(deviceCode: String): ApiResult<DeviceLoginPollResponse> {
        polling = true
        return pollResult.await()
    }

    fun completePoll(response: DeviceLoginPollResponse) {
        pollResult.complete(ApiResult.Success(response))
    }

    override suspend fun lookupDeviceLogin(token: String?, code: String?): ApiResult<DeviceLoginLookupResponse> =
        error("Not used")

    override suspend fun approveDeviceLogin(token: String?, code: String?): ApiResult<DeviceLoginDecisionResponse> =
        error("Not used")

    override suspend fun denyDeviceLogin(token: String?, code: String?): ApiResult<DeviceLoginDecisionResponse> =
        error("Not used")
}

private class RecordingTokenStore : TokenManager {
    private var accountGeneration = 0L
    // A new fence instance per capture, as D8-desugared code builds on device. The JVM
    // caches the default non-capturing lambda, which hid a `==` comparison bug (#364).
    override suspend fun captureAccountSessionExpectation() = org.siloserver.silo.network.AccountSessionExpectation(
        accountGeneration, getCurrentServerId(), getServerUrl(),
        installationAllowed = object : () -> Boolean { override fun invoke() = true },
    )
    override suspend fun replaceAccountSession(serverId: String?, serverUrl: String?, accessToken: String, refreshToken: String,
        expiresIn: Long, profileId: String?, profileToken: String?, expectedIdentity: org.siloserver.silo.network.AccountSessionExpectation?) {
        if (expectedIdentity != null && expectedIdentity.generation != accountGeneration) {
            throw org.siloserver.silo.network.AccountSessionChangedException()
        }
        accountGeneration++
        if (serverId != null) switchActiveServer(serverId)
        if (serverUrl != null) setServerUrl(serverUrl)
        saveTokens(accessToken, refreshToken, expiresIn)
    }

    val savedAccessTokens = mutableListOf<String>()
    var accessToken: String? = null
    private var refreshToken: String? = null
    private var serverUrl: String = "https://silo.test"
    override val sessionExpired = MutableSharedFlow<Unit>()
    override suspend fun getAccessToken(): String? = accessToken
    override suspend fun getRefreshToken(): String? = refreshToken
    override suspend fun saveTokens(accessToken: String, refreshToken: String, expiresIn: Long) {
        this.accessToken = accessToken
        this.refreshToken = refreshToken
        savedAccessTokens += accessToken
    }
    override suspend fun clearTokens() {
        accessToken = null
        refreshToken = null
    }
    override suspend fun invalidateSession() = Unit
    override suspend fun getProfileId(): String? = null
    override suspend fun setProfileId(profileId: String?) = Unit
    override suspend fun getProfileToken(): String? = null
    override suspend fun setProfileToken(token: String?) = Unit
    override suspend fun getServerUrl(): String = serverUrl
    override suspend fun setServerUrl(url: String) {
        serverUrl = url
    }
    override suspend fun getCurrentServerId(): String? = null
    override suspend fun switchActiveServer(serverId: String?) = Unit
    override suspend fun signOutCurrentServer() = Unit
}

private fun credentialLoginJson(accessToken: String, refreshToken: String): String = """
    {
      "access_token": "$accessToken",
      "refresh_token": "$refreshToken",
      "expires_in": 3600,
      "user": {
        "id": "1",
        "username": "jim",
        "email": "jim@example.com",
        "role": "user",
        "download_allowed": true
      }
    }
""".trimIndent()

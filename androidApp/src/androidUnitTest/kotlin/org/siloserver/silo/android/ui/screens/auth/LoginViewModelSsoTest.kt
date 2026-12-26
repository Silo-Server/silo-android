package org.siloserver.silo.android.ui.screens.auth

import androidx.lifecycle.viewModelScope
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.siloserver.silo.android.auth.InMemoryAccountChoiceStore
import org.siloserver.silo.android.auth.InMemoryPendingNativeSignInStore
import org.siloserver.silo.android.auth.NativeSignInCallback
import org.siloserver.silo.android.auth.NativeSignInCompleter
import org.siloserver.silo.android.auth.NativeSignInCoordinator
import org.siloserver.silo.android.auth.NativeSignInPurpose
import org.siloserver.silo.android.auth.NativeSignInStart
import org.siloserver.silo.android.auth.PendingNativeSignIn
import org.siloserver.silo.model.auth.AccountIdentities
import org.siloserver.silo.model.auth.AccountIdentity
import org.siloserver.silo.model.auth.AccountIdentityLinkTicket
import org.siloserver.silo.model.auth.ExternalSignInCapabilities
import org.siloserver.silo.model.auth.LoginResponse
import org.siloserver.silo.model.auth.NetworkIdentity
import org.siloserver.silo.model.auth.OAuthHandshakeCapabilities
import org.siloserver.silo.model.auth.SignInProvider
import org.siloserver.silo.model.auth.SignInProviders
import org.siloserver.silo.model.auth.User
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.api.ExternalSignInApi
import org.siloserver.silo.network.api.ServerConnections
import org.siloserver.silo.network.api.ServerIdentityApi
import org.siloserver.silo.network.api.ServerIdentityProbe
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.AuthRepository
import org.siloserver.silo.repository.ExternalSignInRepository
import org.siloserver.silo.repository.ServerIdentityRepository
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The phone sign-in screen's provider paths: discovery, starting a flow, and the flow's result. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
@OptIn(ExperimentalCoroutinesApi::class)
class LoginViewModelSsoTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private val keycloak = SignInProvider(
        "plugin:5:oidc", "Keycloak", SignInProvider.Mode.OAuth, false, null, "5",
        "/api/v2/auth/oauth/5/native/start",
    )
    private val native = OAuthHandshakeCapabilities(available = true, native = true, linking = true, selectAccount = true)
    private val tailscale = SignInProvider(
        "plugin:7:tailscale", "Tailscale", SignInProvider.Mode.Network, false, null, "7", null,
        networkSignInPath = "/api/v2/auth/network/7/sign-in",
        networkIdentity = NetworkIdentity("Alice Example", "alice@example.test"),
    )

    private class Fixture(
        scope: CoroutineScope,
        serverUrl: String,
        var providers: ApiResult<SignInProviders>,
        var handshake: ApiResult<OAuthHandshakeCapabilities>,
        var identity: ServerIdentityProbe,
    ) {
        val tokens = TokenManagerImpl()
        val registry = OneServerRegistry(ServerEntry(id = "a", url = serverUrl))
        val store = InMemoryPendingNativeSignInStore()
        val completer = SignsIn()
        val coordinator = NativeSignInCoordinator(store, completer, scope, InMemoryAccountChoiceStore())
        private val http = HttpClient(MockEngine { respondError(HttpStatusCode.ServiceUnavailable) })
        val authRepository = AuthRepository(AuthApi(http, ApiV2Gate.Unrestricted), tokens)

        /** What the network sign-in answers, and where each one was sent (saved base, path). */
        var networkAnswer: ApiResult<LoginResponse> = ApiResult.Error(403, "network_identity_required", "")
        val networkCalls = mutableListOf<Pair<String, String>>()
        val api = object : ExternalSignInApi {
            override suspend fun listProviders(serverUrl: String) = providers
            override suspend fun oauthCapabilities(serverUrl: String) = handshake
            override suspend fun externalSignInCapabilities(scope: AuthScopeSnapshot): ApiResult<ExternalSignInCapabilities> = TODO()
            override suspend fun completeOAuthLogin(serverUrl: String, code: String, codeVerifier: String): ApiResult<LoginResponse> = TODO()
            override suspend fun listIdentities(scope: AuthScopeSnapshot): ApiResult<AccountIdentities> = TODO()
            override suspend fun deleteIdentity(scope: AuthScopeSnapshot, identityId: String): ApiResult<Unit> = TODO()
            override suspend fun createLinkTicket(scope: AuthScopeSnapshot, installationId: String, password: String):
                ApiResult<AccountIdentityLinkTicket> = TODO()
            override suspend fun completeLink(scope: AuthScopeSnapshot, code: String, codeVerifier: String): ApiResult<Unit> = TODO()
            override suspend fun linkWithCredentials(
                scope: AuthScopeSnapshot,
                installationId: String,
                password: String,
                username: String,
                directoryPassword: String,
            ): ApiResult<AccountIdentity> = TODO()
            override suspend fun signInWithNetworkIdentity(serverUrl: String, signInPath: String): ApiResult<LoginResponse> {
                networkCalls += serverUrl to signInPath
                return networkAnswer
            }
            override suspend fun linkWithNetwork(scope: AuthScopeSnapshot, installationId: String, password: String):
                ApiResult<AccountIdentity> = TODO()
        }
        val identityApi = object : ServerIdentityApi {
            override suspend fun probeIdentity(serverUrl: String) = identity
            override suspend fun connections(scope: AuthScopeSnapshot): ServerConnections? = null
        }

        suspend fun viewModel(addsAccount: Boolean = false): LoginViewModel {
            tokens.setServerUrl(registry.activeEntry.value!!.url)
            return LoginViewModel(
                authRepository = authRepository,
                externalSignIn = ExternalSignInRepository(api),
                serverRegistry = registry,
                serverIdentities = ServerIdentityRepository(registry, identityApi),
                nativeSignIn = coordinator,
                tokenManager = tokens,
                addsAccount = addsAccount,
            )
        }

        fun close() = http.close()
    }

    private fun TestScope.fixture(
        serverUrl: String = "https://silo.example.test",
        providers: List<SignInProvider> = listOf(keycloak),
        identity: ServerIdentityProbe = ServerIdentityProbe.Identity("srv-1"),
    ) = Fixture(
        scope = backgroundScope,
        serverUrl = serverUrl,
        providers = ApiResult.Success(SignInProviders(providers, passwordLogin = true)),
        handshake = ApiResult.Success(native),
        identity = identity,
    )

    private fun LoginViewModel.close() = viewModelScope.cancel()

    @Test
    fun anUnconfirmedIdentityStartsNothing() = runTest(dispatcher) {
        val f = fixture(identity = ServerIdentityProbe.Unreachable)
        val vm = f.viewModel()
        advanceUntilIdle()
        vm.onProviderClick(keycloak)
        advanceUntilIdle()
        assertNotNull(vm.uiState.value.error)
        assertNull(vm.uiState.value.browserLaunch)
        assertNull(vm.uiState.value.providerBusy)
        assertNull(f.store.load())
        vm.close(); f.close()
    }

    @Test
    fun aSignInResultRoutesOnlyWhileItsSessionIsInstalled() = runTest(dispatcher) {
        val f = fixture()
        val vm = f.viewModel()
        advanceUntilIdle()
        suspend fun finishOne() {
            val start = f.coordinator.begin(
                NativeSignInPurpose.SignIn, "a", "https://silo.example.test", "srv-1", "Keycloak", keycloak.nativeStartPath!!,
            )
            val state = assertIs<NativeSignInStart.Open>(start).url.substringAfter("app_state=").substringBefore('&')
            f.coordinator.finish(
                NativeSignInCallback(code = "c", state = state, server = "srv-1", error = null, link = false, iss = "https://silo.example.test"),
            )
            advanceUntilIdle()
        }
        // Signed out again before the result arrived: nowhere to go.
        finishOne()
        assertFalse(vm.uiState.value.loginSuccess)
        assertFalse(vm.uiState.value.isLoading)

        f.tokens.saveTokens("access", "refresh", 3600)
        finishOne()
        assertTrue(vm.uiState.value.loginSuccess, "this screen's server is active and its session installed")
        vm.onLoginSuccessConsumed()

        // Another saved server became active meanwhile: not this screen's to route.
        f.registry.activeServerId.value = "other"
        finishOne()
        assertFalse(vm.uiState.value.loginSuccess)
        vm.close(); f.close()
    }

    // --- Adding an account while another is open ---

    /**
     * The browser sign-in is left open, Back returns to the open account, and
     * the browser finishes: nobody signs in behind that account's screens.
     */
    @Test
    fun aBrowserSignInFinishedAfterBackSignsNobodyIn() = runTest(dispatcher) {
        val f = fixture()
        f.registry.activeAccountId.value = "alex"
        val vm = f.viewModel(addsAccount = true)
        advanceUntilIdle()
        vm.onProviderClick(keycloak)
        advanceUntilIdle()
        val redirect = NativeSignInCallback(
            code = "c",
            state = vm.uiState.value.browserLaunch!!.substringAfter("app_state=").substringBefore('&'),
            server = "srv-1", error = null, link = false, iss = "https://silo.example.test",
        )
        vm.onBrowserLaunchHandled(opened = true)

        vm.onLeave()
        vm.onUsernameChanged("sam")
        vm.onPasswordChanged("pw")
        vm.onLoginClick()
        assertFalse(vm.uiState.value.isLoading, "the closing form takes nothing more")
        advanceUntilIdle()
        assertTrue(vm.uiState.value.left)

        assertFalse(f.coordinator.finish(redirect))
        assertEquals(0, f.completer.signIns)
        vm.close(); f.close()
    }

    /** The browser finished first: its account is open, so the screen goes on instead of back. */
    @Test
    fun backJustAfterTheBrowserSignedInDoesNotLeave() = runTest(dispatcher) {
        val f = fixture()
        f.registry.activeAccountId.value = "alex"
        val vm = f.viewModel(addsAccount = true)
        advanceUntilIdle()
        f.registry.activeAccountId.value = "sam"
        vm.onLeave()
        advanceUntilIdle()
        assertFalse(vm.uiState.value.left)
        assertFalse(vm.uiState.value.leaving)
        vm.close(); f.close()
    }

    // --- Network identity ("Continue as …") ---

    /**
     * Opened at its Tailscale address, the server lists Tailscale with the
     * device's owner: one tap signs in, with no browser and no password, on
     * the saved base (path prefix included), and the session lands like a
     * password sign-in's.
     */
    @Test
    fun continueAsSignsInWithoutABrowserOnTheSavedBase() = runTest(dispatcher) {
        val f = fixture(serverUrl = "https://silo.tailnet.ts.net/silo", providers = listOf(keycloak, tailscale))
        f.networkAnswer = ApiResult.Success(LoginResponse("net-access", "net-refresh", 3600, User("1", "alice", "a@example.test", "user")))
        val vm = f.viewModel()
        advanceUntilIdle()
        assertEquals(tailscale, vm.uiState.value.networkProvider)
        assertEquals(listOf(keycloak), vm.uiState.value.providers, "the network provider is not a browser sign-in")
        assertTrue(vm.uiState.value.showPasswordForm, "the password form stays")

        vm.onNetworkSignIn()
        assertTrue(vm.uiState.value.networkSignInBusy)
        advanceUntilIdle()
        assertEquals(listOf("https://silo.tailnet.ts.net/silo" to "/api/v2/auth/network/7/sign-in"), f.networkCalls)
        assertTrue(vm.uiState.value.loginSuccess)
        assertFalse(vm.uiState.value.networkSignInBusy)
        assertNull(vm.uiState.value.error)
        assertEquals("net-access", f.tokens.getAccessToken())
        assertEquals("net-refresh", f.tokens.getRefreshToken())
        assertNull(vm.uiState.value.browserLaunch)
        assertNull(f.store.load(), "no native flow was started")
        vm.close(); f.close()
    }

    /** Signs in whatever it is given; the tests look at routing, not redemption. */
    private class SignsIn : NativeSignInCompleter {
        var signIns = 0
        override suspend fun signIn(pending: PendingNativeSignIn, code: String): ApiResult<User> {
            signIns++
            return ApiResult.Success(User("1", "alice", "a@example.test", "user"))
        }
        override suspend fun link(pending: PendingNativeSignIn, code: String): ApiResult<Unit> = ApiResult.Success(Unit)
    }

    private class OneServerRegistry(entry: ServerEntry) : ServerRegistry {
        private val active = MutableStateFlow<ServerEntry?>(entry)
        override val entries: StateFlow<List<ServerEntry>> = MutableStateFlow(listOf(entry))
        override val activeServerId = MutableStateFlow<String?>(entry.id)
        override val activeEntry: StateFlow<ServerEntry?> = active
        override val activeAccountId = MutableStateFlow<String?>(null)
        override val activeAccount = MutableStateFlow<AccountEntry?>(null)
        override suspend fun addOrUpdate(url: String, fetchedName: String?): String = active.value!!.id
        override suspend fun rename(serverId: String, userOverrideName: String?) = Unit
        override suspend fun setFetchedName(serverId: String, fetchedName: String?) = Unit
        override suspend fun setProfileId(serverId: String, profileId: String?) = Unit
        override suspend fun remove(serverId: String) = Unit
        override suspend fun signOut(serverId: String) = Unit
        override suspend fun switchTo(serverId: String) = Unit
        override suspend fun touchActive() = Unit
    }
}

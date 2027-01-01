package org.siloserver.silo.android.ui.screens.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Sign-in and first-admin forms opened for the server "new" while "home"
 * becomes active again: what was typed for one must never reach the other.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NewServerFormTest {
    private val dispatcher = StandardTestDispatcher()
    private val sent = mutableListOf<String>()
    private val client = HttpClient(MockEngine { request ->
        // Read when the form opens; it says nothing about who signs in.
        if (!request.url.encodedPath.endsWith("/second-factor/capability")) sent += request.url.toString()
        respondError(HttpStatusCode.Unauthorized)
    }) { install(ContentNegotiation) { json(SiloJson) } }
    private val discovery = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) }) {
        install(ContentNegotiation) { json(SiloJson) }
    }
    private val tokens = TokenManagerImpl()
    private val servers = Servers()
    private val auth = AuthRepository(AuthApi(client, ApiV2Gate.Unrestricted), tokens, servers)

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest fun tearDown() {
        client.close()
        discovery.close()
        Dispatchers.resetMain()
    }

    @Test
    fun aPasswordTypedForOneServerIsNotSentToAnother() = runTest(dispatcher) {
        signIn().using { vm ->
            servers.switchTo("home")
            vm.onLoginClick()
            assertNotNull(vm.uiState.first { !it.isLoading }.error)
        }
        servers.switchTo("new")
        firstAdmin().using { vm ->
            servers.switchTo("home")
            vm.onCreateAccountClick()
            assertNotNull(vm.uiState.first { !it.isLoading }.error)
        }
        assertEquals(emptyList(), sent)
    }

    @Test
    fun aFormBeingLeftSendsNothing() = runTest(dispatcher) {
        signIn().using { vm ->
            vm.onLeave()
            vm.onLoginClick()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.signInBusy)
        }
        firstAdmin().using { vm ->
            vm.onLeaving()
            vm.onCreateAccountClick()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.busy)
        }
        assertEquals(emptyList(), sent)
    }

    private suspend fun TestScope.signIn(): LoginViewModel {
        servers.switchTo("new")
        return LoginViewModel(
            auth,
            ExternalSignInRepository(DefaultExternalSignInApi(discovery, ApiV2Gate.Unrestricted)),
            servers,
            ServerIdentityRepository(servers, DefaultServerIdentityApi(discovery)),
            NativeSignInCoordinator(InMemoryPendingNativeSignInStore(), NoCompleter, backgroundScope, InMemoryAccountChoiceStore()),
            tokens,
        ).apply {
            onUsernameChanged("alex")
            onPasswordChanged("password")
        }
    }

    private suspend fun firstAdmin(): SetupViewModel {
        servers.switchTo("new")
        return SetupViewModel(auth, servers).apply {
            onUsernameChanged("alex")
            onEmailChanged("alex@example.test")
            onPasswordChanged("password")
        }
    }

    private suspend fun <T : ViewModel> T.using(block: suspend (T) -> Unit) {
        try {
            block(this)
        } finally {
            viewModelScope.cancel()
        }
    }

    private object NoCompleter : NativeSignInCompleter {
        override suspend fun signIn(pending: PendingNativeSignIn, code: String) = error("no provider sign-in here")
        override suspend fun link(pending: PendingNativeSignIn, code: String): ApiResult<Unit> = error("no linking here")
    }

    private inner class Servers : ServerRegistry {
        override val entries = MutableStateFlow(listOf("home", "new").map { ServerEntry(id = it, url = "https://$it.example.test") })
        override val activeServerId = MutableStateFlow<String?>(null)
        override val activeEntry = MutableStateFlow<ServerEntry?>(null)

        override suspend fun switchTo(serverId: String) {
            val entry = entries.value.first { it.id == serverId }
            activeServerId.value = serverId
            activeEntry.value = entry
            tokens.setServerUrl(entry.url)
        }

        override suspend fun addOrUpdate(url: String, fetchedName: String?) = error("unused")
        override suspend fun rename(serverId: String, userOverrideName: String?) = Unit
        override suspend fun setFetchedName(serverId: String, fetchedName: String?) = Unit
        override suspend fun setProfileId(serverId: String, profileId: String?) = Unit
        override suspend fun remove(serverId: String) = Unit
        override suspend fun signOut(serverId: String) = Unit
        override suspend fun touchActive() = Unit
    }
}

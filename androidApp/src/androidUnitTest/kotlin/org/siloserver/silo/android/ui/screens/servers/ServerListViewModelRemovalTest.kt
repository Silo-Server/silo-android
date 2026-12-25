package org.siloserver.silo.android.ui.screens.servers

import android.app.Application
import android.content.Context
import androidx.lifecycle.viewModelScope
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import java.lang.reflect.Proxy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.siloserver.silo.android.auth.ActiveProfileReset
import org.siloserver.silo.android.push.PushRemoval
import org.siloserver.silo.common.profiles.ProfileLaunchPreferences
import org.siloserver.silo.model.profile.ActiveProfileStore
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.EncryptedTokenManagerImpl
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.AccountProfilesRefresher
import org.siloserver.silo.repository.AuthRepository
import org.siloserver.silo.repository.ProfileRepository
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Removing a saved server removes it even when removing its push registration fails. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ServerListViewModelRemovalTest {
    private val http = HttpClient(MockEngine { respond("", HttpStatusCode.NoContent) })
    private val removed = mutableListOf<String>()

    @AfterTest fun tearDown() = http.close()

    @Test
    fun `a push removal that fails still removes the server`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val viewModel = viewModel(unregisterPush = { error("unreadable push records") })
        try {
            viewModel.onRemove("cabin")

            assertEquals(listOf("cabin"), removed)
        } finally {
            viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun addingAnAccountWhereOneIsOpenSwitchesNothing() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val open = AccountEntry(localAccountId = "alex", serverId = "home", addedAtEpochMs = 1)
        val synced = CompletableDeferred<Unit>()
        val viewModel = viewModel(
            { null },
            registry(beforeSwitch = { error("the open account must stay open") }, activeAccount = open),
            flushPendingSettings = synced::await,
        )
        val expired = viewModel({ null }, registry(activeAccount = open.copy(needsSignIn = true)))
        try {
            // Its settings that still wait to sync go first, while it is the open one.
            viewModel.onAddAccount("home")
            assertEquals(false, viewModel.uiState.value.addsAccount)
            synced.complete(Unit)
            assertEquals(true, viewModel.uiState.value.addsAccount)
            assertEquals(false, viewModel.uiState.value.isWorking)
            assertEquals(null, viewModel.uiState.value.failedSwitch)
            assertEquals(null, viewModel.uiState.value.switchedTo)

            // Nothing to keep open: sign-in must not refresh the expired account by itself.
            expired.onAddAccount("home")
            assertEquals(false, expired.uiState.value.addsAccount)
            assertEquals(ServerSwitchDestination.Login, expired.uiState.value.switchedTo)
        } finally {
            viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            expired.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            Dispatchers.resetMain()
        }
    }

    private fun viewModel(
        unregisterPush: suspend (String) -> PushRemoval?,
        servers: ServerRegistry = registry(),
        flushPendingSettings: suspend () -> Unit = {},
    ): ServerListViewModel {
        val tokens = TokenManagerImpl()
        val profiles = ProfileRepository(ProfileApi(http, ApiV2Gate.Unrestricted), tokens)
        val launchPreferences = RuntimeEnvironment.getApplication().getSharedPreferences("launch", Context.MODE_PRIVATE)
        return ServerListViewModel(
            serverRegistry = servers,
            tokenManager = tokens,
            authRepository = AuthRepository(AuthApi(http, ApiV2Gate.Unrestricted), tokens, servers),
            activeProfileReset = ActiveProfileReset(
                profiles, idle(), ProfileLaunchPreferences(launchPreferences), idle(),
                ActiveProfileStore(profiles), idle(), idle(), idle(), idle(),
            ),
            unregisterPush = unregisterPush,
            flushPendingSettings = flushPendingSettings,
        )
    }

    @Test
    fun failedSwitchCanBeRetriedAndCancellationDoesNotShowAnError() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        var failure: Exception? = CancellationException()
        var failAfterSwitch = false
        var resets = 0
        val registry = registry(beforeSwitch = { failure?.let { throw it } })
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("switch", Context.MODE_PRIVATE)
        val tokens = EncryptedTokenManagerImpl(prefs, registry)
        val activations = mutableListOf<String?>()
        val activation = object : TokenManager by tokens {
            override suspend fun switchActiveServer(serverId: String?) {
                activations += serverId
                if (failAfterSwitch) error("activation failed")
                tokens.switchActiveServer(serverId)
            }
        }
        val api = ProfileApi(http, ApiV2Gate.Unrestricted)
        val viewModel = ChangeAccountViewModel(
            registry, AuthRepository(AuthApi(http, ApiV2Gate.Unrestricted), activation, registry), tokens,
            AccountProfilesRefresher(registry, api, tokens), {}, { resets++ },
        )
        try {
            viewModel.onAddAccount("cabin")
            assertEquals(null, viewModel.uiState.value.failedSwitch)
            assertEquals(false, viewModel.uiState.value.isWorking)

            failure = IllegalStateException("write failed")
            viewModel.onAddAccount("cabin")
            assertEquals(FailedAccountSwitch("cabin", null), viewModel.uiState.value.failedSwitch)
            assertEquals(false, viewModel.uiState.value.isWorking)
            assertEquals(null, viewModel.uiState.value.destination)
            assertEquals("home", registry.activeServerId.value)

            assertEquals(0, resets)
            failure = null
            failAfterSwitch = true
            viewModel.retrySwitch()
            assertEquals("cabin", registry.activeServerId.value)
            assertEquals(FailedAccountSwitch("cabin", null), viewModel.uiState.value.failedSwitch)
            assertEquals(null, viewModel.uiState.value.destination)
            assertEquals(1, resets)

            // The IDs now match, but the failed token installation must be retried.
            viewModel.retrySwitch()
            assertEquals(listOf<String?>("cabin", "cabin"), activations)
            assertEquals(FailedAccountSwitch("cabin", null), viewModel.uiState.value.failedSwitch)
            assertEquals(null, viewModel.uiState.value.destination)
            assertEquals(false, viewModel.uiState.value.isWorking)

            failAfterSwitch = false
            viewModel.retrySwitch()
            assertEquals(listOf<String?>("cabin", "cabin", "cabin"), activations)
            assertEquals(1, resets)
            assertEquals(null, viewModel.uiState.value.failedSwitch)
            assertEquals(ChangeAccountDestination.SignIn, viewModel.uiState.value.destination)
        } finally {
            viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            Dispatchers.resetMain()
        }
    }

    /** "home" is active and "cabin" saved; records what is removed. */
    private fun registry(
        beforeSwitch: () -> Unit = {},
        activeAccount: AccountEntry? = null,
    ): ServerRegistry {
        val home = ServerEntry(id = "home", url = "https://home.example")
        val entries = MutableStateFlow(listOf(home, ServerEntry(id = "cabin", url = "https://cabin.example")))
        val active = MutableStateFlow<String?>(home.id)
        return Proxy.newProxyInstance(ServerRegistry::class.java.classLoader, arrayOf(ServerRegistry::class.java)) { _, method, args ->
            when (method.name) {
                "getEntries" -> entries
                "getActiveServerId" -> active
                "getActiveEntry" -> MutableStateFlow(home)
                // No signed-in accounts: removal has none to sign out first.
                "getAccounts" -> MutableStateFlow(emptyList<AccountEntry>())
                "getActiveAccountId" -> MutableStateFlow<String?>(null)
                "getActiveAccount" -> MutableStateFlow(activeAccount)
                "switchToAccount" -> {
                    beforeSwitch()
                    active.value = args[0] as String
                    Unit
                }
                "remove" -> {
                    removed += args[0] as String
                    Unit
                }
                else -> error("Unexpected ${method.name}")
            }
        } as ServerRegistry
    }

    /** Collaborators the removal of an inactive server never touches. */
    private inline fun <reified T> idle(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            if (Flow::class.java.isAssignableFrom(method.returnType)) emptyFlow<Any>() else Unit
        } as T
}

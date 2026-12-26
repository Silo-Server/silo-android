package org.siloserver.silo.android.ui.screens.auth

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
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.AuthRepository
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

@OptIn(ExperimentalCoroutinesApi::class)
class ForgotPasswordViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest fun tearDown() = Dispatchers.resetMain()

    /** A notification for an account on "cabin" makes it active while the form for "home" is still up. */
    @Test
    fun aLoginTypedForOneServerIsNeverSentToAnother() = runTest(dispatcher) {
        val sent = mutableListOf<String>()
        HttpClient(MockEngine { request ->
            sent += request.url.toString()
            respondError(HttpStatusCode.Conflict)
        }) { install(ContentNegotiation) { json(SiloJson) } }.use { http ->
            val servers = Servers(home)
            val auth = AuthRepository(AuthApi(http, ApiV2Gate.Unrestricted), TokenManagerImpl(), servers)
            val vm = ForgotPasswordViewModel("alex", home.id, home.url, auth, servers)

            servers.activeEntry.value = cabin
            vm.send()
            assertNotNull(vm.uiState.first { !it.isSending }.error)
            assertEquals(emptyList(), sent)

            servers.activeEntry.value = home
            vm.send()
            vm.uiState.first { it.unavailable }
            assertEquals(listOf("https://home.example.test/api/v2/password-resets"), sent)
            vm.viewModelScope.cancel()
        }
    }

    private val home = ServerEntry(id = "home", url = "https://home.example.test")
    private val cabin = ServerEntry(id = "cabin", url = "https://cabin.example.test")

    private class Servers(active: ServerEntry) : ServerRegistry {
        override val activeEntry = MutableStateFlow<ServerEntry?>(active)
        override val entries = MutableStateFlow(listOf(active))
        override val activeServerId = MutableStateFlow<String?>(active.id)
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

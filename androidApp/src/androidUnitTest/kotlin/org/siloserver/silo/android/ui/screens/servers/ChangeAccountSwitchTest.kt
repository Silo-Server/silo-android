package org.siloserver.silo.android.ui.screens.servers

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.AuthRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ChangeAccountSwitchTest {
    @Test
    fun cancelledCallerClearsCachesAfterBackgroundActivationWithoutNavigating() = runTest {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val registry = Registry {
            started.complete(Unit)
            finish.await()
        }
        val client = HttpClient(MockEngine { error("Unexpected request") })
        try {
            val auth = AuthRepository(
                AuthApi(client, ApiV2Gate.Unrestricted), TokenManagerImpl(), registry, backgroundScope = backgroundScope,
            )
            var clears = 0
            var opened = false
            val caller = launch {
                switchActiveAccount(registry, auth, "server", "saved", {}, { clears++ }) { opened = true }
            }
            started.await()
            caller.cancel()
            finish.complete(Unit)
            caller.join()
            assertEquals("saved", registry.activeAccountId.value)
            assertEquals(1, clears)
            assertFalse(opened)
        } finally {
            client.close()
        }
    }

    private class Registry(private val beforeSelection: suspend () -> Unit) : ServerRegistry {
        override val activeServerId = MutableStateFlow<String?>("server")
        override val activeAccountId = MutableStateFlow<String?>("old")
        override suspend fun switchToAccount(serverId: String, accountId: String?, keepsProfile: Boolean) {
            beforeSelection()
            activeAccountId.value = accountId
        }
        override val entries = MutableStateFlow(emptyList<ServerEntry>())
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

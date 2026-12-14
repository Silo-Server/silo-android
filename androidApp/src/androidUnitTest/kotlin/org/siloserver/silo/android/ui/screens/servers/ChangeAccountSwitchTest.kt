package org.siloserver.silo.android.ui.screens.servers

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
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
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChangeAccountSwitchTest {
    @Test
    fun retryActivatesMatchingAccountAndExcludesAnotherSwitchUntilNavigation() = runTest {
        val registry = Registry(failFirst = true)
        val client = HttpClient(MockEngine { error("Unexpected request") })
        try {
            val auth = AuthRepository(AuthApi(client, ApiV2Gate.Unrestricted), TokenManagerImpl(), registry)
            var clears = 0
            var flushes = 0
            suspend fun switch(account: String?, opened: suspend () -> Unit = {}) =
                switchActiveAccount(registry, auth, "server", account, { flushes++ }, { clears++ }, opened)

            assertFailsWith<IllegalStateException> { switch("saved") }
            assertEquals("saved", registry.activeAccountId.value)
            val navigating = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val retry = async {
                switch("saved") {
                    navigating.complete(Unit)
                    finish.await()
                }
            }
            navigating.await()
            val addAccount = async(start = CoroutineStart.UNDISPATCHED) { switch(null) }
            assertFalse(addAccount.isCompleted)
            assertEquals(2, registry.activations)
            assertEquals(1, flushes)
            assertEquals(1, clears)
            finish.complete(Unit)
            assertTrue(retry.await())
            assertTrue(addAccount.await())
            assertEquals(null, registry.activeAccountId.value)
        } finally {
            client.close()
        }
    }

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

    private class Registry(
        private val failFirst: Boolean = false,
        private val beforeSelection: suspend () -> Unit = {},
    ) : ServerRegistry {
        var activations = 0
        override val activeServerId = MutableStateFlow<String?>("server")
        override val activeAccountId = MutableStateFlow<String?>("old")
        override suspend fun switchToAccount(serverId: String, accountId: String?) {
            beforeSelection()
            activeAccountId.value = accountId
            if (++activations == 1 && failFirst) error("Interrupted after selection")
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

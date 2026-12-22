package org.siloserver.silo.common.settings

import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest

/** The connection path of the account in use, which the Direct-unavailable stop sets. */
class ConnectionPathSettingsTest {
    @Test
    fun `the active account's value is set, and nothing with no active account`() = runTest {
        val store = AccountPaths()
        val active = MutableStateFlow<String?>("account-1")
        assertTrue(setConnectionPath(store, active, directOnly = true))
        active.value = "account-2"
        assertTrue(setConnectionPath(store, active, directOnly = false))
        val set = mapOf("account-1" to CONNECTION_PATH_DIRECT_ONLY, "account-2" to CONNECTION_PATH_AUTOMATIC)
        assertEquals(set, store.values())

        active.value = null
        assertFalse(setConnectionPath(store, active, directOnly = true))
        assertEquals(set, store.values())
    }
}

/** The connection path per saved account, as the real store keeps it; nothing else is implemented. */
internal class AccountPaths(
    private val delegate: PlayerSettingsStore = Proxy.newProxyInstance(
        PlayerSettingsStore::class.java.classLoader,
        arrayOf(PlayerSettingsStore::class.java),
    ) { _, method, _ -> throw UnsupportedOperationException(method.name) } as PlayerSettingsStore,
) : PlayerSettingsStore by delegate {
    private val paths = mutableMapOf<String, MutableStateFlow<String>>()

    private fun of(accountId: String) = paths.getOrPut(accountId) { MutableStateFlow(CONNECTION_PATH_AUTOMATIC) }

    override fun connectionPathFlow(accountId: String): Flow<String> = of(accountId)

    override suspend fun setConnectionPath(accountId: String, value: String) {
        of(accountId).value = value
    }

    fun values(): Map<String, String> = paths.mapValues { it.value.value }
}

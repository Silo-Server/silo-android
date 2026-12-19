package org.siloserver.silo.common.settings

import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.common.direct.DirectState

/** Settings → Playback → Connection path: when the row shows, and whose value it writes. */
class ConnectionPathSettingsTest {

    private fun direct(hasClient: Boolean = false, offered: Boolean = hasClient, refusal: String? = null) =
        DirectState(hasClient = hasClient, reason = null, status = null, offered = offered, enrollRefusal = refusal)

    @Test
    fun `the row shows when the server offers Direct or the stored value is Direct only, and only then`() {
        // Not offered and automatic: no row, no new behavior.
        assertFalse(connectionPathUiState(null, CONNECTION_PATH_AUTOMATIC).visible)
        assertFalse(connectionPathUiState(direct(), CONNECTION_PATH_AUTOMATIC).visible)
        // A document that said available and allowed.
        assertTrue(connectionPathUiState(direct(hasClient = true), CONNECTION_PATH_AUTOMATIC).visible)
        assertTrue(connectionPathUiState(direct(offered = true), CONNECTION_PATH_AUTOMATIC).visible)
        // A later document that refused, handed to the client that stays open: no row.
        assertFalse(connectionPathUiState(direct(hasClient = true, offered = false), CONNECTION_PATH_AUTOMATIC).visible)
        // Stored Direct only: always, so the viewer can switch back.
        assertTrue(connectionPathUiState(direct(hasClient = true, offered = false), CONNECTION_PATH_DIRECT_ONLY).visible)
        val stuck = connectionPathUiState(null, CONNECTION_PATH_DIRECT_ONLY)
        assertTrue(stuck.visible)
        assertTrue(stuck.directOnly)
    }

    @Test
    fun `a row whose value the viewer changed stays while its screen lives`() = runTest {
        val store = AccountPaths()
        store.setConnectionPath("account-1", CONNECTION_PATH_DIRECT_ONLY)
        val active = MutableStateFlow<String?>("account-1")
        // The server no longer offers Direct: the stored value alone shows the row.
        val states = MutableStateFlow<DirectState?>(direct(offered = false))
        val model = ConnectionPathSettingsModel(store, active, states, backgroundScope)
        runCurrent()
        assertTrue(model.state.value.visible)

        // Choosing Automatic does not take the row away under the viewer.
        model.set(directOnly = false)
        runCurrent()
        assertFalse(model.state.value.directOnly)
        assertTrue(model.state.value.visible)

        // Another account's row is its own, and coming back does not lose the first one's.
        active.value = "account-2"
        runCurrent()
        assertFalse(model.state.value.visible)
        active.value = "account-1"
        runCurrent()
        assertTrue(model.state.value.visible)

        // The next time the screen opens it is gone.
        val reopened = ConnectionPathSettingsModel(store, active, states, backgroundScope)
        runCurrent()
        assertFalse(reopened.state.value.visible)
    }

    @Test
    fun `a row the viewer did not touch follows the offer, across an account switch too`() = runTest {
        val store = AccountPaths()
        val active = MutableStateFlow<String?>("account-1")
        val states = MutableStateFlow<DirectState?>(direct(offered = true))
        val model = ConnectionPathSettingsModel(store, active, states, backgroundScope)
        runCurrent()
        assertTrue(model.state.value.visible)
        // The account changes first; the first account's offer is still the state for a moment.
        active.value = "account-2"
        runCurrent()
        // Then the second account's own state arrives: its server does not offer Direct.
        states.value = direct(offered = false)
        runCurrent()
        assertFalse(model.state.value.visible)
        // The offer going away on the same account hides it as well.
        active.value = "account-1"
        runCurrent()
        assertFalse(model.state.value.visible)
    }

    @Test
    fun `the device limit shows only for a direct_device_limit refusal`() {
        assertTrue(connectionPathUiState(direct(true, refusal = DIRECT_DEVICE_LIMIT), CONNECTION_PATH_AUTOMATIC).deviceLimit)
        assertFalse(connectionPathUiState(direct(true, refusal = "direct_node_key_conflict"), CONNECTION_PATH_AUTOMATIC).deviceLimit)
        assertFalse(connectionPathUiState(direct(true), CONNECTION_PATH_AUTOMATIC).deviceLimit)
    }

    @Test
    fun `rapid choices keep their order and the account selected at each tap`() = runTest {
        val paths = AccountPaths()
        val active = MutableStateFlow<String?>("first")
        val allowFirst = CompletableDeferred<Unit>()
        val writes = mutableListOf<Pair<String, String>>()
        val store = object : PlayerSettingsStore by paths {
            override suspend fun setConnectionPath(accountId: String, value: String) {
                writes += accountId to value
                if (writes.size == 1) allowFirst.await()
                paths.setConnectionPath(accountId, value)
            }
        }
        val model = ConnectionPathSettingsModel(store, active, MutableStateFlow(null), backgroundScope)
        model.set(directOnly = true)
        model.set(directOnly = false)
        active.value = "second"
        model.set(directOnly = true)
        runCurrent()
        assertEquals(listOf("first" to CONNECTION_PATH_DIRECT_ONLY), writes)
        allowFirst.complete(Unit)
        runCurrent()
        assertEquals(mapOf("first" to CONNECTION_PATH_AUTOMATIC, "second" to CONNECTION_PATH_DIRECT_ONLY), paths.values())
    }

    @Test
    fun `the row reads and writes the active account's value, and follows an account switch`() = runTest {
        val store = AccountPaths()
        val active = MutableStateFlow<String?>("account-1")
        val states = MutableStateFlow<DirectState?>(direct(hasClient = true))
        val model = ConnectionPathSettingsModel(store, active, states, backgroundScope)
        runCurrent()
        assertFalse(model.state.value.directOnly)

        model.set(directOnly = true)
        runCurrent()
        assertEquals(mapOf("account-1" to CONNECTION_PATH_DIRECT_ONLY), store.values())
        assertTrue(model.state.value.directOnly)

        active.value = "account-2"
        runCurrent()
        assertFalse(model.state.value.directOnly)
        model.set(directOnly = false)
        runCurrent()
        assertEquals(CONNECTION_PATH_DIRECT_ONLY, store.values()["account-1"])
        assertEquals(CONNECTION_PATH_AUTOMATIC, store.values()["account-2"])

        // With no active account nothing is stored.
        active.value = null
        runCurrent()
        assertFalse(setConnectionPath(store, active, directOnly = true))
        assertEquals(setOf("account-1", "account-2"), store.values().keys)
    }
}

/** `playback.connection_path` per saved account, as the real store keeps it; nothing else is implemented. */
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

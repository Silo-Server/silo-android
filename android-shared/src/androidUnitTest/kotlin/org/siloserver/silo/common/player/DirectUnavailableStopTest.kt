package org.siloserver.silo.common.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.common.direct.DirectState
import org.siloserver.silo.common.settings.AccountPaths
import org.siloserver.silo.common.settings.CONNECTION_PATH_AUTOMATIC
import org.siloserver.silo.common.settings.CONNECTION_PATH_DIRECT_ONLY

/** The Direct-unavailable stop's Switch to Automatic, shared by the phone and TV players. */
class DirectUnavailableStopTest {

    private fun state(directOnly: Boolean) =
        DirectState(hasClient = true, reason = null, status = null, enrollRefusal = null, directOnly = directOnly)

    @Test
    fun `Switch to Automatic sets the active account's path and returns once Silo Direct has taken it`() = runTest {
        val store = AccountPaths()
        store.setConnectionPath("account-1", CONNECTION_PATH_DIRECT_ONLY)
        store.setConnectionPath("account-2", CONNECTION_PATH_DIRECT_ONLY)
        val states = MutableStateFlow<DirectState?>(state(directOnly = true))
        val switched = async { switchConnectionPathToAutomatic(store, MutableStateFlow("account-1"), states) }
        runCurrent()
        assertEquals(CONNECTION_PATH_AUTOMATIC, store.values()["account-1"])
        assertEquals(CONNECTION_PATH_DIRECT_ONLY, store.values()["account-2"], "another account keeps its value")
        // It waits for the coordinator, so the restart is not refused on the old value.
        assertFalse(switched.isCompleted)
        states.value = state(directOnly = false)
        runCurrent()
        assertTrue(switched.await())
    }
}

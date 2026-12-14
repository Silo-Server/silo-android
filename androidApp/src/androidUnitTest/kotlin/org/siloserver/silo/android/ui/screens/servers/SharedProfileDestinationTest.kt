package org.siloserver.silo.android.ui.screens.servers

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.model.server.ServerEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SharedProfileDestinationTest {
    @Test
    fun onlyTheVerifiedLoginCanReceiveTheProfileProofAcrossAliases() = runTest {
        val entries = listOf("a", "b").map { ServerEntry(it, "https://$it.test", verifiedServerId = "server") }
        val accounts = listOf(
            AccountEntry("2", "b", "user"), AccountEntry("1", "a", "user"),
            AccountEntry("0", "a", "user", needsSignIn = true), AccountEntry("other", "a", "someone"),
        )
        val tried = mutableListOf<String>()
        val selected = sharedProfileDestination(entries, accounts, "server", "user", 7) {
            tried.add(requireNotNull(it.accountId))
            it.accountId == "2"
        }
        assertEquals(listOf("1", "2"), tried)
        assertEquals("b", selected.serverId)
        assertEquals("https://b.test", selected.serverUrl)
        assertEquals(7L, selected.identityGeneration)
        assertFailsWith<IllegalStateException> {
            sharedProfileDestination(entries, accounts, "server", "user", 7) { false }
        }
    }

    @Test
    fun aSecondSwitchCannotNavigateDuringSelectionAndCancellationReleasesThePicker() = runTest {
        val selecting = CompletableDeferred<Unit>()
        val held = CompletableDeferred<Unit>()
        val first = launch {
            tryAccountSwitch {
                selecting.complete(Unit)
                held.await()
            }
        }
        selecting.await()
        assertFalse(tryAccountSwitch { error("Overlapping switch") })
        first.cancel()
        first.join()
        assertFailsWith<IllegalStateException> { tryAccountSwitch { error("List failed") } }
        assertTrue(tryAccountSwitch {})
    }
}

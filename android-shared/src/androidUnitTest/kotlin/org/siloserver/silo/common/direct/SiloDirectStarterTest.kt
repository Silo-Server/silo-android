package org.siloserver.silo.common.direct

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.direct.ConnectionPath
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.model.server.ServerEntry

class SiloDirectStarterTest {

    private val entry = ServerEntry(id = "entry-1", url = "https://silo.example/base", profileId = "profile-1", verifiedServerId = "server-1")
    private val account = AccountEntry(localAccountId = "local-1", serverId = "entry-1", serverUserId = "user-1")

    @Test
    fun `an account of another entry is not this entry's account`() {
        val direct = directAccountOf(entry, account.copy(serverId = "entry-2"), "device-1", signedIn = true)!!
        assertEquals(false, direct.signedIn)
        assertNull(direct.userId)
        assertNull(directAccountOf(null, account, "device-1", signedIn = true))
    }

    @Test
    fun `the connection path follows the account and ignores profile and address changes`() = runTest {
        val stored = mapOf("local-1" to MutableStateFlow("direct_only"), "local-2" to MutableStateFlow("automatic"))
        val active = MutableStateFlow<String?>("local-1")
        val seen = mutableListOf<AccountConnectionPath>()
        val reads = mutableListOf<String>()
        backgroundScope.launch {
            connectionPaths(active) { id -> reads += id; stored.getValue(id) }.collect { seen += it }
        }
        runCurrent()
        assertEquals(listOf(AccountConnectionPath("local-1", ConnectionPath.DIRECT_ONLY)), seen)

        // A profile switch or a new address republishes the same account.
        active.value = "local-1"
        runCurrent()
        assertEquals(listOf("local-1"), reads)

        active.value = "local-2"
        runCurrent()
        active.value = null
        runCurrent()
        stored.getValue("local-1").value = "automatic"
        active.value = "local-1"
        runCurrent()
        // Each value names the account it was read for, so an equal value of another account is passed on too.
        assertEquals(
            listOf(
                AccountConnectionPath("local-1", ConnectionPath.DIRECT_ONLY),
                AccountConnectionPath("local-2", ConnectionPath.AUTOMATIC),
                AccountConnectionPath(null, ConnectionPath.AUTOMATIC),
                AccountConnectionPath("local-1", ConnectionPath.AUTOMATIC),
            ),
            seen,
        )
        assertEquals(listOf("local-1", "local-2", "local-1"), reads)
    }

    @Test
    fun `a failed read invalidates Automatic until the same saved value is read again`() = runTest {
        var reads = 0
        val paths = connectionPaths(flowOf("local-1")) {
            flow {
                emit("automatic")
                if (++reads == 1) error("lost settings")
            }
        }
        val automatic = AccountConnectionPath("local-1", ConnectionPath.AUTOMATIC)
        assertEquals(listOf(automatic, AccountConnectionPath("local-1", null), automatic), paths.toList())
        assertEquals(1_000L, testScheduler.currentTime)
    }
}

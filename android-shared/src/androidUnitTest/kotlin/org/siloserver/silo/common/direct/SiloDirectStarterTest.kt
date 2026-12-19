package org.siloserver.silo.common.direct

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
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
    fun `the account's storage key comes from the verified server ID and the server-side user ID only`() {
        val direct = directAccountOf(entry, account, "device-1", signedIn = true)!!
        val key = clientKeyOf(direct).first!!
        assertEquals(directStorageKey("server-1", "user-1"), key.storageKey)
        assertEquals("https://silo.example/base", key.baseUrl)

        // A new address, entry ID or local account ID names the same account.
        val moved = directAccountOf(
            entry.copy(id = "entry-9", url = "https://other.example"),
            account.copy(localAccountId = "local-9", serverId = "entry-9"),
            "device-1",
            signedIn = true,
        )!!
        assertEquals(key.storageKey, clientKeyOf(moved).first!!.storageKey)

        // Without a verified server ID or a server-side user ID there is none.
        assertEquals("missing_server_id", clientKeyOf(directAccountOf(entry.copy(verifiedServerId = null), account, "device-1", true)).second)
        assertEquals("missing_account_id", clientKeyOf(directAccountOf(entry, account.copy(serverUserId = null), "device-1", true)).second)
    }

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

    @Test
    fun `switching accounts cancels a failed read and its retry`() = runTest {
        val active = MutableStateFlow<String?>("local-1")
        val seen = mutableListOf<AccountConnectionPath>()
        val reads = mutableListOf<String>()
        backgroundScope.launch {
            connectionPaths(active) { id ->
                reads += id
                if (id == "local-1") error("store unavailable")
                flowOf("automatic")
            }.collect { seen += it }
        }
        runCurrent()
        assertEquals(listOf(AccountConnectionPath("local-1", null)), seen)
        active.value = "local-2"
        runCurrent()
        assertEquals(AccountConnectionPath("local-2", ConnectionPath.AUTOMATIC), seen.last())
        testScheduler.advanceTimeBy(2_000)
        assertEquals(listOf("local-1", "local-2"), reads)
        assertEquals(2, seen.size)
    }

    @Test
    fun `a failed read of the stored path is told and read again, with a wait that doubles`() = runTest {
        var reads = 0
        val failures = mutableListOf<String?>()
        val waits = mutableListOf<Long>()
        var last = testScheduler.currentTime
        val paths = flow {
            waits += testScheduler.currentTime - last
            last = testScheduler.currentTime
            if (++reads <= 2) throw IllegalStateException("read $reads")
            emit(ConnectionPath.DIRECT_ONLY)
        }.readAgainWhenUnreadable { failures += it.message }
        assertEquals(listOf(ConnectionPath.DIRECT_ONLY), paths.toList())
        assertEquals(listOf<String?>("read 1", "read 2"), failures)
        assertEquals(listOf(0L, 1_000L, 2_000L), waits)
        // The wait stops growing at its limit.
        var attempts = 0
        val slow = flow<ConnectionPath> { attempts++; throw IllegalStateException("never") }.readAgainWhenUnreadable { }
        val start = testScheduler.currentTime
        val job = backgroundScope.launch { slow.collect { } }
        testScheduler.advanceTimeBy(1_000 + 2_000 + 4_000 + 8_000 + 16_000 + 30_000 + 30_000 + 1)
        assertEquals(8, attempts)
        assertEquals(91_001, testScheduler.currentTime - start)
        job.cancel()

        // A read that worked starts the wait over: the failure after it waits one second again.
        var round = 0
        val gaps = mutableListOf<Long>()
        var at = testScheduler.currentTime
        val recovering = flow {
            gaps += testScheduler.currentTime - at
            at = testScheduler.currentTime
            when (++round) {
                1, 2, 4 -> throw IllegalStateException("read $round")
                3 -> { emit(ConnectionPath.AUTOMATIC); throw IllegalStateException("read 3 ended") }
                else -> emit(ConnectionPath.DIRECT_ONLY)
            }
        }.readAgainWhenUnreadable { }
        assertEquals(listOf(ConnectionPath.AUTOMATIC, ConnectionPath.DIRECT_ONLY), recovering.toList())
        assertEquals(listOf(0L, 1_000L, 2_000L, 1_000L, 2_000L), gaps)
    }

    @Test
    fun `no account reads automatic`() = runTest {
        assertEquals(listOf(AccountConnectionPath(null, ConnectionPath.AUTOMATIC)), connectionPaths(flowOf(null)) { flowOf("direct_only") }.take(1).toList())
    }
}

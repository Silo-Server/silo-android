package org.siloserver.silo.common.data.sync

import org.siloserver.silo.network.apiv2.ApiV2Gate

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.common.data.db.dao.DirtyOperationDao
import org.siloserver.silo.network.*
import org.siloserver.silo.network.apiv2.MembershipV2Api
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
class MembershipOutboxTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val name = "membership-${java.util.UUID.randomUUID()}"
    private var db = Room.databaseBuilder(context, SiloDatabase::class.java, name).allowMainThreadQueries().build()
    private val dao get() = db.dirtyOperationDao()
    private var scope = AuthScopeSnapshot("s", "p", "https://example.invalid", null, identityGeneration = 1)
    private val original = scope
    private val authority = MembershipOutbox.Authority("persisted-login-uuid", original)
    private val tokens = object : TokenManager by TokenManagerImpl() {
        override suspend fun snapshotCurrentScope() = scope
    }
    private val clients = mutableListOf<HttpClient>()
    private fun outbox(engine: MockEngine, owner: String = "process-one"): MembershipOutbox {
        val client = HttpClient(engine).also { clients += it }
        return MembershipOutbox(dao, MembershipV2Api(client, ApiV2Gate.Unrestricted, tokens), tokens, owner)
    }
    @AfterTest fun close() { clients.forEach { it.close() }; db.close(); context.deleteDatabase(name) }

    @Test fun oldScopeAckRemovesOnlyClaimAndCannotPublish() = runTest {
        val box = outbox(MockEngine { scope = scope.copy(profileId = "other", identityGeneration = 2); respond("", HttpStatusCode.NoContent) })
        val id = box.enqueue(authority, "item", MembershipOutbox.ListKind.WATCHLIST, false)
        val result = box.send(id, authority)
        assertEquals(MembershipOutbox.Resolution.ACKNOWLEDGED, result.resolution)
        assertFalse(result.mayPublish); assertNull(dao.getById(id))
    }

    @Test fun uncertainWriteNeverResendsAndExplicitReadReconciles() = runTest {
        val methods = mutableListOf<HttpMethod>()
        val box = outbox(MockEngine { request ->
            methods += request.method
            if (request.method == HttpMethod.Get) respond("", HttpStatusCode.NotFound)
            else respond("", HttpStatusCode.ServiceUnavailable)
        })
        val id = box.enqueue(authority, "item", MembershipOutbox.ListKind.WATCHLIST, false)
        assertEquals(MembershipOutbox.Resolution.NEEDS_RECONCILIATION, box.send(id, authority).resolution)
        assertEquals(MembershipOutbox.Resolution.NOT_CLAIMED, box.send(id, authority).resolution)
        assertEquals(MembershipOutbox.Resolution.RECONCILED, box.reconcile(id, authority).resolution)
        assertEquals(listOf(HttpMethod.Delete, HttpMethod.Get), methods); assertNull(dao.getById(id))
    }

    @Test fun abandonedClaimSurvivesRestartAsReconciliationAndMismatchPauses() = runTest {
        val engine = MockEngine { respond("", HttpStatusCode.NotFound) }
        val box = outbox(engine)
        val id = box.enqueue(authority, "item", MembershipOutbox.ListKind.FAVORITE, true)
        assertEquals(1, dao.claimMembership(id, authority.key, "old-claim", "process-one"))
        assertEquals(0, box.recover()) // A concurrent drain in this process cannot steal a live claim.
        db.close()
        db = Room.databaseBuilder(context, SiloDatabase::class.java, name).allowMainThreadQueries().build()
        val restarted = outbox(MockEngine { respond("", HttpStatusCode.NotFound) }, "process-two")
        assertEquals(1, restarted.recover())
        dao.resetInFlightToPending("s", "", "p")
        assertEquals(MembershipOutbox.RECONCILE, dao.getById(id)?.state)
        assertEquals(0, dao.resolveMembership(id, "wrong-claim", authority.key, MembershipOutbox.RECONCILE))
        assertEquals(MembershipOutbox.Resolution.NOT_CLAIMED, restarted.reconcile(id, authority.copy(key = "different-login")).resolution)
        assertEquals(MembershipOutbox.Resolution.PAUSED, restarted.reconcile(id, authority).resolution)
        assertEquals(MembershipOutbox.PAUSED, dao.getById(id)?.state)
        assertEquals(MembershipOutbox.Resolution.NOT_CLAIMED, restarted.send(id, authority).resolution)
    }

    @Test fun cancellationLeavesReadRecoveryAndNeverPendingRetry() = runTest {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val box = outbox(MockEngine { entered.complete(Unit); release.await(); respond("", HttpStatusCode.NoContent) })
        val id = box.enqueue(authority, "item", MembershipOutbox.ListKind.FAVORITE, true)
        val pending = async { box.send(id, authority) }; entered.await(); pending.cancel(); pending.join()
        assertEquals(MembershipOutbox.RECONCILE, dao.getById(id)?.state)
        assertEquals(0, dao.claim(id))
    }

    @Test fun singletonRuntimeRecoversReopenedDatabaseBeforeConcurrentEntries() = runTest {
        val old = outbox(MockEngine { error("No send") })
        val id = old.enqueue(authority, "item", MembershipOutbox.ListKind.FAVORITE, true)
        dao.claimMembership(id, authority.key, "old-claim", "dead-process")
        db.close()
        db = Room.databaseBuilder(context, SiloDatabase::class.java, name).allowMainThreadQueries().build()
        val realDao = dao
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        var recoveries = 0
        val controlled = object : DirtyOperationDao by realDao {
            override suspend fun recoverMembership(owner: String): Int {
                recoveries++; entered.complete(Unit); release.await()
                return realDao.recoverMembership(owner)
            }
        }
        val login = DurableLoginAuthority("login", scope)
        val provider = object : DurableLoginAuthorityProvider {
            override suspend fun snapshotDurableLoginAuthority() = login
        }
        val client = HttpClient(MockEngine { error("Recovery must never send") }).also { clients += it }
        val runtime = MembershipRuntime(controlled, MembershipV2Api(client, ApiV2Gate.Unrestricted, tokens), tokens, provider)
        val first = async { runtime.captureAuthority() }; entered.await()
        val second = async { runtime.send(id, login) }
        assertEquals(MembershipOutbox.SENDING, realDao.getById(id)?.state)
        assertFalse(first.isCompleted); assertFalse(second.isCompleted)
        release.complete(Unit)
        assertEquals(login, first.await())
        assertEquals(MembershipOutbox.Resolution.NOT_CLAIMED, second.await().resolution)
        assertEquals(1, recoveries)
        assertEquals(MembershipOutbox.RECONCILE, realDao.getById(id)?.state)
    }

    @Test fun runtimeSeparatesProfilesAndRejectsStaleLoginCallbacks() = runTest {
        var loginId = "login-one"
        val provider = object : DurableLoginAuthorityProvider {
            override suspend fun snapshotDurableLoginAuthority() = DurableLoginAuthority(loginId, scope)
        }
        val client = HttpClient(MockEngine { error("Stale callbacks cannot send") }).also { clients += it }
        val runtime = MembershipRuntime(dao, MembershipV2Api(client, ApiV2Gate.Unrestricted, tokens), tokens, provider)
        val first = assertNotNull(runtime.captureAuthority())
        val a = runtime.enqueue(first, "item", MembershipOutbox.ListKind.FAVORITE, true)
        scope = scope.copy(profileId = "p2", identityGeneration = 2)
        val b = runtime.enqueue(assertNotNull(runtime.captureAuthority()), "item", MembershipOutbox.ListKind.FAVORITE, true)
        assertNotEquals(dao.getById(a)?.membershipAuthority, dao.getById(b)?.membershipAuthority)
        assertNotNull(dao.getById(a))
        scope = first.scope // Even matching runtime counters cannot bless a different persisted login.
        loginId = "login-two"
        assertEquals(MembershipOutbox.Resolution.NOT_CLAIMED, runtime.send(a, first).resolution)
        assertFailsWith<IllegalStateException> { runtime.enqueue(first, "item", MembershipOutbox.ListKind.FAVORITE, false) }
        assertEquals(2, dao.count())
    }
}

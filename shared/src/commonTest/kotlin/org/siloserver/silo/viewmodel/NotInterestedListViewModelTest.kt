package org.siloserver.silo.viewmodel

import androidx.lifecycle.ViewModelStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.IdentityTransitionKind
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.NotInterestedV2Api
import org.siloserver.silo.repository.MembershipActions
import org.siloserver.silo.repository.port.MembershipPort
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NotInterestedListViewModelTest {
    @Test fun pagesNewestFirstAndRestoredTitleLeavesOnlyOnceConfirmed() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val owner = AuthScopeSnapshot("server", "profile", "https://silo.test", null, identityGeneration = 1)
        val tokens = object : TokenManager by TokenManagerImpl() { override suspend fun snapshotCurrentScope() = owner }
        var failNext = false
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { request ->
                val json = headersOf(HttpHeaders.ContentType, "application/json")
                if (failNext) {
                    failNext = false
                    return@addHandler respond("{}", HttpStatusCode.ServiceUnavailable, json)
                }
                fun card(id: String, type: String) = """{"content_id":"$id","type":"$type","title":"$id"}"""
                if (request.url.parameters["cursor"] == null) {
                    respond("""{"items":[${card("movie:a", "movie")},${card("series:b", "series")}],"page":{"has_more":true,"next_cursor":"c2"}}""", HttpStatusCode.OK, json)
                } else {
                    respond("""{"items":[${card("movie:c", "movie")}],"page":{"has_more":false}}""", HttpStatusCode.OK, json)
                }
            }
        }))
        var confirm = false
        val port = object : MembershipPort {
            val authority = DurableLoginAuthority("login", AuthScopeSnapshot("s", "p", "https://example.invalid", null))
            override suspend fun captureAuthority() = authority
            override suspend fun record(authority: DurableLoginAuthority, itemId: String, kind: MembershipPort.Kind, present: Boolean) =
                MembershipPort.Command(1, authority, itemId, kind, present)
            override suspend fun send(command: MembershipPort.Command) = if (confirm) MembershipPort.Completion(MembershipPort.Disposition.ACKNOWLEDGED, true)
                else MembershipPort.Completion(MembershipPort.Disposition.NEEDS_RECONCILIATION, false)
            override suspend fun reconcile(command: MembershipPort.Command) = MembershipPort.Completion(MembershipPort.Disposition.RECONCILED, true)
            override suspend fun read(authority: DurableLoginAuthority, itemId: String, kind: MembershipPort.Kind): ApiResult<Boolean> = ApiResult.Success(true)
            override suspend fun pending(authority: DurableLoginAuthority, limit: Int) = emptyList<MembershipPort.Command>()
            override suspend fun hasLegacyQuarantine() = false
            override suspend fun dispatch(limit: Int) = emptyList<MembershipPort.Completion>()
            override suspend fun readyCount() = 0
            override suspend fun projection(authority: DurableLoginAuthority, itemId: String, kind: MembershipPort.Kind): MembershipPort.Projection? = null
        }
        val identity = DefaultIdentityTransitionBarrier()
        val memberships = MembershipActions(port, identity)
        val store = ViewModelStore()
        try {
            val vm = NotInterestedListViewModel(NotInterestedV2Api(client, tokens, ApiV2Gate.Unrestricted), memberships, identity)
            store.put("list", vm)
            runCurrent()
            assertEquals(listOf("movie:a", "series:b"), vm.uiState.value.items.map { it.contentId })
            assertTrue(vm.uiState.value.hasMore)

            failNext = true
            vm.loadMore(); runCurrent()
            assertTrue(vm.uiState.value.loadMoreFailed)
            vm.loadMore(); runCurrent()
            assertEquals(listOf("movie:a", "series:b", "movie:c"), vm.uiState.value.items.map { it.contentId })
            assertFalse(vm.uiState.value.hasMore)

            // An unconfirmed clear keeps the row and says so.
            vm.restore("series:b"); runCurrent()
            assertEquals(3, vm.uiState.value.items.size)
            assertEquals(setOf("series:b"), vm.uiState.value.restoreFailed)

            confirm = true
            vm.restore("movie:a"); runCurrent()
            assertEquals(listOf("series:b", "movie:c"), vm.uiState.value.items.map { it.contentId })
        } finally {
            store.clear(); client.close(); Dispatchers.resetMain()
        }
    }

    /** Neither app has a row to reach for the next page when a page shows nothing, so the list reads on by itself. */
    @Test fun aPageThatShowsNothingReadsTheNextOne() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val owner = AuthScopeSnapshot("server", "profile", "https://silo.test", null, identityGeneration = 1)
        val tokens = object : TokenManager by TokenManagerImpl() { override suspend fun snapshotCurrentScope() = owner }
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { request ->
                val json = headersOf(HttpHeaders.ContentType, "application/json")
                // The server skips titles it can't show but still moves its cursor on.
                when (request.url.parameters["cursor"]) {
                    null -> respond("""{"items":[],"page":{"has_more":true,"next_cursor":"c2"}}""", HttpStatusCode.OK, json)
                    else -> respond("""{"items":[{"content_id":"movie:c","type":"movie","title":"C"}],"page":{"has_more":false}}""", HttpStatusCode.OK, json)
                }
            }
        }))
        val port = object : MembershipPort {
            val authority = DurableLoginAuthority("login", AuthScopeSnapshot("s", "p", "https://example.invalid", null))
            override suspend fun captureAuthority() = authority
            override suspend fun record(authority: DurableLoginAuthority, itemId: String, kind: MembershipPort.Kind, present: Boolean) =
                MembershipPort.Command(1, authority, itemId, kind, present)
            override suspend fun send(command: MembershipPort.Command) = MembershipPort.Completion(MembershipPort.Disposition.ACKNOWLEDGED, true)
            override suspend fun reconcile(command: MembershipPort.Command) = MembershipPort.Completion(MembershipPort.Disposition.RECONCILED, true)
            override suspend fun read(authority: DurableLoginAuthority, itemId: String, kind: MembershipPort.Kind): ApiResult<Boolean> = ApiResult.Success(true)
            override suspend fun pending(authority: DurableLoginAuthority, limit: Int) = emptyList<MembershipPort.Command>()
            override suspend fun hasLegacyQuarantine() = false
            override suspend fun dispatch(limit: Int) = emptyList<MembershipPort.Completion>()
            override suspend fun readyCount() = 0
            override suspend fun projection(authority: DurableLoginAuthority, itemId: String, kind: MembershipPort.Kind): MembershipPort.Projection? = null
        }
        val store = ViewModelStore()
        try {
            val identity = DefaultIdentityTransitionBarrier()
            val vm = NotInterestedListViewModel(NotInterestedV2Api(client, tokens, ApiV2Gate.Unrestricted), MembershipActions(port, identity), identity)
            store.put("list", vm)
            runCurrent()
            assertEquals(listOf("movie:c"), vm.uiState.value.items.map { it.contentId })
            assertFalse(vm.uiState.value.hasMore)
        } finally {
            store.clear(); client.close(); Dispatchers.resetMain()
        }
    }

    /**
     * A page whose new titles a clear hides as it arrives shows nothing new
     * either, so the list keeps reading rather than wait for a row to reach.
     */
    @Test fun aPageHiddenByAClearThatLandsDuringItsReadReadsTheNextOne() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val owner = AuthScopeSnapshot("server", "profile", "https://silo.test", null, identityGeneration = 1)
        val tokens = object : TokenManager by TokenManagerImpl() { override suspend fun snapshotCurrentScope() = owner }
        val port = object : MembershipPort {
            val authority = DurableLoginAuthority("login", AuthScopeSnapshot("s", "p", "https://example.invalid", null))
            override suspend fun captureAuthority() = authority
            override suspend fun record(authority: DurableLoginAuthority, itemId: String, kind: MembershipPort.Kind, present: Boolean) =
                MembershipPort.Command(1, authority, itemId, kind, present)
            override suspend fun send(command: MembershipPort.Command) = MembershipPort.Completion(MembershipPort.Disposition.ACKNOWLEDGED, true)
            override suspend fun reconcile(command: MembershipPort.Command) = MembershipPort.Completion(MembershipPort.Disposition.RECONCILED, true)
            override suspend fun read(authority: DurableLoginAuthority, itemId: String, kind: MembershipPort.Kind): ApiResult<Boolean> = ApiResult.Success(true)
            override suspend fun pending(authority: DurableLoginAuthority, limit: Int) = emptyList<MembershipPort.Command>()
            override suspend fun hasLegacyQuarantine() = false
            override suspend fun dispatch(limit: Int) = emptyList<MembershipPort.Completion>()
            override suspend fun readyCount() = 0
            override suspend fun projection(authority: DurableLoginAuthority, itemId: String, kind: MembershipPort.Kind): MembershipPort.Projection? = null
        }
        val identity = DefaultIdentityTransitionBarrier()
        val memberships = MembershipActions(port, identity)
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { request ->
                val json = headersOf(HttpHeaders.ContentType, "application/json")
                fun page(id: String, next: String?) =
                    """{"items":[{"content_id":"$id","type":"movie","title":"$id"}],"page":{"has_more":${next != null},"next_cursor":${next?.let { "\"$it\"" } ?: "null"}}}"""
                when (request.url.parameters["cursor"]) {
                    null -> respond(page("movie:a", "c2"), HttpStatusCode.OK, json)
                    "c2" -> {
                        // A clear of the page's only title, started elsewhere, lands while it is read.
                        memberships.perform(memberships.begin("movie:x", MembershipPort.Kind.NOT_INTERESTED, false))
                        respond(page("movie:x", "c3"), HttpStatusCode.OK, json)
                    }
                    else -> respond(page("movie:y", null), HttpStatusCode.OK, json)
                }
            }
        }))
        val store = ViewModelStore()
        try {
            val vm = NotInterestedListViewModel(NotInterestedV2Api(client, tokens, ApiV2Gate.Unrestricted), memberships, identity)
            store.put("list", vm)
            runCurrent()
            assertEquals(listOf("movie:a"), vm.uiState.value.items.map { it.contentId })
            vm.loadMore(); runCurrent()
            assertEquals(listOf("movie:a", "movie:y"), vm.uiState.value.items.map { it.contentId })
            assertFalse(vm.uiState.value.hasMore)
        } finally {
            store.clear(); client.close(); Dispatchers.resetMain()
        }
    }

    /**
     * A row from the profile before a switch can still be tapped once the
     * switch begins. Its Show in Recommendations must not clear the same
     * title's mark for the profile that takes over.
     */
    @Test fun restoreFromARowAProfileSwitchLeftBehindSendsNothing() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val owner = AuthScopeSnapshot("server", "profile", "https://silo.test", null, identityGeneration = 1)
        val tokens = object : TokenManager by TokenManagerImpl() { override suspend fun snapshotCurrentScope() = owner }
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler {
                respond(
                    """{"items":[{"content_id":"movie:a","type":"movie","title":"A"}],"page":{"has_more":false}}""",
                    HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }
        }))
        val identity = DefaultIdentityTransitionBarrier()
        val recorded = mutableListOf<String>()
        val port = object : MembershipPort {
            // The real port speaks for whichever identity is installed when asked.
            override suspend fun captureAuthority() = DurableLoginAuthority(
                "login", AuthScopeSnapshot("s", "p", "https://example.invalid", null, identityGeneration = identity.generation.value),
            )
            override suspend fun record(authority: DurableLoginAuthority, itemId: String, kind: MembershipPort.Kind, present: Boolean): MembershipPort.Command {
                recorded += itemId
                return MembershipPort.Command(1, authority, itemId, kind, present)
            }
            override suspend fun send(command: MembershipPort.Command) = MembershipPort.Completion(MembershipPort.Disposition.ACKNOWLEDGED, true)
            override suspend fun reconcile(command: MembershipPort.Command) = MembershipPort.Completion(MembershipPort.Disposition.RECONCILED, true)
            override suspend fun read(authority: DurableLoginAuthority, itemId: String, kind: MembershipPort.Kind): ApiResult<Boolean> = ApiResult.Success(true)
            override suspend fun pending(authority: DurableLoginAuthority, limit: Int) = emptyList<MembershipPort.Command>()
            override suspend fun hasLegacyQuarantine() = false
            override suspend fun dispatch(limit: Int) = emptyList<MembershipPort.Completion>()
            override suspend fun readyCount() = 0
            override suspend fun projection(authority: DurableLoginAuthority, itemId: String, kind: MembershipPort.Kind): MembershipPort.Projection? = null
        }
        val store = ViewModelStore()
        try {
            val vm = NotInterestedListViewModel(NotInterestedV2Api(client, tokens, ApiV2Gate.Unrestricted), MembershipActions(port, identity), identity)
            store.put("list", vm)
            runCurrent()
            assertEquals(listOf("movie:a"), vm.uiState.value.items.map { it.contentId })

            // Tapped while the switch is under way, and again once it is done
            // but before the list has caught up with it.
            identity.changing(IdentityTransitionKind.PROFILE_SWITCH) { vm.restore("movie:a") }
            vm.restore("movie:a")
            runCurrent()
            assertEquals(emptyList(), recorded)
        } finally {
            store.clear(); client.close(); Dispatchers.resetMain()
        }
    }
}

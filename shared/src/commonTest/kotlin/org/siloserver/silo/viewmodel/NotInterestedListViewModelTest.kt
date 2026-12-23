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
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.IdentityTransitionKind
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.NotInterestedV2Api
import org.siloserver.silo.repository.MembershipActions
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class NotInterestedListViewModelTest {
    /**
     * A row from the profile before a switch can still be tapped once the
     * switch begins. Its Show in Recommendations must not clear the same
     * title's mark for the profile that takes over, which nobody would see.
     */
    @Test fun restoreFromARowAProfileSwitchLeftBehindClearsNothing() = runTest {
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
        val memberships = MembershipActions(port = null, identity)
        fun clears() = memberships.actions.value.keys.map { it.itemId }
        val store = ViewModelStore()
        try {
            val vm = NotInterestedListViewModel(NotInterestedV2Api(client, tokens, ApiV2Gate.Unrestricted), memberships, identity)
            store.put("list", vm)
            runCurrent()
            vm.restore("movie:a")
            assertEquals(listOf("movie:a"), clears())

            // Tapped while the switch is under way, and again once it is done
            // but before the list has caught up with it.
            identity.changing(IdentityTransitionKind.PROFILE_SWITCH) {
                vm.restore("movie:a")
                assertEquals(emptyList(), clears())
            }
            vm.restore("movie:a")
            assertEquals(emptyList(), clears())
        } finally {
            store.clear(); client.close(); Dispatchers.resetMain()
        }
    }
}

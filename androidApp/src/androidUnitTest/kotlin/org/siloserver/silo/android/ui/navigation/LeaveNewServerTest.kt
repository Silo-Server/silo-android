package org.siloserver.silo.android.ui.navigation

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.model.server.CachedProfile
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.AuthRepository
import kotlin.test.Test
import kotlin.test.assertEquals

/** Which profile may open by itself after leaving sign-in on the server "new", when "home" was in use before it. */
class LeaveNewServerTest {
    private val main = CachedProfile(id = "main", name = "Main")
    private val home = AccountEntry(localAccountId = "alex", serverId = "home", profileId = "main", cachedProfiles = listOf(main))
    private val opened = IdentityInUse("home", "alex", "main")

    /** The account remembers its last profile and its PIN proof, whoever holds the phone. */
    @Test
    fun aProfileWithAPinIsChosenAgain() {
        val locked = home.copy(cachedProfiles = listOf(main.copy(hasPin = true)))
        val before = Servers(locked, active = "home").identityInUse(profileOpen = true)
        for (openBefore in listOf(before, opened)) {
            val servers = Servers(locked)
            assertEquals(Route.ProfileSelection.route, servers.leave(openBefore))
            assertEquals(1, servers.closed)
        }
    }

    /** Only remembered: Silo was asking who's watching. */
    @Test
    fun aProfileNobodyOpenedIsChosenAgain() {
        val before = Servers(home, active = "home").identityInUse(profileOpen = false)
        val several = arrayOf(home, AccountEntry(localAccountId = "sam", serverId = "home"))
        for ((saved, target) in listOf(arrayOf(home) to Route.ProfileSelection.route, several to Route.ChangeAccount().route)) {
            val servers = Servers(*saved)
            assertEquals(target, servers.leave(before))
            assertEquals(1, servers.closed)
        }
        for (other in listOf(opened.copy(accountId = "sam"), opened.copy(profileId = "kids"))) {
            assertEquals(1, Servers(home).apply { leave(other) }.closed)
        }
    }

    @Test
    fun theSettingThatAsksAfterTimeAwayStillAsks() {
        val servers = Servers(home)
        assertEquals(Route.ProfileSelection.route, servers.leave(opened, mayReopenProfile = false))
        assertEquals(1, servers.closed)
    }

    private fun Servers.leave(before: IdentityInUse, mayReopenProfile: Boolean = true): String = runBlocking {
        HttpClient(MockEngine { error("Unexpected request") }).use { http ->
            val auth = AuthRepository(AuthApi(http, ApiV2Gate.Unrestricted), TokenManagerImpl(), this@leave)
            val signIn = NewServerSignIn("new", BeforeServerSetup(setOf("home"), before))
            leaveNewServer(auth, signIn, mayReopenProfile) { closed++ }
        }
    }

    private class Servers(
        vararg saved: AccountEntry,
        active: String = "new",
    ) : ServerRegistry {
        override val entries = MutableStateFlow(listOf("home", "new").map { ServerEntry(id = it, url = "https://$it.example") })
        override val accounts = MutableStateFlow(saved.toList())
        override val activeServerId = MutableStateFlow<String?>(active)
        override val activeEntry = MutableStateFlow<ServerEntry?>(entries.value.first { it.id == active })
        override val activeAccount = MutableStateFlow(saved.firstOrNull { it.serverId == active })
        var closed = 0

        override suspend fun remove(serverId: String) {
            entries.value = entries.value.filter { it.id != serverId }
            if (activeServerId.value == serverId) switchTo(entries.value.first().id)
        }

        override suspend fun removeIfUnused(serverId: String): Boolean {
            if (accounts.value.any { it.serverId == serverId }) return false
            remove(serverId)
            return true
        }

        override suspend fun switchTo(serverId: String) {
            activeServerId.value = serverId
            activeAccount.value = accounts.value.firstOrNull { it.serverId == serverId }
            activeEntry.value = entries.value.first { it.id == serverId }
        }

        override suspend fun addOrUpdate(url: String, fetchedName: String?) = error("unused")
        override suspend fun rename(serverId: String, userOverrideName: String?) = Unit
        override suspend fun setFetchedName(serverId: String, fetchedName: String?) = Unit
        override suspend fun setProfileId(serverId: String, profileId: String?) = Unit
        override suspend fun signOut(serverId: String) = Unit
        override suspend fun touchActive() = Unit
    }
}

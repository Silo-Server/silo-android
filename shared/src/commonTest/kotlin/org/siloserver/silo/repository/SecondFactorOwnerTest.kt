package org.siloserver.silo.repository

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.auth.RECENT_SECOND_FACTOR_REQUIRED
import org.siloserver.silo.model.auth.SecondFactorChallenge
import org.siloserver.silo.model.auth.SecondFactorOwner
import org.siloserver.silo.model.auth.SecondFactorStep
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.ServerRegistry

@OptIn(ExperimentalCoroutinesApi::class)
class SecondFactorOwnerTest {
    /** The action may be for another saved server or account than the open one. */
    @Test
    fun thePromptNamesWhomTheActionIsFor() = runTest {
        val open = AuthScopeSnapshot.profileless("home", "https://home.example", identityGeneration = 1L)
        val cabin = AuthScopeSnapshot.profileless("cabin", "https://cabin.example", identityGeneration = 1L, accountId = "alex")
        val factor = RecentSecondFactor(
            verify = { _, _ -> ApiResult.Success(Unit) },
            currentScope = { open },
            ownerOf = { SecondFactorOwner(it.serverId, it.accountId) },
        )
        val refused = ApiResult.Error(403, RECENT_SECOND_FACTOR_REQUIRED, "", secondFactor = SecondFactorChallenge(methods = listOf("totp")))
        val result = async { factor.run<Unit>(cabin) { refused } }
        runCurrent()
        val step: SecondFactorStep? = factor.prompt.value
        assertEquals(SecondFactorOwner("cabin", "alex"), step?.owner)
        assertEquals(step?.owner, step?.typed("123")?.owner, "typing keeps it")
        factor.cancel()
        result.await()
    }

    /** Approving with the open account sends a scope that names no account. */
    @Test
    fun aScopeWithoutAnAccountNamesItsServersCurrentOne() {
        fun named(server: String, account: String? = null) =
            TwoServers.secondFactorOwner(AuthScopeSnapshot.profileless(server, "https://$server.example", 1L, account))
        assertEquals(SecondFactorOwner("Home", "sam"), named("home"))
        assertEquals(SecondFactorOwner("Home", "kim"), named("home", "kim-id"))
        assertEquals(SecondFactorOwner("Cabin", "alex"), named("cabin"))
        val unsaved = AuthScopeSnapshot("home", null, "https://home.example", null, credentialGenerationId = "handoff")
        assertEquals(SecondFactorOwner("Home", null), TwoServers.secondFactorOwner(unsaved), "someone else's login")
    }

    private object TwoServers : ServerRegistry {
        override val entries = MutableStateFlow(
            listOf("Home", "Cabin").map { ServerEntry(id = it.lowercase(), url = "https://${it.lowercase()}.example", fetchedName = it) },
        )
        override val accounts = MutableStateFlow(
            listOf("sam" to "home", "kim" to "home", "alex" to "cabin").map { (name, server) -> AccountEntry("$name-id", server, username = name) },
        )
        override val activeAccount = MutableStateFlow<AccountEntry?>(accounts.value.first())
        override val activeEntry = MutableStateFlow<ServerEntry?>(entries.value.first())
        override val activeServerId = MutableStateFlow<String?>("home")
        override suspend fun addOrUpdate(url: String, fetchedName: String?) = error("unused")
        override suspend fun rename(serverId: String, userOverrideName: String?) = Unit
        override suspend fun setFetchedName(serverId: String, fetchedName: String?) = Unit
        override suspend fun setProfileId(serverId: String, profileId: String?) = Unit
        override suspend fun remove(serverId: String) = Unit
        override suspend fun signOut(serverId: String) = Unit
        override suspend fun switchTo(serverId: String) = Unit
        override suspend fun touchActive() = Unit
    }
}

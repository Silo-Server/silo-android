package org.siloserver.silo.repository

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.auth.RECENT_SECOND_FACTOR_REQUIRED
import org.siloserver.silo.model.auth.SecondFactorChallenge
import org.siloserver.silo.model.auth.SecondFactorOwner
import org.siloserver.silo.model.auth.SecondFactorStep
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot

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
}

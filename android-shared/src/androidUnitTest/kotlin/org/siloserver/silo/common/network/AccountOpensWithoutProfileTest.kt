package org.siloserver.silo.common.network

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.EncryptedTokenManagerImpl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** Another account opens with no profile, whatever protected profile was last open there. */
@RunWith(RobolectricTestRunner::class)
class AccountOpensWithoutProfileTest {
    private val prefs = ApplicationProvider.getApplicationContext<Context>()
        .getSharedPreferences("account-opens-without-profile", Context.MODE_PRIVATE)
    private val registry = AndroidServerRegistry(prefs)

    @Test
    fun removingTheOpenServer() = runTest {
        val cabin = signIn("https://cabin.example")
        val home = signIn("https://home.example")

        registry.remove(home.serverId)

        assertOpen(cabin, profileId = null, pinProof = null)
    }

    @Test
    fun switchingAccounts() = runTest {
        val cabin = signIn("https://cabin.example")
        val home = signIn("https://home.example")

        registry.switchToAccount(cabin.serverId, cabin.localAccountId)
        assertOpen(cabin, profileId = null, pinProof = null)

        registry.switchToAccount(home.serverId, home.localAccountId, keepsProfile = true)
        assertOpen(home, profileId = "protected", pinProof = "pin-proof")
    }

    /** Signs in on [url] and opens a protected profile there. */
    private suspend fun signIn(url: String): AccountEntry {
        val serverId = registry.addOrUpdate(url)
        val tokens = EncryptedTokenManagerImpl(prefs, registry)
        tokens.replaceAccountSession(serverId = serverId, accessToken = "access", refreshToken = "refresh", expiresIn = 3600)
        tokens.setProfileIdentity("protected", "pin-proof")
        registry.setProfileId(serverId, "protected")
        return assertNotNull(registry.activeAccount.value)
    }

    /** In this process and after a restart, with nothing else run since the change. */
    private suspend fun assertOpen(account: AccountEntry, profileId: String?, pinProof: String?) {
        for (reopened in listOf(registry, AndroidServerRegistry(prefs))) {
            val tokens = EncryptedTokenManagerImpl(prefs, reopened)
            assertEquals(account.localAccountId, reopened.activeAccountId.value)
            assertEquals("access", tokens.getAccessToken())
            assertEquals(profileId, reopened.activeEntry.value?.profileId)
            assertEquals(profileId, tokens.getProfileId())
            assertEquals(pinProof, tokens.getProfileToken())
        }
    }
}

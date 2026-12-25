package org.siloserver.silo.android.auth

import android.app.Application
import android.content.Context
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.siloserver.silo.android.ui.navigation.Route
import org.siloserver.silo.common.profiles.ProfileLaunchPreferences
import org.siloserver.silo.model.profile.ActiveProfileStore
import org.siloserver.silo.network.AccountSignIn
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.EncryptedTokenManagerImpl
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.AuthRepository
import org.siloserver.silo.repository.ProfileRepository
import java.lang.reflect.Proxy
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * "Sign in" on the Sign in a TV card, for an account the server turned down.
 * Uses the real saved accounts: whatever is left there is what the next start
 * of Silo opens.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class PairingAccountSwitchTest {
    private val http = HttpClient(MockEngine { respond("", HttpStatusCode.NotFound) })
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("pairing-switch", Context.MODE_PRIVATE)
        .also { it.edit().clear().commit() }
    private val registry = AndroidServerRegistry(prefs)
    private val tokens = EncryptedTokenManagerImpl(prefs, registry)
    private val profiles = profiles(tokens)
    private lateinit var server: String

    @AfterTest fun tearDown() = http.close()

    private fun profiles(tokens: TokenManager) = ProfileRepository(ProfileApi(http, ApiV2Gate.Unrestricted), tokens, registry)

    /** Signs [name] in, with a protected profile open. */
    private suspend fun account(name: String): String {
        server = registry.addOrUpdate("https://silo.example")
        val id = requireNotNull(
            tokens.replaceAccountSession(
                serverId = server,
                accessToken = "$name-access",
                refreshToken = "$name-refresh",
                expiresIn = 3600,
                account = AccountSignIn(serverUserId = "u-$name", username = name),
            ),
        )
        profiles.selectProfile("$name-locked", "$name-proof")
        return id
    }

    private suspend fun open(account: String, signInAgain: Boolean): String? {
        val tokens = EncryptedTokenManagerImpl(prefs, UnnoticedSwitches(registry))
        val profiles = profiles(tokens)
        return openAccountForPairing(
            server, account, signInAgain,
            AuthRepository(AuthApi(http, ApiV2Gate.Unrestricted), tokens, registry), registry, tokens,
            ActiveProfileReset(
                profiles, idle(), ProfileLaunchPreferences(prefs), idle(), ActiveProfileStore(profiles), idle(), idle(), idle(), idle(),
            ),
        )
    }

    /** What the next start of Silo reads. */
    private fun saved() = EncryptedTokenManagerImpl(prefs, registry)

    private suspend fun assertProfileClosedAndSessionKept(account: String, name: String) {
        val tokens = saved()
        assertEquals(account, registry.activeAccountId.value)
        assertNull(registry.activeEntry.value?.profileId)
        assertNull(tokens.getProfileId())
        assertNull(tokens.getProfileToken(), "a protected profile asks for its PIN")
        assertEquals("$name-access", tokens.getAccessToken(), "a wrong refusal costs only the sign-in page")
        assertEquals("$name-refresh", tokens.getRefreshToken())
    }

    @Test
    fun anAccountTheServerTurnedDownSignsInBeforeAnyOfItsProfiles() = runTest {
        val sam = account("sam")
        account("kit")

        assertEquals(Route.Login.route, open(sam, signInAgain = true))
        assertProfileClosedAndSessionKept(sam, "sam")
        assertTrue("kit-proof" in prefs.all.values, "the account that was open is untouched")
    }

    /** "Not you?" can go to another account and back to the one that is open, with its profile. */
    @Test
    fun theOpenAccountChosenAgainAlsoClosesItsProfileBeforeSigningIn() = runTest {
        val kit = account("kit")

        assertEquals(Route.Login.route, open(kit, signInAgain = true))
        assertProfileClosedAndSessionKept(kit, "kit")
    }

    @Test
    fun anAccountThatStillWorksChoosesAProfile() = runTest {
        val sam = account("sam")
        account("kit")

        assertEquals(Route.ProfileSelection.route, open(sam, signInAgain = false))
        assertProfileClosedAndSessionKept(sam, "sam")
    }

    /** Token storage hears of a switch a moment later. Here it never does, so it only knows by looking. */
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private class UnnoticedSwitches(registry: ServerRegistry) : ServerRegistry by registry {
        override val activeServerId = unnoticed(registry.activeServerId)
        override val activeAccountId = unnoticed(registry.activeAccountId)

        private fun <T> unnoticed(flow: StateFlow<T>) = object : StateFlow<T> by flow {
            override suspend fun collect(collector: FlowCollector<T>): Nothing = awaitCancellation()
        }
    }

    /** Collaborators this doesn't depend on: they answer nothing and emit nothing. */
    private inline fun <reified T> idle(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            if (Flow::class.java.isAssignableFrom(method.returnType)) emptyFlow<Any>() else Unit
        } as T
}

package org.siloserver.silo.android.auth

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.common.direct.DirectAccount
import org.siloserver.silo.common.direct.SiloDirect
import org.siloserver.silo.model.feature.MetadataAiFeatureStore
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.android.push.PushRemoval
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.model.profile.ActiveProfileStore
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.AuthRepository
import org.siloserver.silo.repository.MetadataAiRepository
import org.siloserver.silo.repository.ProfileRepository
import org.siloserver.silo.repository.RequestsRepository
import java.lang.reflect.Proxy
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SignOutTeardownTest {
    private val events = mutableListOf<String>()
    private val http = HttpClient(MockEngine { events += "logout"; respond("", HttpStatusCode.NoContent) })

    @AfterTest fun tearDown() {
        http.close()
        SiloDirect.install(null)
    }

    @Test
    fun theSiloDirectEnrollmentIsWithdrawnAndClosedBeforeTheLogout() = runTest {
        val tokens = TokenManagerImpl().apply { saveTokens("access", "refresh", 3600) }
        val account = DirectAccount("home", null, "https://home.example", "device", "server", "user", "profile", signedIn = true)
        SiloDirect.install(directWithClient(account, events))
        runCurrent()

        assertTrue(teardown(tokens, nativeSignIn()).signOut())

        assertEquals(listOf("withdraw", "close", "logout"), events)
    }

    @Test
    fun aFreshLoginOnTheSameAccountDuringTheFlushKeepsDirect() = runTest {
        var login = "first"
        val tokens = object : TokenManager by TokenManagerImpl() {
            override suspend fun snapshotCurrentScope() = AuthScopeSnapshot("home", "profile", "https://home.example", null)
            override suspend fun loginSessionId(serverId: String) = login
        }
        val account = DirectAccount("home", null, "https://home.example", "device", "server", "user", "profile", signedIn = true)
        val direct = directWithClient(account, events)
        SiloDirect.install(direct)
        runCurrent()

        assertFalse(teardown(tokens, nativeSignIn(), onFlush = { login = "second" }).signOut())
        assertTrue(events.isEmpty(), "the new login must receive neither withdrawal nor logout")
        assertTrue(direct.state.value.hasClient)
    }

    /**
     * An explicit sign-out asks the server's next provider sign-in to offer
     * another account (`prompt=select_account`): the provider's browser session
     * outlives the Silo one, and would otherwise sign the same person straight
     * back in.
     */
    @Test
    fun signingOutAsksTheSignedOutServerForAnAccountChoice() = runTest {
        val coordinator = nativeSignIn()
        assertFalse(coordinator.accountChoiceRequested("home"))

        teardown(TokenManagerImpl(), coordinator).signOut()

        assertTrue(coordinator.accountChoiceRequested("home"))
        assertFalse(coordinator.accountChoiceRequested("cabin"), "only the server signed out of")
    }

    @Test
    fun theServersPushRegistrationIsRemovedWhileItsCredentialsStillExist() = runTest {
        val tokens = TokenManagerImpl().apply { saveTokens("access", "refresh", 3600) }
        val removedWith = mutableMapOf<String, String?>()

        teardown(tokens, nativeSignIn(), unregisterPush = { removedWith[it] = tokens.getAccessToken(); null }).signOut()

        assertEquals<Map<String, String?>>(mapOf("home" to "access"), removedWith)
        assertNull(tokens.getAccessToken())
    }

    @Test
    fun switchingServersWhileTheSignOutWaitsSignsNobodyOutAndKeepsTheirPushes() = runTest {
        for (during in listOf("settings flush", "push removal")) {
            val tokens = TokenManagerImpl().apply { saveTokens("access", "refresh", 3600) }
            val active = MutableStateFlow<String?>("home")
            val removed = mutableListOf<String>()
            val restored = mutableListOf<String>()

            val signedOut = teardown(
                tokens, nativeSignIn(), active,
                onFlush = { if (during == "settings flush") active.value = "cabin" },
                unregisterPush = {
                    removed += it
                    if (during == "push removal") active.value = "cabin"
                    PushRemoval(it, Any(), ApiResult.Success(Unit))
                },
                restorePush = { restored += it.serverId },
            ).signOut()

            assertFalse(signedOut, during)
            assertEquals("access", tokens.getAccessToken(), "cabin, active by then, keeps its account ($during)")
            // Home keeps its login, so whatever push registration it lost is put back.
            assertEquals<List<String>>(removed, restored, during)
        }
    }

    @Test
    fun aLoginThatTakesOverDuringTheDirectWithdrawalKeepsItsPushes() = runTest {
        var login = "first"
        val tokens = object : TokenManager by TokenManagerImpl() {
            override suspend fun snapshotCurrentScope() = AuthScopeSnapshot("home", "profile", "https://home.example", null)
            override suspend fun loginSessionId(serverId: String) = login
        }
        val account = DirectAccount("home", null, "https://home.example", "device", "server", "user", "profile", signedIn = true)
        SiloDirect.install(directWithClient(account, events, onWithdraw = { login = "second" }))
        runCurrent()
        val restored = mutableListOf<String>()

        assertFalse(
            teardown(
                tokens, nativeSignIn(),
                unregisterPush = { PushRemoval(it, Any(), ApiResult.Success(Unit)) },
                restorePush = { restored += it.serverId },
            ).signOut(),
        )

        assertFalse("logout" in events, "the new login keeps its session")
        assertEquals<List<String>>(listOf("home"), restored)
    }

    @Test
    fun aPushRemovalThatFailsStillSignsOutButCancellationSignsNobodyOut() = runTest {
        val tokens = TokenManagerImpl().apply { saveTokens("access", "refresh", 3600) }

        assertFailsWith<CancellationException> {
            teardown(tokens, nativeSignIn(), unregisterPush = { throw CancellationException("left") }).signOut()
        }
        assertEquals("access", tokens.getAccessToken())

        assertTrue(teardown(tokens, nativeSignIn(), unregisterPush = { error("unreadable push records") }).signOut())
        assertNull(tokens.getAccessToken())
    }

    private fun TestScope.nativeSignIn() = NativeSignInCoordinator(
        InMemoryPendingNativeSignInStore(),
        idle(),
        backgroundScope,
        InMemoryAccountChoiceStore(),
    )

    private fun teardown(
        tokens: TokenManager,
        coordinator: NativeSignInCoordinator,
        activeServerId: MutableStateFlow<String?> = MutableStateFlow("home"),
        onFlush: () -> Unit = {},
        unregisterPush: suspend (String) -> PushRemoval? = { null },
        restorePush: suspend (PushRemoval) -> Unit = {},
    ) = SignOutTeardown(
        authRepository = AuthRepository(AuthApi(http, ApiV2Gate.Unrestricted), tokens),
        playerSettingsStore = idle<PlayerSettingsStore>(mapOf("flushPendingDeviceSettings" to onFlush)),
        libraryPlaybackPrefsStore = idle(),
        overlayPrefsStore = idle(),
        activeProfileStore = ActiveProfileStore(ProfileRepository(ProfileApi(http, ApiV2Gate.Unrestricted), tokens)),
        cardPresentationStore = idle(),
        seekIntervalStore = idle(),
        titleArtStore = idle(),
        episodeSpoilerStore = idle(),
        requestsFeatureStore = RequestsFeatureStore(RequestsRepository(idle())),
        metadataAiFeatureStore = MetadataAiFeatureStore(MetadataAiRepository(idle())),
        serverRegistry = idle(mapOf("getActiveServerId" to activeServerId, "getActiveAccountId" to MutableStateFlow<String?>(null))),
        nativeSignIn = coordinator,
        unregisterPush = { serverId, _ -> unregisterPush(serverId) },
        restorePush = restorePush,
    )

    /**
     * Collaborators the sign-out doesn't depend on: they answer nothing and emit
     * nothing, except a [values] entry, which is returned, or run when it is a
     * function.
     */
    private inline fun <reified T> idle(values: Map<String, Any> = emptyMap()): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            when (val value = values[method.name]) {
                is Function0<*> -> value().let { Unit }
                null -> if (Flow::class.java.isAssignableFrom(method.returnType)) emptyFlow<Any>() else Unit
                else -> value
            }
        } as T
}

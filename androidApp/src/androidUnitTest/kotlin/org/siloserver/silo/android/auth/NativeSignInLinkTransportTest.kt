package org.siloserver.silo.android.auth

import kotlinx.coroutines.selects.select
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.siloserver.silo.android.ui.screens.settings.SignInSettingsViewModel
import org.siloserver.silo.model.auth.SecondFactorChallenge
import org.siloserver.silo.repository.RecentSecondFactor
import org.siloserver.silo.repository.ExternalSignInRepository
import org.siloserver.silo.repository.ServerIdentityRepository
import org.siloserver.silo.network.api.DefaultServerIdentityApi
import org.siloserver.silo.network.api.ExternalSignInApi
import androidx.lifecycle.ViewModelStore
import android.net.Uri
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import android.app.Application
import android.content.Context
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.EncryptedTokenManagerImpl
import org.siloserver.silo.network.SiloAuthPlugin
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.api.DefaultExternalSignInApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.AuthRepository
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A server saved at its LAN address signs in and links there, through the
 * app's own registry, token manager, [SiloAuthPlugin] and API: the code and
 * the account's bearer go to the LAN address, and the saved server keeps its
 * address and id (no move, no second entry).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
@OptIn(ExperimentalCoroutinesApi::class)
class NativeSignInLinkTransportTest {
    private class Sent(val url: String, val authorization: String?)

    private val sent = mutableListOf<Sent>()
    private val http = HttpClient(
        MockEngine { request ->
            sent += Sent(request.url.toString(), request.headers[HttpHeaders.Authorization])
            if (request.url.encodedPath.endsWith("/auth/oauth/complete")) {
                respond(
                    """{"access_token":"sso-access","refresh_token":"sso-refresh","expires_in":3600,"next":"/",""" +
                        """"user":{"id":"1","username":"alice","email":"a@example.test","role":"user"}}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
            } else {
                respond("", HttpStatusCode.NoContent)
            }
        },
    )

    @AfterTest fun tearDown() = http.close()

    private inner class Fixture {
        val prefs = RuntimeEnvironment.getApplication()
            .getSharedPreferences("native-sign-in-link-transport", Context.MODE_PRIVATE)
            .also { it.edit().clear().commit() }
        var registry = AndroidServerRegistry(prefs)
        lateinit var tokens: EncryptedTokenManagerImpl
        lateinit var lanId: String
        lateinit var completer: RepositoryNativeSignInCompleter

        suspend fun savedAtLan(signedIn: Boolean): AuthScopeSnapshot? {
            lanId = registry.addOrUpdate(LAN)
            registry.setVerifiedServerId(lanId, "srv-1")
            registry.switchTo(lanId)
            build()
            tokens.switchActiveServer(lanId)
            if (signedIn) tokens.replaceAccountSession(serverId = lanId, accessToken = "lan-access", refreshToken = "lan-refresh", expiresIn = 3600)
            return tokens.snapshotCurrentScope()
        }

        /** A new process: a new registry and token manager over the same saved state. */
        fun recreate() {
            registry = AndroidServerRegistry(prefs)
            build()
        }

        private fun build() {
            tokens = EncryptedTokenManagerImpl(prefs, registry)
            val client = http.config {
                install(ContentNegotiation) { json(SiloJson) }
                install(SiloAuthPlugin) { tokenManager = tokens }
            }
            completer = RepositoryNativeSignInCompleter(
                authRepository = AuthRepository(AuthApi(client, ApiV2Gate.Unrestricted), tokens, serverRegistry = registry),
                api = DefaultExternalSignInApi(client, ApiV2Gate.Unrestricted),
                tokenManager = tokens,
            )
        }

        fun flow(purpose: NativeSignInPurpose, loginSessionId: String? = null) = PendingNativeSignIn(
            purpose = purpose,
            serverEntryId = lanId,
            verifiedServerId = "srv-1",
            startOrigin = LAN,
            appState = "state",
            codeVerifier = "verifier",
            providerName = "Keycloak",
            startedAtEpochMs = 0L,
            loginSessionId = loginSessionId,
        )
    }

    @Test
    fun aLanSavedServerSignsInAndStaysOnItsLanAddress() = runTest {
        val f = Fixture()
        f.savedAtLan(signedIn = false)

        assertIs<ApiResult.Success<*>>(f.completer.signIn(f.flow(NativeSignInPurpose.SignIn), "code-1"))

        assertEquals("$LAN/api/v2/auth/oauth/complete", sent.single().url)
        val saved = f.registry.entries.value.single()
        assertEquals(f.lanId, saved.id)
        assertEquals(LAN, saved.url, "the saved address never changes")
        assertEquals(f.lanId, f.registry.activeServerId.value)
        assertEquals("sso-access", f.tokens.getAccessToken())
    }

    @Test
    fun linkingConfirmsAtTheLanAddressWithTheAccountsBearer() = runTest {
        val f = Fixture()
        requireNotNull(f.savedAtLan(signedIn = true))

        assertIs<ApiResult.Success<Unit>>(f.completer.link(f.flow(NativeSignInPurpose.Link, f.tokens.loginSessionId(f.lanId)), "code-1"))

        val confirmation = sent.single()
        assertEquals("$LAN/api/v2/account/identities/link-complete", confirmation.url)
        assertEquals("Bearer lan-access", confirmation.authorization)
        assertEquals(LAN, f.registry.entries.value.single().url)
        assertEquals("lan-access", f.tokens.getAccessToken(), "the session stays signed in")
    }

    /**
     * The system killed the app while the browser was open: a new token
     * manager over the same saved credentials still confirms the link, since
     * the login it began with is still signed in.
     */
    @Test
    fun aLinkFinishesAfterTheProcessIsRecreated() = runTest {
        val f = Fixture()
        requireNotNull(f.savedAtLan(signedIn = true))
        val linking = f.flow(NativeSignInPurpose.Link, requireNotNull(f.tokens.loginSessionId(f.lanId)))

        f.recreate()

        assertIs<ApiResult.Success<Unit>>(f.completer.link(linking, "code-1"))
        assertEquals("$LAN/api/v2/account/identities/link-complete", sent.single().url)
    }

    /**
     * A password sign-in while the browser was open supersedes the provider
     * flow. Nor is a code sent for a flow begun at another address, for
     * another saved server, or by another login.
     */
    @Test
    fun aSignInSinceTheFlowBeganInstallsNothing() = runTest {
        val f = Fixture()
        f.savedAtLan(signedIn = false)
        val flow = f.flow(NativeSignInPurpose.SignIn, f.tokens.loginSessionId(f.lanId))
        f.tokens.replaceAccountSession(serverId = f.lanId, accessToken = "pw-access", refreshToken = "pw-refresh", expiresIn = 3600)

        val refused = assertIs<ApiResult.Error>(f.completer.signIn(flow, "code-1"))

        assertEquals(NativeSignInMessages.ACCOUNT_CHANGED, NativeSignInCoordinator.completionReason(refused))

        val linking = f.flow(NativeSignInPurpose.Link, f.tokens.loginSessionId(f.lanId))
        for (stale in listOf(
            linking.copy(startOrigin = "https://silo.example.test"),
            linking.copy(serverEntryId = "another-server"),
            linking.copy(loginSessionId = "another-login"),
        )) {
            assertIs<ApiResult.Error>(f.completer.link(stale, "code-1"))
        }
        val moved = linking.copy(purpose = NativeSignInPurpose.SignIn, startOrigin = "https://silo.example.test")
        assertIs<ApiResult.Error>(f.completer.signIn(moved, "code-1"))
        assertTrue(sent.isEmpty())
        assertEquals("pw-access", f.tokens.getAccessToken())
    }

    private companion object {
        const val LAN = "http://192.168.1.10:8096"
    }

    /**
     * The link finishes outside any screen, so one that the server refuses
     * after the person left account settings would open its code step over
     * whatever comes next.
     */
    @Test
    fun aLinkAsksForACodeOnlyWhileAccountSettingsAreOpen() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            for (left in listOf(false, true)) {
                val f = Fixture()
                requireNotNull(f.savedAtLan(signedIn = true))
                val sentLink = CompletableDeferred<Unit>()
                val refusal = CompletableDeferred<Unit>()
                val api = object : ExternalSignInApi by DefaultExternalSignInApi(http, ApiV2Gate.Unrestricted) {
                    override suspend fun completeLink(scope: AuthScopeSnapshot, code: String, codeVerifier: String): ApiResult<Unit> {
                        sentLink.complete(Unit)
                        refusal.await()
                        return ApiResult.Error(403, "recent_second_factor_required", "", secondFactor = SecondFactorChallenge(methods = listOf("totp")))
                    }
                }
                val codeStep = RecentSecondFactor({ _, _ -> ApiResult.Success(Unit) }, { null })
                val completer = RepositoryNativeSignInCompleter(
                    AuthRepository(AuthApi(http, ApiV2Gate.Unrestricted), f.tokens, serverRegistry = f.registry), api, f.tokens, codeStep,
                )
                val coordinator = NativeSignInCoordinator(InMemoryPendingNativeSignInStore(), completer, backgroundScope, InMemoryAccountChoiceStore())
                val settings = ViewModelStore()
                settings.put(
                    "settings",
                    SignInSettingsViewModel(
                        ExternalSignInRepository(api), f.tokens, f.registry,
                        ServerIdentityRepository(f.registry, DefaultServerIdentityApi(http)), coordinator,
                    ),
                )
                val start = coordinator.begin(
                    NativeSignInPurpose.Link, f.lanId, LAN, "srv-1", "Keycloak", "/api/v2/auth/oauth/start",
                    linkTicket = "ticket", loginSessionId = f.tokens.loginSessionId(f.lanId),
                )
                val state = requireNotNull(Uri.parse(assertIs<NativeSignInStart.Open>(start).url).getQueryParameter("app_state"))
                val finishing = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    coordinator.finish(NativeSignInCallback("code-1", state, "srv-1", null, link = true, iss = LAN))
                }
                sentLink.await()
                if (left) settings.clear()
                refusal.complete(Unit)
                val finished = launch { finishing.join() }
                val asked = select<Boolean> {
                    async { codeStep.prompt.first { it != null } }.also { finished.invokeOnCompletion { _ -> it.cancel() } }.onJoin { finishing.isActive }
                    finished.onJoin { false }
                }
                assertEquals(!left, asked, "left=$left")
                finishing.cancel(); settings.clear()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }
}

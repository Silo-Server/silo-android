package org.siloserver.silo.android.auth

import android.app.Application
import android.content.Context
import android.os.Bundle
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.navigation.createGraph
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.siloserver.silo.android.ui.navigation.Route
import org.siloserver.silo.android.ui.navigation.signInPageId
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.EncryptedTokenManagerImpl
import org.siloserver.silo.network.SiloAuthPlugin
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.api.DefaultExternalSignInApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.AuthRepository

/**
 * Add an account, opened in the browser while the first account stays open,
 * when its sign-in page is replaced without Back. On the app's own registry,
 * token manager, saved flow and navigation stack.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class SignInPageGoneTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val prefs = context.getSharedPreferences("sign-in-page-gone", Context.MODE_PRIVATE)
    private val sent = mutableListOf<String>()
    private val http = HttpClient(
        MockEngine { request ->
            sent += request.url.encodedPath
            respond(
                """{"access_token":"second-access","refresh_token":"second-refresh","expires_in":3600,"next":"/",""" +
                    """"user":{"id":"2","username":"second","email":"second@example.test","role":"user"}}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        },
    )

    @AfterTest
    fun tearDown() = http.close()

    /** Every Time: Android ended Silo, and the next launch closed the profile and put the picker over the restored screens. */
    @Test
    fun aRedirectAfterALaunchThatAsksWhoIsWatchingSignsNobodyIn() = runTest {
        val state: String
        val screens: Bundle?
        App(this).run {
            state = startAddingAnAccount()
            screens = this.screens.saveState()
        }
        val restored = App(this, screens)
        restored.tokens.setProfileId(null)
        restored.replaceScreens(Route.ProfileSelection.route)
        restored.assertRedirectLeavesTheFirstAccount(state)
    }

    @Test
    fun aRedirectAfterANotificationOpenedAnotherProfileSignsNobodyIn() = runTest {
        val app = App(this)
        val state = app.startAddingAnAccount()
        app.tokens.setProfileId("kids")
        app.replaceScreens(Route.OnboardingTour.route)
        app.assertRedirectLeavesTheFirstAccount(state)
        assertEquals("kids", app.tokens.getProfileId())
    }

    /** An expired invitation opens over the sign-in page, and its way back is a new sign-in page. */
    @Test
    fun aRedirectAfterAnInvitationLedToANewSignInPageSignsNobodyIn() = runTest {
        val app = App(this)
        val state = app.startAddingAnAccount()
        app.screens.navigate(INVITATION)
        runCurrent()
        app.replaceScreens(Route.Login.route)
        app.assertRedirectLeavesTheFirstAccount(state)
    }

    /** The same page, with something over it or after Android ended Silo, still takes its account. */
    @Test
    fun aRedirectToTheRestoredSignInPageSignsIn() = runTest {
        val state: String
        val screens: Bundle?
        App(this).run {
            state = startAddingAnAccount()
            this.screens.navigate(INVITATION)
            screens = this.screens.saveState()
        }
        val restored = App(this, screens)
        val first = restored.registry.activeAccountId.value
        restored.screens.popBackStack()
        runCurrent()

        restored.redirect(state)

        assertNotEquals(first, restored.registry.activeAccountId.value)
    }

    /** The redirect itself started Silo again: its account is open before the picker replaces the page. */
    @Test
    fun anAccountThatIsAlreadyInGetsItsPicker() = runTest {
        val app = App(this)
        val state = app.startAddingAnAccount()
        val first = app.registry.activeAccountId.value

        app.redirect(state)
        assertEquals(0, app.accountsShown, "the sign-in page is still there to show it")
        app.replaceScreens(Route.ProfileSelection.route)

        assertNotEquals(first, app.registry.activeAccountId.value)
        assertEquals(1, app.accountsShown)
    }

    /** One process of the app, over what the one before it saved. */
    private inner class App(private val test: TestScope, restored: Bundle? = null) {
        val registry = AndroidServerRegistry(prefs)
        val tokens = EncryptedTokenManagerImpl(prefs, registry)
        val coordinator: NativeSignInCoordinator
        val screens = NavHostController(context).apply {
            navigatorProvider.addNavigator(ComposeNavigator())
            restoreState(restored)
            graph = createGraph(startDestination = Route.Home.route) {
                listOf(Route.Home, Route.ServerList, Route.Login, Route.ProfileSelection, Route.OnboardingTour)
                    .forEach { composable(it.route) {} }
                composable(INVITATION) {}
            }
        }
        var accountsShown = 0

        init {
            val client = http.config {
                install(ContentNegotiation) { json(SiloJson) }
                install(SiloAuthPlugin) { tokenManager = tokens }
            }
            val completer = RepositoryNativeSignInCompleter(
                authRepository = AuthRepository(AuthApi(client, ApiV2Gate.Unrestricted), tokens, serverRegistry = registry),
                api = DefaultExternalSignInApi(client, ApiV2Gate.Unrestricted),
                tokenManager = tokens,
            )
            coordinator =
                NativeSignInCoordinator(SharedPrefsPendingNativeSignInStore(prefs), completer, test.backgroundScope, InMemoryAccountChoiceStore())
            test.backgroundScope.launch { coordinator.followSignInPage(screens.signInPageId()) { accountsShown++ } }
            test.runCurrent()
        }

        /** Signed in with a profile open, then Settings, Add an account, and a provider. Returns the flow's `state`. */
        suspend fun startAddingAnAccount(): String {
            val server = registry.addOrUpdate(SERVER)
            registry.setVerifiedServerId(server, "srv-1")
            registry.switchTo(server)
            tokens.switchActiveServer(server)
            tokens.replaceAccountSession(serverId = server, accessToken = "first-access", refreshToken = "first-refresh", expiresIn = 3600)
            tokens.setProfileId("main")
            screens.navigate(Route.ServerList.route)
            screens.navigate(Route.Login.route)
            test.runCurrent()
            val start = coordinator.begin(
                purpose = NativeSignInPurpose.SignIn,
                serverEntryId = server,
                serverUrl = SERVER,
                verifiedServerId = "srv-1",
                providerName = "Keycloak",
                nativeStartPath = START_PATH,
                loginSessionId = assertNotNull(tokens.loginSessionId(server)),
            )
            return assertIs<NativeSignInStart.Open>(start).url.substringAfter("app_state=").substringBefore('&')
        }

        /** As a launch and a notification do. */
        fun replaceScreens(route: String) {
            screens.navigate(route) {
                popUpTo(0) { inclusive = true }
                launchSingleTop = true
            }
            test.runCurrent()
        }

        suspend fun redirect(state: String) {
            coordinator.finish(NativeSignInCallback(code = "code-1", state = state, server = "srv-1", error = null, link = false, iss = SERVER))
            test.runCurrent()
        }

        suspend fun assertRedirectLeavesTheFirstAccount(state: String) {
            val account = assertNotNull(registry.activeAccountId.value)
            redirect(state)
            assertEquals(account, registry.activeAccountId.value)
            assertEquals("first-access", tokens.getAccessToken())
            assertEquals(emptyList(), sent, "the code is worth nothing now")
            assertEquals(NativeSignInMessages.ACCOUNT_CHANGED, assertIs<NativeSignInResult.Failed>(coordinator.result.value).reason)
            assertEquals(0, accountsShown)
        }
    }

    private companion object {
        const val SERVER = "https://silo.example.test"
        const val INVITATION = "invitation"
        const val START_PATH = "/api/v2/auth/oauth/5/native/start"
    }
}

package org.siloserver.silo.android.ui.screens.settings

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.siloserver.silo.android.auth.InMemoryAccountChoiceStore
import org.siloserver.silo.android.auth.InMemoryPendingNativeSignInStore
import org.siloserver.silo.android.auth.NativeSignInCallback
import org.siloserver.silo.android.auth.NativeSignInCoordinator
import org.siloserver.silo.android.auth.NativeSignInPurpose
import org.siloserver.silo.android.auth.NativeSignInStart
import org.siloserver.silo.android.auth.RepositoryNativeSignInCompleter
import org.siloserver.silo.model.auth.AccountIdentity
import org.siloserver.silo.model.auth.SecondFactorChallenge
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.EncryptedTokenManagerImpl
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.api.DefaultExternalSignInApi
import org.siloserver.silo.network.api.DefaultServerIdentityApi
import org.siloserver.silo.network.api.ExternalSignInApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.AuthRepository
import org.siloserver.silo.repository.ExternalSignInRepository
import org.siloserver.silo.repository.RecentSecondFactor
import org.siloserver.silo.repository.ServerIdentityRepository
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * A change started on the External sign-in page asks for a code only while
 * the person is still on that visit to it. Its view model belongs to Settings
 * and outlives the page.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SignInPageLeftTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val http = HttpClient(MockEngine { respond("", HttpStatusCode.NotFound) })
    private val appScope = CoroutineScope(Job() + Dispatchers.Main.immediate)
    private val refusal = CompletableDeferred<Unit>()
    private var requests = 0
    private val codeStep = RecentSecondFactor({ _, _ -> ApiResult.Success(Unit) }, { null })
    private lateinit var tokens: EncryptedTokenManagerImpl
    private lateinit var serverId: String
    private lateinit var coordinator: NativeSignInCoordinator
    private lateinit var viewModel: SignInSettingsViewModel
    private lateinit var navController: NavHostController
    private var paneOpen by mutableStateOf(true)

    /** Refuses the first change once [refusal] completes, then accepts. */
    private suspend fun change(): ApiResult<Unit> {
        if (++requests > 1) return ApiResult.Success(Unit)
        refusal.await()
        return ApiResult.Error(403, "recent_second_factor_required", "", secondFactor = SecondFactorChallenge(methods = listOf("totp")))
    }

    @Before
    fun setUp() = runBlocking {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("sign-in-page-left", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val registry = AndroidServerRegistry(prefs)
        serverId = registry.addOrUpdate(SERVER)
        registry.switchTo(serverId)
        tokens = EncryptedTokenManagerImpl(prefs, registry)
        tokens.switchActiveServer(serverId)
        tokens.replaceAccountSession(serverId = serverId, accessToken = "access", refreshToken = "refresh", expiresIn = 3600)
        val api = object : ExternalSignInApi by DefaultExternalSignInApi(http, ApiV2Gate.Unrestricted) {
            override suspend fun deleteIdentity(scope: AuthScopeSnapshot, identityId: String) = change()
            override suspend fun completeLink(scope: AuthScopeSnapshot, code: String, codeVerifier: String) = change()
        }
        val auth = AuthRepository(AuthApi(http, ApiV2Gate.Unrestricted), tokens, serverRegistry = registry)
        coordinator = NativeSignInCoordinator(
            InMemoryPendingNativeSignInStore(),
            RepositoryNativeSignInCompleter(auth, api, tokens, codeStep),
            appScope,
            InMemoryAccountChoiceStore(),
        )
        viewModel = SignInSettingsViewModel(
            ExternalSignInRepository(api, codeStep), tokens, registry,
            ServerIdentityRepository(registry, DefaultServerIdentityApi(http)), coordinator,
        )
    }

    @After
    fun tearDown() {
        viewModel.viewModelScope.cancel()
        appScope.cancel()
        http.close()
    }

    private fun showPhonePage() {
        composeRule.setContent {
            navController = rememberNavController()
            NavHost(navController, startDestination = "settings") {
                composable("settings") { BasicText("Settings") }
                composable("page") { SettingsExternalSignInScreen(viewModel, onBackClick = {}) }
            }
        }
        openPage()
    }

    private fun openPage() {
        composeRule.runOnIdle { navController.navigate("page") }
        composeRule.waitForIdle()
    }

    private fun goBack() {
        composeRule.runOnIdle { navController.popBackStack() }
        composeRule.waitForIdle()
    }

    private fun disconnect() {
        composeRule.runOnIdle {
            viewModel.onDisconnect(AccountIdentity("i1", "p1", "oidc", "Keycloak", "river", "", "", "2026-01-01T00:00:00Z", null))
            viewModel.onConfirmDisconnect()
        }
        composeRule.waitUntil { requests == 1 }
    }

    private fun refuse(ended: () -> Boolean = { !viewModel.uiState.value.busy }) {
        refusal.complete(Unit)
        composeRule.waitUntil { codeStep.prompt.value != null || ended() }
    }

    private fun beginLink(): NativeSignInCallback = runBlocking {
        val start = coordinator.begin(
            NativeSignInPurpose.Link, serverId, SERVER, "srv-1", "Keycloak", "/api/v2/auth/oauth/start",
            linkTicket = "ticket", loginSessionId = tokens.loginSessionId(serverId),
        )
        val state = Uri.parse(assertIs<NativeSignInStart.Open>(start).url).getQueryParameter("app_state")
        NativeSignInCallback("code-1", state, "srv-1", null, link = true, iss = SERVER)
    }

    private fun redirect(callback: NativeSignInCallback): Job =
        appScope.launch { coordinator.finish(callback) }.also { job ->
            composeRule.waitUntil { requests == 1 || job.isCompleted }
            assertEquals(1, requests, "the link was sent: ${coordinator.result.value}")
        }

    private fun assertNothingAsked() {
        assertNull(codeStep.prompt.value, "no prompt over the next screen")
        assertEquals(1, requests, "the change isn't sent again")
    }

    private fun assertAskedAndFinished() {
        assertNotNull(codeStep.prompt.value, "the prompt opens")
        composeRule.runOnIdle {
            codeStep.onCodeChanged("123456")
            codeStep.submit()
        }
        composeRule.waitUntil { requests == 2 }
    }

    @Test
    fun backBeforeTheRefusalLeavesTheIdentityConnected() {
        showPhonePage()
        disconnect()
        goBack()
        refuse()
        assertNothingAsked()
    }

    @Test
    fun openingThePageAgainDoesNotBringTheOldDisconnectBack() {
        showPhonePage()
        disconnect()
        goBack()
        openPage()
        refuse()
        assertNothingAsked()
    }

    @Test
    fun anotherTabletCategoryBeforeTheRefusalLeavesTheIdentityConnected() {
        composeRule.setContent { if (paneOpen) SettingsExternalSignInPane(viewModel) else BasicText("Playback") }
        disconnect()
        composeRule.runOnIdle { paneOpen = false }
        composeRule.waitForIdle()
        refuse()
        assertNothingAsked()
    }

    @Test
    fun stayingOnThePageAsksForACodeAndDisconnects() {
        showPhonePage()
        disconnect()
        refuse()
        assertAskedAndFinished()
    }

    @Test
    fun anActivityMadeAgainKeepsTheDisconnect() {
        showPhonePage()
        disconnect()
        composeRule.activityRule.scenario.recreate()
        refuse()
        assertAskedAndFinished()
    }

    /** A small tablet turned to one pane drops the pane, but its page is still the open one. */
    @Test
    fun turningATabletKeepsTheDisconnect() {
        composeRule.setContent { if (paneOpen) SettingsExternalSignInPane(viewModel, closed = { false }) }
        disconnect()
        composeRule.runOnIdle { paneOpen = false }
        composeRule.waitForIdle()
        refuse()
        assertAskedAndFinished()
    }

    @Test
    fun aLinkBackFromTheBrowserAsksForACode() {
        showPhonePage()
        val callback = beginLink()
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        val finishing = redirect(callback)
        refuse(finishing::isCompleted)
        assertAskedAndFinished()
    }

    @Test
    fun aLinkAsksNobodyOnceItsPageWasLeft() {
        showPhonePage()
        val finishing = redirect(beginLink())
        goBack()
        refuse(finishing::isCompleted)
        assertNothingAsked()
    }

    private companion object {
        const val SERVER = "http://silo.test"
    }
}

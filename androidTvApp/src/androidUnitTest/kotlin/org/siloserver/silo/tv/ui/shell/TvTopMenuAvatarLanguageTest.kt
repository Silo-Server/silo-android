package org.siloserver.silo.tv.ui.shell

import android.app.Application
import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.network.ServerRegistry
import java.lang.reflect.Proxy
import java.util.Locale

/** The activity stays open when the app's language changes, so the avatar's letter has to follow by itself. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w960dp-h540dp-land-television-xhdpi")
class TvTopMenuAvatarLanguageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val before = LocaleList.getDefault()
    private var configuration by mutableStateOf(inLanguage("en"))

    /** The profile picture asks for the server's address. There is no server here. */
    @Before
    fun setUp() {
        val noServer = Proxy.newProxyInstance(ServerRegistry::class.java.classLoader, arrayOf(ServerRegistry::class.java)) { _, method, _ ->
            if (method.name == "getActiveEntry") MutableStateFlow(null) else error("unexpected ${method.name}")
        } as ServerRegistry
        startKoin { modules(module { single { noServer } }) }
    }

    @After
    fun tearDown() {
        stopKoin()
        LocaleList.setDefault(before)
    }

    @Test
    fun theInitialFollowsALanguageChange() {
        composeRule.setContent {
            CompositionLocalProvider(LocalConfiguration provides configuration) {
                TvTopMenuBar(
                    selectedRoot = TvRootDestination.Home,
                    destinations = listOf(TvRootDestination.Home),
                    accountState = TvAccountState(displayName = "irem"),
                    onSelectRoot = {},
                    onLiveTvClick = {},
                    onSearchClick = {},
                    onProfileClick = {},
                    onProfileDwell = {},
                    onProfileBlur = {},
                    onEnterProfileMenu = {},
                    onMoveDown = {},
                    isMenuFocused = false,
                    onMenuFocusChange = { _, _ -> },
                    isFocusSuppressed = false,
                    focusRequest = 0,
                    focusRequestTarget = TvTopMenuPanel.Root(TvRootDestination.Home),
                    focusRequestSuppressesDwell = true,
                    profileFocusRequest = 0,
                )
            }
        }
        composeRule.onNodeWithText("I").assertIsDisplayed()

        composeRule.runOnIdle { configuration = inLanguage("tr") }
        composeRule.onNodeWithText("\u0130").assertIsDisplayed()
    }

    private fun inLanguage(tag: String): Configuration {
        val locales = LocaleList(Locale.forLanguageTag(tag))
        LocaleList.setDefault(locales)
        return Configuration().apply { setLocales(locales) }
    }
}

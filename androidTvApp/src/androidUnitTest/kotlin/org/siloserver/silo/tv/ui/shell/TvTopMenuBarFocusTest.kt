package org.siloserver.silo.tv.ui.shell

import android.app.Application
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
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
import org.robolectric.annotation.GraphicsMode
import org.siloserver.silo.network.ServerRegistry
import java.lang.reflect.Proxy
import kotlin.test.assertEquals

/** Focus in the top menu bar. The window is too narrow for all tabs, so they scroll. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // Text gets its real width.
@Config(sdk = [35], application = Application::class, qualifiers = "w480dp-h540dp-land-television-xhdpi")
class TvTopMenuBarFocusTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val movies = TvRootDestination.LibraryType(TvLibraryTabType.Movies)
    private val series = TvRootDestination.LibraryType(TvLibraryTabType.Series)
    private val page = FocusRequester()
    private var openRoot by mutableStateOf<TvRootDestination>(TvRootDestination.Home)
    private var tab by mutableStateOf<TvRootDestination>(TvRootDestination.Home)
    private var backs by mutableIntStateOf(0)
    private var profileBacks by mutableIntStateOf(0)

    /** The profile picture asks for the server's address. There is no server here. */
    @Before
    fun setUp() {
        val noServer = Proxy.newProxyInstance(ServerRegistry::class.java.classLoader, arrayOf(ServerRegistry::class.java)) { _, method, _ ->
            if (method.name == "getActiveEntry") MutableStateFlow(null) else error("unexpected ${method.name}")
        } as ServerRegistry
        startKoin { modules(module { single { noServer } }) }
    }

    @After
    fun tearDown() = stopKoin()

    @Test
    fun afterBackFocusWalksThroughEveryTabAndTheStripFollows() {
        showBar()
        composeRule.onNodeWithText("Live").assertIsNotDisplayed()
        back(to = TvRootDestination.Home)

        assertEquals(TABS + "V", listOf(focused()) + List(TABS.size) { focusAfter(Key.DirectionRight) })
        composeRule.onNodeWithText("Live").assertIsDisplayed()
        composeRule.runOnIdle { profileBacks++ }
        composeRule.waitForIdle()
        assertEquals("V", focused())
        assertEquals(TABS.reversed() + "Search", List(TABS.size + 1) { focusAfter(Key.DirectionLeft) })
    }

    @Test
    fun upFromThePageLandsOnTheOpenTab() {
        openRoot = TvRootDestination.Calendar
        showBar()
        composeRule.runOnIdle { page.requestFocus() }

        assertEquals("Calendar", focusAfter(Key.DirectionUp))
    }

    private fun showBar() = composeRule.setContent {
        Column {
            TvTopMenuBar(
                selectedRoot = openRoot,
                destinations = listOf(TvRootDestination.Home, movies, series, TvRootDestination.ForYou, TvRootDestination.Calendar),
                accountState = TvAccountState(displayName = "Viewer"),
                onSelectRoot = {},
                onLiveTvClick = {},
                onSearchClick = {},
                onProfileClick = {},
                onProfileDwell = {},
                onProfileBlur = {},
                onEnterProfileMenu = {},
                onMoveDown = {},
                isMenuFocused = true,
                onMenuFocusChange = { _, _ -> },
                isFocusSuppressed = false,
                focusRequest = backs,
                focusRequestTarget = TvTopMenuPanel.Root(tab),
                focusRequestSuppressesDwell = true,
                profileFocusRequest = profileBacks,
            )
            Box(Modifier.size(10.dp).focusRequester(page).focusable())
        }
    }

    /** What the shell does on Back from a page or an open menu: focus goes to the tab, without opening its menu. */
    private fun back(to: TvRootDestination) {
        composeRule.runOnIdle { page.requestFocus() }
        composeRule.runOnIdle {
            tab = to
            backs++
        }
        composeRule.waitForIdle()
    }

    private fun focusAfter(key: Key): String {
        composeRule.onRoot().performKeyInput { pressKey(key) }
        composeRule.waitForIdle()
        return focused()
    }

    private fun focused(): String {
        val node = composeRule.onAllNodes(isFocused()).fetchSemanticsNodes().singleOrNull() ?: return "nothing"
        val texts = node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.map { it.text }
        return (texts + node.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }).joinToString()
    }

    private companion object {
        val TABS = listOf("Home", "Movies", "Series", "For You", "Calendar", "Live")
    }
}

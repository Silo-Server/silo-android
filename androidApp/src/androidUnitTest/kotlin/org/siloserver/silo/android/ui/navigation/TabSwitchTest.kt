package org.siloserver.silo.android.ui.navigation

import android.app.Application
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.dialog
import androidx.navigation.compose.rememberNavController
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a tab or a page opened over it shows: whatever its viewer left there. */
class LeftBehind : ViewModel() {
    var words = ""
    var cleared = false

    override fun onCleared() {
        cleared = true
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TabSwitchTest {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var navController: NavHostController
    private lateinit var switchTab: (String) -> Unit
    private lateinit var shown: LeftBehind
    private var person = "Ana"

    @Composable
    private fun App() {
        navController = rememberNavController()
        switchTab = rememberTabSwitch(navController) { person }
        NavHost(navController, startDestination = PICKER) {
            composable(PICKER) { BasicText("Who's watching?") }
            (Tab.entries.map { it.route } + SEARCH).forEach { route ->
                composable(route) {
                    shown = viewModel { LeftBehind() }
                    BasicText(route)
                }
            }
            dialog(REMOTE) { BasicText("Remote") }
        }
    }

    private fun open(route: String) = composeRule.runOnIdle { navController.navigate(route) }

    private fun tap(tab: Tab) {
        composeRule.runOnIdle { switchTab(tab.route) }
        composeRule.waitForIdle()
    }

    private fun leave(words: String): LeftBehind = composeRule.runOnIdle { shown.apply { this.words = words } }

    private fun shownWords(): String = composeRule.runOnIdle { shown.words }

    private fun route(): String? = composeRule.runOnIdle { navController.currentDestination?.route }

    private fun routeBelow(): String? =
        composeRule.runOnIdle { navController.previousBackStackEntry?.destination?.route }

    /** The picker replaces everything, then the chosen profile's Home does. */
    private fun choose(next: String) {
        composeRule.runOnIdle { navController.navigate(PICKER) { popUpTo(0) { inclusive = true } } }
        composeRule.runOnIdle {
            person = next
            navController.navigate(Tab.Home.route) { popUpTo(0) { inclusive = true } }
        }
        composeRule.waitForIdle()
    }

    @Test
    fun theNextPersonFindsNewTabs() {
        composeRule.setContent { App() }
        choose("Ana")
        val left = Tab.entries.filter { it != Tab.Home }.map { tab ->
            tap(tab)
            leave("Ana's ${tab.route}")
        }
        tap(Tab.Home)

        choose("Ben")
        Tab.entries.filter { it != Tab.Home }.forEach { tab ->
            tap(tab)
            assertEquals("", shownWords(), tab.route)
        }
        assertTrue(left.all { it.cleared }, "Ana's pages are gone, not only hidden")
    }

    /** A link to a tab can leave a page open over Home, which Home then keeps. */
    @Test
    fun theNextPersonDoesNotFindASearchLeftOverHome() {
        composeRule.setContent { App() }
        choose("Ana")
        open(SEARCH)
        leave("Ana's search")
        tap(Tab.Downloads)

        choose("Ben")
        tap(Tab.Libraries)
        assertEquals(Tab.Home.route, routeBelow(), "Ben's own Home stays open")
        tap(Tab.Home)
        assertEquals(Tab.Home.route, route())
    }

    /** The TV remote is a dialog, which closes itself when a link opens a tab over it. */
    @Test
    fun aLinkToATabWhileTheRemoteIsOpenLeavesHomeOpen() {
        composeRule.setContent { App() }
        choose("Ana")
        open(REMOTE)
        tap(Tab.Downloads)
        assertEquals(Tab.Home.route, routeBelow(), "the first tab since Silo started")

        choose("Ben")
        open(REMOTE)
        tap(Tab.Downloads)
        assertEquals(Tab.Home.route, routeBelow(), "the first tab after a change of person")
    }

    @Test
    fun aTabKeepsItsOwnersPages() {
        composeRule.setContent { App() }
        choose("Ana")
        tap(Tab.Libraries)
        leave("Ana's libraries")
        tap(Tab.Calendar)
        tap(Tab.Libraries)
        assertEquals("Ana's libraries", shownWords())
    }

    @Test
    fun aTabKeepsItsOwnersPagesAfterARestore() {
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent { App() }
        choose("Ana")
        tap(Tab.Libraries)
        open(SEARCH)
        tap(Tab.Calendar)

        restoration.emulateSavedInstanceStateRestore()
        tap(Tab.Libraries)
        assertEquals(SEARCH, route())
    }

    /** Android can kill Silo between two people and bring its back stack back. */
    @Test
    fun theNextPersonFindsNewTabsAfterARestore() {
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent { App() }
        choose("Ana")
        tap(Tab.Libraries)
        open(SEARCH)
        tap(Tab.Calendar)

        restoration.emulateSavedInstanceStateRestore()
        choose("Ben")
        tap(Tab.Libraries)
        assertEquals(Tab.Libraries.route, route())
    }

    private companion object {
        const val PICKER = "picker"
        const val SEARCH = "search"
        const val REMOTE = "remote"
    }
}

package org.siloserver.silo.tv.ui.navigation

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The TV's player leaves when it is stopped, which also happens while another one takes its place. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class TvPlayerExitTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var nav: NavHostController

    @Before
    fun open() {
        compose.setContent {
            nav = rememberNavController()
            NavHost(nav, startDestination = "home") {
                composable("home") { Text("Home") }
                composable(PLAYER) { entry ->
                    DisposableEffect(entry) {
                        val observer = LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_STOP) nav.leave(entry)
                        }
                        entry.lifecycle.addObserver(observer)
                        onDispose { entry.lifecycle.removeObserver(observer) }
                    }
                }
            }
        }
        compose.runOnIdle { nav.navigate("player/first") }
        compose.waitForIdle()
    }

    @Test
    fun aReplacedPlayerLeavesTheScreenBehindItAlone() {
        compose.runOnIdle { nav.navigate("player/second") { popUpTo(PLAYER) { inclusive = true } } }
        compose.waitForIdle()
        assertEquals("second", nav.currentBackStackEntry?.arguments?.getString("title"))
        assertEquals("home", nav.previousBackStackEntry?.destination?.route)
    }

    @Test
    fun thePlayerOnTopStillGoesBack() {
        compose.runOnIdle { nav.leave(checkNotNull(nav.currentBackStackEntry)) }
        compose.waitForIdle()
        assertEquals("home", nav.currentBackStackEntry?.destination?.route)
    }

    private companion object {
        const val PLAYER = "player/{title}"
    }
}

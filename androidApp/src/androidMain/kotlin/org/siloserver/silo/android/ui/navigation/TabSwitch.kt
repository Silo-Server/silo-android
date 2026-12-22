package org.siloserver.silo.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.navigation.FloatingWindow
import androidx.navigation.NavHostController
import java.io.Serializable

/** Opens a tab by its route. See [rememberTabSwitch]. */
val LocalTabSwitch = staticCompositionLocalOf<(String) -> Unit> { {} }

/**
 * Opens a tab by its route: replaces the current tab rather than stacking on
 * it, and keeps the pages left open in each tab for the next visit.
 *
 * Tapping a tab and external links to one (`silo://downloads`) both use this,
 * so there is one definition of what entering a tab means.
 *
 * The kept pages belong to [person], the server, account and profile in use.
 * `popUpTo(0)` closes only the pages on the stack, so without a check here the
 * next person's first tap on a tab would bring back the last one's search,
 * filters and titles. The owner is saved with the back stack, which Android
 * can also restore after it killed Silo.
 */
@Composable
internal fun rememberTabSwitch(navController: NavHostController, person: () -> Serializable?): (String) -> Unit {
    val currentPerson by rememberUpdatedState(person)
    var keptFor by rememberSaveable { mutableStateOf<Serializable?>(null) }
    return remember(navController) {
        { route ->
            val now = currentPerson()
            if (now != keptFor) navController.forgetKeptTabs()
            keptFor = now
            val anchorRoute = navController.bottomMostTabRoute()
            navController.navigate(route) {
                anchorRoute?.let { popUpTo(it) { saveState = true } }
                launchSingleTop = true
                restoreState = true
            }
        }
    }
}

/**
 * Drops the pages every tab kept, by bringing them back and closing them
 * without keeping them again. Nothing is drawn in between.
 *
 * Not `clearBackStack(tab)`: Home can keep pages that were opened over it, and
 * clearing those would close the Home on screen along with them.
 */
private fun NavHostController.forgetKeptTabs() {
    // A dialog (the TV remote) closes as soon as a page opens over it, so it is
    // no page to return to: looking for it would close Home as well.
    while (currentDestination is FloatingWindow && popBackStack()) Unit
    val shown = currentBackStackEntry ?: return
    Tab.entries.forEach { tab -> navigate(tab.route) { restoreState = true } }
    while (currentBackStackEntry?.id != shown.id && popBackStack()) Unit
}

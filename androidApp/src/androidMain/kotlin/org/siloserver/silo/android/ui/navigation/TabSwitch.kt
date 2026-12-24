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
 * Whether another account is being opened while the last one's pages are still
 * on screen. The tab bar ignores taps until the new account's screens are up.
 */
internal val LocalAccountIsChanging = staticCompositionLocalOf<() -> Boolean> { { false } }

/**
 * Opens a tab by its route: replaces the current tab rather than stacking on
 * it, and keeps the pages left open in each tab for the next visit.
 *
 * Tapping a tab and external links to one (`silo://downloads`) both use this,
 * so there is one definition of what entering a tab means.
 *
 * Pages are kept for one [person]: the server, account and profile in use.
 * `popUpTo(0)` closes only the pages on the stack, so without this a tab would
 * bring back the search, filters and titles of whoever used Silo before.
 */
@Composable
internal fun rememberTabSwitch(
    navController: NavHostController,
    /** Told the ids of the page that was open and the one that opened. */
    onSwitched: (from: String?, to: String?) -> Unit = { _, _ -> },
    person: () -> Serializable?,
): (String) -> Unit {
    val currentPerson by rememberUpdatedState(person)
    var keptFor by rememberSaveable { mutableStateOf<Serializable?>(null) }
    // The bottom tab, usually Home, from when it is left until a tap opens it again.
    var bottomTabLeft by rememberSaveable { mutableStateOf<String?>(null) }
    return remember(navController) {
        { route ->
            val from = navController.currentBackStackEntry?.id
            val now = currentPerson()
            if (now != keptFor) {
                navController.forgetKept(Tab.entries.map { it.route })
                bottomTabLeft = null
            }
            keptFor = now
            // Each time the bottom tab is left, Navigation notes the pages it
            // kept, even when there are none, and it never replaces that note.
            // Only a tap on the tab uses it up. Back returns there without it,
            // so drop it before leaving again, or the next visit would miss the
            // pages left open last. Drop it too once another tab is the bottom
            // one: the note does not include the tab itself, only its pages.
            val anchorRoute = navController.bottomMostTabRoute()
            bottomTabLeft?.let { left ->
                if (left != anchorRoute || navController.topMostTabRoute() == left) navController.forgetKept(listOf(left))
            }
            bottomTabLeft = anchorRoute.takeIf { it != route }
            navController.navigate(route) {
                anchorRoute?.let { popUpTo(it) { saveState = true } }
                launchSingleTop = true
                restoreState = true
            }
            onSwitched(from, navController.currentBackStackEntry?.id)
        }
    }
}

/**
 * Drops the pages the tabs at [tabRoutes] kept, by bringing them back and
 * closing them without keeping them again. Nothing is drawn in between.
 *
 * Not `clearBackStack(tab)`: Home can keep pages that were opened over it, and
 * clearing those would close the Home on screen along with them.
 */
private fun NavHostController.forgetKept(tabRoutes: List<String>) {
    // A dialog (the TV remote) closes as soon as a page opens over it, so it is
    // no page to return to: looking for it would close Home as well.
    while (currentDestination is FloatingWindow && popBackStack()) Unit
    val shown = currentBackStackEntry ?: return
    tabRoutes.forEach { route -> navigate(route) { restoreState = true } }
    while (currentBackStackEntry?.id != shown.id && popBackStack()) Unit
}

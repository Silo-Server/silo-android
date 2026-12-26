package org.siloserver.silo.android.ui.navigation

import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.repository.HouseholdManagementSession

/** Longest the Profile Selection cover waits for the screens a return replaced. */
private const val PROFILE_COVER_MAX_MS = 2_000L

/**
 * Waits until the screens a return replaced have faded out and only the current
 * one is left, so the cover can lift. A profile form that is fading out has the
 * same route as one that may stay, so this goes by the back stack entry.
 */
internal suspend fun NavController.awaitReplacedScreensGone() {
    withTimeoutOrNull(PROFILE_COVER_MAX_MS) {
        visibleEntries.first { entries -> entries.all { isOnTop(it) } }
    }
}

/**
 * For a return that keeps the profile open offline, for its downloads: ends the
 * management session and closes the profile form opened in it, from the picker
 * or from the menu.
 */
internal suspend fun NavController.closeProfileManagement(management: HouseholdManagementSession) {
    management.end()
    if (!popBackStack(Route.EditProfile.ROUTE, inclusive = true)) {
        popBackStack(Route.CreateProfile.route, inclusive = true)
    }
    // Also when neither was there: Back or a save may have closed the form just before.
    awaitReplacedScreensGone()
}

internal fun NavController.isOnTop(entry: NavBackStackEntry): Boolean = currentBackStackEntry?.id == entry.id

/**
 * Goes back from [entry]'s screen, unless another one is on top. A form still
 * runs while it fades out, and a save that succeeds then must not close the
 * picker that replaced it.
 */
internal fun NavController.closeIfOnTop(entry: NavBackStackEntry) {
    if (isOnTop(entry)) popBackStack()
}

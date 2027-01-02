package org.siloserver.silo.tv.ui.navigation

import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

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

internal fun NavController.isOnTop(entry: NavBackStackEntry): Boolean = currentBackStackEntry?.id == entry.id

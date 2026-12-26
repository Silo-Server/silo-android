package org.siloserver.silo.common.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import org.siloserver.silo.repository.NotInterestedActions

/**
 * The identity that may mark titles from a menu opened on [contentId], to pass to
 * [NotInterestedActions.set]. Null hides the action: the server doesn't offer Not
 * Interested to this profile, or the profile changed since the menu opened.
 */
@Composable
fun rememberNotInterestedGeneration(controller: NotInterestedActions, contentId: String): Long? {
    val opened = remember(controller, contentId) { controller.generation.value }
    val generation by controller.generation.collectAsState()
    val availableFor by controller.availableGeneration.collectAsState()
    LaunchedEffect(controller, opened) { controller.checkAvailability(opened) }
    return opened.takeIf { it == generation && it == availableFor }
}

/** Whether Settings lists the current profile's Not Interested titles. Asked again after a profile switch. */
@Composable
fun rememberNotInterestedAvailable(controller: NotInterestedActions): Boolean {
    val generation by controller.generation.collectAsState()
    val availableFor by controller.availableGeneration.collectAsState()
    LaunchedEffect(controller, generation) { controller.checkAvailability(generation) }
    return availableFor == generation
}

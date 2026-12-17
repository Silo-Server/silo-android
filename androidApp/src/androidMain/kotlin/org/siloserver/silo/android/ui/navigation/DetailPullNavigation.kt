package org.siloserver.silo.android.ui.navigation

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.navigationevent.NavigationEventInput

/**
 * Feed the pull into the same predictive Back host as an edge gesture. This
 * keeps the actual source page underneath, including its current scroll position.
 * The detail surface itself follows the finger and settles before completion.
 */
internal class DetailPullNavigation(private val nav: NavHostController) : NavigationEventInput() {
    private var pulling: NavBackStackEntry? = null

    fun owns(entry: NavBackStackEntry) = pulling === entry

    fun progress(entry: NavBackStackEntry, fraction: Float) {
        if (fraction <= 0f || nav.currentBackStackEntry !== entry) {
            if (owns(entry)) cancel()
            return
        }
        if (pulling == null && nav.previousBackStackEntry != null) {
            pulling = entry
            dispatchOnBackStarted(NavigationEvent())
        }
        if (owns(entry)) dispatchOnBackProgressed(NavigationEvent(progress = fraction))
    }

    fun finish(entry: NavBackStackEntry): Boolean {
        if (!owns(entry)) return false
        if (nav.currentBackStackEntry !== entry || nav.previousBackStackEntry == null) {
            cancel()
            return false
        }
        dispatchOnBackCompleted()
        pulling = null
        return true
    }

    fun cancel() {
        if (pulling != null) dispatchOnBackCancelled()
        pulling = null
    }
}

@Composable
internal fun rememberDetailPullNavigation(nav: NavHostController): DetailPullNavigation? {
    val owner = LocalActivity.current as? NavigationEventDispatcherOwner ?: return null
    val dispatcher = owner.navigationEventDispatcher
    val input = remember(nav, dispatcher) { DetailPullNavigation(nav) }
    DisposableEffect(dispatcher, input) {
        dispatcher.addInput(input)
        onDispose {
            input.cancel()
            dispatcher.removeInput(input)
        }
    }
    return input
}
